package com.financeangle.app.api

import com.financeangle.app.service.MoneySummary
import com.financeangle.app.service.MoneySummaryService
import com.financeangle.app.service.SpendingCategory
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup
import java.math.BigDecimal

class MoneySummaryControllerTest {

    private val service = mock(MoneySummaryService::class.java)
    private val mvc = standaloneSetup(MoneySummaryController(service))
        .setMessageConverters(MappingJackson2HttpMessageConverter(Jackson2ObjectMapperBuilder.json().build()))
        .build()

    @Test
    fun `should return a private non-cacheable summary`() {
        `when`(service.currentMonth()).thenReturn(
            MoneySummary(
                month = "2026-12", currency = "EUR", spending = BigDecimal("12.34"),
                topCategories = listOf(SpendingCategory("Food", BigDecimal("12.34"))),
                dataThrough = null, stale = null, reportedBalance = null
            )
        )

        mvc.perform(get("/api/money/summary"))
            .andExpect(status().isOk)
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.spending").value(12.34))
            .andExpect(jsonPath("$.topCategories[0].name").value("Food"))
            .andExpect(jsonPath("$.reportedBalance").doesNotExist())
    }
}
