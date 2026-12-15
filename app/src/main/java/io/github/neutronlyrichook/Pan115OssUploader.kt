package io.github.neutronlyrichook

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val MIB = 1024L * 1024
private const val SINGLE_PUT_LIMIT = 100 * MIB
private const val OSS_BINARY = "application/octet-stream"
private const val OSS_XML = "application/xml"
private val ossDate = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)
private val proofRange = Regex("^(?:bytes=)?(\\d+)-(\\d+)$")

internal class Pan115UploadHashes(val preid: String, val fileid: String, val contentMd5: String)
internal enum class Pan115CallbackResult { SUCCESS, VERIFY, THROTTLED, FAILED }

internal object Pan115UploadProtocol {
    fun hashes(input: InputStream, size: Long, check: () -> Unit = {}): Pan115UploadHashes {
        val full = MessageDigest.getInstance("SHA-1")
        val first = MessageDigest.getInstance("SHA-1")
        val md5 = if (size <= SINGLE_PUT_LIMIT) MessageDigest.getInstance("MD5") else null
        var position = 0L
        pan115ReadExactly(input, size, check) { buffer, count ->
            full.update(buffer, 0, count)
            md5?.update(buffer, 0, count)
            val prefix = (131072 - position).coerceIn(0, count.toLong()).toInt()
            if (prefix > 0) first.update(buffer, 0, prefix)
            position += count
        }
        if (input.read() != -1) throw Pan115Exception(Pan115Problem.LOCAL_FILE)
        return Pan115UploadHashes(first.digest().pan115Hex(), full.digest().pan115Hex(),
            md5?.let { Base64.getEncoder().encodeToString(it.digest()) }.orEmpty())
    }

    fun range(value: String, size: Long): LongRange {
        val match = proofRange.matchEntire(value) ?: pan115Invalid()
        val start = match.groupValues[1].toLongOrNull() ?: pan115Invalid()
        val end = match.groupValues[2].toLongOrNull() ?: pan115Invalid()
        if (end < start || end >= size) pan115Invalid()
        return start..end
    }

    fun proof(input: InputStream, range: LongRange, check: () -> Unit = {}): String {
        val sha = MessageDigest.getInstance("SHA-1")
        pan115Skip(input, range.first, check)
        pan115ReadExactly(input, range.last - range.first + 1, check) { buffer, count -> sha.update(buffer, 0, count) }
        return sha.digest().pan115Hex()
    }

    fun partSize(size: Long) = maxOf(10 * MIB, size / 10000 + if (size % 10000 == 0L) 0 else 1)

    fun signature(
        method: String, contentMd5: String, type: String, date: String,
        ossHeaders: Map<String, String>, resource: String, secret: String
    ): String {
        val canonical = ossHeaders.entries.sortedBy { it.key.lowercase(Locale.ROOT) }
            .joinToString("") { it.key.lowercase(Locale.ROOT) + ":" + it.value.trim() + "\n" }
        val text = "$method\n$contentMd5\n$type\n$date\n$canonical$resource"
        val mac = Mac.getInstance("HmacSHA1").apply {
            init(SecretKeySpec(secret.toByteArray(), "HmacSHA1"))
        }
        return Base64.getEncoder().encodeToString(mac.doFinal(text.toByteArray()))
    }

    fun callback(status: Int, body: String, decode: (String) -> Pan115JsonObject = ::pan115Json): Pan115CallbackResult {
        if (status == 429 || status == 203 && body.contains("too many callback requests", ignoreCase = true)) {
            return Pan115CallbackResult.THROTTLED
        }
        if (status !in setOf(200, 201, 203, 204)) return Pan115CallbackResult.FAILED
        val parsed = runCatching { decode(body) }.getOrNull()
        if (status != 203 && parsed?.has("state") == true) {
            return if (parsed.flag("state")) Pan115CallbackResult.SUCCESS else Pan115CallbackResult.FAILED
        }
        return Pan115CallbackResult.VERIFY
    }

    fun xmlText(value: String) = value.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
}

private fun ByteArray.pan115Hex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    .uppercase(Locale.ROOT)

private fun pan115Skip(input: InputStream, position: Long, check: () -> Unit) {
    var left = position
    val buffer = ByteArray(64 * 1024)
    while (left > 0) {
        check()
        val skipped = input.skip(left)
        if (skipped > 0) {
            left -= skipped
        } else {
            val count = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (count < 0) throw EOFException()
            left -= count
        }
    }
}

private inline fun pan115ReadExactly(
    input: InputStream, size: Long, check: () -> Unit,
    consume: (ByteArray, Int) -> Unit
) {
    val buffer = ByteArray(64 * 1024)
    var left = size
    while (left > 0) {
        check()
        val count = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
        if (count < 0) throw EOFException()
        if (count == 0) continue
        consume(buffer, count)
        left -= count
    }
}

internal class Pan115OssUploader(
    private val client: Pan115Client, private val now: () -> Long,
    private val openConnection: (URI) -> HttpURLConnection,
    private val parseResponse: (String) -> Pan115JsonObject
) {
    private class Sts(
        val host: String, val accessId: String, val secret: String, val token: String,
        val expiration: Long, val version: Long, val account: String
    )
    private class Target(val bucket: String, val key: String, val callback: Map<String, String>)
    private class Response(val status: Int, val body: String, val etag: String?, val retryAfter: String?)
    private var cached: Sts? = null

    private inline fun <T> stage(stage: Pan115UploadStage, cancel: Pan115Cancellation, action: () -> T): T {
        try {
            cancel.check()
            return action()
        } catch (error: Pan115Exception) {
            if (error.problem != Pan115Problem.CANCELLED) cancel.check()
            throw if (error.stage != null) error else Pan115Exception(error.problem, error.code, stage)
        } catch (_: IOException) {
            cancel.check()
            val problem = if (stage == Pan115UploadStage.HASH || stage == Pan115UploadStage.PROOF) {
                Pan115Problem.LOCAL_FILE
            } else Pan115Problem.NETWORK
            throw Pan115Exception(problem, stage = stage)
        }
    }

    fun upload(
        account: String, parent: String, name: String, size: Long, open: () -> InputStream,
        cancel: Pan115Cancellation, prepared: Pan115UploadHashes?,
        onStage: (Pan115UploadStage) -> Unit, progress: (Long) -> Unit
    ): Boolean {
        if (size <= 0 || !pan115CidPattern.matches(parent) || (!isPan115Audio(name) && !isPan115Lyric(name))) {
            throw Pan115Exception(Pan115Problem.LOCAL_FILE)
        }
        val version = client.accountVersion()
        fun check() {
            cancel.check()
            client.checkGeneration(version, account)
        }
        val hashes = prepared ?: stage(Pan115UploadStage.HASH, cancel) {
            onStage(Pan115UploadStage.HASH)
            open().use { Pan115UploadProtocol.hashes(it, size, ::check) }
        }
        val form = linkedMapOf("file_name" to name, "file_size" to size.toString(), "target" to "U_1_$parent",
            "fileid" to hashes.fileid, "preid" to hashes.preid)
        fun initialize(phase: Pan115UploadStage) = stage(phase, cancel) {
            check()
            pan115UploadMap(client.authorized("/open/upload/init", Pan115Priority.INTERACTIVE, fields = form,
                write = Pan115Write.MUTATION, expectedAccount = account, cancel = cancel).opt("data")).also {
                if (it.text("status").toIntOrNull() == null) pan115Invalid()
            }
        }
        onStage(Pan115UploadStage.INITIALIZE)
        var init = initialize(Pan115UploadStage.INITIALIZE)
        if (init.optInt("status") in 6..8) {
            onStage(Pan115UploadStage.PROOF)
            stage(Pan115UploadStage.PROOF, cancel) {
                val range = Pan115UploadProtocol.range(init.text("sign_check"), size)
                val key = init.text("sign_key")
                val pick = init.text("pick_code")
                if (key.isBlank() || pick.isBlank()) pan115Invalid()
                form["sign_val"] = open().use { Pan115UploadProtocol.proof(it, range, ::check) }
                form["sign_key"] = key
                form["pick_code"] = pick
            }
            init = initialize(Pan115UploadStage.PROOF)
        }
        check()
        if (init.optInt("status") == 2) return true
        if (init.optInt("status") != 1) throw Pan115Exception(
            Pan115Problem.REJECTED, init.optInt("status"), Pan115UploadStage.INITIALIZE)
        val target = stage(Pan115UploadStage.INITIALIZE, cancel) { target(init) }
        val response = stage(Pan115UploadStage.SEND, cancel) {
            onStage(Pan115UploadStage.CREDENTIALS)
            val sts = credentials(account, version, cancel)
            onStage(Pan115UploadStage.SEND)
            if (size <= SINGLE_PUT_LIMIT) {
                send(sts, target, "PUT", type = OSS_BINARY, md5 = hashes.contentMd5, length = size,
                    callback = true, cancel = cancel) { out ->
                    open().use { copy(it, out, size, 0, ::check, progress) }
                }
            } else {
                multipart(account, version, target, size, open, cancel, ::check, progress)
            }
        }
        onStage(Pan115UploadStage.CONFIRM)
        when (Pan115UploadProtocol.callback(response.status, response.body, parseResponse)) {
            Pan115CallbackResult.SUCCESS -> Unit
            Pan115CallbackResult.THROTTLED -> {
                val error = Pan115Exception(Pan115Problem.RATE_LIMITED, 429, Pan115UploadStage.CONFIRM)
                client.noteOssRateLimit(pan115RetryDelay(response.retryAfter), error)
                throw error
            }
            Pan115CallbackResult.FAILED -> throw Pan115Exception(
                Pan115Problem.REJECTED, response.status, Pan115UploadStage.CONFIRM)
            Pan115CallbackResult.VERIFY -> stage(Pan115UploadStage.CONFIRM, cancel) {
                pause(1500, ::check)
                var offset: Int? = 0
                while (offset != null) {
                    check()
                    val page = client.listFiles(parent, offset, accountId = account, cancel = cancel)
                    if (page.entries.any { !it.isDirectory && it.name == name && it.size == size }) return false
                    offset = page.nextOffset
                }
                throw Pan115Exception(Pan115Problem.INVALID_RESPONSE, response.status)
            }
        }
        return false
    }

    private fun target(init: Pan115JsonObject): Target {
        val bucket = init.text("bucket")
        val key = init.text("object")
        val callback = pan115UploadMap(init.opt("callback"))
        val body = callback.text("callback")
        val vars = callback.text("callback_var")
        if (!Regex("^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$").matches(bucket) ||
            key.isBlank() || key.any { it.isISOControl() } || key.split('/').any { it == "." || it == ".." } ||
            body.isBlank()) pan115Invalid()
        val headers = linkedMapOf("x-oss-callback" to Base64.getEncoder().encodeToString(body.toByteArray()))
        if (vars.isNotBlank()) headers["x-oss-callback-var"] = Base64.getEncoder().encodeToString(vars.toByteArray())
        return Target(bucket, key, headers)
    }

    @Synchronized private fun credentials(account: String, version: Long, cancel: Pan115Cancellation): Sts =
        stage(Pan115UploadStage.CREDENTIALS, cancel) {
            client.checkGeneration(version, account)
            cached?.takeIf { it.account == account && it.version == version && it.expiration > now() + 120_000L }
                ?.let { return@stage it }
            val json = client.authorized("/open/upload/get_token", Pan115Priority.INTERACTIVE,
                expectedAccount = account, cancel = cancel)
            val data = pan115UploadMap(json.opt("data")).takeIf { it.length() > 0 } ?: json
            val raw = data.text("endpoint")
            val endpoint = runCatching { URI(if ("://" in raw) raw else "https://$raw") }.getOrNull() ?: pan115Invalid()
            val host = endpoint.host.orEmpty()
            val access = data.text("AccessKeyId")
            val secret = data.text("AccessKeySecret")
            val token = data.text("SecurityToken")
            if (endpoint.scheme !in setOf("http", "https") || endpoint.port !in setOf(-1, 80, 443) ||
                endpoint.rawUserInfo != null || endpoint.rawQuery != null || endpoint.rawFragment != null ||
                endpoint.path !in setOf("", "/") || !Regex("^oss-[a-z0-9-]+\\.aliyuncs\\.com$").matches(host) ||
                !Regex("^(?:STS\\.)?[A-Za-z0-9]+$").matches(access) ||
                secret.isBlank() || token.isBlank() || token.any(Char::isISOControl)) pan115Invalid()
            val expiration = runCatching { Instant.parse(data.text("Expiration")).toEpochMilli() }.getOrDefault(0)
            Sts(host, access, secret, token, expiration, version, account).also { cached = it }
        }

    private fun multipart(
        account: String, version: Long, target: Target, size: Long, open: () -> InputStream, cancel: Pan115Cancellation,
        check: () -> Unit, progress: (Long) -> Unit
    ): Response {
        var sts = credentials(account, version, cancel)
        val initial = send(sts, target, "POST", query = "uploads", cancel = cancel)
        if (initial.status != 200) fail(initial)
        val uploadId = Regex("<UploadId>([A-Za-z0-9_+/.=-]+)</UploadId>").find(initial.body)?.groupValues?.get(1)
            ?: pan115Invalid()
        val encodedId = pan115EncodeSegment(uploadId)
        val completeQuery = "uploadId=$encodedId"
        var completed = false
        var source: InputStream? = null
        try {
            val parts = ArrayList<String>()
            val perPart = Pan115UploadProtocol.partSize(size)
            var position = 0L
            while (position < size) {
                check()
                val part = parts.size + 1
                val length = minOf(perPart, size - position)
                var etag: String? = null
                for (attempt in 0..3) {
                    check()
                    if (attempt > 0) pause(500L * attempt, check)
                    if (sts.expiration in 1..(now() + 120_000)) sts = credentials(account, version, cancel)
                    val input = source ?: open().also {
                        source = it
                        pan115Skip(it, position, check)
                    }
                    try {
                        val response = send(sts, target, "PUT", query = "partNumber=$part&$completeQuery",
                            type = OSS_BINARY, length = length, cancel = cancel) { out ->
                            copy(input, out, length, position, check, progress)
                        }
                        if (response.status == 200 && !response.etag.isNullOrBlank()) {
                            etag = response.etag
                            break
                        }
                        if (response.status !in 500..599 || attempt == 3) fail(response)
                    } catch (error: IOException) {
                        cancel.check()
                        if (attempt == 3) throw error
                    }
                    source?.close()
                    source = null
                }
                parts += etag ?: pan115Invalid()
                position += length
            }
            check()
            if (sts.expiration in 1..(now() + 120_000)) sts = credentials(account, version, cancel)
            val xml = buildString {
                append("<CompleteMultipartUpload>")
                parts.forEachIndexed { i, etag ->
                    append("<Part><PartNumber>").append(i + 1).append("</PartNumber><ETag>")
                    append(Pan115UploadProtocol.xmlText(etag)).append("</ETag></Part>")
                }
                append("</CompleteMultipartUpload>")
            }.toByteArray()
            val response = send(sts, target, "POST", query = completeQuery, type = OSS_XML,
                length = xml.size.toLong(), callback = true, cancel = cancel) { it.write(xml) }
            completed = response.status in 200..299
            return response
        } finally {
            runCatching { source?.close() }
            if (!completed) runCatching { send(sts, target, "DELETE", query = completeQuery, cleanup = true) }
        }
    }

    private fun send(
        sts: Sts, target: Target, method: String, query: String = "", type: String = "", md5: String = "",
        length: Long = 0, callback: Boolean = false, cancel: Pan115Cancellation? = null, cleanup: Boolean = false,
        body: ((OutputStream) -> Unit)? = null
    ): Response {
        val date = ossDate.format(Instant.ofEpochMilli(now()))
        val headers = linkedMapOf("x-oss-security-token" to sts.token)
        if (callback) headers.putAll(target.callback)
        val urlPath = target.key.split('/').joinToString("/") { pan115EncodeSegment(it) }
        val suffix = if (query.isEmpty()) "" else "?$query"
        val canonicalQuery = if (suffix.isEmpty()) "" else "?" + query.split('&').joinToString("&") {
            val pair = it.split('=', limit = 2)
            if (pair.size == 1) it else pair[0] + "=" + pan115DecodePath(pair[1])
        }
        val resource = "/${target.bucket}/${target.key}$canonicalQuery"
        val signature = Pan115UploadProtocol.signature(method, md5, type, date, headers, resource, sts.secret)
        val conn = openConnection(URI("https://${target.bucket}.${sts.host}/$urlPath$suffix"))
        conn.instanceFollowRedirects = false
        conn.connectTimeout = if (cleanup) 3000 else 20_000
        conn.readTimeout = if (cleanup) 3000 else 60_000
        conn.requestMethod = method
        conn.setRequestProperty("User-Agent", PAN115_USER_AGENT)
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("Date", date)
        conn.setRequestProperty("Authorization", "OSS ${sts.accessId}:$signature")
        if (md5.isNotEmpty()) conn.setRequestProperty("Content-MD5", md5)
        if (type.isNotEmpty()) conn.setRequestProperty("Content-Type", type)
        for ((key, value) in headers) conn.setRequestProperty(key, value)
        fun run(): Response {
            val writer = body ?: if (method == "POST") ({ _: OutputStream -> }) else null
            if (writer != null) {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(length)
                conn.outputStream.use(writer)
            }
            val status = conn.responseCode
            val input = if (status in 200..299 && status != 204) conn.inputStream else conn.errorStream
            val payload = input?.use { it.readPan115Limit(1024 * 1024).toString(Charsets.UTF_8) }.orEmpty()
            return Response(status, payload, conn.getHeaderField("ETag"), conn.getHeaderField("Retry-After"))
        }
        try {
            return if (cancel == null) run() else cancel.withDisconnect(conn::disconnect, ::run)
        } finally {
            conn.disconnect()
        }
    }

    private fun fail(response: Response): Nothing {
        val error = if (response.status == 429 || response.status == 403) {
            Pan115Exception(if (response.status == 429) Pan115Problem.RATE_LIMITED else Pan115Problem.VERIFICATION,
                response.status).also { client.noteOssRateLimit(pan115RetryDelay(response.retryAfter), it) }
        } else Pan115Exception(Pan115Problem.REJECTED, response.status)
        throw error
    }

    private fun copy(
        input: InputStream, output: OutputStream, size: Long, start: Long,
        check: () -> Unit, progress: (Long) -> Unit
    ) {
        var position = start
        progress(position)
        pan115ReadExactly(input, size, check) { buffer, count ->
            output.write(buffer, 0, count)
            position += count
            progress(position)
        }
    }

    private fun pause(millis: Long, check: () -> Unit) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        check()
    }
}
