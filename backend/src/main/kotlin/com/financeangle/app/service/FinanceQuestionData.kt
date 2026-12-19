package com.financeangle.app.service

import com.financeangle.app.service.ForecastAssessment.Projection
import com.financeangle.app.service.ForecastAssessment.Unavailable
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth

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
            appendLine("Spending comparison")
            if (windows.isEmpty()) {
                appendLine("No elapsed comparison window is available for " +
                    "${describeWindow(comparison.first)} and ${describeWindow(comparison.second)}.")
            }
            periods.forEachIndexed { index, period ->
                val label = when {
                    windows.isEmpty() -> "Completed window"
                    index == 0 -> "First window"
                    else -> "Second window"
                }
                appendLine()
                appendLine(describeSpending(period, label))
            }
            appendLine()
            appendLine("Difference")
            val first = periods.getOrNull(0)?.spending
            val second = periods.getOrNull(1)?.spending
            if (first == null || second == null) {
                appendLine("• Recorded spending difference unavailable for these windows. Import bookings or try another period.")
            } else {
                val difference = first.subtract(second)
                appendLine(
                    when (difference.signum()) {
                        1 -> "• ${euro(difference)} more recorded spending in the first window."
                        -1 -> "• ${euro(difference.abs())} less recorded spending in the first window."
                        else -> "• Recorded spending was equal in both windows."
                    }
                )
                if (difference.signum() != 0) {
                    categoryContributor(periods[0].period, periods[1].period, difference.signum())?.let { category ->
                        val direction = if (difference.signum() > 0) "more" else "less"
                        appendLine("• Largest category contributor: ${category.name} had ${euro(category.amount)} " +
                            "$direction recorded spending in the first window.")
                    }
                }
            }
            appendLine()
            appendLine("Data coverage")
            if (latest != null) appendLine("• Latest imported booking: $latest.")
            if (stale == true) appendLine("• Latest imported booking is stale.")
            append("• Import completeness is unknown.")
        }
        return FinanceAnswer(answer, "EUR", latest, stale, periods)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    fun forecast(today: LocalDate, compareLastMonth: Boolean): FinanceAnswer {
        val month = YearMonth.from(today)
        val currentMonth = BookingPeriod(month.atDay(1), month.atEndOfMonth())
        val cutoff = latestBookingBefore(today)
        val stale = cutoff?.isBefore(today.minusDays(3))
        val current = cutoff?.takeIf { it >= currentMonth.from }
            ?.let { readPeriod(BookingPeriod(currentMonth.from, it)) }
        val historicalMonths = (1L..3L).map(month::minusMonths)
        val lastMonth = historicalMonths.first()
        val prior = if (compareLastMonth) {
            totals(BookingPeriod(lastMonth.atDay(1), lastMonth.atEndOfMonth()), showCategories = false)
        } else null

        val assessment = when {
            cutoff == null -> Unavailable("no EUR bookings have been imported through Berlin yesterday.")
            stale == true -> Unavailable("the cutoff is more than three calendar days old.")
            current == null -> Unavailable("there are no current-month bookings through Berlin yesterday.")
            cutoff.dayOfMonth < 7 -> Unavailable("at least seven elapsed calendar dates are required.")
            !current.hasExternalActivity -> Unavailable("no non-transfer bookings appear in the current prefix.")
            else -> assessRemainders(historicalMonths, cutoff.dayOfMonth, checkNotNull(current.totals.spending))
        }

        val answer = buildString {
            appendLine("Forecast for ${describeWindow(currentMonth)} (EUR).")
            if (cutoff != null) {
                appendLine("• Observation cutoff: $cutoff (latest imported EUR booking through Berlin yesterday).")
            } else {
                appendLine("• No observation cutoff is available.")
            }
            current?.let {
                appendLine()
                appendLine(describeSpending(it.totals, "Current observations"))
            }
            appendLine()
            appendLine("Projection")
            when (assessment) {
                is Unavailable -> appendLine("• Projection unavailable because ${assessment.reason}")
                is Projection -> {
                    appendLine("• Projected recorded spending: ${euro(assessment.median)}.")
                    appendLine("• Illustrative scenarios: ${euro(assessment.minimum)}–${euro(assessment.maximum)}, " +
                        "using the smallest and largest recorded remainders from the preceding three months.")
                    if (historicalMonths.any { it.lengthOfMonth() != month.lengthOfMonth() }) {
                        appendLine("• Month lengths differ, so the historical remainders can cover different numbers of dates.")
                    }
                }
            }
            if (prior != null) {
                appendLine()
                appendLine(describeSpending(prior, "Last month"))
                if (assessment is Projection && prior.spending != null) {
                    appendLine("• ${describeProjectionComparison(assessment, prior.spending)}")
                }
            }
            appendLine()
            appendLine("Limits")
            appendLine("• Import completeness is unknown.")
            appendLine("• The method assumes comparable import scope and similar spending for the remaining dates.")
            append("• It uses recorded debits and has no information about future commitments.")
        }
        return FinanceAnswer(answer, "EUR", cutoff, stale, listOfNotNull(current?.totals, prior))
    }

    private fun assessRemainders(months: List<YearMonth>, elapsed: Int, current: BigDecimal): ForecastAssessment {
        val remainders = mutableListOf<BigDecimal>()
        for (month in months) {
            if (elapsed >= month.lengthOfMonth()) {
                return Unavailable("$month has no dates remaining after day $elapsed.")
            }
            val prefix = readPeriod(BookingPeriod(month.atDay(1), month.atDay(elapsed)))
            val remainder = readPeriod(BookingPeriod(month.atDay(elapsed + 1), month.atEndOfMonth()))
            if (!prefix.hasExternalActivity || !remainder.hasExternalActivity) {
                val part = if (!prefix.hasExternalActivity) "prefix" else "remainder"
                return Unavailable("$month has no non-transfer bookings in its $part.")
            }
            remainders.add(checkNotNull(remainder.totals.spending))
        }
        return Projection.from(current, remainders)
    }

    private fun describeProjectionComparison(projection: Projection, prior: BigDecimal): String {
        if (projection.minimum < prior && projection.maximum > prior) {
            return "The illustrative scenarios span both a decrease and an increase from last month's recorded spending."
        }
        val difference = projection.median - prior
        val comparison = when (difference.signum()) {
            1 -> "The median projection is ${euro(difference)} above last month's recorded spending."
            -1 -> "The median projection is ${euro(difference.abs())} below last month's recorded spending."
            else -> "The median projection equals last month's recorded spending."
        }
        return if ((prior.compareTo(projection.minimum) == 0 || prior.compareTo(projection.maximum) == 0) &&
            projection.minimum.compareTo(projection.maximum) != 0
        ) comparison + "\n• One end of the illustrative range matches last month's recorded spending."
        else comparison
    }

    private fun latestBookingBefore(end: LocalDate): LocalDate? = jdbc.query(
        """
        SELECT CAST(MAX(occurred_at) AT TIME ZONE 'UTC' AS date) AS data_through
        FROM transactions
        WHERE $eurBookings AND occurred_at < :end
        """.trimIndent(),
        mapOf("end" to end.bookingBoundary())
    ) { row, _ -> row.getObject("data_through", LocalDate::class.java) }.single()

    private fun describeSpending(totals: PeriodTotals, label: String): String {
        val window = "$label: ${describeWindow(totals.period)} (EUR)."
        val spending = totals.spending ?: return "$window\n• No imported bookings in this window."
        val observed = "Imported bookings span ${totals.firstBooking} to ${totals.lastBooking}."
        val amount = if (spending.signum() == 0) "No eligible debits recorded." else "Recorded spending: ${euro(spending)}."
        return "$window\n• $amount\n• $observed"
    }

    private fun describeWindow(period: BookingPeriod): String {
        val unit = if (period.days == 1L) "day" else "days"
        return "${period.from} through ${period.through} (${period.days} $unit)"
    }

    private fun euro(amount: BigDecimal): String = "€${amount.setScale(2, RoundingMode.HALF_UP).toPlainString()}"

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
        val totals = readPeriod(period).totals
        return if (showCategories) totals.copy(topSpendingCategories = categories(bounds(period))) else totals
    }

    private data class PeriodRead(val totals: PeriodTotals, val hasExternalActivity: Boolean)

    private fun readPeriod(period: BookingPeriod): PeriodRead = jdbc.query(
        """
        SELECT CAST(MIN(occurred_at) AT TIME ZONE 'UTC' AS date) AS first_booking,
               CAST(MAX(occurred_at) AT TIME ZONE 'UTC' AS date) AS last_booking,
               COUNT(CASE WHEN $EXTERNAL_BOOKING THEN 1 END) AS external_bookings,
               COALESCE(SUM(CASE WHEN amount > 0 AND $EXTERNAL_BOOKING THEN amount END), 0) AS income,
               COALESCE(SUM(CASE WHEN $spendingDebit THEN -amount END), 0) AS spending
        FROM transactions
        WHERE $withinPeriod
        """.trimIndent(),
        bounds(period)
    ) { row, _ ->
        val first = row.getObject("first_booking", LocalDate::class.java)
        val income = row.getBigDecimal("income").takeIf { first != null }
        val spending = row.getBigDecimal("spending").takeIf { first != null }
        PeriodRead(
            PeriodTotals(
                period, first, row.getObject("last_booking", LocalDate::class.java),
                income, spending, income?.subtract(checkNotNull(spending)), null
            ),
            row.getLong("external_bookings") > 0
        )
    }.single()

    private fun bounds(period: BookingPeriod, suffix: String = "") = mapOf(
        "start$suffix" to period.from.bookingBoundary(),
        "end$suffix" to period.through.plusDays(1).bookingBoundary()
    )

    private fun categoryContributor(first: BookingPeriod, second: BookingPeriod, direction: Int): SpendingCategory? =
        jdbc.query(
            """
            SELECT LEFT(category_name, 80) AS display_name, ABS(delta) AS spending
            FROM (
                SELECT category_name, SUM(contribution) AS delta
                FROM (
                    SELECT $SPENDING_CATEGORY AS category_name, -amount AS contribution
                    FROM transactions WHERE $withinPeriod AND $spendingDebit
                    UNION ALL
                    SELECT $SPENDING_CATEGORY AS category_name, amount AS contribution
                    FROM transactions WHERE $eurBookings AND occurred_at >= :start2 AND occurred_at < :end2
                        AND $spendingDebit
                ) AS contributions
                GROUP BY category_name
            ) AS deltas
            WHERE delta * :direction > 0
            ORDER BY ABS(delta) DESC, category_name ASC
            LIMIT 1
            """.trimIndent(),
            bounds(first) + bounds(second, "2") + ("direction" to direction)
        ) { row, _ ->
            val label = row.getString("display_name").map { if (it.isISOControl()) ' ' else it }.joinToString("")
            SpendingCategory(label, row.getBigDecimal("spending"))
        }.singleOrNull()

    private fun categories(dates: Map<String, Any>): List<SpendingCategory> = jdbc.query(
        """
        SELECT LEFT(category_name, 80) AS display_name, spending
        FROM (
            SELECT $SPENDING_CATEGORY AS category_name, SUM(-amount) AS spending
            FROM transactions
            WHERE $withinPeriod AND $spendingDebit
            GROUP BY $SPENDING_CATEGORY
        ) AS categories
        ORDER BY spending DESC, category_name ASC
        LIMIT 10
        """.trimIndent(),
        dates
    ) { row, _ -> SpendingCategory(row.getString("display_name"), row.getBigDecimal("spending")) }

    private companion object {
        const val eurBookings = "$FINANZGURU_SOURCE AND finanzguru_currency = 'EUR'"
        const val spendingDebit = "amount < 0 AND $EXTERNAL_BOOKING"
        const val withinPeriod = "$eurBookings AND occurred_at >= :start AND occurred_at < :end"
    }
}
