# Weekly and monthly spending limits

Use these commands in the existing private owner Telegram chat.

| Command | Behavior |
| --- | --- |
| `/finance budget` | Show both current periods, configured limits, recorded spending, remaining allowance, and the latest imported EUR booking date. |
| `/finance budget week AMOUNT` | Preview a weekly EUR limit and return the exact confirmation command. |
| `/finance budget month AMOUNT` | Preview a monthly EUR limit and return the exact confirmation command. |
| `/finance budget confirm week AMOUNT` or `/finance budget confirm month AMOUNT` | Explicitly apply that amount. |

Enter a positive amount with up to two decimal places. Both limits start unset. The confirmation command must repeat the cadence and amount. Budget commands use the existing owner bearer token and Telegram owner checks. They run locally without inference.

Weeks run Monday through Sunday and months follow the calendar in Europe/Berlin. The totals use imported EUR debits through the current Berlin date and exclude internal transfers. Credits, including refunds, do not offset spending. Missing bookings in a period leave spending and remaining allowance unavailable. A negative remainder is the amount already over the limit. The latest booking date does not establish import completeness. Imports older than seven calendar days are marked stale.

## Private alerts

Delivery is disabled by default. For an approved production activation, use the existing Metal Man monitoring alert bot and verify that its private recipient is the Finance Angle owner. The owner must have already started a private chat with that bot. Use the existing [Finance Angle production environment file](hetzner.md) outside the checkout with mode `0600`.

| Finance Angle variable | Existing Metal Man value |
| --- | --- |
| `FINANCE_BUDGET_TELEGRAM_TOKEN` | `METAL_MAN_ALERT_TOKEN` from the private Metal Man monitoring configuration |
| `FINANCE_BUDGET_OWNER_CHAT` | `METAL_MAN_ALERT_CHAT_ID`, the verified positive numeric private chat ID |

The Hetzner Compose file forwards these two values only to the backend. Keep the token out of Git, logs and shell history. Use `docker compose config --quiet` when validating with the production environment file. The sender only calls Telegram's [sendMessage](https://core.telegram.org/bots/api#sendmessage) with protected content and plain text. The existing private `/finance` bridge still handles commands. Reuse requires no new bot token, polling process or infrastructure.

A successful [owner-authenticated CSV upload](hetzner.md#import-a-finanzguru-csv) evaluates both current periods, including uploads that contain only previously imported bookings. Missing and stale data suppress delivery. If one upload first reaches both thresholds for a period, send only the 100% alert and record both thresholds. Changing a limit preserves the threshold history for its current period. The next calendar period starts with a new history.

The single backend serializes the database and delivery work for concurrent CSV uploads. Each import commits its alert records before attempting dispatch and finishes its send attempts before the next import evaluates thresholds. A slow Telegram request can delay the next upload. Failed or ambiguous sends produce a generic warning and are not retried. A restart between commit and dispatch can lose an alert. This favors avoiding repeats across uploads and restarts. An import's booking result stays committed if Telegram delivery fails. Alerts cover recorded spending at import time. There is no live bank feed, backfill of alerts for closed periods, or alert dispatch upon setting a limit.

## Synthetic verification

Run the backend tests with an isolated local PostgreSQL database and synthetic credentials. The PostgreSQL cases create and remove their own schemas. The Telegram HTTP client is mocked.

```sh
export FINANCE_ASK_TEST_POSTGRES_URL=jdbc:postgresql://127.0.0.1:55439/postgres
export FINANCE_ASK_TEST_POSTGRES_USER=finance_test
./gradlew :backend:test --tests '*BudgetPostgresTest' --tests '*FinanceQuestionControllerTest' --tests '*FinanzguruImport*Test'
./gradlew test
```

Without the PostgreSQL settings, Gradle skips the PostgreSQL-only tests. The owner command and calculation checks also run with H2.
