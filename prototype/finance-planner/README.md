# Synthetic finance planner worker

This isolated local lab accompanies [issue #20](https://github.com/RVRhub/finance-angle/issues/20). It runs Spring Boot, a throwaway PostgreSQL database and a worker with one fixed fake CLI executable. It uses no Codex account or model. The production Compose files do not reference the worker.

## Run the lab

From the repository root with a local Linux Docker engine and Compose, generate fresh fixture tokens and start the dedicated project. Use a disposable working directory with synthetic data only. The project publishes no ports.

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

## Boundaries exercised

- Spring Boot calls one internal POST endpoint with a separate bearer credential and exactly the question and Berlin calendar date in the body. The worker supplies its own static instructions and schema. Kotlin validates the returned plan against the existing report allowlist and calculates the answer from bookings.
- The worker is non-root with read-only image files, dropped capabilities, no host/app mounts or Docker socket, and no membership in the database network. The fixture starts with a clean environment and inherited pipes only. A Linux filter denies socket creation and process-group changes. The worker protects its `/proc` credential and descriptor paths.
- The verifier uses the live fixture database's container address and checks from inside the CLI that socket creation is denied and the app JAR, a host canary, the Docker socket, and parent credential paths cannot be read. It also checks the actual app-to-worker request and response.
- The worker rejects concurrent plans, caps each CLI output stream at 512 bytes, reserves the last second of its 30-second budget for killing and reaping the process group, and returns generic errors. The test observes the leader and a forked child before timeout and checks that both are gone afterward.

## Before a Hetzner rollout

Obtain owner approval for a separate planner runtime and review the service authentication, network routing, OS isolation and shutdown behavior on the target Linux host. Replace the fixture with a pinned CLI and dedicated ChatGPT login. Verify the approved model, login method, account allowance and billing settings. Add authenticated encrypted transport, allowlisted inference/authentication egress and independent enforcement that tools, connectors, and MCP are unavailable to model input. The fixture currently denies all subprocess sockets and provides no production egress or credential lifecycle. It needs persistent accounting for the 20 attempts per UTC day, including failures and timeouts, before activation. A real request would disclose the question text and Berlin date, and the question itself can contain sensitive details.
