package com.linedraw.app

import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import com.linedraw.app.core.*
import com.linedraw.app.platform.KeystoreKey
import com.linedraw.app.platform.WebProfiles
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 在真實裝置／模擬器上驗證：Android Keystore AES-GCM 加密儲存、每帳號獨立 WebView 資料區。 */
@RunWith(AndroidJUnit4::class)
class DeviceSecurityTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    @Test fun keystoreKeyIsNonExtractableAndEncryptsAccountFile() {
        val key = KeystoreKey.get("linedraw_test_key")
        assertNull("Keystore 金鑰不可匯出原始位元組", key.encoded)
        val box = AesGcmBox { KeystoreKey.get("linedraw_test_key") }
        val jwt = "eyJhbGciOiJub25lIn0.eyJzdWIiOiJVeCIsImV4cCI6MjAwMDAwMDAwMH0.c2ln"
        val c1 = box.encrypt(jwt); val c2 = box.encrypt(jwt)
        assertNotEquals("每次 IV 不同", c1, c2)
        assertEquals(jwt, box.decrypt(c1))
        assertFalse(c1.contains("eyJ"))
        val raw = java.util.Base64.getDecoder().decode(c1); raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 1).toByte()
        assertTrue("竄改的密文必須解密失敗", runCatching { box.decrypt(java.util.Base64.getEncoder().encodeToString(raw)) }.isFailure)

        val file = File(ctx.cacheDir, "accounts-test.json").also { it.delete() }
        val tr = TokenResult(jwt, IdTokenClaims("Ux", 2_000_000_000L, null, "測試", null))
        val mgr = AccountManager(FileAccountStore(file, box), AccountPolicy(1, "x"), ClockSync(SystemClockImpl), { Settings() })
        mgr.completeLogin(LoginTarget.New("a1", "p1"), tr)
        assertFalse("帳號檔不得有 token 明文", file.readText().contains("eyJ"))
        assertEquals(jwt, FileAccountStore(file, box).load().single().idToken)
        file.delete()
    }

    @Test fun webViewProfilesIsolateCookiesPerAccount() {
        var supported = false
        inst.runOnMainSync { WebView(ctx).destroy(); supported = WebProfiles.supported() }   // 先載入 WebView 實作
        assumeTrue("此裝置的 WebView 不支援多資料區", supported && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
        var a: String? = null; var b: String? = null; var cleaned = false
        inst.runOnMainSync {
            val store = ProfileStore.getInstance()
            val pa = store.getOrCreateProfile(WebProfiles.profileNameFor("test-account-a"))
            val pb = store.getOrCreateProfile(WebProfiles.profileNameFor("test-account-b"))
            pa.cookieManager.setCookie("https://access.line.me/", "session=ALPHA")
            a = pa.cookieManager.getCookie("https://access.line.me/")
            b = pb.cookieManager.getCookie("https://access.line.me/")
            // 這個行程剛用過資料區，Chromium 會拒絕立刻刪除（in-use）；改由 WebProfiles 記入待刪清單、下次啟動補刪。
            WebProfiles.delete(ctx, WebProfiles.profileNameFor("test-account-a"))
            WebProfiles.delete(ctx, WebProfiles.profileNameFor("test-account-b"))
            cleaned = WebProfiles.pending(ctx).containsAll(listOf(WebProfiles.profileNameFor("test-account-a"), WebProfiles.profileNameFor("test-account-b"))) ||
                !store.allProfileNames.contains(WebProfiles.profileNameFor("test-account-a"))
        }
        assertEquals("session=ALPHA", a)
        assertNull("另一個帳號的資料區看不到這個 cookie", b)
        assertTrue("刪不掉時必須記入待刪清單", cleaned)
    }
}
