package io.github.neutronlyrichook

import android.util.Base64
import java.io.Closeable
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/**
 * Minimal HTTP / crypto helpers for the comment-page platform clients.
 *
 * Reuses [AiHttpTransport.openHttpExchange] so cleartext `http://` endpoints (Kugou) keep working
 * inside host apps whose NetworkSecurityPolicy blocks plain `HttpURLConnection("http://...")`.
 */
internal object CommentHttp {
    internal class RawResponse(
        val code: Int,
        val headers: Map<String, List<String>>,
        val body: ByteArray
    ) {
        fun text(): String = String(body, Charsets.UTF_8)
        fun headerValues(name: String): List<String> = headers[name.lowercase()].orEmpty()
        val isSuccessful: Boolean get() = code in 200..299
    }

    fun request(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        contentType: String? = null,
        connectTimeoutMs: Int = 12_000,
        readTimeoutMs: Int = 20_000,
        activeHandleRef: AtomicReference<Closeable?>? = null
    ): RawResponse {
        val merged = LinkedHashMap<String, String>()
        merged["Accept-Encoding"] = "gzip"
        merged["Accept"] = "application/json, text/plain, */*"
        merged.putAll(headers)
        if (contentType != null && merged.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
            merged["Content-Type"] = contentType
        }
        AiHttpTransport.openHttpExchange(
            urlStr = url,
            method = method,
            headers = merged,
            bodyBytes = body,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            followRedirects = true,
            activeHandleRef = activeHandleRef
        ).use { resp ->
            val bytes = resp.bodyStream.readBytes()
            return RawResponse(resp.code, resp.headers, bytes)
        }
    }

    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    fun buildQuery(params: Map<String, String>): String =
        params.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }

    fun buildForm(params: Map<String, String>): String = buildQuery(params)

    fun md5Hex(input: String): String = md5Hex(input.toByteArray(Charsets.UTF_8))

    fun md5Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    fun md5Base64NoWrap(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        return Base64.encodeToString(digest, Base64.NO_WRAP)
    }

    fun base64NoWrap(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
}
