package com.financeangle.app.api

import com.financeangle.app.service.imports.FinanzguruImportResult
import com.financeangle.app.service.imports.FinanzguruImportService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

@RestController
internal class FinanzguruImportController(
    private val importService: FinanzguruImportService,
    private val ownerAuthentication: OwnerAuthentication
) {

    @ExceptionHandler(ResponseStatusException::class)
    fun invalidUpload(exception: ResponseStatusException): ResponseEntity<ProblemDetail> {
        val response = ResponseEntity.status(exception.statusCode)
        if (exception.statusCode == HttpStatus.UNAUTHORIZED) response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        return response.body(ProblemDetail.forStatusAndDetail(exception.statusCode, exception.reason ?: "Invalid upload"))
    }

    @PostMapping("/api/imports/finanzguru", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun importCsv(
        request: HttpServletRequest,
        @RequestPart("file") file: MultipartFile,
        @RequestParam(defaultValue = ";") delimiter: String,
        @RequestParam(defaultValue = "false") decimalComma: Boolean
    ): FinanzguruImportResult {
        if (!ownerAuthentication.accepts(request)) {
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "Owner service authentication required.")
        }
        val csv = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file.bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Upload a UTF-8 CSV")
        }
        try {
            return importService.importCsv(csv, delimiter, decimalComma)
        } catch (exception: IllegalArgumentException) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, exception.message, exception)
        }
    }
}
