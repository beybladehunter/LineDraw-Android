package com.linedraw.app.platform

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.linedraw.app.core.AlarmKind
import com.linedraw.app.core.PlannedAlarm

/**
 * 把 [com.linedraw.app.core.AlarmPlanner] 的計畫交給 AlarmManager。
 * - 有「精確鬧鐘」權限（SCHEDULE_EXACT_ALARM）：setExactAndAllowWhileIdle，Doze 中也準時喚醒。
 * - 沒有：退而求其次用 setAndAllowWhileIdle（可能延遲數分鐘），UI 會提示使用者開啟權限。
 */
class AlarmScheduler(private val ctx: Context) {
    private val am = ctx.getSystemService(AlarmManager::class.java)
    private val prefs = ctx.getSharedPreferences("alarms", Context.MODE_PRIVATE)

    fun canExact(): Boolean = am.canScheduleExactAlarms()

    private fun pending(a: PlannedAlarm): PendingIntent {
        val i = Intent(ctx, AlarmReceiver::class.java).apply {
            action = ACTION_ALARM
            data = Uri.parse("linedraw://alarm/${a.key}")
            putExtra("kind", a.kind.name); putExtra("key", a.key)
        }
        return PendingIntent.getBroadcast(ctx, a.key.hashCode(), i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun pendingForKey(key: String, kind: AlarmKind): PendingIntent = pending(PlannedAlarm(key, 0, kind))

    /** [clockOffsetMs]：校正後時間 − 裝置牆上時間；AlarmManager 吃的是裝置牆上時間。 */
    @Synchronized
    fun apply(plan: List<PlannedAlarm>, clockOffsetMs: Long) {
        val signature = plan.joinToString("|") { "${it.key}@${it.atMs}" } + "#$clockOffsetMs/${canExact()}"
        if (signature == prefs.getString("sig", null)) return
        val old = prefs.getStringSet("keys", emptySet()).orEmpty()
        val keep = plan.map { it.key }.toSet()
        for (k in old - keep) runCatching { am.cancel(pendingForKey(k, AlarmKind.FIRE)) }
        val exact = canExact()
        for (a in plan) {
            val at = a.atMs - clockOffsetMs
            val pi = pending(a)
            runCatching {
                if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
        }
        prefs.edit().putStringSet("keys", keep).putString("sig", signature).apply()
    }

    @Synchronized
    fun forceNextApply() { prefs.edit().remove("sig").apply() }

    companion object { const val ACTION_ALARM = "com.linedraw.standalone.ALARM" }
}
