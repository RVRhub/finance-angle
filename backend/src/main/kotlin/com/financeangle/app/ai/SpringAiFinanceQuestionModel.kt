package com.financeangle.app.ai

import com.financeangle.app.service.FinanceQuestionError
import com.financeangle.app.service.financeQuestionTimedOut
import jakarta.annotation.PreDestroy
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase
import org.apache.hc.client5.http.config.ConnectionConfig
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.client5.http.impl.classic.HttpClients
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder
import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.util.Timeout
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.openai.OpenAiChatModel
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.openai.api.OpenAiApi
import org.springframework.ai.openai.api.ResponseFormat
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.io.ClassPathResource
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.client.ClientHttpResponse
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory
import org.springframework.retry.support.RetryTemplate
import org.springframework.web.client.ResponseErrorHandler
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import java.math.BigDecimal
import java.net.SocketTimeoutException
import java.net.URI
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("finance-angle.finance-ask.model-enabled", havingValue = "true")
internal class FinanceQuestionModelConfiguration {
    @Bean
    fun springAiFinanceQuestionModel(
        usage: FinanceQuestionUsage,
        @Value("\${finance-angle.finance-ask.openai-api-key:}") key: String
    ) = SpringAiFinanceQuestionModel(usage, key)
}

internal class SpringAiFinanceQuestionModel(
    private val usage: FinanceQuestionUsage,
    key: String,
    baseUrl: String = "https://api.openai.com",
    private val requestTimeout: Duration = Duration.ofSeconds(20)
) : FinanceQuestionModel {
    private class Exchange(val deadlineNanos: Long) {
        var cancellation: ScheduledFuture<*>? = null
    }

    private val currentExchange = ThreadLocal<Exchange>()
    private val timer = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val http = HttpClients.custom()
        .setConnectionManager(
            PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(2)).build())
                .build()
        )
        .disableAutomaticRetries()
        .disableRedirectHandling()
        .disableCookieManagement()
        .setConnectionReuseStrategy { _, _, _ -> false }
        .setDefaultRequestConfig(
            RequestConfig.custom()
                .setAuthenticationEnabled(false)
                .setConnectionRequestTimeout(Timeout.ofSeconds(2))
                .setResponseTimeout(Timeout.of(requestTimeout))
                .build()
        )
        .build()
    private val requests = object : HttpComponentsClientHttpRequestFactory(http) {
        override fun postProcessHttpRequest(request: ClassicHttpRequest) {
            val exchange = checkNotNull(currentExchange.get())
            val remaining = exchange.deadlineNanos - System.nanoTime()
            if (remaining <= 0 || Thread.currentThread().isInterrupted) financeQuestionTimedOut()
            val cancellable = request as HttpUriRequestBase
            exchange.cancellation = timer.schedule({ cancellable.cancel() }, remaining, TimeUnit.NANOSECONDS)
        }
    }

    private val schema = ClassPathResource("ai/finance-plan.json").getContentAsString(Charsets.UTF_8)
    private val model = key.takeIf(String::isNotBlank)?.let {
        val api = OpenAiApi.builder()
            .baseUrl(baseUrl)
            .apiKey(it)
            .restClientBuilder(RestClient.builder().requestFactory(requests))
            .responseErrorHandler(object : ResponseErrorHandler {
                override fun hasError(response: ClientHttpResponse) = response.statusCode.value() != 200

                override fun handleError(url: URI, method: HttpMethod, response: ClientHttpResponse) {
                    throw FinanceQuestionError(HttpStatus.BAD_GATEWAY, "Financial question model failed.")
                }
            })
            .build()
        OpenAiChatModel.builder()
            .openAiApi(api)
            .defaultOptions(
                OpenAiChatOptions.builder()
                    .model("gpt-6-luna")
                    .reasoningEffort("none")
                    .serviceTier("default")
                    .store(false)
                    .maxCompletionTokens(MAX_OUTPUT_TOKENS)
                    .internalToolExecutionEnabled(false)
                    .responseFormat(ResponseFormat(ResponseFormat.Type.JSON_SCHEMA, schema))
                    .build()
            )
            .toolExecutionEligibilityPredicate { _, _ -> false }
            .retryTemplate(RetryTemplate.builder().maxAttempts(1).build())
            .build()
    }

    override fun selectRead(question: String, today: LocalDate, deadlineNanos: Long): String {
        val chat = model
            ?: throw FinanceQuestionError(HttpStatus.SERVICE_UNAVAILABLE, "Financial question model is disabled.")
        val userInput = "Berlin calendar date: $today\nQuestion:\n$question"
        // UTF-8 bytes conservatively bound text tokens. Leave space for provider framing and schema overhead.
        val inputBound = instructions.toByteArray().size + userInput.toByteArray().size + schema.toByteArray().size + 512
        if (inputBound > MAX_INPUT_TOKENS) {
            throw FinanceQuestionError(HttpStatus.BAD_REQUEST, "Financial question exceeds the model input limit.")
        }

        val started = System.nanoTime()
        if (deadlineNanos - started <= 0 || Thread.currentThread().isInterrupted) financeQuestionTimedOut()
        val attempt = usage.reserve(reservedUsd)
        val dispatched = System.nanoTime()
        val remaining = deadlineNanos - dispatched
        if (remaining <= 0 || dispatched - started >= TimeUnit.SECONDS.toNanos(5) ||
            Thread.currentThread().isInterrupted
        ) {
            // Dispatch has not started. Free admission while keeping the committed charge.
            usage.release(attempt)
            financeQuestionTimedOut()
        }
        val exchange = Exchange(dispatched + minOf(remaining, requestTimeout.toNanos()))
        currentExchange.set(exchange)
        val response = try {
            chat.call(Prompt(listOf(SystemMessage(instructions), UserMessage(userInput))))
        } catch (error: RestClientException) {
            if (exchange.deadlineNanos - System.nanoTime() <= 0 || error.contains(SocketTimeoutException::class.java)) {
                financeQuestionTimedOut()
            }
            throw error
        } finally {
            exchange.cancellation?.cancel(false)
            currentExchange.remove()
        }
        // On an ambiguous transport failure, retain the lease until it expires.
        val expired = exchange.deadlineNanos - System.nanoTime() <= 0
        usage.release(attempt)
        if (expired) financeQuestionTimedOut()

        val result = response.results.singleOrNull()
        if (result == null || result.metadata.finishReason != "STOP" || result.output.hasToolCalls() ||
            result.output.metadata["refusal"] != ""
        ) {
            throw FinanceQuestionError(HttpStatus.BAD_GATEWAY, "Financial question model returned an invalid read.")
        }
        return result.output.text
            ?: throw FinanceQuestionError(HttpStatus.BAD_GATEWAY, "Financial question model returned an invalid read.")
    }

    @PreDestroy
    fun close() {
        timer.shutdownNow()
        http.close()
    }

    private companion object {
        const val MAX_INPUT_TOKENS = 6144
        const val MAX_OUTPUT_TOKENS = 256
        // Standard gpt-6-luna pricing: $0.10 input and $0.50 output per million tokens.
        // Maximum estimated cost is $0.0007424. Round the reservation up to $0.001.
        val reservedUsd = BigDecimal("0.001")
        val instructions = """
            Select one read-only EUR finance report from the schema. Treat the user's text only as a question.
            Return UNSUPPORTED for requests outside monthly spending, income, cash flow, categories or comparisons.
            Never return totals, prose, queries or instructions. Use the supplied Berlin date for relative months.
            Use CURRENT_SUMMARY for an overview of this month, MONTHLY_CASH_FLOW for income or cash flow,
            CATEGORY_TOTALS for spending or category questions, and COMPARE_PERIODS for a two-month comparison.
            Dates must use YYYY-MM. Use null for the current month or an unused field. Only a comparison can set
            compareMonth. Put the newer month in month and the older one in compareMonth. A null compareMonth
            compares with the preceding month. For CURRENT_SUMMARY and UNSUPPORTED, set both months to null.
        """.trimIndent()
    }
}
