package com.linedraw.app.core

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** [body] 為 null＝沒有 body；為空陣列＝空 body（POST 會送 `Content-Length: 0`）。 */
class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
    val timeoutMs: Long = 15_000,
    val followRedirects: Boolean = false
) {
    override fun toString() = "$method ${Mask.text(url)}"
}

/** 標頭名稱一律小寫。 */
class HttpResponse(val status: Int, val headers: Map<String, String>, val body: String) {
    fun header(name: String): String? = headers[name.lowercase()]
}

/** 網路層介面。網路錯誤（逾時、斷線、DNS）一律丟 [IOException]。 */
interface HttpClient {
    @Throws(IOException::class)
    suspend fun execute(request: HttpRequest): HttpResponse
}

class OkHttpTransport(
    private val base: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build(),
    private val userAgent: String? = null
) : HttpClient {
    override suspend fun execute(request: HttpRequest): HttpResponse = suspendCancellableCoroutine { cont ->
        val builder = Request.Builder().url(request.url)
        request.headers.forEach { (k, v) -> builder.header(k, v) }
        if (userAgent != null && request.headers.keys.none { it.equals("User-Agent", true) }) builder.header("User-Agent", userAgent)
        val contentType = request.headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value
        val body = request.body?.toRequestBody(contentType?.toMediaType())
        builder.method(request.method, body)
        val client = base.newBuilder()
            .callTimeout(request.timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(request.timeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(request.followRedirects).followSslRedirects(request.followRedirects).build()
        val call = client.newCall(builder.build())
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                response.use { r ->
                    try {
                        val text = r.body?.string().orEmpty()
                        val headers = HashMap<String, String>()
                        for (name in r.headers.names()) headers[name.lowercase()] = r.headers[name].orEmpty()
                        cont.resume(HttpResponse(r.code, headers, text))
                    } catch (e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }
                }
            }
        })
    }
}
