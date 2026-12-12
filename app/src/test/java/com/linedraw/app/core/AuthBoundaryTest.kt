package com.linedraw.app.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 規格 §4 的授權邊界 B1–B9，全部用假時鐘＋假 HTTP。 */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthBoundaryTest {
    private val min = 60_000L

    // ── B1：登入成功 → 保存 token 與到期時間，排程到期前提醒 ──
    @Test fun b1LoginStoresTokenAndRemindsAtThresholdAndAtExpiry() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 60 * min)
        assertEquals(env.now + 60 * min, env.accounts.get(a.id)!!.expiresAtMs)
        assertNotNull(env.accounts.get(a.id)!!.idToken)
        assertEquals(1, env.events(LogEvent.LOGIN_OK).size)
        env.coordinator.start()
        env.advance(49 * min + 59_000); assertTrue(env.notifier.of(NoticeKind.token_expiring).isEmpty())
        env.advance(2_000)
        assertEquals("門檻時間點（到期前 10 分鐘）提醒一次", 1, env.notifier.of(NoticeKind.token_expiring).size)
        env.advance(9 * min); assertEquals(1, env.notifier.of(NoticeKind.token_expiring).size)
        assertTrue(env.notifier.of(NoticeKind.token_expired).isEmpty())
        env.advance(61_000)
        assertEquals("到期時間點提醒一次", 1, env.notifier.of(NoticeKind.token_expired).size)
        env.advance(30 * min)
        assertEquals(1, env.notifier.of(NoticeKind.token_expired).size); assertEquals(1, env.notifier.of(NoticeKind.token_expiring).size)
        assertEquals(1, env.events(LogEvent.TOKEN_EXPIRING).size); assertEquals(1, env.events(LogEvent.TOKEN_EXPIRED).size)
    }

    @Test fun b1ReminderThresholdFollowsSetting() = runTest {
        val env = Env(this); env.settings = Settings(expiryWarnMin = 30)
        env.login(lifeMs = 60 * min); env.coordinator.start()
        env.advance(29 * min); assertTrue(env.notifier.of(NoticeKind.token_expiring).isEmpty())
        env.advance(2 * min); assertEquals(1, env.notifier.of(NoticeKind.token_expiring).size)
    }

    @Test fun b1RemindersAreNotRepeatedAfterRestart() = runTest {
        val env = Env(this); env.login(lifeMs = 60 * min); env.coordinator.start()
        env.advance(51 * min); assertEquals(1, env.notifier.of(NoticeKind.token_expiring).size)
        val env2 = Env(this, accountStore = env.accountStore, jobStore = env.jobStore, results = env.results)
        env2.coordinator.start(); env2.advance(5_000)
        assertTrue("重啟後不重複提醒", env2.notifier.of(NoticeKind.token_expiring).isEmpty())
    }

    // ── B2：三色狀態 ──
    @Test fun b2StatusIsActiveExpiringOrNeedsLogin() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 60 * min)
        fun st() = env.accounts.status(env.accounts.get(a.id)!!)
        assertEquals(AccountStatus.active, st())
        env.advance(49 * min); assertEquals(AccountStatus.active, st())
        env.advance(2 * min); assertEquals(AccountStatus.expiring, st())
        env.advance(9 * min); assertEquals(AccountStatus.needs_login, st())
        assertEquals(AccountStatus.needs_login, env.accounts.status(a.copy(idToken = null, expiresAtMs = null)))
        val rem = env.accounts.remainingMs(env.accounts.get(a.id)!!)
        assertTrue(rem!! <= 0)
    }

    @Test fun b2RemainingTimeUsesServerCorrectedClock() = runTest {
        // 裝置時鐘快 5 分鐘：沒有校正前剩餘時間會被低估
        val env = Env(this, skewMs = 5 * min); val a = env.login(lifeMs = 60 * min)
        val dev = env.accounts.remainingMs(env.accounts.get(a.id)!!)
        env.sync.onServerDate(env.http.rfc.format(java.time.Instant.ofEpochMilli(env.now).atZone(java.time.ZoneOffset.UTC)), env.clock.wallMs() - 20, env.clock.wallMs() + 20)
        val corrected = env.accounts.remainingMs(env.accounts.get(a.id)!!)
        assertTrue(corrected!! - dev!! in (5 * min - 1_000)..(5 * min + 1_000))
    }

    // ── B3：排程在未來 ──
    @Test fun b3ScheduleBeyondTokenExpiryIsFlaggedImmediatelyAndStillCreated() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 60 * min)       // 14:00 登入，15:00 過期
        val t = env.now + 120 * min                                      // 16:00 開抽
        val res = env.armAt(a, t) as ArmResult.Ok
        val j = res.jobs.single()
        assertEquals(JobState.waiting_login, j.state)
        assertEquals("新 token 要撐到 T+60 秒：16:01 − 1 小時 ＝ 15:01", "此帳號授權會在抽選開始前過期，請在 15:01 之後重新登入", j.message)
        assertEquals("排程仍可建立", 1, env.coordinator.jobs.value.size)
    }

    @Test fun b3TokenCoveringFireTimePlusBufferStaysWaiting() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 60 * min)
        val ok = env.armAt(a, env.now + 58 * min) as ArmResult.Ok          // 58 分鐘 + 60 秒緩衝 ＜ 60 分鐘
        assertEquals(JobState.waiting, ok.jobs.single().state)
        val env2 = Env(this); val a2 = env2.login(lifeMs = 60 * min)
        val bad = env2.armAt(a2, env2.now + 59 * min + 30_000) as ArmResult.Ok // 59.5 分鐘 + 60 秒緩衝 ＞ 60 分鐘
        assertEquals(JobState.waiting_login, bad.jobs.single().state)
    }

    @Test fun b3ReloginNoticeAtFireMinusLeadThenPreflightSkipsWhenStillNoAuth() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 60 * min)
        val t = env.now + 120 * min
        env.armAt(a, t)
        env.advance(104 * min + 59_000)
        assertTrue(env.notifier.of(NoticeKind.relogin_needed).isEmpty())
        env.advance(2_000)                                                   // T − 15 分
        assertEquals(1, env.notifier.of(NoticeKind.relogin_needed).size)
        assertTrue(env.job().reloginNoticeSent)
        assertEquals(JobState.waiting_login, env.job().state)
        env.advance(13 * min)                                                // T − 119 秒，仍在預檢之前
        assertEquals(JobState.waiting_login, env.job().state)
        env.advance(60_000)                                                  // 越過 T − 90 秒
        assertEquals(JobState.skipped_needs_login, env.job().state)
        assertEquals("跳過要通知使用者", 1, env.notifier.of(NoticeKind.job_skipped).size)
        assertEquals(1, env.events(LogEvent.SKIPPED).size)
        assertTrue("沒有有效授權就不得送出任何請求", env.http.calls.isEmpty())
        env.advance(30 * min); assertTrue(env.http.calls.isEmpty())
    }

    @Test fun b3ReloginBeforePreflightRecoversAndFiresOnTime() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 60 * min)
        val t = env.now + 120 * min
        env.armAt(a, t)
        env.advance(110 * min)                                               // T − 10 分
        assertEquals(JobState.waiting_login, env.job().state)
        assertTrue(env.relogin(a.id, "U1") is LoginOutcome.Updated)
        env.coordinator.onLoginCompleted(a.id); env.run()
        assertEquals(JobState.waiting, env.job().state)
        env.advance(10 * min + 5_000)
        assertEquals(JobState.done, env.job().state)
        assertEquals(1, env.http.posts.size); assertEquals(t + DrawCoordinator.FIRE_BIAS_MS, env.http.posts.single().atMs)
        assertTrue(env.events(LogEvent.PREFLIGHT).isNotEmpty())
    }

    @Test fun b3NoReloginNoticeWhenTokenIsSufficient() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 60 * min)
        env.armAt(a, env.now + 30 * min)
        env.advance(29 * min)
        assertTrue(env.notifier.of(NoticeKind.relogin_needed).isEmpty())
    }

    // ── B4：重試迴圈進行中 ──
    @Test fun b4ExpiringNoticeOncePerJobThenStopAtExpiry() = runTest {
        val env = Env(this); env.settings = Settings(retryMaxAttempts = 999)
        val a = env.login(lifeMs = 11 * min)
        env.http.drawDefault = R.H(503)
        env.armNow(a)
        env.advance(30_000)
        assertTrue(env.notifier.of(NoticeKind.token_expiring).none { it.jobId == "job-1" })
        env.advance(60_000 + 1_000)                                          // 剩餘 ≤ 10 分鐘
        assertEquals(1, env.notifier.of(NoticeKind.token_expiring).filter { it.jobId == "job-1" }.size)
        env.advance(5 * min)
        assertEquals("同一個任務只發一次", 1, env.notifier.of(NoticeKind.token_expiring).filter { it.jobId == "job-1" }.size)
        val exp = env.accounts.get(a.id)!!.expiresAtMs!!
        env.advance(10 * min)
        assertEquals(JobState.paused_login, env.job().state)
        assertTrue("到期後不得再送出請求", env.http.calls.all { it.atMs < exp })
        assertEquals(AccountStatus.needs_login, env.accounts.status(env.accounts.get(a.id)!!))
        assertTrue(env.notifier.of(NoticeKind.token_expired).any { it.jobId == "job-1" })
        assertTrue(env.job().attempt > 1)
    }

    @Test fun b4AuthIsCheckedEveryTenSecondsEvenInsideLongIntervals() = runTest {
        val env = Env(this); env.settings = Settings(retryIntervalSec = 120, retryMaxAttempts = 50, expiryWarnMin = 1)
        val a = env.login(lifeMs = 2 * min)
        env.http.drawDefault = R.H(503)
        env.armNow(a); env.advance(1_000)
        val exp = env.accounts.get(a.id)!!.expiresAtMs!!
        env.scheduler.advanceTimeBy(exp - env.now + 10_500); env.run()
        assertEquals("重試等待 120 秒中途到期，要在 10 秒內發現並暫停", JobState.paused_login, env.job().state)
        assertEquals(1, env.http.posts.size)
    }

    @Test fun b4ReloginWithDifferentSubIsRejectedAndJobStaysPaused() = runTest {
        val env = Env(this); val a = env.login(sub = "UAAA")
        env.http.drawQ += R.H(401)
        env.armNow(a); env.advance(10_000)
        assertEquals(JobState.paused_login, env.job().state)
        val out = env.relogin(a.id, "UOTHER")
        assertTrue(out is LoginOutcome.WrongAccount); assertTrue((out as LoginOutcome.WrongAccount).message.contains("另一個 LINE 帳號"))
        assertNull("被拒絕的登入不得寫入 token", env.accounts.get(a.id)!!.idToken)
        env.advance(60_000)
        assertEquals(JobState.paused_login, env.job().state)
        assertEquals(1, env.http.posts.size)
    }

    @Test fun b4ReloginWithSameSubResumesAutomaticallyKeepingAttemptCount() = runTest {
        val env = Env(this); val a = env.login(sub = "UAAA")
        env.http.drawQ += R.H(503); env.http.drawQ += R.H(401)
        env.armNow(a); env.advance(20_000)
        assertEquals(JobState.paused_login, env.job().state); assertEquals(2, env.job().attempt)
        val callsBefore = env.http.calls.size
        assertTrue(env.relogin(a.id, "UAAA") is LoginOutcome.Updated)
        env.coordinator.onLoginCompleted(a.id); env.advance(10_000)
        val j = env.job()
        assertEquals(JobState.done, j.state); assertEquals("LOST", j.result)
        assertEquals("保留已用嘗試次數，接續第 3 次", 3, j.attempt)
        assertEquals("接續時先查狀態再重送", listOf("GET", "POST"), env.http.calls.drop(callsBefore).map { it.method })
        assertEquals(1, env.events(LogEvent.RESUMED).size)
        assertEquals(1, env.notifier.of(NoticeKind.job_resumed).size)
    }

    @Test fun b4ResumeStillChecksStatusSoAlreadyDrawnIsNotResent() = runTest {
        val env = Env(this); val a = env.login()
        env.http.drawQ += R.H(401)
        env.armNow(a); env.advance(10_000)
        env.http.statusQ += R.H(200, statusJson("WON"))
        env.relogin(a.id, "U1"); env.coordinator.onLoginCompleted(a.id); env.advance(10_000)
        assertEquals(JobState.done, env.job().state); assertEquals("WON", env.job().result)
        assertEquals(1, env.http.posts.size)
    }

    @Test fun b4ResumeRefusedAfterCampaignEnded() = runTest {
        val env = Env(this); val a = env.login()
        env.http.drawQ += R.H(401)
        env.armNow(a, endMs = env.now + 5 * min); env.advance(10_000)
        assertEquals(JobState.paused_login, env.job().state)
        env.advance(10 * min)
        env.relogin(a.id, "U1"); env.coordinator.onLoginCompleted(a.id); env.advance(10_000)
        assertEquals(JobState.gave_up, env.job().state); assertTrue(env.job().message!!.contains("活動已結束"))
        assertEquals(1, env.http.posts.size)
    }

    @Test fun b4ResumeRefusedWhenAttemptsAreExhausted() = runTest {
        val env = Env(this); env.settings = Settings(retryMaxAttempts = 3)
        val a = env.login()
        env.http.drawQ += R.H(503); env.http.drawQ += R.H(503); env.http.drawQ += R.H(401)
        env.armNow(a); env.advance(30_000)
        assertEquals(JobState.paused_login, env.job().state); assertEquals(3, env.job().attempt)
        env.relogin(a.id, "U1"); env.coordinator.onLoginCompleted(a.id); env.advance(10_000)
        assertEquals(JobState.gave_up, env.job().state); assertTrue(env.job().message!!.contains("用盡"))
        assertEquals(3, env.http.posts.size)
    }

    @Test fun b4UserCanCancelPausedJob() = runTest {
        val env = Env(this); val a = env.login()
        env.http.drawQ += R.H(401)
        env.armNow(a); env.advance(10_000)
        env.coordinator.cancel("job-1")
        env.relogin(a.id, "U1"); env.coordinator.onLoginCompleted(a.id); env.advance(10_000)
        assertEquals(JobState.cancelled, env.job().state); assertEquals(1, env.http.posts.size)
    }

    // ── B7 / B8 已在 RetryEngineTest；B9 活動時間 ──
    @Test fun b9AtTimeBeforeCampaignStartIsRejectedButNowIsAllowed() = runTest {
        val env = Env(this); val a = env.login()
        val start = env.now + 30 * min
        val rejected = env.armAt(a, env.now + 10 * min, startMs = start, endMs = start + 60 * min)
        assertTrue(rejected is ArmResult.Rejected); assertTrue((rejected as ArmResult.Rejected).message.contains("開始前不抽"))
        val now = env.armNow(a, startMs = start, endMs = start + 60 * min)
        assertTrue("使用者明確按「立即抽」可以", now is ArmResult.Ok)
    }

    @Test fun b9AfterEndIsRejectedWithExplanation() = runTest {
        val env = Env(this); val a = env.login()
        val r = env.armNow(a, endMs = env.now - 1000)
        assertTrue(r is ArmResult.Rejected); assertTrue((r as ArmResult.Rejected).message.contains("已結束"))
        assertTrue(env.http.calls.isEmpty())
        val r2 = env.armAt(a, env.now + 10 * min, endMs = env.now + 5 * min)
        assertTrue(r2 is ArmResult.Rejected)
    }

    @Test fun b9AtStartModeFiresAtCampaignStartTime() = runTest {
        val env = Env(this); val a = env.login()
        val start = env.now + 20 * min
        env.coordinator.arm(ArmRequest(KEY1, null, "t", start, start + 60 * min, listOf(a.id), JobMode.at_start))
        env.advance(20 * min + 2_000)
        assertEquals(start + DrawCoordinator.FIRE_BIAS_MS, env.http.posts.single().atMs)
        val none = env.coordinator.arm(ArmRequest(KEY2, null, "t", null, null, listOf(a.id), JobMode.at_start))
        assertTrue("沒有開始時間就不能選 at_start", none is ArmResult.Rejected)
    }

    @Test fun b9RetryStopsWhenCampaignEnds() = runTest {
        val env = Env(this); env.settings = Settings(retryMaxAttempts = 999)
        val a = env.login()
        env.http.drawDefault = R.H(503)
        val end = env.now + 30_000
        env.armNow(a, endMs = end); env.advance(120_000)
        assertEquals(JobState.gave_up, env.job().state); assertTrue(env.job().message!!.contains("活動已結束"))
        assertTrue("結束後不再送出請求", env.http.calls.all { it.atMs < end })
    }
}
