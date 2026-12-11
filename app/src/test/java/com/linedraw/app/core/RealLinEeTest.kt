package com.linedraw.app.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 規格 §11：對下列 4 筆真實 lin.ee 短網址做**真實轉址查詢**（只 GET lin.ee 轉址，不碰抽選 API）。
 * 這 4 筆是使用者提供的測試活動，只用於驗證；不會出現在出貨的 App 預設清單。需要網路。
 */
class RealLinEeTest {
    private val cases = listOf(
        "https://lin.ee/SqIrVmW" to "01M8Y3957QHWZRYSZVX8N22TY4",
        "https://lin.ee/p6ZCIu7" to "01M8Y39SHA9W01CXAV1GNP7F07",
        "https://lin.ee/Pb7KZZi" to "01M8Y3A5Q9MFDQW13PS1RFSJGH",
        "https://lin.ee/V7HPOZG" to "01M8Y3AJRQMM5K6S0DET2APCDF"
    )

    @Test fun fourRealShortLinksResolveToTheirKeys() = runBlocking {
        val http = OkHttpTransport()
        for ((short, key) in cases) {
            val r = CouponKeys.resolve(http, short)
            assertEquals("$short 應解析為 $key", key, r.key)
            println("RESOLVED $short -> ${r.key} (app=${r.appId})")
        }
    }
}
