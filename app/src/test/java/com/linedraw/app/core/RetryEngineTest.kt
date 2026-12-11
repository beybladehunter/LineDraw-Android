package com.linedraw.app.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@OptIn(ExperimentalCoroutinesApi::class)
class RetryEngineTest {

    @Test fun retries503UntilSuccess() = runTest {
        val env = Env(this); val a = env.login()
        repeat(5) { env.http.drawQ += R.H(503, "busy") }
        env.http.drawDefault = R.H(200, drawJson("WON"))
        env.armNow(a); env.advance(60_000)
        val j = env.job()
        assertEquals(JobState.done, j.state); assertEquals("WON", j.result); assertEquals(6, j.attempt)
        assertEquals(6, env.http.posts.size)
        assertEquals("第一次嘗試前先查一次狀態（B8）", 1, env.http.gets.size)
        // 重試間隔＝上一次回應結束到下一次請求開始：50ms 延遲＋3 秒
        env.http.posts.zipWithNext { x, y -> assertEquals(3050, y.atMs - x.atMs) }
        assertEquals(1, env.events(LogEvent.RESULT_WON).size)
        assertEquals(5, env.events(LogEvent.RETRY_WAIT).size)
        assertEquals("WON", env.results.data.values.single().status)
        assertEquals(1, env.notifier.of(NoticeKind.job_result).size)
    }

    @Test fun exhaustingAttemptsStopsAndNotifies() = runTest {
        val env = Env(this); env.settings = Settings(retryMaxAttempts = 4)
        val a = env.login()
        env.http.drawDefault = R.H(503, "busy")
        env.armNow(a); env.advance(120_000)
        val j = env.job()
        assertEquals(JobState.gave_up, j.state); assertEquals(4, j.attempt); assertEquals(4, env.http.posts.size)
        assertTrue(j.message!!.contains("用盡 4 次"))
        assertEquals(1, env.notifier.of(NoticeKind.gave_up).size)
        assertEquals(1, env.events(LogEvent.GAVE_UP).size)
        // 失敗以 ERROR 留底，之後可被覆寫
        assertEquals("ERROR", env.results.data.values.single().status)
    }

    @Test fun defaultMaxAttemptsIs30IncludingFirst() = runTest {
        val env = Env(this); val a = env.login()
        assertEquals(30, env.settings.retryMaxAttempts)
        env.http.drawDefault = R.H(503, "busy")
        env.armNow(a); env.advance(10 * 60_000)
        assertEquals(30, env.http.posts.size); assertEquals(JobState.gave_up, env.job().state)
        assertEquals(30, env.job().attempt); assertEquals(30, env.job().maxAttempts)
    }

    @Test fun unauthorizedMidwayPausesForLoginAndStopsSending() = runTest {
        val env = Env(this); val a = env.login()
        env.http.drawQ += R.H(503); env.http.drawQ += R.H(503); env.http.drawQ += R.H(401, "{\"message\":\"Invalid idToken\"}")
        env.armNow(a); env.advance(60_000)
        val j = env.job()
        assertEquals(JobState.paused_login, j.state); assertEquals(3, j.attempt)
        assertEquals(3, env.http.posts.size)
        env.advance(120_000)
        assertEquals("暫停後不得再對該帳號送出任何請求", 3, env.http.posts.size)
        assertEquals(AccountStatus.needs_login, env.accounts.status(env.accounts.get(a.id)!!))
        assertEquals(1, env.notifier.of(NoticeKind.token_expired).size)
        assertEquals(1, env.events(LogEvent.PAUSED_LOGIN).size)
    }

    @Test fun timeoutThenStatusShowsAlreadyDrawnNeverResends() = runTest {
        val env = Env(this); val a = env.login()
        env.http.statusQ += R.H(200, statusJson(null))          // 開火前查詢：還沒抽
        env.http.drawQ += R.Fail(SocketTimeoutException("read timed out"))
        env.http.statusQ += R.H(200, statusJson("WON"))          // 逾時後下一輪先查：其實已經抽中
        env.armNow(a); env.advance(60_000)
        val j = env.job()
        assertEquals(JobState.done, j.state); assertEquals("WON", j.result)
        assertEquals("不得盲目重送", 1, env.http.posts.size)
        assertEquals(2, env.http.gets.size)
        assertEquals(1, env.events(LogEvent.RESULT_ALREADY).size)
        assertEquals("WON", env.results.data.values.single().status)
    }

    @Test fun timeoutThenStatusPendingResendsOnce() = runTest {
        val env = Env(this); val a = env.login()
        env.http.drawQ += R.Fail(SocketTimeoutException("read timed out"))
        env.http.drawDefault = R.H(200, drawJson("LOST"))
        env.armNow(a); env.advance(60_000)
        assertEquals(JobState.done, env.job().state)
        assertEquals(listOf("GET", "POST", "GET", "POST"), env.http.calls.map { it.method })
    }

    @Test fun retryDisabledRecordsFailureWithoutRetrying() = runTest {
        val env = Env(this); env.settings = Settings(retryEnabled = false)
        val a = env.login()
        env.http.drawDefault = R.H(503, "busy")
        env.armNow(a); env.advance(60_000)
        val j = env.job()
        assertEquals(JobState.gave_up, j.state); assertEquals(1, env.http.posts.size); assertEquals(1, j.maxAttempts)
        assertTrue(j.message!!.contains("重試已關閉"))
        assertEquals("ERROR", env.results.data.values.single().status)
    }

    @Test fun intervalAndMaxAttemptSettingsTakeEffect() = runTest {
        val env = Env(this); env.settings = Settings(retryIntervalSec = 7, retryMaxAttempts = 3)
        val a = env.login()
        env.http.drawDefault = R.H(503)
        env.armNow(a); env.advance(120_000)
        assertEquals(3, env.http.posts.size)
        env.http.posts.zipWithNext { x, y -> assertEquals(7050, y.atMs - x.atMs) }
        assertEquals(JobState.gave_up, env.job().state)
    }

    @Test fun existingResultIsRecordedAndNoDrawIsSent() = runTest {
        val env = Env(this); val a = env.login()
        env.http.statusDefault = R.H(200, statusJson("LOST"))
        env.armNow(a); env.advance(10_000)
        assertEquals(JobState.done, env.job().state); assertEquals("LOST", env.job().result)
        assertTrue(env.http.posts.isEmpty())
        assertEquals(1, env.events(LogEvent.RESULT_ALREADY).size)
        assertTrue(env.results.data.values.single().message.contains("既有狀態"))
    }

    @Test fun nonRetryableStatusesTerminateWithRawResponse() = runTest {
        for (code in listOf(400, 403, 404, 410, 500)) {
            val env = Env(this); val a = env.login()
            env.http.drawDefault = R.H(code, "{\"message\":\"nope-$code\"}")
            env.armNow(a); env.advance(30_000)
            val j = env.job()
            assertEquals("HTTP $code 不可重試", JobState.gave_up, j.state)
            assertEquals(1, env.http.posts.size)
            assertTrue(j.message!!.contains("HTTP $code")); assertTrue(j.message!!.contains("nope-$code"))
        }
    }

    @Test fun gatewayErrorsAndNetworkErrorsAreRetried() = runTest {
        val env = Env(this); val a = env.login()
        env.http.drawQ += R.H(502); env.http.drawQ += R.H(504)
        env.http.drawQ += R.Fail(UnknownHostException("dns"))
        env.http.drawQ += R.Fail(IOException("connection reset"))
        env.http.statusQ += R.H(200, statusJson(null))
        env.http.drawDefault = R.H(200, drawJson("REVIEW"))
        env.armNow(a); env.advance(120_000)
        val j = env.job()
        assertEquals(JobState.done, j.state); assertEquals("REVIEW", j.result)
        assertEquals(5, env.http.posts.size)
        assertEquals(1, env.events(LogEvent.RESULT_REVIEW).size)
    }

    @Test fun offlineIsTreatedLike503AndNotifiesAfterExhaustion() = runTest {
        val env = Env(this); env.settings = Settings(retryMaxAttempts = 3)
        val a = env.login()
        env.http.statusDefault = R.Fail(UnknownHostException("offline"))
        env.http.drawDefault = R.Fail(UnknownHostException("offline"))
        env.armNow(a); env.advance(120_000)
        val j = env.job()
        assertEquals(JobState.gave_up, j.state); assertEquals(3, j.attempt)
        assertEquals(1, env.notifier.of(NoticeKind.gave_up).size)
    }

    @Test fun drawRequestsCarryEmptyBodyAndBearerToken() = runTest {
        val env = Env(this); val a = env.login()
        env.armNow(a); env.advance(5_000)
        assertNull(env.http.gets.single().bodyLen)
        assertEquals(0, env.http.posts.single().bodyLen)
        assertEquals(env.accounts.get(a.id)!!.idToken, env.http.posts.single().bearer)
    }

    @Test fun definiteResultsAreNeverOverwrittenButErrorIs() = runTest {
        val store = MemoryResultStore()
        fun rec(s: String) = ResultRecord("acct:1", "coupon:a:K", s, null, "", "t", 1)
        assertTrue(store.save(rec("ERROR")))
        assertTrue("ERROR 可被覆寫", store.save(rec("LOST")))
        assertFalse("確定結果不可覆寫", store.save(rec("WON")))
        assertFalse(store.save(rec("ERROR")))
        assertEquals("LOST", store.get("acct:1", "coupon:a:K")!!.status)
    }

    @Test fun localDefiniteResultPreventsArmingTwice() = runTest {
        val env = Env(this); val a = env.login()
        env.results.save(ResultRecord(a.recordKey, "coupon:${LineConst.APP_ID}:$KEY1", "WON", null, "", "t", 1))
        val r = env.armNow(a)
        assertTrue(r is ArmResult.Rejected); assertTrue((r as ArmResult.Rejected).message.contains("已有結果"))
        assertTrue(env.http.calls.isEmpty())
    }

    @Test fun duplicateActiveJobForSameAccountAndCampaignIsRejected() = runTest {
        val env = Env(this); val a = env.login()
        env.http.drawDefault = R.H(503)
        assertTrue(env.armNow(a) is ArmResult.Ok)
        assertTrue(env.armNow(a) is ArmResult.Rejected)
    }

    @Test fun cancelStopsFurtherRequests() = runTest {
        val env = Env(this); val a = env.login()
        env.http.drawDefault = R.H(503)
        env.armNow(a); env.advance(10_000)
        val before = env.http.calls.size
        env.coordinator.cancel("job-1"); env.advance(60_000)
        assertEquals(JobState.cancelled, env.job().state); assertEquals(before, env.http.calls.size)
    }
}
