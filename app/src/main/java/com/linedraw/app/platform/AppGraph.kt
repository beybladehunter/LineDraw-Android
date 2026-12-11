package com.linedraw.app.platform

import android.app.Application
import androidx.room.Room
import com.linedraw.app.core.*
import com.linedraw.app.data.DrawDatabase
import com.linedraw.app.data.MIGRATION_1_2
import com.linedraw.app.data.Repository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File

/** 把核心層與平台實作接在一起的單例（Application 持有）。 */
class AppGraph(val app: Application) {
    private val dir = File(app.filesDir, "core").apply { mkdirs() }
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val clock: Clock = AndroidClock
    val sync = ClockSync(clock)

    private val settingsStore = FileSettingsStore(File(dir, "settings.json"))
    private val settingsState = MutableStateFlow(settingsStore.load())
    val settings: StateFlow<Settings> get() = settingsState

    val log = LogBuffer({ sync.now() }, sink = FileLogSink(File(dir, "log.jsonl")))
    val accounts = AccountManager(
        FileAccountStore(File(dir, "accounts.json"), AesGcmBox { KeystoreKey.get() }),
        AccountPolicy(AppConfig.MAX_ACCOUNTS, AppConfig.LIMIT_MESSAGE), sync, { settingsState.value }, log
    )
    val notifier = AndroidNotifier(app) { settingsState.value }
    val endpoints: LineEndpoints = DebugEndpoints.overrides(app) ?: LineEndpoints()
    val http: HttpClient = OkHttpTransport()
    private val skew = ClockSkewMonitor(sync, log, notifier)
    val api = CouponApi(http, endpoints, clock, sync, onSkew = skew::report)
    val auth = LineAuth(http, endpoints)

    val db: DrawDatabase by lazy { Room.databaseBuilder(app, DrawDatabase::class.java, "linedraw.db").addMigrations(MIGRATION_1_2).build() }
    val repository: Repository by lazy { Repository(db, app) }
    val coordinator: DrawCoordinator by lazy {
        DrawCoordinator(appScope, clock, sync, accounts, FileJobStore(File(dir, "jobs.json")), api, { settingsState.value }, notifier, log, repository.results)
    }
    val alarms = AlarmScheduler(app)
    val loginSessions = LoginSessions()

    fun updateSettings(f: (Settings) -> Settings) {
        val n = f(settingsState.value).sanitized()
        settingsStore.save(n)
        settingsState.value = n
        reschedule()
        coordinator.poke()
    }

    /** 重新計算並設定鬧鐘；必要時叫起前景服務。 */
    fun reschedule() {
        val now = sync.now()
        val jobs = coordinator.jobs.value
        val plan = AlarmPlanner.plan(accounts.accounts.value, jobs, settingsState.value, now)
        alarms.apply(plan, sync.offsetMs)
        if (AlarmPlanner.needsForeground(jobs, plan, now)) DrawService.start(app, "reschedule")
    }

    fun startBackground() {
        NotificationChannels.create(app)
        coordinator.start()
        appScope.launch {
            combine(accounts.accounts, coordinator.jobs, settingsState) { _, _, _ -> }.collect { reschedule() }
        }
    }
}

class LoginSessions {
    /** 進行中的登入嘗試（PKCE 參數只放在記憶體；用完即丟，不寫入任何檔案）。 */
    @Volatile var current: PkceSession? = null
}
