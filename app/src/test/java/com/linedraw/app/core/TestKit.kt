package com.linedraw.app.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** 2026-12-11 06:00:00 UTC＝台北 14:00:00，整秒。 */
val T0: Long = Instant.parse("2026-12-11T06:00:00Z").toEpochMilli()
val TAIPEI: ZoneId = ZoneId.of("Asia/Taipei")
const val KEY1 = "01M8Y3957QHWZRYSZVX8N22TY4"
const val KEY2 = "01M8Y39SHA9W01CXAV1GNP7F07"

fun b64(s: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())

/** 不簽章的假 JWT（只有 payload 有意義，與 Bearer 用途一致）。 */
fun fakeJwt(sub: String, expSec: Long, iatSec: Long = expSec - 3600, name: String? = "測試帳號", picture: String? = null): String {
    val payload = buildString {
        append("{\"iss\":\"https://access.line.me\",\"sub\":\"$sub\",\"aud\":\"1654883387\",\"exp\":$expSec,\"iat\":$iatSec")
        if (name != null) append(",\"name\":\"$name\"")
        if (picture != null) append(",\"picture\":\"$picture\"")
        append("}")
    }
    return b64("{\"alg\":\"ES256\",\"typ\":\"JWT\"}") + "." + b64(payload) + ".c2ln"
}

fun tokenOf(sub: String, expMs: Long, name: String? = "測試帳號"): TokenResult {
    val jwt = fakeJwt(sub, expMs / 1000, name = name)
    return TokenResult(jwt, Jwt.parse(jwt))
}

fun statusJson(lottery: String?, title: String = "測試活動") =
    "{\"title\":\"$title\",\"isLottery\":true,\"maxTicketPerUser\":1,\"bot\":{\"name\":\"測試店\"},\"userStats\":{\"lotteryStatus\":" +
        (if (lottery == null) "null" else "\"$lottery\"") + "}}"

fun drawJson(status: String, ticket: String? = "T-1") =
    "{\"lotteryStatus\":\"$status\",\"userTicketId\":" + (ticket?.let { "\"$it\"" } ?: "null") + "}"

/** 虛擬時間的時鐘：牆上時間＝伺服器時間＋裝置時鐘偏差。 */
class TestClock(private val scheduler: TestCoroutineScheduler, val baseMs: Long = T0, var deviceSkewMs: Long = 0) : Clock {
    val serverNow: Long get() = baseMs + scheduler.currentTime
    override fun wallMs() = serverNow + deviceSkewMs
    override fun monoMs() = scheduler.currentTime
    override suspend fun sleep(ms: Long) { if (ms > 0) delay(ms) }
}

sealed class R {
    data class H(val status: Int, val body: String = "{}", val latency: Long = 50) : R()
    data class Fail(val ex: IOException, val latency: Long = 50) : R()
}

/** 可程式化的假 coupon API：GET／POST 各一條回應佇列，沒有排隊的就用預設。全部在虛擬時間內執行。 */
class FakeCoupon(private val clock: TestClock) : HttpClient {
    data class Call(val method: String, val path: String, val atMs: Long, val bearer: String?, val bodyLen: Int?)
    val calls = CopyOnWriteArrayList<Call>()
    val statusQ = ArrayDeque<R>()
    val drawQ = ArrayDeque<R>()
    var statusDefault: R = R.H(200, statusJson(null))
    var drawDefault: R = R.H(200, drawJson("LOST"))
    val inFlight = AtomicInteger()
    var maxInFlight = 0
    val rfc: DateTimeFormatter = DateTimeFormatter.RFC_1123_DATE_TIME

    val gets get() = calls.filter { it.method == "GET" }
    val posts get() = calls.filter { it.method == "POST" }

    override suspend fun execute(request: HttpRequest): HttpResponse {
        val path = request.url.removePrefix("https://fake")
        calls += Call(request.method, path, clock.serverNow, request.headers["Authorization"]?.removePrefix("Bearer "), request.body?.size)
        val r = (if (request.method == "GET") statusQ.removeFirstOrNull() ?: statusDefault else drawQ.removeFirstOrNull() ?: drawDefault)
        val n = inFlight.incrementAndGet()
        synchronized(this) { if (n > maxInFlight) maxInFlight = n }
        try {
            when (r) {
                is R.Fail -> { delay(r.latency); throw r.ex }
                is R.H -> {
                    delay(r.latency)
                    val date = rfc.format(Instant.ofEpochMilli(clock.serverNow).atZone(ZoneOffset.UTC))
                    return HttpResponse(r.status, mapOf("date" to date), r.body)
                }
            }
        } finally { inFlight.decrementAndGet() }
    }
}

/** 一組完整的測試環境：假時鐘＋假 HTTP＋記憶體儲存，可在同一份儲存上重建（模擬 App 重啟）。 */
class Env(
    val scope: TestScope,
    skewMs: Long = 0,
    val accountStore: MemoryAccountStore = MemoryAccountStore(),
    val jobStore: MemoryJobStore = MemoryJobStore(),
    val results: MemoryResultStore = MemoryResultStore(),
    maxAccounts: Int? = null
) {
    val clock = TestClock(scope.testScheduler, T0, skewMs)
    val sync = ClockSync(clock)
    var settings = Settings()
    val log = LogBuffer({ sync.now() })
    val notifier = CollectingNotifier()
    val http = FakeCoupon(clock)
    val skew = ClockSkewMonitor(sync, log, notifier)
    val api = CouponApi(http, LineEndpoints(couponBase = "https://fake"), clock, sync, onSkew = skew::report)
    val accounts = AccountManager(accountStore, AccountPolicy(maxAccounts, "開源版只支援 1 個 LINE 帳號"), sync, { settings }, log)
    private val ids = AtomicInteger()
    val coordinator = DrawCoordinator(scope.backgroundScope, clock, sync, accounts, jobStore, api, { settings }, notifier, log, results,
        zone = TAIPEI, newId = { "job-${ids.incrementAndGet()}" })

    val now get() = clock.serverNow
    val scheduler get() = scope.testScheduler

    /** 以伺服器時間計的登入：授權壽命預設 1 小時。 */
    fun login(sub: String = "U1", name: String = "帳號$sub", lifeMs: Long = 3_600_000, id: String = "acct-$sub"): Account {
        val out = accounts.completeLogin(LoginTarget.New(id, "profile-$id"), tokenOf(sub, now + lifeMs, name))
        return (out as? LoginOutcome.Added)?.account ?: (out as LoginOutcome.Updated).account
    }

    fun relogin(accountId: String, sub: String, lifeMs: Long = 3_600_000): LoginOutcome =
        accounts.completeLogin(LoginTarget.Relogin(accountId), tokenOf(sub, now + lifeMs))

    suspend fun armNow(acct: Account, key: String = KEY1, title: String = "活動1", endMs: Long? = null, startMs: Long? = null) =
        coordinator.arm(ArmRequest(key, null, title, startMs, endMs, listOf(acct.id), JobMode.now))

    suspend fun armAt(acct: Account, atMs: Long, key: String = KEY1, title: String = "活動1", mode: JobMode = JobMode.at_time,
                      startMs: Long? = null, endMs: Long? = null) =
        coordinator.arm(ArmRequest(key, null, title, startMs, endMs, listOf(acct.id), mode, atMs))

    /** 前進虛擬時間並讓當下到期的工作跑完。 */
    suspend fun advance(ms: Long) { scheduler.advanceTimeBy(ms); scheduler.runCurrent() }
    fun run() { scheduler.runCurrent() }

    fun job(id: String = "job-1") = coordinator.job(id)!!
    fun events(e: LogEvent) = log.snapshot().filter { it.event == e }
}
