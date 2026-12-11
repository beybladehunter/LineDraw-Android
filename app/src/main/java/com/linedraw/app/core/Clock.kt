package com.linedraw.app.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs

/**
 * 時鐘抽象。測試時換成假時鐘（虛擬時間），正式環境用系統時鐘。
 * - [wallMs]：裝置牆上時間（可能被使用者改、與伺服器有差）。
 * - [monoMs]：單調時鐘，不受牆上時間調整影響。Android 實作必須用 elapsedRealtime（休眠也會前進）。
 * - [sleep]：掛起指定毫秒。
 */
interface Clock {
    fun wallMs(): Long
    fun monoMs(): Long
    suspend fun sleep(ms: Long)
}

object SystemClockImpl : Clock {
    override fun wallMs() = System.currentTimeMillis()
    override fun monoMs() = System.nanoTime() / 1_000_000
    override suspend fun sleep(ms: Long) { if (ms > 0) delay(ms) }
}

/**
 * 以 coupon API 回應標頭 `Date` 估算「伺服器時間 − 本機時間」。
 *
 * Date 只有 1 秒解析度（伺服器截斷到整秒），所以每次回應只能告訴我們：
 * 伺服器產生 Date 的那一刻，真實時間落在 [D, D+1s)，而那一刻在我們送出與收到之間。
 * 每筆樣本因此是一個「offset 區間」[D − received, D + 1000 − sent)。
 * 把最近幾筆樣本的區間取交集：區間包含 0 代表本機時鐘與伺服器一致（不需要校正，避免把 ±0.5 秒的量測誤差
 * 當成偏差）；否則取區間中點。樣本互相矛盾（使用者剛改過系統時間）就丟掉舊樣本重新估計。
 * 授權剩餘時間＝exp*1000 − [now]。
 */
class ClockSync(private val clock: Clock) {
    private class Sample(val lo: Long, val hi: Long)
    private val samples = ArrayDeque<Sample>()

    @Volatile var offsetMs: Long = 0
        private set
    @Volatile var sampleCount: Int = 0
        private set

    private val offsetFlow = MutableStateFlow(0L)
    /** 給 UI 觀察的時鐘差（毫秒）。 */
    val offsetState: StateFlow<Long> get() = offsetFlow

    /** 校正後的「現在」（毫秒 epoch）。 */
    fun now(): Long = clock.wallMs() + offsetMs

    /** 時鐘差超過 2 秒就要在 UI 顯示警示（規格 §4）。 */
    val skewWarning: Boolean get() = sampleCount > 0 && abs(offsetMs) > SKEW_WARN_MS

    /** 回傳 true 代表這筆樣本被採用。 */
    @Synchronized
    fun onServerDate(dateHeader: String?, sentWallMs: Long, receivedWallMs: Long): Boolean {
        val server = parseHttpDate(dateHeader) ?: return false
        val s = Sample(server - receivedWallMs, server + 1000 - sentWallMs)
        samples.addLast(s)
        while (samples.size > 8) samples.removeFirst()
        var lo = samples.maxOf { it.lo }
        var hi = samples.minOf { it.hi }
        if (lo >= hi) { // 互相矛盾：只信最新一筆
            samples.clear(); samples.addLast(s)
            lo = s.lo; hi = s.hi
        }
        offsetMs = if (lo <= 0 && 0 < hi) 0 else (lo + hi) / 2
        sampleCount = samples.size
        offsetFlow.value = offsetMs
        return true
    }

    @Synchronized
    fun reset() { samples.clear(); offsetMs = 0; sampleCount = 0; offsetFlow.value = 0 }

    companion object {
        const val SKEW_WARN_MS = 2_000L
        fun parseHttpDate(value: String?): Long? {
            if (value.isNullOrBlank()) return null
            return runCatching { ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
        }
    }
}
