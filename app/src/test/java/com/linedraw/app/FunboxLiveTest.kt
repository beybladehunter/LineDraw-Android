package com.linedraw.app

import com.linedraw.app.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * 規格 §8 來源可用性驗證 ①：對**真實 Funbox**（https://uxux11.github.io/funbox-line/）做 GET 並解析，筆數必須 > 0。
 * 只讀公開頁面；需要網路。
 */
class FunboxLiveTest {
    @Test fun realFunboxPageFetchesAndParses() = runBlocking {
        val html = HttpCatalogSource().fetch(DrawCatalog.FUNBOX)
        val rows = DrawCatalog.FUNBOX.parse(html)
        println("FUNBOX_LIVE rows=${rows.size} stores=${rows.map { it.store }.distinct().size} withTimes=${rows.count { it.startsAt != null && it.endsAt != null }} ids=${Regex("data-draw-id").findAll(html).count()} lin.ee=${Regex("lin\\.ee").findAll(html).count()}")
        assertTrue("Funbox 解析筆數應 > 0", rows.isNotEmpty())
        assertTrue(rows.all { LinkPolicy.allowed(it.url) })
        assertTrue(rows.all { it.store.isNotBlank() && it.product.isNotBlank() })
        assertEquals("rowKey 不可重複", rows.size, rows.map { it.rowKey }.distinct().size)
    }

    @Test fun shortLinkOfARealRowResolvesToACouponKey() = runBlocking {
        val rows = DrawCatalog.FUNBOX.parse(HttpCatalogSource().fetch(DrawCatalog.FUNBOX))
        val sample = rows.first { it.url.startsWith("https://lin.ee/") }
        val canonical = HttpCatalogSource().resolve(sample.url)
        println("FUNBOX_RESOLVE ${sample.url} -> $canonical")
        assertTrue(Regex("^https://liff\\.line\\.me/[0-9A-Za-z-]+/c/[0-9A-Za-z]{20,40}$").matches(canonical))
    }
}
