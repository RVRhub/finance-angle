package com.financeangle.app.api

import com.financeangle.app.service.BudgetService
import com.financeangle.app.service.imports.FinanzguruImportResult
import com.financeangle.app.service.imports.FinanzguruImportService
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.HttpHeaders
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup
import org.springframework.transaction.PlatformTransactionManager

class FinanzguruImportControllerTest {

    private val jdbc = mock(JdbcTemplate::class.java)
    private val budgets = mock(BudgetService::class.java)
    private val transactions = mock(PlatformTransactionManager::class.java)
    private val service = FinanzguruImportService(jdbc, budgets, transactions)
    private val ownerHeader = "Bearer synthetic-owner"
    private val mvc = standaloneSetup(FinanzguruImportController(service, OwnerAuthentication("synthetic-owner"))).build()
    private val validCsv = "Buchungstag;Referenzkonto;Betrag;Waehrung;Buchungs-ID\n15.12.2026;demo;-1.00;EUR;demo-1"

    @Test
    fun `should reject missing wrong or ambiguous owner credentials before import`() {
        val file = MockMultipartFile("file", "export.csv", "text/csv", validCsv.toByteArray())
        for (credentials in listOf(emptyList(), listOf("Bearer wrong"), listOf(ownerHeader, ownerHeader))) {
            val request = multipart("/api/imports/finanzguru").file(file)
            if (credentials.isNotEmpty()) request.header(HttpHeaders.AUTHORIZATION, *credentials.toTypedArray())
            mvc.perform(request)
                .andExpect(status().isUnauthorized)
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
        }

        val disabled = standaloneSetup(FinanzguruImportController(service, OwnerAuthentication(""))).build()
        disabled.perform(multipart("/api/imports/finanzguru").file(file).header(HttpHeaders.AUTHORIZATION, ownerHeader))
            .andExpect(status().isUnauthorized)

        verifyNoInteractions(jdbc, budgets, transactions)
    }

    @Test
    fun `should pass an authorized upload to the importer`() {
        val importer = mock(FinanzguruImportService::class.java)
        `when`(importer.importCsv(validCsv, ";", false)).thenReturn(FinanzguruImportResult(imported = 1, skipped = 0))
        val authorized = standaloneSetup(FinanzguruImportController(importer, OwnerAuthentication("synthetic-owner"))).build()
        val file = MockMultipartFile("file", "export.csv", "text/csv", validCsv.toByteArray())

        authorized.perform(multipart("/api/imports/finanzguru").file(file).header(HttpHeaders.AUTHORIZATION, ownerHeader))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.imported").value(1))
            .andExpect(jsonPath("$.skipped").value(0))

        verify(importer).importCsv(validCsv, ";", false)
    }

    @Test
    fun `should explain when a file is not UTF-8`() {
        val file = MockMultipartFile("file", "export.csv", "text/csv", byteArrayOf(0x81.toByte()))

        mvc.perform(multipart("/api/imports/finanzguru").file(file).header(HttpHeaders.AUTHORIZATION, ownerHeader))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.detail").value("Upload a UTF-8 CSV"))

        verifyNoInteractions(jdbc)
    }

    @Test
    fun `should identify invalid booking fields without returning row data`() {
        val csv = "Buchungstag;Referenzkonto;Betrag;Waehrung;Buchungs-ID\n15.12.2026;demo;-1.00;EUR;"
        val file = MockMultipartFile("file", "export.csv", "text/csv", csv.toByteArray())

        mvc.perform(multipart("/api/imports/finanzguru").file(file).header(HttpHeaders.AUTHORIZATION, ownerHeader))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.detail").value("CSV record 2: Buchungs-ID must contain 1 to 128 characters"))

        verifyNoInteractions(jdbc)
    }
}
