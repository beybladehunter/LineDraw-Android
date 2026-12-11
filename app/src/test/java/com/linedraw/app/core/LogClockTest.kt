package com.linedraw.app.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LogClockTest {
    @get:Rule val tmp = TemporaryFolder()
    private val jwt = fakeJwt("Usecret", 2_000_000_000L)

    @Test fun maskKeepsFirstSixCharsAndEllipsis() {
        assertEquals("abcdef…", Mask.token("abcdefghijklmnop"))
        assertEquals("…", Mask.token("abc"))
    }

    @Test fun logMasksJwtBearerCodeVerifierAndJsonFields() {
        val log = LogBuffer({ 0L })
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val msgs = listOf(
            "token=$jwt", "Authorization: Bearer $jwt", "Bearer ABCDEFGHIJKLMN",
            "https://x/liff/?code=SECRETCODE9999&state=STATE12345", "code_verifier=$verifier",
            "{\"id_token\":\"$jwt\",\"access_token\":\"ACCESSTOKENVALUE\",\"refresh_token\":\"REFRESHTOKENVALUE\"}",
            "raw verifier $verifier appears"
        )
        for (m in msgs) log.info(LogEvent.LOGIN_OK, m)
        val all = log.export()
        for (secret in listOf(jwt, jwt.substringAfter('.').substringBefore('.'), "SECRETCODE9999", "STATE12345", verifier,
            "ACCESSTOKENVALUE", "REFRESHTOKENVALUE", "ABCDEFGHIJKLMN"))
            assertFalse("log 不得出現 $secret", all.contains(secret))
        assertTrue(all.contains("eyJ"))                 // 只剩前 6 碼
        assertTrue(all.contains("SECRET…"))
    }

    @Test fun logKeepsLast2000EntriesWithIncreasingSeq() {
        val log = LogBuffer({ 1L })
        repeat(2_100) { log.info(LogEvent.ATTEMPT, "m$it") }
        val s = log.snapshot()
        assertEquals(2_000, s.size); assertEquals(101L, s.first().seq); assertEquals(2_100L, s.last().seq)
        assertEquals("m2099", s.last().message)
        assertEquals(10, log.since(2_090).size)
    }

    @Test fun logEntryHasAllSpecFieldsAndMillisecondTimestamps() {
        val log = LogBuffer({ 1_700_000_000_123L })
        val e = log.add(LogLevel.WARN, LogEvent.RETRY_WAIT, "m", "帳號", "活動", 503, 2, 30, 456)
        assertEquals(1L, e.seq); assertEquals(1_700_000_000_123L, e.tsMs); assertEquals(LogLevel.WARN, e.level)
        assertEquals("帳號", e.accountName); assertEquals("活動", e.campaign); assertEquals(503, e.httpStatus)
        assertEquals(2, e.attempt); assertEquals(30, e.maxAttempts); assertEquals(456L, e.elapsedMs)
        val line = LogBuffer.format(e, java.time.ZoneOffset.UTC)
        assertTrue(line, line.startsWith("2023-11-14 22:13:20.123 WARN  RETRY_WAIT"))
        assertTrue(line.contains("第 2/30 次")); assertTrue(line.contains("HTTP 503")); assertTrue(line.contains("456ms"))
        assertEquals(LogEntry.fromMap(Json.parseObject(Json.stringify(e.toMap()))!!), e)
    }

    @Test fun allSpecEventsExist() {
        val spec = "LOGIN_OK LOGIN_FAIL TOKEN_EXPIRING TOKEN_EXPIRED ARMED PREFLIGHT FIRE ATTEMPT RETRY_WAIT RESULT_WON RESULT_LOST RESULT_REVIEW RESULT_ALREADY GAVE_UP PAUSED_LOGIN RESUMED SKIPPED CLOCK_SKEW".split(" ")
        assertEquals(spec.toSet(), LogEvent.entries.map { it.name }.toSet())
    }

    @Test fun logFilePersistsAcrossRestartAndCompacts() {
        val f = File(tmp.root, "log.jsonl")
        val a = LogBuffer({ 5L }, 50, FileLogSink(f, 50))
        repeat(30) { a.info(LogEvent.ATTEMPT, "m$it") }
        val b = LogBuffer({ 5L }, 50, FileLogSink(f, 50))
        assertEquals(30, b.snapshot().size); b.info(LogEvent.ATTEMPT, "next")
        assertEquals(31L, b.snapshot().last().seq)
        repeat(200) { b.info(LogEvent.ATTEMPT, "x$it") }
        assertTrue("檔案要壓縮，不能無限長：${f.readLines().size}", f.readLines().size <= 150)
        assertEquals(50, LogBuffer({ 5L }, 50, FileLogSink(f, 50)).snapshot().size)
        assertFalse(f.readText().contains("SECRET"))
    }

    // ── 時鐘 ──
    private val rfc = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
    private fun date(ms: Long) = rfc.format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneOffset.UTC))

    @Test fun clockSyncDetectsOffsetFromDateHeaderWithinOneSecond() {
        val clock = object : Clock { var w = T0 + 5_000; override fun wallMs() = w; override fun monoMs() = 0L; override suspend fun sleep(ms: Long) {} }
        val sync = ClockSync(clock)                      // 裝置快 5 秒
        assertTrue(sync.onServerDate(date(T0 + 400), clock.w - 30, clock.w + 30))   // 伺服器真實時間 T0+400，Date 截斷為 T0
        assertTrue("偏差約 −5 秒（誤差 ≤ 1 秒）：${sync.offsetMs}", kotlin.math.abs(sync.offsetMs + 5_000) <= 1_000)
        assertTrue(sync.skewWarning)
        assertEquals(clock.w + sync.offsetMs, sync.now())
    }

    @Test fun clockSyncDoesNotInventOffsetFromQuantizationOrSmallDifference() {
        val clock = object : Clock { var w = T0 + 700; override fun wallMs() = w; override fun monoMs() = 0L; override suspend fun sleep(ms: Long) {} }
        val sync = ClockSync(clock)
        sync.onServerDate(date(T0 + 700), clock.w - 20, clock.w + 20)               // 一致，Date 截斷為 T0
        assertEquals(0, sync.offsetMs); assertFalse(sync.skewWarning)
        val c2 = object : Clock { var w = T0 + 1_800; override fun wallMs() = w; override fun monoMs() = 0L; override suspend fun sleep(ms: Long) {} }
        val s2 = ClockSync(c2)
        s2.onServerDate(date(T0), c2.w - 20, c2.w + 20)                              // 裝置快 1.8 秒，仍在 2 秒容許內
        assertFalse("2 秒以內不警示", s2.skewWarning)
    }

    @Test fun clockSyncNarrowsEstimateWithSamplesAtDifferentPhases() {
        val clock = object : Clock { var w = T0; override fun wallMs() = w; override fun monoMs() = 0L; override suspend fun sleep(ms: Long) {} }
        val sync = ClockSync(clock)
        val skew = 7_300L                                // 裝置快 7.3 秒
        for (phase in listOf(0L, 250L, 500L, 750L, 900L)) {
            val server = T0 + 10_000 + phase
            clock.w = server + skew
            sync.onServerDate(date(server), clock.w - 25, clock.w + 25)
        }
        assertTrue("多個樣本後估計應更接近 −7.3 秒：${sync.offsetMs}", kotlin.math.abs(sync.offsetMs + skew) <= 250)
    }

    @Test fun clockSyncIgnoresMissingOrBadDateAndResetsOnContradiction() {
        val clock = object : Clock { var w = T0; override fun wallMs() = w; override fun monoMs() = 0L; override suspend fun sleep(ms: Long) {} }
        val sync = ClockSync(clock)
        assertFalse(sync.onServerDate(null, 0, 0)); assertFalse(sync.onServerDate("garbage", 0, 0))
        sync.onServerDate(date(T0 - 20_000), clock.w - 10, clock.w + 10)
        assertTrue(sync.offsetMs < -19_000)
        sync.onServerDate(date(T0), clock.w - 10, clock.w + 10)                     // 使用者剛把時間校正了
        assertEquals(0, sync.offsetMs)
    }

    @Test fun skewMonitorReportsOnceAndRearmsAfterRecovery() {
        val clock = object : Clock { var w = T0 + 10_000; override fun wallMs() = w; override fun monoMs() = 0L; override suspend fun sleep(ms: Long) {} }
        val sync = ClockSync(clock); val log = LogBuffer({ 0 }); val n = CollectingNotifier()
        val mon = ClockSkewMonitor(sync, log, n)
        sync.onServerDate(date(T0), clock.w, clock.w); mon.report(); mon.report()
        assertEquals(1, n.of(NoticeKind.clock_skew).size)
        clock.w = T0; sync.reset(); sync.onServerDate(date(T0), clock.w, clock.w); mon.report()
        clock.w = T0 + 10_000; sync.reset(); sync.onServerDate(date(T0), clock.w, clock.w); mon.report()
        assertEquals(2, n.of(NoticeKind.clock_skew).size)
    }
}
