package com.linedraw.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.room.withTransaction
import com.linedraw.app.core.CouponKeys
import com.linedraw.app.core.ResultPolicy
import com.linedraw.app.core.ResultRecord
import com.linedraw.app.core.ResultStore
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** 清單資料層：Funbox 同步、手動新增活動、抽選紀錄。（抽選本身在 core 套件。） */
class Repository(
    val db: DrawDatabase,
    private val context: Context?,
    private val source: CatalogSource = HttpCatalogSource(),
    private val connectivity: (() -> Boolean)? = null
) {
    val dao = db.dao()
    private val syncMutex = Mutex()
    val results: ResultStore = RoomResultStore(db)

    fun online(): Boolean {
        connectivity?.let { return it() }
        val cm = context?.getSystemService(ConnectivityManager::class.java) ?: return true
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    suspend fun sync(): String = syncMutex.withLock { syncWebsite(DrawCatalog.FUNBOX) }

    private suspend fun syncWebsite(catalog: DrawCatalog): String {
        try {
            require(online()) { "目前離線，顯示上次同步的清單" }
            val html = source.fetch(catalog)
            val now = System.currentTimeMillis()
            val parsed = withContext(Dispatchers.Default) { catalog.parse(html, now).map(catalog::scope) }
            // 每次同步都重新解析；短網址可能改指向新活動，即使 HTML 沒變。
            val urls = coroutineScope {
                val permits = Semaphore(4)
                parsed.map { it.url }.distinct().map { url -> async {
                    permits.withPermit {
                        val resolved = try { withTimeout(25_000) { source.resolve(url) }.also { require(LinkPolicy.allowed(it)) } }
                        catch (e: TimeoutCancellationException) { null }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                        url to resolved
                    }
                } }.awaitAll().toMap()
            }
            val resolved = parsed.map { d -> urls[d.url]?.let { d.copy(activityKey = LinkPolicy.activityKey(it, d.store)) } ?: d }
            val old = dao.currentDraws(false).filter(catalog::owns)
            val newKeys = resolved.map { it.rowKey }.toSet()
            val oldByKey = old.associateBy { it.rowKey }
            val added = resolved.count { it.rowKey !in oldByKey }
            val removed = old.count { it.rowKey !in newKeys }
            val changed = resolved.count { row -> oldByKey[row.rowKey]?.let { it.copy(syncedAt = now) != row } == true }
            val unresolved = resolved.count { LinkPolicy.canonicalUrl(it.activityKey) == null }
            val summary = "${resolved.size} 筆・新增 $added・變更 $changed・封存 $removed" + if (unresolved > 0) "・連結待解析 $unresolved" else ""
            db.withTransaction {
                old.map { it.rowKey }.chunked(900).forEach { dao.archiveRows(it) }
                dao.upsertDraws(resolved)
                dao.meta(Metadata(catalog.metaKey("lastSync"), now.toString()))
                dao.meta(Metadata(catalog.metaKey("sourceHash"), digest(html)))
                dao.meta(Metadata(catalog.metaKey("syncCount"), resolved.size.toString()))
                dao.meta(Metadata(catalog.metaKey("syncSummary"), summary)); dao.meta(Metadata(catalog.metaKey("syncError"), ""))
            }
            return summary
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val reason = when (e) {
                is IllegalArgumentException, is IllegalStateException -> e.message ?: "來源格式異常"
                else -> "連線失敗，保留上次有效資料"
            }
            dao.meta(Metadata(catalog.metaKey("syncError"), reason))
            throw IllegalStateException(reason, e)
        }
    }

    /**
     * 手動貼上連結／編號新增活動（規格 §8）。lin.ee 短網址會連網解析；
     * 手動新增的活動沒有起訖時間，所以只能「立即抽」或「指定時間」。
     */
    suspend fun addManual(input: String, resolver: suspend (String) -> com.linedraw.app.core.ResolvedKey, title: String? = null): Draw {
        val resolved = CouponKeys.parseLocal(input) ?: resolver(input)
        val key = resolved.key
        val rowKey = "manual:$key"
        val existing = dao.draws(listOf(rowKey)).firstOrNull()
        val draw = Draw(
            rowKey = rowKey, sourceId = rowKey, activityKey = resolved.recordKey, store = "手動新增", city = "手動新增",
            product = title?.takeIf { it.isNotBlank() } ?: existing?.product ?: "活動 ${key.take(8)}…",
            url = "https://liff.line.me/${resolved.appId ?: com.linedraw.app.core.LineConst.APP_ID}/c/$key",
            timeLabel = "手動新增（沒有起訖時間）", startsAt = existing?.startsAt, endsAt = existing?.endsAt,
            ordinal = existing?.ordinal ?: -(dao.manualCount() + 1)
        )
        dao.upsertDraws(listOf(draw))
        return draw
    }

    /** 取得活動標題後回填（手動新增時一開始只有編號）。 */
    suspend fun updateTitle(rowKey: String, title: String) {
        val d = dao.draws(listOf(rowKey)).firstOrNull() ?: return
        if (title.isNotBlank() && d.product != title) dao.upsertDraws(listOf(d.copy(product = title)))
    }

    suspend fun removeManual(rowKey: String) { if (rowKey.startsWith("manual:")) dao.deleteDraw(rowKey) }
}

/** 抽選紀錄存在 Room 的 records 表。確定結果不被覆寫，只有 ERROR 可被後續嘗試覆寫。 */
class RoomResultStore(private val db: DrawDatabase) : ResultStore {
    private val dao = db.dao()

    override suspend fun get(accountKey: String, recordKey: String): ResultRecord? =
        dao.record(accountKey, recordKey)?.toResult()

    override suspend fun save(record: ResultRecord): Boolean = db.withTransaction {
        val old = dao.record(record.accountKey, record.recordKey)?.toResult()
        if (!ResultPolicy.canOverwrite(old)) return@withTransaction false
        dao.saveRecord(Record(record.accountKey, record.recordKey, record.title, "", record.status,
            result = record.ticketId ?: "未提供", evidence = record.message, updatedAt = record.updatedAtMs))
        true
    }

    private fun Record.toResult() = ResultRecord(profile, activityKey, status, result.takeIf { it != "未提供" }, evidence, product, updatedAt)
}
