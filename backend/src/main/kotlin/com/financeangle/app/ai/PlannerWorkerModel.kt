package com.financeangle.app.ai

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.io.ByteArrayOutputStream
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.TimeUnit

@Component
@ConditionalOnProperty("finance-angle.finance-ask.worker-prototype-enabled", havingValue = "true")
internal class PlannerWorkerModel(
    private val json: ObjectMapper,
    @Value("\${finance-angle.finance-ask.worker-url}") private val endpoint: URI,
    @Value("\${finance-angle.finance-ask.worker-token}") private val token: String
) : FinanceQuestionModel {
    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .proxy(ProxySelector.of(null))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override fun selectRead(question: String, today: LocalDate): String {
        check(token.isNotBlank())
        check(
            endpoint.scheme == "http" && endpoint.host in setOf("finance-planner", "127.0.0.1")
                && endpoint.path == "/v1/plan" && endpoint.userInfo == null
                && endpoint.query == null && endpoint.fragment == null
        )

        val payload = json.writeValueAsBytes(mapOf("question" to question, "today" to today.toString()))
        val request = HttpRequest.newBuilder(endpoint)
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $token")
            .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
            .build()

        val plan = ByteArrayOutputStream()
        val exchange = client.sendAsync(request) { response ->
            check(response.statusCode() == 200)
            HttpResponse.BodySubscribers.ofByteArrayConsumer { chunk ->
                chunk.ifPresent { bytes ->
                    check(bytes.size <= 512 - plan.size())
                    plan.writeBytes(bytes)
                }
            }
        }
        try {
            exchange.get(30, TimeUnit.SECONDS)
            return plan.toByteArray().decodeToString(throwOnInvalidSequence = true)
        } finally {
            exchange.cancel(true)
        }
    }
}
