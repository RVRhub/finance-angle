package com.financeangle.app.service

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate

internal data class BookingPeriod(val from: LocalDate, val through: LocalDate)

internal data class PeriodTotals(
    val period: BookingPeriod,
    val firstBooking: LocalDate?,
    val lastBooking: LocalDate?,
    val income: BigDecimal?,
    val spending: BigDecimal?,
    val netCashFlow: BigDecimal?,
    val topSpendingCategories: List<SpendingCategory>?
)

internal data class FinanceAnswer(
    val answer: String,
    val currency: String,
    val dataThrough: LocalDate?,
    val stale: Boolean?,
    val periods: List<PeriodTotals>
)

@Service
internal class FinanceQuestionData(private val jdbc: NamedParameterJdbcTemplate) {

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    fun answer(read: FinanceRead, today: LocalDate): FinanceAnswer {
        val dataThrough = latestBookingBefore(today.plusDays(1))
        val periods = read.periods.map { totals(it, read.showCategories) }
        val stale = dataThrough?.isStaleOn(today)
        val coverage = when {
            dataThrough == null -> "No EUR Finanzguru bookings have been imported."
            stale == true -> "Latest imported booking: $dataThrough. Imports are stale."
            else -> "Latest imported booking: $dataThrough."
        }
        return FinanceAnswer(
            answer = periods.joinToString(" ", postfix = " $coverage", transform = ::describe),
            currency = "EUR",
            dataThrough = dataThrough,
            stale = stale,
            periods = periods
        )
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    fun compare(comparison: ComparisonRequest.Windows, today: LocalDate): FinanceAnswer {
        val latest = latestBookingBefore(today.plusDays(1))
        val cutoff = if (comparison.inProgress(today) && latest == today) latestBookingBefore(today) else latest
        val windows = comparison.resolve(today, cutoff)
        val periods = windows.map { totals(it, showCategories = false) }.ifEmpty {
            // Report completed observations even when there is no shared elapsed window.
            listOf(comparison.first, comparison.second)
                .filter { it.through < today }
                .map { totals(it, showCategories = false) }
                .filter { it.firstBooking != null }
        }
        val stale = latest?.isStaleOn(today)
        val answer = buildString {
            if (windows.isEmpty()) {
                append("No elapsed comparison window is available for ")
                append("${describeWindow(comparison.first)} and ${describeWindow(comparison.second)}. ")
            }
            periods.forEach { append(describeSpending(it)).append(' ') }
            val first = periods.getOrNull(0)?.spending
            val second = periods.getOrNull(1)?.spending
            if (first == null || second == null) {
                append("Recorded spending difference unavailable for these windows. ")
            } else {
                val difference = first.subtract(second)
                append(
                    when (difference.signum()) {
                        1 -> "${euro(difference)} more recorded spending in the first window. "
                        -1 -> "${euro(difference.abs())} less recorded spending in the first window. "
                        else -> "Recorded spending was equal in both windows. "
                    }
                )
            }
            if (latest != null) append("Latest imported booking: $latest. ")
            if (stale == true) append("Latest imported booking is stale. ")
            append("Import completeness is unknown.")
        }
        return FinanceAnswer(answer, "EUR", latest, stale, periods)
    }

    private fun latestBookingBefore(end: LocalDate): LocalDate? = jdbc.query(
        """
        SELECT CAST(MAX(occurred_at) AT TIME ZONE 'UTC' AS date) AS data_through
        FROM transactions
        WHERE $eurBookings AND occurred_at < :end
        """.trimIndent(),
        mapOf("end" to end.bookingBoundary())
    ) { row, _ -> row.getObject("data_through", LocalDate::class.java) }.single()

    private fun describeSpending(totals: PeriodTotals): String {
        val window = "${describeWindow(totals.period)} (EUR)."
        val spending = totals.spending ?: return "$window No imported bookings in this window."
        val observed = "Imported bookings span ${totals.firstBooking} to ${totals.lastBooking}."
        val amount = if (spending.signum() == 0) "No eligible debits recorded." else "Recorded spending: ${euro(spending)}."
        return "$window $amount $observed"
    }

    private fun describeWindow(period: BookingPeriod): String {
        val unit = if (period.days == 1L) "day" else "days"
        return "${period.from} through ${period.through} (${period.days} $unit)"
    }

    private fun euro(amount: BigDecimal): String = "€${amount.setScale(2).toPlainString()}"

    private fun describe(totals: PeriodTotals): String {
        val period = totals.period
        val prefix = "${period.from} through ${period.through} (EUR)."
        if (totals.firstBooking == null) return "$prefix No imported bookings in this period."

        val amounts = "$prefix Imported bookings span ${totals.firstBooking} to ${totals.lastBooking}. " +
            "Income ${totals.income}, spending ${totals.spending}, net cash flow ${totals.netCashFlow}."
        val categories = totals.topSpendingCategories.orEmpty()
        if (categories.isEmpty()) return amounts
        return amounts + categories.joinToString(", ", " Top spending categories: ", ".") {
            "${it.name} (${it.amount})"
        }
    }

    private fun totals(period: BookingPeriod, showCategories: Boolean): PeriodTotals {
        val dates = mapOf(
            "start" to period.from.bookingBoundary(),
            "end" to period.through.plusDays(1).bookingBoundary()
        )
        return jdbc.query(
            """
            SELECT CAST(MIN(occurred_at) AT TIME ZONE 'UTC' AS date) AS first_booking,
                   CAST(MAX(occurred_at) AT TIME ZONE 'UTC' AS date) AS last_booking,
                   COALESCE(SUM(CASE WHEN amount > 0 AND $EXTERNAL_BOOKING THEN amount END), 0) AS income,
                   COALESCE(SUM(CASE WHEN amount < 0 AND $EXTERNAL_BOOKING THEN -amount END), 0) AS spending
            FROM transactions
            WHERE $withinPeriod
            """.trimIndent(),
            dates
        ) { row, _ ->
            val first = row.getObject("first_booking", LocalDate::class.java)
            val income = row.getBigDecimal("income").takeIf { first != null }
            val spending = row.getBigDecimal("spending").takeIf { first != null }
            PeriodTotals(
                period, first, row.getObject("last_booking", LocalDate::class.java),
                income, spending, income?.subtract(checkNotNull(spending)), null
            )
        }.single().let { totals ->
            if (showCategories) totals.copy(topSpendingCategories = categories(dates)) else totals
        }
    }

    private fun categories(dates: Map<String, Any>): List<SpendingCategory> = jdbc.query(
        """
        SELECT LEFT(category_name, 80) AS display_name, spending
        FROM (
            SELECT $SPENDING_CATEGORY AS category_name, SUM(-amount) AS spending
            FROM transactions
            WHERE $withinPeriod AND amount < 0 AND $EXTERNAL_BOOKING
            GROUP BY $SPENDING_CATEGORY
        ) AS categories
        ORDER BY spending DESC, category_name ASC
        LIMIT 10
        """.trimIndent(),
        dates
    ) { row, _ -> SpendingCategory(row.getString("display_name"), row.getBigDecimal("spending")) }

    private companion object {
        const val eurBookings = "$FINANZGURU_SOURCE AND finanzguru_currency = 'EUR'"
        const val withinPeriod = "$eurBookings AND occurred_at >= :start AND occurred_at < :end"
    }
}
