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
import java.time.Clock
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeParseException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class FinanceQuestionError(val status: HttpStatus, message: String) : RuntimeException(message)

internal fun financeQuestionTimedOut(): Nothing =
    throw FinanceQuestionError(HttpStatus.GATEWAY_TIMEOUT, "Financial question model timed out.")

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

    private val active = AtomicBoolean()
    // The queue is only for handing off after the previous question finishes.
    private val executor = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(1))

    @PreDestroy
    fun shutdown() {
        executor.shutdownNow()
    }

    fun ask(question: String, startedAt: Long, clock: Clock = Clock.systemUTC()): FinanceAnswer {
        val deadline = startedAt + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(1, 30_000))
        val today = LocalDate.now(clock.withZone(FINANCE_ZONE))
        val forecast = ForecastRequest.parse(question)
        val comparison = if (forecast == null) ComparisonRequest.parse(question, today) else null
        val model = if (forecast == null && comparison == null) {
            models.getIfAvailable()
                ?: throw FinanceQuestionError(HttpStatus.SERVICE_UNAVAILABLE, "Financial question model is disabled.")
        } else {
            null
        }
        if (deadline - System.nanoTime() <= 0) financeQuestionTimedOut()
        if (!active.compareAndSet(false, true)) {
            throw FinanceQuestionError(HttpStatus.SERVICE_UNAVAILABLE, "Financial question model is busy.")
        }
        val finished = CountDownLatch(1)
        val task = FutureTask(Callable {
            if (deadline - System.nanoTime() <= 0) financeQuestionTimedOut()
            when {
                forecast == ForecastRequest.CLARIFY -> FinanceAnswer(
                    "Specify a current-month spending forecast. For example, will I spend more this month than last month?",
                    "EUR", null, null, emptyList()
                )
                forecast != null -> data.forecast(today, compareLastMonth = forecast == ForecastRequest.COMPARE_LAST_MONTH)
                comparison is ComparisonRequest.Windows -> data.compare(comparison, today)
                comparison == ComparisonRequest.Clarify -> FinanceAnswer(
                    "Specify two weekly, monthly or dated spending windows. " +
                        "For example, compare this week with last week, or compare 2026-10-05..2026-10-11 " +
                        "with 2026-10-12..2026-10-18.",
                    "EUR", null, null, emptyList()
                )
                comparison == ComparisonRequest.ClarifyYears -> FinanceAnswer(
                    "Specify the year for each named month. For example, compare October 2026 with September 2026.",
                    "EUR", null, null, emptyList()
                )
                else -> {
                    val read = parseRead(checkNotNull(model).selectRead(question, today, deadline), today)
                    if (Thread.currentThread().isInterrupted || deadline - System.nanoTime() <= 0) financeQuestionTimedOut()
                    data.answer(read, today)
                }
            }
        })
        try {
            executor.execute {
                // Cancellation can complete the future before the worker actually stops.
                try {
                    task.run()
                } finally {
                    active.set(false)
                    finished.countDown()
                }
            }
        } catch (_: RejectedExecutionException) {
            active.set(false)
            throw FinanceQuestionError(HttpStatus.SERVICE_UNAVAILABLE, "Financial question model is busy.")
        }
        try {
            if (!finished.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ||
                deadline - System.nanoTime() <= 0
            ) {
                task.cancel(true)
                financeQuestionTimedOut()
            }
            return task.get()
        } catch (error: ExecutionException) {
            (error.cause as? FinanceQuestionError)?.let { throw it }
            val message = when {
                forecast != null -> "Financial forecast failed."
                comparison != null -> "Financial comparison failed."
                else -> "Financial question model failed."
            }
            throw FinanceQuestionError(HttpStatus.BAD_GATEWAY, message)
        } catch (_: InterruptedException) {
            task.cancel(true)
            Thread.currentThread().interrupt()
            throw FinanceQuestionError(HttpStatus.SERVICE_UNAVAILABLE, "Financial question request interrupted.")
        }
    }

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
