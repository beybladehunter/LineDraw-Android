package com.linedraw.app.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64

class ProtocolTest {
    private class RecordingHttp(val responder: (HttpRequest) -> HttpResponse) : HttpClient {
        val requests = mutableListOf<HttpRequest>()
        override suspend fun execute(request: HttpRequest): HttpResponse { requests += request; return responder(request) }
    }

    // ── PKCE ──
    @Test fun pkceMatchesRfc7636Vector() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", Pkce.challengeFor("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
    }

    @Test fun pkceSessionShape() {
        val s = Pkce.create()
        // 48 位元組 → 64 個 base64url 字元；16 位元組 → 22 個。沒有 padding。
        assertEquals(64, s.verifier.length)
        assertEquals(22, s.state.length)
        assertTrue(s.verifier.matches(Regex("[A-Za-z0-9_-]+")))
        assertTrue(s.state.matches(Regex("[A-Za-z0-9_-]+")))
        val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(s.verifier.toByteArray()))
        assertEquals(expected, s.challenge)
        assertEquals(43, s.challenge.length)
        assertNotEquals(Pkce.create().verifier, s.verifier)
    }

    @Test fun pkceSessionToStringNeverPrintsVerifier() {
        val s = Pkce.create()
        assertFalse(s.toString().contains(s.verifier))
        assertFalse(s.toString().contains(s.challenge))
    }

    // ── 授權網址 ──
    @Test fun authorizeUrlHasExactParametersInSpecOrderAndNoNonce() {
        val session = PkceSession("VERIFIER", "CHALLENGE", "STATE")
        val url = LineAuth(RecordingHttp { error("不應連線") }).authorizeUrl(session)
        assertTrue(url.startsWith("https://access.line.me/oauth2/v2.1/authorize?"))
        val expected = "https://access.line.me/oauth2/v2.1/authorize?app_id=1654883387-DxN9w07M&client_id=1654883387&scope=openid%20profile" +
            "&state=STATE&response_type=code&code_challenge_method=S256&code_challenge=CHALLENGE&liff_sdk_version=2.31.1&type=L" +
            "&redirect_uri=https%3A%2F%2Fcoupon.line-apps.com%2Fliff%2F%3Fliff.state%3D%252Fc%252F01M8XYTGFHB9CY3A6K81EQ8YWC"
        assertEquals(expected, url)
        assertFalse(url.contains("nonce"))
        val q = LineAuth.queryOf(url)
        assertEquals(LineConst.REDIRECT_URI, q["redirect_uri"])
        assertEquals(listOf("app_id", "client_id", "scope", "state", "response_type", "code_challenge_method", "code_challenge", "liff_sdk_version", "type", "redirect_uri"), q.keys.toList())
    }

    @Test fun authorizeEndpointsAreInjectable() {
        val auth = LineAuth(RecordingHttp { error("x") }, LineEndpoints(authorizeUrl = "http://127.0.0.1:1/authorize"))
        assertTrue(auth.authorizeUrl(PkceSession("v", "c", "s")).startsWith("http://127.0.0.1:1/authorize?app_id="))
    }

    // ── 攔截導回 ──
    private val session = PkceSession("V", "C", "STATE123")
    private val auth = LineAuth(RecordingHttp { error("x") })
    private val redirectBase = "https://coupon.line-apps.com/liff/"

    @Test fun redirectWithMatchingStateYieldsCode() {
        val r = auth.parseRedirect("$redirectBase?liff.state=%2Fc%2FX&code=ABCDEF123&state=STATE123", session)
        assertEquals(RedirectResult.Code("ABCDEF123"), r)
    }

    @Test fun redirectWithWrongStateIsRejected() {
        assertEquals(RedirectResult.StateMismatch, auth.parseRedirect("$redirectBase?code=ABC&state=OTHER", session))
        assertEquals(RedirectResult.StateMismatch, auth.parseRedirect("$redirectBase?code=ABC", session))
    }

    @Test fun redirectWithErrorIsReported() {
        val r = auth.parseRedirect("$redirectBase?error=access_denied&error_description=user%20cancelled&state=STATE123", session)
        assertEquals(RedirectResult.Error("access_denied", "user cancelled"), r)
    }

    @Test fun unrelatedUrlsAreNotRedirects() {
        assertEquals(RedirectResult.NotRedirect, auth.parseRedirect("https://access.line.me/oauth2/v2.1/authorize?x=1", session))
        assertFalse(auth.isRedirect("https://coupon.line-apps.com.evil.test/liff/?code=1"))
        assertFalse(auth.isRedirect("https://coupon.line-apps.com/other/"))
        assertTrue(auth.isRedirect("https://coupon.line-apps.com/liff/?code=1"))
    }

    @Test fun codeIsNeverPrintedByToString() {
        assertFalse(RedirectResult.Code("SECRETCODE123456").toString().contains("SECRETCODE123456"))
    }

    // ── 換 token ──
    @Test fun tokenExchangeSendsExactFormFieldsWithAsymmetricAppId() = runBlocking {
        val jwt = fakeJwt("Usub", 2_000_000_000L, 1_999_996_400L, "小明", "https://p/x.png")
        val http = RecordingHttp { HttpResponse(200, emptyMap(), "{\"access_token\":\"AT\",\"refresh_token\":\"RT\",\"expires_in\":43200,\"id_token\":\"$jwt\"}") }
        val session = PkceSession("VER123", "CHAL", "ST")
        val res = LineAuth(http).exchange("CODE9", session)
        val req = http.requests.single()
        assertEquals("POST", req.method)
        assertEquals("https://api.line.me/oauth2/v2.1/token", req.url)
        assertEquals("application/x-www-form-urlencoded;charset=UTF-8", req.headers["Content-Type"])
        val body = String(req.body!!)
        val fields = body.split("&").map { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8") }
        assertEquals(listOf("grant_type", "client_id", "appId", "code", "code_verifier", "redirect_uri", "id_token_key_type"), fields.map { it.first })
        val m = fields.toMap()
        assertEquals("authorization_code", m["grant_type"]); assertEquals("1654883387", m["client_id"])
        assertEquals("1654883387-DxN9w07M", m["appId"]); assertEquals("CODE9", m["code"]); assertEquals("VER123", m["code_verifier"])
        assertEquals(LineConst.REDIRECT_URI, m["redirect_uri"]); assertEquals("JWK", m["id_token_key_type"])
        assertFalse("不可有小寫 app_id", fields.any { it.first == "app_id" })
        assertEquals(jwt, res.idToken)
        assertEquals("Usub", res.claims.sub); assertEquals(2_000_000_000L, res.claims.exp); assertEquals(2_000_000_000_000L, res.claims.expiresAtMs)
        assertEquals("小明", res.claims.name); assertEquals("https://p/x.png", res.claims.picture)
        // 不保存 access_token／refresh_token
        assertFalse(res.toString().contains("AT")); assertFalse(res.toString().contains(jwt))
    }

    @Test fun tokenExchangeFailuresAreExplained() = runBlocking {
        val e1 = runCatching { LineAuth(RecordingHttp { HttpResponse(400, emptyMap(), "{\"error\":\"invalid_grant\"}") }).exchange("c", session) }.exceptionOrNull() as LoginException
        assertEquals(400, e1.httpStatus); assertTrue(e1.message!!.contains("invalid_grant"))
        val e2 = runCatching { LineAuth(RecordingHttp { HttpResponse(200, emptyMap(), "{\"access_token\":\"x\"}") }).exchange("c", session) }.exceptionOrNull() as LoginException
        assertTrue(e2.message!!.contains("id_token"))
        val e3 = runCatching { LineAuth(RecordingHttp { throw IOException("offline") }).exchange("c", session) }.exceptionOrNull() as LoginException
        assertTrue(e3.message!!.contains("offline"))
    }

    // ── JWT ──
    @Test fun jwtClaimsAreParsedIncludingExp() {
        val c = Jwt.parse(fakeJwt("Uabc", 1_900_000_000L, 1_899_996_400L, "Ann", null))
        assertEquals("Uabc", c.sub); assertEquals(1_900_000_000L, c.exp); assertEquals(1_899_996_400L, c.iat); assertEquals("Ann", c.name); assertNull(c.picture)
        assertEquals(3600L, c.exp - c.iat!!)
    }

    @Test fun malformedJwtIsRejected() {
        for (bad in listOf("", "abc", "a.b.c", "a." + b64("[]") + ".c", "a." + b64("{\"sub\":\"x\"}") + ".c", "a." + b64("{\"exp\":1}") + ".c"))
            assertTrue("應拒絕：$bad", runCatching { Jwt.parse(bad) }.exceptionOrNull() is LoginException)
    }

    // ── 優惠券 API ──
    @Test fun couponApiSendsBearerIdTokenAndEmptyBodyOnDraw() = runBlocking {
        val http = RecordingHttp { HttpResponse(200, mapOf("date" to "Thu, 11 Dec 2026 06:00:00 GMT"), statusJson("WON")) }
        val api = CouponApi(http, LineEndpoints(couponBase = "https://fake"))
        api.status(KEY1, "IDTOKEN")
        api.draw(KEY1, "IDTOKEN")
        val (get, post) = http.requests
        assertEquals("https://fake/api/v2/coupon/$KEY1", get.url); assertEquals("GET", get.method); assertNull(get.body)
        assertEquals("Bearer IDTOKEN", get.headers["Authorization"]); assertEquals("application/json", get.headers["Accept"])
        assertEquals("https://fake/api/v2/coupon/$KEY1/draw?shouldEnsureFriend=true&insightParam=", post.url)
        assertEquals("POST", post.method)
        assertNotNull("POST 必須帶 body（空），否則 Akamai 回 411", post.body); assertEquals(0, post.body!!.size)
    }

    @Test fun couponApiRejectsMalformedKeys() = runBlocking {
        val api = CouponApi(RecordingHttp { error("x") })
        for (bad in listOf("", "short", "a/b".padEnd(26, 'x'), "../" + "A".repeat(30), "A".repeat(41)))
            assertTrue(runCatching { api.status(bad, "t") }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun couponStatusParsingFollowsSpec() {
        val s = CouponStatus.from(Json.parseObject(statusJson(null))!!)
        assertEquals("測試活動", s.title); assertEquals(true, s.isLottery); assertEquals(1L, s.maxTicketPerUser); assertEquals("測試店", s.botName)
        assertNull(s.lotteryStatus); assertFalse(s.alreadyHasResult)
        assertFalse(CouponStatus.from(Json.parseObject(statusJson("PENDING"))!!).alreadyHasResult)
        for (st in listOf("WON", "LOST", "REVIEW", "SOMETHING"))
            assertTrue(CouponStatus.from(Json.parseObject(statusJson(st))!!).alreadyHasResult)
        assertEquals("WON", CouponStatus.from(Json.parseObject(statusJson("won"))!!).lotteryStatus)
    }

    @Test fun drawOutcomeParsing() {
        assertEquals(DrawOutcome("WON", "T-1"), DrawOutcome.from(Json.parseObject(drawJson("WON"))!!))
        assertEquals("REVIEW", DrawOutcome.from(Json.parseObject("{}")!!).lotteryStatus)
    }

    @Test fun networkErrorsBecomeStatusZero() = runBlocking {
        val api = CouponApi(RecordingHttp { throw java.net.SocketTimeoutException("timeout") })
        val r = api.draw(KEY1, "t")
        assertTrue(r.isNetworkError); assertTrue("逾時後不確定有沒有被處理", r.maybeProcessed)
        val api2 = CouponApi(RecordingHttp { throw java.net.UnknownHostException("dns") })
        assertFalse("DNS 失敗可確定沒送出", api2.draw(KEY1, "t").maybeProcessed)
    }

    // ── JSON ──
    @Test fun jsonRoundTripAndEscapes() {
        val v = linkedMapOf("a" to "中文\"引號\"\n\t\\", "n" to 12L, "d" to 1.5, "b" to true, "z" to null, "l" to listOf(1L, "x", mapOf("k" to "v")))
        val back = Json.parseObject(Json.stringify(v))!!
        assertEquals(v["a"], back["a"]); assertEquals(12L, back["n"]); assertEquals(1.5, back["d"]); assertEquals(true, back["b"]); assertNull(back["z"])
        assertEquals(listOf(1L, "x", mapOf("k" to "v")), back["l"])
        assertEquals("é", Json.parseObject("{\"x\":\"\\u00e9\"}")!!["x"])
        assertNull(Json.parseObject("{bad"))
        assertNull(Json.parseObject("[1]"))
    }
}
