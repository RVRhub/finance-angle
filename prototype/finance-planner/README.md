# Synthetic finance planner worker

This isolated local lab accompanies [issue #20](https://github.com/RVRhub/finance-angle/issues/20). It runs Spring Boot, a throwaway PostgreSQL database and a worker with one fixed fake CLI executable. It uses no Codex account or model. The production Compose files do not reference the worker.

## Run the lab

From the repository root with a local Linux Docker engine and Compose, generate fresh fixture tokens and start the dedicated project. The Docker seccomp profile must allow the Landlock system calls, and the Linux kernel must expose Landlock ABI 3 or later. The fixture exits before running the fake CLI if confinement cannot be installed. Use a fresh project name and the default 20-attempt limit for the full verifier. The project publishes no ports.

```sh
umask 077
fixture_env=$(mktemp)
{
  printf 'FINANCE_PLANNER_FIXTURE_DB_PASSWORD=%s\n' "$(openssl rand -hex 24)"
  printf 'FINANCE_PLANNER_FIXTURE_OWNER_TOKEN=%s\n' "$(openssl rand -hex 24)"
  printf 'FINANCE_PLANNER_FIXTURE_WORKER_TOKEN=%s\n' "$(openssl rand -hex 24)"
} > "$fixture_env"

FINANCE_ASK_MODEL_ENABLED=true docker compose --env-file "$fixture_env" \
  -p finance-planner-fixture -f prototype/finance-planner/compose.yaml up --build --wait

python3 prototype/finance-planner/verify.py --env-file "$fixture_env" -p finance-planner-fixture

docker compose --env-file "$fixture_env" -p finance-planner-fixture \
  -f prototype/finance-planner/compose.yaml down
rm "$fixture_env"
```

`FINANCE_ASK_MODEL_ENABLED` defaults to false. Remove the opt-in and recreate the app to disable the adapter. An authenticated question then returns the existing disabled-model response.

The project-scoped `planner-state` volume is mounted only in the worker. Docker seeds a new volume from the image with a worker-owned directory (mode 0700) and database (mode 0600). Keep the volume across container recreation and ordinary `docker compose down`. Removing the volume or changing the project name starts a fresh budget.

The worker commits an attempt before launching the fixture. The database stores only the UTC date and attempt count. Successes, errors and timeouts all consume attempts. Unauthorized, invalid and busy requests consume none. At exhaustion the worker returns 429. If SQLite cannot reserve an attempt, including when the file is absent, invalid or locked, the worker returns 503 before launch. The `PLANNER_DAILY_ATTEMPT_LIMIT` environment variable accepts integers from 1 to 20 and defaults to 20. This is an attempt limit.

## Boundaries exercised

- Spring Boot calls one internal POST endpoint with a separate bearer credential and exactly the question and Berlin calendar date in the body. The worker supplies its own static instructions and schema. Kotlin validates the returned plan against the existing report allowlist and calculates the answer from bookings.
- The worker is non-root with read-only image files, dropped capabilities, no host/app mounts or Docker socket, and no membership in the database network. The fixture starts with a clean environment and inherited pipes only. Landlock permits file reads and execution under `/usr` and `/planner` and denies filesystem writes. Seccomp denies socket creation, process-group changes and changes to file modes. The worker protects its `/proc` credential and descriptor paths.
- The verifier checks the actual app-to-worker call and runs the fixture against the lab PostgreSQL address. It checks access to the app JAR, a host canary, the Docker socket, parent credentials and SQLite state. It also checks that a SQLite lock blocks admission and that the exhausted budget survives container recreation.
- The worker rejects concurrent plans, caps each CLI output stream at 512 bytes, reserves the last second of its 30-second budget for killing and reaping the process group, and returns generic errors. The test observes the leader and a forked child before timeout and checks that both are gone afterward.

## Before a Hetzner rollout

Obtain owner approval for a separate planner runtime and review the service authentication, network routing, OS isolation, persistent storage and shutdown behavior on the target Linux host. Replace the fixture with a pinned CLI and dedicated ChatGPT login. Verify the approved model, login method, account allowance and billing settings. Add authenticated encrypted transport, allowlisted inference/authentication egress and independent enforcement that tools, connectors, and MCP are unavailable to model input. The fixture denies all subprocess sockets. A real request would disclose the question text and Berlin date, and the question itself can contain sensitive details.

## Codex CLI adapter

The worker defaults to the synthetic fixture. Selecting `PLANNER_MODE=codex` on
the worker in this checkout stops startup with an isolation error. The Codex
adapter can run only when trusted worker code supplies an approved isolated
process launcher. The lab image contains neither that launcher nor a Codex
binary or credentials. Keep `FINANCE_ASK_MODEL_ENABLED=false` outside the lab.
The adapter has no provider or fixture fallback.

The adapter targets Codex CLI 0.178.0 and pins `gpt-6-luna`. The installed CLI
help accepted the selected non-interactive options. Luna is listed in the
release catalog and OpenAI documents it as an efficient model for focused
tasks. Entitlement for the eventual dedicated ChatGPT account still needs
verification. [Codex model guide](https://learn.chatgpt.com/docs/models?surface=cli)
[0.178.0 model catalog](https://github.com/openai/codex/blob/rust-v0.178.0/codex-rs/models-manager/models.json)

The fixed command uses `exec`, `--ephemeral`, `--output-schema`, and `-` for
stdin. It runs in an empty working directory with a dedicated `CODEX_HOME` and
a replacement environment. It ignores user config and rules, disables shell
tools, hooks, plugins, apps, subagents and web search, and sets read-only CLI
sandboxing and no interactive approvals. The launcher's OS policy must enforce
isolation independently of these CLI settings. [Non-interactive mode](https://learn.chatgpt.com/docs/non-interactive-mode)

The worker checks the pinned version and requires the CLI's ChatGPT login
status before reserving an attempt. The status check classifies local login
state. It cannot verify current server-side authorization or entitlement.
The inference invocation also forces ChatGPT authentication and receives no
API-key or inherited credential variables. An inference error consumes the
reserved attempt. One admission lock and one deadline cover the preflight
and inference, including process-group cleanup. The same SQLite counter
caps inference attempts at 20 per UTC day. The worker strictly validates the
final response from stdout, caps stdout at 512 bytes and Codex diagnostic
stderr at 16 KiB, and discards diagnostics. [Authentication](https://learn.chatgpt.com/docs/auth?surface=cli)
[0.178.0 login implementation](https://github.com/openai/codex/blob/rust-v0.178.0/codex-rs/cli/src/login.rs)

### Requirements for owner approval before activation

- Provision a dedicated ChatGPT login and a private credential store for the
  pinned Linux CLI. Keep authentication, refresh and rotation inside the
  approved boundary. Verify account and workspace access to Luna and review
  paid-credit settings before approving a live test. Usage draws on the
  ChatGPT plan allowance. The daily attempt cap does not cap monetary spend.
- Provide narrowly restricted egress for CLI inference and token refresh.
  The lab's internal network and fixture seccomp policy deny this today.
  An isolated CLI runtime with an independently enforced egress policy needs
  review before any configuration, network or permission change. Verify DNS
  and TLS boundaries and account for CLI retries and reconnects.
- Verify that every preflight and inference process is confined to the pinned
  binary, static schema, an empty workspace, dedicated auth state and necessary
  runtime files. Test enforcement against arbitrary executions, tools and
  connector access, unrelated network destinations, access to the parent
  worker and budget volume, financial data, host home, and repositories.
  Require process-group containment and bounded startup, resources and
  teardown. Use an ephemeral writable area for transient CLI state and verify
  that diagnostics, prompts and session material are not retained there.
- Review provider-side handling of the owner question before enabling. The
  adapter passes the owner's question, the Berlin date and static planner
  instructions and schema. The question itself can contain sensitive details.
  Ephemeral CLI sessions limit local session persistence only.

Automated tests launch synthetic subprocesses in place of Codex to exercise
the command vector, stdin, authentication gate, bounded output and timeout
cleanup. Run the full Python suite on Linux with
`python3 -m unittest discover -s prototype/finance-planner -v`.
