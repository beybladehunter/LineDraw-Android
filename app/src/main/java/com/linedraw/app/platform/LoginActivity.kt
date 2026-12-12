package com.linedraw.app.platform

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.WindowManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.linedraw.app.BuildConfig
import com.linedraw.app.LineDrawApp
import com.linedraw.app.core.*
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream

/**
 * LINE 登入頁（規格 §3.1）：App 內 WebView 載入 LINE 授權頁，使用者自己完成 QR／Email 登入與同意。
 * 本 App 只做兩件事：攔截導向 redirect_uri 的請求（阻止載入、取出 code、驗證 state），然後換 token。
 * 不注入 JavaScript、不點任何東西、不讀取或記錄使用者輸入。
 */
class LoginActivity : ComponentActivity() {
    private enum class Phase { WEB, EXCHANGING, FAILED }

    private lateinit var graph: AppGraph
    private var webView: WebView? = null
    private var tempProfile: String? = null
    private var deleteTempOnExit = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        graph = (application as LineDrawApp).graph
        // 正式版防止登入頁被截圖／出現在最近工作縮圖；debug 版保留以便驗證。
        if (!BuildConfig.DEBUG) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)

        val reloginId = intent.getStringExtra(EXTRA_ACCOUNT)
        val relogin = reloginId?.let { graph.accounts.get(it) }
        val target: LoginTarget
        val profile: String
        if (reloginId != null && relogin != null) {
            target = LoginTarget.Relogin(relogin.id); profile = relogin.profile
        } else {
            (graph.accounts.checkCanAdd() as? AddCheck.Blocked)?.let {
                android.widget.Toast.makeText(this, it.message, android.widget.Toast.LENGTH_LONG).show(); finish(); return
            }
            val id = graph.accounts.newAccountId()
            profile = WebProfiles.profileNameFor(id)
            target = LoginTarget.New(id, profile)
            tempProfile = profile
        }
        val title = relogin?.let { "重新登入：${it.displayName}" } ?: "登入 LINE"

        setContent {
            var phase by remember { mutableStateOf(Phase.WEB) }
            var error by remember { mutableStateOf("") }
            var loading by remember { mutableStateOf(true) }
            var attempt by remember { mutableIntStateOf(0) }
            val scope = rememberCoroutineScope()
            BackHandler { cancel() }
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF075DD8))) {
                Column(Modifier.fillMaxSize().background(Color.White).safeDrawingPadding().testTag("loginScreen")) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(title, style = MaterialTheme.typography.titleMedium)
                            Text("登入在 LINE 自己的網頁完成；LineDraw 不會讀取或記錄你輸入的帳號密碼。", style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF596273))
                        }
                        TextButton(onClick = { cancel() }, modifier = Modifier.testTag("loginCancel")) { Text("取消") }
                    }
                    if (loading && phase == Phase.WEB) LinearProgressIndicator(Modifier.fillMaxWidth())
                    when (phase) {
                        Phase.WEB -> key(attempt) {
                            AndroidView(modifier = Modifier.fillMaxSize().testTag("loginWebView"), factory = { ctx ->
                                val session = Pkce.create().also { graph.loginSessions.current = it }
                                WebView(ctx).also { wv ->
                                    webView = wv
                                    val isolated = WebProfiles.apply(wv, profile)
                                    if (!isolated && target is LoginTarget.New) WebProfiles.clearSharedData()
                                    wv.settings.apply {
                                        javaScriptEnabled = true; domStorageEnabled = true
                                        allowFileAccess = false; allowContentAccess = false
                                        setSupportMultipleWindows(false); cacheMode = WebSettings.LOAD_DEFAULT
                                        @Suppress("DEPRECATION") saveFormData = false
                                    }
                                    WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
                                    wv.webViewClient = client(session, target, scope,
                                        onLoading = { loading = it },
                                        onCode = { phase = Phase.EXCHANGING },
                                        onFail = { msg -> error = msg; phase = Phase.FAILED },
                                        onWebError = { msg -> error = msg })
                                    wv.loadUrl(graph.auth.authorizeUrl(session))
                                }
                            }, onRelease = { it.destroy(); if (webView === it) webView = null })
                        }
                        Phase.EXCHANGING -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                CircularProgressIndicator(); Text("正在完成登入…")
                            }
                        }
                        Phase.FAILED -> Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("登入沒有完成", style = MaterialTheme.typography.titleLarge)
                            Text(error, Modifier.testTag("loginError"))
                            Button(onClick = { error = ""; phase = Phase.WEB; attempt++ }, modifier = Modifier.testTag("loginRetry")) { Text("重新登入") }
                            OutlinedButton(onClick = { cancel() }) { Text("關閉") }
                        }
                    }
                    if (phase == Phase.WEB && error.isNotBlank()) Text(error, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }

    private fun client(
        session: PkceSession, target: LoginTarget, scope: kotlinx.coroutines.CoroutineScope,
        onLoading: (Boolean) -> Unit, onCode: () -> Unit, onFail: (String) -> Unit, onWebError: (String) -> Unit
    ): WebViewClient {
        var handled = false
        fun intercept(url: String): Boolean {
            if (!graph.auth.isRedirect(url)) return false
            if (handled) return true
            when (val r = graph.auth.parseRedirect(url, session)) {
                is RedirectResult.Code -> {
                    handled = true
                    runOnUiThread { onCode() }
                    scope.launch { finishLogin(r.code, session, target, onFail) }
                }
                is RedirectResult.Error -> { handled = true; runOnUiThread { onFail("LINE 回應：${r.error}${r.description?.let { d -> "（$d）" } ?: ""}") }
                    graph.log.warn(LogEvent.LOGIN_FAIL, "授權被拒絕：${r.error}") }
                RedirectResult.StateMismatch -> { handled = true; runOnUiThread { onFail("授權回應的 state 不符，已中止（請重新登入）") }
                    graph.log.warn(LogEvent.LOGIN_FAIL, "state 不符，已中止") }
                RedirectResult.NotRedirect -> return false
            }
            return true
        }
        return object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (intercept(url)) return true
                // 只在 App 內開 https 頁面；line://、intent:、market: 等外部協定一律不處理。
                return request.url.scheme != "https"
            }
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (request.isForMainFrame && intercept(request.url.toString()))
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                return null
            }
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) { onLoading(true) }
            override fun onPageFinished(view: WebView, url: String) { onLoading(false) }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) onWebError("網頁載入失敗：${error.description}（請檢查網路）")
            }
        }
    }

    private suspend fun finishLogin(code: String, session: PkceSession, target: LoginTarget, onFail: (String) -> Unit) {
        try {
            val token = graph.auth.exchange(code, session)
            graph.loginSessions.current = null
            when (val out = graph.accounts.completeLogin(target, token)) {
                is LoginOutcome.Added -> { setResult(RESULT_OK); tempProfile = null; finish() }
                is LoginOutcome.Updated -> {
                    graph.coordinator.onLoginCompleted(out.account.id)
                    if (out.duplicateOfNew) deleteTempOnExit = true
                    setResult(RESULT_OK); finish()
                }
                is LoginOutcome.WrongAccount -> { deleteTempOnExit = false; runOnUiThread { onFail(out.message) } }
                is LoginOutcome.LimitReached -> { deleteTempOnExit = true; runOnUiThread { onFail(out.message) } }
            }
        } catch (e: LoginException) {
            graph.log.warn(LogEvent.LOGIN_FAIL, "登入失敗：${e.message}")
            runOnUiThread { onFail(e.message ?: "登入失敗") }
        } catch (e: Exception) {
            graph.log.warn(LogEvent.LOGIN_FAIL, "登入失敗：${e.javaClass.simpleName}")
            runOnUiThread { onFail("登入失敗：${e.message ?: e.javaClass.simpleName}") }
        }
    }

    private fun cancel() { graph.loginSessions.current = null; setResult(RESULT_CANCELED); finish() }

    override fun onDestroy() {
        webView?.destroy(); webView = null
        graph.loginSessions.current = null
        // 沒有真的新增帳號（取消／重複／超過上限）就把預先建立的資料區刪掉。
        tempProfile?.let { p -> if (isFinishing) WebProfiles.delete(applicationContext, p) }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ACCOUNT = "account"
        fun intent(ctx: Context, accountId: String? = null) = Intent(ctx, LoginActivity::class.java).apply { accountId?.let { putExtra(EXTRA_ACCOUNT, it) } }
    }
}
