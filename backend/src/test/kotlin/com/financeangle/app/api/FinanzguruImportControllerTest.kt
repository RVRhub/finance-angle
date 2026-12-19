package com.financeangle.app.api

import com.financeangle.app.service.BudgetService
import com.financeangle.app.service.imports.FinanzguruImportService
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup

class FinanzguruImportControllerTest {

    private val jdbc = mock(JdbcTemplate::class.java)
    private val service = FinanzguruImportService(jdbc, mock(BudgetService::class.java),
        mock(PlatformTransactionManager::class.java))
    private val mvc = standaloneSetup(FinanzguruImportController(service)).build()

    @Test
    fun `should explain when a file is not UTF-8`() {
        val file = MockMultipartFile("file", "export.csv", "text/csv", byteArrayOf(0x81.toByte()))

        mvc.perform(multipart("/api/imports/finanzguru").file(file))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.detail").value("Upload a UTF-8 CSV"))

        verifyNoInteractions(jdbc)
    }

    @Test
    fun `should identify invalid booking fields without returning row data`() {
        val csv = "Buchungstag;Referenzkonto;Betrag;Waehrung;Buchungs-ID\n15.12.2026;demo;-1.00;EUR;"
        val file = MockMultipartFile("file", "export.csv", "text/csv", csv.toByteArray())

        mvc.perform(multipart("/api/imports/finanzguru").file(file))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.detail").value("CSV record 2: Buchungs-ID must contain 1 to 128 characters"))

        verifyNoInteractions(jdbc)
    }
}
