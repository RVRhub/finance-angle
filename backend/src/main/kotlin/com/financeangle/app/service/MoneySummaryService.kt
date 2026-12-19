package com.financeangle.app.service

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal val FINANCE_ZONE: ZoneId = ZoneId.of("Europe/Berlin")
internal const val FINANZGURU_SOURCE = "source_type = 'FINANZGURU'"
internal const val EXTERNAL_BOOKING = "finanzguru_internal_transfer IS NOT TRUE"
internal const val ELIGIBLE_SPENDING = "amount < 0 AND $EXTERNAL_BOOKING"
internal const val SPENDING_CATEGORY = "COALESCE(NULLIF(BTRIM(finanzguru_category), ''), 'Uncategorized')"

internal fun LocalDate.bookingBoundary() = atStartOfDay().atOffset(ZoneOffset.UTC)
internal fun LocalDate.isStaleOn(today: LocalDate) = isBefore(today.minusDays(7))

internal data class SpendingCategory(val name: String, val amount: BigDecimal)

internal data class ReportedBalance(val amount: BigDecimal, val date: LocalDate)

internal data class MoneySummary(
    val month: String,
    val currency: String,
    val spending: BigDecimal?,
    val topCategories: List<SpendingCategory>,
    val dataThrough: LocalDate?,
    val stale: Boolean?,
    val reportedBalance: ReportedBalance?
)

@Service
internal class MoneySummaryService(private val jdbc: NamedParameterJdbcTemplate) {

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun currentMonth(): MoneySummary {
        val today = LocalDate.now(FINANCE_ZONE)
        val monthStart = today.withDayOfMonth(1)
        // The importer stores booking dates at UTC midnight, without a time of day.
        val dates = mapOf(
            "monthStart" to monthStart.bookingBoundary(),
            "tomorrow" to today.plusDays(1).bookingBoundary()
        )
        val rows = jdbc.query(
            """
            WITH bookings AS (
                SELECT occurred_at, amount, finanzguru_category, finanzguru_internal_transfer
                FROM transactions
                WHERE $FINANZGURU_SOURCE AND occurred_at < :tomorrow
            ), coverage AS (
                SELECT CAST(MAX(occurred_at) AT TIME ZONE 'UTC' AS date) AS data_through
                FROM bookings
            ), categories AS (
                SELECT $SPENDING_CATEGORY AS name,
                       SUM(-amount) AS spending
                FROM bookings
                WHERE occurred_at >= :monthStart AND $ELIGIBLE_SPENDING
                GROUP BY 1
            ), top_categories AS (
                SELECT name, spending, SUM(spending) OVER () AS total
                FROM categories
                ORDER BY spending DESC, name ASC
                LIMIT 5
            )
            SELECT data_through, name, spending, total
            FROM coverage LEFT JOIN top_categories ON TRUE
            ORDER BY spending DESC, name ASC
            """.trimIndent(),
            dates
        ) { row, _ ->
            SpendingRow(
                row.getObject("data_through", LocalDate::class.java),
                row.getString("name"),
                row.getBigDecimal("spending"),
                row.getBigDecimal("total")
            )
        }
        val first = rows.first()
        val dataThrough = first.dataThrough
        val hasMonthData = dataThrough != null && !dataThrough.isBefore(monthStart)

        return MoneySummary(
            month = monthStart.format(DateTimeFormatter.ofPattern("uuuu-MM")),
            currency = "EUR",
            spending = if (hasMonthData) first.total ?: BigDecimal.ZERO else null,
            topCategories = rows.mapNotNull { row ->
                row.name?.let { SpendingCategory(it, checkNotNull(row.spending)) }
            },
            dataThrough = dataThrough,
            stale = dataThrough?.isStaleOn(today),
            reportedBalance = reportedBalance(dates)
        )
    }

    private fun reportedBalance(dates: Map<String, Any>): ReportedBalance? =
        jdbc.query(
            """
            WITH ranked AS (
                SELECT occurred_at, finanzguru_account, finanzguru_reported_balance,
                       DENSE_RANK() OVER (PARTITION BY finanzguru_account ORDER BY occurred_at DESC) AS day_rank
                FROM transactions
                WHERE $FINANZGURU_SOURCE AND occurred_at < :tomorrow
            ), account_balances AS (
                SELECT occurred_at,
                       CASE WHEN COUNT(finanzguru_reported_balance) = COUNT(*)
                            AND MIN(finanzguru_reported_balance) = MAX(finanzguru_reported_balance)
                            THEN MIN(finanzguru_reported_balance) END AS balance
                FROM ranked
                WHERE day_rank = 1
                GROUP BY finanzguru_account, occurred_at
            )
            SELECT SUM(balance) AS total, CAST(MAX(occurred_at) AT TIME ZONE 'UTC' AS date) AS reported_on
            FROM account_balances
            HAVING COUNT(*) > 0 AND COUNT(balance) = COUNT(*) AND MIN(occurred_at) = MAX(occurred_at)
            """.trimIndent(),
            dates
        ) { row, _ ->
            ReportedBalance(row.getBigDecimal("total"), row.getObject("reported_on", LocalDate::class.java))
        }.singleOrNull()

    private data class SpendingRow(
        val dataThrough: LocalDate?,
        val name: String?,
        val spending: BigDecimal?,
        val total: BigDecimal?
    )
}
