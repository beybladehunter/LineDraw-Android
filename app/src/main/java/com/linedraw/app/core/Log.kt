package com.linedraw.app.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class LogLevel { INFO, WARN, ERROR }

/** 規格 §9 定義的事件名稱。 */
enum class LogEvent {
    LOGIN_OK, LOGIN_FAIL, TOKEN_EXPIRING, TOKEN_EXPIRED, ARMED, PREFLIGHT, FIRE, ATTEMPT, RETRY_WAIT,
    RESULT_WON, RESULT_LOST, RESULT_REVIEW, RESULT_ALREADY, GAVE_UP, PAUSED_LOGIN, RESUMED, SKIPPED, CLOCK_SKEW
}

data class LogEntry(
    val seq: Long,
    val tsMs: Long,
    val level: LogLevel,
    val event: LogEvent,
    val accountName: String? = null,
    val campaign: String? = null,
    val httpStatus: Int? = null,
    val attempt: Int? = null,
    val maxAttempts: Int? = null,
    val elapsedMs: Long? = null,
    val message: String = ""
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "seq" to seq, "tsMs" to tsMs, "level" to level.name, "event" to event.name,
        "accountName" to accountName, "campaign" to campaign, "httpStatus" to httpStatus,
        "attempt" to attempt, "maxAttempts" to maxAttempts, "elapsedMs" to elapsedMs, "message" to message
    )

    companion object {
        fun fromMap(m: Map<String, Any?>): LogEntry? {
            val event = runCatching { LogEvent.valueOf(m.str("event") ?: return null) }.getOrNull() ?: return null
            val level = runCatching { LogLevel.valueOf(m.str("level") ?: "INFO") }.getOrDefault(LogLevel.INFO)
            return LogEntry(
                seq = m.long("seq") ?: return null, tsMs = m.long("tsMs") ?: return null, level = level, event = event,
                accountName = m.str("accountName"), campaign = m.str("campaign"), httpStatus = m.long("httpStatus")?.toInt(),
                attempt = m.long("attempt")?.toInt(), maxAttempts = m.long("maxAttempts")?.toInt(),
                elapsedMs = m.long("elapsedMs"), message = m.str("message") ?: ""
            )
        }
    }
}

/** 規格 §2-4：token、授權碼、code_verifier 一律不寫進 log。遮罩格式＝前 6 碼＋「…」。 */
object Mask {
    fun token(s: String): String = if (s.length <= 6) "…" else s.take(6) + "…"

    private val jwt = Regex("eyJ[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]*")
    private val bearer = Regex("(?i)(bearer\\s+)([A-Za-z0-9._~+/=-]{7,})")
    private val param = Regex("(?i)\\b(code|code_verifier|id_token|access_token|refresh_token|state|verifier|token)=([^&\\s\"'#]+)")
    private val jsonField = Regex("(?i)\"(id_token|access_token|refresh_token|code|code_verifier|state)\"\\s*:\\s*\"([^\"]*)\"")
    private val longOpaque = Regex("[A-Za-z0-9_-]{40,}")

    fun text(input: String): String {
        var s = input
        s = jwt.replace(s) { token(it.value) }
        s = bearer.replace(s) { it.groupValues[1] + token(it.groupValues[2]) }
        s = param.replace(s) { it.groupValues[1] + "=" + token(it.groupValues[2]) }
        s = jsonField.replace(s) { "\"" + it.groupValues[1] + "\":\"" + token(it.groupValues[2]) + "\"" }
        s = longOpaque.replace(s) { token(it.value) }
        return s
    }
}

interface LogSink {
    fun append(entry: LogEntry)
    fun load(): List<LogEntry>
    fun rewrite(entries: List<LogEntry>)
}

/** 以 JSON Lines 檔保存 log；超過兩倍容量時整檔壓縮回容量。 */
class FileLogSink(private val file: File, private val capacity: Int = LogBuffer.DEFAULT_CAPACITY) : LogSink {
    private var lines = -1

    @Synchronized
    override fun append(entry: LogEntry) {
        runCatching {
            file.parentFile?.mkdirs()
            file.appendText(Json.stringify(entry.toMap()) + "\n")
            if (lines < 0) lines = file.useLines { it.count() } else lines++
            if (lines > capacity * 2) rewrite(load().takeLast(capacity))
        }
    }

    @Synchronized
    override fun load(): List<LogEntry> = runCatching {
        if (!file.exists()) emptyList()
        else file.readLines().mapNotNull { l -> Json.parseObject(l)?.let(LogEntry::fromMap) }
    }.getOrDefault(emptyList())

    @Synchronized
    override fun rewrite(entries: List<LogEntry>) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeText(entries.joinToString("") { Json.stringify(it.toMap()) + "\n" })
            if (!tmp.renameTo(file)) { file.writeText(tmp.readText()); tmp.delete() }
            lines = entries.size
        }
    }
}

/** 最近 [capacity] 筆 log（預設 2000），寫入前就遮罩。 */
class LogBuffer(
    private val timeSource: () -> Long,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val sink: LogSink? = null
) {
    private val lock = Any()
    private val items = ArrayDeque<LogEntry>()
    private var nextSeq = 1L
    private val state = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> get() = state

    init {
        sink?.load()?.takeLast(capacity)?.forEach { items.addLast(it); nextSeq = maxOf(nextSeq, it.seq + 1) }
        state.value = items.toList()
    }

    fun add(
        level: LogLevel, event: LogEvent, message: String,
        accountName: String? = null, campaign: String? = null, httpStatus: Int? = null,
        attempt: Int? = null, maxAttempts: Int? = null, elapsedMs: Long? = null
    ): LogEntry {
        synchronized(lock) {
            val e = LogEntry(nextSeq++, timeSource(), level, event, accountName?.let(Mask::text), campaign?.let(Mask::text),
                httpStatus, attempt, maxAttempts, elapsedMs, Mask.text(message))
            items.addLast(e)
            while (items.size > capacity) items.removeFirst()
            state.value = items.toList()
            sink?.append(e)
            return e
        }
    }

    fun info(event: LogEvent, message: String, accountName: String? = null, campaign: String? = null, httpStatus: Int? = null,
             attempt: Int? = null, maxAttempts: Int? = null, elapsedMs: Long? = null) =
        add(LogLevel.INFO, event, message, accountName, campaign, httpStatus, attempt, maxAttempts, elapsedMs)

    fun warn(event: LogEvent, message: String, accountName: String? = null, campaign: String? = null, httpStatus: Int? = null,
             attempt: Int? = null, maxAttempts: Int? = null, elapsedMs: Long? = null) =
        add(LogLevel.WARN, event, message, accountName, campaign, httpStatus, attempt, maxAttempts, elapsedMs)

    fun error(event: LogEvent, message: String, accountName: String? = null, campaign: String? = null, httpStatus: Int? = null,
              attempt: Int? = null, maxAttempts: Int? = null, elapsedMs: Long? = null) =
        add(LogLevel.ERROR, event, message, accountName, campaign, httpStatus, attempt, maxAttempts, elapsedMs)

    fun snapshot(): List<LogEntry> = synchronized(lock) { items.toList() }
    fun since(seq: Long, limit: Int = capacity): List<LogEntry> = snapshot().filter { it.seq > seq }.takeLast(limit)

    fun clear() = synchronized(lock) { items.clear(); state.value = emptyList(); sink?.rewrite(emptyList()) }

    /** 匯出文字（匯出前再遮罩一次，保險）。 */
    fun export(zone: ZoneId = ZoneId.systemDefault()): String = snapshot().joinToString("\n") { format(it, zone) }

    companion object {
        const val DEFAULT_CAPACITY = 2000
        private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

        fun format(e: LogEntry, zone: ZoneId = ZoneId.systemDefault()): String {
            val ts = fmt.format(Instant.ofEpochMilli(e.tsMs).atZone(zone))
            val parts = buildList {
                add("$ts ${e.level.name.padEnd(5)} ${e.event.name}")
                e.accountName?.let { add("帳號=$it") }
                e.campaign?.let { add("活動=$it") }
                e.httpStatus?.let { add("HTTP $it") }
                if (e.attempt != null) add("第 ${e.attempt}${e.maxAttempts?.let { m -> "/$m" } ?: ""} 次")
                e.elapsedMs?.let { add("${it}ms") }
                add(e.message)
            }
            return Mask.text(parts.joinToString(" | "))
        }
    }
}
