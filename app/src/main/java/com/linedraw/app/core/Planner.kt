package com.linedraw.app.core

enum class AlarmKind { RELOGIN_LEAD, PREFLIGHT, FIRE, EXP_WARN, EXPIRED }

data class PlannedAlarm(val key: String, val atMs: Long, val kind: AlarmKind, val jobId: String? = null, val accountId: String? = null)

/**
 * 決定「需要在哪些時間點叫醒 App」。純函式，平台層（AlarmManager）只負責照單設定。
 * 規則（規格 §4 B1／B3／B5）：
 * - 每個尚未開火的任務：T−reloginLead（重新登入提醒）、T−120 秒（叫醒做預檢）、T（開火）。
 * - 每個帳號：授權到期前的門檻時間點、到期時間點。
 * 已經過去的時間點不排。進行中的任務（抽選中／重試中）由前景服務自己計時，不需要鬧鐘。
 */
object AlarmPlanner {
    const val PREFLIGHT_WAKE_MS = 120_000L

    fun plan(accounts: List<Account>, jobs: List<Job>, settings: Settings, nowMs: Long): List<PlannedAlarm> {
        val out = ArrayList<PlannedAlarm>()
        for (j in jobs) {
            if (j.state != JobState.waiting && j.state != JobState.waiting_login && j.state != JobState.preflight) continue
            val lead = j.fireAtMs - settings.reloginLeadMin * 60_000L
            if (lead > nowMs && !j.reloginNoticeSent) out += PlannedAlarm("job:${j.id}:lead", lead, AlarmKind.RELOGIN_LEAD, jobId = j.id)
            val pre = j.fireAtMs - PREFLIGHT_WAKE_MS
            if (pre > nowMs) out += PlannedAlarm("job:${j.id}:pre", pre, AlarmKind.PREFLIGHT, jobId = j.id)
            if (j.fireAtMs > nowMs) out += PlannedAlarm("job:${j.id}:fire", j.fireAtMs, AlarmKind.FIRE, jobId = j.id)
        }
        for (a in accounts) {
            val exp = a.expiresAtMs ?: continue
            if (a.idToken == null) continue
            val warn = exp - settings.expiryWarnMin * 60_000L
            if (warn > nowMs && a.warnNotifiedFor != exp) out += PlannedAlarm("acct:${a.id}:warn", warn, AlarmKind.EXP_WARN, accountId = a.id)
            if (exp > nowMs && a.expiredNotifiedFor != exp) out += PlannedAlarm("acct:${a.id}:exp", exp, AlarmKind.EXPIRED, accountId = a.id)
        }
        return out.sortedBy { it.atMs }
    }

    /** 前景服務是否需要待命：有進行中的任務，或下一個叫醒點在 [horizonMs] 內。 */
    fun needsForeground(jobs: List<Job>, plan: List<PlannedAlarm>, nowMs: Long, horizonMs: Long = 5 * 60_000L): Boolean {
        if (jobs.any { it.state == JobState.preflight || it.state == JobState.drawing || it.state == JobState.retry_wait }) return true
        return plan.any { it.kind != AlarmKind.EXP_WARN && it.kind != AlarmKind.EXPIRED && it.atMs - nowMs <= horizonMs }
    }
}

/** 偵測並回報時鐘差（只在「無→有」時記一次 CLOCK_SKEW 並通知）。 */
class ClockSkewMonitor(private val sync: ClockSync, private val log: LogBuffer, private val notifier: Notifier) {
    @Volatile private var warned = false
    fun report() {
        if (sync.skewWarning) {
            if (!warned) {
                warned = true
                val s = sync.offsetMs / 1000.0
                val msg = "裝置時鐘與伺服器相差約 %.1f 秒；排程時間已改用校正後的時間，建議到系統設定開啟自動校時".format(s)
                log.warn(LogEvent.CLOCK_SKEW, msg)
                notifier.notify(Notice("clock_skew", NoticeKind.clock_skew, null, msg, sync.now()))
            }
        } else warned = false
    }
}
