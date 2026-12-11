package com.linedraw.app.platform

import android.content.Context
import com.linedraw.app.core.LineEndpoints

/** 出貨版：永遠使用真實端點。 */
object DebugEndpoints {
    @Suppress("UNUSED_PARAMETER")
    fun overrides(ctx: Context): LineEndpoints? = null
}
