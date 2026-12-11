package com.linedraw.app.platform

/** 開源版與其他版本唯一不同的產品設定（核心層 core 兩版完全一致）。 */
object AppConfig {
    /** 開源版只支援 1 個 LINE 帳號。這是產品限制而非安全邊界：原始碼公開，可被 fork 修改。 */
    const val MAX_ACCOUNTS = 1
    const val LIMIT_MESSAGE = "開源版只支援 1 個 LINE 帳號"
}
