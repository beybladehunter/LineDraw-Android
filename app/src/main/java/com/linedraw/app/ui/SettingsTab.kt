package com.linedraw.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.linedraw.app.BuildConfig
import com.linedraw.app.core.Settings

@Composable
fun SettingsTab(c: UiCtx, appearance: String, onAppearance: (String) -> Unit, onLegal: (LegalDocument) -> Unit) {
    val s by c.g.settings.collectAsStateWithLifecycle()
    LazyColumn(Modifier.fillMaxSize().testTag("settingsList"), contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) { Muted("設定", 13); Text("抽選與提醒設定", fontSize = 26.sp, fontWeight = FontWeight.Bold) }
        }
        item {
            CardBox {
                Text("自動重試", fontWeight = FontWeight.SemiBold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text("遇到暫時性錯誤自動重試"); Muted("HTTP 503／502／504、連線逾時或網路錯誤。401 與 400／403／404 不重試。") }
                    Switch(s.retryEnabled, { v -> c.g.updateSettings { it.copy(retryEnabled = v) } }, modifier = Modifier.testTag("retryEnabled"))
                }
                NumberField("重試間隔（秒）", s.retryIntervalSec, Settings.INTERVAL_RANGE, s.retryEnabled, "retryInterval", "上一次回應結束到下一次請求開始，1–120 秒，預設 3") { v -> c.g.updateSettings { it.copy(retryIntervalSec = v) } }
                NumberField("最多嘗試次數", s.retryMaxAttempts, Settings.ATTEMPTS_RANGE, s.retryEnabled, "retryMax", "1–999，預設 30") { v -> c.g.updateSettings { it.copy(retryMaxAttempts = v) } }
                Text(if (s.retryEnabled) "最多嘗試 ${s.retryMaxAttempts} 次（含第一次），用盡就停止並通知。" else "自動重試已關閉：遇到 503 只記錄失敗，不重試。",
                    fontWeight = FontWeight.Medium, fontSize = 14.sp, modifier = Modifier.testTag("retrySummary"))
            }
        }
        item {
            CardBox {
                Text("授權提醒", fontWeight = FontWeight.SemiBold)
                NumberField("授權即將到期提醒門檻（分鐘）", s.expiryWarnMin, Settings.WARN_RANGE, true, "warnMin", "1–50，預設 10") { v -> c.g.updateSettings { it.copy(expiryWarnMin = v) } }
                NumberField("定時抽選前提醒重新登入（分鐘）", s.reloginLeadMin, Settings.LEAD_RANGE, true, "leadMin", "1–55，預設 15") { v -> c.g.updateSettings { it.copy(reloginLeadMin = v) } }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text("系統通知"); Muted("關閉後仍會在 App 內顯示橫幅與紀錄。") }
                    Switch(s.notificationsEnabled, { v -> c.g.updateSettings { it.copy(notificationsEnabled = v) } }, modifier = Modifier.testTag("notificationsEnabled"))
                }
                TextButton(onClick = { c.g.updateSettings { Settings() } }, modifier = Modifier.testTag("resetDefaults")) { Text("還原預設值") }
            }
        }
        item { BackgroundChecklist(c) }
        item {
            CardBox {
                Text("外觀", fontWeight = FontWeight.SemiBold)
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("系統", "淺色", "深色").forEach { FilterChip(appearance == it, { onAppearance(it) }, label = { Text(it) }) }
                }
            }
        }
        item {
            CardBox {
                Text("使用說明與授權", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { onLegal(LegalDocument.GUIDE) }) { Text("使用教學") }
                    TextButton(onClick = { onLegal(LegalDocument.USAGE) }) { Text("使用須知") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { onLegal(LegalDocument.PRIVACY) }) { Text("隱私說明") }
                    TextButton(onClick = { onLegal(LegalDocument.LICENSE) }) { Text("完整授權") }
                }
                Muted("授權憑證以 Android Keystore 加密後只存在這支手機，不會上傳。運作紀錄會遮罩憑證。")
                Muted("清單來源：Funbox（https://uxux11.github.io/funbox-line/）")
                Muted("LineDraw ${BuildConfig.VERSION_NAME} · Android 12+ · 開源版同一台手機只支援 1 個 LINE 帳號")
            }
        }
    }
}

@Composable
private fun NumberField(label: String, value: Int, range: IntRange, enabled: Boolean, tag: String, hint: String, onValid: (Int) -> Unit) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    val parsed = text.toIntOrNull()
    val bad = parsed == null || parsed !in range
    OutlinedTextField(text, { t ->
        text = t.filter { it.isDigit() }.take(4)
        text.toIntOrNull()?.takeIf { it in range }?.let(onValid)
    }, label = { Text(label) }, singleLine = true, enabled = enabled, isError = bad,
        supportingText = { Text(if (bad) "請輸入 ${range.first}–${range.last} 的整數" else hint) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth().testTag(tag))
}
