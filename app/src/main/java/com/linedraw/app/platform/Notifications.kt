package com.linedraw.app.platform

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.linedraw.app.MainActivity
import com.linedraw.app.R
import com.linedraw.app.core.Notice
import com.linedraw.app.core.NoticeKind
import com.linedraw.app.core.Notifier
import com.linedraw.app.core.Settings

object NotificationChannels {
    const val ALERTS = "alerts"
    const val RESULTS = "results"
    const val SERVICE = "service"

    fun create(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(ALERTS, "授權與重新登入提醒", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "授權即將到期、已到期、定時抽選前需要重新登入、任務被跳過"
        })
        nm.createNotificationChannel(NotificationChannel(RESULTS, "抽選結果", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "抽選結果、放棄重試、自動接續"
        })
        nm.createNotificationChannel(NotificationChannel(SERVICE, "背景計時", NotificationManager.IMPORTANCE_LOW).apply {
            description = "定時抽選待命與進行中的常駐通知"
        })
    }

    /** Android 13+ 才需要執行階段通知權限。 */
    fun permissionGranted(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}

const val EXTRA_TAB = "linedraw.tab"
const val EXTRA_RELOGIN_ACCOUNT = "linedraw.relogin_account"

/** 把核心層的 [Notice] 變成系統通知。設定關閉通知時不發送（畫面橫幅不受影響）。 */
class AndroidNotifier(private val ctx: Context, private val settings: () -> Settings) : Notifier {
    @SuppressLint("MissingPermission")
    override fun notify(notice: Notice) {
        if (!settings().notificationsEnabled) return
        if (!NotificationChannels.permissionGranted(ctx)) return
        val urgent = notice.kind in setOf(NoticeKind.relogin_needed, NoticeKind.token_expiring, NoticeKind.token_expired, NoticeKind.job_skipped, NoticeKind.clock_skew)
        val title = when (notice.kind) {
            NoticeKind.relogin_needed -> "請重新登入 LINE"
            NoticeKind.token_expiring -> "授權即將過期"
            NoticeKind.token_expired -> "授權已過期"
            NoticeKind.gave_up -> "抽選已放棄"
            NoticeKind.clock_skew -> "裝置時鐘不準"
            NoticeKind.job_skipped -> "定時抽選被跳過"
            NoticeKind.job_result -> "抽選結果"
            NoticeKind.job_resumed -> "已自動接續抽選"
        }
        val needsLogin = notice.kind in setOf(NoticeKind.relogin_needed, NoticeKind.token_expiring, NoticeKind.token_expired, NoticeKind.job_skipped)
        val tab = if (needsLogin) "account" else if (notice.kind == NoticeKind.clock_skew) "account" else "schedule"
        val open = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_TAB, tab)
            if (needsLogin && notice.accountId != null) putExtra(EXTRA_RELOGIN_ACCOUNT, notice.accountId)
        }
        val pi = PendingIntent.getActivity(ctx, notice.id.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = NotificationCompat.Builder(ctx, if (urgent) NotificationChannels.ALERTS else NotificationChannels.RESULTS)
            .setSmallIcon(R.drawable.ic_notification).setContentTitle(title).setContentText(notice.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notice.message))
            .setContentIntent(pi).setAutoCancel(true)
            .setCategory(if (urgent) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_STATUS)
            .setPriority(if (urgent) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
        if (needsLogin && notice.accountId != null) b.addAction(0, "重新登入", pi)
        runCatching { NotificationManagerCompat.from(ctx).notify(notice.id.hashCode(), b.build()) }
    }
}
