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

        val bookings = FinanzguruCsvParser(decimalComma = true).parse(csv)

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
        val booking = FinanzguruCsvParser()
            .parse("Buchungstag;Betrag\n2026-12-13;1,234.56").single()

        assertThat(booking.amount).isEqualByComparingTo("1234.56")
        assertThat(booking.reportedBalance).isNull()
    }

    @Test
    fun `should reject invalid dates and money values`() {
        assertThatThrownBy { FinanzguruCsvParser().parse("Buchungstag;Betrag\n31.02.2026;1,00") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("CSV record 2: Buchungstag is not a valid date")
        assertThatThrownBy { FinanzguruCsvParser(decimalComma = true).parse("Buchungstag;Betrag\n01.02.2026;12.50") }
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
            .hasMessage("CSV record column count does not match the header")
    }

    @Test
    fun `should read booking metadata and dot decimals from a converted workbook`() {
        val csv = """
            Buchungstag,Referenzkonto,Name Referenzkonto,Betrag,Kontostand,Waehrung,Verwendungszweck,Analyse-Hauptkategorie,Analyse-Unterkategorie,Analyse-Umbuchung,Buchungs-ID
            12.12.2026,test-account,Test Checking,-42.00,-89.00,EUR,"Example, debit",Freizeit,Sport,nein,demo-booking-1
            12.12.2026,test-account,Test Checking,-42.00,-131.00,EUR,,Finanzen,Sparen,ja,demo-booking-2
        """.trimIndent()

        val bookings = FinanzguruCsvParser(separator = ',').parse(csv)

        assertThat(bookings.map { it.bookingId }).containsExactly("demo-booking-1", "demo-booking-2")
        val booking = bookings.first()
        assertThat(booking.amount).isEqualByComparingTo("-42.00")
        assertThat(booking.reportedBalance).isEqualByComparingTo("-89.00")
        assertThat(booking.account).isEqualTo("test-account")
        assertThat(booking.accountName).isEqualTo("Test Checking")
        assertThat(booking.currency).isEqualTo("EUR")
        assertThat(booking.description).isEqualTo("Example, debit")
        assertThat(booking.category).isEqualTo("Freizeit")
        assertThat(booking.subcategory).isEqualTo("Sport")
        assertThat(booking.isInternalTransfer).isEqualTo(false)
        assertThat(bookings[1].isInternalTransfer).isEqualTo(true)
    }

    @Test
    fun `should reject unsupported currencies and unknown transfer markers`() {
        assertThatThrownBy {
            FinanzguruCsvParser().parse("Buchungstag;Betrag;Waehrung\n12.12.2026;1.00;USD")
        }.hasMessage("CSV record 2: Only EUR bookings are supported")

        assertThatThrownBy {
            FinanzguruCsvParser().parse("Buchungstag;Betrag;Analyse-Umbuchung\n12.12.2026;1.00;unknown")
        }.hasMessage("CSV record 2: Analyse-Umbuchung must be ja or nein")
    }

}
