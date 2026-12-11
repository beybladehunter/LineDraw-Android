package com.linedraw.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import java.security.MessageDigest
import java.net.URI

const val SOURCE_URL = "https://uxux11.github.io/funbox-line/"
fun digest(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

enum class Eligibility(val label: String) { READY("可抽選"), NOT_STARTED("尚未開始"), EXPIRED("已截止"), UNKNOWN("時間未確認"), ARCHIVED("已封存") }

@Entity(tableName = "draws")
data class Draw(
    @PrimaryKey val rowKey: String,
    val sourceId: String,
    val activityKey: String,
    val store: String,
    val city: String,
    val product: String,
    val url: String,
    val timeLabel: String,
    val startsAt: Long?,
    val endsAt: Long?,
    val ordinal: Int,
    val archived: Boolean = false,
    val demo: Boolean = false,
    val syncedAt: Long = System.currentTimeMillis()
) {
    fun eligibility(now: Long = System.currentTimeMillis()): Eligibility = when {
        archived -> Eligibility.ARCHIVED
        startsAt != null && now < startsAt -> Eligibility.NOT_STARTED
        endsAt != null && now >= endsAt -> Eligibility.EXPIRED
        startsAt == null || endsAt == null -> Eligibility.UNKNOWN
        else -> Eligibility.READY
    }
}

/**
 * 抽選紀錄。1.0 起 [profile] 是帳號識別（acct:…，每個 LINE 帳號一份）；
 * 舊版（無障礙版）的紀錄 profile 是使用者自取的名稱，原樣保留，只在「紀錄」頁唯讀顯示。
 */
@Entity(tableName = "records", primaryKeys = ["profile", "activityKey"])
data class Record(
    val profile: String, val activityKey: String, val product: String, val store: String,
    val status: String, val result: String = "未提供", val evidence: String,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "metadata")
data class Metadata(@PrimaryKey val key: String, val value: String)

object LinkPolicy {
    fun canonicalUrl(key: String): String? {
        val parts = key.split(':')
        return if (parts.size == 3 && parts[0] == "coupon" && parts.drop(1).all { Regex("[A-Za-z0-9_-]+").matches(it) })
            "https://liff.line.me/${parts[1]}/c/${parts[2]}" else null
    }
    fun allowed(url: String): Boolean = runCatching {
        val u = URI(url)
        u.scheme == "https" && u.userInfo == null && (u.port == -1 || u.port == 443) &&
            u.host in setOf("lin.ee", "liff.line.me", "line.me") && !u.rawPath.isNullOrBlank() && u.rawPath != "/"
    }.getOrDefault(false)

    fun activityKey(url: String, store: String, period: String = ""): String {
        require(allowed(url)) { "抽選連結不在允許的 LINE 網域" }
        val u = URI(url)
        val match = Regex("^/([^/]+)/c/([A-Za-z0-9_-]+)$").matchEntire(u.path)
        // Only a documented, fully identified coupon can merge across distinct URLs.
        return if (u.host == "liff.line.me" && match != null) "coupon:${match.groupValues[1]}:${match.groupValues[2]}"
        else "url:" + digest(store + "\n" + url.substringBefore('#') + "\n" + period)
    }
}

/** 可抽選＝活動期間內（有明確起訖時間）。 */
fun Draw.runnable(now: Long = System.currentTimeMillis()): Boolean = eligibility(now) == Eligibility.READY

/** 活動編號（20–40 位英數）；識別是 coupon:{appId}:{key} 才有。 */
fun Draw.couponKey(): String? = activityKey.split(':').takeIf { it.size == 3 && it[0] == "coupon" }?.get(2)

/** 紀錄狀態的顯示文字（含舊版 SUBMITTED／COMPLETE／ALREADY／MANUAL）。 */
fun recordStatusLabel(status: String): String = when (status.uppercase()) {
    "WON" -> "中獎"
    "LOST" -> "未中獎"
    "REVIEW" -> "審核中"
    "ERROR" -> "失敗（可重試）"
    "SUBMITTED" -> "已送出（舊版）"
    "COMPLETE" -> "已完成（舊版）"
    "ALREADY" -> "已抽過（舊版）"
    "MANUAL" -> "已完成（手動，舊版）"
    else -> status
}

fun Record.isLegacy(): Boolean = !profile.startsWith("acct:")
