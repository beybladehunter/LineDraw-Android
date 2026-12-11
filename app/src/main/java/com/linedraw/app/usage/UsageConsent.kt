package com.linedraw.app.usage

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object UsageDeclaration {
    // 聲明變更時遞增版本，使用者須重新同意。
    const val VERSION = 5
    const val TITLE = "使用 LineDraw 前，請先了解"
    data class Section(val title: String, val body: String)
    val sections = listOf(
        Section("免費使用，無需會員",
            "LineDraw 獨立版是免費提供的抽選輔助工具，不需要網站帳號或 VIP 資格，也不是 LINE 或活動主辦單位提供的官方 App。開源版同一台手機只支援 1 個 LINE 帳號；這是產品限制，不是安全邊界。"),
        Section("在 App 內登入 LINE",
            "1.0 起不再使用無障礙服務，也不操作 LINE App 的畫面。你要在 LineDraw 內的網頁登入 LINE（掃 QR 或輸入 Email／密碼），由 LINE 自己的網頁完成驗證與授權。LineDraw 不會讀取、記錄或代填你輸入的帳號密碼，也不會自動點擊任何按鈕。"),
        Section("授權只有 1 小時",
            "登入後取得的授權憑證約 1 小時就會過期，且無法在背景自動續期。過期後必須由你重新登入；App 會在定時抽選前、授權即將到期時通知你。登入頁通常已有 LINE 登入狀態，重新登入多半一鍵可完成。"),
        Section("由你決定何時抽",
            "只有你按下「立即抽」或建立定時抽選後，App 才會用授權憑證直接呼叫 LINE 優惠券平台的抽選服務。遇到暫時性錯誤（例如 503）會依設定自動重試，預設最多嘗試 30 次（含第一次），可在設定修改或關閉。"),
        Section("實際結果以 LINE 為準",
            "網路、伺服器繁忙及活動規則都可能影響結果。App 不保證每次都能抽成功，也不保證中獎。請遵守活動及平台規則；使用自動化工具是否符合活動規則，由你自行判斷與承擔。"),
        Section("資料與隱私",
            "授權憑證以 Android Keystore 加密後只存在這支手機，不會上傳到維護者或任何第三方。抽選紀錄、設定與運作紀錄也保存在手機內，運作紀錄會遮罩憑證。同步清單與抽選仍需連線至 Funbox、LINE 及其活動服務。"),
        Section("維護與問題回報",
            "歡迎先閱讀使用教學，再透過 GitHub Issues 回報問題。維護者會依能力提供協助，不保證所有機型相容、固定回覆或修復時程，也不提供逐一安裝設定及個別操作教學。"),
        Section("授權方式",
            "本專案採 PolyForm Noncommercial 1.0.0，原始碼可取得，限非商業使用；商業用途須另行取得授權。使用、修改、散布及責任限制，請參閱完整授權條款。")
    )
}

class UsageConsent(private val prefs: SharedPreferences, private val requiredVersion: Int = UsageDeclaration.VERSION) {
    private val mutableAccepted = MutableStateFlow(prefs.getInt("accepted_version", 0) == requiredVersion)
    val accepted = mutableAccepted.asStateFlow()
    fun accept(): Boolean {
        val saved = runCatching { prefs.edit().putInt("accepted_version", requiredVersion).commit() }.getOrDefault(false)
        if (saved) mutableAccepted.value = true
        return saved
    }
    fun decline() {
        mutableAccepted.value = false
        runCatching { prefs.edit().remove("accepted_version").commit() }
    }
}
