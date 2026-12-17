package com.financeangle.app.ai

import com.financeangle.app.service.model.InsightContext
import java.time.LocalDate

interface AiClient {
    fun generateRecommendations(context: InsightContext): List<String>
}

// A question model receives only the question and calendar context. It selects a read as JSON.
internal fun interface FinanceQuestionModel {
    fun selectRead(question: String, today: LocalDate, deadlineNanos: Long): String
}
