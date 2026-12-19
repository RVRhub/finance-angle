# Finance Angle V2 release verification

Evidence for [#33](https://github.com/RVRhub/finance-angle/issues/33) under [Epic #28](https://github.com/RVRhub/finance-angle/issues/28). The candidate backend was built from `fe046b3`, which includes merged PRs #34 and #35. The prior backend was rebuilt from `580779e`, the last pre-V2 source revision. The bridge was tested at Metal Man `a215a45` with its existing pinned NanoClaw base `7189cc5`.

| Acceptance criterion | Synthetic evidence |
| --- | --- |
| Authorized, bounded analytical response | The packaged backend returned HTTP 401 with a bearer challenge for missing and wrong credentials, and HTTP 400 for a blank question. The unchanged client read the existing JSON shape, verified `Cache-Control: no-store`, and rendered a plain-text answer within the current size limits. An unsupported forecast horizon produced a local clarification. |
| PostgreSQL and Telegram contract | PostgreSQL 18.7 produced the €20 recorded delta with Groceries as the category contributor. The client preserved observed dates, €420 current recorded spending, €770 last-month recorded spending, the €720 projection, €650–€790 illustrative scenarios, and the unknown-completeness caveat. The unchanged composed router and adapter tests exercised denial for wrong chat, sender and bot scope, plain delivery, and removal from Telegram history. |
| Local inference independence and V1 compatibility | The PostgreSQL regression exercised comparisons and observations, successful forecasts, clarification, and stale-data withholding. Provider requests and persisted reservation counts stayed unchanged with inference disabled, enabled, and after independently exhausting the daily and monthly limits. Legacy finance selected the V1 planner with an available budget and sent only the permitted question envelope to the loopback mock. Existing V1 regressions passed for the 20-attempt UTC daily cap, USD 5 UTC monthly cap, stateless payload, bounded model deadline, malformed output, no retries and timeout accounting. |
| Backend-only rehearsal and rollback | Both executable JARs reached healthy status on the same PostgreSQL schema. The pre-V2 → V2 → pre-V2 sequence preserved Flyway versions and checksums, table columns, synthetic booking rows, inference gate and reservation count. The `/api/money/summary` JSON and the expected legacy `/api/finance/ask` error with inference disabled were byte-identical across all three runs. The backend JAR is the artifact used by the existing backend Dockerfile. |

## Checks

- `./gradlew test` and `git diff --check` passed. Two initial full runs hit the existing 750 ms timeout fixture before the mock confirmed dispatch. The fixture now waits for the mock to receive the held request and uses the existing three-second test timeout. That still verifies a 504 and a retained charge and lease after dispatch. Runtime deadlines were unchanged.
- `./gradlew :backend:test --tests '*SpringAiFinanceQuestionModelTest'` passed all 11 tests with the existing `FINANCE_ASK_TEST_POSTGRES_URL`, `FINANCE_ASK_TEST_POSTGRES_USER` and `FINANCE_ASK_TEST_POSTGRES_PASSWORD` settings pointing to disposable PostgreSQL. The default Gradle suite skips the PostgreSQL-only case.
- `./gradlew :backend:bootJar` built both backend revisions. The unchanged Metal Man finance client passed all eight `money.test.mts` checks. The composed router, command gate, Telegram registration and Telegram pairing suites passed 42 checks. The packaged-backend bridge smoke test passed both checks.

## Repeat the artifact rehearsal

1. Build `:backend:bootJar` at each revision with JDK 21. Start the prior JAR on loopback with inference disabled, the synthetic owner token `synthetic-rehearsal-owner`, and a fresh disposable PostgreSQL schema. Wait for `/actuator/health` to report UP. Load [the rehearsal bookings](../backend/src/test/resources/finance-v2-rehearsal.sql) once after Flyway startup. The bookings use the current Berlin month. Run the artifact fixture on a Berlin date from the 8th through the 28th so every historical remainder has dates. The PostgreSQL service regression uses a fixed clock and runs on any date.
2. Save the Flyway version and checksum rows, schema columns, bookings, inference gate and reservations, plus the legacy endpoint response bodies. Stop the prior process. Start the candidate JAR with the same environment and schema. From the repository root, run the smoke test with Node 22 and read-only copies of both Metal Man bridge revisions. The legacy bridge at `a215a45` flattens line breaks. The bridge at `3b866d7` preserves line feeds.

   ```sh
   node --experimental-strip-types backend/src/test/bridge/finance-v2.test.mjs \
     /path/to/legacy-metal-man/integration/nanoclaw-money/metal-man-money.ts 18083 flattened
   node --experimental-strip-types backend/src/test/bridge/finance-v2.test.mjs \
     /path/to/multiline-metal-man/integration/nanoclaw-money/metal-man-money.ts 18083 multiline
   ```

3. Compare the candidate snapshot with the prior snapshot. Stop the candidate and restart the prior JAR with the same configuration. Compare the database and legacy responses again. Repeat Metal Man's existing pinned bridge tests using the reconstruction and composition commands in its verification workflow.

The rehearsal ran executable JARs on loopback with synthetic PostgreSQL bookings, a loopback provider mock in the regression suite, and mocked Telegram delivery. Live Telegram, paid inference, the production host, and Docker image activation were outside this verification. Import completeness remains unknown. Production rollout remains subject to independent review and owner approval.
