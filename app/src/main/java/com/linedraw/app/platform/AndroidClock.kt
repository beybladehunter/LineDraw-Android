package com.linedraw.app.platform

import android.os.SystemClock
import com.linedraw.app.core.Clock
import kotlinx.coroutines.delay

/** 單調時鐘用 elapsedRealtime：裝置休眠（Doze）期間也會前進，鬧鐘喚醒後剩餘時間才不會算錯。 */
object AndroidClock : Clock {
    override fun wallMs() = System.currentTimeMillis()
    override fun monoMs() = SystemClock.elapsedRealtime()
    override suspend fun sleep(ms: Long) { if (ms > 0) delay(ms) }
}
