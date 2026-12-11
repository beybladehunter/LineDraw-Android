package com.linedraw.app.platform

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

    fun delete(profile: String) {
        if (!supported()) return
        runCatching { ProfileStore.getInstance().deleteProfile(profile) }
    }

    fun clearSharedData() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
    }

    fun exists(profile: String): Boolean = supported() && runCatching { ProfileStore.getInstance().allProfileNames.contains(profile) }.getOrDefault(false)
}
