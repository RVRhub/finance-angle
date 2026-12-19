package com.financeangle.app.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.financeangle.app.service.imports.FinanzguruImportService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.support.TransactionTemplate
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "FINANCE_ASK_TEST_POSTGRES_URL", matches = ".+")
class BudgetPostgresTest {
    private val schema = "budget_test_" + UUID.randomUUID().toString().replace("-", "")
    private val url = System.getenv("FINANCE_ASK_TEST_POSTGRES_URL")
    private val user = System.getenv("FINANCE_ASK_TEST_POSTGRES_USER") ?: "finance_test"
    private val password = System.getenv("FINANCE_ASK_TEST_POSTGRES_PASSWORD") ?: ""
    private val admin = JdbcTemplate(DriverManagerDataSource(url, user, password))
    private val datasource = DriverManagerDataSource("$url?currentSchema=$schema", user, password)
    private val jdbc = JdbcTemplate(datasource)
    private val tx = DataSourceTransactionManager(datasource)
    private val json = ObjectMapper()
    private val client = mock(HttpClient::class.java)
    private val messages = CopyOnWriteArrayList<String>()
    private var responseStatus = 200

    @BeforeEach
    fun setup() {
        admin.execute("CREATE SCHEMA $schema")
        ResourceDatabasePopulator(*listOf("V1__init_schema", "V2__finanzguru_import", "V4__spending_limits")
            .map { ClassPathResource("db/migration/$it.sql") }.toTypedArray()).execute(datasource)
        @Suppress("UNCHECKED_CAST")
        val response = mock(HttpResponse::class.java) as HttpResponse<String>
        `when`(response.body()).thenReturn("""{"ok":true}""")
        `when`(response.statusCode()).thenAnswer { responseStatus }
        doAnswer { invocation ->
            val request = invocation.getArgument<HttpRequest>(0)
            assertThat(request.uri().toString()).isEqualTo("https://api.telegram.org/bot123:synthetic/sendMessage")
            val payload = json.readTree(readBody(request))
            assertThat(payload["chat_id"].asText()).isEqualTo("12345")
            assertThat(payload["protect_content"].asBoolean()).isTrue()
            assertThat(payload.has("parse_mode")).isFalse()
            // A separate physical connection can only see committed claims.
            datasource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT COUNT(*) FROM spending_limit_alert").use { rows ->
                        rows.next()
                        assertThat(rows.getInt(1)).isPositive()
                    }
                }
            }
            messages.add(payload["text"].asText())
            response
        }.`when`(client).send(any(HttpRequest::class.java), any<HttpResponse.BodyHandler<String>>())
    }

    @AfterEach
    fun cleanup() {
        admin.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
    }

    @Test
    fun `should send after CSV commit and suppress duplicates after restart and delivery failure`() {
        val today = LocalDate.now(FINANCE_ZONE)
        context().use { context ->
            val budgets = context.getBean(BudgetService::class.java)
            val imports = context.getBean(FinanzguruImportService::class.java)
            budgets.answer("budget confirm week 100.00")
            budgets.answer("budget confirm month 100.00")
            upload(imports, today, "below", "-79.99")
            assertThat(messages).isEmpty()
            upload(imports, today, "warning", "-0.01")
            assertThat(messages).hasSize(2).allMatch { it.contains("reached 80%") }
            assertThat(upload(imports, today, "warning", "-0.01").skipped).isEqualTo(1)
            assertThat(messages).hasSize(2)

            TransactionTemplate(tx).executeWithoutResult {
                upload(imports, today, "rolled-back", "-20.00")
                it.setRollbackOnly()
            }
            assertThat(messages).hasSize(2)
            assertThat(claims()).isEqualTo(2)

            responseStatus = 503
            upload(imports, today, "limit", "-20.00")
            assertThat(messages).hasSize(4)
            assertThat(messages.takeLast(2)).allMatch { it.contains("limit reached") }
            assertThat(claims()).isEqualTo(4)
        }

        context().use { restarted ->
            val imports = restarted.getBean(FinanzguruImportService::class.java)
            assertThat(upload(imports, today, "limit", "-20.00").skipped).isEqualTo(1)
            upload(imports, today, "other", "-1.00")
            assertThat(messages).hasSize(4)
            val status = restarted.getBean(BudgetService::class.java).answer("budget").answer
            assertThat(status).contains("Recorded spending: €101.00", "Remaining allowance: -€1.00")
        }
    }

    @Test
    fun `should mark both crossings once and roll over calendar periods using eligible spending only`() {
        context().use { context ->
            val budgets = context.getBean(BudgetService::class.java)
            val sunday = LocalDate.of(2026, 5, 31)
            budgets.answer("budget confirm week 100.00", sunday)
            budgets.answer("budget confirm month 100.00", sunday)
            book(sunday, "-100.00", "EUR", false)
            book(sunday, "50.00", "EUR", false)
            book(sunday, "-1000.00", "EUR", true)
            book(sunday, "-1000.00", "USD", false)

            evaluate(budgets, sunday)
            assertThat(messages).hasSize(2).allMatch { it.contains("limit reached") && it.contains("€100.00") }
            assertThat(claims()).isEqualTo(4)
            val may = budgets.answer("budget", sunday).answer
            assertThat(may).contains("2026-05-25 through 2026-05-31", "2026-05-01 through 2026-05-31")
                .contains("Recorded spending: €100.00", "Remaining allowance: €0.00")

            val monday = sunday.plusDays(1)
            val june = budgets.answer("budget", monday).answer
            assertThat(june).contains("2026-06-01 through 2026-06-07", "2026-06-01 through 2026-06-30")
                .contains("Recorded spending: unavailable", "Latest imported booking: 2026-05-31")

            book(monday, "-120.00", "EUR", false)
            assertThat(budgets.answer("budget", monday.plusDays(8)).answer).contains("Imports are stale")
            evaluate(budgets, monday.plusDays(8))
            assertThat(messages).hasSize(2)
            evaluate(budgets, monday)
            assertThat(messages).hasSize(4)
            assertThat(claims()).isEqualTo(8)
        }
    }

    @Test
    fun `should evaluate the combined spend from concurrent CSV imports once`() {
        val today = LocalDate.now(FINANCE_ZONE)
        context().use { context ->
            context.getBean(BudgetService::class.java).answer("budget confirm week 100.00")
            val imports = context.getBean(FinanzguruImportService::class.java)
            val start = CyclicBarrier(2)
            Executors.newFixedThreadPool(2).use { pool ->
                val uploads = (1..2).map { id ->
                    pool.submit {
                        start.await(5, TimeUnit.SECONDS)
                        upload(imports, today, "concurrent-$id", "-40.00")
                    }
                }
                uploads.forEach { it.get(10, TimeUnit.SECONDS) }
            }
            assertThat(messages).singleElement().asString().contains("reached 80%", "Recorded spending: €80.00")
            assertThat(claims()).isEqualTo(1)
        }
    }

    @Test
    fun `should deliver the warning before the limit alert from a concurrent upload`() {
        val today = LocalDate.now(FINANCE_ZONE)
        val warningStarted = CountDownLatch(1)
        val releaseWarning = CountDownLatch(1)
        val secondUploadStarted = CountDownLatch(1)
        val limitSendStarted = CountDownLatch(1)
        @Suppress("UNCHECKED_CAST")
        val response = mock(HttpResponse::class.java) as HttpResponse<String>
        `when`(response.body()).thenReturn("""{"ok":true}""")
        `when`(response.statusCode()).thenReturn(200)
        doAnswer { invocation ->
            val request = invocation.getArgument<HttpRequest>(0)
            val text = json.readTree(readBody(request))["text"].asText()
            if (text.contains("reached 80%")) {
                warningStarted.countDown()
                check(releaseWarning.await(10, TimeUnit.SECONDS))
            } else {
                limitSendStarted.countDown()
            }
            messages.add(text)
            response
        }.`when`(client).send(any(HttpRequest::class.java), any<HttpResponse.BodyHandler<String>>())

        context().use { context ->
            context.getBean(BudgetService::class.java).answer("budget confirm week 100.00", today)
            val imports = context.getBean(FinanzguruImportService::class.java)
            Executors.newFixedThreadPool(2).use { pool ->
                val warning = pool.submit { upload(imports, today, "cross-warning", "-80.00") }
                val limit = pool.submit {
                    check(warningStarted.await(5, TimeUnit.SECONDS))
                    secondUploadStarted.countDown()
                    upload(imports, today, "cross-limit", "-20.00")
                }
                try {
                    assertThat(secondUploadStarted.await(5, TimeUnit.SECONDS)).isTrue()
                    assertThat(limitSendStarted.await(1, TimeUnit.SECONDS)).isFalse()
                } finally {
                    releaseWarning.countDown()
                }
                warning.get(5, TimeUnit.SECONDS)
                limit.get(5, TimeUnit.SECONDS)
            }
        }

        assertThat(messages).hasSize(2)
        assertThat(messages[0]).contains("reached 80%", "Recorded spending: €80.00")
        assertThat(messages[1]).contains("limit reached", "Recorded spending: €100.00")
        assertThat(claims()).isEqualTo(2)
    }

    private fun context() = AnnotationConfigApplicationContext().apply {
        register(Transactions::class.java, BudgetService::class.java, FinanzguruImportService::class.java)
        bean("transactionManager", DataSourceTransactionManager::class.java) { tx }
        bean("jdbcTemplate", JdbcTemplate::class.java) { jdbc }
        bean("namedJdbc", NamedParameterJdbcTemplate::class.java) { NamedParameterJdbcTemplate(jdbc) }
        bean("budgetTelegram", BudgetTelegram::class.java) { BudgetTelegram(json, "123:synthetic", "12345", client) }
        refresh()
    }

    private fun <T : Any> AnnotationConfigApplicationContext.bean(name: String, type: Class<T>, value: () -> T) {
        registerBean(name, type, java.util.function.Supplier(value))
    }

    private fun evaluate(budgets: BudgetService, today: LocalDate) =
        TransactionTemplate(tx).executeWithoutResult { budgets.evaluateAfterImport(today) }

    private fun upload(imports: FinanzguruImportService, date: LocalDate, id: String, amount: String) =
        imports.importCsv("Buchungstag;Referenzkonto;Betrag;Waehrung;Buchungs-ID\n" +
            "${date.format(DateTimeFormatter.ofPattern("dd.MM.uuuu"))};demo-account;$amount;EUR;$id", ";", false)

    private fun claims() = jdbc.queryForObject("SELECT COUNT(*) FROM spending_limit_alert", Int::class.java)

    private fun book(date: LocalDate, amount: String, currency: String, transfer: Boolean) {
        jdbc.update("""
            INSERT INTO transactions (amount, occurred_at, category, source_type, finanzguru_currency, finanzguru_internal_transfer)
            VALUES (?, ?, 'OTHER', 'FINANZGURU', ?, ?)
        """.trimIndent(), amount.toBigDecimal(), date.bookingBoundary(), currency, transfer)
    }

    private fun readBody(request: HttpRequest): String {
        val body = HttpResponse.BodySubscribers.ofString(UTF_8)
        request.bodyPublisher().orElseThrow().subscribe(object : Flow.Subscriber<ByteBuffer> {
            override fun onSubscribe(subscription: Flow.Subscription) = body.onSubscribe(subscription)
            override fun onNext(item: ByteBuffer) = body.onNext(listOf(item))
            override fun onError(error: Throwable) = body.onError(error)
            override fun onComplete() = body.onComplete()
        })
        return body.body.toCompletableFuture().join()
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement
    internal class Transactions
}
