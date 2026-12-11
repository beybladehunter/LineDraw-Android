package com.linedraw.app.platform

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.linedraw.app.LineDrawApp
import com.linedraw.app.MainActivity
import com.linedraw.app.R
import com.linedraw.app.core.AlarmPlanner
import com.linedraw.app.core.JobState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 前景服務：定時抽選待命與進行中（預檢、開火、重試）期間讓行程與 CPU 保持清醒，
 * 並顯示常駐通知。沒有事要做時自己停止；下次由精確鬧鐘叫醒（B5）。
 */
class DrawService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wake: PowerManager.WakeLock? = null
    private var idleSince = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NotificationChannels.create(this)
        startForeground(NOTIF_ID, notification("LineDraw 定時抽選待命中"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        val g = (application as LineDrawApp).graph
        g.coordinator.start()
        scope.launch {
            while (isActive) {
                tick(g)
                delay(1_000)
            }
        }
    }

    private fun tick(g: com.linedraw.app.platform.AppGraph) {
        val now = g.sync.now()
        val jobs = g.coordinator.jobs.value
        val plan = AlarmPlanner.plan(g.accounts.accounts.value, jobs, g.settings.value, now)
        val needs = AlarmPlanner.needsForeground(jobs, plan, now)
        val active = jobs.any { it.state == JobState.preflight || it.state == JobState.drawing || it.state == JobState.retry_wait } ||
            plan.any { it.atMs - now in -60_000..180_000 && it.jobId != null }
        setWake(active)
        val text = describe(g, now)
        val nm = getSystemService(android.app.NotificationManager::class.java)
        runCatching { nm.notify(NOTIF_ID, notification(text)) }
        if (needs) idleSince = 0 else {
            if (idleSince == 0L) idleSince = now
            if (now - idleSince > 15_000) { stopSelf() }
        }
    }

    private fun describe(g: AppGraph, now: Long): String {
        val jobs = g.coordinator.jobs.value.filter { !it.state.terminal }
        if (jobs.isEmpty()) return "沒有待執行的任務"
        val drawing = jobs.count { it.state == JobState.drawing || it.state == JobState.retry_wait || it.state == JobState.preflight }
        if (drawing > 0) return "抽選進行中（$drawing 個任務）"
        val next = jobs.filter { it.state == JobState.waiting || it.state == JobState.waiting_login }.minByOrNull { it.fireAtMs }
        return if (next != null) "下一個任務 ${(maxOf(0, next.fireAtMs - now) / 1000).let { "%d:%02d:%02d".format(it / 3600, it / 60 % 60, it % 60) }} 後開始" else "待命中"
    }

    @Suppress("DEPRECATION")
    private fun setWake(on: Boolean) {
        if (on) {
            if (wake == null) {
                val pm = getSystemService(PowerManager::class.java)
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LineDraw:draw").apply { setReferenceCounted(false) }
            }
            if (wake?.isHeld != true) wake?.acquire(10 * 60_000L)
        } else if (wake?.isHeld == true) wake?.release()
    }

    private fun notification(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).putExtra(EXTRA_TAB, "schedule"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, NotificationChannels.SERVICE)
            .setSmallIcon(R.drawable.ic_notification).setContentTitle("LineDraw").setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(pi).setCategory(NotificationCompat.CATEGORY_SERVICE).build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        (application as LineDrawApp).graph.coordinator.poke()
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { if (wake?.isHeld == true) wake?.release() }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val NOTIF_ID = 1001
        fun start(ctx: Context, reason: String) {
            runCatching {
                ctx.startForegroundService(Intent(ctx, DrawService::class.java).putExtra("reason", reason))
            }
        }
    }
}
