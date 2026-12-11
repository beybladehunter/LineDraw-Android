package com.linedraw.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.linedraw.app.core.*

@Composable
fun ScheduleTab(c: UiCtx) {
    val jobs by c.g.coordinator.jobs.collectAsStateWithLifecycle()
    val accounts by c.g.accounts.accounts.collectAsStateWithLifecycle()
    val settings by c.g.settings.collectAsStateWithLifecycle()
    val sorted = jobs.sortedWith(compareBy<Job>({ it.state.terminal }, { if (it.state.terminal) -it.updatedAtMs else it.fireAtMs }))
    val needLogin = jobs.filter { it.state == JobState.waiting_login || it.state == JobState.paused_login }
    LazyColumn(Modifier.fillMaxSize().testTag("scheduleList"), contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Muted("排程", 13)
                Text("${jobs.count { !it.state.terminal }} 個進行中", fontSize = 26.sp, fontWeight = FontWeight.Bold)
            }
        }
        items(needLogin.map { it.accountId }.distinct()) { accountId ->
            val a = accounts.firstOrNull { it.id == accountId }
            if (a != null) Banner("請重新登入「${a.displayName}」：有任務正在等授權" + if (needLogin.any { it.state == JobState.paused_login && it.accountId == accountId }) "；登入後會自動接續抽選。" else "。",
                Red, "重新登入") { c.startLogin(a.id) }
        }
        item {
            CardBox {
                Text("抽選設定", fontWeight = FontWeight.SemiBold)
                Muted(if (settings.retryEnabled) "自動重試：開 · 每 ${settings.retryIntervalSec} 秒 · 最多嘗試 ${settings.retryMaxAttempts} 次（含第一次）" else "自動重試：關", 13)
                TextButton(onClick = { c.goTab("settings") }) { Text("到設定修改") }
            }
        }
        if (sorted.isEmpty()) item {
            CardBox { Text("沒有排程", fontSize = 20.sp, fontWeight = FontWeight.Bold); Muted("到「抽選」分頁選擇活動，按「抽選／排程」。", 14) }
        }
        items(sorted, key = { it.id }) { j -> JobCard(c, j, accounts.firstOrNull { it.id == j.accountId }) }
        if (jobs.any { it.state.terminal }) item { TextButton(onClick = { c.g.coordinator.clearFinished() }, modifier = Modifier.testTag("clearFinished")) { Text("清除已結束的任務") } }
    }
}

@Composable
private fun JobCard(c: UiCtx, j: Job, a: Account?) {
    CardBox(Modifier.testTag("job:${j.id}")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text(j.title, fontWeight = FontWeight.SemiBold); Muted("${a?.displayName ?: "（帳號已移除）"} · ${modeLabel(j)}") }
            Tag(jobStateLabel(j.state), jobStateColor(j.state))
        }
        val timing = when (j.state) {
            JobState.waiting, JobState.waiting_login, JobState.preflight -> "距離開火 ${countdown(j.fireAtMs - c.now)}（${fmtFull(j.fireAtMs)}）"
            JobState.retry_wait -> j.nextRetryAtMs?.let { "下次重試 ${countdown(it - c.now)}" } ?: "重試等待"
            else -> null
        }
        if (timing != null) Text(timing, fontFamily = FontFamily.Monospace, fontSize = 14.sp)
        if (j.attempt > 0 || j.state == JobState.drawing || j.state == JobState.retry_wait)
            Text("嘗試 ${j.attempt}/${j.maxAttempts}", fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        j.result?.let { Text("結果：${com.linedraw.app.data.recordStatusLabel(it)}", fontWeight = FontWeight.Bold, color = if (it == "WON") Green else MaterialTheme.colorScheme.onSurface) }
        j.message?.let { Text(it, fontSize = 13.sp, color = if (j.state.terminal && j.state != JobState.done) Red else MaterialTheme.colorScheme.onSurfaceVariant) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (j.state in setOf(JobState.waiting_login, JobState.paused_login, JobState.skipped_needs_login) && a != null)
                Button(onClick = { c.startLogin(a.id) }) { Text("重新登入") }
            if (!j.state.terminal) OutlinedButton(onClick = { c.g.coordinator.cancel(j.id) }, modifier = Modifier.testTag("cancel:${j.id}")) { Text("取消") }
        }
    }
}

private fun modeLabel(j: Job) = when (j.mode) { JobMode.at_start -> "活動開始時"; JobMode.at_time -> "指定時間 ${fmtDateTime(j.fireAtMs)}"; JobMode.now -> "立即抽" }
