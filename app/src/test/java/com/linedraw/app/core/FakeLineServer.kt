package com.linedraw.app.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque

/**
 * 本機假 LINE：token 端點＋優惠券 API。可程式化回 503／401／逾時，並模擬 Akamai 對「沒有 Content-Length 的 POST」回 411。
 * 只在 127.0.0.1 監聽，不碰任何真實 LINE 端點。
 */
class FakeLineServer : AutoCloseable {
    sealed class Act {
        data class Code(val status: Int, val body: String = "{}") : Act()
        /** 伺服器**有處理**（抽中狀態寫入），但延遲很久才回應，讓客戶端逾時。 */
        data class ProcessThenHang(val lottery: String, val hangMs: Long) : Act()
        data class Win(val lottery: String) : Act()
    }
    class PostSeen(val key: String, val atMs: Long, val contentLength: String?, val auth: String?)
    private class CodeInfo(val challenge: String, val sub: String, val lifeSec: Long)

    private val pool = Executors.newFixedThreadPool(16)
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { executor = pool }
    val base: String get() = "http://127.0.0.1:${server.address.port}"
    val endpoints get() = LineEndpoints(authorizeUrl = "$base/oauth2/v2.1/authorize", tokenUrl = "$base/oauth2/v2.1/token", couponBase = base)

    private val codes = ConcurrentHashMap<String, CodeInfo>()
    private val validTokens = ConcurrentHashMap<String, Long>()
    private val revoked = ConcurrentHashMap.newKeySet<String>()
    val drawn = ConcurrentHashMap<String, String>()
    val script = LinkedBlockingDeque<Act>()
    val posts = CopyOnWriteArrayList<PostSeen>()
    val getCount = java.util.concurrent.atomic.AtomicInteger()
    val tokenRequests = CopyOnWriteArrayList<Map<String, String>>()
    @Volatile var defaultLottery = "LOST"

    init {
        server.createContext("/oauth2/v2.1/token") { x -> guarded(x) { token(x) } }
        server.createContext("/api/v2/coupon/") { x -> guarded(x) { coupon(x) } }
        server.start()
    }

    /** 模擬 LINE 授權頁登入完成：註冊一組授權碼，並回傳 WebView 會被導回的網址。 */
    fun completeAuthorization(authorizeUrl: String, sub: String, lifeSec: Long = 3600): String {
        val q = LineAuth.queryOf(authorizeUrl)
        val code = "CODE" + java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        codes[code] = CodeInfo(q.getValue("code_challenge"), sub, lifeSec)
        return LineConst.REDIRECT_URI.substringBefore('?') + "?liff.state=%2Fc%2FX&code=$code&state=${q.getValue("state")}"
    }

    fun revokeAll() { revoked.addAll(validTokens.keys) }

    private fun guarded(x: HttpExchange, f: () -> Unit) {
        try { f() } catch (e: Throwable) { runCatching { reply(x, 500, "{\"error\":\"${e.javaClass.simpleName}\"}") } } finally { x.close() }
    }

    private fun reply(x: HttpExchange, status: Int, body: String) {
        val b = body.toByteArray()
        x.responseHeaders.add("Content-Type", "application/json")
        x.sendResponseHeaders(status, if (b.isEmpty()) -1 else b.size.toLong())
        if (b.isNotEmpty()) x.responseBody.use { it.write(b) }
    }

    private fun token(x: HttpExchange) {
        val body = String(x.requestBody.readBytes())
        val f = body.split("&").associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8") }
        tokenRequests += f
        val info = codes.remove(f["code"] ?: "")
        val challenge = f["code_verifier"]?.let { Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }
        val ok = f["grant_type"] == "authorization_code" && f["client_id"] == LineConst.CLIENT_ID && f["appId"] == LineConst.APP_ID &&
            f["redirect_uri"] == LineConst.REDIRECT_URI && f["id_token_key_type"] == "JWK" && info != null && info.challenge == challenge &&
            x.requestHeaders.getFirst("Content-Type") == "application/x-www-form-urlencoded;charset=UTF-8"
        if (!ok) return reply(x, 400, "{\"error\":\"invalid_grant\"}")
        val exp = System.currentTimeMillis() / 1000 + info!!.lifeSec
        val jwt = fakeJwt(info.sub, exp, exp - 3600)
        validTokens[jwt] = exp * 1000
        reply(x, 200, "{\"access_token\":\"AT\",\"expires_in\":43200,\"refresh_token\":\"RT\",\"id_token\":\"$jwt\"}")
    }

    private fun coupon(x: HttpExchange) {
        val path = x.requestURI.path.removePrefix("/api/v2/coupon/")
        val key = path.substringBefore("/")
        val bearer = x.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")
        val exp = bearer?.let { validTokens[it] }
        if (bearer == null || exp == null || exp <= System.currentTimeMillis() || bearer in revoked)
            return reply(x, 401, "{\"message\":\"Invalid idToken\"}")
        if (x.requestMethod == "GET") {
            getCount.incrementAndGet()
            return reply(x, 200, statusJson(drawn[key]))
        }
        // Akamai：沒有 body／Content-Length 的 POST 一律 411
        val cl = x.requestHeaders.getFirst("Content-Length")
        posts += PostSeen(key, System.currentTimeMillis(), cl, bearer)
        if (cl == null) return reply(x, 411, "Length Required")
        when (val a = script.pollFirst() ?: Act.Win(defaultLottery)) {
            is Act.Code -> reply(x, a.status, a.body)
            is Act.Win -> { drawn.putIfAbsent(key, a.lottery); reply(x, 200, drawJson(a.lottery)) }
            is Act.ProcessThenHang -> { drawn.putIfAbsent(key, a.lottery); Thread.sleep(a.hangMs); runCatching { reply(x, 200, drawJson(a.lottery)) } }
        }
    }

    override fun close() { server.stop(0); pool.shutdownNow() }
}
