package io.github.neutronlyrichook

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

internal object AiHttpTransport {
    internal fun normalizeEndpointUrl(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        if (t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)) {
            return t
        }
        val hostPart = t.substringBefore('/').lowercase(Locale.ROOT)
        val isLocalOrPort = hostPart.startsWith("localhost") ||
            hostPart.startsWith("127.") ||
            hostPart.startsWith("10.") ||
            hostPart.startsWith("192.168.") ||
            hostPart.startsWith("[::1]") ||
            Regex("""^172\.(1[6-9]|2\d|3[0-1])\.""").containsMatchIn(hostPart) ||
            Regex(""":\d+$""").containsMatchIn(hostPart)
        return (if (isLocalOrPort) "http://" else "https://") + t
    }

    internal class HttpResponseHandle(
        val code: Int,
        val headers: Map<String, List<String>>,
        val bodyStream: InputStream,
        private val closer: Closeable
    ) : Closeable {
        val contentType: String
            get() = header("content-type").orEmpty()

        fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]?.firstOrNull()

        fun headers(name: String): List<String> = headers[name.lowercase(Locale.ROOT)].orEmpty()

        override fun close() {
            runCatching { bodyStream.close() }
            runCatching { closer.close() }
        }
    }

    private fun readAsciiHeaderLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (out.size() == 0) null else out.toString(StandardCharsets.ISO_8859_1.name()).trimEnd('\r')
            }
            if (b == '\n'.code) {
                return out.toString(StandardCharsets.ISO_8859_1.name()).trimEnd('\r')
            }
            if (out.size() > 65_536) {
                throw IOException("HTTP header line too long")
            }
            out.write(b)
        }
    }

    private class FixedLengthInputStream(
        private val source: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = source.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            if (len == 0) return 0
            val cap = minOf(len.toLong(), remaining).toInt()
            val n = source.read(b, off, cap)
            if (n > 0) remaining -= n
            return n
        }
    }

    private class ChunkedInputStream(
        private val source: BufferedInputStream
    ) : InputStream() {
        private val singleBuf = ByteArray(1)
        private var chunkRemaining = 0L
        private var firstChunk = true
        private var eof = false

        private fun advanceChunk(): Boolean {
            if (eof) return false
            if (!firstChunk) {
                val crlf = readAsciiHeaderLine(source)
                if (crlf == null) {
                    eof = true
                    return false
                }
            }
            firstChunk = false
            while (true) {
                val sizeLine = readAsciiHeaderLine(source) ?: run {
                    eof = true
                    return false
                }
                val hex = sizeLine.substringBefore(';').trim()
                if (hex.isEmpty()) continue
                val size = hex.toLongOrNull(16)
                    ?: throw IOException("Invalid HTTP chunk size: $sizeLine")
                if (size == 0L) {
                    while (true) {
                        val trailer = readAsciiHeaderLine(source) ?: break
                        if (trailer.isEmpty()) break
                    }
                    eof = true
                    return false
                }
                chunkRemaining = size
                return true
            }
        }

        override fun read(): Int {
            val n = read(singleBuf, 0, 1)
            return if (n == 1) singleBuf[0].toInt() and 0xFF else -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (eof) return -1
            if (len == 0) return 0
            if (chunkRemaining <= 0L && !advanceChunk()) return -1
            val cap = minOf(len.toLong(), chunkRemaining).toInt()
            val n = source.read(b, off, cap)
            if (n == -1) {
                eof = true
                return -1
            }
            chunkRemaining -= n
            return n
        }
    }

    /**
     * Unified HTTP client used by LyricAiTranslator so cleartext `http://` works inside host apps
     * whose `targetSdk >= 28` NetworkSecurityPolicy forbids `HttpURLConnection("http://...")`.
     */
    internal fun openHttpExchange(
        urlStr: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        bodyBytes: ByteArray? = null,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 30_000,
        followRedirects: Boolean = true,
        activeHandleRef: AtomicReference<Closeable?>? = null
    ): HttpResponseHandle {
        var currentUrlStr = urlStr
        var currentMethod = method.uppercase(Locale.ROOT)
        var currentBody = bodyBytes
        var currentHeaders = LinkedHashMap<String, String>(headers)
        var redirects = 0

        while (true) {
            val url = URL(currentUrlStr)
            val scheme = url.protocol.lowercase(Locale.ROOT)
            val resp = when (scheme) {
                "http" -> openCleartextSocketExchange(
                    url = url,
                    method = currentMethod,
                    headers = currentHeaders,
                    bodyBytes = currentBody,
                    connectTimeoutMs = connectTimeoutMs,
                    readTimeoutMs = readTimeoutMs,
                    activeHandleRef = activeHandleRef
                )
                "https" -> openHttpsUrlConnectionExchange(
                    url = url,
                    method = currentMethod,
                    headers = currentHeaders,
                    bodyBytes = currentBody,
                    connectTimeoutMs = connectTimeoutMs,
                    readTimeoutMs = readTimeoutMs,
                    activeHandleRef = activeHandleRef
                )
                else -> throw IOException("Unsupported URL scheme: $scheme")
            }

            if (followRedirects && resp.code in intArrayOf(301, 302, 303, 307, 308) && redirects < 5) {
                val location = resp.header("location")
                if (!location.isNullOrBlank()) {
                    val nextUrl = URL(url, location)
                    val nextScheme = nextUrl.protocol.lowercase(Locale.ROOT)
                    if (nextScheme == "http" || nextScheme == "https") {
                        redirects++
                        val sameOrigin = nextScheme == scheme &&
                            nextUrl.host.equals(url.host, ignoreCase = true) &&
                            (if (nextUrl.port > 0) nextUrl.port else nextUrl.defaultPort) ==
                            (if (url.port > 0) url.port else url.defaultPort)
                        if (!sameOrigin) {
                            val keysToDrop = currentHeaders.keys.filter {
                                it.equals("authorization", ignoreCase = true) ||
                                    it.equals("cookie", ignoreCase = true)
                            }
                            keysToDrop.forEach { currentHeaders.remove(it) }
                        }
                        if (resp.code in intArrayOf(301, 302, 303) && currentMethod == "POST") {
                            currentMethod = "GET"
                            currentBody = null
                            val typeKeys = currentHeaders.keys.filter {
                                it.equals("content-type", ignoreCase = true) ||
                                    it.equals("content-length", ignoreCase = true)
                            }
                            typeKeys.forEach { currentHeaders.remove(it) }
                        }
                        resp.close()
                        currentUrlStr = nextUrl.toString()
                        continue
                    }
                }
            }
            return resp
        }
    }

    private fun openCleartextSocketExchange(
        url: URL,
        method: String,
        headers: Map<String, String>,
        bodyBytes: ByteArray?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        activeHandleRef: AtomicReference<Closeable?>?
    ): HttpResponseHandle {
        val rawHost = url.host.takeIf { it.isNotBlank() }
            ?: throw IOException("URL 缺少主机名: $url")
        val connectHost = rawHost.removeSurrounding("[", "]")
        val port = if (url.port > 0) url.port else 80
        val sock = Socket()
        val handleCloser = Closeable { runCatching { sock.close() } }
        activeHandleRef?.set(handleCloser)

        try {
            sock.connect(InetSocketAddress(connectHost, port), connectTimeoutMs)
            sock.soTimeout = readTimeoutMs

            val path = url.path.takeIf { it.isNotEmpty() } ?: "/"
            val target = if (url.query != null) "$path?${url.query}" else path
            val hostHeader = if (port != 80) "$rawHost:$port" else rawHost

            val reqSb = StringBuilder(512)
            reqSb.append(method).append(' ').append(target).append(" HTTP/1.1\r\n")
            reqSb.append("Host: ").append(hostHeader).append("\r\n")
            reqSb.append("Connection: close\r\n")
            var hasAcceptEncoding = false
            for ((k, v) in headers) {
                val ck = k.replace("\r", "").replace("\n", "").trim()
                if (ck.isEmpty()) continue
                if (ck.equals("host", ignoreCase = true) ||
                    ck.equals("connection", ignoreCase = true) ||
                    ck.equals("content-length", ignoreCase = true)
                ) {
                    continue
                }
                if (ck.equals("accept-encoding", ignoreCase = true)) hasAcceptEncoding = true
                val cv = v.replace("\r", "").replace("\n", "")
                reqSb.append(ck).append(": ").append(cv).append("\r\n")
            }
            if (!hasAcceptEncoding) {
                reqSb.append("Accept-Encoding: identity\r\n")
            }
            if (bodyBytes != null) {
                reqSb.append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            }
            reqSb.append("\r\n")

            val out = sock.getOutputStream()
            out.write(reqSb.toString().toByteArray(StandardCharsets.ISO_8859_1))
            if (bodyBytes != null && bodyBytes.isNotEmpty()) {
                out.write(bodyBytes)
            }
            out.flush()

            val bufIn = BufferedInputStream(sock.getInputStream(), 8192)
            var statusCode: Int
            var respHeaders: LinkedHashMap<String, MutableList<String>>
            while (true) {
                var statusLine = readAsciiHeaderLine(bufIn)
                    ?: throw IOException("服务端未返回 HTTP 响应 ($hostHeader)")
                while (statusLine.isEmpty()) {
                    statusLine = readAsciiHeaderLine(bufIn)
                        ?: throw IOException("服务端未返回 HTTP 状态行 ($hostHeader)")
                }
                val parts = statusLine.split(' ', limit = 3)
                statusCode = parts.getOrNull(1)?.toIntOrNull()
                    ?: throw IOException("无效的 HTTP 状态行: $statusLine")
                respHeaders = LinkedHashMap()
                while (true) {
                    val line = readAsciiHeaderLine(bufIn) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                        val value = line.substring(colon + 1).trim()
                        respHeaders.getOrPut(name) { ArrayList(2) }.add(value)
                    }
                }
                if (statusCode in 100..199 && statusCode != 101) {
                    continue
                }
                break
            }

            val transferEncoding = respHeaders["transfer-encoding"]?.joinToString(",")?.lowercase(Locale.ROOT).orEmpty()
            val contentLength = respHeaders["content-length"]?.firstOrNull()?.toLongOrNull() ?: -1L
            val contentEncoding = respHeaders["content-encoding"]?.firstOrNull()?.lowercase(Locale.ROOT).orEmpty()

            val rawBodyStream: InputStream = when {
                method == "HEAD" || statusCode == 204 || statusCode == 304 -> ByteArrayInputStream(ByteArray(0))
                transferEncoding.contains("chunked") -> ChunkedInputStream(bufIn)
                contentLength >= 0L -> FixedLengthInputStream(bufIn, contentLength)
                else -> bufIn
            }
            val finalStream: InputStream = if (
                rawBodyStream !is ByteArrayInputStream &&
                (contentEncoding == "gzip" || contentEncoding == "x-gzip")
            ) {
                GZIPInputStream(rawBodyStream)
            } else {
                rawBodyStream
            }

            return HttpResponseHandle(
                code = statusCode,
                headers = respHeaders,
                bodyStream = finalStream,
                closer = Closeable {
                    activeHandleRef?.compareAndSet(handleCloser, null)
                    handleCloser.close()
                }
            )
        } catch (t: Throwable) {
            activeHandleRef?.compareAndSet(handleCloser, null)
            handleCloser.close()
            throw t
        }
    }

    private fun openHttpsUrlConnectionExchange(
        url: URL,
        method: String,
        headers: Map<String, String>,
        bodyBytes: ByteArray?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        activeHandleRef: AtomicReference<Closeable?>?
    ): HttpResponseHandle {
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            for ((k, v) in headers) {
                setRequestProperty(k, v)
            }
            if (bodyBytes != null) {
                doOutput = true
            }
        }
        val handleCloser = Closeable { runCatching { conn.disconnect() } }
        activeHandleRef?.set(handleCloser)

        try {
            if (bodyBytes != null) {
                conn.outputStream.use { os -> os.write(bodyBytes) }
            }
            val code = conn.responseCode
            val rawStream = if (code in 200..299) {
                conn.inputStream ?: ByteArrayInputStream(ByteArray(0))
            } else {
                conn.errorStream ?: ByteArrayInputStream(ByteArray(0))
            }
            val respHeaders = LinkedHashMap<String, MutableList<String>>()
            for ((k, list) in conn.headerFields) {
                if (!k.isNullOrBlank() && list != null) {
                    respHeaders[k.lowercase(Locale.ROOT)] = ArrayList(list)
                }
            }
            val contentEncoding = respHeaders["content-encoding"]?.firstOrNull()?.lowercase(Locale.ROOT).orEmpty()
            val finalStream = if (contentEncoding == "gzip" || contentEncoding == "x-gzip") {
                GZIPInputStream(rawStream)
            } else {
                rawStream
            }
            return HttpResponseHandle(
                code = code,
                headers = respHeaders,
                bodyStream = finalStream,
                closer = Closeable {
                    activeHandleRef?.compareAndSet(handleCloser, null)
                    handleCloser.close()
                }
            )
        } catch (t: Throwable) {
            activeHandleRef?.compareAndSet(handleCloser, null)
            handleCloser.close()
            throw t
        }
    }
}
