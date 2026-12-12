package com.linedraw.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.linedraw.app.core.*
import com.linedraw.app.data.*
import kotlinx.coroutines.launch

@Composable
fun DrawTab(c: UiCtx) {
    val repo = c.g.repository
    val draws by repo.dao.watchDraws().collectAsStateWithLifecycle(emptyList())
    val records by repo.dao.watchRecords().collectAsStateWithLifecycle(emptyList())
    val metas by repo.dao.watchMetadata().collectAsStateWithLifecycle(emptyList())
    val accounts by c.g.accounts.accounts.collectAsStateWithLifecycle()
    val jobs by c.g.coordinator.jobs.collectAsStateWithLifecycle()
    val meta = metas.associate { it.key to it.value }
    val active = accounts.firstOrNull()
    val recordMap = records.filter { active != null && it.profile == active.recordKey }.associateBy { it.activityKey }
    val legacyKeys = records.filter { it.isLegacy() }.map { it.activityKey }.toSet()
    val currentDraws = draws.filter { !it.demo }

    var query by rememberSaveable { mutableStateOf("") }
    var statuses by rememberSaveable { mutableStateOf(listOf<String>()) }
    var cities by rememberSaveable { mutableStateOf(listOf<String>()) }
    var products by rememberSaveable { mutableStateOf(listOf<String>()) }
    var selected by rememberSaveable { mutableStateOf(listOf<String>()) }
    var showProducts by rememberSaveable { mutableStateOf(false) }
    var manualText by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var manualBusy by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<Draw?>(null) }
    var arm by remember { mutableStateOf<List<Draw>?>(null) }
    val manual = remember(repo) { ManualCatalog(repo.dao) }
    var manualReport by remember { mutableStateOf<ManualAddReport?>(null) }

    val filter = CatalogFilter(cities.toSet(), statuses.map(DrawStatus::valueOf).toSet(), query, products.toSet())
    val hasResult: (Draw) -> Boolean = { d -> recordMap[d.activityKey]?.let { !it.status.equals("ERROR", true) } == true }
    /** 可以勾選：沒封存、沒截止、還沒有結果、也沒有進行中的任務。「全選」選的就是所有符合這個條件的活動，沒有數量上限。 */
    fun pickable(d: Draw): Boolean = Selection.pickable(d, c.now, hasResult(d), jobs.any { !it.state.terminal && it.recordKey == d.activityKey })
    val filtered = currentDraws.filter { filter.matches(it, hasResult(it), c.now) }
    val lastSync = meta["lastSync"]?.toLongOrNull()
    val syncError = meta["syncError"].orEmpty()
    val syncCount = meta["syncCount"]
    val syncSummary = meta["syncSummary"]

    fun doSync() {
        if (busy) return
        busy = true
        c.scope.launch {
            try { c.snack.showSnackbar("同步完成：" + repo.sync()) }
            catch (e: Exception) { c.snack.showSnackbar(e.message ?: "同步失敗，保留上次清單") }
            finally { busy = false }
        }
    }

    // 貼上的連結只「歸檔」進下方的抽選清單，不會自動抽；一次可以貼很多個，準備好再勾選、走正常抽選流程。
    fun addManual() {
        val tokens = ManualLinks.split(manualText)
        if (tokens.isEmpty() || manualBusy) return
        manualBusy = true
        c.scope.launch {
            val message = try {
                val report = manual.addAll(tokens) { CouponKeys.resolve(c.g.http, it) }
                manualReport = report
                // 解析失敗的留在輸入框，方便修正後再試一次
                manualText = report.failed.joinToString("\n") { it.input }
                report.summary()
            } catch (e: Exception) { e.message ?: "新增失敗" }
            finally { manualBusy = false }
            c.snack.currentSnackbarData?.dismiss()
            c.snack.showSnackbar(message)
        }
    }

    // 內建的測試活動：第一次啟動（或升級後第一次）加入，使用者刪掉就不再加回來。
    LaunchedEffect(Unit) { manual.seedTestCampaigns() }
    // 手動／測試活動一開始只有編號；有可用授權時回填真正的標題（只查詢，不抽選）。
    val titlesPending = currentDraws.count { it.rowKey.startsWith(MANUAL_PREFIX) &&
        (it.product.startsWith("活動 ") || (TestCampaigns.isTest(it) && !it.product.contains('・'))) }
    val usableToken = active?.let { c.g.accounts.usableToken(it) }
    LaunchedEffect(titlesPending, usableToken != null) {
        if (titlesPending > 0 && usableToken != null) manual.fillTitles { key ->
            val r = c.g.api.status(key, usableToken)
            if (r.status == 200) r.json?.let(CouponStatus::from)?.title else null
        }
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().testTag("drawList"), contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 96.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Muted("抽選總覽", 13)
                    Text("${currentDraws.count { !it.archived }} 筆活動", fontSize = 26.sp, fontWeight = FontWeight.Bold)
                }
            }
            item {
                CardBox {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Funbox 原站", fontWeight = FontWeight.SemiBold)
                            Muted("更新 ${fmtDateTime(lastSync)}" + (syncCount?.let { " · 同步 $it 筆" } ?: ""))
                        }
                        Button(onClick = { doSync() }, enabled = !busy, modifier = Modifier.testTag("syncButton")) { Text(if (busy) "同步中…" else "同步") }
                    }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (!syncSummary.isNullOrBlank() && syncError.isBlank()) Text("上次結果：$syncSummary", fontSize = 12.sp, color = Green, modifier = Modifier.testTag("syncSummary"))
                    if (syncError.isNotBlank()) Text("同步失敗：$syncError（已保留上次清單）", fontSize = 12.sp, color = Red, modifier = Modifier.testTag("syncError"))
                }
            }
            item {
                CardBox {
                    Text("手動新增活動", fontWeight = FontWeight.SemiBold)
                    Muted("貼上 lin.ee 短網址、liff.line.me 連結或 20–40 位活動編號，可以一次貼很多個（每行一個，或用空白隔開）。" +
                        "加入後只會放進下方的抽選清單，不會立刻抽選；準備好再勾選、按「抽選／排程」。手動新增的活動沒有起訖時間，只能「立即抽」或「指定時間」。")
                    OutlinedTextField(manualText, { manualText = it }, minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth().testTag("manualInput"),
                        placeholder = { Text("https://lin.ee/…\nhttps://lin.ee/…") }, shape = RoundedCornerShape(16.dp))
                    val pasted = ManualLinks.split(manualText).size
                    Button(onClick = { addManual() }, enabled = pasted > 0 && !manualBusy, modifier = Modifier.testTag("manualAdd")) {
                        Text(if (manualBusy) "解析中…" else if (pasted > 1) "加入清單（$pasted 個）" else "加入清單")
                    }
                    manualReport?.let { r ->
                        Text(r.summary(), fontSize = 12.sp, color = if (r.failed.isEmpty()) Green else Amber, modifier = Modifier.testTag("manualReport"))
                        r.failed.forEach { Text("${it.input.take(48)}：${it.reason}", fontSize = 12.sp, color = Red) }
                    }
                }
            }
            item {
                OutlinedTextField(query, { query = it; selected = emptyList() }, singleLine = true, placeholder = { Text("搜尋商品或店家") },
                    modifier = Modifier.fillMaxWidth().testTag("search"), shape = RoundedCornerShape(20.dp))
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Muted("活動狀態 · 可多選")
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(statuses.isEmpty(), { statuses = emptyList(); selected = emptyList() }, label = { Text("全部") })
                        DrawStatus.entries.forEach { st ->
                            FilterChip(st.name in statuses, { statuses = if (st.name in statuses) statuses - st.name else statuses + st.name; selected = emptyList() }, label = { Text(st.label) })
                        }
                    }
                    val allCities = currentDraws.map { it.city }.distinct().sorted()
                    if (allCities.size > 1) {
                        Muted("地區 · 可多選")
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(cities.isEmpty(), { cities = emptyList(); selected = emptyList() }, label = { Text("全部") })
                            allCities.forEach { city ->
                                FilterChip(city in cities, { cities = if (city in cities) cities - city else cities + city; selected = emptyList() }, label = { Text(city) })
                            }
                        }
                    }
                    TextButton(onClick = { showProducts = true }, modifier = Modifier.testTag("productFilter")) {
                        Text(if (products.isEmpty()) "商品：全部" else "商品：已選 ${products.size} 項")
                    }
                }
            }
            val pickableRows = filtered.filter(::pickable)
            item {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("抽選清單 · ${filtered.size}", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        val allPicked = pickableRows.isNotEmpty() && pickableRows.all { it.rowKey in selected }
                        TextButton(onClick = { selected = if (allPicked) emptyList() else pickableRows.map { it.rowKey } }, enabled = pickableRows.isNotEmpty(),
                            modifier = Modifier.testTag("selectAll")) { Text(if (allPicked) "取消全選" else "全選可抽（${pickableRows.size}）") }
                    }
                    if (filtered.size > pickableRows.size) Muted("另有 ${filtered.size - pickableRows.size} 筆不能選取（已截止、已有結果或排程中）", 12)
                }
            }
            if (currentDraws.isEmpty()) item {
                CardBox { Text("還沒有清單", fontSize = 20.sp, fontWeight = FontWeight.Bold); Muted("按上方「同步」載入 Funbox 的抽選活動，或手動貼上連結。", 14) }
            } else if (filtered.isEmpty()) item { Muted("沒有符合條件的活動", 14) }
            val grouped = filtered.groupBy { it.store }
            grouped.forEach { (store, rows) ->
                item("store:$store") { Column { Text(store, fontWeight = FontWeight.Bold, fontSize = 17.sp); Muted(rows.first().city) } }
                items(rows, key = { it.rowKey }) { d ->
                    val rec = recordMap[d.activityKey]
                    val activeJob = jobs.filter { !it.state.terminal && it.recordKey == d.activityKey }.maxByOrNull { it.updatedAtMs }
                    val canPick = pickable(d)
                    DrawCard(d, rec, d.activityKey in legacyKeys, activeJob?.state, d.rowKey in selected, canPick, c.now,
                        onToggle = { selected = if (d.rowKey in selected) selected - d.rowKey else selected + d.rowKey },
                        onDetail = { detail = d })
                }
            }
        }
        if (selected.isNotEmpty()) {
            Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(12.dp), shape = RoundedCornerShape(22.dp), tonalElevation = 6.dp, shadowElevation = 6.dp) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    // 窄螢幕或大字體時，說明文字不可以被按鈕擠成好幾行把整條列撐高：一律單行、放不下就省略。
                    Column(Modifier.weight(1f)) {
                        Text("已選 ${selected.size} 筆", fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("同一帳號依序抽選", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = { selected = emptyList() }) { Text("清除", maxLines = 1, softWrap = false) }
                    Button(onClick = { arm = currentDraws.filter { it.rowKey in selected } }, modifier = Modifier.testTag("armSelected")) { Text("抽選／排程", maxLines = 1, softWrap = false) }
                }
            }
        }
    }

    if (showProducts) {
        val options = ProductCatalog.options(currentDraws, filtered, products.toSet())
        ProductFilterDialog(options, products.toSet(), { products = it.sorted(); selected = emptyList() }, { showProducts = false })
    }
    detail?.let { d ->
        DetailDialog(d, recordMap[d.activityKey], d.activityKey in legacyKeys, c.now, onDismiss = { detail = null },
            onArm = { detail = null; arm = listOf(d) },
            onRemove = if (d.rowKey.startsWith("manual:")) ({ detail = null; c.scope.launch { repo.removeManual(d.rowKey) } }) else null)
    }
    arm?.let { list ->
        ArmDialog(c, list, onDismiss = { arm = null }, onDone = { arm = null; selected = emptyList(); c.goTab("schedule") })
    }
}

@Composable
private fun DrawCard(d: Draw, record: Record?, legacy: Boolean, jobState: JobState?, selected: Boolean, canPick: Boolean, now: Long,
                     onToggle: () -> Unit, onDetail: () -> Unit) {
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth().testTag("draw:${d.sourceId}").clickable(onClick = onDetail)) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(selected, { onToggle() }, enabled = canPick)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(d.product, fontWeight = FontWeight.SemiBold)
                Muted(if (d.startsAt != null) "${fmtDateTime(d.startsAt)} 開始" + (d.endsAt?.let { " · ${fmtDateTime(it)} 截止" } ?: "") else d.timeLabel)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Tag(d.eligibility(now).label, when (d.eligibility(now)) { Eligibility.READY -> Green; Eligibility.NOT_STARTED -> Blue; else -> Color.Gray })
                    if (TestCampaigns.isTest(d)) Tag("測試", Blue)
                    if (jobState != null) Tag(jobStateLabel(jobState), jobStateColor(jobState))
                    if (record != null) Tag(recordStatusLabel(record.status), if (record.status.equals("WON", true)) Green else if (record.status.equals("ERROR", true)) Red else Blue)
                    else if (legacy) Tag("舊版有紀錄", Color.Gray)
                }
            }
        }
    }
}

@Composable
private fun DetailDialog(d: Draw, record: Record?, legacy: Boolean, now: Long, onDismiss: () -> Unit, onArm: () -> Unit, onRemove: (() -> Unit)?) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(d.product) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${d.store} · ${d.city}")
                Muted(d.timeLabel, 13)
                Muted("狀態：${d.eligibility(now).label}", 13)
                if (d.endsAt == null) Muted("來源沒有提供明確截止時間；仍可手動「立即抽」或指定時間。", 12)
                record?.let { Muted("我的結果：${recordStatusLabel(it.status)}（${fmtDateTime(it.updatedAt)}）", 13) }
                if (record == null && legacy) Muted("舊版（無障礙版）曾處理過這個活動；實際狀態以抽選時查詢 LINE 的結果為準。", 12)
                Muted(d.url, 11)
            }
        },
        confirmButton = { Button(onClick = onArm, modifier = Modifier.testTag("detailArm")) { Text("抽選／排程…") } },
        dismissButton = { Row { onRemove?.let { TextButton(onClick = it) { Text("移除") } }; TextButton(onClick = onDismiss) { Text("關閉") } } })
}
