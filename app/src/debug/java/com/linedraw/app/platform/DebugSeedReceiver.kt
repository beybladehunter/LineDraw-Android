package com.linedraw.app.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import com.linedraw.app.LineDrawApp
import com.linedraw.app.core.LoginOutcome
import com.linedraw.app.core.LoginTarget
import com.linedraw.app.core.Jwt
import com.linedraw.app.core.TokenResult

/**
 * 只存在於 debug 建置，供模擬器驗證用（出貨版沒有此元件）：
 *   植入測試帳號：am broadcast -n com.linedraw.standalone/com.linedraw.app.platform.DebugSeedReceiver --es action seed --es sub Utest --es name 測試帳號 --el life 3600
 *   指向假伺服器：… --es action endpoint --es base http://10.0.2.2:8765   （改完需重啟 App）
 * 植入的是不簽章的假 JWT，只能對本機假伺服器有效，對真實 LINE 一律 401。
 */
class DebugSeedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val g = (context.applicationContext as LineDrawApp).graph
        when (intent.getStringExtra("action")) {
            "seed" -> {
                val sub = intent.getStringExtra("sub") ?: "Udebug"
                val name = intent.getStringExtra("name") ?: "測試帳號"
                val life = intent.getLongExtra("life", 3600)
                val exp = g.sync.now() / 1000 + life
                fun b64(s: String) = Base64.encodeToString(s.toByteArray(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
                val jwt = b64("{\"alg\":\"none\"}") + "." + b64("{\"sub\":\"$sub\",\"exp\":$exp,\"iat\":${exp - 3600},\"name\":\"$name\"}") + ".c2ln"
                val tr = TokenResult(jwt, Jwt.parse(jwt))
                val existing = g.accounts.bySub(sub)
                val out = if (existing != null) g.accounts.completeLogin(LoginTarget.Relogin(existing.id), tr)
                          else g.accounts.completeLogin(LoginTarget.New(g.accounts.newAccountId(), "debug-profile"), tr)
                if (out is LoginOutcome.Updated) g.coordinator.onLoginCompleted(out.account.id)
                android.util.Log.i("LineDrawDebug", "seed -> ${out.javaClass.simpleName}")
            }
            "endpoint" -> context.getSharedPreferences("debug-endpoints", Context.MODE_PRIVATE).edit()
                .apply { val b = intent.getStringExtra("base"); if (b.isNullOrBlank()) remove("base") else putString("base", b) }.apply()
            "profiles" -> android.util.Log.i("LineDrawDebug", "profiles=${WebProfiles.allNames()} pending=${WebProfiles.pending(context)} supported=${WebProfiles.supported()}")
            "clear_accounts" -> g.accounts.accounts.value.forEach { g.accounts.remove(it.id) }
        }
    }
}
