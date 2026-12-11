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
    }
}
