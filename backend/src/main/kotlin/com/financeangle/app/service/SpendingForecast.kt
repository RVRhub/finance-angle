package com.financeangle.app.service

import java.math.BigDecimal

internal enum class ForecastRequest {
    CURRENT_MONTH, COMPARE_LAST_MONTH, CLARIFY;

    companion object {
        private const val command = "(?:forecast|project|estimate|predict)"
        private const val spending = "(?:my )?(?:recorded )?spending"
        private const val question = "(?:what (?:will|might) (?:my )?spending be|how much (?:will|might) i spend)"
        private val estimate = Regex(
            "$command $spending (?:for |in )?this month|" +
                "$command this month's (?:recorded )?spending|$question this month"
        )
        private val compare = Regex(
            "will i spend (?:more|less) (?:in )?this month than (?:in )?(?:last|(?:the )?previous) month"
        )
        private val forecastStart = Regex(
            "^(?:$command (?:$spending|(?:this|next|last) month's (?:recorded )?spending)|" +
                "$question|will i spend (?:more|less))\\b"
        )

        fun parse(question: String): ForecastRequest? {
            val text = question.normalizedQuestion()
            return when {
                compare.matches(text) -> COMPARE_LAST_MONTH
                estimate.matches(text) -> CURRENT_MONTH
                forecastStart.containsMatchIn(text) -> CLARIFY
                else -> null
            }
        }
    }
}

internal sealed interface ForecastAssessment {
    data class Unavailable(val reason: String) : ForecastAssessment

    data class Projection(
        val median: BigDecimal,
        val minimum: BigDecimal,
        val maximum: BigDecimal
    ) : ForecastAssessment {
        companion object {
            fun from(current: BigDecimal, remainders: List<BigDecimal>): Projection {
                val (smallest, middle, largest) = remainders.sorted()
                return Projection(current + middle, current + smallest, current + largest)
            }
        }
    }
}
