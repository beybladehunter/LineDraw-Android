package com.linedraw.app

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.linedraw.app.core.CouponKeys
import com.linedraw.app.core.KeyResolveException
import com.linedraw.app.core.LineConst
import com.linedraw.app.core.ResolvedKey
import com.linedraw.app.data.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 手動貼上連結：一次貼多個、只歸檔進清單（不抽選）；內建測試活動；同步不會讓它們消失。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ManualCatalogTest {
    private lateinit var db: DrawDatabase
    private lateinit var dao: DrawDao
    private lateinit var manual: ManualCatalog

    @Before fun setup() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(context, DrawDatabase::class.java).allowMainThreadQueries().build()
        dao = db.dao()
        manual = ManualCatalog(dao)
    }
    @After fun close() { db.close() }

    private val pastedByUser = """
        https://lin.ee/xENPcUT
        https://lin.ee/SqIrVmW  
        https://lin.ee/p6ZCIu7  
        https://lin.ee/Pb7KZZi  
        https://lin.ee/V7HPOZG
        https://lin.ee/qcqE87f
        https://lin.ee/wPRx2xg
        https://lin.ee/y3H6hk0
        |https://lin.ee/8xJUt0r
        https://lin.ee/96fUUYg
    """.trimIndent()

    @Test fun splitTurnsAMessyPasteIntoCleanLinks() {
        val parts = ManualLinks.split(pastedByUser)
        assertEquals(10, parts.size)
        assertEquals("https://lin.ee/8xJUt0r", parts[8])   // 開頭多出來的「|」要去掉
        assertTrue(parts.all { it.startsWith("https://lin.ee/") && it.none { c -> c.isWhitespace() || c == '|' } })
        // 其他貼法：同一行用空白／逗號／頓號／全形分隔、前後有引號或括號、重複的只留一個
        assertEquals(listOf("https://lin.ee/a", "https://lin.ee/b", "https://lin.ee/c"),
            ManualLinks.split("「https://lin.ee/a」, (https://lin.ee/b)、https://lin.ee/c； https://lin.ee/a"))
        assertTrue(ManualLinks.split("  \n , | ").isEmpty())
    }

    @Test fun addAllFilesEveryLinkIntoTheListAndNeverDraws() = runBlocking {
        val keys = mapOf(
            "https://lin.ee/aaa" to "01M8Y37N52YTJH5DVFW82WYTFD",
            "https://lin.ee/bbb" to "01M8Y3957QHWZRYSZVX8N22TY4",
            "https://lin.ee/dup" to "01M8Y37N52YTJH5DVFW82WYTFD",          // 和第一個同一個活動
        )
        val bareKey = "01M8Y39SHA9W01CXAV1GNP7F07"                          // 不用連網
        val report = manual.addAll(listOf("https://lin.ee/aaa", "https://lin.ee/bbb", "https://lin.ee/dup", "https://lin.ee/bad", bareKey)) { input ->
            keys[input]?.let { ResolvedKey(it, LineConst.APP_ID, null) } ?: throw KeyResolveException("找不到這個連結")
        }
        assertEquals(3, report.added.size)               // aaa、bbb、bareKey
        assertEquals(1, report.already.size)             // dup 指向已加入的 aaa
        assertEquals(listOf("https://lin.ee/bad"), report.failed.map { it.input })
        assertEquals("找不到這個連結", report.failed.single().reason)
        assertEquals(5, report.total)
        assertTrue(report.summary().contains("已加入清單 3 個") && report.summary().contains("1 個失敗"))

        val rows = dao.manualDraws()
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.rowKey.startsWith(MANUAL_PREFIX) && !it.archived && it.startsAt == null && it.endsAt == null })
        assertTrue(rows.all { it.activityKey == "coupon:${LineConst.APP_ID}:${it.rowKey.removePrefix(MANUAL_PREFIX)}" })
        // 只是歸檔：沒有任何抽選紀錄
        assertTrue(dao.legacyRecords().isEmpty())
    }

    @Test fun addingTheSameLinkAgainDoesNotDuplicateOrRename() = runBlocking {
        val key = "01M8Y37N52YTJH5DVFW82WYTFD"
        manual.addAll(listOf(key)) { error("不需要連網") }
        dao.upsertDraws(listOf(dao.draws(listOf("manual:$key")).single().copy(product = "我改過的名稱")))
        val again = manual.addAll(listOf(key)) { error("不需要連網") }
        assertEquals(0, again.added.size)
        assertEquals(1, again.already.size)
        assertEquals("我改過的名稱", dao.draws(listOf("manual:$key")).single().product)
        assertEquals(1, dao.manualCount())
    }

    @Test fun resolverRunsAtMostThreeAtATime() = runBlocking {
        var running = 0; var peak = 0
        val inputs = (1..12).map { "https://lin.ee/x$it" }
        manual.addAll(inputs, parallelism = 3) { input ->
            running++; peak = maxOf(peak, running)
            kotlinx.coroutines.delay(20)
            running--
            ResolvedKey("01M8Y" + input.takeLast(2).padStart(2, '0') + "AAAAAAAAAAAAAAAAAAAAA", LineConst.APP_ID, null)
        }
        assertTrue("同時解析數應 ≤ 3，實際 $peak", peak <= 3)
    }

    @Test fun builtInTestCampaignsAreTenValidDistinctKeys() {
        assertEquals(10, TestCampaigns.all.size)
        assertEquals(10, TestCampaigns.all.map { it.key }.distinct().size)
        assertEquals(10, TestCampaigns.all.map { it.shortUrl }.distinct().size)
        TestCampaigns.all.forEach {
            assertTrue(CouponKeys.isKey(it.key))
            assertTrue(it.shortUrl.startsWith("https://lin.ee/") && !it.shortUrl.contains('|'))
        }
        assertEquals((1..10).map { "測試抽選 %02d".format(it) }, TestCampaigns.all.map { it.title })
        assertTrue(TestCampaigns.all.any { it.shortUrl == "https://lin.ee/8xJUt0r" })
    }

    @Test fun seedAddsTenOnceAndNeverAddsRemovedOnesBack() = runBlocking {
        assertEquals(10, manual.seedTestCampaigns())
        val rows = dao.manualDraws()
        assertEquals(10, rows.size)
        assertTrue(rows.all { TestCampaigns.isTest(it) && it.eligibility() == Eligibility.UNKNOWN && it.couponKey() != null })
        assertTrue("排在清單最後面", rows.all { it.ordinal >= TestCampaigns.ORDINAL_BASE })

        assertEquals("第二次啟動不重複加入", 0, manual.seedTestCampaigns())
        assertEquals(10, dao.manualCount())

        manual.remove(rows.first().rowKey)                  // 使用者刪掉一個
        assertEquals(0, manual.seedTestCampaigns())         // 之後不再自動加回來
        assertEquals(9, dao.manualCount())
    }

    @Test fun seedDoesNotOverwriteAnExistingManualRowWithTheSameKey() = runBlocking {
        val key = TestCampaigns.all[3].key
        manual.addAll(listOf(key)) { error("不需要連網") }
        val mine = dao.draws(listOf("manual:$key")).single()
        assertEquals(9, manual.seedTestCampaigns())         // 已存在的那個不重複
        assertEquals(mine, dao.draws(listOf("manual:$key")).single())
        assertEquals(10, dao.manualCount())
    }

    @Test fun manualAndTestRowsSurviveAFunboxSync() = runBlocking {
        val source = object : CatalogSource {
            override suspend fun fetch(catalog: DrawCatalog) = """
                <div id="page-draws"><div class="draw-store"><div class="draw-store-name">測試店</div>
                <div class="draw-start">抽選時間：2020/01/01 00:00~2099/12/31 23:59</div>
                <div class="draw-item" data-draw-href="https://lin.ee/test" data-draw-id="d1"><div class="draw-product">商品</div></div></div></div>"""
            override suspend fun resolve(url: String) = "https://liff.line.me/app/c/CAMPAIGN"
        }
        val repo = Repository(db, ApplicationProvider.getApplicationContext<Application>(), source) { true }
        manual.seedTestCampaigns()
        manual.addAll(listOf("01M9N0W235JRJ8EMZ4RHPWJCK3x")) { error("不需要連網") }  // 27 碼也是合法編號
        val before = dao.manualDraws().map { it.rowKey }.toSet()
        repo.sync(); repo.sync()
        val after = dao.manualDraws()
        assertEquals(before, after.map { it.rowKey }.toSet())
        assertTrue("同步不得封存手動／測試活動", after.none { it.archived })
    }

    @Test fun fillTitlesOnlyTouchesRowsThatStillHaveNoName() = runBlocking {
        manual.seedTestCampaigns()
        manual.addAll(listOf("01M8Y3957QHWZRYSZVX8N22TY4x")) { error("不需要連網") }   // 一個普通手動活動（占位名稱）
        val asked = mutableListOf<String>()
        val n = manual.fillTitles { key -> asked += key; "真實標題 ${key.takeLast(3)}" }
        assertEquals(11, n)
        val test = dao.manualDraws().first { TestCampaigns.isTest(it) }
        assertTrue(test.product.startsWith("測試抽選") && test.product.contains("・真實標題"))
        assertEquals("第二次不再查", 0, manual.fillTitles { error("不該再查詢") })
        assertTrue(asked.size == 11)
        // 查不到標題（404 等）就保持原樣
        manual.addAll(listOf("01M9N0XJNXWW96WTXWHVNPF9X0y")) { error("不需要連網") }
        assertEquals(0, manual.fillTitles { null })
    }
}
