package com.onyxnotes.cloud

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Minimal HTTP for the cloud APIs (no extra libraries). */
internal object Http {
    class Response(val code: Int, val body: String, val headers: Map<String, List<String>>) {
        val ok get() = code in 200..299
        fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
        fun json() = org.json.JSONObject(body.ifBlank { "{}" })
    }

    class HttpError(val code: Int, val body: String, what: String) : IOException("$what failed (HTTP $code): ${shorten(body)}")

    private fun shorten(s: String) = runCatching { org.json.JSONObject(s) }.getOrNull()?.let { j ->
        j.optJSONObject("error")?.optString("message")?.takeIf { it.isNotEmpty() }
            ?: j.optString("error_description").takeIf { it.isNotEmpty() }
            ?: j.optString("error").takeIf { it.isNotEmpty() }
    } ?: s.take(200)

    fun form(vararg pairs: Pair<String, String?>): ByteArray = pairs.filter { it.second != null }
        .joinToString("&") { (k, v) -> URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8") }.toByteArray()

    fun request(
        method: String, url: String, headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null, bodyOffset: Int = 0, bodyLength: Int = body?.size ?: 0,
    ): Response {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 30_000
            c.readTimeout = 120_000
            c.instanceFollowRedirects = false
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.doOutput = true
                // Stream only big upload chunks: in streaming mode Java's client drops the error
                // text of a 401 (e.g. "The OAuth client was not found"), which users need to see.
                if (bodyLength > 256 * 1024) c.setFixedLengthStreamingMode(bodyLength)
                c.outputStream.use { it.write(body, bodyOffset, bodyLength) }
            } else if (method == "POST" || method == "PUT") {
                c.doOutput = true
                c.setFixedLengthStreamingMode(0)
                c.outputStream.close()
            }
            val code = c.responseCode
            val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().decodeToString() } ?: ""
            val headers = HashMap<String, List<String>>()
            for ((k, v) in c.headerFields) { @Suppress("SENSELESS_COMPARISON") if (k != null) headers[k] = v }
            return Response(code, text, headers)
        } finally {
            c.disconnect()
        }
    }
}
