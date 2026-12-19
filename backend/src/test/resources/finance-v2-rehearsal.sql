-- Load only into a fresh synthetic schema after the existing Flyway migrations.
WITH calendar AS (
    SELECT date_trunc('month', berlin_today)::date AS month_start,
           EXTRACT(DAY FROM berlin_today)::int - 1 AS elapsed
    FROM (SELECT (CURRENT_TIMESTAMP AT TIME ZONE 'Europe/Berlin')::date AS berlin_today) AS berlin
), samples AS (
    SELECT (calendar.month_start - make_interval(months => sample.months_ago))::date AS month_start,
           calendar.elapsed, sample.remainder
    FROM calendar
    CROSS JOIN (VALUES (1, -370.00), (2, -300.00), (3, -230.00)) AS sample(months_ago, remainder)
), bookings AS (
    SELECT month_start + elapsed - 1 AS booking_date, -420.00 AS amount FROM calendar
    UNION ALL
    SELECT month_start + elapsed - 1, -400.00 FROM samples
    UNION ALL
    SELECT month_start + elapsed, remainder FROM samples
)
INSERT INTO transactions (
    amount, occurred_at, category, source_type, finanzguru_currency, finanzguru_category,
    finanzguru_account, finanzguru_reported_balance
)
SELECT amount, booking_date::timestamp AT TIME ZONE 'UTC', 'OTHER', 'FINANZGURU', 'EUR', 'Groceries',
       'synthetic-account', 1234.56
FROM bookings;
