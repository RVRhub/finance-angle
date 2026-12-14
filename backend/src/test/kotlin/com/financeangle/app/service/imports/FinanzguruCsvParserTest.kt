package com.financeangle.app.service.imports

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.LocalDate

class FinanzguruCsvParserTest {

    @Test
    fun `should preserve account, category, quoted description, and signed amounts`() {
        val csv = "\uFEFF" + """
            Buchungstag;Referenzkonto;Kontostand;Betrag;Verwendungszweck;Analyse-Hauptkategorie
            12.12.2026;Checking;1.234,56;-12,50;"Market; groceries";Food
            12.12.2026;Checking;;-12,50;Another purchase;Food
            2026-12-13;Checking;0,00;120,00;Refund;
        """.trimIndent()

        val bookings = FinanzguruCsvParser().parse(csv)

        assertThat(bookings).hasSize(3)
        val first = bookings.first()
        assertThat(first.date).isEqualTo(LocalDate.of(2026, 12, 12))
        assertThat(first.account).isEqualTo("Checking")
        assertThat(first.category).isEqualTo("Food")
        assertThat(first.description).isEqualTo("Market; groceries")
        assertThat(first.amount).isEqualByComparingTo("-12.50")
        assertThat(first.reportedBalance).isEqualByComparingTo("1234.56")
        assertThat(bookings[1].amount).isEqualByComparingTo("-12.50")
        assertThat(bookings[1].reportedBalance).isNull()
        assertThat(bookings[2].amount).isEqualByComparingTo("120.00")
        assertThat(bookings[2].reportedBalance).isEqualByComparingTo("0")
    }

    @Test
    fun `should accept dot decimals when selected and allow absent optional columns`() {
        val booking = FinanzguruCsvParser(decimalComma = false)
            .parse("Buchungstag;Betrag\n2026-12-13;1,234.56").single()

        assertThat(booking.amount).isEqualByComparingTo("1234.56")
        assertThat(booking.reportedBalance).isNull()
    }

    @Test
    fun `should reject invalid dates and money values`() {
        assertThatThrownBy { FinanzguruCsvParser().parse("Buchungstag;Betrag\n31.02.2026;1,00") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("CSV record 2: Buchungstag is not a valid date")
        assertThatThrownBy { FinanzguruCsvParser().parse("Buchungstag;Betrag\n01.02.2026;12.50") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("CSV record 2: Betrag is not a valid EUR amount")
    }

    @Test
    fun `should reject ambiguous headers and incomplete rows`() {
        assertThatThrownBy { FinanzguruCsvParser().parse("Buchungstag;Betrag; betrag") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("CSV contains duplicate headers")
        assertThatThrownBy { FinanzguruCsvParser().parse("Buchungstag;Betrag\n01.02.2026") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("CSV record 2: Column count does not match the header")
    }
}
