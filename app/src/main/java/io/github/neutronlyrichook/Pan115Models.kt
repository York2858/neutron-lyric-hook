package io.github.neutronlyrichook

import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal const val PAN115_USER_AGENT = "NeutronLyricHook/1.0"
internal const val PAN115_DEFAULT_PORT = 47115
internal const val PAN115_META_BYTES = 256 * 1024
internal const val PAN115_MAX_MOOV_BYTES = 8 * 1024 * 1024
internal const val PAN115_UNENRICHED = 0
internal const val PAN115_PARSED_NO_TAGS = 1
internal const val PAN115_PARSED_TAGS_OK = 2
internal const val REQ_PAN115_PICK_FILES = 0x4349
internal const val REQ_PAN115_PICK_FOLDER = 0x434A

internal val pan115AudioExtensions = setOf(
    "m4a", "m4b", "flac", "mp3", "wav", "dsf", "dff", "ogg", "oga", "opus", "aac",
    "ape", "wv", "aiff", "aif", "wma", "alac", "tak", "tta", "mka", "ac3", "mpc"
)
internal val pan115LyricExtensions = setOf("ttml", "lrc", "qrc", "krc", "yrc", "srt", "txt")
private val remoteScheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")
internal fun isRemoteTrackPath(path: String?) = path != null && remoteScheme.containsMatchIn(path)
internal fun pan115Extension(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
internal fun pan115StemKey(name: String) = name.substringBeforeLast('.', name).trim().lowercase(Locale.ROOT)
internal fun isPan115Audio(name: String) = pan115Extension(name) in pan115AudioExtensions
internal fun isPan115Lyric(name: String) = pan115Extension(name) in pan115LyricExtensions
internal fun pan115LyricPriority(ext: String) = when (ext.lowercase(Locale.ROOT)) {
    "ttml" -> 5
    "qrc", "krc", "yrc" -> 4
    "lrc" -> 3
    "srt" -> 2
    "txt" -> 1
    else -> 0
}
internal fun isPan115SourcePath(path: String?) =
    path?.startsWith("http://127.0.0.1:") == true && path.substringAfter(":", "").contains("/p115/")

internal fun pan115EncodeSegment(value: String): String = buildString {
    for (raw in value.toByteArray()) {
        val b = raw.toInt() and 255
        if (b in 65..90 || b in 97..122 || b in 48..57 || b in intArrayOf(45, 46, 95, 126)) {
            append(b.toChar())
        } else {
            append('%').append("0123456789ABCDEF"[b shr 4]).append("0123456789ABCDEF"[b and 15])
        }
    }
}

internal fun pan115DecodeSegment(segment: String): String {
    if ('%' !in segment) return segment
    fun hex(c: Char) = when (c) {
        in '0'..'9' -> c - '0'
        in 'A'..'F' -> c - 'A' + 10
        in 'a'..'f' -> c - 'a' + 10
        else -> -1
    }
    fun byteAt(index: Int): Int {
        if (index + 2 >= segment.length || segment[index] != '%') return -1
        val high = hex(segment[index + 1])
        val low = hex(segment[index + 2])
        return if (high < 0 || low < 0) -1 else (high shl 4) or low
    }
    return buildString(segment.length) {
        var index = 0
        while (index < segment.length) {
            val first = byteAt(index)
            val length = when (first) {
                in 0..0x7f -> 1
                in 0xc2..0xdf -> 2
                in 0xe0..0xef -> 3
                in 0xf0..0xf4 -> 4
                else -> 0
            }
            var codePoint = if (length <= 1) first else first and (0x7f shr length)
            var valid = length > 0
            for (offset in 1 until length) {
                val next = byteAt(index + 3 * offset)
                if (next !in 0x80..0xbf) {
                    valid = false
                    break
                }
                codePoint = (codePoint shl 6) or (next and 0x3f)
            }
            if (valid && (length != 3 || codePoint >= 0x800) && (length != 4 || codePoint in 0x10000..0x10ffff) &&
                codePoint !in 0xd800..0xdfff) {
                appendCodePoint(codePoint)
                index += length * 3
            } else {
                append(segment[index++])
            }
        }
    }
}

internal fun pan115DecodePath(path: String): String = pan115DecodeSegment(path)

internal fun pan115DisplayName(path: String) =
    pan115DecodeSegment(path.substringAfterLast('/'))

private val pan115DirectoryRoute = Regex("(?:[^/]+/)?r/([0-9]+)(?:/(.+))?")

internal fun pan115DirectoryDisplayName(rawPathOrName: String?, sourceName: (String) -> String?): String? {
    if (!isPan115SourcePath(rawPathOrName) && rawPathOrName?.startsWith("/p115/") != true) return null
    val route = rawPathOrName.orEmpty().substringAfter("/p115/", "").trimEnd('/')
    val match = pan115DirectoryRoute.matchEntire(route) ?: return null
    if (match.groupValues[2].isEmpty()) return sourceName(match.groupValues[1])
    return pan115DecodeSegment(route.substringAfterLast('/')).takeIf { it.isNotBlank() }
}

internal fun pan115RandomKey(size: Int = 16): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(size).also(SecureRandom()::nextBytes))

internal fun pan115Https(value: String): URI? = runCatching { URI(value) }.getOrNull()?.takeIf {
    it.scheme.equals("https", true) && !it.host.isNullOrEmpty() && it.rawUserInfo == null && it.rawFragment == null
}

internal data class Pan115Account(val id: String, val name: String)
internal class Pan115Tokens(
    val access: String,
    val refresh: String,
    val expiresAt: Long?,
    val needsAccountCheck: Boolean = false
)
internal class Pan115Session(val account: Pan115Account, val tokens: Pan115Tokens)
internal class Pan115DeviceAuth(val uid: String, val time: String, val sign: String, val qrText: String, val verifier: String)
internal data class Pan115Folder(val id: String, val name: String)
internal data class Pan115Entry(
    val id: String, val name: String, val isDirectory: Boolean, val pickCode: String,
    val size: Long, val modified: Long, val sha1: String
)
internal data class Pan115Listing(
    val entries: List<Pan115Entry>, val nextOffset: Int?, val path: List<Pan115Folder>, val total: Int?
)
internal data class Pan115SourceRecord(val id: Int, val accountId: String, val rootCid: String, val name: String)
internal data class Pan115DirRecord(
    val sourceId: Int, val cid: String, val route: String, val guid: Long, val parent: Long, val name: String = ""
)
internal data class Pan115FileRecord(
    val sourceId: Int, val fileId: String, val cid: String, val route: String, val guid: Long, val dirGuid: Long,
    val name: String, val pickCode: String, val size: Long, val modified: Long, val sha1: String,
    val metadata: Pan115Metadata, val enriched: Boolean = false, val enrichState: Int = PAN115_UNENRICHED
)
internal data class Pan115CachedMeta(
    val guid: Long, val title: String, val artist: String, val album: String, val albumArtist: String,
    val durationMs: Long, val enrichState: Int
)

internal fun Pan115FileRecord.cachedMeta() = with(metadata) {
    Pan115CachedMeta(guid, title, artist, album, albumArtist, durationMs, enrichState)
}

internal fun pan115LegacyEnrichState(artist: String, album: String, durationMs: Long, sourceName: String) =
    if (artist.isBlank() || album.isBlank() || album == sourceName || durationMs <= 0) PAN115_UNENRICHED
    else PAN115_PARSED_TAGS_OK

private val encodedPan115Field = Regex("%[0-9A-Fa-f]{2}")

internal fun pan115PlaybackField(host: String, cached: String?, enrichState: Int?, isTitle: Boolean = false): String {
    fun clean(value: String): String {
        val display = when {
            isRemoteTrackPath(value) && isTitle -> value.substringBefore('?').substringAfterLast('/')
            isRemoteTrackPath(value) -> ""
            else -> value
        }
        return pan115DecodeSegment(display).trim().takeUnless {
            it.startsWith("Unknown ", ignoreCase = true) || isRemoteTrackPath(it) ||
                "http://127.0.0.1:" in it || encodedPan115Field.containsMatchIn(it)
        }.orEmpty()
    }
    val fallback = clean(cached.orEmpty())
    if (enrichState == PAN115_PARSED_TAGS_OK && fallback.isNotBlank()) return fallback
    val hostValue = host.trim()
    if (hostValue.isNotEmpty() && !hostValue.startsWith("Unknown ", ignoreCase = true) &&
        !isRemoteTrackPath(hostValue) && !encodedPan115Field.containsMatchIn(hostValue) &&
        "http://127.0.0.1:" !in hostValue) return hostValue
    return fallback.ifBlank { clean(hostValue) }
}

internal fun applyPan115PlaybackMetadata(current: PlaybackSnapshot, guid: Long, meta: Pan115CachedMeta): PlaybackSnapshot? {
    if (guid == 0L || current.guid != guid || meta.guid != guid) return null
    return current.copy(
        title = pan115PlaybackField(current.title, meta.title, meta.enrichState, isTitle = true),
        artist = pan115PlaybackField(current.artist, meta.artist, meta.enrichState),
        album = pan115PlaybackField(current.album, meta.album, meta.enrichState),
        durationMs = meta.durationMs.takeIf { it > 0L && (meta.enrichState == PAN115_PARSED_TAGS_OK || current.durationMs <= 0) }
            ?: current.durationMs
    )
}

internal fun ParsedLyrics.hasPan115LocalLyrics(): Boolean = lines.isNotEmpty() &&
    (source.startsWith("115 外部歌词") || source.startsWith("本地歌词支持") || sourcePath != null)
internal data class Pan115LyricRecord(
    val sourceId: Int, val fileId: String, val cid: String, val stemKey: String,
    val name: String, val ext: String, val pickCode: String, val size: Long, val modified: Long
)
internal enum class Pan115Problem(val label: String) {
    INVALID_IMPORT("令牌格式无效"), INVALID_RESPONSE("115 返回了无效数据"), EXPIRED("115 会话已失效"),
    ACCOUNT_MISMATCH("访问令牌和刷新令牌对应不同账号"), RATE_LIMITED("115 请求过于频繁，请稍后重试"),
    VERIFICATION("115 暂时拒绝请求，请稍后重试"), REJECTED("115 拒绝了请求"), NETWORK("115 网络连接失败"),
    STORAGE("无法访问 115 安全存储"), CANCELLED("已取消"), HOST_DATABASE("中子曲库写入失败"),
    LOCAL_FILE("无法读取本地音频文件"), UNAVAILABLE("115 服务暂不可用")
}
internal enum class Pan115UploadStage(val label: String) {
    HASH("计算校验值"), WAITING("等待传输"), INITIALIZE("初始化上传"), PROOF("二次校验"), CREDENTIALS("获取上传凭证"),
    SEND("传输文件"), CONFIRM("确认云端文件")
}
internal class Pan115Exception(
    val problem: Pan115Problem, val code: Int? = null, val stage: Pan115UploadStage? = null
) : Exception(listOfNotNull(stage?.label, problem.label, code?.toString()).joinToString(" · "))

internal data class Pan115SyncProgress(
    val sourceId: Int, val directories: Int = 0, val tracks: Int = 0, val message: String = ""
)
internal data class Pan115FileProgress(
    val slot: Int, val name: String, val phase: Pan115UploadStage, val bytes: Long, val size: Long
)
internal data class Pan115UploadProgress(
    val done: Int = 0, val total: Int = 0, val message: String = "",
    val bytesPerSecond: Long = 0, val fraction: Double = 0.0, val slots: Int = 0,
    val files: List<Pan115FileProgress> = emptyList()
)
internal enum class Pan115UploadState { PENDING, RUNNING, DONE, SKIPPED, FAILED }
internal data class Pan115UploadItem(
    val id: Long = 0, val accountId: String, val rootCid: String, val uri: String, val name: String,
    val directories: List<String>, val size: Long, val skipExisting: Boolean,
    val state: Pan115UploadState = Pan115UploadState.PENDING, val error: String = ""
)

internal class Pan115Cancellation {
    private val cancelled = AtomicBoolean()
    private val active = mutableSetOf<() -> Unit>()
    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        val connections = synchronized(active) { active.toList() }
        connections.forEach { runCatching(it) }
    }
    fun check() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw Pan115Exception(Pan115Problem.CANCELLED)
    }
    fun <T> withDisconnect(disconnect: () -> Unit, action: () -> T): T {
        synchronized(active) { check(); active.add(disconnect) }
        try {
            check()
            return action()
        } finally {
            synchronized(active) { active.remove(disconnect) }
        }
    }
}
