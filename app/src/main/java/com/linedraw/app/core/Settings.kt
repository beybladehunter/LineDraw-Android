package com.linedraw.app.core

import java.io.File

/** 規格 §5 的共通設定與預設值，全部要在設定畫面看得到、可修改。 */
data class Settings(
    val retryEnabled: Boolean = true,
    val retryIntervalSec: Int = 3,
    val retryMaxAttempts: Int = 30,
    val expiryWarnMin: Int = 10,
    val reloginLeadMin: Int = 15,
    val notificationsEnabled: Boolean = true
) {
    /** 把超出範圍的值夾回合法範圍。 */
    fun sanitized() = copy(
        retryIntervalSec = retryIntervalSec.coerceIn(INTERVAL_RANGE),
        retryMaxAttempts = retryMaxAttempts.coerceIn(ATTEMPTS_RANGE),
        expiryWarnMin = expiryWarnMin.coerceIn(WARN_RANGE),
        reloginLeadMin = reloginLeadMin.coerceIn(LEAD_RANGE)
    )

    fun toMap(): Map<String, Any?> = linkedMapOf(
        "retryEnabled" to retryEnabled, "retryIntervalSec" to retryIntervalSec, "retryMaxAttempts" to retryMaxAttempts,
        "expiryWarnMin" to expiryWarnMin, "reloginLeadMin" to reloginLeadMin, "notificationsEnabled" to notificationsEnabled
    )

    companion object {
        val INTERVAL_RANGE = 1..120
        val ATTEMPTS_RANGE = 1..999
        val WARN_RANGE = 1..50
        val LEAD_RANGE = 1..55

        fun fromMap(m: Map<String, Any?>): Settings {
            val d = Settings()
            return Settings(
                retryEnabled = m.bool("retryEnabled") ?: d.retryEnabled,
                retryIntervalSec = m.long("retryIntervalSec")?.toInt() ?: d.retryIntervalSec,
                retryMaxAttempts = m.long("retryMaxAttempts")?.toInt() ?: d.retryMaxAttempts,
                expiryWarnMin = m.long("expiryWarnMin")?.toInt() ?: d.expiryWarnMin,
                reloginLeadMin = m.long("reloginLeadMin")?.toInt() ?: d.reloginLeadMin,
                notificationsEnabled = m.bool("notificationsEnabled") ?: d.notificationsEnabled
            ).sanitized()
        }
    }
}

interface SettingsStore {
    fun load(): Settings
    fun save(settings: Settings)
}

class MemorySettingsStore(private var value: Settings = Settings()) : SettingsStore {
    override fun load() = value
    override fun save(settings: Settings) { value = settings.sanitized() }
}

class FileSettingsStore(private val file: File) : SettingsStore {
    @Synchronized
    override fun load(): Settings = runCatching {
        if (!file.exists()) Settings() else Settings.fromMap(Json.parseObject(file.readText()) ?: emptyMap())
    }.getOrDefault(Settings())

    @Synchronized
    override fun save(settings: Settings) { AtomicFile.write(file, Json.stringify(settings.sanitized().toMap())) }
}

/** 先寫暫存檔再改名，避免寫到一半被殺掉而留下壞檔。 */
internal object AtomicFile {
    fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) { file.writeText(text); tmp.delete() }
    }
}
