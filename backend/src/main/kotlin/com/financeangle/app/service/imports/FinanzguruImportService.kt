package com.financeangle.app.service.imports

import com.financeangle.app.domain.TransactionCategory
import com.financeangle.app.domain.TransactionSourceType
import com.financeangle.app.service.BudgetService
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.ZoneOffset

internal data class FinanzguruImportResult(val imported: Int, val skipped: Int)

@Service
internal class FinanzguruImportService(
    private val jdbc: JdbcTemplate,
    private val budgets: BudgetService,
    transactionManager: PlatformTransactionManager
) {
    private val transaction = TransactionTemplate(transactionManager).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    fun importCsv(csv: String, delimiter: String, decimalComma: Boolean): FinanzguruImportResult {
        require(delimiter == ";" || delimiter == ",") { "Delimiter must be a semicolon or comma" }
        val bookings = FinanzguruCsvParser(decimalComma, delimiter.single()).parse(csv)
        require(bookings.isNotEmpty()) { "CSV contains no bookings" }

        bookings.forEachIndexed { index, booking ->
            require(booking.account != null && booking.account.length <= 128) {
                "CSV record ${index + 2}: Referenzkonto must contain 1 to 128 characters"
            }
            require(booking.bookingId != null && booking.bookingId.length <= 128) {
                "CSV record ${index + 2}: Buchungs-ID must contain 1 to 128 characters"
            }
            require(booking.currency == "EUR") { "CSV record ${index + 2}: Waehrung must be EUR" }
            require(booking.amount.precision() - booking.amount.scale() <= 17 &&
                booking.reportedBalance?.let { it.precision() - it.scale() <= 17 } != false) {
                "CSV record ${index + 2}: Amount or reported balance exceeds the supported range"
            }
        }
        require(bookings.distinctBy { it.account to it.bookingId }.size == bookings.size) {
            "CSV contains duplicate booking IDs for the same account"
        }

        // Keep the import serialized until its synchronous after-commit sends finish.
        return synchronized(this) {
            checkNotNull(transaction.execute {
                val imported = bookings.sortedWith(compareBy({ it.account }, { it.bookingId }))
                    .sumOf { saveBooking(it) }
                budgets.evaluateAfterImport()
                FinanzguruImportResult(imported = imported, skipped = bookings.size - imported)
            })
        }
    }

    private fun saveBooking(booking: FinanzguruBooking): Int {
        val occurredAt = booking.date.atStartOfDay().atOffset(ZoneOffset.UTC)
        val inserted = jdbc.update(
            """
            INSERT INTO transactions (
                amount, category, occurred_at, notes, source_type,
                finanzguru_account, finanzguru_booking_id, finanzguru_account_name,
                finanzguru_currency, finanzguru_reported_balance, finanzguru_category,
                finanzguru_subcategory, finanzguru_internal_transfer
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (finanzguru_account, finanzguru_booking_id) DO NOTHING
            """.trimIndent(),
            booking.amount, TransactionCategory.OTHER.name, occurredAt, booking.description,
            TransactionSourceType.FINANZGURU.name, booking.account, booking.bookingId,
            booking.accountName, booking.currency, booking.reportedBalance, booking.category,
            booking.subcategory, booking.isInternalTransfer
        )
        if (inserted == 0) {
            val sameBooking = jdbc.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1 FROM transactions
                    WHERE finanzguru_account = ? AND finanzguru_booking_id = ?
                        AND occurred_at = ? AND amount = ?
                )
                """.trimIndent(),
                Boolean::class.javaObjectType,
                booking.account, booking.bookingId, occurredAt, booking.amount
            )
            require(sameBooking == true) { "A stored booking ID has a different date or amount" }
        }
        return inserted
    }
}
