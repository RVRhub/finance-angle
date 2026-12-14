package com.financeangle.app.service.imports

import com.github.doyaaaaaken.kotlincsv.dsl.csvReader
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

internal data class FinanzguruBooking(
    val date: LocalDate,
    val amount: BigDecimal,
    val account: String?,
    val reportedBalance: BigDecimal?,
    val description: String?,
    val category: String?
)

internal class FinanzguruCsvParser(
    private val decimalComma: Boolean = true
) {
    private val germanDate = DateTimeFormatter.ofPattern("dd.MM.uuuu")
        .withResolverStyle(ResolverStyle.STRICT)
    private val amountFormat = if (decimalComma) {
        Regex("""[+-]?(?:\d+|\d{1,3}(?:\.\d{3})+)(?:,\d{1,2})?""")
    } else {
        Regex("""[+-]?(?:\d+|\d{1,3}(?:,\d{3})+)(?:\.\d{1,2})?""")
    }

    fun parse(csv: String): List<FinanzguruBooking> {
        val records = csvReader {
            delimiter = ';'
            skipEmptyLine = true
        }.readAll(csv.removePrefix("\uFEFF"))
        val headers = records.firstOrNull()?.map { it.trim().lowercase(Locale.ROOT) }
            ?: throw IllegalArgumentException("CSV header is missing")
        require(headers.size == headers.toSet().size) { "CSV contains duplicate headers" }
        require("buchungstag" in headers && "betrag" in headers) {
            "CSV requires Buchungstag and Betrag columns"
        }

        return records.drop(1).mapIndexed { index, values ->
            try {
                require(values.size == headers.size) { "Column count does not match the header" }
                val fields = headers.zip(values).toMap()
                FinanzguruBooking(
                    date = parseDate(fields.value("buchungstag")),
                    amount = parseAmount(fields.value("betrag"), "Betrag"),
                    account = fields.value("konto", "referenzkonto"),
                    reportedBalance = fields.value("kontostand")?.let { parseAmount(it, "Kontostand") },
                    description = fields.value("verwendungszweck"),
                    category = fields.value(
                        "kategorie", "analyse-hauptkategorie", "analyse-unterkategorie",
                        "hauptkategorie", "unterkategorie", "category"
                    )
                )
            } catch (exception: IllegalArgumentException) {
                throw IllegalArgumentException("CSV record ${index + 2}: ${exception.message}", exception)
            }
        }
    }

    private fun Map<String, String>.value(vararg names: String): String? =
        names.firstNotNullOfOrNull { name -> get(name)?.trim()?.takeIf(String::isNotEmpty) }

    private fun parseDate(value: String?): LocalDate {
        require(value != null) { "Buchungstag is missing" }
        try {
            val formatter = if ('.' in value) germanDate else DateTimeFormatter.ISO_LOCAL_DATE
            return LocalDate.parse(value, formatter)
        } catch (_: DateTimeParseException) {
            throw IllegalArgumentException("Buchungstag is not a valid date")
        }
    }

    private fun parseAmount(value: String?, column: String): BigDecimal {
        require(value != null) { "$column is missing" }
        val number = value.removePrefix("€").removeSuffix("€").trim()
        require(amountFormat.matches(number)) { "$column is not a valid EUR amount" }
        return if (decimalComma) {
            number.replace(".", "").replace(',', '.').toBigDecimal()
        } else {
            number.replace(",", "").toBigDecimal()
        }
    }
}
