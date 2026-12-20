package com.financeangle.app.api

import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import java.security.MessageDigest

@Component
internal class OwnerAuthentication(
    @Value("\${finance-angle.finance-ask.owner-token:}") ownerToken: String
) {
    private val ownerDigest = ownerToken.takeIf { it.isNotBlank() }?.let(::digest)

    fun accepts(request: HttpServletRequest): Boolean {
        val expected = ownerDigest ?: return false
        val header = request.getHeaders(HttpHeaders.AUTHORIZATION).toList().singleOrNull() ?: return false
        if (!header.startsWith("Bearer ", ignoreCase = true)) return false
        return MessageDigest.isEqual(expected, digest(header.substring(7)))
    }

    private fun digest(token: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
}
