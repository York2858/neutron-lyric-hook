package io.github.neutronlyrichook

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import org.json.JSONArray
import org.json.JSONObject

internal const val PAN115_API = "proapi.115.com"
private const val PASSPORT = "passportapi.115.com"
private val expiredCodes = setOf(401, 40140125, 40140126)
private val terminalCodes = setOf(40140114, 40140115, 40140116, 40140119, 40140120, 40140137)
private val throttledCodes = setOf(40140117, 770004, 40101017)
private val tokenPattern = Regex("^[A-Za-z0-9._~+/-]{1,4096}={0,2}$")
private val uidPattern = Regex("^[1-9][0-9]*$")
internal val pan115CidPattern = Regex("^[0-9]+$")

internal fun pan115Invalid(): Nothing = throw Pan115Exception(Pan115Problem.INVALID_RESPONSE)
internal class Pan115JsonObject(private val fields: Map<String, Any?> = emptyMap()) {
    fun opt(field: String) = fields[field]
    fun has(field: String) = fields.containsKey(field)
    fun keys() = fields.keys
    fun length() = fields.size
    fun optObject(field: String) = opt(field) as? Pan115JsonObject
    fun optArray(field: String) = opt(field) as? List<*>
    fun text(field: String) = opt(field)?.toString().orEmpty()
    fun optInt(field: String, fallback: Int = 0) = text(field).toIntOrNull() ?: fallback
    fun optLong(field: String) = text(field).toLongOrNull() ?: 0L
    fun flag(field: String) = opt(field) == true || text(field) == "1"
}

internal fun pan115Json(value: String): Pan115JsonObject = try {
    fun convert(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> Pan115JsonObject(value.keys().asSequence().associateWith { convert(value.opt(it)) })
        is JSONArray -> List(value.length()) { convert(value.opt(it)) }
        else -> value
    }
    convert(JSONObject(value)) as Pan115JsonObject
} catch (_: Exception) {
    pan115Invalid()
}
internal fun pan115UploadMap(value: Any?): Pan115JsonObject =
    value as? Pan115JsonObject ?: (value as? List<*>)?.firstOrNull() as? Pan115JsonObject ?: Pan115JsonObject()
internal fun pan115Form(fields: Map<String, String>) =
    fields.entries.joinToString("&") { URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8") }

internal fun pan115RetryDelay(value: String?): Long {
    val seconds = value?.trim()?.toLongOrNull()
    if (seconds != null) return seconds.coerceIn(1, 3600) * 1000
    return runCatching { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
        .getOrNull()?.let { (it - System.currentTimeMillis()).coerceIn(1000, 3600_000) } ?: 60_000L
}

internal fun InputStream.readPan115Limit(limit: Int): ByteArray {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) return bytes.toByteArray()
        if (count == 0) continue
        if (count > limit - bytes.size()) pan115Invalid()
        bytes.write(buffer, 0, count)
    }
}

internal class Pan115HttpResponse(val status: Int, val body: String, val retryAfter: String? = null)
internal fun interface Pan115HttpTransport {
    fun request(
        uri: URI, bearer: String?, body: ByteArray?, contentType: String?, timeout: Int,
        cancellation: Pan115Cancellation?
    ): Pan115HttpResponse
}

private val pan115Http = Pan115HttpTransport { uri, bearer, body, type, timeout, cancellation ->
    val conn = uri.toURL().openConnection() as HttpURLConnection
    conn.instanceFollowRedirects = false
    conn.connectTimeout = 15_000
    conn.readTimeout = timeout
    conn.setRequestProperty("Accept", "application/json")
    conn.setRequestProperty("User-Agent", PAN115_USER_AGENT)
    bearer?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
    fun send(): Pan115HttpResponse {
        if (body != null) {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", type)
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
        }
        val status = conn.responseCode
        val payload = if (status in 200..299) conn.inputStream.use {
            it.readPan115Limit(8 * 1024 * 1024).toString(Charsets.UTF_8)
        } else ""
        return Pan115HttpResponse(status, payload, conn.getHeaderField("Retry-After"))
    }
    try {
        if (cancellation == null) send() else cancellation.withDisconnect(conn::disconnect, ::send)
    } finally {
        conn.disconnect()
    }
}

internal class Pan115Client(
    private val store: Pan115SessionStore,
    private val queue: Pan115RequestQueue = Pan115RequestQueue(),
    private val transport: Pan115HttpTransport = pan115Http,
    private val now: () -> Long = System::currentTimeMillis,
    private val parseResponse: (String) -> Pan115JsonObject = ::pan115Json,
    ossConnection: (URI) -> HttpURLConnection = { it.toURL().openConnection() as HttpURLConnection }
) {
    private val lock = Any()
    @Volatile private var session = store.loadSession()
    @Volatile private var generation = 0L
    private var refresh: CompletableFuture<Pan115Session>? = null
    private val openUrl = ossConnection
    private val uploader = Pan115OssUploader(this, now, ossConnection, parseResponse)

    fun account() = session?.account
    fun accountVersion() = generation

    fun importTokens(access: String, refresh: String): Pan115Account {
        val (a, r) = parseImportedTokens(access, refresh)
        return signIn(Pan115Tokens(a, r, null))
    }

    fun beginDeviceAuth(appId: String, cancel: Pan115Cancellation? = null): Pan115DeviceAuth {
        val id = appId.trim()
        if (!uidPattern.matches(id)) throw Pan115Exception(Pan115Problem.INVALID_IMPORT)
        val verifier = pan115RandomKey(32)
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
        )
        val data = request(PASSPORT, "/open/authDeviceCode", fields = mapOf(
            "client_id" to id, "code_challenge" to challenge, "code_challenge_method" to "sha256"
        ), cancel = cancel).optObject("data") ?: pan115Invalid()
        val values = listOf("uid", "time", "sign", "qrcode").map(data::text)
        if (values.any(String::isBlank) || values[1].toLongOrNull() == null) pan115Invalid()
        return Pan115DeviceAuth(values[0], values[1], values[2], values[3], verifier)
    }

    fun pollDeviceStatus(device: Pan115DeviceAuth, cancel: Pan115Cancellation? = null): Int {
        val data = try {
            request("qrcodeapi.115.com", "/get/status/", query = mapOf(
                "uid" to device.uid, "time" to device.time, "sign" to device.sign
            ), timeout = 45_000, cancel = cancel).optObject("data") ?: pan115Invalid()
        } catch (_: SocketTimeoutException) {
            return 0
        } catch (error: Pan115Exception) {
            if (error.problem == Pan115Problem.REJECTED && error.code == null) {
                throw Pan115Exception(Pan115Problem.CANCELLED)
            }
            throw error
        }
        val status = data.optInt("status", 0)
        if (status < 0) throw Pan115Exception(Pan115Problem.CANCELLED)
        return status
    }

    fun completeDeviceAuth(device: Pan115DeviceAuth, cancel: Pan115Cancellation? = null): Pan115Account {
        val response = request(PASSPORT, "/open/deviceCodeToToken",
            fields = mapOf("uid" to device.uid, "code_verifier" to device.verifier), cancel = cancel)
        return signIn(issuedTokens(response), cancel)
    }

    private fun signIn(tokens: Pan115Tokens, cancel: Pan115Cancellation? = null): Pan115Account {
        val version = synchronized(lock) { generation }
        val profile = profile(tokens.access, cancel)
        synchronized(lock) {
            cancel?.check()
            checkGeneration(version)
            val next = Pan115Session(profile, tokens)
            store.saveSession(next)
            session = next
            generation++
            refresh = null
        }
        return profile
    }

    fun signOut() = synchronized(lock) {
        store.clearSession()
        generation++
        session = null
        refresh = null
    }

    internal fun checkGeneration(version: Long, expectedAccount: String? = null) {
        if (version != generation || expectedAccount != null && session?.account?.id != expectedAccount) {
            throw Pan115Exception(Pan115Problem.EXPIRED)
        }
    }

    private fun profile(token: String, cancel: Pan115Cancellation? = null): Pan115Account {
        val data = request(PAN115_API, "/open/user/info", bearer = token, cancel = cancel)
            .optObject("data") ?: pan115Invalid()
        val id = data.text("user_id")
        if (!uidPattern.matches(id)) pan115Invalid()
        return Pan115Account(id, data.text("user_name"))
    }

    private fun issuedTokens(response: Pan115JsonObject): Pan115Tokens {
        val data = response.optObject("data") ?: pan115Invalid()
        val access = data.text("access_token")
        val refresh = data.text("refresh_token")
        val seconds = data.optLong("expires_in").takeIf { it in 1..315_360_000 } ?: pan115Invalid()
        if (!tokenPattern.matches(access) || !tokenPattern.matches(refresh) || access == refresh) pan115Invalid()
        return Pan115Tokens(access, refresh, now() + seconds * 1000)
    }

    private fun refreshTokensOnce(previous: Pan115Session, version: Long): Pan115Session {
        val (future, owner) = synchronized(lock) {
            checkGeneration(version)
            val current = session ?: throw Pan115Exception(Pan115Problem.EXPIRED)
            refresh?.let { it to false } ?: run {
                if (current !== previous && !current.tokens.needsAccountCheck) return current
                CompletableFuture<Pan115Session>().also { refresh = it } to true
            }
        }
        if (!owner) return try {
            future.get()
        } catch (e: ExecutionException) {
            throw (e.cause as? Pan115Exception ?: Pan115Exception(Pan115Problem.NETWORK))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw Pan115Exception(Pan115Problem.CANCELLED)
        }
        try {
            var next = synchronized(lock) { checkGeneration(version); session!! }
            if (!next.tokens.needsAccountCheck) {
                val rotated = issuedTokens(request(PASSPORT, "/open/refreshToken",
                    fields = mapOf("refresh_token" to next.tokens.refresh)))
                next = Pan115Session(next.account, Pan115Tokens(rotated.access, rotated.refresh,
                    rotated.expiresAt, next.tokens.expiresAt == null))
                synchronized(lock) {
                    checkGeneration(version)
                    session = next
                    store.saveSession(next)
                }
            }
            if (next.tokens.needsAccountCheck) {
                val refreshed = profile(next.tokens.access)
                synchronized(lock) {
                    checkGeneration(version)
                    if (refreshed.id != next.account.id) {
                        signOut()
                        throw Pan115Exception(Pan115Problem.ACCOUNT_MISMATCH)
                    }
                    next = Pan115Session(refreshed, Pan115Tokens(next.tokens.access, next.tokens.refresh, next.tokens.expiresAt))
                    store.saveSession(next)
                    session = next
                }
            }
            future.complete(next)
            return next
        } catch (failure: Exception) {
            val error = try {
                if (failure is Pan115Exception && failure.code in terminalCodes) synchronized(lock) {
                    if (generation == version) signOut()
                }
                failure
            } catch (storage: Pan115Exception) {
                storage
            }
            val safe = error as? Pan115Exception ?: Pan115Exception(Pan115Problem.NETWORK)
            future.completeExceptionally(safe)
            throw safe
        } finally {
            synchronized(lock) { if (refresh === future) refresh = null }
        }
    }

    internal fun authorized(
        path: String, priority: Pan115Priority, query: Map<String, String> = emptyMap(),
        fields: Map<String, String>? = null, multipart: Boolean = false, write: Pan115Write? = null,
        expectedAccount: String? = null, cancel: Pan115Cancellation? = null
    ): Pan115JsonObject {
        val (version, previous) = synchronized(lock) { generation to session }
        var current = previous ?: throw Pan115Exception(Pan115Problem.EXPIRED)
        checkGeneration(version, expectedAccount)
        val needsRenewal = current.tokens.needsAccountCheck || current.tokens.expiresAt?.let { now() + 60_000 >= it } == true
        if (needsRenewal) current = refreshTokensOnce(current, version)
        fun send() = request(PAN115_API, path, query, fields, multipart, current.tokens.access, priority, write,
            cancel = cancel, before = { checkGeneration(version, expectedAccount) }).also {
            checkGeneration(version, expectedAccount)
        }
        fun clearIfTerminal(error: Pan115Exception) {
            if (error.code in terminalCodes) synchronized(lock) { if (generation == version) signOut() }
        }
        return try {
            send()
        } catch (error: Pan115Exception) {
            clearIfTerminal(error)
            if (needsRenewal || error.code !in expiredCodes) throw error
            current = refreshTokensOnce(current, version)
            try {
                send()
            } catch (retry: Pan115Exception) {
                clearIfTerminal(retry)
                throw retry
            }
        }
    }

    private fun request(
        host: String, path: String, query: Map<String, String> = emptyMap(),
        fields: Map<String, String>? = null, multipart: Boolean = false, bearer: String? = null,
        priority: Pan115Priority = Pan115Priority.INTERACTIVE, write: Pan115Write? = null,
        timeout: Int = 15_000, cancel: Pan115Cancellation? = null, before: () -> Unit = {}
    ): Pan115JsonObject {
        val uri = URI("https://$host$path" + if (query.isEmpty()) "" else "?" + pan115Form(query))
        val boundary = if (multipart) "nlh-" + pan115RandomKey() else ""
        val body = fields?.let { values ->
            if (multipart) buildString {
                for ((key, value) in values) {
                    append("--$boundary\r\nContent-Disposition: form-data; name=\"$key\"\r\n\r\n$value\r\n")
                }
                append("--$boundary--\r\n")
            }.toByteArray() else pan115Form(values).toByteArray()
        }
        val type = if (multipart) "multipart/form-data; boundary=$boundary"
            else "application/x-www-form-urlencoded; charset=UTF-8"
        fun send(): Pan115JsonObject {
            cancel?.check()
            before()
            val response = try {
                transport.request(uri, bearer, body, type, timeout, cancel)
            } catch (error: SocketTimeoutException) {
                cancel?.check()
                if (timeout == 45_000) throw error
                throw Pan115Exception(Pan115Problem.NETWORK)
            } catch (_: IOException) {
                cancel?.check()
                throw Pan115Exception(Pan115Problem.NETWORK)
            }
            val status = response.status
            if (status == 429 || status == 403) {
                val error = Pan115Exception(if (status == 429) Pan115Problem.RATE_LIMITED else Pan115Problem.VERIFICATION, status)
                if (host == PAN115_API) queue.backOff(pan115RetryDelay(response.retryAfter), error)
                throw error
            }
            if (status !in 200..299) throw Pan115Exception(
                if (status == 401) Pan115Problem.EXPIRED else Pan115Problem.REJECTED, status)
            val json = parseResponse(response.body)
            if (json.flag("state") || path == "/open/upload/get_token" && !json.has("state") &&
                (json.text("AccessKeyId").isNotEmpty() || pan115UploadMap(json.opt("data")).text("AccessKeyId").isNotEmpty())) {
                return json
            }
            val code = listOf("code", "errno", "errNo", "errcode").firstNotNullOfOrNull {
                json.text(it).toIntOrNull()?.takeIf { value -> value != 0 }
            }
            val problem = when (code) {
                in throttledCodes -> Pan115Problem.RATE_LIMITED
                in expiredCodes, in terminalCodes -> Pan115Problem.EXPIRED
                else -> Pan115Problem.REJECTED
            }
            val error = Pan115Exception(problem, code)
            if (host == PAN115_API && code in throttledCodes) queue.backOff(pan115RetryDelay(response.retryAfter), error)
            throw error
        }
        return if (host == PAN115_API) queue.run(priority, write, ::send) else send()
    }

    fun listFiles(
        cid: String, offset: Int = 0, requireComplete: Boolean = false,
        priority: Pan115Priority = Pan115Priority.INTERACTIVE, accountId: String? = null,
        cancel: Pan115Cancellation? = null
    ): Pan115Listing {
        if (!pan115CidPattern.matches(cid) || offset < 0) pan115Invalid()
        val limit = if (requireComplete) 500 else 100
        return parseListing(authorized("/open/ufile/files", priority,
            query = mapOf("cid" to cid, "offset" to "$offset", "limit" to "$limit", "show_dir" to "1",
                "record_open_time" to "0"), expectedAccount = accountId, cancel = cancel),
            offset, limit, requireComplete)
    }

    fun resolveDownUrl(pickCode: String, accountId: String, priority: Pan115Priority = Pan115Priority.PLAYBACK): URI {
        if (!Regex("[A-Za-z0-9]+").matches(pickCode)) pan115Invalid()
        val data = authorized("/open/ufile/downurl", priority, fields = mapOf("pick_code" to pickCode),
            multipart = true, expectedAccount = accountId).optObject("data") ?: pan115Invalid()
        return parseDownUrl(data, pickCode)
    }

    fun createFolder(parent: String, name: String, accountId: String? = null, cancel: Pan115Cancellation? = null): Pan115Folder {
        if (!pan115CidPattern.matches(parent) || name.isBlank() || '\u0000' in name) pan115Invalid()
        val data = authorized("/open/folder/add", Pan115Priority.INTERACTIVE,
            fields = mapOf("pid" to parent, "file_name" to name), multipart = true, write = Pan115Write.MUTATION,
            expectedAccount = accountId, cancel = cancel).optObject("data") ?: pan115Invalid()
        val id = data.text("file_id")
        if (!pan115CidPattern.matches(id) || id == "0") pan115Invalid()
        return Pan115Folder(id, data.text("file_name").ifBlank { name })
    }

    fun uploadFile(
        accountId: String, parent: String, name: String, size: Long, open: () -> InputStream,
        cancel: Pan115Cancellation, hashes: Pan115UploadHashes? = null,
        onStage: (Pan115UploadStage) -> Unit = {}, progress: (Long) -> Unit
    ) = uploader.upload(accountId, parent, name, size, open, cancel, hashes, onStage, progress)

    fun deleteFile(accountId: String, parentId: String, fileId: String, cancel: Pan115Cancellation? = null) {
        if (!pan115CidPattern.matches(parentId) || !pan115CidPattern.matches(fileId) || fileId == "0") pan115Invalid()
        authorized(
            "/open/ufile/delete",
            Pan115Priority.INTERACTIVE,
            fields = mapOf("file_ids" to fileId, "parent_id" to parentId),
            multipart = false,
            write = Pan115Write.MUTATION,
            expectedAccount = accountId,
            cancel = cancel
        )
    }

    fun downloadSmallFile(
        pickCode: String,
        accountId: String,
        maxBytes: Int = 2 * 1024 * 1024,
        priority: Pan115Priority = Pan115Priority.PLAYBACK,
        cancel: Pan115Cancellation? = null
    ): ByteArray {
        var current = resolveDownUrl(pickCode, accountId, priority)
        for (hop in 0..4) {
            cancel?.check()
            val conn = openUrl(current)
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", PAN115_USER_AGENT)
            conn.setRequestProperty("Accept-Encoding", "identity")
            try {
                val status = conn.responseCode
                if (status in setOf(301, 302, 303, 307, 308)) {
                    if (hop == 4) break
                    current = Pan115StreamProtocol.redirect(current, conn.getHeaderField("Location"))
                        ?: throw Pan115Exception(Pan115Problem.INVALID_RESPONSE)
                    continue
                }
                if (status !in 200..299) throw Pan115Exception(Pan115Problem.NETWORK, status)
                return conn.inputStream.use { it.readPan115Limit(maxBytes) }
            } finally {
                conn.disconnect()
            }
        }
        throw Pan115Exception(Pan115Problem.NETWORK)
    }

    fun noteOssRateLimit(delay: Long, error: Pan115Exception) = queue.backOff(delay, error)

    companion object {
        fun parseImportedTokens(
            access: String, refresh: String, decode: (String) -> Pan115JsonObject = ::pan115Json
        ): Pair<String, String> {
            val a = access.trim()
            val r = refresh.trim()
            val json = listOf(a, r).firstOrNull { it.startsWith('{') }?.let {
                try {
                    decode(it)
                } catch (_: Pan115Exception) {
                    throw Pan115Exception(Pan115Problem.INVALID_IMPORT)
                }
            }
            val fields = json?.let { it.optObject("data") ?: it }
            val first = fields?.text("access_token")?.ifBlank { fields.text("accessToken") } ?: a
            val second = fields?.text("refresh_token")?.ifBlank { fields.text("refreshToken") } ?: r
            if (!tokenPattern.matches(first) || !tokenPattern.matches(second) || first == second) {
                throw Pan115Exception(Pan115Problem.INVALID_IMPORT)
            }
            return first to second
        }

        fun parseDownUrl(data: Pan115JsonObject, pickCode: String): URI {
            for (key in data.keys()) {
                val entry = data.optObject(key) ?: continue
                if (entry.text("pick_code") != pickCode) continue
                return pan115Https(entry.optObject("url")?.text("url").orEmpty()) ?: pan115Invalid()
            }
            pan115Invalid()
        }

        fun parseListing(data: Pan115JsonObject, offset: Int, limit: Int, requireComplete: Boolean): Pan115Listing {
            val raw = data.optArray("data") ?: pan115Invalid()
            val entries = ArrayList<Pan115Entry>()
            val ids = HashSet<String>()
            for (value in raw) {
                val item = value as? Pan115JsonObject ?: continue
                val id = item.text("fid")
                val name = item.text("fn")
                val type = item.optInt("fc", -1)
                val pick = item.text("pc")
                if (!pan115CidPattern.matches(id) || id == "0" || name.isBlank() || '\u0000' in name ||
                    type !in 0..1 || !ids.add("$type:$id") ||
                    (requireComplete && type == 1 && isPan115Audio(name) && !Regex("[A-Za-z0-9]+").matches(pick))) continue
                fun stamp(key: String) = item.optLong(key).let { if (it in 1..99_999_999_999L) it * 1000 else it.coerceAtLeast(0) }
                entries += Pan115Entry(id, name, type == 0, pick, item.optLong("fs").coerceAtLeast(0),
                    maxOf(stamp("upt"), stamp("uet")), item.text("sha1"))
            }
            val next = offset.toLong() + raw.size
            val total = data.text("count").toIntOrNull()
            val actualOffset = data.text("offset").toIntOrNull()
            if (next > Int.MAX_VALUE || requireComplete && (entries.size != raw.size || raw.size > limit ||
                    data.has("count") && total == null || data.has("offset") && actualOffset == null ||
                    actualOffset != null && actualOffset != offset ||
                    total != null && (next > total || raw.isEmpty() && offset < total))) pan115Invalid()
            val path = data.optArray("path")?.mapNotNull { value ->
                val part = value as? Pan115JsonObject ?: return@mapNotNull null
                val cid = part.text("cid")
                val name = part.text("name")
                if (cid != "0" && pan115CidPattern.matches(cid) && name.isNotBlank()) Pan115Folder(cid, name) else null
            }.orEmpty()
            val nextOffset = next.toInt().takeIf { raw.isNotEmpty() &&
                (if (total != null) next < total else requireComplete || raw.size >= limit) }
            return Pan115Listing(entries, nextOffset, path, total)
        }
    }
}
