# Codex planner runtime verification for issue #20

This is the historical verification report from [PR #25](https://github.com/RVRhub/finance-angle/pull/25). The reproduction commands below refer to that PR’s [archived source tree](https://github.com/RVRhub/finance-angle/tree/528c8273c82979a4c73dfbf09d7871b517a831fc). The owner subsequently selected the [Spring AI planner](finance-question-planner.md).

The [proposed runtime](https://github.com/RVRhub/finance-angle/pull/24) requires at most one upstream inference request per SQLite reservation and independently enforced egress. The existing worker reserves once per CLI process. A TLS passthrough relay can enforce a destination, but cannot distinguish HTTP requests or tool-related traffic inside that connection.

## Rehearsal environment

- Colima Linux x86-64, Docker Engine 24.0.7. The probe ran non-root with Docker networking disabled, two loopback-only host mappings, read-only root, no capabilities, and writable temporary directories. The OpenAI hostnames resolved to a local mock HTTPS server. The CLI used a synthetic credential cache and a test CA. The harness counted methods, paths and connections without recording request headers or bodies.
- Official Codex CLI 0.178.0 Linux x86-64 musl archive. SHA-256 `0509630fd2a65c6dd96b3bb6fdd7e3922c78899b324be86748f6fc3535b8705f` matched the [published release asset](https://github.com/openai/codex/releases/tag/rust-v0.178.0). The binary reported the pinned version and passed the existing exact ChatGPT login status check in the synthetic Linux auth directory.
- The mock implements local workspace discovery and deliberately rejects inference. Its account payload follows the [tagged upstream integration fixture](https://github.com/openai/codex/blob/rust-v0.178.0/codex-rs/app-server/tests/suite/v2/workspace_routing.rs).

## Observed request counts

The rerun with synchronized counters reproduced the original request counts (30, 0, 1, 3) and exited successfully. Each case used a fresh mock listener, immutable response mode, and an independent credential directory. A lock protects request counts and connection tracking. The listener and all handlers finish before the result is read and the next case starts.

| CLI configuration and local response | Inference POSTs from one CLI launch | Other observations |
| --- | ---: | --- |
| PR #23 arguments, WebSocket upgrade refused, then HTTP 500 | 30 | The 30 requests used six TCP connections and took 25.31 s in the rerun (26.37 s in the original run). The CLI also attempted two analytics POSTs. |
| Built-in `openai` provider with both retry settings set to zero | 0 | Loading the configuration failed because the provider ID is reserved. |
| Custom provider alias using ChatGPT auth, both retry settings zero, HTTP 500 | 1 | The mock also received account, model, settings and analytics requests. |
| Same alias with analytics disabled, HTTP 401 and mock token refresh succeeds | 3 | The mock received one token refresh POST. The inference replays persisted with both retry settings set to zero. |

The rerun measured 138,280 KiB (about 135 MiB) peak CLI RSS with a 256 MiB container limit, one CPU and 64 PIDs. That is a local failure-path measurement. Production sizing requires a functioning implementation and a separate rehearsal.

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

## Existing regressions from the initial PR run

- `./gradlew test --no-daemon` passed all 35 repository tests, including the `GET /api/money/summary` controller test.
- All 14 existing Python planner tests passed on Linux with external networking disabled. They cover authentication preflight, strict output and byte limits, timeout cleanup, and SQLite concurrency, persistence, rollover and storage failure.
- The existing synthetic Compose verifier passed. It confirmed the Spring-to-worker-to-Kotlin round trip, fixture denial of sockets and private files, single admission, a 29.04 s timeout with the leader and descendant reaped, and exhaustion across worker recreation. These are fixture results. The blocked Codex runtime was never deployed.

## Architecture decision for issue #20

**Proposed decision.** Use deterministic financial intent parsing for the current report menu. Keep the Codex runtime disabled. Revisit external inference only if the supported report grammar fails to cover enough real owner requests and an external option meets the existing security and approval requirements.

| Option | What it provides | Decision |
| --- | --- | --- |
| Supported single-request Codex execution mode | ChatGPT-authenticated interpretation of free-form questions and reuse of the planner adapter. It would still require the isolated Linux worker, dedicated auth state, restricted egress, and the persistent attempt ledger. | Defer. The pinned release fails the one-request requirement. The public CLI documentation reviewed here gives no single-inference guarantee. Require a supported mode and prove the exact Linux binary sends at most one inference request across success, 401 with refresh, 429/5xx, stream failure, connection loss, and tool responses. Retain all of PR #24's isolation, timeout, and activation gates. [Codex CLI reference](https://learn.chatgpt.com/docs/cli/reference) |
| Deterministic parsing in Kotlin | A small local grammar maps whole questions to the existing report types and month fields. It requires no model process, credentials, network, deployment service, or billable request. Coverage is limited to recognizable phrases, with an explicit unsupported response for ambiguity. | Recommend for the current menu. Reuse the owner-only API, Berlin calendar, existing report validation and financial computations. |
| Direct model API with persistent request and cost accounting | A dedicated isolated adapter can issue one structured-output request with explicit transport and token limits. The application can reserve the request and its maximum cost before sending and reconcile against returned usage. It introduces a separate billing and credential boundary. | Defer. This would require separate owner approval for the API, privacy, access and spend. Keep it out of the automatic fallback path. [Structured Outputs](https://developers.openai.com/api/docs/guides/structured-outputs) · [API billing](https://help.openai.com/en/articles/8156167-invoice-dates-for-chatgpt-and-api-billing) |

For deterministic parsing, start with anchored phrases for summary, monthly cash flow, categories and comparisons. Resolve the current and previous month using the date already passed to the selector and accept explicit `YYYY-MM` where the existing report allows it. Feed the same `tool`, `month` and `compareMonth` fields through the existing validation. Route ambiguous, out-of-range and unsupported requests to the existing `UNSUPPORTED` response. Keep owner authentication, input limits, and the `/api/finance/ask` response contract. Add tests for supported phrasing, ambiguity, month boundaries, future dates and unchanged `/money` behavior in a separate implementation PR. [Current report validation](../backend/src/main/kotlin/com/financeangle/app/service/FinanceQuestionService.kt)

If the owner later authorizes direct API work, keep the adapter isolated from finance data and accept only the existing bounded planner input. Pin the model, rate card and input/output limits. Use schema-constrained output, with tools, automatic retries, continuation and fallback disabled. Atomically reserve one request under the persistent UTC daily limit and its worst-case cost under a persistent owner-approved spend ceiling before sending. Store only accounting metadata. Settle confirmed usage against the reservation. On a timeout, lost response, crash or storage fault, retain the attempt and any unresolved reserved cost until reconciled, and fail closed if the ledger cannot authorize the call. Project spend controls can provide a second limit where available. Application admission must enforce its own ceiling. [Responses API usage](https://developers.openai.com/api/reference/resources/responses/methods/create) · [API project limits](https://help.openai.com/en/articles/9186755-managing-projects-in-the-api-platform)
