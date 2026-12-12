package com.linedraw.app.data

import com.linedraw.app.core.LineConst
import com.linedraw.app.core.CouponKeys
import com.linedraw.app.core.ResolvedKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout

/** 手動新增（貼上連結／編號）與內建測試活動的資料列，rowKey 一律以這個前綴開頭；同步不會碰它們。 */
const val MANUAL_PREFIX = "manual:"

/**
 * 貼上的一大段文字 → 一個個連結或編號。
 * 以空白、換行、逗號、分號、頓號、豎線分隔；去掉前後的引號與括號；重複的只留一個。
 * （一次貼很多個：每行一個、用空白隔開、或整段從聊天室複製都可以。）
 */
object ManualLinks {
    private val separators = Regex("[\\s,;，、；|｜]+")
    private const val STRIP = "\"'“”‘’「」『』<>()（）[]【】"

    fun split(text: String): List<String> =
        text.split(separators).map { s -> s.trim { it in STRIP } }.filter { it.isNotEmpty() }.distinct()
}

/** 一次貼上多個之後的結果。 */
data class ManualAddReport(val added: List<Draw>, val already: List<Draw>, val failed: List<Failure>) {
    data class Failure(val input: String, val reason: String)

    val total: Int get() = added.size + already.size + failed.size

    fun summary(): String = buildString {
        append("已加入清單 ${added.size} 個")
        if (already.isNotEmpty()) append("・${already.size} 個本來就在清單裡")
        if (failed.isNotEmpty()) append("・${failed.size} 個失敗")
    }
}

/** 內建的測試抽選活動（維護者自己建立的測試用抽選，用來驗證抽選流程）。 */
data class TestCampaign(val title: String, val shortUrl: String, val key: String)

object TestCampaigns {
    const val STORE = "測試活動"
    const val CITY = "測試"
    /** 資料庫 metadata 裡記錄「已經加入過」的旗標；使用者刪掉之後不會再自動加回來。 */
    const val SEEDED_KEY = "testCampaignsSeeded"
    const val SEED_VERSION = "1"
    /** 排在清單最後面，不擠掉真正的活動。 */
    const val ORDINAL_BASE = 1_000_000

    val all: List<TestCampaign> = listOf(
        TestCampaign("測試抽選 01", "https://lin.ee/xENPcUT", "01M8Y37N52YTJH5DVFW82WYTFD"),
        TestCampaign("測試抽選 02", "https://lin.ee/SqIrVmW", "01M8Y3957QHWZRYSZVX8N22TY4"),
        TestCampaign("測試抽選 03", "https://lin.ee/p6ZCIu7", "01M8Y39SHA9W01CXAV1GNP7F07"),
        TestCampaign("測試抽選 04", "https://lin.ee/Pb7KZZi", "01M8Y3A5Q9MFDQW13PS1RFSJGH"),
        TestCampaign("測試抽選 05", "https://lin.ee/V7HPOZG", "01M8Y3AJRQMM5K6S0DET2APCDF"),
        TestCampaign("測試抽選 06", "https://lin.ee/qcqE87f", "01M9N0W235JRJ8EMZ4RHPWJCK3"),
        TestCampaign("測試抽選 07", "https://lin.ee/wPRx2xg", "01M9N0XJNXWW96WTXWHVNPF9X0"),
        TestCampaign("測試抽選 08", "https://lin.ee/y3H6hk0", "01M9N0YEW3H4CVRHHHWFC70Q1B"),
        TestCampaign("測試抽選 09", "https://lin.ee/8xJUt0r", "01M9N0Z09M96JQJESQN5K5QXDF"),
        TestCampaign("測試抽選 10", "https://lin.ee/96fUUYg", "01M9N10J86W692HJWPR0Q4RX5C")
    )

    fun isTest(d: Draw) = d.rowKey.startsWith(MANUAL_PREFIX) && d.store == STORE
}

/**
 * 手動新增活動的資料層：貼上的連結／編號解析成活動編號後**歸檔進抽選清單**（不會自動抽，
 * 之後和其他活動一樣勾選、按「抽選／排程」走正常流程）；也負責內建測試活動與標題回填。
 */
class ManualCatalog(private val dao: DrawDao) {

    private fun liffUrl(appId: String?, key: String) = "https://liff.line.me/${appId ?: LineConst.APP_ID}/c/$key"

    /**
     * 一次加入多個。每個連結各自解析（lin.ee 短網址要連網，最多同時 [parallelism] 個）；
     * 單一個失敗不影響其他。已經在清單裡的不重複加入、也不覆蓋名稱。
     */
    suspend fun addAll(
        inputs: List<String>,
        parallelism: Int = 3,
        resolveTimeoutMs: Long = 30_000,
        resolver: suspend (String) -> ResolvedKey
    ): ManualAddReport {
        val gate = Semaphore(parallelism)
        val resolved: List<Pair<String, Result<ResolvedKey>>> = coroutineScope {
            inputs.map { input ->
                async {
                    gate.withPermit {
                        input to try {
                            Result.success(CouponKeys.parseLocal(input) ?: withTimeout(resolveTimeoutMs) { resolver(input) })
                        } catch (e: TimeoutCancellationException) {
                            Result.failure(IllegalStateException("解析連結逾時"))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Result.failure(e)
                        }
                    }
                }
            }.awaitAll()
        }

        val added = mutableListOf<Draw>()
        val already = mutableListOf<Draw>()
        val failed = mutableListOf<ManualAddReport.Failure>()
        var nextOrdinal = -(dao.manualCount() + 1)
        val seenKeys = mutableSetOf<String>()
        for ((input, result) in resolved) {
            val r = result.getOrElse { e ->
                failed += ManualAddReport.Failure(input, e.message?.takeIf { it.isNotBlank() } ?: "無法解析")
                continue
            }
            val rowKey = MANUAL_PREFIX + r.key
            val existing = dao.draws(listOf(rowKey)).firstOrNull()
            if (existing != null || !seenKeys.add(r.key)) {
                (existing ?: added.firstOrNull { it.rowKey == rowKey })?.let { already += it }
                continue
            }
            val draw = Draw(
                rowKey = rowKey, sourceId = rowKey, activityKey = "coupon:${r.appId ?: LineConst.APP_ID}:${r.key}",
                store = "手動新增", city = "手動新增", product = "活動 ${r.key.take(8)}…", url = liffUrl(r.appId, r.key),
                timeLabel = "手動新增（沒有起訖時間）", startsAt = null, endsAt = null, ordinal = nextOrdinal--
            )
            dao.upsertDraws(listOf(draw))
            added += draw
        }
        return ManualAddReport(added, already, failed)
    }

    suspend fun remove(rowKey: String) {
        if (rowKey.startsWith(MANUAL_PREFIX)) dao.deleteDraw(rowKey)
    }

    /**
     * 第一次（或從舊版升級後第一次）啟動時加入內建測試活動。之後使用者刪掉就不會再加回來；
     * 已經存在的同編號活動不重複、不覆蓋。活動編號直接內建，離線也能加入。回傳這次新加入的數量。
     */
    suspend fun seedTestCampaigns(): Int {
        if (dao.meta(TestCampaigns.SEEDED_KEY)?.value == TestCampaigns.SEED_VERSION) return 0
        var n = 0
        TestCampaigns.all.forEachIndexed { i, t ->
            val rowKey = MANUAL_PREFIX + t.key
            if (dao.draws(listOf(rowKey)).isEmpty()) {
                dao.upsertDraws(listOf(Draw(
                    rowKey = rowKey, sourceId = rowKey, activityKey = "coupon:${LineConst.APP_ID}:${t.key}",
                    store = TestCampaigns.STORE, city = TestCampaigns.CITY, product = t.title, url = liffUrl(null, t.key),
                    timeLabel = "測試活動（${t.shortUrl}）", startsAt = null, endsAt = null, ordinal = TestCampaigns.ORDINAL_BASE + i
                )))
                n++
            }
        }
        dao.meta(Metadata(TestCampaigns.SEEDED_KEY, TestCampaigns.SEED_VERSION))
        return n
    }

    private fun keyOf(d: Draw): String? = d.activityKey.split(':').takeIf { it.size == 3 && it[0] == "coupon" }?.get(2)

    /** 這一列的名稱還只是編號占位（沒查過真正的標題）。 */
    private fun needsTitle(d: Draw): Boolean =
        if (d.store == TestCampaigns.STORE) !d.product.contains('・') else d.product.startsWith("活動 ") && d.product.endsWith("…")

    /**
     * 有可用授權時，替還沒有名稱的手動／測試活動回填真正的標題（只查詢，不抽選）。
     * [fetchTitle] 傳入活動編號，查不到回 null。回傳這次更新的筆數。
     */
    suspend fun fillTitles(fetchTitle: suspend (String) -> String?): Int {
        var n = 0
        for (d in dao.manualDraws().filter(::needsTitle)) {
            val key = keyOf(d) ?: continue
            val title = fetchTitle(key)?.trim().orEmpty()
            if (title.isEmpty()) continue
            val name = if (d.store == TestCampaigns.STORE) "${d.product}・$title" else title
            dao.upsertDraws(listOf(d.copy(product = name)))
            n++
        }
        return n
    }
}
