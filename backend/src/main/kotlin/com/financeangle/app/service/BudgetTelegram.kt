package com.financeangle.app.service

import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionalEventListener
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

@Component
internal class BudgetTelegram(
    private val json: ObjectMapper,
    private val token: String,
    private val chat: String,
    private val client: HttpClient
) {
    @Autowired
    constructor(
        json: ObjectMapper,
        @Value("\${finance-angle.budget.telegram-token:}") token: String,
        @Value("\${finance-angle.budget.owner-chat:}") chat: String
    ) : this(json, token, chat, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build())

    // Telegram uses positive numeric IDs for private user chats.
    val configured: Boolean = token.matches(Regex("[0-9]+:[A-Za-z0-9_-]+")) && chat.matches(Regex("[1-9][0-9]{0,15}"))

    private val log = LoggerFactory.getLogger(javaClass)

    // The durable claim is committed before attempting delivery. A failed or ambiguous send is never replayed.
    @TransactionalEventListener
    fun deliver(alert: BudgetAlert) {
        if (!configured) return
        val sent = try {
            val body = json.writeValueAsString(mapOf("chat_id" to chat, "text" to alert.text, "protect_content" to true))
            val request = HttpRequest.newBuilder(URI.create("https://api.telegram.org/bot$token/sendMessage"))
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            response.statusCode() == 200 && json.readTree(response.body())?.path("ok")?.booleanValue() == true
        } catch (_: IOException) {
            false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!sent) log.warn("Finance budget alert delivery failed")
    }
}
