package com.linedraw.app.core

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 字串加解密介面。Android 實作用 Keystore 的 AES-GCM 金鑰；JVM 測試用軟體金鑰。 */
interface SecretBox {
    fun encrypt(plain: String): String
    fun decrypt(token: String): String
}

/**
 * AES-256-GCM。輸出＝base64(IV(12 bytes) ‖ 密文＋標籤)。
 * IV 由 Cipher 自行產生（Keystore 金鑰要求隨機化加密，不能自己指定 IV）。
 */
class AesGcmBox(private val key: () -> SecretKey) : SecretBox {
    override fun encrypt(plain: String): String {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key())
        val iv = c.iv
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(iv + ct)
    }

    override fun decrypt(token: String): String {
        val raw = Base64.getDecoder().decode(token)
        require(raw.size > IV_BYTES + 16) { "密文長度不正確" }
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, IV_BYTES))
        return String(c.doFinal(raw, IV_BYTES, raw.size - IV_BYTES), Charsets.UTF_8)
    }

    companion object {
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
    }
}
