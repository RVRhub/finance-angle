package com.financeangle.app.service

import org.springframework.context.ApplicationEventPublisher
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters.previousOrSame

internal data class BudgetAlert(val text: String)

@Service
internal class BudgetService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val events: ApplicationEventPublisher,
    private val telegram: BudgetTelegram
) {
    @Transactional(timeout = 5)
    fun answer(question: String, today: LocalDate = LocalDate.now(FINANCE_ZONE)): FinanceAnswer {
        val words = question.split(whitespace)
        if (words.size == 1) {
            val snapshot = snapshot(today)
            val text = limits().entries.joinToString("\n\n") { (cadence, limit) ->
                describe(cadence, today, limit, snapshot.spending.getValue(cadence))
            }
            return reply("$text\n\n${coverage(snapshot.latest, today)}", today, snapshot.latest)
        }

        val confirmed = words.getOrNull(1).equals("confirm", ignoreCase = true)
        val args = words.drop(if (confirmed) 2 else 1)
        val cadence = Cadence.entries.firstOrNull { it.name.equals(args.firstOrNull(), ignoreCase = true) }
        val amount = args.getOrNull(1)?.takeIf(amountFormat::matches)?.toBigDecimal()?.setScale(2)
        if (args.size != 2 || cadence == null || amount == null || amount.signum() <= 0) {
            return reply(
                "Use /finance budget to view limits, or /finance budget week|month AMOUNT to preview a change. " +
                    "Enter a positive EUR amount with up to two decimal places.", today
            )
        }

        val label = cadence.label
        if (!confirmed) {
            return reply(
                "$label limit proposed: ${euro(amount)}.\n" +
                    "To apply it, send /finance budget confirm ${cadence.name.lowercase()} ${amount.toPlainString()}.",
                today
            )
        }

        jdbc.update("UPDATE spending_limit SET amount_eur = :amount WHERE cadence = :cadence",
            mapOf("amount" to amount, "cadence" to cadence.name))
        return reply("$label limit set to ${euro(amount)}.", today)
    }

    // Runs inside the import transaction. The ordered row locks serialize concurrent evaluations.
    fun evaluateAfterImport(today: LocalDate = LocalDate.now(FINANCE_ZONE)) {
        if (!telegram.configured) return
        val limits = limits(lock = true).filterValues { it != null }
        if (limits.isEmpty()) return
        val snapshot = snapshot(today)
        val latest = snapshot.latest ?: return
        if (latest.isStaleOn(today)) return

        for ((cadence, storedLimit) in limits) {
            val limit = checkNotNull(storedLimit)
            val spent = snapshot.spending.getValue(cadence) ?: continue
            if (spent < limit.multiply(warningFraction)) continue

            val periodStart = cadence.period(today).from
            val newWarning = claim(cadence, periodStart, 80)
            val reached = spent >= limit
            val newReached = reached && claim(cadence, periodStart, 100)
            val headline = when {
                newReached -> "${cadence.label} spending limit reached"
                newWarning && !reached -> "${cadence.label} spending reached 80% of the limit"
                else -> continue
            }
            events.publishEvent(BudgetAlert(
                "$headline\n\n${describe(cadence, today, limit, spent)}\n\n${coverage(latest, today)}"
            ))
        }
    }

    private fun limits(lock: Boolean = false): Map<Cadence, BigDecimal?> {
        val lockingClause = if (lock) " FOR UPDATE" else ""
        val stored = jdbc.query(
            "SELECT cadence, amount_eur FROM spending_limit ORDER BY cadence$lockingClause"
        ) { row, _ -> Cadence.valueOf(row.getString("cadence")) to row.getBigDecimal("amount_eur") }.toMap()
        return Cadence.entries.associateWith { stored[it] }
    }

    private fun snapshot(today: LocalDate): Snapshot = jdbc.query(
        """
        SELECT CAST(MAX(occurred_at) AT TIME ZONE 'UTC' AS date) AS latest,
            SUM(CASE WHEN occurred_at >= :week AND $ELIGIBLE_SPENDING THEN -amount END) AS weekly,
            SUM(CASE WHEN occurred_at >= :month AND $ELIGIBLE_SPENDING THEN -amount END) AS monthly
        FROM transactions
        WHERE $FINANZGURU_SOURCE AND finanzguru_currency = 'EUR' AND occurred_at < :tomorrow
        """.trimIndent(),
        mapOf(
            "week" to Cadence.WEEK.period(today).from.bookingBoundary(),
            "month" to Cadence.MONTH.period(today).from.bookingBoundary(),
            "tomorrow" to today.plusDays(1).bookingBoundary()
        )
    ) { row, _ ->
        val latest = row.getObject("latest", LocalDate::class.java)
        val spending = Cadence.entries.associateWith { cadence ->
            if (latest != null && latest >= cadence.period(today).from) {
                row.getBigDecimal(cadence.column) ?: BigDecimal.ZERO
            } else null
        }
        Snapshot(latest, spending)
    }.single()

    private fun claim(cadence: Cadence, periodStart: LocalDate, threshold: Int): Boolean = jdbc.update(
        """
        INSERT INTO spending_limit_alert (cadence, period_start, threshold)
        VALUES (:cadence, :period, :threshold)
        ON CONFLICT DO NOTHING
        """.trimIndent(),
        mapOf("cadence" to cadence.name, "period" to periodStart, "threshold" to threshold)
    ) == 1

    private fun describe(cadence: Cadence, today: LocalDate, limit: BigDecimal?, spent: BigDecimal?): String {
        val period = cadence.period(today)
        val remaining = if (limit == null || spent == null) null else limit.subtract(spent)
        return "${cadence.label} budget · ${period.from} through ${period.through} (Europe/Berlin)\n" +
            "• Limit: ${limit?.let(::euro) ?: "not configured"}\n" +
            "• Recorded spending: ${spent?.let(::euro) ?: "unavailable (no bookings in this period)"}\n" +
            "• Remaining allowance: ${remaining?.let(::euro) ?: "unavailable"}"
    }

    private fun coverage(latest: LocalDate?, today: LocalDate): String {
        val date = latest?.toString() ?: "unavailable"
        val freshness = if (latest?.isStaleOn(today) == true) " Imports are stale." else ""
        return "Latest imported booking: $date.$freshness\nImport completeness is unknown. Alerts are evaluated after CSV uploads."
    }

    private fun reply(text: String, today: LocalDate, latest: LocalDate? = null) =
        FinanceAnswer(text, "EUR", latest, latest?.isStaleOn(today), emptyList())

    private fun euro(amount: BigDecimal): String = if (amount.signum() < 0) {
        "-€${amount.abs().setScale(2).toPlainString()}"
    } else "€${amount.setScale(2).toPlainString()}"

    private data class Snapshot(val latest: LocalDate?, val spending: Map<Cadence, BigDecimal?>)

    private enum class Cadence(val label: String, val column: String) {
        WEEK("Weekly", "weekly"), MONTH("Monthly", "monthly");

        fun period(today: LocalDate): BookingPeriod = when (this) {
            WEEK -> today.with(previousOrSame(DayOfWeek.MONDAY)).let { BookingPeriod(it, it.plusDays(6)) }
            MONTH -> today.withDayOfMonth(1).let { BookingPeriod(it, it.plusMonths(1).minusDays(1)) }
        }
    }

    companion object {
        fun handles(question: String): Boolean = question.split(whitespace, limit = 2).first().equals("budget", ignoreCase = true)

        private val whitespace = Regex("\\s+")
        private val amountFormat = Regex("[0-9]{1,17}(?:\\.[0-9]{1,2})?")
        private val warningFraction = BigDecimal("0.80")
    }
}
