package com.linedraw.app.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

class ArmRequest(
    val campaignKey: String,
    val recordKey: String? = null,
    val title: String,
    val startMs: Long?,
    val endMs: Long?,
    val accountIds: List<String>,
    val mode: JobMode,
    val fireAtMs: Long? = null
)

sealed class ArmResult {
    data class Ok(val jobs: List<Job>, val notes: List<String>) : ArmResult()
    data class Rejected(val message: String) : ArmResult()
}

/**
 * 定時抽選的核心：任務建立、預檢（T−90 秒）、準點開火、重試、授權到期與重新登入接續（規格 §4–§6）。
 * 只依賴抽象介面（時鐘、HTTP、儲存、通知），不依賴 Android，可用假時鐘＋假 HTTP 做單元測試。
 */
class DrawCoordinator(
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val sync: ClockSync,
    private val accounts: AccountManager,
    private val store: JobStore,
    private val api: CouponApi,
    private val settings: () -> Settings,
    private val notifier: Notifier,
    private val log: LogBuffer,
    private val results: ResultStore,
    private val zone: ZoneId = ZoneId.systemDefault(),
    maxParallel: Int = MAX_PARALLEL,
    private val newId: () -> String = { UUID.randomUUID().toString() }
) {
    companion object {
        const val MAX_PARALLEL = 5
        const val PREFLIGHT_MS = 90_000L
        const val SECOND_CHECK_MS = 2_000L
        /**
         * 定時抽選的第一次請求在「預定時間 + 這個值」才送出（立即抽不受影響）。
         * 時鐘靠 LINE 回應的 Date 標頭校正，精度只有 1 秒；寧可晚半秒，也不要比活動開始時間早送。
         * 顯示的預定時間、授權覆蓋判斷、預檢時間都仍以預定時間計算。
         */
        const val FIRE_BIAS_MS = 500L
        /** 授權要撐過開火時間再多 60 秒緩衝（B3）。 */
        const val AUTH_BUFFER_MS = 60_000L
        const val AUTH_WATCH_MS = 10_000L
        const val ID_TOKEN_LIFETIME_MS = 3_600_000L
        /** App 長時間沒開、錯過預定時間且活動沒有結束時間可判斷時，超過這個延遲就不補抽。 */
        const val MAX_LATE_MS = 10 * 60_000L
    }

    private val lock = Any()
    private val state = MutableStateFlow(store.load())
    val jobs: StateFlow<List<Job>> get() = state

    private val runners = HashMap<String, kotlinx.coroutines.Job>()
    private val wakers = HashMap<String, Channel<Unit>>()
    private val accountLocks = HashMap<String, Mutex>()
    private val parallel = Semaphore(maxParallel)
    private val watcherWake = Channel<Unit>(Channel.CONFLATED)
    private var watcher: kotlinx.coroutines.Job? = null

    private enum class Phase { WAIT, ATTEMPTS }

    // ───────────────────────── 對外 API ─────────────────────────

    fun job(id: String): Job? = state.value.firstOrNull { it.id == id }

    /** App 啟動時呼叫：載入持久化的任務並恢復執行（B5：重啟後恢復排程）。 */
    fun start() {
        synchronized(lock) {
            if (watcher != null) return
            state.value = store.load()
        }
        watcher = scope.launch { watchAccounts() }
        for (j in state.value.filter { !it.state.terminal }) {
            when (j.state) {
                JobState.waiting, JobState.waiting_login, JobState.preflight -> launchRunner(j.id, Phase.WAIT)
                JobState.drawing, JobState.retry_wait -> {
                    log.info(LogEvent.RESUMED, "App 重新啟動，接續進行中的任務；下一次嘗試前先查詢狀態，不盲目重送",
                        accountName = nameOf(j), campaign = j.title, attempt = j.attempt, maxAttempts = j.maxAttempts)
                    update(j.id) { it.copy(uncertain = true) }
                    launchRunner(j.id, Phase.ATTEMPTS)
                }
                JobState.paused_login -> {
                    val a = accounts.get(j.accountId)
                    if (a != null && accounts.usableToken(a) != null) resumePaused(j.id)
                }
                else -> {}
            }
        }
    }

    suspend fun arm(req: ArmRequest): ArmResult {
        val now = sync.now()
        val s = settings()
        if (req.accountIds.isEmpty()) return ArmResult.Rejected("請先選擇至少一個帳號")
        if (req.endMs != null && now >= req.endMs) return ArmResult.Rejected("這個活動已結束（${fmt(req.endMs)}），不能再抽選")
        val fireAt: Long = when (req.mode) {
            JobMode.now -> now
            JobMode.at_start -> req.startMs ?: return ArmResult.Rejected("這個活動沒有開始時間，請改選「指定時間」或「立即抽」")
            JobMode.at_time -> req.fireAtMs ?: return ArmResult.Rejected("請指定抽選時間")
        }
        if (req.mode == JobMode.at_time && req.startMs != null && fireAt < req.startMs)
            return ArmResult.Rejected("指定的時間（${fmt(fireAt)}）早於活動開始時間（${fmt(req.startMs)}）；開始前不抽。若要現在就抽請按「立即抽」")
        if (req.mode != JobMode.now && req.endMs != null && fireAt >= req.endMs)
            return ArmResult.Rejected("預定時間（${fmt(fireAt)}）不早於活動結束時間（${fmt(req.endMs)}）")
        val recordKey = req.recordKey ?: "coupon:${LineConst.APP_ID}:${req.campaignKey}"
        val created = ArrayList<Job>()
        val notes = ArrayList<String>()
        for (accountId in req.accountIds.distinct()) {
            val a = accounts.get(accountId) ?: run { notes += "找不到帳號，已略過"; null } ?: continue
            if (state.value.any { it.accountId == accountId && it.campaignKey == req.campaignKey && !it.state.terminal }) {
                notes += "${a.displayName}：這個活動已經有排程中的任務"; continue
            }
            val prior = results.get(a.recordKey, recordKey)
            if (prior != null && prior.isDefinite) {
                notes += "${a.displayName}：已有結果（${prior.status}），不重複抽選"; continue
            }
            val sufficient = if (req.mode == JobMode.now) accounts.usableToken(a, now) != null
                             else accounts.validUntil(a, fireAt + AUTH_BUFFER_MS)
            var st = JobState.waiting
            var msg: String? = null
            if (!sufficient) {
                if (req.mode == JobMode.now) { notes += "${a.displayName}：授權已過期，請先重新登入"; continue }
                st = JobState.waiting_login
                msg = reloginBanner(fireAt, now)
            }
            val job = Job(
                id = newId(), campaignKey = req.campaignKey, recordKey = recordKey, title = req.title, accountId = accountId,
                mode = req.mode, fireAtMs = fireAt, startMs = req.startMs, endMs = req.endMs, state = st,
                maxAttempts = if (s.retryEnabled) s.retryMaxAttempts else 1, message = msg, createdAtMs = now, updatedAtMs = now
            )
            synchronized(lock) { state.value = state.value + job; store.save(state.value) }
            created += job
            log.info(LogEvent.ARMED,
                when (req.mode) {
                    JobMode.now -> "立即抽"
                    JobMode.at_start -> "排程於活動開始時間 ${fmt(fireAt)}"
                    JobMode.at_time -> "排程於 ${fmt(fireAt)}"
                } + "；最多嘗試 ${job.maxAttempts} 次（含第一次）",
                accountName = a.displayName, campaign = req.title, maxAttempts = job.maxAttempts)
            if (msg != null) log.warn(LogEvent.ARMED, msg, accountName = a.displayName, campaign = req.title)
            launchRunner(job.id, if (req.mode == JobMode.now) Phase.ATTEMPTS else Phase.WAIT, needStatus = true)
        }
        if (created.isEmpty()) return ArmResult.Rejected(notes.joinToString("；").ifBlank { "沒有可排程的帳號" })
        return ArmResult.Ok(created, notes)
    }

    fun cancel(jobId: String) {
        val j = job(jobId) ?: return
        if (j.state.terminal) return
        runners.remove(jobId)?.cancel()
        update(jobId) { it.copy(state = JobState.cancelled, message = "已由使用者取消", nextRetryAtMs = null) }
        log.info(LogEvent.SKIPPED, "使用者取消任務（已用 ${j.attempt} 次嘗試）", accountName = nameOf(j), campaign = j.title, attempt = j.attempt, maxAttempts = j.maxAttempts)
    }

    /** 清掉已結束的任務（畫面上的「清除已完成」）。 */
    fun clearFinished() = synchronized(lock) { state.value = state.value.filterNot { it.state.terminal }; store.save(state.value) }

    /**
     * 登入成功（並通過 sub 驗證）後呼叫：暫停中的任務在活動仍在期間且嘗試次數未用盡時自動接續（B4），
     * 等待中的任務重新評估授權是否足夠。
     */
    fun onLoginCompleted(accountId: String) {
        for (j in state.value.filter { it.accountId == accountId && !it.state.terminal }) {
            when (j.state) {
                JobState.paused_login -> resumePaused(j.id)
                else -> wake(j.id)
            }
        }
        watcherWake.trySend(Unit)
    }

    fun onAccountRemoved(accountId: String) {
        for (j in state.value.filter { it.accountId == accountId && !it.state.terminal }) {
            runners.remove(j.id)?.cancel()
            update(j.id) { it.copy(state = JobState.cancelled, message = "帳號已移除", nextRetryAtMs = null) }
        }
        watcherWake.trySend(Unit)
    }

    /** 鬧鐘或設定變更時叫醒所有等待中的計時迴圈，立即重新評估。 */
    fun poke() {
        synchronized(lock) { wakers.values.forEach { it.trySend(Unit) } }
        watcherWake.trySend(Unit)
    }

    // ───────────────────────── 任務狀態 ─────────────────────────

    private fun update(id: String, f: (Job) -> Job): Job? = synchronized(lock) {
        val cur = state.value.firstOrNull { it.id == id } ?: return null
        val next = f(cur).copy(updatedAtMs = sync.now())
        state.value = state.value.map { if (it.id == id) next else it }
        store.save(state.value)
        next
    }

    private fun wake(id: String) { synchronized(lock) { wakers[id]?.trySend(Unit) } }
    private fun wakerOf(id: String): Channel<Unit> = synchronized(lock) { wakers.getOrPut(id) { Channel(Channel.CONFLATED) } }
    private fun accountLock(id: String): Mutex = synchronized(lock) { accountLocks.getOrPut(id) { Mutex() } }

    private suspend fun sleepOrWake(id: String, ms: Long) {
        if (ms <= 0) return
        withTimeoutOrNull(ms) { wakerOf(id).receive() }
    }

    private fun nameOf(j: Job) = accounts.get(j.accountId)?.displayName
    private fun fmt(ms: Long): String = DateTimeFormatter.ofPattern("MM/dd HH:mm:ss").withZone(zone).format(Instant.ofEpochMilli(ms))
    private fun hm(ms: Long): String = DateTimeFormatter.ofPattern("HH:mm").withZone(zone).format(Instant.ofEpochMilli(ms))

    /** B3：授權會在抽選開始前過期 → 畫面標示請在 HH:mm 之後重新登入（token 壽命 1 小時，新的 token 要撐到 T＋緩衝）。 */
    private fun reloginBanner(fireAt: Long, now: Long): String {
        val earliest = fireAt + AUTH_BUFFER_MS - ID_TOKEN_LIFETIME_MS
        return if (earliest <= now) "此帳號授權會在抽選開始前過期，請現在重新登入"
        else "此帳號授權會在抽選開始前過期，請在 ${hm(earliest)} 之後重新登入"
    }

    private fun launchRunner(id: String, phase: Phase, needStatus: Boolean = true) {
        runners[id]?.cancel()
        wakerOf(id)
        val handle = scope.launch {
            try {
                runJob(id, phase, needStatus)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val j = job(id)
                log.error(LogEvent.GAVE_UP, "任務發生內部錯誤：${e.javaClass.simpleName} ${e.message ?: ""}", accountName = j?.let(::nameOf), campaign = j?.title)
                if (j != null && !j.state.terminal)
                    update(id) { it.copy(state = JobState.gave_up, message = "內部錯誤：${e.message ?: e.javaClass.simpleName}") }
            }
        }
        runners[id] = handle
    }

    // ───────────────────────── 任務執行 ─────────────────────────

    private suspend fun runJob(id: String, phase: Phase, needStatus: Boolean) {
        var statusKnownPending = false
        if (phase == Phase.WAIT) {
            if (!waitForPreflight(id)) return
            val j = job(id) ?: return
            val late = sync.now() - j.fireAtMs
            if (late > 0 && j.mode != JobMode.now) {
                if (j.endMs != null && sync.now() >= j.endMs) { giveUp(id, "活動已結束，沒有補抽", notify = true); return }
                if (j.endMs == null && late > MAX_LATE_MS) {
                    giveUp(id, "已超過預定時間 ${late / 60_000} 分鐘（App 當時沒有執行），未補抽", notify = true); return
                }
            }
            when (val p = preflight(id)) {
                is Pre.Ended -> return
                is Pre.Proceed -> statusKnownPending = p.statusPending
            }
            if (!statusKnownPending) {
                // 預檢沒拿到狀態：T−2 秒再查一次，讓 T 時刻的第一個 POST 不必先等 GET（B8 的「抽之前先 GET」）。
                waitUntilFire(id, SECOND_CHECK_MS)
                when (val p = preflight(id, second = true)) {
                    is Pre.Ended -> return
                    is Pre.Proceed -> statusKnownPending = p.statusPending
                }
            }
            waitUntilFire(id)
            val j2 = job(id) ?: return
            if (j2.state.terminal) return
        }
        val j = job(id) ?: return
        if (j.state.terminal) return
        accountLock(j.accountId).withLock {
            parallel.withPermit {
                val cur = job(id) ?: return@withPermit
                if (cur.state.terminal) return@withPermit
                val actual = sync.now()
                log.info(LogEvent.FIRE, if (cur.mode == JobMode.now) "立即開始抽選"
                    else "開火：預定 ${fmt(cur.fireAtMs)}，實際 ${fmt(actual)}（距預定時間 ${actual - cur.fireAtMs} ms，含 +$FIRE_BIAS_MS ms 安全偏移）",
                    accountName = nameOf(cur), campaign = cur.title)
                attemptLoop(id, needStatus = needStatus && !statusKnownPending || cur.uncertain || cur.attempt > 0)
            }
        }
    }

    /** 等到 T−90 秒。期間維護 waiting／waiting_login 狀態，並在 T−reloginLead 發出重新登入提醒（B3）。 */
    private suspend fun waitForPreflight(id: String): Boolean {
        while (true) {
            val j = job(id) ?: return false
            if (j.state.terminal) return false
            val now = sync.now()
            val a = accounts.get(j.accountId)
            if (a == null) { giveUp(id, "帳號已移除", notify = false); return false }
            val enough = accounts.validUntil(a, j.fireAtMs + AUTH_BUFFER_MS)
            var cur = j
            if (cur.state == JobState.waiting && !enough)
                cur = update(id) { it.copy(state = JobState.waiting_login, message = reloginBanner(j.fireAtMs, now)) } ?: return false
            else if (cur.state == JobState.waiting_login && enough)
                cur = update(id) { it.copy(state = JobState.waiting, message = null, reloginNoticeSent = false) } ?: return false
            else if (cur.state == JobState.preflight) cur = update(id) { it.copy(state = if (enough) JobState.waiting else JobState.waiting_login) } ?: return false
            val leadAt = j.fireAtMs - settings().reloginLeadMin * 60_000L
            if (!cur.reloginNoticeSent && now >= leadAt && !enough) {
                val msg = "請重新登入「${a.displayName}」：${j.title} 將於 ${hm(j.fireAtMs)} 開始抽選，目前的授權撐不到那時候"
                notifier.notify(Notice("relogin:${j.id}", NoticeKind.relogin_needed, a.id, msg, now, j.id))
                log.warn(LogEvent.TOKEN_EXPIRING, msg, accountName = a.displayName, campaign = j.title)
                update(id) { it.copy(reloginNoticeSent = true) }
                cur = job(id) ?: return false
            }
            val preAt = j.fireAtMs - PREFLIGHT_MS
            if (now >= preAt) return true
            var next = preAt
            if (!cur.reloginNoticeSent && leadAt > now) next = minOf(next, leadAt)
            sleepOrWake(id, minOf(next - now, 30_000L))
        }
    }

    private sealed class Pre {
        object Ended : Pre()
        data class Proceed(val statusPending: Boolean) : Pre()
    }

    /** T−90 秒預檢：確認授權、GET 活動狀態（同時校正時鐘、暖連線、確認活動存在／是否已抽過）。 */
    private suspend fun preflight(id: String, second: Boolean = false): Pre {
        val j = update(id) { it.copy(state = JobState.preflight) } ?: return Pre.Ended
        log.info(LogEvent.PREFLIGHT, if (second) "開火前再查一次活動狀態（T−2 秒）" else "預檢（T−90 秒）：確認授權並查詢活動狀態",
            accountName = nameOf(j), campaign = j.title)
        val a = accounts.get(j.accountId)
        if (a == null || !accounts.validUntil(a, j.fireAtMs)) {
            skipNeedsLogin(id, "預檢時仍沒有有效授權，這個帳號的任務已跳過")
            return Pre.Ended
        }
        val token = a.idToken!!
        val r = api.status(j.campaignKey, token)
        log.info(LogEvent.PREFLIGHT, "預檢查詢結果：" + (if (r.isNetworkError) "網路錯誤 ${r.networkError}" else "HTTP ${r.status}"),
            accountName = a.displayName, campaign = j.title, httpStatus = r.status.takeIf { it > 0 }, elapsedMs = r.elapsedMs)
        when {
            r.status == 200 -> {
                val cs = r.json?.let(CouponStatus::from)
                if (cs != null && cs.alreadyHasResult) {
                    recordExisting(j, a, cs)
                    finish(id, JobState.done, cs.lotteryStatus, "已有結果（${cs.lotteryStatus}），沿用既有狀態，未送出抽選")
                    return Pre.Ended
                }
                return Pre.Proceed(true)
            }
            r.status == 401 -> {
                accounts.markNeedsLogin(a.id)
                skipNeedsLogin(id, "預檢時授權被伺服器拒絕（401），這個帳號的任務已跳過")
                return Pre.Ended
            }
            else -> {
                // 預檢失敗不致命：開火時第一次嘗試前會再查一次狀態。
                log.warn(LogEvent.PREFLIGHT, "預檢未取得活動狀態，開火前會再查一次", accountName = a.displayName, campaign = j.title,
                    httpStatus = r.status.takeIf { it > 0 })
                return Pre.Proceed(false)
            }
        }
    }

    /** 以單調時鐘等到 T（用校正後的時間算出剩餘時間，之後不受牆上時間變動影響）。 */
    private suspend fun waitUntilFire(id: String, beforeMs: Long = 0) {
        val j = job(id) ?: return
        // 安全偏移只用在真正的開火（beforeMs == 0）；T−2 秒的補查仍以預定時間計算
        val target = j.fireAtMs + if (j.mode == JobMode.now || beforeMs != 0L) 0L else FIRE_BIAS_MS
        val remaining = target - beforeMs - sync.now()
        if (remaining <= 0) return
        val deadline = clock.monoMs() + remaining
        while (true) {
            val rem = deadline - clock.monoMs()
            if (rem <= 0) return
            if (job(id)?.state?.terminal != false) return
            clock.sleep(if (rem > 1500) 1000 else rem)
        }
    }

    private enum class Kind { OK, UNAUTH, RETRYABLE, FATAL }

    private fun classify(r: ApiResponse): Kind = when {
        r.isNetworkError -> Kind.RETRYABLE
        r.status == 200 -> Kind.OK
        r.status == 401 -> Kind.UNAUTH
        r.status == 503 || r.status == 502 || r.status == 504 -> Kind.RETRYABLE
        else -> Kind.FATAL
    }

    private fun describe(r: ApiResponse) = if (r.isNetworkError) "網路錯誤（${r.networkError}）" else "HTTP ${r.status}"

    private suspend fun attemptLoop(id: String, needStatus: Boolean) {
        var checkStatus = needStatus
        while (true) {
            var j = job(id) ?: return
            if (j.state.terminal) return
            val s = settings()
            val max = if (s.retryEnabled) s.retryMaxAttempts else 1
            if (max != j.maxAttempts) j = update(id) { it.copy(maxAttempts = max) } ?: return
            // B9：結束後拒絕
            if (j.endMs != null && sync.now() >= j.endMs) {
                giveUp(id, "活動已結束（${fmt(j.endMs)}），不再送出請求", notify = true); return
            }
            val a = accounts.get(j.accountId) ?: run { giveUp(id, "帳號已移除", notify = false); return }
            // B4：每次嘗試前檢查授權；到期就立刻停止送出請求
            val token = accounts.usableToken(a)
            if (token == null) { pauseForLogin(id, "授權已過期"); return }
            checkExpiringNotice(id)
            if (j.attempt >= max) {
                giveUp(id, "已用盡 $max 次嘗試", notify = true); return
            }
            val n = j.attempt + 1
            j = update(id) { it.copy(attempt = n, state = JobState.drawing, nextRetryAtMs = null) } ?: return
            log.info(LogEvent.ATTEMPT, "第 $n/$max 次嘗試" + if (checkStatus || j.uncertain) "（先查詢狀態）" else "",
                accountName = a.displayName, campaign = j.title, attempt = n, maxAttempts = max)

            if (checkStatus || j.uncertain) {
                val r = api.status(j.campaignKey, token)
                log.info(LogEvent.ATTEMPT, "查詢狀態：" + describe(r), accountName = a.displayName, campaign = j.title,
                    httpStatus = r.status.takeIf { it > 0 }, attempt = n, maxAttempts = max, elapsedMs = r.elapsedMs)
                when (classify(r)) {
                    Kind.OK -> {
                        val cs = r.json?.let(CouponStatus::from)
                        if (cs != null && cs.alreadyHasResult) {
                            recordExisting(j, a, cs)
                            finish(id, JobState.done, cs.lotteryStatus, "已有結果（${cs.lotteryStatus}），沿用既有狀態，未重送")
                            return
                        }
                        checkStatus = false
                        update(id) { it.copy(uncertain = false) }
                    }
                    Kind.UNAUTH -> { accounts.markNeedsLogin(a.id); pauseForLogin(id, "收到 401（授權無效或已過期）"); return }
                    Kind.RETRYABLE -> { if (!retryOrStop(id, r, "查詢狀態")) return; continue }
                    Kind.FATAL -> { fail(id, a, "查詢狀態失敗", r); return }
                }
            }

            val r = api.draw(j.campaignKey, token)
            log.add(if (r.status == 200) LogLevel.INFO else LogLevel.WARN, LogEvent.ATTEMPT, "抽選請求：" + describe(r),
                a.displayName, j.title, r.status.takeIf { it > 0 }, n, max, r.elapsedMs)
            when (classify(r)) {
                Kind.OK -> {
                    val out = r.json?.let(DrawOutcome::from) ?: DrawOutcome("REVIEW", null)
                    recordDrawn(j, a, out)
                    return
                }
                Kind.UNAUTH -> { accounts.markNeedsLogin(a.id); pauseForLogin(id, "收到 401（授權無效或已過期）"); return }
                Kind.RETRYABLE -> {
                    if (r.maybeProcessed) { update(id) { it.copy(uncertain = true) }; checkStatus = true }
                    if (!retryOrStop(id, r, "抽選")) return
                }
                Kind.FATAL -> { fail(id, a, "抽選失敗", r); return }
            }
        }
    }

    /** 可重試的失敗之後：決定停止或等待下一次。回傳 false＝這個任務已結束／暫停，迴圈該離開。 */
    private suspend fun retryOrStop(id: String, r: ApiResponse, what: String): Boolean {
        val j = job(id) ?: return false
        val s = settings()
        val a = accounts.get(j.accountId)
        if (!s.retryEnabled) {
            recordError(j, a, "$what ${describe(r)}；自動重試已關閉，不重試")
            giveUp(id, "$what ${describe(r)}；自動重試已關閉，不重試", notify = true); return false
        }
        if (j.attempt >= j.maxAttempts) {
            recordError(j, a, "$what ${describe(r)}；已用盡 ${j.maxAttempts} 次嘗試")
            giveUp(id, "已用盡 ${j.maxAttempts} 次嘗試（最後一次：$what ${describe(r)}）", notify = true); return false
        }
        val waitMs = s.retryIntervalSec * 1000L
        val until = sync.now() + waitMs
        update(id) { it.copy(state = JobState.retry_wait, nextRetryAtMs = until) }
        log.info(LogEvent.RETRY_WAIT, "$what ${describe(r)}，${s.retryIntervalSec} 秒後重試（已用 ${j.attempt}/${j.maxAttempts} 次）",
            accountName = a?.displayName, campaign = j.title, httpStatus = r.status.takeIf { it > 0 }, attempt = j.attempt, maxAttempts = j.maxAttempts)
        return waitWithAuthWatch(id, waitMs)
    }

    /** 重試等待期間每 10 秒檢查授權（B4）與活動是否已結束（B9）。 */
    private suspend fun waitWithAuthWatch(id: String, waitMs: Long): Boolean {
        val deadline = clock.monoMs() + waitMs
        while (true) {
            val rem = deadline - clock.monoMs()
            if (rem <= 0) return true
            sleepOrWake(id, minOf(rem, AUTH_WATCH_MS))
            val j = job(id) ?: return false
            if (j.state.terminal) return false
            if (j.endMs != null && sync.now() >= j.endMs) { giveUp(id, "活動已結束（${fmt(j.endMs)}），停止重試", notify = true); return false }
            val a = accounts.get(j.accountId) ?: run { giveUp(id, "帳號已移除", notify = false); return false }
            if (accounts.usableToken(a) == null) { pauseForLogin(id, "授權已過期"); return false }
            checkExpiringNotice(id)
        }
    }

    private fun checkExpiringNotice(id: String) {
        val j = job(id) ?: return
        if (j.expiringNoticeSent) return
        val a = accounts.get(j.accountId) ?: return
        val rem = accounts.remainingMs(a) ?: return
        if (rem in 1..(settings().expiryWarnMin * 60_000L)) {
            val msg = "授權即將過期（剩 ${rem / 60_000} 分 ${rem / 1000 % 60} 秒），請重新登入「${a.displayName}」，登入後會自動接續抽選"
            notifier.notify(Notice("expiring:${j.id}", NoticeKind.token_expiring, a.id, msg, sync.now(), j.id))
            log.warn(LogEvent.TOKEN_EXPIRING, msg, accountName = a.displayName, campaign = j.title)
            update(id) { it.copy(expiringNoticeSent = true) }
        }
    }

    private fun pauseForLogin(id: String, why: String) {
        val j = job(id) ?: return
        if (j.state.terminal) return
        accounts.markNeedsLogin(j.accountId)
        val name = nameOf(j)
        val msg = "$why：已停止對「${name ?: "此帳號"}」送出請求；重新登入後會自動接續（已用 ${j.attempt}/${j.maxAttempts} 次）"
        update(id) { it.copy(state = JobState.paused_login, message = msg, nextRetryAtMs = null) }
        log.warn(LogEvent.PAUSED_LOGIN, msg, accountName = name, campaign = j.title, attempt = j.attempt, maxAttempts = j.maxAttempts)
        notifier.notify(Notice("paused:${j.id}:${j.attempt}", NoticeKind.token_expired, j.accountId,
            "授權已過期，請重新登入「${name ?: ""}」，登入後會自動接續：${j.title}", sync.now(), j.id))
    }

    private fun resumePaused(id: String) {
        val j = job(id) ?: return
        if (j.state != JobState.paused_login) return
        val now = sync.now()
        val s = settings()
        val max = if (s.retryEnabled) s.retryMaxAttempts else 1
        if (j.endMs != null && now >= j.endMs) { giveUp(id, "重新登入時活動已結束，無法接續", notify = true); return }
        if (j.attempt >= max) { giveUp(id, "重新登入時嘗試次數已用盡（$max 次），無法接續", notify = true); return }
        update(id) { it.copy(state = JobState.retry_wait, message = null, expiringNoticeSent = false, uncertain = true, maxAttempts = max) }
        log.info(LogEvent.RESUMED, "重新登入完成，自動接續抽選（已用 ${j.attempt}/$max 次）",
            accountName = nameOf(j), campaign = j.title, attempt = j.attempt, maxAttempts = max)
        notifier.notify(Notice("resumed:${j.id}:${j.attempt}", NoticeKind.job_resumed, j.accountId, "已重新登入，自動接續抽選：${j.title}", now, j.id))
        launchRunner(id, Phase.ATTEMPTS)
    }

    // ───────────────────────── 結果 ─────────────────────────

    private fun skipNeedsLogin(id: String, msg: String) {
        val j = job(id) ?: return
        update(id) { it.copy(state = JobState.skipped_needs_login, message = msg) }
        log.warn(LogEvent.SKIPPED, msg, accountName = nameOf(j), campaign = j.title)
        notifier.notify(Notice("skipped:${j.id}", NoticeKind.job_skipped, j.accountId,
            "「${nameOf(j) ?: ""}」沒有有效授權，已跳過：${j.title}", sync.now(), j.id))
    }

    private fun giveUp(id: String, msg: String, notify: Boolean) {
        val j = job(id) ?: return
        update(id) { it.copy(state = JobState.gave_up, message = msg, nextRetryAtMs = null) }
        log.error(LogEvent.GAVE_UP, msg, accountName = nameOf(j), campaign = j.title, attempt = j.attempt, maxAttempts = j.maxAttempts)
        if (notify) notifier.notify(Notice("gave_up:${j.id}", NoticeKind.gave_up, j.accountId, "${j.title}：$msg", sync.now(), j.id))
    }

    private suspend fun fail(id: String, a: Account, what: String, r: ApiResponse) {
        val j = job(id) ?: return
        val msg = "$what：HTTP ${r.status}，${r.snippet()}"
        recordError(j, a, msg)
        giveUp(id, msg, notify = true)
    }

    private fun finish(id: String, st: JobState, result: String?, msg: String?) {
        update(id) { it.copy(state = st, result = result, message = msg, nextRetryAtMs = null) }
    }

    private suspend fun recordDrawn(j: Job, a: Account, out: DrawOutcome) {
        val ev = when (out.lotteryStatus) { "WON" -> LogEvent.RESULT_WON; "LOST" -> LogEvent.RESULT_LOST; else -> LogEvent.RESULT_REVIEW }
        val text = "抽選結果：${out.lotteryStatus}" + (out.userTicketId?.let { "（票券 $it）" } ?: "")
        log.info(ev, text, accountName = a.displayName, campaign = j.title, attempt = j.attempt, maxAttempts = j.maxAttempts)
        val saved = results.save(ResultRecord(a.recordKey, j.recordKey, out.lotteryStatus, out.userTicketId, "", j.title, sync.now()))
        finish(j.id, JobState.done, out.lotteryStatus, text + if (!saved) "（本機已有確定結果，未覆寫）" else "")
        notifier.notify(Notice("result:${j.id}", NoticeKind.job_result, a.id, "${j.title}：${out.lotteryStatus}", sync.now(), j.id))
    }

    private suspend fun recordExisting(j: Job, a: Account, cs: CouponStatus) {
        val st = cs.lotteryStatus ?: "REVIEW"
        log.info(LogEvent.RESULT_ALREADY, "活動既有狀態：$st（之前已抽過，未送出新的抽選）", accountName = a.displayName, campaign = j.title,
            attempt = j.attempt.takeIf { it > 0 }, maxAttempts = j.maxAttempts)
        results.save(ResultRecord(a.recordKey, j.recordKey, st, null, "既有狀態（之前已抽過）", j.title, sync.now()))
        notifier.notify(Notice("result:${j.id}", NoticeKind.job_result, a.id, "${j.title}：已有結果 $st", sync.now(), j.id))
    }

    private suspend fun recordError(j: Job, a: Account?, msg: String) {
        a ?: return
        results.save(ResultRecord(a.recordKey, j.recordKey, "ERROR", null, msg.take(200), j.title, sync.now()))
    }

    // ───────────────────────── 帳號到期提醒（B1） ─────────────────────────

    private suspend fun watchAccounts() {
        while (scope.isActive) {
            val wait = watcherTick()
            withTimeoutOrNull(wait.coerceIn(200L, 30_000L)) { watcherWake.receive() }
        }
    }

    /** 鬧鐘喚醒（行程可能剛被叫起）時，立刻評估帳號到期提醒並發出通知。 */
    fun tickAccountsNow() { watcherTick() }

    private fun watcherTick(): Long {
        val now = sync.now()
        var next = Long.MAX_VALUE
        val warnMs = settings().expiryWarnMin * 60_000L
        for (a in accounts.accounts.value) {
            val exp = a.expiresAtMs ?: continue
            if (a.idToken == null) continue
            val warnAt = exp - warnMs
            if (now < warnAt) next = minOf(next, warnAt - now)
            else if (now < exp) {
                if (a.warnNotifiedFor != exp) {
                    accounts.markWarnNotified(a.id, exp)
                    val rem = exp - now
                    val msg = "授權即將到期（剩 ${rem / 60_000} 分 ${rem / 1000 % 60} 秒），請重新登入「${a.displayName}」"
                    log.warn(LogEvent.TOKEN_EXPIRING, msg, accountName = a.displayName)
                    notifier.notify(Notice("exp-warn:${a.id}:$exp", NoticeKind.token_expiring, a.id, msg, now))
                }
                next = minOf(next, exp - now)
            } else if (a.expiredNotifiedFor != exp) {
                accounts.markExpiredNotified(a.id, exp)
                val msg = "授權已到期，「${a.displayName}」需要重新登入"
                log.warn(LogEvent.TOKEN_EXPIRED, msg, accountName = a.displayName)
                notifier.notify(Notice("exp:${a.id}:$exp", NoticeKind.token_expired, a.id, msg, now))
            }
        }
        return if (next == Long.MAX_VALUE) 30_000L else next
    }
}
