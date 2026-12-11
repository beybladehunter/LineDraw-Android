package com.linedraw.app.ui

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.linedraw.app.core.LogBuffer
import com.linedraw.app.core.LogEntry
import com.linedraw.app.core.LogEvent
import com.linedraw.app.core.LogLevel
import com.linedraw.app.data.isLegacy
import com.linedraw.app.data.recordStatusLabel

@Composable
fun RecordsTab(c: UiCtx) {
    var section by rememberSaveable { mutableStateOf("log") }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(16.dp, 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Muted("紀錄", 13)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(section == "log", { section = "log" }, label = { Text("運作紀錄") }, modifier = Modifier.testTag("sectionLog"))
                FilterChip(section == "results", { section = "results" }, label = { Text("抽選結果") }, modifier = Modifier.testTag("sectionResults"))
            }
        }
        if (section == "log") LogSection(c) else ResultsSection(c)
    }
}

private fun levelColor(l: LogLevel) = when (l) { LogLevel.INFO -> Color(0xFF3B4A63); LogLevel.WARN -> Amber; LogLevel.ERROR -> Red }
private fun eventColor(e: LogEvent) = when (e) {
    LogEvent.RESULT_WON -> Green
    LogEvent.RESULT_LOST, LogEvent.RESULT_ALREADY, LogEvent.RESULT_REVIEW -> Blue
    LogEvent.GAVE_UP, LogEvent.TOKEN_EXPIRED, LogEvent.PAUSED_LOGIN, LogEvent.SKIPPED, LogEvent.LOGIN_FAIL -> Red
    LogEvent.RETRY_WAIT, LogEvent.TOKEN_EXPIRING, LogEvent.CLOCK_SKEW -> Amber
    else -> Color(0xFF3B4A63)
}

@Composable
private fun LogSection(c: UiCtx) {
    val ctx = LocalContext.current
    val entries by c.g.log.entries.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf("ALL") }
    val shown = entries.asReversed().filter { filter == "ALL" || it.level.name == filter }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("ALL" to "全部", "INFO" to "INFO", "WARN" to "WARN", "ERROR" to "ERROR").forEach { (k, v) -> FilterChip(filter == k, { filter = k }, label = { Text(v) }) }
        }
        Row(Modifier.padding(horizontal = 8.dp)) {
            TextButton(onClick = {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "LineDraw 運作紀錄")
                    .putExtra(Intent.EXTRA_TEXT, c.g.log.export(TaipeiZone))   // 匯出前已遮罩
                ctx.startActivity(Intent.createChooser(send, "匯出運作紀錄").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }, modifier = Modifier.testTag("exportLog")) { Text("匯出（已遮罩）") }
            TextButton(onClick = { c.g.log.clear() }) { Text("清除") }
            Spacer(Modifier.weight(1f)); Muted("${shown.size}/${entries.size} 筆 · 最多保留 2000 筆")
        }
        if (shown.isEmpty()) Box(Modifier.padding(16.dp)) { Muted("還沒有紀錄。登入、排程與抽選的每一步都會記在這裡（憑證與授權碼已遮罩）。", 14) }
        LazyColumn(Modifier.fillMaxSize().testTag("logList"), contentPadding = PaddingValues(12.dp, 4.dp, 12.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(shown, key = { it.seq }) { LogRow(it) }
        }
    }
}

@Composable
private fun LogRow(e: LogEntry) {
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(fmtMillis(e.tsMs), fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(e.level.name, fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = levelColor(e.level))
                Text(e.event.name, fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = eventColor(e.event))
            }
            val meta = buildList {
                e.accountName?.let { add(it) }; e.campaign?.let { add(it) }; e.httpStatus?.let { add("HTTP $it") }
                if (e.attempt != null) add("第 ${e.attempt}${e.maxAttempts?.let { m -> "/$m" } ?: ""} 次"); e.elapsedMs?.let { add("${it}ms") }
            }.joinToString(" · ")
            if (meta.isNotBlank()) Text(meta, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(e.message, fontSize = 13.sp, lineHeight = 18.sp)
        }
    }
}

@Composable
private fun ResultsSection(c: UiCtx) {
    val records by c.g.repository.dao.watchRecords().collectAsStateWithLifecycle(emptyList())
    val accounts by c.g.accounts.accounts.collectAsStateWithLifecycle()
    val keys = accounts.map { it.recordKey }.toSet()
    val mine = records.filter { it.profile in keys }
    val legacy = records.filter { it.isLegacy() }
    LazyColumn(Modifier.fillMaxSize().testTag("resultList"), contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text("我的抽選結果 · ${mine.size} 筆", fontWeight = FontWeight.SemiBold) }
        if (mine.isEmpty()) item { Muted("還沒有結果。每個帳號對每個活動只保留一筆確定結果；失敗（ERROR）的可以重新嘗試。", 13) }
        items(mine, key = { "m:" + it.profile + it.activityKey }) { r ->
            CardBox {
                Row { Column(Modifier.weight(1f)) { Text(r.product, fontWeight = FontWeight.SemiBold); Muted(fmtDateTime(r.updatedAt)) }
                    Tag(recordStatusLabel(r.status), when (r.status.uppercase()) { "WON" -> Green; "ERROR" -> Red; else -> Blue }) }
                if (r.result != "未提供") Muted("票券 ${r.result}")
                if (r.evidence.isNotBlank()) Muted(r.evidence)
            }
        }
        if (legacy.isNotEmpty()) {
            item { Spacer(Modifier.height(8.dp)); Text("舊版紀錄（唯讀）· ${legacy.size} 筆", fontWeight = FontWeight.SemiBold) }
            item { Muted("升級自 0.1.x（無障礙版）的紀錄，原樣保留。「已送出」不代表中獎。", 12) }
            items(legacy, key = { "l:" + it.profile + it.activityKey }) { r ->
                CardBox {
                    Row { Column(Modifier.weight(1f)) { Text(r.product, fontWeight = FontWeight.SemiBold); Muted("${r.store} · ${r.profile} · ${fmtDateTime(r.updatedAt)}") }
                        Tag(recordStatusLabel(r.status), Color.Gray) }
                    Muted(r.evidence)
                }
            }
        }
    }
}
