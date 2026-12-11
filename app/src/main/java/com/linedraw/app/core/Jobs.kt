package com.linedraw.app.core

import java.io.File

enum class JobMode { at_start, at_time, now }

enum class JobState {
    waiting, waiting_login, preflight, drawing, retry_wait, paused_login, done, gave_up, skipped_needs_login, cancelled;

    val terminal: Boolean get() = this == done || this == gave_up || this == skipped_needs_login || this == cancelled
}

/**
 * 一個任務＝（一個帳號、一個活動、模式）。多帳號的抽選會展開成多個任務。
 * 全部欄位都會持久化，App 重啟後可恢復。
 */
data class Job(
    val id: String,
    val campaignKey: String,
    /** 結果紀錄使用的活動識別（沿用既有的 coupon:{appId}:{key}）。 */
    val recordKey: String,
    val title: String,
    val accountId: String,
    val mode: JobMode,
    /** 預定開火時間（校正後的毫秒 epoch）。mode=now 時是建立時間。 */
    val fireAtMs: Long,
    val startMs: Long?,
    val endMs: Long?,
    val state: JobState,
    /** 已用掉的嘗試次數（含第一次）。 */
    val attempt: Int = 0,
    val maxAttempts: Int = 30,
    val nextRetryAtMs: Long? = null,
    val result: String? = null,
    val message: String? = null,
    val reloginNoticeSent: Boolean = false,
    val expiringNoticeSent: Boolean = false,
    /** 上一次 POST 結果不確定（逾時／斷線），下一次嘗試前必須先 GET 狀態。 */
    val uncertain: Boolean = false,
    val createdAtMs: Long = 0,
    val updatedAtMs: Long = 0
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "id" to id, "campaignKey" to campaignKey, "recordKey" to recordKey, "title" to title, "accountId" to accountId,
        "mode" to mode.name, "fireAtMs" to fireAtMs, "startMs" to startMs, "endMs" to endMs, "state" to state.name,
        "attempt" to attempt, "maxAttempts" to maxAttempts, "nextRetryAtMs" to nextRetryAtMs, "result" to result,
        "message" to message, "reloginNoticeSent" to reloginNoticeSent, "expiringNoticeSent" to expiringNoticeSent,
        "uncertain" to uncertain, "createdAtMs" to createdAtMs, "updatedAtMs" to updatedAtMs
    )

    companion object {
        fun fromMap(m: Map<String, Any?>): Job? = runCatching {
            Job(
                id = m.str("id")!!, campaignKey = m.str("campaignKey")!!, recordKey = m.str("recordKey") ?: "coupon:${LineConst.APP_ID}:${m.str("campaignKey")}",
                title = m.str("title") ?: "", accountId = m.str("accountId")!!, mode = JobMode.valueOf(m.str("mode")!!),
                fireAtMs = m.long("fireAtMs")!!, startMs = m.long("startMs"), endMs = m.long("endMs"),
                state = JobState.valueOf(m.str("state")!!), attempt = m.long("attempt")?.toInt() ?: 0,
                maxAttempts = m.long("maxAttempts")?.toInt() ?: 30, nextRetryAtMs = m.long("nextRetryAtMs"),
                result = m.str("result"), message = m.str("message"),
                reloginNoticeSent = m.bool("reloginNoticeSent") ?: false, expiringNoticeSent = m.bool("expiringNoticeSent") ?: false,
                uncertain = m.bool("uncertain") ?: false, createdAtMs = m.long("createdAtMs") ?: 0, updatedAtMs = m.long("updatedAtMs") ?: 0
            )
        }.getOrNull()
    }
}

interface JobStore {
    fun load(): List<Job>
    fun save(jobs: List<Job>)
}

class MemoryJobStore : JobStore {
    var data: List<Job> = emptyList()
    var saves = 0
    override fun load() = data
    override fun save(jobs: List<Job>) { data = jobs; saves++ }
}

class FileJobStore(private val file: File) : JobStore {
    @Synchronized
    override fun load(): List<Job> = runCatching {
        if (!file.exists()) emptyList() else (Json.parseArray(file.readText()) ?: emptyList()).mapNotNull { m ->
            @Suppress("UNCHECKED_CAST") (m as? Map<String, Any?>)?.let(Job::fromMap)
        }
    }.getOrDefault(emptyList())

    @Synchronized
    override fun save(jobs: List<Job>) { AtomicFile.write(file, Json.stringify(jobs.map { it.toMap() })) }
}

// ───────────────────────── 抽選結果紀錄 ─────────────────────────

/** 每帳號每活動一筆。status＝WON／LOST／REVIEW／其他 LINE 狀態，或 ERROR。 */
data class ResultRecord(
    val accountKey: String, val recordKey: String, val status: String,
    val ticketId: String?, val message: String, val title: String, val updatedAtMs: Long
) {
    val isDefinite: Boolean get() = !status.equals("ERROR", true)
}

interface ResultStore {
    suspend fun get(accountKey: String, recordKey: String): ResultRecord?
    /** 回傳是否真的寫入。確定結果不被覆寫，只有 ERROR 可被後續嘗試覆寫。 */
    suspend fun save(record: ResultRecord): Boolean
}

object ResultPolicy {
    fun canOverwrite(old: ResultRecord?): Boolean = old == null || !old.isDefinite
}

class MemoryResultStore : ResultStore {
    val data = LinkedHashMap<Pair<String, String>, ResultRecord>()
    override suspend fun get(accountKey: String, recordKey: String) = data[accountKey to recordKey]
    override suspend fun save(record: ResultRecord): Boolean {
        val k = record.accountKey to record.recordKey
        if (!ResultPolicy.canOverwrite(data[k])) return false
        data[k] = record
        return true
    }
}

// ───────────────────────── 通知 ─────────────────────────

enum class NoticeKind {
    relogin_needed, token_expiring, token_expired, gave_up, clock_skew,
    /** 以下是 Android 版額外的種類。 */
    job_skipped, job_result, job_resumed
}

data class Notice(val id: String, val kind: NoticeKind, val accountId: String?, val message: String, val atMs: Long = 0, val jobId: String? = null)

/** 平台實作：Android＝系統通知；測試＝收集到清單。 */
interface Notifier {
    fun notify(notice: Notice)
}

class CollectingNotifier : Notifier {
    val notices = java.util.concurrent.CopyOnWriteArrayList<Notice>()
    override fun notify(notice: Notice) { notices.add(notice) }
    fun of(kind: NoticeKind) = notices.filter { it.kind == kind }
}
