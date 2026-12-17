package com.financeangle.app.ai

import com.financeangle.app.service.FinanceQuestionError
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@Component
internal class FinanceQuestionUsage(
    private val jdbc: JdbcTemplate,
    transactions: PlatformTransactionManager
) {
    private val transaction = TransactionTemplate(transactions).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        timeout = 3
    }

    fun reserve(costUsd: BigDecimal): UUID = try {
        check(costUsd.signum() > 0)
        checkNotNull(transaction.execute {
            val lease = jdbc.queryForObject(
                "SELECT lease_until FROM finance_question_inference_gate WHERE id = 1 FOR UPDATE NOWAIT"
            ) { row, _ -> row.getObject(1, OffsetDateTime::class.java) }
            val now = checkNotNull(jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime::class.java))
            if (lease != null && lease.isAfter(now)) {
                throw FinanceQuestionError(HttpStatus.SERVICE_UNAVAILABLE, "Financial question model is busy.")
            }
            val day = now.withOffsetSameInstant(ZoneOffset.UTC).toLocalDate()
            val month = day.withDayOfMonth(1)
            val (attempts, reserved) = jdbc.query(
                """
                SELECT COUNT(*) FILTER (WHERE utc_day = ?), COALESCE(SUM(reserved_usd), 0)
                FROM finance_question_inference_attempt WHERE utc_day >= ? AND utc_day < ?
                """.trimIndent(),
                { row, _ -> row.getInt(1) to row.getBigDecimal(2) },
                day, month, month.plusMonths(1)
            ).single()
            if (attempts >= 20 || reserved + costUsd > monthlyBudgetUsd) {
                throw FinanceQuestionError(HttpStatus.TOO_MANY_REQUESTS, "Financial question usage limit reached.")
            }
            val id = UUID.randomUUID()
            jdbc.update(
                "INSERT INTO finance_question_inference_attempt (id, utc_day, reserved_usd) VALUES (?, ?, ?)",
                id, day, costUsd
            )
            jdbc.update(
                "UPDATE finance_question_inference_gate SET active_attempt = ?, lease_until = ? WHERE id = 1",
                id, now.plusSeconds(60)
            )
            id
        })
    } catch (_: DataAccessException) {
        throw FinanceQuestionError(HttpStatus.SERVICE_UNAVAILABLE, "Financial question usage accounting unavailable.")
    } catch (_: TransactionException) {
        throw FinanceQuestionError(HttpStatus.SERVICE_UNAVAILABLE, "Financial question usage accounting unavailable.")
    }

    fun release(id: UUID) {
        // The reservation remains charged. An expired or replaced lease cannot clear the new owner.
        try {
            transaction.executeWithoutResult {
                jdbc.update(
                    """
                    UPDATE finance_question_inference_gate SET active_attempt = NULL, lease_until = NULL
                    WHERE id = 1 AND active_attempt = ?
                    """.trimIndent(),
                    id
                )
            }
        } catch (_: DataAccessException) {
            // The lease expires even if the release cannot be recorded.
        } catch (_: TransactionException) {
            // The lease expires even if the release cannot be recorded.
        }
    }

    private companion object {
        val monthlyBudgetUsd = BigDecimal("5.00")
    }
}
