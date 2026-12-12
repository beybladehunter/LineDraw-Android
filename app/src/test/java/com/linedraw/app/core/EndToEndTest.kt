package com.linedraw.app.core

import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * 端對端整合測試：真實的 OkHttp、真實的系統時鐘與真實的 socket，對象是本機假 LINE（127.0.0.1）。
 * 不碰真實 LINE。涵蓋登入（PKCE → 授權碼 → 換 token）、準點開火、503 重試、逾時後先查狀態、401 暫停與接續。
 */
class EndToEndTest {
    private lateinit var server: FakeLineServer
    private lateinit var scope: CoroutineScope
    private val clock = SystemClockImpl
    private lateinit var sync: ClockSync
    private lateinit var log: LogBuffer
    private lateinit var notifier: CollectingNotifier
    private lateinit var accounts: AccountManager
    private lateinit var results: MemoryResultStore
    private lateinit var coordinator: DrawCoordinator
    private lateinit var auth: LineAuth
    private var settings = Settings(retryIntervalSec = 1)
    private val http = OkHttpTransport()

    private fun build(timeoutMs: Long = 15_000) {
        sync = ClockSync(clock)
        log = LogBuffer({ sync.now() })
        notifier = CollectingNotifier()
        accounts = AccountManager(MemoryAccountStore(), AccountPolicy(1, "開源版只支援 1 個 LINE 帳號"), sync, { settings }, log)
        results = MemoryResultStore()
        val api = CouponApi(http, server.endpoints, clock, sync, timeoutMs = timeoutMs)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        coordinator = DrawCoordinator(scope, clock, sync, accounts, MemoryJobStore(), api, { settings }, notifier, log, results)
        auth = LineAuth(http, server.endpoints)
    }

    @Before fun setup() { server = FakeLineServer(); build() }
    @After fun teardown() { scope.cancel(); server.close() }

    /** 模擬 WebView：載入授權網址 → 使用者在 LINE 網頁登入 → 導向 redirect_uri → 攔截 → 換 token → 保存。 */
    private suspend fun login(target: LoginTarget, sub: String = "Ue2e"): LoginOutcome {
        val session = Pkce.create()
        val url = auth.authorizeUrl(session)
        val redirect = server.completeAuthorization(url, sub)
        val code = (auth.parseRedirect(redirect, session) as RedirectResult.Code).code
        val token = auth.exchange(code, session)
        return accounts.completeLogin(target, token)
    }

    private suspend fun waitState(id: String, vararg states: JobState, timeoutMs: Long = 20_000) {
        withTimeout(timeoutMs) { while (coordinator.job(id)?.state !in states) delay(20) }
    }

    @Test fun loginThenScheduledDrawFiresAtExactlyTAndNeverLeaksSecrets() = runBlocking {
        val out = login(LoginTarget.New("acct1", "profile-acct1")) as LoginOutcome.Added
        val a = out.account
        assertEquals(AccountStatus.active, accounts.status(a))
        val f = server.tokenRequests.single()
        assertEquals("1654883387-DxN9w07M", f["appId"]); assertNull(f["app_id"])

        val t = clock.wallMs() + 2_500
        val res = coordinator.arm(ArmRequest(KEY1, null, "e2e", null, null, listOf(a.id), JobMode.at_time, t)) as ArmResult.Ok
        val id = res.jobs.single().id
        waitState(id, JobState.done)

        val post = server.posts.single()
        assertEquals("Content-Length: 0 必須存在（否則 Akamai 411）", "0", post.contentLength)
        val late = post.atMs - t
        assertTrue("第一次 POST 應在 T + 安全偏移送出：距 T $late ms", late in (DrawCoordinator.FIRE_BIAS_MS - 5)..(DrawCoordinator.FIRE_BIAS_MS + 250))
        assertEquals("LOST", coordinator.job(id)!!.result)
        assertEquals("LOST", results.data.values.single().status)
        assertEquals(1, server.getCount.get())

        val everything = log.export() + coordinator.jobs.value.joinToString { it.toString() } + accounts.accounts.value.joinToString { it.toString() }
        for (secret in listOf(a.idToken!!, a.idToken!!.substringAfter('.').substringBefore('.'), server.tokenRequests.single().getValue("code"),
            server.tokenRequests.single().getValue("code_verifier")))
            assertFalse("log／toString 不得出現機密", everything.contains(secret))
    }

    @Test fun busy503ThenSuccessWithConfiguredInterval() = runBlocking {
        val a = (login(LoginTarget.New("acct1", "p")) as LoginOutcome.Added).account
        repeat(3) { server.script += FakeLineServer.Act.Code(503, "busy") }
        server.script += FakeLineServer.Act.Win("WON")
        val job = (coordinator.arm(ArmRequest(KEY1, null, "e2e", null, null, listOf(a.id), JobMode.now)) as ArmResult.Ok).jobs.single()
        waitState(job.id, JobState.done)
        assertEquals("WON", coordinator.job(job.id)!!.result)
        assertEquals(4, server.posts.size); assertEquals(4, coordinator.job(job.id)!!.attempt)
        server.posts.zipWithNext { x, y -> assertTrue("間隔應 ≥ 1 秒：${y.atMs - x.atMs}", y.atMs - x.atMs >= 1000) }
        assertTrue(server.posts.all { it.contentLength == "0" })
    }

    @Test fun ambiguousTimeoutChecksStatusAndNeverDoubleDraws() = runBlocking {
        server.close(); scope.cancel()
        server = FakeLineServer(); build(timeoutMs = 400)
        val a = (login(LoginTarget.New("acct1", "p")) as LoginOutcome.Added).account
        // 第一次 POST：伺服器已處理（抽中），但 1.5 秒後才回，客戶端 400ms 逾時
        server.script += FakeLineServer.Act.ProcessThenHang("WON", 1_500)
        val job = (coordinator.arm(ArmRequest(KEY1, null, "e2e", null, null, listOf(a.id), JobMode.now)) as ArmResult.Ok).jobs.single()
        waitState(job.id, JobState.done)
        assertEquals("不得盲目重送", 1, server.posts.size)
        assertEquals("WON", coordinator.job(job.id)!!.result)
        assertTrue(log.snapshot().any { it.event == LogEvent.RESULT_ALREADY })
    }

    @Test fun serverSide401PausesThenReloginWithSameSubResumes() = runBlocking {
        val a = (login(LoginTarget.New("acct1", "p"), sub = "Usame") as LoginOutcome.Added).account
        server.script += FakeLineServer.Act.Code(503); server.script += FakeLineServer.Act.Code(401, "{\"message\":\"Invalid idToken\"}")
        val job = (coordinator.arm(ArmRequest(KEY1, null, "e2e", null, null, listOf(a.id), JobMode.now)) as ArmResult.Ok).jobs.single()
        waitState(job.id, JobState.paused_login)
        assertEquals(2, server.posts.size)
        delay(1_500); assertEquals("暫停後不再送出", 2, server.posts.size)
        // 不同 LINE 帳號 → 拒絕
        assertTrue(login(LoginTarget.Relogin(a.id), sub = "Uother") is LoginOutcome.WrongAccount)
        assertEquals(JobState.paused_login, coordinator.job(job.id)!!.state)
        // 同帳號 → 自動接續
        assertTrue(login(LoginTarget.Relogin(a.id), sub = "Usame") is LoginOutcome.Updated)
        coordinator.onLoginCompleted(a.id)
        waitState(job.id, JobState.done)
        assertEquals(3, coordinator.job(job.id)!!.attempt); assertEquals(3, server.posts.size)
    }

    @Test fun realServerRejectingRevokedTokenIsHandledAs401() = runBlocking {
        val a = (login(LoginTarget.New("acct1", "p")) as LoginOutcome.Added).account
        server.revokeAll()
        val job = (coordinator.arm(ArmRequest(KEY1, null, "e2e", null, null, listOf(a.id), JobMode.now)) as ArmResult.Ok).jobs.single()
        waitState(job.id, JobState.paused_login)
        assertEquals(AccountStatus.needs_login, accounts.status(accounts.get(a.id)!!))
        assertTrue(server.posts.isEmpty())
    }

    @Test fun existingResultOnServerMeansNoDrawIsSent() = runBlocking {
        val a = (login(LoginTarget.New("acct1", "p")) as LoginOutcome.Added).account
        server.drawn[KEY1] = "LOST"
        val job = (coordinator.arm(ArmRequest(KEY1, null, "e2e", null, null, listOf(a.id), JobMode.now)) as ArmResult.Ok).jobs.single()
        waitState(job.id, JobState.done)
        assertTrue(server.posts.isEmpty()); assertEquals("LOST", coordinator.job(job.id)!!.result)
    }

    @Test fun tokenEndpointErrorsSurfaceAsLoginException() = runBlocking {
        val session = Pkce.create()
        val e = runCatching { auth.exchange("NOSUCHCODE", session) }.exceptionOrNull() as LoginException
        assertEquals(400, e.httpStatus)
    }

    @Test fun serverDateHeaderFeedsClockSync() = runBlocking {
        val a = (login(LoginTarget.New("acct1", "p")) as LoginOutcome.Added).account
        server.drawn[KEY1] = "LOST"
        coordinator.arm(ArmRequest(KEY1, null, "e2e", null, null, listOf(a.id), JobMode.now))
        withTimeout(5_000) { while (sync.sampleCount == 0) delay(20) }
        assertTrue("本機對本機，偏差應 < 2 秒：${sync.offsetMs}", kotlin.math.abs(sync.offsetMs) < 2_000)
        assertFalse(sync.skewWarning)
    }
}
