package com.linedraw.app.ui

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.linedraw.app.core.*
import com.linedraw.app.platform.NotificationChannels
import com.linedraw.app.platform.Permissions
import com.linedraw.app.platform.WebProfiles
import kotlinx.coroutines.launch

@Composable
fun AccountTab(c: UiCtx) {
    val ctx = LocalContext.current
    val accounts by c.g.accounts.accounts.collectAsStateWithLifecycle()
    val offset by c.g.sync.offsetState.collectAsStateWithLifecycle()
    var limitMessage by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf<Account?>(null) }
    LazyColumn(Modifier.fillMaxSize().testTag("accountList"), contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Muted("帳號", 13)
                Text("LINE 帳號", fontSize = 26.sp, fontWeight = FontWeight.Bold)
            }
        }
        if (c.g.sync.skewWarning) item {
            Banner("裝置時鐘與伺服器相差約 %.1f 秒（超過 2 秒）。排程時間已改用校正後的時間；建議到系統設定開啟自動校時。".format(offset / 1000.0), Amber)
        }
        item {
            Muted("授權只有約 1 小時，且無法在背景自動續期；到期後要重新登入（登入頁通常已有 LINE 登入狀態，多半一鍵完成）。", 12)
        }
        if (accounts.isEmpty()) item {
            CardBox { Text("尚未登入", fontSize = 20.sp, fontWeight = FontWeight.Bold); Muted("按下方「新增 LINE 帳號」，在 App 內的 LINE 網頁登入。LineDraw 不會讀取你輸入的帳號密碼。", 14) }
        }
        items(accounts, key = { it.id }) { a ->
            val st = c.g.accounts.status(a, c.now)
            val rem = c.g.accounts.remainingMs(a, c.now)
            CardBox(Modifier.testTag("account:${a.id}")) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(44.dp).clip(CircleShape).background(statusColor(st).copy(alpha = .15f)), contentAlignment = Alignment.Center) {
                        Text(a.displayName.take(1), fontWeight = FontWeight.Bold, color = statusColor(st), fontSize = 18.sp)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) { Text(a.displayName, fontWeight = FontWeight.SemiBold, fontSize = 17.sp); Tag(statusLabel(st), statusColor(st)) }
                }
                Row(verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f)) {
                        Muted("授權剩餘")
                        Text(if (st == AccountStatus.needs_login) "已過期" else countdown(rem ?: 0), fontFamily = FontFamily.Monospace, fontSize = 32.sp,
                            fontWeight = FontWeight.Bold, color = statusColor(st), modifier = Modifier.testTag("remaining:${a.id}"))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { c.startLogin(a.id) }, modifier = Modifier.testTag("relogin:${a.id}")) { Text("重新登入") }
                    OutlinedButton(onClick = { removing = a }) { Text("移除") }
                }
            }
        }
        item {
            CardBox {
                Button(onClick = {
                    when (val chk = c.g.accounts.checkCanAdd()) {
                        is AddCheck.Allowed -> { limitMessage = ""; c.startLogin(null) }
                        is AddCheck.Blocked -> limitMessage = chk.message
                    }
                }, modifier = Modifier.fillMaxWidth().testTag("addAccount")) { Text("新增 LINE 帳號") }
                if (limitMessage.isNotBlank()) Text("$limitMessage。若要換帳號，請先移除目前的帳號。", color = Red, fontSize = 13.sp, modifier = Modifier.testTag("limitMessage"))
                else if (accounts.size >= (c.g.accounts.policy.maxAccounts ?: Int.MAX_VALUE)) Muted(c.g.accounts.policy.limitMessage + "。", 12)
                Muted(if (WebProfiles.supported()) "登入資料（cookie／storage）使用每帳號獨立的 WebView 資料區。" else "此裝置的 WebView 不支援多資料區，登入資料使用共用資料區。", 11)
            }
        }
        item { BackgroundChecklist(c) }
    }
    removing?.let { a ->
        AlertDialog(onDismissRequest = { removing = null }, title = { Text("移除「${a.displayName}」？") },
            text = { Text("會刪除這個帳號的授權與登入資料區，並取消它的排程任務。抽選結果紀錄會保留。") },
            confirmButton = { Button(onClick = {
                removing = null
                c.g.coordinator.onAccountRemoved(a.id); c.g.accounts.remove(a.id); WebProfiles.delete(ctx.applicationContext, a.profile)
            }) { Text("移除") } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("取消") } })
    }
}

/** 背景計時需要的三項系統授權：通知、精確鬧鐘、忽略電池最佳化（B5）。 */
@Composable
fun BackgroundChecklist(c: UiCtx) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(c.now / 3000) { tick++ }
    val notif = NotificationChannels.permissionGranted(ctx)
    val exact = Permissions.exactAlarmGranted(ctx)
    val battery = Permissions.batteryOptimizationIgnored(ctx)
    CardBox(Modifier.testTag("backgroundChecklist")) {
        Text("背景計時（App 不在前景也要準時）", fontWeight = FontWeight.SemiBold)
        CheckRow("通知權限", notif, "到期提醒與抽選結果要靠通知。", "允許通知") { c.requestNotifications() }
        CheckRow("精確鬧鐘", exact, "定時抽選要在指定的那一刻叫醒 App；沒有這個權限可能延遲數分鐘。", "前往設定") {
            ctx.startActivity(Permissions.exactAlarmIntent(ctx).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        CheckRow("關閉電池最佳化", battery, "避免系統在休眠時把 App 凍結。", "前往設定") {
            runCatching { ctx.startActivity(Permissions.batteryIntent(ctx).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { ctx.startActivity(Permissions.batteryListIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }
}

@Composable
private fun CheckRow(title: String, ok: Boolean, sub: String, action: String, onAction: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { Text(title); Tag(if (ok) "已就緒" else "未開啟", if (ok) Green else Amber) }
            Muted(sub)
        }
        if (!ok) TextButton(onClick = onAction) { Text(action) }
    }
}
