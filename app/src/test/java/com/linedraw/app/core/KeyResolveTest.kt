package com.linedraw.app.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class KeyResolveTest {
    private class Chain(val hops: Map<String, HttpResponse>) : HttpClient {
        val visited = mutableListOf<HttpRequest>()
        override suspend fun execute(request: HttpRequest): HttpResponse {
            visited += request
            return hops[request.url] ?: throw IOException("no route ${request.url}")
        }
    }

    private fun redirect(to: String) = HttpResponse(302, mapOf("location" to to), "")

    @Test fun bareKeyAndDirectLinksNeedNoNetwork() {
        assertEquals(KEY1, CouponKeys.parseLocal(KEY1)!!.key)
        assertEquals(KEY1, CouponKeys.parseLocal("  $KEY1\n")!!.key)
        val liff = CouponKeys.parseLocal("https://liff.line.me/1654883387-DxN9w07M/c/$KEY1?x=1")!!
        assertEquals(KEY1, liff.key); assertEquals("1654883387-DxN9w07M", liff.appId)
        assertEquals("coupon:1654883387-DxN9w07M:$KEY1", liff.recordKey)
        assertEquals(KEY1, CouponKeys.parseLocal("liff.line.me/1654883387-DxN9w07M/c/$KEY1")!!.key)
        assertEquals(KEY1, CouponKeys.parseLocal("https://line.me/R/app/x/c/$KEY1")!!.key)
        // liff.state 被編碼進查詢字串
        assertEquals(KEY1, CouponKeys.parseLocal("https://liff.line.me/?liff.state=%2Fc%2F$KEY1")!!.key)
    }

    @Test fun shortLinksAndGarbageAreNotLocal() {
        assertNull(CouponKeys.parseLocal("https://lin.ee/SqIrVmW"))
        assertNull(CouponKeys.parseLocal("lin.ee/SqIrVmW"))
        assertNull(CouponKeys.parseLocal("https://evil.test/c/$KEY1"))
        assertNull(CouponKeys.parseLocal("https://liff.line.me.evil.test/a/c/$KEY1"))
        assertNull(CouponKeys.parseLocal("tooshort"))
        assertNull(CouponKeys.parseLocal(""))
    }

    @Test fun shortLinkFollowsRedirectsWithMozillaUserAgent() = runBlocking {
        val http = Chain(mapOf(
            "https://lin.ee/abc" to redirect("https://liff.line.me/1654883387-DxN9w07M/c/$KEY1"),
        ))
        val r = CouponKeys.resolve(http, "https://lin.ee/abc")
        assertEquals(KEY1, r.key); assertEquals(1, http.visited.size)
        assertEquals("Mozilla/5.0", http.visited[0].headers["User-Agent"]); assertEquals("GET", http.visited[0].method)
        assertFalse(http.visited[0].followRedirects)
    }

    @Test fun multiHopWithEncodedLiffStateIsDecoded() = runBlocking {
        val http = Chain(mapOf(
            "https://lin.ee/abc" to redirect("https://liff.line.me/1654883387-DxN9w07M"),
            "https://liff.line.me/1654883387-DxN9w07M" to redirect("https://access.line.me/oauth2/v2.1/authorize?liff.state=%2Fc%2F$KEY2&x=1"),
            "https://access.line.me/oauth2/v2.1/authorize?liff.state=%2Fc%2F$KEY2&x=1" to HttpResponse(200, emptyMap(), "<html/>")
        ))
        assertEquals(KEY2, CouponKeys.resolve(http, "https://lin.ee/abc").key)
    }

    @Test fun relativeRedirectsAreResolved() = runBlocking {
        val http = Chain(mapOf(
            "https://lin.ee/abc" to redirect("/next"),
            "https://lin.ee/next" to redirect("https://liff.line.me/1654883387-DxN9w07M/c/$KEY1")
        ))
        assertEquals(KEY1, CouponKeys.resolve(http, "lin.ee/abc").key)
    }

    @Test fun tooManyRedirectsFail() = runBlocking {
        val hops = (0..20).associate { "https://lin.ee/h$it" to redirect("https://lin.ee/h${it + 1}") }
        val e = runCatching { CouponKeys.resolve(Chain(hops), "https://lin.ee/h0") }.exceptionOrNull()
        assertTrue(e is KeyResolveException); assertTrue(e!!.message!!.contains("次數過多"))
    }

    @Test fun redirectToForeignHostFails() = runBlocking {
        val e = runCatching { CouponKeys.resolve(Chain(mapOf("https://lin.ee/abc" to redirect("https://evil.test/c/$KEY1"))), "https://lin.ee/abc") }.exceptionOrNull()
        assertTrue(e is KeyResolveException)
    }

    @Test fun pageWithoutKeyFails() = runBlocking {
        val e = runCatching { CouponKeys.resolve(Chain(mapOf("https://lin.ee/abc" to HttpResponse(200, emptyMap(), "<html/>"))), "https://lin.ee/abc") }.exceptionOrNull()
        assertTrue(e is KeyResolveException)
    }

    @Test fun networkFailureIsReported() = runBlocking {
        val e = runCatching { CouponKeys.resolve(Chain(emptyMap()), "https://lin.ee/abc") }.exceptionOrNull()
        assertTrue(e is KeyResolveException)
    }

    @Test fun nonLineInputIsRejectedWithoutNetwork() = runBlocking {
        val http = Chain(emptyMap())
        assertTrue(runCatching { CouponKeys.resolve(http, "https://example.com/x") }.exceptionOrNull() is KeyResolveException)
        assertTrue(http.visited.isEmpty())
    }
}
