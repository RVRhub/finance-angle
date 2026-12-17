# Finance question planner

The owner-only `POST /api/finance/ask` selects an existing report using Spring AI 1.1.8 on Spring Boot 3.5.16. It calls OpenAI Chat Completions with native strict JSON Schema and the pinned model ID `gpt-6-luna`. OpenAI currently publishes that ID without a dated snapshot. The backend validates the selected report and dates before running the existing Kotlin calculations. `/money` uses its existing path. [Issue #20](https://github.com/RVRhub/finance-angle/issues/20) · [Spring AI release](https://spring.io/blog/2026/06/12/spring-ai-1-1-8-1-0-9-avaialble-now/) · [OpenAI model capabilities and pricing](https://developers.openai.com/api/docs/models/gpt-6-luna)

Only the bounded question, Berlin calendar date, and static instructions and schema enter the inference payload. The question itself may contain sensitive details supplied by the owner. Application-side logging excludes prompts and responses, and the request sets `store=false`. Provider retention is governed by the API project’s data controls. The adapter uses one non-streaming request, with no tool execution, memory, retries, redirects or fallback.

## Limits

- At most 20 attempts per UTC day and USD 5 of reservations per UTC calendar month. PostgreSQL serializes admission and commits an attempt before dispatch. The ledger contains an opaque attempt UUID, UTC date and reserved cost.
- The model input limit is 6,144 tokens using a conservative UTF-8 byte upper bound for text plus a framing allowance. Output is capped at 256 completion tokens. At standard unit rates of USD 0.10 input and USD 0.50 output per million tokens, the estimate rounds up to USD 0.001 per attempt. Changing the model or service tier requires reviewing its pricing and reservation in code.
- The handler allocates at most 30 seconds from entry for answering a question. The transport cancels at the earlier of the remaining handler deadline or 20 seconds from starting the model call, including while reading the response body. An instance rejects overlapping questions while its worker is active, including while a timed-out worker is unwinding. A PostgreSQL lease coordinates admission across instances. An ambiguous transport failure or process exit leaves the lease in place for up to 60 seconds from reservation. The ledger charge survives failures, timeouts, restarts and lease expiration.
- These limits govern dispatch by this application. OpenAI may finish a request after the connection closes. Provider invoices can reflect pricing changes, provider-side accounting, and other traffic using the same API project. The application does not reconcile charges downward after a completed or failed request.

## Configuration and rollback

`FINANCE_ASK_MODEL_ENABLED` defaults to `false`. Activation requires a separate owner decision and protected backend environment variables for `FINANCE_ASK_OWNER_TOKEN` and a dedicated `FINANCE_ASK_OPENAI_API_KEY`. The latter authenticates outbound requests only. Hetzner Compose forwards these variables from the deployment environment. To disable inference, set `FINANCE_ASK_MODEL_ENABLED=false` and recreate the backend container. The additive Flyway migration and its reservations can remain in place. [Hetzner configuration](hetzner.md#finance-question-planner)

## Synthetic verification

Run `./gradlew test --no-daemon` for repository regression tests and the local HTTP mock. To exercise the ledger against PostgreSQL, run the focused `SpringAiFinanceQuestionModelTest` with `FINANCE_ASK_TEST_POSTGRES_URL`, `FINANCE_ASK_TEST_POSTGRES_USER` and `FINANCE_ASK_TEST_POSTGRES_PASSWORD` pointing to a disposable database. The test creates a fresh schema per case and removes it afterward.

The retired CLI prototype generated multiple inference requests per reservation in PR #25. The [historical verification report](codex-planner-runtime-verification.md) records the negative result, reproduction and earlier architecture options.
