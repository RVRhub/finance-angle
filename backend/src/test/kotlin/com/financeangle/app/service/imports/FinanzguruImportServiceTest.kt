package com.financeangle.app.service.imports

import com.financeangle.app.service.BudgetService
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager

class FinanzguruImportServiceTest {

    private val jdbc = mock(JdbcTemplate::class.java)
    private val service = FinanzguruImportService(jdbc, mock(BudgetService::class.java),
        mock(PlatformTransactionManager::class.java))
    private val header = "Buchungstag;Referenzkonto;Betrag;Waehrung;Buchungs-ID"

    @Test
    fun `should reject missing booking IDs before writing any rows`() {
        val csv = "$header\n15.12.2026;demo-account;-12.00;EUR;demo-1\n15.12.2026;demo-account;-4.00;EUR;"

        assertThatThrownBy { service.importCsv(csv, ";", false) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("CSV record 3: Buchungs-ID must contain 1 to 128 characters")

        verifyNoInteractions(jdbc)
    }

    @Test
    fun `should reject duplicate booking keys within a file`() {
        val csv = "$header\n15.12.2026;demo-account;-12.00;EUR;demo-1\n15.12.2026;demo-account;-4.00;EUR;demo-1"

        assertThatThrownBy { service.importCsv(csv, ";", false) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("CSV contains duplicate booking IDs for the same account")

        verifyNoInteractions(jdbc)
    }

    @Test
    fun `should require explicit EUR currency before writing`() {
        val csv = "$header\n15.12.2026;demo-account;-12.00;;demo-1"

        assertThatThrownBy { service.importCsv(csv, ";", false) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("CSV record 2: Waehrung must be EUR")

        verifyNoInteractions(jdbc)
    }
}
