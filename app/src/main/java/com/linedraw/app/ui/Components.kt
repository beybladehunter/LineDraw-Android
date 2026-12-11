package com.linedraw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linedraw.app.core.AccountStatus
import com.linedraw.app.core.JobState
import com.linedraw.app.platform.AppGraph
import kotlinx.coroutines.CoroutineScope
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

val Blue = Color(0xFF075DD8)
val Green = Color(0xFF1E8E4E)
val Amber = Color(0xFFB26A00)
val Red = Color(0xFFC62828)
val TaipeiZone: ZoneId = ZoneId.of("Asia/Taipei")

/** 各分頁共用的環境：核心層圖、校正後的現在、導覽與登入動作。 */
class UiCtx(
    val g: AppGraph,
    val now: Long,
    val snack: SnackbarHostState,
    val scope: CoroutineScope,
    val startLogin: (accountId: String?) -> Unit,
    val goTab: (String) -> Unit,
    val requestNotifications: () -> Unit
)

fun fmtDateTime(ms: Long?): String = ms?.let { DateTimeFormatter.ofPattern("MM/dd HH:mm").withZone(TaipeiZone).format(Instant.ofEpochMilli(it)) } ?: "—"
fun fmtFull(ms: Long?): String = ms?.let { DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss").withZone(TaipeiZone).format(Instant.ofEpochMilli(it)) } ?: "—"
fun fmtMillis(ms: Long): String = DateTimeFormatter.ofPattern("MM/dd HH:mm:ss.SSS").withZone(TaipeiZone).format(Instant.ofEpochMilli(ms))

/** 倒數：未滿 1 小時顯示 mm:ss，否則 h:mm:ss；已過期顯示 00:00。 */
fun countdown(ms: Long): String {
    val s = maxOf(0L, ms) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}

fun statusColor(s: AccountStatus) = when (s) { AccountStatus.active -> Green; AccountStatus.expiring -> Amber; AccountStatus.needs_login -> Red }
fun statusLabel(s: AccountStatus) = when (s) { AccountStatus.active -> "授權正常"; AccountStatus.expiring -> "即將到期"; AccountStatus.needs_login -> "需要重新登入" }

fun jobStateLabel(s: JobState) = when (s) {
    JobState.waiting -> "等待中"
    JobState.waiting_login -> "等待重新登入"
    JobState.preflight -> "預檢完成，等待開火"
    JobState.drawing -> "抽選中"
    JobState.retry_wait -> "重試等待"
    JobState.paused_login -> "已暫停：需要重新登入"
    JobState.done -> "已完成"
    JobState.gave_up -> "已放棄"
    JobState.skipped_needs_login -> "已跳過：沒有有效授權"
    JobState.cancelled -> "已取消"
}

fun jobStateColor(s: JobState) = when (s) {
    JobState.done -> Green
    JobState.gave_up, JobState.skipped_needs_login, JobState.paused_login, JobState.waiting_login -> Red
    JobState.retry_wait -> Amber
    JobState.cancelled -> Color(0xFF6B7280)
    else -> Blue
}

@Composable fun CardBox(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface, modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable fun Tag(text: String, color: Color = MaterialTheme.colorScheme.primary) {
    Text(text, Modifier.clip(CircleShape).background(color.copy(alpha = .12f)).padding(horizontal = 10.dp, vertical = 5.dp),
        color = color, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
}

@Composable fun Muted(text: String, size: Int = 12) =
    Text(text, fontSize = size.sp, lineHeight = (size + 6).sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable fun Banner(text: String, color: Color, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
    Surface(shape = RoundedCornerShape(16.dp), color = color.copy(alpha = .12f), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f), color = color, fontSize = 13.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium)
            if (actionLabel != null && onAction != null) TextButton(onClick = onAction) { Text(actionLabel, color = color, fontWeight = FontWeight.Bold) }
        }
    }
}
