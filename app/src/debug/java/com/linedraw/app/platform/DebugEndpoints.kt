package com.linedraw.app.platform

import android.content.Context
import com.linedraw.app.core.LineEndpoints

/** 只存在於 debug 建置：把 LINE 端點指到本機假伺服器（模擬器上的 10.0.2.2），出貨版沒有這個行為。 */
object DebugEndpoints {
    fun overrides(ctx: Context): LineEndpoints? {
        val base = ctx.getSharedPreferences("debug-endpoints", Context.MODE_PRIVATE).getString("base", null)?.trimEnd('/') ?: return null
        return LineEndpoints(authorizeUrl = "$base/oauth2/v2.1/authorize", tokenUrl = "$base/oauth2/v2.1/token", couponBase = base)
    }
}
