package com.financeangle.app.api

import com.financeangle.app.service.MoneySummary
import com.financeangle.app.service.MoneySummaryService
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
internal class MoneySummaryController(private val service: MoneySummaryService) {

    @GetMapping("/api/money/summary")
    fun currentMonth(): ResponseEntity<MoneySummary> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.currentMonth())
}
