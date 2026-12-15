package io.github.neutronlyrichook

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal data class Pan115RequestLine(val method: String, val target: String)

internal object Pan115StreamProtocol {
    fun requestLine(line: String): Pan115RequestLine? {
        val version = line.lastIndexOf(" HTTP/")
        val first = line.indexOf(' ')
        if (first < 1 || version <= first || line.substring(version + 6) !in setOf("1.0", "1.1")) return null
        val target = line.substring(first + 1, version).trimStart()
        if (!target.startsWith('/') || target.any { it.isISOControl() }) return null
        return Pan115RequestLine(line.substring(0, first), target)
    }

    fun routes(target: String, secret: String): List<String> {
        val actual = target.takeIf { it.startsWith("/p115/") }?.substring(6)?.substringBefore('/') ?: return emptyList()
        if (!MessageDigest.isEqual(actual.toByteArray(), secret.toByteArray())) return emptyList()
        val path = target.substring(6 + actual.length).removePrefix("/")
        if (!path.startsWith("r/")) return emptyList()
        fun variants(value: String) = listOf(value, pan115DecodePath(value),
            value.split('/').joinToString("/") { pan115RouteSegment(it) },
            value.split('/').joinToString("/") { pan115RouteSegment(pan115DecodeSegment(it)) }).distinct()
        val noQuery = path.substringBefore('?')
        return (variants(path) + if (path == noQuery) emptyList() else variants(noQuery)).distinct()
    }

    fun firstByte(status: Int, contentRange: String?): Boolean =
        status == 200 || status == 206 && contentRange?.startsWith("bytes 0-", ignoreCase = true) == true

    fun redirect(current: URI, location: String?): URI? =
        location?.let { runCatching { current.resolve(it).toString() }.getOrNull() }?.let(::pan115Https)

    fun mime(name: String) = when (pan115Extension(name)) {
        "mp3" -> "audio/mpeg"
        "m4a", "m4b", "alac" -> "audio/mp4"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "aif", "aiff" -> "audio/aiff"
        "ogg", "oga", "opus" -> "audio/ogg"
        "aac" -> "audio/aac"
        "dsf" -> "audio/dsf"
        "dff" -> "audio/dff"
        "wma" -> "audio/x-ms-wma"
        "mka" -> "audio/x-matroska"
        "ape" -> "audio/ape"
        "wv" -> "audio/wavpack"
        else -> "application/octet-stream"
    }
}

private class Pan115UpstreamStatus(val status: Int) : IOException()
private data class Pan115LinkKey(val account: String, val version: Long, val pick: String)

private class Pan115DownUrlCache {
    private class Link(val uri: URI, val expires: Long)
    class Result(val uri: URI, val fresh: Boolean)
    private class Block(val status: Int, val until: Long)
    private val links = LinkedHashMap<Pan115LinkKey, Link>(64, 0.75f, true)
    private val cooling = LinkedHashMap<Pan115LinkKey, Block>(64, 0.75f, true)
    private val pending = HashMap<Pan115LinkKey, CompletableFuture<URI>>()
    private fun now() = System.nanoTime() / 1_000_000L

    fun get(key: Pan115LinkKey, replace: URI? = null, resolve: () -> URI): Result {
        val (work, owner) = synchronized(this) {
            cooling[key]?.let {
                if (it.until > now()) throw Pan115UpstreamStatus(it.status)
                cooling.remove(key)
            }
            links[key]?.let {
                if (it.expires > now() && (replace == null || replace !== it.uri)) return Result(it.uri, false)
                links.remove(key)
            }
            pending[key]?.let { it to false } ?: (CompletableFuture<URI>().also { pending[key] = it } to true)
        }
        if (!owner) return try {
            Result(work.get(), true)
        } catch (failure: ExecutionException) {
            throw (failure.cause as? Exception ?: IOException())
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException()
        }
        try {
            val uri = resolve()
            synchronized(this) {
                links[key] = Link(uri, now() + 20 * 60_000)
                if (links.size > 64) links.remove(links.keys.first())
                pending.remove(key)
            }
            work.complete(uri)
            return Result(uri, true)
        } catch (error: Exception) {
            synchronized(this) { pending.remove(key) }
            work.completeExceptionally(error)
            throw error
        }
    }

    @Synchronized fun deny(key: Pan115LinkKey, status: Int, duration: Long) {
        if (cooling.size >= 64) cooling.remove(cooling.keys.first())
        cooling[key] = Block(status, now() + duration)
    }
}

internal class Pan115StreamServer private constructor(
    private val server: ServerSocket, private val secret: String,
    private val lookup: (String, String) -> Pan115FileRecord?, private val client: Pan115Client,
    private val openConnection: (URI) -> HttpURLConnection,
    private val onPrefix: (Pan115FileRecord, ByteArray) -> Unit,
    private val shouldSniff: (Pan115FileRecord) -> Boolean
) : AutoCloseable {
    val port: Int get() = server.localPort
    private val cache = Pan115DownUrlCache()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val pool = ThreadPoolExecutor(8, 8, 0L, TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(24)) { task -> Thread(task, "Pan115 stream").apply { isDaemon = true } }

    private val acceptThread = Thread({
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            sockets.add(socket)
            try {
                pool.execute {
                    try {
                        socket.use(::handle)
                    } catch (_: Exception) {
                        // Seeking and stopping playback can close the local connection.
                    } finally {
                        sockets.remove(socket)
                    }
                }
            } catch (_: RejectedExecutionException) {
                sockets.remove(socket)
                runCatching { socket.close() }
            }
        }
    }, "Pan115 loopback").apply { isDaemon = true }

    @Volatile private var expiredGeneration: Long? = null

    val isListening: Boolean get() = !server.isClosed && acceptThread.isAlive
    val hasExpiredSession: Boolean get() = expiredGeneration == client.accountVersion()

    fun start() = acceptThread.start()

    override fun close() {
        runCatching { server.close() }
        pool.shutdownNow()
        for (socket in sockets) runCatching { socket.close() }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 10_000
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        val line = Pan115StreamProtocol.requestLine(readLine(input) ?: return) ?: return response(output, 400)
        var range: String? = null
        var terminated = false
        for (i in 0 until 64) {
            val header = readLine(input) ?: return
            if (header.isEmpty()) {
                terminated = true
                break
            }
            if (header.substringBefore(':').equals("Range", true)) {
                val value = header.substringAfter(':', "").trim()
                if (range != null || !Regex("^bytes=[0-9]*-[0-9]*(?:\\s*,\\s*[0-9]*-[0-9]*)*$").matches(value)) {
                    return response(output, 416)
                }
                range = value
            }
        }
        if (!terminated) return response(output, 400)
        val routes = Pan115StreamProtocol.routes(line.target, secret)
        val account = client.account()?.id
        val file = if (account == null) null else routes.firstNotNullOfOrNull { lookup(it, account) }
        if (file == null || account == null) return response(output, 404)
        if (line.method !in setOf("GET", "HEAD")) return response(output, 405, mapOf("Allow" to "GET, HEAD"))
        val mime = Pan115StreamProtocol.mime(file.name)
        if (line.method == "HEAD" && file.size > 0) return response(output, 200, mapOf(
            "Accept-Ranges" to "bytes", "Content-Length" to file.size.toString(), "Content-Type" to mime
        ))

        val generation = client.accountVersion()
        val upstream = try {
            open(file, account, line.method, range, Pan115Priority.PLAYBACK)
        } catch (error: Pan115UpstreamStatus) {
            return response(output, error.status)
        } catch (error: Pan115Exception) {
            if (error.problem == Pan115Problem.EXPIRED || error.problem == Pan115Problem.ACCOUNT_MISMATCH) {
                expiredGeneration = generation
            }
            return response(output, when (error.problem) {
                Pan115Problem.RATE_LIMITED -> 429
                Pan115Problem.VERIFICATION -> 403
                Pan115Problem.EXPIRED, Pan115Problem.ACCOUNT_MISMATCH -> 401
                else -> 502
            })
        } catch (_: Exception) {
            return response(output, 502)
        }

        var sniff: ByteArrayOutputStream? = null
        var complete = false
        try {
            val status = upstream.responseCode
            val headers = linkedMapOf<String, String>()
            for (name in listOf("Accept-Ranges", "Content-Type", "Content-Range", "Content-Length", "ETag", "Last-Modified", "Retry-After")) {
                upstream.getHeaderField(name)?.takeIf { it.none(Char::isISOControl) }?.let { headers[name] = it }
            }
            if (status !in 200..299) {
                headers.remove("Content-Length")
                return response(output, status, headers)
            }
            if (expiredGeneration == generation) expiredGeneration = null
            headers.putIfAbsent("Content-Type", mime)
            headers.putIfAbsent("Accept-Ranges", "bytes")
            if (line.method == "GET" && (file.enrichState == PAN115_UNENRICHED || !file.enriched) && shouldSniff(file) &&
                Pan115StreamProtocol.firstByte(status, headers["Content-Range"])) {
                sniff = ByteArrayOutputStream(PAN115_META_BYTES)
            }
            response(output, status, headers, hasBody = line.method == "GET")
            if (line.method == "HEAD" || status == 204) return
            upstream.inputStream.use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) {
                        complete = true
                        break
                    }
                    sniff?.let { copy ->
                        copy.write(buffer, 0, minOf(count, PAN115_META_BYTES - copy.size()))
                        if (copy.size() == PAN115_META_BYTES) {
                            onPrefix(file, copy.toByteArray())
                            sniff = null
                        }
                    }
                    output.write(buffer, 0, count)
                    output.flush()
                }
            }
        } finally {
            upstream.disconnect()
            sniff?.takeIf { it.size() >= 32 || (complete && it.size() > 0 && it.size().toLong() == file.size) }
                ?.let { onPrefix(file, it.toByteArray()) }
        }
    }

    private fun open(
        file: Pan115FileRecord, account: String, method: String, range: String?, priority: Pan115Priority
    ): HttpURLConnection {
        val key = Pan115LinkKey(account, client.accountVersion(), file.pickCode)
        val resolve = { client.resolveDownUrl(file.pickCode, account, priority) }
        client.checkGeneration(key.version, account)
        val first = cache.get(key, resolve = resolve)
        client.checkGeneration(key.version, account)
        var response = fetch(first.uri, method, range)
        if (!first.fresh && response.responseCode in setOf(401, 403, 410)) {
            response.disconnect()
            val replacement = cache.get(key, replace = first.uri, resolve = resolve)
            client.checkGeneration(key.version, account)
            response = fetch(replacement.uri, method, range)
        }
        val status = response.responseCode
        if (status == 403 || status == 429) {
            val header = response.getHeaderField("Retry-After")
            cache.deny(key, status, if (header == null) 15_000 else pan115RetryDelay(header))
        }
        return response
    }

    private fun fetch(uri: URI, method: String, range: String?): HttpURLConnection {
        var current = uri
        for (hop in 0..4) {
            val conn = openConnection(current)
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 45_000
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", PAN115_USER_AGENT)
            conn.setRequestProperty("Accept-Encoding", "identity")
            range?.let { conn.setRequestProperty("Range", it) }
            var keep = false
            try {
                if (conn.responseCode !in setOf(301, 302, 303, 307, 308)) {
                    keep = true
                    return conn
                }
                if (hop == 4) break
                current = Pan115StreamProtocol.redirect(current, conn.getHeaderField("Location")) ?: break
            } finally {
                if (!keep) conn.disconnect()
            }
        }
        throw IOException()
    }

    fun readTags(file: Pan115FileRecord, account: String, cancel: Pan115Cancellation): Pan115ParsedMetadata {
        val prefix = readRange(file, account, 0, minOf(file.size, PAN115_META_BYTES.toLong()), cancel)
            ?: throw Pan115Exception(Pan115Problem.NETWORK)
        return parseTags(file, account, prefix, cancel)
    }

    fun parseTags(
        file: Pan115FileRecord, account: String, prefix: ByteArray, cancel: Pan115Cancellation = Pan115Cancellation()
    ): Pan115ParsedMetadata {
        val ext = pan115Extension(file.name)
        fun fetch(start: Long, end: Long): ByteArray = readRange(file, account, start, end, cancel)
            ?: throw Pan115Exception(Pan115Problem.NETWORK)
        var head = prefix
        var tail: ByteArray? = null
        when (ext) {
            "m4a", "m4b", "alac" -> {
                val range = Pan115MetadataParser.mp4MoovRange(prefix, file.size)
                if (range != null) {
                    tail = if (range.first < prefix.size) {
                        prefix.copyOfRange(range.first.toInt(), prefix.size) + fetch(prefix.size.toLong(), range.last + 1)
                    } else fetch(range.first, range.last + 1)
                } else if (file.size > prefix.size && !Pan115MetadataParser.hasCompleteMoov(prefix)) {
                    tail = readTail(file, account, cancel) ?: throw Pan115Exception(Pan115Problem.NETWORK)
                }
            }
            "flac" -> {
                val limit = minOf(file.size, PAN115_MAX_MOOV_BYTES.toLong())
                while (true) {
                    val range = Pan115MetadataParser.flacMetadataRange(head, file.size) ?: break
                    val end = maxOf(range.last + 1, head.size * 2L).coerceAtMost(limit)
                    head += fetch(head.size.toLong(), end)
                }
            }
            "mp3" -> Pan115MetadataParser.id3v2Range(prefix, file.size)?.let { range ->
                val end = minOf(range.last + 1 + 4096, file.size, PAN115_MAX_MOOV_BYTES.toLong())
                head += fetch(head.size.toLong(), end)
            }
            "ogg", "oga", "opus" -> if (file.size > prefix.size && file.size > PAN115_META_BYTES) {
                tail = readTail(file, account, cancel) ?: throw Pan115Exception(Pan115Problem.NETWORK)
            }
        }
        return Pan115MetadataParser.parse(head, file.name, file.size, tail)
    }

    fun readRange(
        file: Pan115FileRecord,
        account: String,
        start: Long,
        endExclusive: Long,
        cancel: Pan115Cancellation = Pan115Cancellation()
    ): ByteArray? {
        val len = endExclusive - start
        if (start < 0 || len !in 1L..PAN115_MAX_MOOV_BYTES.toLong()) return null
        val conn = open(file, account, "GET", "bytes=$start-${endExclusive - 1}", Pan115Priority.BACKGROUND)
        return try {
            cancel.withDisconnect(conn::disconnect) {
                if (conn.responseCode !in setOf(200, 206)) return@withDisconnect null
                if (start > 0 && conn.responseCode != 206) return@withDisconnect null
                if (conn.responseCode == 206 &&
                    conn.getHeaderField("Content-Range")?.startsWith("bytes $start-", ignoreCase = true) != true) {
                    return@withDisconnect null
                }
                conn.inputStream.use { stream ->
                    val want = len.toInt()
                    val output = ByteArrayOutputStream(minOf(want, 256 * 1024))
                    val buffer = ByteArray(32 * 1024)
                    while (output.size() < want) {
                        cancel.check()
                        val count = stream.read(buffer, 0, minOf(buffer.size, want - output.size()))
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray().takeIf { it.size == want }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    fun readTail(file: Pan115FileRecord, account: String, cancel: Pan115Cancellation = Pan115Cancellation()): ByteArray? {
        if (file.size <= PAN115_META_BYTES) return null
        return readRange(file, account, file.size - PAN115_META_BYTES, file.size, cancel)
    }

    private fun readLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        repeat(16 * 1024) {
            val value = input.read()
            if (value < 0) return null
            if (value == 10) return bytes.toString("UTF-8").removeSuffix("\r")
            bytes.write(value)
        }
        return null
    }

    private fun response(output: OutputStream, status: Int, headers: Map<String, String> = emptyMap(), hasBody: Boolean = false) {
        val label = when (status) {
            200 -> "OK"
            206 -> "Partial Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            410 -> "Gone"
            416 -> "Range Not Satisfiable"
            429 -> "Too Many Requests"
            502 -> "Bad Gateway"
            else -> "Upstream Response"
        }
        val header = buildString {
            append("HTTP/1.1 $status $label\r\nConnection: close\r\nCache-Control: no-store\r\n")
            for ((name, value) in headers) append("$name: $value\r\n")
            if (!hasBody && !headers.containsKey("Content-Length")) append("Content-Length: 0\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        output.flush()
    }

    companion object {
        fun bind(
            preferredPort: Int, secret: String, lookup: (String, String) -> Pan115FileRecord?, client: Pan115Client,
            openConnection: (URI) -> HttpURLConnection = { it.toURL().openConnection() as HttpURLConnection },
            shouldSniff: (Pan115FileRecord) -> Boolean = { true },
            onPrefix: (Pan115FileRecord, ByteArray) -> Unit
        ): Pan115StreamServer {
            val ports = listOf(preferredPort) + (47115..47135).filter { it != preferredPort }
            for (port in ports) {
                val server = ServerSocket()
                try {
                    server.reuseAddress = true
                    server.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port))
                    return Pan115StreamServer(server, secret, lookup, client, openConnection, onPrefix, shouldSniff)
                } catch (_: IOException) {
                    runCatching { server.close() }
                }
            }
            throw Pan115Exception(Pan115Problem.UNAVAILABLE)
        }
    }
}
