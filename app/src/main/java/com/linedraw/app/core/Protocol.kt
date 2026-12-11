package com.linedraw.app.core

import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** 規格 §3 的固定常數。來自 docs/LINEDRAW2.md 與實錄，不可擅自增減。 */
object LineConst {
    const val CLIENT_ID = "1654883387"
    const val APP_ID = "1654883387-DxN9w07M"
    const val REDIRECT_URI = "https://coupon.line-apps.com/liff/?liff.state=%2Fc%2F01M8XYTGFHB9CY3A6K81EQ8YWC"
    const val LIFF_SDK_VERSION = "2.31.1"
    const val AUTHORIZE_URL = "https://access.line.me/oauth2/v2.1/authorize"
    const val TOKEN_URL = "https://api.line.me/oauth2/v2.1/token"
    const val COUPON_BASE = "https://coupon.line-apps.com"
}

/** 所有網址可注入，方便對本機假伺服器做整合測試。 */
data class LineEndpoints(
    val authorizeUrl: String = LineConst.AUTHORIZE_URL,
    val tokenUrl: String = LineConst.TOKEN_URL,
    val couponBase: String = LineConst.COUPON_BASE,
    val redirectUri: String = LineConst.REDIRECT_URI
) {
    /** WebView 只攔截導向這個前綴的請求（redirect_uri 去掉 query）。 */
    val redirectPrefix: String get() = redirectUri.substringBefore('?')
}

private val b64url: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
internal fun base64Url(bytes: ByteArray): String = b64url.encodeToString(bytes)

/** 一次登入嘗試的 PKCE 參數。verifier 用完即丟，不落地、不進 log。 */
class PkceSession(val verifier: String, val challenge: String, val state: String) {
    override fun toString() = "PkceSession(state=${Mask.token(state)}…)"
}

object Pkce {
    fun challengeFor(verifier: String): String =
        base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    /** verifier＝base64url(48 隨機位元組)、state＝base64url(16 隨機位元組)、**沒有 nonce**。 */
    fun create(random: SecureRandom = SecureRandom()): PkceSession {
        val v = ByteArray(48).also(random::nextBytes)
        val s = ByteArray(16).also(random::nextBytes)
        val verifier = base64Url(v)
        return PkceSession(verifier, challengeFor(verifier), base64Url(s))
    }
}

sealed class RedirectResult {
    data class Code(val code: String) : RedirectResult() { override fun toString() = "Code(${Mask.token(code)})" }
    data class Error(val error: String, val description: String?) : RedirectResult()
    object StateMismatch : RedirectResult()
    object NotRedirect : RedirectResult()
}

class LoginException(message: String, val httpStatus: Int? = null, cause: Throwable? = null) : Exception(message, cause)

/** 解析後的 id_token 內容（只取需要的欄位，不驗證簽章：它只是拿來當 Bearer 的不透明憑證）。 */
data class IdTokenClaims(val sub: String, val exp: Long, val iat: Long?, val name: String?, val picture: String?) {
    val expiresAtMs: Long get() = exp * 1000
}

object Jwt {
    fun parse(token: String): IdTokenClaims {
        val parts = token.split('.')
        if (parts.size < 2) throw LoginException("id_token 格式不正確")
        val payload = try {
            String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) { throw LoginException("id_token 內容無法解碼") }
        val m = Json.parseObject(payload) ?: throw LoginException("id_token 內容不是 JSON 物件")
        val sub = m.str("sub")?.takeIf { it.isNotBlank() } ?: throw LoginException("id_token 缺少 sub")
        val exp = m.long("exp") ?: throw LoginException("id_token 缺少 exp")
        return IdTokenClaims(sub, exp, m.long("iat"), m.str("name"), m.str("picture"))
    }
}

/** 換 token 的結果：只保留 id_token（不存 access_token／refresh_token）。 */
class TokenResult(val idToken: String, val claims: IdTokenClaims) {
    override fun toString() = "TokenResult(${Mask.token(idToken)}, sub=${Mask.token(claims.sub)})"
}

class LineAuth(private val http: HttpClient, private val endpoints: LineEndpoints = LineEndpoints()) {

    /** 授權網址：參數順序與編碼照規格 §3.1（空白為 %20）。 */
    fun authorizeUrl(session: PkceSession): String {
        val pairs = listOf(
            "app_id" to LineConst.APP_ID,
            "client_id" to LineConst.CLIENT_ID,
            "scope" to "openid profile",
            "state" to session.state,
            "response_type" to "code",
            "code_challenge_method" to "S256",
            "code_challenge" to session.challenge,
            "liff_sdk_version" to LineConst.LIFF_SDK_VERSION,
            "type" to "L",
            "redirect_uri" to endpoints.redirectUri
        )
        return endpoints.authorizeUrl + "?" + pairs.joinToString("&") { (k, v) -> "$k=${enc(v)}" }
    }

    /** 是否為「導回 redirect_uri」的請求（WebView 要阻止載入並改由這裡處理）。 */
    fun isRedirect(url: String): Boolean = url.startsWith(endpoints.redirectPrefix)

    fun parseRedirect(url: String, session: PkceSession): RedirectResult {
        if (!isRedirect(url)) return RedirectResult.NotRedirect
        val q = queryOf(url)
        q["error"]?.let { return RedirectResult.Error(it, q["error_description"]) }
        val code = q["code"]?.takeIf { it.isNotBlank() } ?: return RedirectResult.Error("missing_code", "授權回應沒有 code")
        if (q["state"] != session.state) return RedirectResult.StateMismatch
        return RedirectResult.Code(code)
    }

    /** `POST /oauth2/v2.1/token`。注意 `appId` 的大小寫不對稱是故意的。 */
    suspend fun exchange(code: String, session: PkceSession): TokenResult {
        val body = listOf(
            "grant_type" to "authorization_code",
            "client_id" to LineConst.CLIENT_ID,
            "appId" to LineConst.APP_ID,
            "code" to code,
            "code_verifier" to session.verifier,
            "redirect_uri" to endpoints.redirectUri,
            "id_token_key_type" to "JWK"
        ).joinToString("&") { (k, v) -> "$k=${enc(v)}" }
        val res = try {
            http.execute(HttpRequest("POST", endpoints.tokenUrl,
                mapOf("Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8", "Accept" to "application/json"),
                body.toByteArray(Charsets.UTF_8), timeoutMs = 20_000))
        } catch (e: IOException) { throw LoginException("無法連線到 LINE 授權伺服器：${e.message ?: e.javaClass.simpleName}", cause = e) }
        if (res.status != 200) throw LoginException("換取憑證失敗（HTTP ${res.status}）：${Mask.text(res.body.take(200))}", res.status)
        val json = Json.parseObject(res.body) ?: throw LoginException("授權伺服器回應不是 JSON")
        val idToken = json.str("id_token")?.takeIf { it.isNotBlank() } ?: throw LoginException("授權回應沒有 id_token")
        return TokenResult(idToken, Jwt.parse(idToken))
    }

    companion object {
        internal fun enc(v: String): String = URLEncoder.encode(v, "UTF-8").replace("+", "%20")

        fun queryOf(url: String): Map<String, String> {
            val raw = url.substringAfter('?', "").substringBefore('#')
            if (raw.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (pair in raw.split('&')) {
                if (pair.isEmpty()) continue
                val k = pair.substringBefore('=')
                val v = pair.substringAfter('=', "")
                runCatching { out[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8") }
            }
            return out
        }
    }
}

// ───────────────────────── 優惠券平台 API ─────────────────────────

/**
 * [status]=0 代表網路層失敗（逾時、斷線、DNS…），此時 [networkError] 有說明。
 * [sent]＝請求是否可能已經送達伺服器（POST 逾時後不能假設伺服器沒處理）。
 */
class ApiResponse(
    val status: Int, val body: String, val elapsedMs: Long,
    val networkError: String? = null, val maybeProcessed: Boolean = false
) {
    val isNetworkError get() = status == 0
    val json: Map<String, Any?>? by lazy { if (status in 200..299) Json.parseObject(body) else null }
    fun snippet(): String = Mask.text(body.take(200))
}

data class CouponStatus(val title: String?, val isLottery: Boolean?, val maxTicketPerUser: Long?, val botName: String?, val lotteryStatus: String?) {
    /** 規格 §3.3：null／PENDING＝未抽；WON／LOST／其他＝已有結果。 */
    val alreadyHasResult: Boolean get() = !lotteryStatus.isNullOrBlank() && !lotteryStatus.equals("PENDING", true)

    companion object {
        fun from(json: Map<String, Any?>): CouponStatus = CouponStatus(
            title = json.str("title"), isLottery = json.bool("isLottery"), maxTicketPerUser = json.long("maxTicketPerUser"),
            botName = json.obj("bot")?.str("name"),
            lotteryStatus = json.obj("userStats")?.str("lotteryStatus")?.trim()?.uppercase()
        )
    }
}

data class DrawOutcome(val lotteryStatus: String, val userTicketId: String?) {
    companion object {
        /** `lotteryStatus` 缺漏視為 REVIEW（與既有伺服器端實作一致）。 */
        fun from(json: Map<String, Any?>): DrawOutcome =
            DrawOutcome(json.str("lotteryStatus")?.trim()?.uppercase()?.ifBlank { null } ?: "REVIEW",
                json["userTicketId"]?.toString())
    }
}

class CouponApi(
    private val http: HttpClient,
    private val endpoints: LineEndpoints = LineEndpoints(),
    private val clock: Clock = SystemClockImpl,
    private val sync: ClockSync? = null,
    private val onSkew: (() -> Unit)? = null,
    private val timeoutMs: Long = 15_000
) {
    suspend fun status(key: String, idToken: String): ApiResponse {
        requireKey(key)
        return call("GET", "/api/v2/coupon/$key", idToken, null)
    }

    /** body 必須存在（空陣列），讓 HTTP 層送出 `Content-Length: 0`，否則 Akamai 回 411。 */
    suspend fun draw(key: String, idToken: String): ApiResponse {
        requireKey(key)
        return call("POST", "/api/v2/coupon/$key/draw?shouldEnsureFriend=true&insightParam=", idToken, ByteArray(0))
    }

    private suspend fun call(method: String, path: String, idToken: String, body: ByteArray?): ApiResponse {
        val started = clock.wallMs()
        val t0 = clock.monoMs()
        val req = HttpRequest(method, endpoints.couponBase + path,
            mapOf("Authorization" to "Bearer $idToken", "Accept" to "application/json"), body, timeoutMs)
        return try {
            val res = http.execute(req)
            val ended = clock.wallMs()
            sync?.onServerDate(res.header("date"), started, ended)
            onSkew?.invoke()
            ApiResponse(res.status, res.body, clock.monoMs() - t0)
        } catch (e: IOException) {
            // 連線建立前就失敗（DNS／拒絕連線）可確定沒送出；其餘（逾時、中途斷線）不知道伺服器有沒有處理。
            val notSent = e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.NoRouteToHostException
            ApiResponse(0, "", clock.monoMs() - t0, e.message ?: e.javaClass.simpleName, maybeProcessed = !notSent && method == "POST")
        }
    }

    private fun requireKey(key: String) = require(CouponKeys.isKey(key)) { "活動編號格式不正確" }
}

// ───────────────────────── 活動編號解析 ─────────────────────────

class KeyResolveException(message: String) : Exception(message)

data class ResolvedKey(val key: String, val appId: String?, val url: String?) {
    /** 與既有紀錄相容的活動識別：coupon:{appId}:{key}。 */
    val recordKey: String get() = "coupon:${appId ?: LineConst.APP_ID}:$key"
}

object CouponKeys {
    private val bare = Regex("^[0-9A-Za-z]{20,40}$")
    private val path = Regex("/c/([0-9A-Za-z]{20,40})")
    private val liffApp = Regex("liff\\.line\\.me/([0-9A-Za-z-]+)/c/")
    const val MAX_REDIRECTS = 8
    const val RESOLVE_TIMEOUT_MS = 20_000L
    const val USER_AGENT = "Mozilla/5.0"

    fun isKey(s: String) = bare.matches(s)

    private fun hostOf(url: String): String? = runCatching { URI(url).host?.lowercase() }.getOrNull()
    private fun isLineHost(h: String?) = h != null && (h == "lin.ee" || h == "line.me" || h.endsWith(".line.me"))
    private fun isShort(h: String?) = h == "lin.ee"

    private fun normalize(input: String): String {
        val t = input.trim()
        return if (t.startsWith("http://", true) || t.startsWith("https://", true)) t
        else if (Regex("^(lin\\.ee|liff\\.line\\.me|[a-z0-9.-]+\\.line\\.me|line\\.me)/", RegexOption.IGNORE_CASE).containsMatchIn(t)) "https://$t"
        else t
    }

    /** 不連網就能得到結果的情況：裸 key、liff／line.me 路徑上的 key。其餘回 null。 */
    fun parseLocal(input: String): ResolvedKey? {
        val t = input.trim()
        if (isKey(t)) return ResolvedKey(t, null, null)
        val url = normalize(t)
        val host = hostOf(url)
        if (!isLineHost(host) || isShort(host)) return null
        return extract(url)
    }

    private fun extract(url: String): ResolvedKey? {
        // 從最終網址 urldecode 後找 /c/{key}；LIFF 跳轉頁常把原路徑編碼進 liff.state。
        var candidate = url
        repeat(3) {
            path.find(candidate)?.let { m ->
                return ResolvedKey(m.groupValues[1], liffApp.find(candidate)?.groupValues?.get(1), url)
            }
            candidate = runCatching { URLDecoder.decode(candidate, "UTF-8") }.getOrDefault(candidate)
        }
        return null
    }

    /** 完整解析：裸 key／直鏈不連外；lin.ee 短網址以 GET 跟隨轉址（最多 8 次、20 秒、UA Mozilla/5.0）。 */
    suspend fun resolve(http: HttpClient, input: String, clock: Clock = SystemClockImpl): ResolvedKey {
        parseLocal(input)?.let { return it }
        var url = normalize(input)
        val host = hostOf(url)
        if (!isLineHost(host)) throw KeyResolveException("不是支援的連結（只接受活動編號、liff.line.me、line.me 或 lin.ee）")
        val deadline = clock.monoMs() + RESOLVE_TIMEOUT_MS
        for (hop in 0..MAX_REDIRECTS) {
            val remaining = deadline - clock.monoMs()
            if (remaining <= 0) throw KeyResolveException("解析連結逾時（超過 20 秒）")
            if (hop > 0) extract(url)?.let { return it }
            val res = try {
                http.execute(HttpRequest("GET", url, mapOf("User-Agent" to USER_AGENT, "Accept" to "text/html,*/*"),
                    null, remaining.coerceAtMost(RESOLVE_TIMEOUT_MS), followRedirects = false))
            } catch (e: IOException) { throw KeyResolveException("解析連結失敗：${e.message ?: e.javaClass.simpleName}") }
            if (res.status in 300..399) {
                val loc = res.header("location") ?: throw KeyResolveException("連結轉址缺少目的地")
                url = runCatching { URI(url).resolve(loc).toString() }.getOrNull() ?: throw KeyResolveException("連結轉址目的地無效")
                if (!isLineHost(hostOf(url)) && !(hostOf(url)?.endsWith("line-apps.com") ?: false))
                    throw KeyResolveException("連結轉址到未支援的網域")
                continue
            }
            return extract(url) ?: throw KeyResolveException("在連結中找不到活動編號（HTTP ${res.status}）")
        }
        throw KeyResolveException("連結轉址次數過多（超過 $MAX_REDIRECTS 次）")
    }
}
