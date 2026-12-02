package com.clarity.app

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

/**
 * 同源代理：WebView 请求 https://appassets.androidplatform.net/__ctl/127.0.0.1:9090/xxx
 * 由这里转发到本机控制器，绕开 CORS / 混合内容 / 私有网络限制，不再退回 su + curl。
 * 非 GET 的请求体放在 X-Clarity-Body 头里（WebView 拦截拿不到 body）。
 */
object CtlProxy {
    private val LOCAL = setOf("127.0.0.1", "localhost", "[::1]", "::1")

    fun handle(req: WebResourceRequest): WebResourceResponse {
        val u: Uri = req.url
        val rest = (u.encodedPath ?: "").removePrefix("/__ctl/")
        val slash = rest.indexOf('/')
        val hostPort = if (slash < 0) rest else rest.substring(0, slash)
        val path = if (slash < 0) "/" else rest.substring(slash)
        val host = if (hostPort.startsWith("[")) hostPort.substringBefore("]") + "]" else hostPort.substringBefore(':')
        if (host !in LOCAL) return plain(403, "Forbidden", "{\"message\":\"forbidden\"}")
        val target = "http://$hostPort$path" + (u.encodedQuery?.let { "?$it" } ?: "")
        val method = (req.method ?: "GET").uppercase()
        return try {
            val c = URL(target).openConnection(Proxy.NO_PROXY) as HttpURLConnection
            setMethod(c, method)
            c.connectTimeout = 3000
            c.readTimeout = 35000
            c.useCaches = false
            c.instanceFollowRedirects = false
            var body: ByteArray? = null
            for ((k, v) in req.requestHeaders) {
                when (k.lowercase()) {
                    "authorization", "content-type", "accept" -> c.setRequestProperty(k, v)
                    "x-clarity-body" -> body = Uri.decode(v).toByteArray(Charsets.UTF_8)
                }
            }
            if (body != null) {
                c.doOutput = true
                if (c.getRequestProperty("Content-Type") == null) c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(body!!.size)
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            val stream: InputStream = (if (code >= 400) c.errorStream else c.inputStream) ?: ByteArrayInputStream(ByteArray(0))
            val type = c.contentType ?: "application/json"
            val mime = type.substringBefore(';').trim().ifEmpty { "application/json" }
            val wrapped = object : FilterInputStream(stream) {
                override fun close() { try { super.close() } finally { c.disconnect() } }
            }
            WebResourceResponse(mime, "utf-8", code, c.responseMessage?.takeIf { it.isNotBlank() } ?: reason(code),
                mapOf("Cache-Control" to "no-store"), wrapped)
        } catch (e: Exception) {
            plain(502, "Bad Gateway", "{\"message\":\"controller unreachable\"}")
        }
    }

    /** HttpURLConnection 不认 PATCH：先正常设置，不行就反射写 method 字段。 */
    private fun setMethod(c: HttpURLConnection, m: String) {
        try { c.requestMethod = m; return } catch (_: Exception) { }
        try {
            val f = HttpURLConnection::class.java.getDeclaredField("method")
            f.isAccessible = true
            f.set(c, m)
        } catch (_: Exception) { }
        // okhttp 包装类可能有自己的委托对象
        try {
            val d = c.javaClass.getDeclaredField("delegate").apply { isAccessible = true }.get(c)
            if (d is HttpURLConnection) {
                val f = HttpURLConnection::class.java.getDeclaredField("method")
                f.isAccessible = true
                f.set(d, m)
            }
        } catch (_: Exception) { }
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"
        404 -> "Not Found"; 503 -> "Service Unavailable"; 504 -> "Gateway Timeout"; else -> "Status"
    }

    private fun plain(code: Int, reason: String, body: String) =
        WebResourceResponse("application/json", "utf-8", code, reason, mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(body.toByteArray()))
}
