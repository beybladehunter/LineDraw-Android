package com.linedraw.app.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SchedulerTest {
    private val min = 60_000L

    @Test fun preflightRunsAtMinus90SecondsAndFirstPostIsSentAtExactlyT() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 3 * 60 * min)
        val t = env.now + 30 * min
        env.armAt(a, t)
        env.advance(30 * min - 91_000)
        assertTrue("預檢之前不得有任何請求", env.http.calls.isEmpty())
        env.advance(1_500)
        assertEquals(JobState.preflight, env.job().state)
        val preflight = env.http.calls.single()
        assertEquals("GET", preflight.method); assertEquals(t - 90_000, preflight.atMs)
        env.advance(95_000)
        val calls = env.http.calls
        assertEquals("預檢查過狀態就不在開火前再 GET，第一次 POST 準點送出", listOf("GET", "POST"), calls.map { it.method })
        assertEquals(t + DrawCoordinator.FIRE_BIAS_MS, calls[1].atMs)
        assertEquals(JobState.done, env.job().state)
        assertEquals(1, env.events(LogEvent.FIRE).size); assertTrue(env.events(LogEvent.FIRE)[0].message.contains("距預定時間 500 ms"))
    }

    @Test fun failedPreflightIsNotFatalAndStatusIsCheckedBeforeFiring() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 3 * 60 * min)
        val t = env.now + 10 * min
        env.http.statusQ += R.H(503)
        env.armAt(a, t); env.advance(10 * min + 5_000)
        assertEquals(listOf("GET", "GET", "POST"), env.http.calls.map { it.method })
        assertEquals("預檢失敗 → T−2 秒再查一次，這樣 T 時刻的 POST 不用等 GET", t - 2_000, env.http.gets[1].atMs)
        assertEquals(t + DrawCoordinator.FIRE_BIAS_MS, env.http.posts.single().atMs)
    }

    @Test fun preflightFindingExistingResultEndsTheJobWithoutDrawing() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 3 * 60 * min)
        env.http.statusDefault = R.H(200, statusJson("WON"))
        env.armAt(a, env.now + 10 * min); env.advance(10 * min + 5_000)
        assertEquals(JobState.done, env.job().state); assertTrue(env.http.posts.isEmpty())
    }

    @Test fun preflight401SkipsAndAsksForLogin() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 3 * 60 * min)
        env.http.statusDefault = R.H(401)
        env.armAt(a, env.now + 10 * min); env.advance(10 * min + 5_000)
        assertEquals(JobState.skipped_needs_login, env.job().state); assertTrue(env.http.posts.isEmpty())
        assertEquals(AccountStatus.needs_login, env.accounts.status(env.accounts.get(a.id)!!))
    }

    @Test fun deviceClockAheadIsCorrectedUsingServerDateHeader() = runTest {
        // 裝置時鐘快 3 秒：未校正時會在伺服器時間 T−3s 就送出。預檢的 Date 標頭讓我們學到偏差。
        val env = Env(this, skewMs = 3_000); val a = env.login(lifeMs = 3 * 60 * min)
        val t = env.now + 10 * min
        env.armAt(a, t); env.advance(10 * min + 5_000)
        val post = env.http.posts.single()
        assertTrue("以伺服器時間計，POST 應在 T 附近（Date 只有 1 秒解析度）：實際偏差 ${post.atMs - t} ms", kotlin.math.abs(post.atMs - (t + DrawCoordinator.FIRE_BIAS_MS)) <= 600)
        assertTrue(env.sync.skewWarning)
        assertEquals("偏差超過 2 秒要提示並記一次", 1, env.events(LogEvent.CLOCK_SKEW).size)
        assertEquals(1, env.notifier.of(NoticeKind.clock_skew).size)
    }

    @Test fun smallClockDifferenceIsNotWarnedAndNotCorrectedFromQuantizationNoise() = runTest {
        val env = Env(this, skewMs = 0); val a = env.login(lifeMs = 3 * 60 * min)
        val t = env.now + 10 * min
        env.armAt(a, t); env.advance(10 * min + 5_000)
        assertEquals(0, env.sync.offsetMs)
        assertEquals(t + DrawCoordinator.FIRE_BIAS_MS, env.http.posts.single().atMs)
        assertFalse(env.sync.skewWarning)
        assertTrue(env.events(LogEvent.CLOCK_SKEW).isEmpty())
    }

    @Test fun armedJobsSurviveRestartAndStillFireOnTime() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 3 * 60 * min)
        val t = env.now + 40 * min
        env.armAt(a, t); env.advance(5 * min)
        assertEquals(1, env.jobStore.data.size)
        // 重啟：同樣的儲存、全新的協調器與記憶體狀態
        val env2 = Env(this, accountStore = env.accountStore, jobStore = env.jobStore, results = env.results)
        env.coordinator.cancel("job-1")                       // 舊行程已死，這裡只為了讓舊協調器不再動作
        env.jobStore.save(env.jobStore.data.map { if (it.id == "job-1") it.copy(state = JobState.waiting) else it })
        env2.coordinator.start()
        assertEquals(JobState.waiting, env2.job().state)
        env2.advance(36 * min)
        assertEquals(listOf("GET", "POST"), env2.http.calls.map { it.method })
        assertEquals(t + DrawCoordinator.FIRE_BIAS_MS, env2.http.posts.single().atMs)
        assertEquals(JobState.done, env2.job().state)
    }

    @Test fun inFlightJobAfterRestartChecksStatusBeforeAnyResend() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 3 * 60 * min)
        env.jobStore.save(listOf(Job("job-9", KEY1, "coupon:${LineConst.APP_ID}:$KEY1", "活動", a.id, JobMode.now, env.now, null, null,
            JobState.retry_wait, attempt = 2, maxAttempts = 30)))
        val env2 = Env(this, accountStore = env.accountStore, jobStore = env.jobStore, results = env.results)
        env2.http.statusDefault = R.H(200, statusJson("LOST"))
        env2.coordinator.start(); env2.advance(10_000)
        assertEquals(JobState.done, env2.coordinator.job("job-9")!!.state)
        assertEquals("重啟後不盲目重送：先 GET，已有結果就停", listOf("GET"), env2.http.calls.map { it.method })
        assertEquals(1, env2.events(LogEvent.RESUMED).size)
    }

    @Test fun restartAfterCampaignEndedGivesUpInsteadOfLateDraw() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 5 * 60 * min)
        val t = env.now + 10 * min
        env.armAt(a, t, endMs = t + 20 * min); env.advance(1 * min)
        // 模擬 App 被殺：時間一路過到活動結束之後才重啟
        env.coordinator.cancel("job-1")
        env.jobStore.save(env.jobStore.data.map { it.copy(state = JobState.waiting) })
        env.scheduler.advanceTimeBy(60 * min)
        val env2 = Env(this, accountStore = env.accountStore, jobStore = env.jobStore, results = env.results)
        env2.accountStore.save(env2.accountStore.data.map { it.copy(idToken = tokenOf("U1", env2.now + 60 * min).idToken, expiresAtMs = env2.now + 60 * min) })
        val e3 = Env(this, accountStore = env2.accountStore, jobStore = env2.jobStore, results = env2.results)
        e3.coordinator.start(); e3.advance(5_000)
        assertEquals(JobState.gave_up, e3.job().state); assertTrue(e3.job().message!!.contains("活動已結束"))
        assertTrue(e3.http.calls.isEmpty())
    }

    @Test fun restartLongAfterFireTimeWithoutKnownEndDoesNotDrawLate() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 5 * 60 * min)
        val t = env.now + 10 * min
        env.armAt(a, t); env.advance(1 * min)
        env.coordinator.cancel("job-1")
        env.jobStore.save(env.jobStore.data.map { it.copy(state = JobState.waiting) })
        env.scheduler.advanceTimeBy(60 * min)
        val env2 = Env(this, accountStore = env.accountStore, jobStore = env.jobStore, results = env.results)
        env2.accountStore.save(env2.accountStore.data.map { it.copy(idToken = tokenOf("U1", env2.now + 60 * min).idToken, expiresAtMs = env2.now + 60 * min) })
        val e3 = Env(this, accountStore = env2.accountStore, jobStore = env2.jobStore, results = env2.results)
        e3.coordinator.start(); e3.advance(5_000)
        assertEquals(JobState.gave_up, e3.job().state); assertTrue(e3.job().message!!.contains("未補抽"))
        assertTrue(e3.http.calls.isEmpty())
    }

    @Test fun accountsRunInParallelUpToFiveButSameAccountIsSequential() = runTest {
        val env = Env(this)
        val accts = (1..7).map { env.login("U$it") }
        env.http.drawDefault = R.H(200, drawJson("LOST"), latency = 1_000)
        env.http.statusDefault = R.H(200, statusJson(null), latency = 100)
        for (a in accts) env.armNow(a)
        env.advance(30_000)
        assertEquals(7, env.http.posts.size)
        assertTrue("同時進行的請求不得超過 5：${env.http.maxInFlight}", env.http.maxInFlight <= 5)
        assertTrue("應該有並行（>1）：${env.http.maxInFlight}", env.http.maxInFlight > 1)
        assertTrue(env.coordinator.jobs.value.all { it.state == JobState.done })
    }

    @Test fun sameAccountWithTwoCampaignsDrawsInOrder() = runTest {
        val env = Env(this); val a = env.login()
        env.http.drawDefault = R.H(200, drawJson("LOST"), latency = 1_000)
        env.armNow(a, KEY1, "A"); env.armNow(a, KEY2, "B")
        env.advance(30_000)
        val order = env.http.posts.map { it.path.substringAfter("/coupon/").substringBefore("/draw") }
        assertEquals(listOf(KEY1, KEY2), order)
        val first = env.http.posts[0].atMs; val second = env.http.posts[1].atMs
        assertTrue("第二個活動要等第一個結束（回應 1 秒）後才送出", second - first >= 1_000)
    }

    @Test fun armingManyAccountsCreatesOneJobPerAccount() = runTest {
        val env = Env(this)
        val a1 = env.login("U1"); val a2 = env.login("U2")
        val r = env.coordinator.arm(ArmRequest(KEY1, null, "t", null, null, listOf(a1.id, a2.id), JobMode.now)) as ArmResult.Ok
        assertEquals(2, r.jobs.size); assertEquals(setOf(a1.id, a2.id), r.jobs.map { it.accountId }.toSet())
    }

    @Test fun removingAccountCancelsItsJobs() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 3 * 60 * min)
        env.armAt(a, env.now + 30 * min)
        env.accounts.remove(a.id); env.coordinator.onAccountRemoved(a.id); env.advance(40 * min)
        assertEquals(JobState.cancelled, env.job().state); assertTrue(env.http.calls.isEmpty())
    }

    @Test fun clearFinishedKeepsActiveJobs() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 3 * 60 * min)
        env.armNow(a); env.advance(5_000)
        env.armAt(a, env.now + 30 * min, KEY2, "B")
        env.coordinator.clearFinished()
        assertEquals(listOf(JobState.waiting), env.coordinator.jobs.value.map { it.state })
    }

    // ── 計畫（鬧鐘）──
    @Test fun alarmPlannerListsReloginLeadPreflightFireAndAccountExpiry() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 90 * min)
        val t = env.now + 60 * min
        env.armAt(a, t)
        val plan = AlarmPlanner.plan(env.accounts.accounts.value, env.coordinator.jobs.value, env.settings, env.now)
        val byKind = plan.associateBy { it.kind }
        assertEquals(t - 15 * min, byKind[AlarmKind.RELOGIN_LEAD]!!.atMs)
        assertEquals(t - 120_000, byKind[AlarmKind.PREFLIGHT]!!.atMs)
        assertEquals(t, byKind[AlarmKind.FIRE]!!.atMs)
        assertEquals(env.now + 80 * min, byKind[AlarmKind.EXP_WARN]!!.atMs)
        assertEquals(env.now + 90 * min, byKind[AlarmKind.EXPIRED]!!.atMs)
        assertEquals(plan.map { it.atMs }, plan.map { it.atMs }.sorted())
        assertEquals("鬧鐘 key 不可重複", plan.size, plan.map { it.key }.toSet().size)
    }

    @Test fun alarmPlannerSkipsPastTimesAndFinishedJobs() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 90 * min)
        env.armNow(a); env.advance(5_000)
        val plan = AlarmPlanner.plan(env.accounts.accounts.value, env.coordinator.jobs.value, env.settings, env.now)
        assertTrue(plan.none { it.jobId != null })
        val late = AlarmPlanner.plan(env.accounts.accounts.value, emptyList(), env.settings, env.now + 85 * min)
        assertEquals(listOf(AlarmKind.EXPIRED), late.map { it.kind })
    }

    @Test fun foregroundServiceIsNeededForActiveJobsOrImminentAlarms() = runTest {
        val env = Env(this); val a = env.login(lifeMs = 5 * 60 * min)
        env.armAt(a, env.now + 60 * min)
        var plan = AlarmPlanner.plan(env.accounts.accounts.value, env.coordinator.jobs.value, env.settings, env.now)
        assertFalse(AlarmPlanner.needsForeground(env.coordinator.jobs.value, plan, env.now))
        plan = AlarmPlanner.plan(env.accounts.accounts.value, env.coordinator.jobs.value, env.settings, env.now + 56 * min)
        assertTrue(AlarmPlanner.needsForeground(env.coordinator.jobs.value, plan, env.now + 56 * min))
        env.http.drawDefault = R.H(503)
        env.armNow(a, KEY2, "B"); env.advance(1_000)
        assertEquals(JobState.retry_wait, env.coordinator.jobs.value.last().state)
        assertTrue(AlarmPlanner.needsForeground(env.coordinator.jobs.value, emptyList(), env.now))
    }
}
