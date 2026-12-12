package com.linedraw.app

import android.app.Application
import com.linedraw.app.platform.AppGraph
import com.linedraw.app.usage.UsageConsent

class LineDrawApp : Application() {
    lateinit var graph: AppGraph
        private set
    lateinit var usageConsent: UsageConsent
        private set

    override fun onCreate() {
        super.onCreate()
        usageConsent = UsageConsent(getSharedPreferences("usage-consent", MODE_PRIVATE))
        graph = AppGraph(this)
        graph.startBackground()
        // 補刪上次沒能刪掉的 WebView 資料區（此時行程剛啟動，還沒有 WebView 使用它們）。
        android.os.Handler(android.os.Looper.getMainLooper()).post { com.linedraw.app.platform.WebProfiles.purgePending(this) }
    }
}
