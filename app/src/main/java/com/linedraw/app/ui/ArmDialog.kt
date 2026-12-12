package com.linedraw.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.linedraw.app.core.*
import com.linedraw.app.data.Draw
import com.linedraw.app.data.couponKey
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** 建立「立即抽」或「定時抽選」。多筆活動會各自建立任務；同一帳號的活動依序進行。 */
@Composable
fun ArmDialog(c: UiCtx, draws: List<Draw>, onDismiss: () -> Unit, onDone: () -> Unit) {
    val accounts by c.g.accounts.accounts.collectAsStateWithLifecycle()
    val settings by c.g.settings.collectAsStateWithLifecycle()
    var chosen by remember { mutableStateOf(accounts.map { it.id }.toSet()) }
    val allHaveStart = draws.all { it.startsAt != null }
    var mode by remember { mutableStateOf(if (allHaveStart) JobMode.at_start else JobMode.now) }
    val defaultAt = remember { LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(c.now + 10 * 60_000), TaipeiZone).withSecond(0).withNano(0) }
    var dateText by remember { mutableStateOf(defaultAt.toLocalDate().toString()) }
    var timeText by remember { mutableStateOf(defaultAt.format(DateTimeFormatter.ofPattern("HH:mm:ss"))) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    fun parseAt(): Long? = runCatching {
        val t = if (timeText.count { it == ':' } == 1) "$timeText:00" else timeText
        LocalDateTime.parse("${dateText.trim()} ${t.trim()}", DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")).atZone(TaipeiZone).toInstant().toEpochMilli()
    }.getOrNull()

    fun confirm() {
        if (busy) return
        val at = if (mode == JobMode.at_time) parseAt() ?: run { error = "時間格式不正確，請用 yyyy-MM-dd 與 HH:mm:ss（台灣時間）"; return } else null
        if (chosen.isEmpty()) { error = "請選擇帳號"; return }
        busy = true; error = ""
        c.scope.launch {
            val notes = ArrayList<String>()
            var created = 0
            for (d in draws) {
                val key = d.couponKey() ?: runCatching { CouponKeys.resolve(c.g.http, d.url).key }.getOrNull()
                if (key == null) { notes += "${d.product}：還沒解析出活動編號，請先同步或稍後再試"; continue }
                when (val r = c.g.coordinator.arm(ArmRequest(key, d.activityKey, d.product, d.startsAt, d.endsAt, chosen.toList(), mode, at))) {
                    is ArmResult.Ok -> { created += r.jobs.size; notes += r.notes }
                    is ArmResult.Rejected -> notes += "${d.product}：${r.message}"
                }
            }
            busy = false
            if (created > 0) {
                c.snack.showSnackbar("已建立 $created 個任務" + (notes.firstOrNull()?.let { "；$it" } ?: ""))
                if (!com.linedraw.app.platform.NotificationChannels.permissionGranted(c.g.app)) c.requestNotifications()
                onDone()
            } else error = notes.joinToString("\n").ifBlank { "沒有建立任何任務" }
        }
    }

    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, modifier = Modifier.testTag("armDialog"),
        title = { Text(if (draws.size == 1) draws.first().product else "抽選 ${draws.size} 個活動") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("帳號", fontWeight = FontWeight.SemiBold)
                if (accounts.isEmpty()) {
                    Banner("還沒有登入 LINE 帳號。請先到「帳號」分頁登入。", Red, "前往登入") { onDismiss(); c.goTab("account") }
                }
                accounts.forEach { a ->
                    val st = c.g.accounts.status(a, c.now)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(a.id in chosen, { chosen = if (a.id in chosen) chosen - a.id else chosen + a.id })
                        Column(Modifier.weight(1f)) { Text(a.displayName); Text(statusLabel(st), color = statusColor(st), fontSize = 12.sp) }
                    }
                    if (st == AccountStatus.needs_login && mode == JobMode.now) Banner("這個帳號授權已過期，立即抽需要先重新登入。", Red, "重新登入") { onDismiss(); c.startLogin(a.id) }
                }
                Text("時間", fontWeight = FontWeight.SemiBold)
                ModeRow("活動開始時間", "開始那一刻送出第一次請求", mode == JobMode.at_start, allHaveStart, "arm_at_start") { mode = JobMode.at_start }
                if (!allHaveStart) Muted("有活動沒有開始時間，無法選「活動開始時間」。")
                ModeRow("指定時間", "台灣時間", mode == JobMode.at_time, true, "arm_at_time") { mode = JobMode.at_time }
                if (mode == JobMode.at_time) {
                    OutlinedTextField(dateText, { dateText = it }, label = { Text("日期 yyyy-MM-dd") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("armDate"))
                    OutlinedTextField(timeText, { timeText = it }, label = { Text("時間 HH:mm:ss") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("armTime"))
                }
                ModeRow("立即抽", "按下確認就開始", mode == JobMode.now, true, "arm_now") { mode = JobMode.now }
                HorizontalDivider()
                Muted(if (settings.retryEnabled) "自動重試：開 · 每 ${settings.retryIntervalSec} 秒 · 最多嘗試 ${settings.retryMaxAttempts} 次（含第一次）" else "自動重試：關（遇到 503 只記錄失敗）", 12)
                Muted("授權只有約 1 小時且無法背景續期；定時抽選前若授權會過期，會在 ${settings.reloginLeadMin} 分鐘前通知你重新登入。", 12)
                if (error.isNotBlank()) Text(error, color = Red, fontSize = 13.sp, modifier = Modifier.testTag("armError"))
            }
        },
        confirmButton = {
            Button(onClick = { confirm() }, enabled = !busy && accounts.isNotEmpty(), modifier = Modifier.testTag("armConfirm")) {
                Text(if (busy) "處理中…" else if (mode == JobMode.now) "立即抽" else "建立排程")
            }
        },
        dismissButton = { TextButton(onClick = { if (!busy) onDismiss() }) { Text("取消") } })
}

@Composable
private fun ModeRow(title: String, sub: String, selected: Boolean, enabled: Boolean, tag: String, onSelect: () -> Unit) {
    Row(Modifier.fillMaxWidth().testTag(tag).selectable(selected, enabled, role = Role.RadioButton, onClick = onSelect), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Column { Text(title, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline); Muted(sub) }
    }
}
