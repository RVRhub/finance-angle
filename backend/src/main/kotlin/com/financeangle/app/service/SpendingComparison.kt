package com.financeangle.app.service

import java.time.DateTimeException
import java.time.DayOfWeek.MONDAY
import java.time.LocalDate
import java.time.Month
import java.time.YearMonth
import java.time.temporal.ChronoUnit.DAYS
import java.time.temporal.TemporalAdjusters.previousOrSame
import java.util.Locale

internal val BookingPeriod.days: Long
    get() = DAYS.between(from, through) + 1

private val whitespace = Regex("\\s+")

internal fun String.normalizedQuestion(): String =
    trim().trimEnd('?', '.').lowercase(Locale.ROOT).replace(whitespace, " ")

internal sealed interface ComparisonRequest {
    data object Clarify : ComparisonRequest
    data object ClarifyYears : ComparisonRequest

    data class Windows(
        val first: BookingPeriod,
        val second: BookingPeriod,
        private val calendarMonths: Boolean
    ) : ComparisonRequest {
        fun inProgress(today: LocalDate): Boolean = first.through >= today || second.through >= today

        fun resolve(today: LocalDate, cutoff: LocalDate?): List<BookingPeriod> {
            if (!inProgress(today) && calendarMonths) return listOf(first, second)
            val windows = listOf(first, second)
            val days = windows.minOf { window ->
                if (window.through < today) window.days
                else if (cutoff == null) 0
                else minOf(window.days, DAYS.between(window.from, cutoff) + 1)
            }
            if (days <= 0) return emptyList()
            return windows.map { BookingPeriod(it.from, it.from.plusDays(days - 1)) }
        }
    }

    companion object {
        private const val isoDate = "[0-9]{4}-[0-9]{2}-[0-9]{2}"
        private const val isoMonth = "[0-9]{4}-[0-9]{2}"
        private val yearMonth = Regex(isoMonth)
        private const val relative = "(?:this|last|previous) (?:week|month)"
        private val months = Month.entries.flatMap { month ->
            val name = month.name.lowercase(Locale.ROOT)
            listOf(name to month, name.take(3) to month)
        }.toMap()
        private val monthName = "(?:${months.keys.joinToString("|")})"
        private val namedMonth = Regex("($monthName) ([0-9]{4})")
        private val monthDays = Regex("($monthName) ([0-9]{1,2}) *[-–—] *([0-9]{1,2}), ([0-9]{4})")
        private val isoRange = Regex("(?:from )?($isoDate)(?: *[–—] *| *\\.\\. *| (?:to|through) )($isoDate)")
        private val weekOf = Regex("week of ($isoDate)")
        private val monthOf = Regex("month of ($isoDate)")
        private val period = "(?:$relative|week of $isoDate|month of $isoDate|" +
            "${isoRange.pattern}|${monthDays.pattern}|${namedMonth.pattern}|$isoMonth|$monthName)"
        private const val trailingFilter = "(?: for (?<filter>.+))?"
        private val command = Regex(
            "compare (?:(?:my )?spending (?:(?:for|in) )?)?(?<first>$period)" +
                " (?:to|with|and|versus|vs\\.?) (?<second>$period)$trailingFilter"
        )
        private const val spendingQuestion = "(?:did i spend (?:more|less)|how much (?:more|less) did i spend)"
        private val question = Regex(
            "$spendingQuestion (?:in )?(?<first>$period) than (?:in )?(?<second>$period)$trailingFilter"
        )
        private val periodStart = "(?:(?:this|last|previous) (?:week|month|quarter|year)\\b|" +
            "(?:week|month) of\\b|(?:from )?[0-9]{4}-|$monthName [0-9])"
        private val comparisonStart = Regex(
            "^(?:compare(?: (?:my )?spending)?$|compare (?:weekly|monthly|custom) spending$|" +
                "compare (?:(?:my )?spending (?:(?:for|in) )?)?$periodStart|" +
                "$spendingQuestion(?:$| (?:in )?$periodStart))"
        )
        private val observation = Regex("what drove spending (?:higher|lower|up|down) (?:in )?this (week|month)")
        private val observationStart = Regex("^what drove spending (?:higher|lower|up|down)\\b")

        fun parse(input: String, today: LocalDate): ComparisonRequest? {
            val normalized = input.normalizedQuestion()
            val text = observation.matchEntire(normalized)?.let { match ->
                val unit = match.groupValues[1]
                "compare this $unit to last $unit"
            } ?: normalized
            val match = command.matchEntire(text) ?: question.matchEntire(text)
                ?: return Clarify.takeIf { comparisonStart.containsMatchIn(text) || observationStart.containsMatchIn(text) }
            if (match.groups["filter"] != null) return null
            val firstText = checkNotNull(match.groups["first"]).value
            val secondText = checkNotNull(match.groups["second"]).value
            if (firstText in months || secondText in months) return ClarifyYears
            val first = parsePeriod(firstText, today) ?: return Clarify
            val second = parsePeriod(secondText, today) ?: return Clarify
            val earliest = YearMonth.from(today).minusMonths(119).atDay(1)
            val windows = listOf(first.window, second.window)
            if (windows.any { it.from < earliest || it.from > today || it.days !in 1..366 }) return Clarify
            return Windows(first.window, second.window, first.calendarMonth && second.calendarMonth)
        }

        private data class Selection(val window: BookingPeriod, val calendarMonth: Boolean = false)

        private fun parsePeriod(text: String, today: LocalDate): Selection? = try {
            when {
                text.endsWith(" week") -> Selection(week(today.minusWeeks(if (text == "this week") 0 else 1)))
                text.endsWith(" month") -> month(YearMonth.from(today).minusMonths(if (text == "this month") 0 else 1))
                weekOf.matches(text) -> Selection(week(LocalDate.parse(text.removePrefix("week of "))))
                monthOf.matches(text) -> month(YearMonth.from(LocalDate.parse(text.removePrefix("month of "))))
                yearMonth.matches(text) -> month(YearMonth.parse(text))
                else -> namedMonth.matchEntire(text)?.destructured?.let { (name, year) ->
                    month(YearMonth.of(year.toInt(), months.getValue(name)))
                } ?: monthDays.matchEntire(text)?.destructured?.let { (name, from, through, year) ->
                    val calendarMonth = YearMonth.of(year.toInt(), months.getValue(name))
                    Selection(BookingPeriod(calendarMonth.atDay(from.toInt()), calendarMonth.atDay(through.toInt())))
                } ?: isoRange.matchEntire(text)?.destructured?.let { (from, through) ->
                    Selection(BookingPeriod(LocalDate.parse(from), LocalDate.parse(through)))
                }
            }
        } catch (_: DateTimeException) {
            null
        }

        private fun week(date: LocalDate): BookingPeriod {
            val monday = date.with(previousOrSame(MONDAY))
            return BookingPeriod(monday, monday.plusDays(6))
        }

        private fun month(value: YearMonth) = Selection(BookingPeriod(value.atDay(1), value.atEndOfMonth()), calendarMonth = true)
    }
}
