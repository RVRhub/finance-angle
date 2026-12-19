package com.financeangle.app.api

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.financeangle.app.service.BudgetService
import com.financeangle.app.service.FinanceAnswer
import com.financeangle.app.service.FinanceQuestionError
import com.financeangle.app.service.FinanceQuestionService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import java.security.MessageDigest

@RestController
internal class FinanceQuestionController(
    private val service: FinanceQuestionService,
    private val budgets: BudgetService,
    json: ObjectMapper,
    @Value("\${finance-angle.finance-ask.owner-token:}") ownerToken: String
) {
    private val ownerDigest = ownerToken.takeIf { it.isNotBlank() }?.let(::digest)
    private val reader = json.reader()
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)

    @PostMapping("/api/finance/ask", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun ask(request: HttpServletRequest): ResponseEntity<FinanceAnswer> {
        val startedAt = System.nanoTime()
        val header = request.getHeaders(HttpHeaders.AUTHORIZATION).toList().singleOrNull()
        val token = header?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)
        if (ownerDigest == null || token == null || !MessageDigest.isEqual(ownerDigest, digest(token))) {
            throw FinanceQuestionError(HttpStatus.UNAUTHORIZED, "Owner service authentication required.")
        }

        val body = request.inputStream.readNBytes(8193)
        if (body.size > 8192) {
            throw FinanceQuestionError(HttpStatus.PAYLOAD_TOO_LARGE, "Request exceeds 8192 bytes.")
        }
        val payload = try {
            reader.readTree(body)
        } catch (_: JsonProcessingException) {
            invalidQuestion()
        }
        val question = payload?.get("question")?.textValue() ?: invalidQuestion()
        if (payload.size() != 1 || question.isBlank() || question.length > 1000) invalidQuestion()
        val trimmed = question.trim()
        val answer = if (BudgetService.handles(trimmed)) budgets.answer(trimmed) else service.ask(trimmed, startedAt)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(answer)
    }

    @ExceptionHandler(FinanceQuestionError::class)
    fun error(error: FinanceQuestionError): ResponseEntity<Map<String, String>> {
        val response = ResponseEntity.status(error.status).cacheControl(CacheControl.noStore())
        if (error.status == HttpStatus.UNAUTHORIZED) response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        return response.body(mapOf("error" to checkNotNull(error.message)))
    }

    private fun invalidQuestion(): Nothing =
        throw FinanceQuestionError(HttpStatus.BAD_REQUEST, "Provide one nonblank question of at most 1000 characters.")

    private fun digest(token: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
}
