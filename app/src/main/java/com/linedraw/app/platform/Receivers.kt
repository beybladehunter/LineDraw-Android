package com.linedraw.app.platform

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.linedraw.app.LineDrawApp
import com.linedraw.app.core.AlarmKind
import kotlinx.coroutines.launch

/** 鬧鐘到點：叫醒前景服務（預檢／開火前）或直接發出到期提醒。 */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val g = (context.applicationContext as LineDrawApp).graph
        val kind = runCatching { AlarmKind.valueOf(intent.getStringExtra("kind") ?: "") }.getOrNull() ?: return
        when (kind) {
            AlarmKind.RELOGIN_LEAD, AlarmKind.PREFLIGHT, AlarmKind.FIRE -> {
                DrawService.start(context, "alarm:${kind.name}")
                g.coordinator.poke()
            }
            AlarmKind.EXP_WARN, AlarmKind.EXPIRED -> {
                val pending = goAsync()
                g.appScope.launch {
                    try { g.coordinator.tickAccountsNow() } finally { pending.finish() }
                }
            }
        }
    }
}

/** 開機、App 更新、改時間／時區、精確鬧鐘權限變更：重建排程（B5）。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val g = (context.applicationContext as LineDrawApp).graph
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED, "android.intent.action.LOCKED_BOOT_COMPLETED" -> {
                g.alarms.forceNextApply()
                g.reschedule()
                g.coordinator.poke()
            }
        }
    }
}
