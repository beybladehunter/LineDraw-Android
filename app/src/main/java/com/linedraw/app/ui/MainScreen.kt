package com.linedraw.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.linedraw.app.LineDrawApp
import com.linedraw.app.core.AccountStatus
import com.linedraw.app.core.JobState
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private val tabs = listOf("draw" to "抽選", "schedule" to "排程", "account" to "帳號", "settings" to "設定", "records" to "紀錄")
private val tabGlyph = mapOf("draw" to "抽", "schedule" to "排", "account" to "帳", "settings" to "設", "records" to "錄")

@Composable
fun MainScreen(app: LineDrawApp, initialTab: String, startLogin: (String?) -> Unit, requestNotifications: () -> Unit) {
    val g = app.graph
    val prefs = remember { app.getSharedPreferences("preferences", 0) }
    var appearance by remember { mutableStateOf(prefs.getString("appearance", "系統") ?: "系統") }
    val dark = appearance == "深色" || (appearance == "系統" && isSystemInDarkTheme())
    val colors = if (dark) darkColorScheme(primary = Color(0xFF9ABEFF), secondaryContainer = Color(0xFF253E61), onSecondaryContainer = Color(0xFFD4E4FF),
        background = Color(0xFF101116), surface = Color(0xFF1E2330), onSurface = Color(0xFFF5F7FC), onSurfaceVariant = Color(0xFFB3BDD0))
    else lightColorScheme(primary = Blue, secondaryContainer = Color(0xFFE0EBFD), onSecondaryContainer = Blue, background = Color(0xFFF4F6FA),
        surface = Color.White, onSurface = Color(0xFF171A22), onSurfaceVariant = Color(0xFF596273))
    var tab by rememberSaveable { mutableStateOf(initialTab) }
    LaunchedEffect(initialTab) { tab = initialTab }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val now by produceState(g.sync.now(), lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { while (isActive) { value = g.sync.now(); delay(1_000) } }
    }
    val snack = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var legal by remember { mutableStateOf<LegalDocument?>(null) }
    val ctx = remember(now, startLogin) { UiCtx(g, now, snack, scope, startLogin, { tab = it }, requestNotifications) }
    val accounts by g.accounts.accounts.collectAsStateWithLifecycle()
    val jobs by g.coordinator.jobs.collectAsStateWithLifecycle()

    MaterialTheme(colorScheme = colors) {
        Scaffold(containerColor = colors.background, contentColor = colors.onSurface, snackbarHost = { SnackbarHost(snack) },
            bottomBar = {
                NavigationBar {
                    tabs.forEach { (id, label) ->
                        NavigationBarItem(selected = tab == id, onClick = { tab = id }, icon = { Text(tabGlyph.getValue(id)) },
                            label = { Text(label) }, modifier = Modifier.testTag("tab:$id"))
                    }
                }
            }) { pad ->
            Column(Modifier.padding(pad).consumeWindowInsets(pad).statusBarsPadding()) {
                // 全域橫幅（B2／B3／B4）：授權過期、即將到期、有任務在等登入
                val expired = accounts.filter { g.accounts.status(it, now) == AccountStatus.needs_login }
                val expiring = accounts.filter { g.accounts.status(it, now) == AccountStatus.expiring }
                val waiting = jobs.any { it.state == JobState.waiting_login || it.state == JobState.paused_login }
                Column(Modifier.padding(horizontal = 16.dp).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (waiting && accounts.isNotEmpty()) Banner("有排程任務在等你重新登入", Red, "重新登入") { startLogin(accounts.firstOrNull { it.id in jobs.filter { j -> j.state == JobState.waiting_login || j.state == JobState.paused_login }.map { j -> j.accountId } }?.id ?: accounts.first().id) }
                    else if (expired.isNotEmpty() && jobs.any { !it.state.terminal }) Banner("授權已過期：${expired.joinToString { it.displayName }}", Red, "重新登入") { startLogin(expired.first().id) }
                    else if (expiring.isNotEmpty()) Banner("授權即將到期：${expiring.joinToString { it.displayName }}（剩 ${countdown(g.accounts.remainingMs(expiring.first(), now) ?: 0)}）", Amber, "重新登入") { startLogin(expiring.first().id) }
                }
                Box(Modifier.weight(1f)) {
                    when (tab) {
                        "draw" -> DrawTab(ctx)
                        "schedule" -> ScheduleTab(ctx)
                        "account" -> AccountTab(ctx)
                        "settings" -> SettingsTab(ctx, appearance, { appearance = it; prefs.edit().putString("appearance", it).apply() }, { legal = it })
                        else -> RecordsTab(ctx)
                    }
                }
            }
        }
        legal?.let { LegalDocumentDialog(it) { legal = null } }
    }
}
