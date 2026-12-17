# Codex planner runtime verification for issue #20

The [proposed runtime](codex-planner-runtime.md) requires at most one upstream inference request per SQLite reservation and independently enforced egress. The existing worker reserves once per CLI process. A TLS passthrough relay can enforce a destination, but cannot distinguish HTTP requests or tool-related traffic inside that connection.

## Rehearsal environment

- Colima Linux x86-64, Docker Engine 24.0.7. The probe ran non-root with Docker networking disabled, two loopback-only host mappings, read-only root, no capabilities, and writable temporary directories. The OpenAI hostnames resolved to a local mock HTTPS server. The CLI used a synthetic credential cache and a test CA. The harness counted methods, paths and connections without recording request headers or bodies.
- Official Codex CLI 0.178.0 Linux x86-64 musl archive. SHA-256 `0509630fd2a65c6dd96b3bb6fdd7e3922c78899b324be86748f6fc3535b8705f` matched the [published release asset](https://github.com/openai/codex/releases/tag/rust-v0.178.0). The binary reported the pinned version and passed the existing exact ChatGPT login status check in the synthetic Linux auth directory.
- The mock implements local workspace discovery and deliberately rejects inference. Its account payload follows the [tagged upstream integration fixture](https://github.com/openai/codex/blob/rust-v0.178.0/codex-rs/app-server/tests/suite/v2/workspace_routing.rs).

## Observed request counts

| CLI configuration and local response | Inference POSTs from one CLI launch | Other observations |
| --- | ---: | --- |
| PR #23 arguments, WebSocket upgrade refused, then HTTP 500 | 30 | The 30 requests used six TCP connections and took 26.37 s. The CLI also attempted two analytics POSTs. |
| Built-in `openai` provider with both retry settings set to zero | 0 | Loading the configuration failed because the provider ID is reserved. |
| Custom provider alias using ChatGPT auth, both retry settings zero, HTTP 500 | 1 | The mock also received account, model, settings and analytics requests. |
| Same alias with analytics disabled, HTTP 401 and mock token refresh succeeds | 3 | The mock received one token refresh POST. The inference replays persisted with both retry settings set to zero. |

The probe measured about 134 MiB peak CLI RSS with a 256 MiB container limit, one CPU and 64 PIDs. That is a local failure-path measurement. Production sizing requires a functioning implementation and a separate rehearsal.

**Implementation stopped at the egress gate.** The worker applies its timeout to the whole CLI process, which in the first case sent 30 POSTs within the normal execution window for a single reservation. A per-connection relay limit cannot enforce the request limit because several POSTs reused each connection. The alias demonstrates that zero transport retries does not suppress the separate authentication recovery path. The [tagged client source](https://github.com/openai/codex/blob/rust-v0.178.0/codex-rs/core/src/client.rs) retries after recoverable authentication errors. AppArmor and seccomp can restrict the child process, but they cannot distinguish these authorized TLS writes from a first inference request.

The deployment and rollback plan remains a proposal. Keep `FINANCE_ASK_MODEL_ENABLED=false`. A supported single-request mode with the required auth and tool controls, or a separately approved request-aware boundary, is needed before implementing the rollout. This probe establishes the incompatibility. Full tool denial, the proposed host policies, end-to-end TLS and live account settings remain unverified.

## Reproduce the local probe

From the repository root with a local Linux amd64 Docker engine, start a temporary build context. These commands fetch the release artifact and generate a local CA. All auth and inference traffic from the resulting probe terminates at the local mock and uses synthetic credentials.

~~~sh
set -eu
umask 077
stage=$(mktemp -d)
release=codex-x86_64-unknown-linux-musl
curl -fsSL "https://github.com/openai/codex/releases/download/rust-v0.178.0/$release.tar.gz" \
  -o "$stage/codex.tar.gz"
printf '%s  %s\n' \
  0509630fd2a65c6dd96b3bb6fdd7e3922c78899b324be86748f6fc3535b8705f "$stage/codex.tar.gz" |
  sha256sum -c -
tar -xzf "$stage/codex.tar.gz" -C "$stage" "$release"
mv "$stage/$release" "$stage/codex"
planner=prototype/finance-planner
cp "$planner/worker.py" "$planner/attempt_budget.py" "$planner/plan.schema.json" \
  "$planner/probe_codex_requests.py" "$stage/"
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj '/CN=Finance planner synthetic CA' \
  -addext 'basicConstraints=critical,CA:TRUE' -keyout "$stage/ca.key" -out "$stage/ca.pem"
openssl req -new -newkey rsa:2048 -nodes -subj '/CN=chatgpt.com' \
  -keyout "$stage/synthetic.key" -out "$stage/synthetic.csr"
printf '%s\n' 'basicConstraints=critical,CA:FALSE' 'extendedKeyUsage=serverAuth' \
  'subjectAltName=DNS:chatgpt.com,DNS:auth.openai.com' > "$stage/leaf.ext"
openssl x509 -req -in "$stage/synthetic.csr" -CA "$stage/ca.pem" -CAkey "$stage/ca.key" \
  -CAcreateserial -days 2 -extfile "$stage/leaf.ext" -out "$stage/synthetic.pem"
printf '%s\n' 'codex.tar.gz' 'ca.key' 'ca.srl' 'synthetic.csr' 'leaf.ext' > "$stage/.dockerignore"
docker build -t finance-angle-20-synthetic-wire -f - "$stage" <<'DOCKERFILE'
FROM python:3.13-slim-bookworm
COPY --chmod=0555 codex /opt/finance-planner/bin/codex
COPY --chmod=0444 worker.py attempt_budget.py plan.schema.json probe_codex_requests.py ca.pem synthetic.pem synthetic.key /fixtures/
USER 65532:65532
ENTRYPOINT ["python3", "-BEu", "/fixtures/probe_codex_requests.py"]
DOCKERFILE
docker run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
  --add-host chatgpt.com:127.0.0.1 --add-host auth.openai.com:127.0.0.1 \
  --tmpfs /tmp:rw,noexec,nosuid,nodev,size=16m \
  --tmpfs /run/planner:rw,noexec,nosuid,nodev,size=16m,uid=65532,gid=65532,mode=0700 \
  --pids-limit 64 --memory 256m --cpus 1 finance-angle-20-synthetic-wire
~~~

A successful probe exit means it reproduced the incompatible request counts. The container uses disposable storage and is removed at exit. The local probe image and synthetic build context are disposable test artifacts.

## Existing regressions

- `./gradlew test --no-daemon` passed all 35 repository tests, including the `GET /api/money/summary` controller test.
- All 14 existing Python planner tests passed on Linux with external networking disabled. They cover authentication preflight, strict output and byte limits, timeout cleanup, and SQLite concurrency, persistence, rollover and storage failure.
- The existing synthetic Compose verifier passed. It confirmed the Spring-to-worker-to-Kotlin round trip, fixture denial of sockets and private files, single admission, a 29.04 s timeout with the leader and descendant reaped, and exhaustion across worker recreation. These are fixture results. The blocked Codex runtime was never deployed.
