package com.linedraw.app.platform

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * 每個帳號獨立的 WebView 資料區（cookie／storage 隔離）。
 * - 優先用 androidx.webkit 的多 Profile（需要 WebView 支援 MULTI_PROFILE）。
 * - 不支援時退回共用資料區：新增帳號前清空 cookie／storage，避免把上一個帳號的登入狀態帶進來。
 *   （此時沒有隔離保證；開源版只有 1 個帳號，影響很小。）
 */
object WebProfiles {
    fun supported(): Boolean = runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)

    fun profileNameFor(accountId: String) = "acct-" + accountId.replace(Regex("[^A-Za-z0-9_-]"), "")

    /** 必須在 WebView 載入任何內容之前呼叫。回傳是否真的套用了獨立資料區。 */
    fun apply(webView: WebView, profile: String): Boolean {
        if (!supported()) return false
        return runCatching {
            ProfileStore.getInstance().getOrCreateProfile(profile)
            WebViewCompat.setProfile(webView, profile)
            true
        }.getOrDefault(false)
    }

    private const val PREFS = "webprofiles"
    private const val KEY_PENDING = "pendingDelete"

    /**
     * 刪除資料區。WebView 還在使用（或這個行程剛用過）時 Chromium 會拒絕刪除（"Cannot delete in-use profile"，
     * 實機測過），所以失敗就記在待刪清單，下次啟動行程時（還沒有任何 WebView 使用它）由 [purgePending] 補刪，
     * 確保移除帳號後登入資料（cookie／storage）最終會被清掉。
     */
    fun delete(ctx: Context, profile: String) {
        if (!supported()) return
        val ok = runCatching { ProfileStore.getInstance().deleteProfile(profile) }.getOrDefault(false)
        if (!ok || exists(profile)) addPending(ctx, profile)
    }

    fun purgePending(ctx: Context) {
        if (!supported()) return
        val pending = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_PENDING, emptySet()).orEmpty()
        for (p in pending) {
            val gone = runCatching { ProfileStore.getInstance().deleteProfile(p) }.getOrDefault(false) || !exists(p)
            if (gone) removePending(ctx, p)
        }
    }

    fun pending(ctx: Context): Set<String> = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_PENDING, emptySet()).orEmpty()
    private fun addPending(ctx: Context, p: String) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(KEY_PENDING, pending(ctx) + p).apply()
    private fun removePending(ctx: Context, p: String) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(KEY_PENDING, pending(ctx) - p).apply()

    fun allNames(): List<String> = if (!supported()) emptyList() else runCatching { ProfileStore.getInstance().allProfileNames }.getOrDefault(emptyList())

    fun clearSharedData() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
    }

    fun exists(profile: String): Boolean = supported() && runCatching { ProfileStore.getInstance().allProfileNames.contains(profile) }.getOrDefault(false)
}
