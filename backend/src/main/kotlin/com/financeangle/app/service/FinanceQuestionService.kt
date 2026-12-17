package com.financeangle.app.service

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.financeangle.app.ai.FinanceQuestionModel
import jakarta.annotation.PreDestroy
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeParseException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class FinanceQuestionError(val status: HttpStatus, message: String) : RuntimeException(message)

internal data class FinanceRead(val periods: List<BookingPeriod>, val showCategories: Boolean)

@Service
internal class FinanceQuestionService(
    private val models: ObjectProvider<FinanceQuestionModel>,
    private val data: FinanceQuestionData,
    json: ObjectMapper,
    @Value("\${finance-angle.finance-ask.model-timeout-ms:30000}") private val timeoutMs: Long
) {
    private val modelReader = json.reader()
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)

    // A caller can receive the previous result before the worker reaches the queue again.
    private val executor = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(1))

    @PreDestroy
    fun shutdown() {
        executor.shutdownNow()
    }

    fun ask(question: String, startedAt: Long): FinanceAnswer {
        val deadline = startedAt + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(1, 30_000))
        val today = LocalDate.now(FINANCE_ZONE)
        val model = models.getIfAvailable()
            ?: throw FinanceQuestionError(HttpStatus.SERVICE_UNAVAILABLE, "Financial question model is disabled.")
        val task = try {
            executor.submit<FinanceAnswer> {
                if (deadline - System.nanoTime() <= 0) timedOut()
                val read = parseRead(model.selectRead(question, today), today)
                if (Thread.currentThread().isInterrupted || deadline - System.nanoTime() <= 0) timedOut()
                data.answer(read, today)
            }
        } catch (_: RejectedExecutionException) {
            throw FinanceQuestionError(HttpStatus.SERVICE_UNAVAILABLE, "Financial question model is busy.")
        }
        try {
            return task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            task.cancel(true)
            timedOut()
        } catch (error: ExecutionException) {
            (error.cause as? FinanceQuestionError)?.let { throw it }
            throw FinanceQuestionError(HttpStatus.BAD_GATEWAY, "Financial question model failed.")
        } catch (_: InterruptedException) {
            task.cancel(true)
            Thread.currentThread().interrupt()
            throw FinanceQuestionError(HttpStatus.SERVICE_UNAVAILABLE, "Financial question request interrupted.")
        }
    }

    private fun timedOut(): Nothing =
        throw FinanceQuestionError(HttpStatus.GATEWAY_TIMEOUT, "Financial question model timed out.")

    private fun parseRead(raw: String, today: LocalDate): FinanceRead {
        if (raw.length > 512) invalidRead()
        val plan = try {
            modelReader.readTree(raw)
        } catch (_: JsonProcessingException) {
            invalidRead()
        }
        if (!plan.isObject || plan.fieldNames().asSequence().any { it !in planFields }) invalidRead()

        val tool = plan["tool"]?.takeIf(JsonNode::isTextual)?.textValue() ?: invalidRead()
        val current = YearMonth.from(today)
        val month = month(plan, "month", current)
        val compareMonth = month(plan, "compareMonth", current)
        if ((tool == "CURRENT_SUMMARY" || tool == "UNSUPPORTED") && month != null) invalidRead()
        if (tool != "COMPARE_PERIODS" && compareMonth != null) invalidRead()

        val target = month ?: current
        val through = minOf(target.atEndOfMonth(), today)
        return when (tool) {
            "CURRENT_SUMMARY", "CATEGORY_TOTALS" -> FinanceRead(listOf(BookingPeriod(target.atDay(1), through)), true)
            "MONTHLY_CASH_FLOW" -> FinanceRead(listOf(BookingPeriod(target.atDay(1), through)), false)
            "COMPARE_PERIODS" -> {
                val previous = compareMonth ?: target.minusMonths(1)
                if (previous >= target || previous < current.minusMonths(119)) invalidRead()
                val days = minOf(through.dayOfMonth, previous.lengthOfMonth())
                FinanceRead(
                    listOf(
                        BookingPeriod(target.atDay(1), target.atDay(days)),
                        BookingPeriod(previous.atDay(1), previous.atDay(days))
                    ),
                    true
                )
            }
            "UNSUPPORTED" -> throw FinanceQuestionError(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "Supported questions cover monthly spending, income, cash flow, spending categories, and period comparisons in EUR."
            )
            else -> invalidRead()
        }
    }

    private fun month(plan: JsonNode, field: String, current: YearMonth): YearMonth? {
        val node = plan[field]?.takeUnless(JsonNode::isNull) ?: return null
        val value = node.textValue()?.takeIf(monthFormat::matches) ?: invalidRead()
        val parsed = try {
            YearMonth.parse(value)
        } catch (_: DateTimeParseException) {
            invalidRead()
        }
        if (parsed > current || parsed < current.minusMonths(119)) invalidRead()
        return parsed
    }

    private fun invalidRead(): Nothing =
        throw FinanceQuestionError(HttpStatus.BAD_GATEWAY, "Financial question model returned an invalid read.")

    private companion object {
        val planFields = setOf("tool", "month", "compareMonth")
        val monthFormat = Regex("[0-9]{4}-[0-9]{2}")
    }
}
