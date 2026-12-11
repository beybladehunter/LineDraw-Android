package com.linedraw.app

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.linedraw.app.platform.EXTRA_RELOGIN_ACCOUNT
import com.linedraw.app.platform.EXTRA_TAB
import com.linedraw.app.platform.LoginActivity
import com.linedraw.app.ui.MainScreen
import com.linedraw.app.ui.UsageDeclarationScreen

class MainActivity : ComponentActivity() {
    private var tab by mutableStateOf("draw")
    private var pendingRelogin by mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent); consume(intent)
    }

    private fun consume(intent: Intent?) {
        intent?.getStringExtra(EXTRA_TAB)?.let { tab = it }
        pendingRelogin = intent?.getStringExtra(EXTRA_RELOGIN_ACCOUNT)
        intent?.removeExtra(EXTRA_TAB); intent?.removeExtra(EXTRA_RELOGIN_ACCOUNT)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as LineDrawApp
        consume(intent)
        setContent {
            val accepted by app.usageConsent.accepted.collectAsStateWithLifecycle()
            var consentError by remember { mutableStateOf("") }
            val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
            val loginLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
            val requestNotifications = remember { { if (Build.VERSION.SDK_INT >= 33) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) } }
            val startLogin: (String?) -> Unit = remember { { id -> loginLauncher.launch(LoginActivity.intent(this@MainActivity, id)) } }
            if (accepted) {
                LaunchedEffect(Unit) {
                    val prefs = getSharedPreferences("preferences", 0)
                    if (!prefs.getBoolean("notifAsked", false)) { prefs.edit().putBoolean("notifAsked", true).apply(); requestNotifications() }
                }
                LaunchedEffect(pendingRelogin) { pendingRelogin?.let { startLogin(it); pendingRelogin = null } }
                MainScreen(app, tab, startLogin, requestNotifications)
            } else {
                val prefs = remember { app.getSharedPreferences("preferences", 0) }
                val appearance = prefs.getString("appearance", "系統")
                UsageDeclarationScreen(dark = appearance == "深色" || (appearance == "系統" && isSystemInDarkTheme()),
                    opaque = prefs.getBoolean("opaque", false), error = consentError,
                    onAccept = { if (!app.usageConsent.accept()) consentError = "無法儲存同意紀錄，請重試。" },
                    onDecline = { app.usageConsent.decline(); finishAndRemoveTask() })
            }
        }
    }
}
