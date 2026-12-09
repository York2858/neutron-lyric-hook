package io.github.neutronlyrichook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.util.LruCache
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.text.Collator
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.max

object LyricResolver {
    private const val TAG = "NeutronLyricHook"
    private const val NEUTRON_DB_PATH = "/storage/emulated/0/NeutronMP/neutronmp.db"
    private val LOCAL_PROVIDER_URIS = listOf(
        Uri.parse("content://io.github.proify.lyricon.localprovider.state"),
        Uri.parse("content://io.github.proify.lyricon.localprovider.XposedService")
    )

    private class DbLookupTables(
        val loadedAtMs: Long,
        val artists: HashMap<Long, String>,
        val albums: HashMap<Long, String>,
        val dirs: HashMap<Long, String>,
        val arts: HashMap<Long, String>
    )

    private const val LOOKUP_CACHE_TTL_MS = 5 * 60_000L
    private const val CONTAINER_CACHE_TTL_MS = 60_000L
    private const val MAX_TRACK_DETAIL_CACHE = 120_000

    private val coverCache = LruCache<Long, Bitmap>(192)
    private val noCoverCache = LruCache<Long, Boolean>(2048)

    private val dbLookupLock = Any()
    @Volatile
    private var cachedLookupTables: DbLookupTables? = null
    private val trackDetailCache = ConcurrentHashMap<Long, QueueTrackItem>()

    private val queueCacheLock = Any()
    private var cachedContainerKey: String = ""
    private var cachedContainerAtMs: Long = 0L
    private var cachedContainerTracks: List<QueueTrackItem> = emptyList()

    private val TIME_TAG_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val OFFSET_REGEX = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
    private val TRANSLATION_LINE_PREFIX_REGEX = Regex("(?:\u200B|【译】|\\[译]|\\[trans])\\s*(.*)$", RegexOption.IGNORE_CASE)
    private val META_TAG_REGEX = Regex("""^\[(?:ti|ar|al|au|by|offset|re|ve|length|id|kana|trans|roma):.*]$""", RegexOption.IGNORE_CASE)
    private val INLINE_WORD_TIME_REGEX = Regex("""<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")
    private val BG_WRAPPER_REGEX = Regex("""^\[bg:\s*(.*)]$""", RegexOption.IGNORE_CASE)
    private val INVISIBLE_ROLE_PREFIX_REGEX = Regex(
        """^((?:v|voice\s*[-_]?\s*)\d+|bg)\s*[:：]\s*(.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val MULTI_VOICE_ROLE_PREFIX_REGEX = Regex(
        """^(?:v|voice\s*[-_]?\s*)\d+\s*(?:[&/+]|and)\s*(?:v|voice\s*[-_]?\s*)?\d+\s*[:：]\s*(.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val BRACKET_ROLE_PREFIX_REGEX = Regex(
        """^\[((?:v|voice\s*[-_]?\s*)\d+|bg|合)\s*[:：]?]\s*(.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val SPACE_VOICE_ROLE_PREFIX_REGEX = Regex(
        """^(voice\s*[-_]?\s*\d+)(?:\s+(.*)|\s*)$""",
        RegexOption.IGNORE_CASE
    )
    private val TIMED_INVISIBLE_ROLE_REGEX = Regex(
        """^(\s*(?:<\d{1,3}:\d{2}(?:[.:]\d{1,3})?>|\[\d{1,3}:\d{2}(?:[.:]\d{1,3})?])\s*)((?:v|voice\s*[-_]?\s*)\d+|bg)\s*[:：]\s*""",
        RegexOption.IGNORE_CASE
    )
    private val VOICE_NUMBER_ROLE_REGEX = Regex(
        """^(?:v|voice\s*[-_]?\s*)(\d+)$""",
        RegexOption.IGNORE_CASE
    )
    private val VISIBLE_ROLE_PREFIX_REGEX = Regex("""^([^\s:：]{1,15})\s*[:：]""")
    private val INSTRUMENTAL_PLACEHOLDER_REGEX = Regex(
        """^(?:纯音乐[，,\s]*请欣赏|純音樂[，,\s]*請欣賞|纯音乐|純音樂|instrumental(?:\s*only)?|music\s*only|no\s*lyrics?)$""",
        RegexOption.IGNORE_CASE
    )
    private val KRC_YRC_LINE_REGEX = Regex("""^\[(\d+),(\d+)](.*)$""")
    private val KRC_WORD_REGEX = Regex("""<(\d+),(\d+),\d+>""")
    private val YRC_WORD_REGEX = Regex("""\((\d+),(\d+),\d+\)""")
    private val QRC_WORD_REGEX = Regex("""(.*?)\((\d+),(\d+)\)""")
    private val LYRICIFY_ATTR_REGEX = Regex("""^\[(\d+)]""")
    private val PLACEHOLDER_SLASH_REGEX = Regex("""^[／/\s]+$""")
    private val CJK_CHAR_REGEX = Regex("[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\u1100-\u11ff\u3130-\u318f\uac00-\ud7af]")
    private val JAPANESE_KANA_REGEX = Regex("[\u3040-\u30ff]")
    private val LATIN_CHAR_REGEX = Regex("[A-Za-z]")
    private val STAFF_ROLE_EXACT = setOf(
        "词", "曲", "鼓", "后期", "视觉", "录音", "混音", "混缩", "母带", "企划", "统筹", "出品", "发行",
        "人声", "vocal", "vocals", "mix", "master", "a&r", "staff", "合音", "program", "打击乐", "和声",
        "箱琴", "电吉它", "笛子", "缩混", "古筝", "笛箫", "双簧管", "口琴", "鼓手", "长笛", "萨克斯", "长号",
        "小号", "詞", "和音", "pgm", "後期", "視覺", "錄音", "混縮", "母帶", "企劃", "統籌", "發行", "人聲",
        "打擊樂", "和聲", "電吉他", "電吉它", "縮混", "古箏", "笛簫", "雙簧管", "長笛", "薩克斯", "長號", "小號",
        "words", "melody", "drums", "post-production", "visual", "visuals", "recording", "mixdown",
        "distribution", "release", "voices", "backing vocal", "chorus", "percussion", "harmony",
        "acoustic guitar", "electric guitar", "flute", "bamboo flute", "guzheng", "zither", "oboe",
        "harmonica", "drummer", "saxophone", "sax", "trombone", "trumpet"
    )
    private val STAFF_ROLE_KEYWORDS = listOf(
        "作词", "作曲", "编曲", "制作", "吉他", "贝斯", "贝司", "键盘", "钢琴", "合成器", "监制", "口哨",
        "midi", "棚", "室", "弦乐", "管乐", "提琴", "程序", "编写", "演唱", "原唱", "翻唱", "文案", "设计",
        "封面", "总监", "声乐", "指导", "混音", "混缩", "母带", "企划", "出品", "发行", "统筹", "策划", "伴奏",
        "人声", "录音", "营销", "录制", "公司", "乐器", "编程", "编辑", "著作", "项目", "经纪", "混录", "合作",
        "推广", "原曲", "顾问", "艺人", "版权", "特别", "合唱团", "lyricist", "composer", "compose", "arranger",
        "arrange", "producer", "produce", "guitar", "bass", "drum", "keyboard", "piano", "synth", "strings",
        "mixing", "mastering", "record", "studio", "engineer", "director", "writer", "written", "instrumental",
        "programmed", "programming", "music", "lyric", "lyrics", "作詞", "編曲", "製作", "貝斯", "貝司",
        "鍵盤", "鋼琴", "監製", "監制", "弦樂", "管樂", "編寫", "設計", "總監", "聲樂", "指導", "混縮", "母帶",
        "企劃", "發行", "統籌", "策劃", "人聲", "錄音", "營銷", "錄製", "樂器", "編程", "編輯", "項目", "經紀",
        "混錄", "推廣", "顧問", "藝人", "版權", "特別", "合唱團", "arrangement", "production", "keyboards",
        "executive producer", "whistle", "brass", "winds", "violin", "cello", "singer", "cover", "copywriter",
        "design", "designer", "art", "coach", "guide", "present", "publisher", "publish", "planner",
        "accompaniment", "backing track", "marketing", "instrument", "instruments", "edit", "editing",
        "project", "manager", "management", "feat", "featuring", "promotion", "consultant", "advisor",
        "artist", "choir"
    )
    private val GROUP_ROLE_NAMES = setOf("合", "合唱", "both", "all", "together", "v1000")
    private val BG_ROLE_NAMES = setOf("bg", "和声", "和音", "伴唱", "chorus", "harmony", "backing", "bvo")
    private val NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}]""")
    internal val PGUID_REGEX = Regex("""PGUID:(-?\d+)""")
    internal val PTYPE_REGEX = Regex("""PTYPE:(-?\d+)""")
    internal val EGUID_REGEX = Regex("""EGUID:(-?\d+)""")
    internal val TYPE_REGEX = Regex("""\bTYPE:(-?\d+)""")
    internal val GUID_REGEX = Regex("""\bGUID:(-?\d+)""")

    fun resolve(guid: Long, title: String, artist: String): ParsedLyrics =
        resolve(null, guid, title, artist)

    fun resolve(context: Context?, guid: Long, title: String, artist: String): ParsedLyrics {
        val trackPath = findTrackPathInDb(context, guid)
        val (qualityLabel, isLossless) = detectAudioQuality(trackPath)
        val audioFile = trackPath?.let { File(it) }?.takeIf { it.exists() }

        // 1. Collect matching files from same-folder sidecars and Neutron's preferred music directories.
        // Prefer TTML / word-by-word LRC over plain line-by-line LRC when multiple files match the track.
        var bestLocal: ParsedLyrics? = null
        var bestLocalScore = -1

        fun considerCandidate(candidate: ParsedLyrics?, basePriority: Int) {
            if (candidate == null || candidate.lines.isEmpty()) return
            val score = scoreLyricsRichness(candidate) + basePriority
            if (bestLocal == null || score > bestLocalScore) {
                bestLocal = candidate
                bestLocalScore = score
            }
        }

        val matchingFiles = collectCandidateLyricFiles(context, audioFile, title, artist)
        for ((file, tierBonus) in matchingFiles) {
            val parsed = parseLyricFile(file)
            considerCandidate(parsed, tierBonus)
        }

        // 2. Embedded tags in the audio file & Neutron's sqlite plist_lyrics table
        if (audioFile != null) {
            extractEmbeddedLyrics(audioFile)?.let { embedded ->
                considerCandidate(parseLyricText(embedded, source = "内嵌歌词"), basePriority = 40)
            }
        }
        findDbLyrics(context, guid)?.let { dbRaw ->
            considerCandidate(parseLyricText(dbRaw, source = "DB 歌词"), basePriority = 30)
        }

        // 3. Fallback (or upgrade to word-by-word/duet if no local word-timed/TTML exists): 本地歌词支持
        val currentBest = bestLocal
        val currentPlaceholder = currentBest != null && isPlaceholderLyrics(currentBest)
        if (context != null && (currentBest == null || currentPlaceholder || !currentBest.hasWordTiming || !currentBest.hasDuet)) {
            queryLocalProvider(context, title, artist, trackPath)?.let { lp ->
                val lpPlaceholder = isPlaceholderLyrics(lp)
                val lpScore = scoreLyricsRichness(lp) + if (currentBest == null) 200 else 15
                val canReplace = currentBest == null ||
                    (!lpPlaceholder &&
                        (currentPlaceholder ||
                            ((!currentBest.hasDuet || lp.hasDuet) &&
                                ((lp.hasWordTiming && !currentBest.hasWordTiming) || lpScore > bestLocalScore))))
                if (canReplace) {
                    bestLocal = lp
                    bestLocalScore = lpScore
                }
            }
        }

        return bestLocal?.copy(
            qualityLabel = qualityLabel,
            isLossless = isLossless,
            audioPath = audioFile?.absolutePath
        )
            ?: ParsedLyrics.EMPTY.copy(
                qualityLabel = qualityLabel,
                isLossless = isLossless,
                audioPath = audioFile?.absolutePath
            )
    }

    internal fun isPlaceholderLyrics(lyrics: ParsedLyrics): Boolean {
        if (lyrics.lines.isEmpty()) return true
        if (lyrics.lines.size > 2) return false
        return lyrics.lines.all { line ->
            val text = line.text.trim()
            text.isEmpty() || INSTRUMENTAL_PLACEHOLDER_REGEX.matches(text)
        }
    }

    private fun scoreLyricsRichness(lyrics: ParsedLyrics): Int {
        if (isPlaceholderLyrics(lyrics)) return 10
        val wordLineCount = lyrics.lines.count { it.words.size > 1 || (it.words.size == 1 && it.words[0].endMs > it.words[0].beginMs) }
        val hasTrans = lyrics.lines.any { !it.translation.isNullOrBlank() }
        var score = 0
        if (lyrics.synced) score += 100
        if (wordLineCount > 0) score += 300 + wordLineCount.coerceAtMost(100)
        if (lyrics.source.contains("TTML", ignoreCase = true)) score += 60
        if (lyrics.hasDuet) score += 40
        if (hasTrans) score += 20
        return score
    }

    private fun parseLyricFile(file: File): ParsedLyrics? {
        return runCatching {
            val raw = readTextAutoEncoding(file.readBytes())
            val parsed = if (file.extension.equals("ttml", ignoreCase = true)) {
                parseTtml(raw, source = "TTML")
            } else {
                val lrc = parseLyricText(raw, source = "LRC")
                if (lrc.hasWordTiming && lrc.source == "LRC") {
                    lrc.copy(source = "逐字 LRC")
                } else {
                    lrc
                }
            }
            parsed.copy(sourcePath = file.absolutePath)
        }.getOrNull()
    }

    private fun resolveDbFile(context: Context?): File? {
        val candidates = ArrayList<File>(3)
        if (context != null) {
            candidates.add(File(context.filesDir, "NeutronMP/neutronmp.db"))
        }
        candidates.add(File("/data/data/com.neutroncode.mp/files/NeutronMP/neutronmp.db"))
        candidates.add(File(NEUTRON_DB_PATH))
        return candidates.firstOrNull { it.isFile }
    }

    private fun detectAudioQuality(trackPath: String?): Pair<String, Boolean> {
        if (trackPath.isNullOrBlank()) return "" to false
        val file = File(trackPath)
        val ext = file.extension.lowercase()
        return when {
            ext in setOf("flac", "wav", "ape", "wv", "dsf", "dff", "aiff", "aif", "alac") -> "无损" to true
            ext == "m4a" || ext == "mp4" -> {
                val isAlac = runCatching {
                    val buf = ByteArray(16 * 1024)
                    file.inputStream().use { ins ->
                        val n = ins.read(buf)
                        if (n > 0) String(buf, 0, n, StandardCharsets.ISO_8859_1).contains("alac") else false
                    }
                }.getOrDefault(false)
                if (isAlac) "无损" to true else "AAC" to false
            }
            ext.isNotBlank() -> ext.uppercase() to false
            else -> "" to false
        }
    }

    fun findAudioFilePathByGuid(context: Context?, guid: Long): String? = findTrackPathInDb(context, guid)

    private fun findTrackPathInDb(context: Context?, guid: Long): String? {
        if (guid == 0L) return null
        val dbFile = resolveDbFile(context) ?: return null
        return try {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery(
                    """
                    SELECT d.path, m.filename
                    FROM plist_music_details m
                    JOIN plist_directory d ON m.loc = d.guid
                    WHERE m.guid = ?
                    LIMIT 1
                    """.trimIndent(),
                    arrayOf(guid.toString())
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        val dir = cursor.getString(0) ?: return null
                        val name = cursor.getString(1) ?: return null
                        File(dir, name).absolutePath
                    } else null
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: DB track lookup failed for guid=$guid: ${t.message}")
            null
        }
    }

    private fun findDbLyrics(context: Context?, guid: Long): String? {
        if (guid == 0L) return null
        val dbFile = resolveDbFile(context) ?: return null
        return try {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery(
                    "SELECT data FROM plist_lyrics WHERE guid = ? LIMIT 1",
                    arrayOf(guid.toString())
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun collectPreferredDirs(context: Context?, audioFile: File?): List<Pair<File, Int>> {
        val seen = LinkedHashMap<String, Pair<File, Int>>()
        fun addDir(path: String?, priority: Int) {
            if (path.isNullOrBlank()) return
            val f = File(path)
            if (!f.isDirectory || f.name.equals(".thumbnails", ignoreCase = true)) return
            val key = f.absolutePath
            val prev = seen[key]
            if (prev == null || priority > prev.second) {
                seen[key] = f to priority
            }
        }

        // Highest priority: same folder as audio file
        audioFile?.parentFile?.let { addDir(it.absolutePath, 80) }

        // Neutron configured top-level and indexed music directories
        resolveDbFile(context)?.let { dbFile ->
            runCatching {
                SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("SELECT path FROM plist_directory_top_level", null).use { c ->
                        while (c.moveToNext()) addDir(c.getString(0), 65)
                    }
                    db.rawQuery("SELECT path FROM plist_directory", null).use { c ->
                        while (c.moveToNext()) addDir(c.getString(0), 55)
                    }
                }
            }
        }

        // LocalProvider shared lyric paths if present in Neutron prefs
        if (context != null) {
            runCatching {
                val prefs = context.getSharedPreferences("lyric_paths", Context.MODE_PRIVATE)
                val rawJson = prefs.getString("paths", null)
                if (!rawJson.isNullOrBlank()) {
                    val arr = JSONObject(rawJson).optJSONArray("paths")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            addDir(arr.optString(i), 50)
                        }
                    }
                }
            }
        }

        // Standard Android lyric & music roots
        addDir("/storage/emulated/0/Lyrics", 45)
        addDir("/storage/emulated/0/Music", 40)
        addDir("/storage/emulated/0/Download", 35)
        addDir("/storage/emulated/0/Download/MiShare", 35)

        return seen.values.toList()
    }

    private fun comparable(text: String?): String {
        if (text.isNullOrBlank()) return ""
        return NON_ALNUM_REGEX.replace(text.lowercase(), "")
    }

    private fun collectCandidateLyricFiles(
        context: Context?,
        audioFile: File?,
        title: String,
        artist: String
    ): List<Pair<File, Int>> {
        val baseName = audioFile?.nameWithoutExtension.orEmpty()
        val normBase = comparable(baseName)
        val normTitle = comparable(title)
        val normArtist = comparable(artist)
        val cleanedTitle = title.replace(Regex("""^\s*\d+[._\-\s]+"""), "").trim()
        val normCleanTitle = comparable(cleanedTitle)
        val shortTitle = cleanedTitle.replace(Regex("""\s*[\(\[（【].*?[\)\]）】]\s*"""), " ").trim()
        val normShortTitle = comparable(shortTitle)

        val seenPaths = HashSet<String>()
        val results = ArrayList<Pair<File, Int>>()

        fun matchScore(file: File, dirPriority: Int): Int? {
            if (!file.isFile) return null
            val ext = file.extension.lowercase()
            if (ext !in setOf("ttml", "lrc", "elrc", "yrc", "qrc", "krc", "lys")) return null
            val stem = file.nameWithoutExtension
            val normStem = comparable(stem)
            val extBonus = when (ext) {
                "ttml" -> 25
                "elrc", "yrc", "qrc", "krc", "lys" -> 15
                else -> 0
            }

            if (baseName.isNotEmpty() && stem.equals(baseName, ignoreCase = true)) {
                return dirPriority + 50 + extBonus
            }
            if (title.isNotBlank() && stem.equals(title.trim(), ignoreCase = true)) {
                return dirPriority + 45 + extBonus
            }
            if (normBase.length >= 2 && normStem == normBase) {
                return dirPriority + 40 + extBonus
            }
            if (normTitle.isNotEmpty() && normArtist.length >= 2 &&
                (normStem == "$normArtist$normTitle" || normStem == "$normTitle$normArtist")
            ) {
                return dirPriority + 38 + extBonus
            }
            if (normCleanTitle.isNotEmpty() && normArtist.length >= 2 &&
                (normStem == "$normArtist$normCleanTitle" || normStem == "$normCleanTitle$normArtist")
            ) {
                return dirPriority + 36 + extBonus
            }
            if (normTitle.length >= 2 && normStem == normTitle) {
                return dirPriority + 35 + extBonus
            }
            if (normShortTitle.length >= 2 && normShortTitle != normCleanTitle) {
                if (normArtist.length >= 2 &&
                    (normStem == "$normArtist$normShortTitle" || normStem == "$normShortTitle$normArtist")
                ) {
                    return dirPriority + 34 + extBonus
                }
                if (normStem == normShortTitle) {
                    return dirPriority + 30 + extBonus
                }
            }
            if (normCleanTitle.length >= 2 && normStem.startsWith(normCleanTitle)) {
                val hasArtist = normArtist.length >= 2 && normStem.contains(normArtist)
                if (normCleanTitle.length >= 3 || hasArtist) {
                    return dirPriority + 25 + (if (hasArtist) 10 else 0) + extBonus
                }
            }
            if (normTitle.length >= 2 && normArtist.length >= 2 &&
                normStem.contains(normTitle) && normStem.contains(normArtist)
            ) {
                return dirPriority + 25 + extBonus
            }
            if (normTitle.length >= 3 && normStem.contains(normTitle)) {
                // Match files named e.g. "WINDY SUMMER-中文-TTML-双语.ttml"
                if (stem.startsWith(title.trim(), ignoreCase = true) ||
                    (cleanedTitle.isNotBlank() && stem.startsWith(cleanedTitle, ignoreCase = true))
                ) {
                    return dirPriority + 22 + extBonus
                }
            }
            return null
        }

        fun scanDir(dir: File, dirPriority: Int, depth: Int) {
            val files = dir.listFiles() ?: return
            for (f in files) {
                if (f.isFile) {
                    val s = matchScore(f, dirPriority)
                    if (s != null && seenPaths.add(f.absolutePath)) {
                        results.add(f to s)
                    }
                } else if (depth < 1 && f.isDirectory && !f.name.startsWith(".")) {
                    scanDir(f, dirPriority - 5, depth + 1)
                }
            }
        }

        for ((dir, priority) in collectPreferredDirs(context, audioFile)) {
            scanDir(dir, priority, 0)
        }
        return results
    }

    private fun queryLocalProvider(
        context: Context,
        title: String,
        artist: String,
        trackPath: String?
    ): ParsedLyrics? {
        if (title.isBlank() && trackPath.isNullOrBlank()) return null
        return try {
            val args = Bundle().apply {
                if (title.isNotBlank()) putString("title", title)
                if (artist.isNotBlank()) putString("artist", artist)
                if (!trackPath.isNullOrBlank()) putString("path", trackPath)
            }
            var result: Bundle? = null
            var lastError: Throwable? = null
            for (uri in LOCAL_PROVIDER_URIS) {
                try {
                    result = context.contentResolver.call(uri, "find", null, args)
                    if (result != null) break
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            if (result == null) {
                if (lastError != null) {
                    XposedBridge.log("$TAG: localprovider query skipped/failed: ${lastError.javaClass.simpleName}: ${lastError.message}")
                }
                return null
            }
            val rawTtml = result.getString("ttml")
            if (!rawTtml.isNullOrBlank()) {
                val parsed = parseTtml(rawTtml, source = "本地歌词支持 TTML")
                if (parsed.lines.isNotEmpty()) return parsed
            }
            val songJson = result.getString("song")
            if (!songJson.isNullOrBlank()) {
                val parsed = parseLocalProviderSongJson(songJson, source = "本地歌词支持")
                if (parsed.lines.isNotEmpty()) return parsed
            }
            null
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: localprovider query skipped/failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    fun parseLocalProviderMetadataJson(rawJson: String): Pair<String, ParsedLyrics>? {
        if (rawJson.isBlank()) return null
        return try {
            val obj = JSONObject(rawJson)
            val songName = obj.optString("songName", "").trim()
            if (obj.optBoolean("noLyric", false)) return null

            val ttml = obj.optString("ttml", "").trim()
            val rawLyric = obj.optString("rawLyric", "").trim()
            val plainLyric = obj.optString("lyric", "").trim()
            val transLyric = obj.optString("translationLyric", "").trim()

            val parsedBase = when {
                ttml.isNotEmpty() -> parseTtml(ttml, source = "本地歌词支持 TTML")
                rawLyric.isNotEmpty() -> parseLyricText(rawLyric, source = "本地歌词支持")
                plainLyric.isNotEmpty() -> parseLyricText(plainLyric, source = "本地歌词支持")
                else -> ParsedLyrics.EMPTY
            }
            if (parsedBase.lines.isEmpty()) return null

            val merged = if (transLyric.isNotEmpty() && parsedBase.lines.all { it.translation.isNullOrBlank() }) {
                val transParsed = parseLyricText(transLyric, source = "trans")
                if (transParsed.lines.isNotEmpty()) {
                    val transByAgentTime = LinkedHashMap<Pair<Long, String?>, String>()
                    val transMap = LinkedHashMap<Long, String>()
                    for (tl in transParsed.lines) {
                        if (tl.timeMs >= 0L && tl.text.isNotBlank()) {
                            transByAgentTime.putIfAbsent(tl.timeMs to tl.agent, tl.text)
                            transMap.putIfAbsent(tl.timeMs, tl.text)
                        }
                    }
                    val updatedLines = parsedBase.lines.map { line ->
                        val exact = transByAgentTime[line.timeMs to line.agent] ?: transMap[line.timeMs]
                        val near = exact ?: transParsed.lines.firstOrNull { tl ->
                            kotlin.math.abs(tl.timeMs - line.timeMs) <= 180L &&
                                (tl.agent == null || line.agent == null || tl.agent == line.agent)
                        }?.text
                        if (!near.isNullOrBlank() && near != line.text) {
                            line.copy(translation = near)
                        } else {
                            line
                        }
                    }
                    parsedBase.copy(lines = updatedLines)
                } else {
                    parsedBase
                }
            } else {
                parsedBase
            }
            songName to merged
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: parseLocalProviderMetadataJson failed: ${t.message}")
            null
        }
    }

    private fun parseLocalProviderSongJson(songJson: String, source: String): ParsedLyrics {
        return try {
            val obj = JSONObject(songJson)
            val arr = obj.optJSONArray("lyrics") ?: JSONArray()
            val rawLines = ArrayList<LyricLine>(arr.length())
            fun parseWordsArr(wordsArr: JSONArray?, fallbackBegin: Long, fallbackEnd: Long): List<LyricWordSpan> {
                if (wordsArr == null || wordsArr.length() == 0) return emptyList()
                val list = ArrayList<LyricWordSpan>(wordsArr.length())
                for (w in 0 until wordsArr.length()) {
                    val wObj = wordsArr.optJSONObject(w) ?: continue
                    val wb = wObj.optLong("begin", fallbackBegin.coerceAtLeast(0L))
                    val dur = wObj.optLong("duration", -1L)
                    val weRaw = wObj.optLong("end", -1L)
                    val we = when {
                        weRaw > wb -> weRaw
                        dur > 0L -> wb + dur
                        else -> max(wb + 1L, fallbackEnd)
                    }
                    val wt = wObj.optString("text", "")
                    if (wt.isNotEmpty()) {
                        list.add(LyricWordSpan(wb, max(we, wb + 1L), wt))
                    }
                }
                return list
            }

            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val begin = item.optLong("begin", -1L)
                val endRaw = item.optLong("end", -1L)
                val dur = item.optLong("duration", -1L)
                val end = if (endRaw > begin) endRaw else if (dur > 0L && begin >= 0L) begin + dur else -1L
                val lineText = item.optString("text", "").trim()
                val trans = item.optString("translation", "").trim().takeIf { it.isNotEmpty() }
                val roma = item.optString("roma", "").trim().takeIf { it.isNotEmpty() }
                val metaObj = item.optJSONObject("metadata")
                val metaAgent = metaObj?.optString("agent", "")?.trim()?.takeIf { it.isNotEmpty() }
                val rawAgent = item.optString("agent", "").trim().takeIf { it.isNotEmpty() }
                val isAlignedRight = item.optBoolean("isAlignedRight", false)
                val isTtmlMeta = metaObj?.optBoolean("isTtml", false) == true || source.contains("TTML", ignoreCase = true)
                val resolvedAgent = when {
                    isAlignedRight -> "v2"
                    !metaAgent.isNullOrBlank() -> metaAgent
                    !rawAgent.isNullOrBlank() -> rawAgent
                    else -> null
                }

                val words = parseWordsArr(item.optJSONArray("words"), begin, end)
                val secondaryText = item.optString("secondary", "").trim().takeIf { it.isNotEmpty() }
                val secondaryWords = parseWordsArr(item.optJSONArray("secondaryWords"), begin, end)
                val secondaryIsReading = !roma.isNullOrBlank() && secondaryText == roma
                val bgText = if (secondaryIsReading) null else secondaryText
                val bgWords = if (secondaryIsReading) emptyList() else secondaryWords

                val displayText = if (lineText.isNotEmpty()) lineText else words.joinToString("") { it.text }.trim()
                if ((displayText.isNotEmpty() || !bgText.isNullOrBlank()) && begin >= 0L) {
                    rawLines.add(
                        LyricLine(
                            timeMs = begin,
                            text = displayText,
                            translation = trans,
                            endTimeMs = end,
                            words = words,
                            pronunciation = roma,
                            backgroundText = bgText,
                            backgroundWords = bgWords,
                            backgroundStartMs = bgWords.minOfOrNull { it.beginMs } ?: -1L,
                            backgroundEndMs = bgWords.maxOfOrNull { it.endMs } ?: -1L,
                            isTtml = isTtmlMeta,
                            hasExplicitWordTiming = words.size > 1,
                            agent = resolvedAgent
                        )
                    )
                }
            }
            if (rawLines.isEmpty()) return ParsedLyrics.EMPTY
            val hasRight = rawLines.any { it.agent.equals("v2", ignoreCase = true) }
            val finalLines = if (hasRight) {
                rawLines.map { line ->
                    when {
                        line.agent.equals("v2", ignoreCase = true) -> if (line.agent == "v2") line else line.copy(agent = "v2")
                        line.agent.isNullOrBlank() -> line.copy(agent = "v1")
                        else -> line
                    }
                }
            } else {
                rawLines.map { if (it.agent != null) it.copy(agent = null) else it }
            }
            ParsedLyrics(lines = fillMissingEndTimes(finalLines.sortedBy { it.timeMs }), synced = true, source = source)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Failed to parse localprovider song JSON: ${t.message}")
            ParsedLyrics.EMPTY
        }
    }

    fun parseTtml(rawXml: String, source: String = "TTML"): ParsedLyrics {
        if (rawXml.isBlank()) return ParsedLyrics.EMPTY
        return try {
            val clean = rawXml.removePrefix("\uFEFF").trim()
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            }
            val builder = factory.newDocumentBuilder()
            val document = builder.parse(ByteArrayInputStream(clean.toByteArray(StandardCharsets.UTF_8)))
            val translationMap = parseTtmlMetadataMap(document, "translations")
            val transliterationMap = parseTtmlMetadataMap(document, "transliterations")
            val agentTypes = parseTtmlAgentTypes(document)
            val body = findFirstElement(document.documentElement, "body") ?: return ParsedLyrics.EMPTY

            val paragraphs = ArrayList<Element>()
            collectElements(body, "p", paragraphs)
            if (paragraphs.isEmpty()) return ParsedLyrics.EMPTY

            val rawLines = ArrayList<LyricLine>(paragraphs.size)
            val standaloneTranslations = ArrayList<Triple<Long, Long, String>>()
            var fallbackStart = 0L

            for (p in paragraphs) {
                val songPart = attr(p, "itunes:songPart") ?: attr(p, "songPart")
                if (songPart.equals("Translation", ignoreCase = true)) {
                    val tStart = parseTtmlTimestamp(attr(p, "begin"))
                    val tEnd = parseTtmlTimestamp(attr(p, "end")) ?: tStart
                    val tText = extractPlainText(p)
                    if (tStart != null && tEnd != null && tText.isNotEmpty()) {
                        standaloneTranslations.add(Triple(tStart, tEnd, tText))
                    }
                    continue
                }

                val pKey = attr(p, "itunes:key") ?: attr(p, "key")
                val rawAgent = attr(p, "ttm:agent") ?: attr(p, "agent") ?: findAncestorDivAgent(p)
                val cleanRawAgent = rawAgent?.trim()?.trimStart('#')
                val rawAgentId = if (cleanRawAgent != null && VOICE_NUMBER_ROLE_REGEX.matches(cleanRawAgent)) {
                    normalizeVoiceRoleId(cleanRawAgent)
                } else {
                    val agentIds = rawAgent?.split(Regex("""[\s,;]+"""))
                        ?.map { it.trim().trimStart('#') }
                        ?.filter { it.isNotEmpty() }
                        ?.distinct()
                        .orEmpty()
                    when {
                        agentIds.size >= 2 -> "v1000"
                        else -> agentIds.firstOrNull()
                    }
                }
                val pStart = parseTtmlTimestamp(attr(p, "begin"))
                    ?: findFirstTimedSpanBegin(p)
                    ?: fallbackStart
                val pEndCand = parseTtmlTimestamp(attr(p, "end"))
                    ?: parseTtmlTimestamp(attr(p, "dur"))?.let { pStart + it }

                var translation = extractInlineRoleText(p, "x-translation")
                var romanization = extractInlineRoleText(p, "x-roman")
                var bgText: String? = null
                var bgWords: List<LyricWordSpan> = emptyList()
                var bgTrans: String? = null
                var bgStartMs = -1L
                var bgEndMs = -1L

                // Extract backing-vocal (x-bg) and remove auxiliary translation/roman/x-bg spans before main word extraction
                val allSpans = ArrayList<Element>()
                collectElements(p, "span", allSpans)
                for (sp in allSpans) {
                    if (hasTtmlRole(sp, "x-bg")) {
                        if (bgTrans.isNullOrBlank()) {
                            bgTrans = extractInlineRoleText(sp, "x-translation")
                        }
                        val bgSubSpans = ArrayList<Element>()
                        collectElements(sp, "span", bgSubSpans)
                        for (sub in bgSubSpans) {
                            if (hasTtmlRole(sub, "x-translation") || hasTtmlRole(sub, "x-roman") ||
                                attr(sub, "songPart")?.equals("Translation", ignoreCase = true) == true
                            ) {
                                sub.parentNode?.removeChild(sub)
                            }
                        }
                        val bgStart = parseTtmlTimestamp(attr(sp, "begin")) ?: pStart
                        val bgEnd = parseTtmlTimestamp(attr(sp, "end"))
                            ?: parseTtmlTimestamp(attr(sp, "dur"))?.let { bgStart + it }
                            ?: pEndCand
                        val extractedBgWords = extractTtmlWords(sp, bgStart, bgEnd)
                        val extractedBgText = if (extractedBgWords.isNotEmpty()) {
                            extractedBgWords.joinToString("") { it.text }.trim()
                        } else {
                            extractPlainText(sp)
                        }
                        if (extractedBgText.isNotBlank() && bgText.isNullOrBlank()) {
                            bgText = extractedBgText
                            bgWords = extractedBgWords
                            bgStartMs = extractedBgWords.minOfOrNull { it.beginMs } ?: bgStart
                            bgEndMs = extractedBgWords.maxOfOrNull { it.endMs } ?: bgEnd ?: -1L
                        }
                        sp.parentNode?.removeChild(sp)
                    } else if (hasTtmlRole(sp, "x-translation") || hasTtmlRole(sp, "x-roman") ||
                        attr(sp, "songPart")?.equals("Translation", ignoreCase = true) == true
                    ) {
                        if (translation.isNullOrBlank() && attr(sp, "songPart")?.equals("Translation", ignoreCase = true) == true) {
                            translation = extractPlainText(sp).takeIf { it.isNotEmpty() }
                        }
                        sp.parentNode?.removeChild(sp)
                    }
                }

                if (translation.isNullOrBlank() && !pKey.isNullOrBlank()) {
                    translation = translationMap[pKey]
                }
                if (romanization.isNullOrBlank() && !pKey.isNullOrBlank()) {
                    romanization = transliterationMap[pKey]
                }

                val words = extractTtmlWords(p, pStart, pEndCand)
                val fullText = if (words.isNotEmpty()) {
                    words.joinToString("") { it.text }.trim()
                } else {
                    extractPlainText(p)
                }
                if (fullText.isEmpty() && bgText.isNullOrBlank()) continue

                val resolvedEnd = max(
                    pEndCand ?: (words.lastOrNull()?.endMs ?: bgWords.lastOrNull()?.endMs ?: (pStart + 3000L)),
                    pStart + 1L
                )
                rawLines.add(
                    LyricLine(
                        timeMs = pStart,
                        text = fullText,
                        translation = translation,
                        endTimeMs = resolvedEnd,
                        words = words,
                        pronunciation = romanization,
                        backgroundText = bgText,
                        backgroundWords = bgWords,
                        backgroundTranslation = bgTrans,
                        backgroundStartMs = bgStartMs,
                        backgroundEndMs = bgEndMs,
                        isTtml = true,
                        hasExplicitWordTiming = words.size > 1,
                        agent = rawAgentId
                    )
                )
                fallbackStart = max(fallbackStart, resolvedEnd)
            }

            if (rawLines.isEmpty()) return ParsedLyrics.EMPTY
            val withTranslations = if (standaloneTranslations.isEmpty()) {
                rawLines
            } else {
                rawLines.map { line ->
                    if (!line.translation.isNullOrBlank()) return@map line
                    val match = standaloneTranslations.firstOrNull { it.first == line.timeMs }
                        ?: standaloneTranslations.firstOrNull { it.first < line.endTimeMs && it.second > line.timeMs }
                    if (match != null) line.copy(translation = match.third) else line
                }
            }
            val sortedWithTranslations = withTranslations.sortedBy { it.timeMs }
            val assigned = assignTtmlAgentSides(sortedWithTranslations, agentTypes)
            ParsedLyrics(lines = fillMissingEndTimes(assigned), synced = true, source = source)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: parseTtml failed: ${t.message}")
            ParsedLyrics.EMPTY
        }
    }

    private fun parseTtmlAgentTypes(doc: org.w3c.dom.Document): Map<String, String> {
        val root = doc.documentElement ?: return emptyMap()
        val agents = ArrayList<Element>()
        collectElements(root, "agent", agents)
        if (agents.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (a in agents) {
            val id = attr(a, "xml:id") ?: attr(a, "id") ?: continue
            val rawType = attr(a, "type")?.trim()?.lowercase().orEmpty()
            map[id] = if (rawType == "1") "person" else rawType
        }
        return map
    }

    private fun findAncestorDivAgent(el: Element): String? {
        var node: Node? = el.parentNode
        while (node is Element) {
            val tag = node.localName ?: node.nodeName.substringAfter(':')
            if (tag.equals("body", ignoreCase = true)) break
            if (tag.equals("div", ignoreCase = true)) {
                val a = attr(node, "ttm:agent") ?: attr(node, "agent")
                if (!a.isNullOrBlank()) return a
            }
            node = node.parentNode
        }
        return null
    }

    private fun findFirstTimedSpanBegin(p: Element): Long? {
        val spans = ArrayList<Element>()
        collectElements(p, "span", spans)
        var earliest: Long? = null
        for (sp in spans) {
            if (hasTtmlRole(sp, "x-translation") || hasTtmlRole(sp, "x-roman")) continue
            val b = parseTtmlTimestamp(attr(sp, "begin")) ?: continue
            if (earliest == null || b < earliest) earliest = b
        }
        return earliest
    }

    private fun assignTtmlAgentSides(
        lines: List<LyricLine>,
        agentTypes: Map<String, String>
    ): List<LyricLine> {
        var prevSoloId: String? = null
        var prevSoloSide: String? = null
        val assigned = lines.map { line ->
            val rawId = line.agent?.trim()?.takeIf { it.isNotEmpty() } ?: return@map line
            val lower = normalizeVoiceRoleId(rawId)
            val type = agentTypes[rawId]
                ?: agentTypes.entries.firstOrNull { it.key.equals(rawId, ignoreCase = true) }?.value
            val side = when {
                lower == "v1000" || type == "group" -> "v1"
                type == "other" -> "v2"
                else -> {
                    val resolved = when {
                        lower == "v1" -> "v1"
                        lower == "v2" -> "v2"
                        prevSoloSide == null -> "v1"
                        lower == prevSoloId -> prevSoloSide
                        else -> if (prevSoloSide == "v1") "v2" else "v1"
                    }
                    prevSoloId = lower
                    prevSoloSide = resolved
                    resolved
                }
            }
            if (side == line.agent) line else line.copy(agent = side)
        }
        return enforceDuetSoloGuard(assigned)
    }

    private fun enforceDuetSoloGuard(lines: List<LyricLine>): List<LyricLine> {
        if (lines.any { it.agent.equals("v2", ignoreCase = true) }) return lines
        return lines.map { if (it.agent != null) it.copy(agent = null) else it }
    }

    private fun extractTtmlWords(
        p: Element,
        lineStart: Long,
        lineEnd: Long?
    ): List<LyricWordSpan> {
        data class TempSpan(var begin: Long, var end: Long?, var text: String)
        val temp = ArrayList<TempSpan>()
        var cursor = lineStart

        fun walk(node: Node, inheritedBegin: Long) {
            if (node !is Element) return
            val name = node.localName ?: node.nodeName.substringAfter(':')
            if (!name.equals("span", ignoreCase = true)) {
                val children = node.childNodes
                for (i in 0 until children.length) {
                    walk(children.item(i), cursor)
                }
                return
            }
            val children = node.childNodes
            val hasElementChildren = (0 until children.length).any { children.item(it) is Element }
            val selfBegin = parseTtmlTimestamp(attr(node, "begin")) ?: inheritedBegin
            if (hasElementChildren) {
                cursor = selfBegin
                for (i in 0 until children.length) {
                    walk(children.item(i), cursor)
                }
                return
            }
            val text = extractRawText(node)
            if (text.isEmpty()) return
            val selfEnd = parseTtmlTimestamp(attr(node, "end"))
                ?: parseTtmlTimestamp(attr(node, "dur"))?.let { selfBegin + it }
            temp.add(TempSpan(selfBegin, selfEnd, text))
            cursor = selfEnd ?: selfBegin
        }

        val children = p.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            val txt = child.nodeValue.orEmpty()
            if ((child.nodeType == Node.TEXT_NODE || child.nodeType == Node.CDATA_SECTION_NODE) &&
                txt.isNotEmpty() && txt.none { it == '\n' || it == '\r' || it == '\t' } &&
                txt.any { it == ' ' || it == '\u00A0' } &&
                temp.isNotEmpty() && !temp.last().text.endsWith(' ')
            ) {
                temp.last().text += " "
            }
            walk(child, cursor)
        }

        if (temp.isEmpty()) return emptyList()
        temp.sortBy { it.begin }
        val normalized = ArrayList<LyricWordSpan>(temp.size)
        for (i in temp.indices) {
            val cur = temp[i]
            val nextStart = temp.getOrNull(i + 1)?.begin
            val b = cur.begin.coerceAtLeast(lineStart)
            val e = cur.end ?: nextStart ?: lineEnd ?: (b + 400L)
            normalized.add(LyricWordSpan(b, max(e, b + 1L), cur.text))
        }
        return normalized
    }

    private fun parseTtmlMetadataMap(doc: org.w3c.dom.Document, groupTag: String): Map<String, String> {
        val root = doc.documentElement ?: return emptyMap()
        val groups = ArrayList<Element>()
        collectElements(root, groupTag, groups)
        if (groups.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        val texts = ArrayList<Element>()
        for (g in groups) {
            texts.clear()
            collectElements(g, "text", texts)
            for (t in texts) {
                val key = attr(t, "for") ?: continue
                val value = (attr(t, "text") ?: extractPlainText(t)).trim()
                if (value.isNotEmpty()) map[key] = value
            }
        }
        return map
    }

    private fun extractInlineRoleText(p: Element, role: String): String? {
        val children = p.childNodes
        for (i in 0 until children.length) {
            val el = children.item(i) as? Element ?: continue
            if (hasTtmlRole(el, role)) {
                val t = extractPlainText(el)
                if (t.isNotEmpty()) return t
            }
        }
        return null
    }

    private fun hasTtmlRole(el: Element, role: String): Boolean {
        val raw = attr(el, "ttm:role") ?: attr(el, "role") ?: return false
        return raw.split(Regex("\\s+")).any { it.equals(role, ignoreCase = true) }
    }

    private fun findFirstElement(node: Node?, name: String): Element? {
        if (node == null) return null
        if (node is Element && (node.localName ?: node.nodeName.substringAfter(':')).equals(name, ignoreCase = true)) {
            return node
        }
        val children = node.childNodes
        for (i in 0 until children.length) {
            val found = findFirstElement(children.item(i), name)
            if (found != null) return found
        }
        return null
    }

    private fun collectElements(node: Node, name: String, out: MutableList<Element>) {
        if (node is Element && (node.localName ?: node.nodeName.substringAfter(':')).equals(name, ignoreCase = true)) {
            out.add(node)
        }
        val children = node.childNodes
        for (i in 0 until children.length) {
            collectElements(children.item(i), name, out)
        }
    }

    private fun attr(el: Element, name: String): String? {
        val direct = el.getAttribute(name).takeIf { it.isNotBlank() }
        if (direct != null) return direct
        val simple = name.substringAfter(':')
        val fallback = el.getAttribute(simple).takeIf { it.isNotBlank() }
        if (fallback != null) return fallback
        val attrs = el.attributes ?: return null
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            if (a.nodeName.substringAfter(':').equals(simple, ignoreCase = true)) {
                return a.nodeValue?.takeIf { it.isNotBlank() }
            }
        }
        return null
    }

    private fun extractPlainText(node: Node): String {
        val sb = StringBuilder()
        appendRawText(node, sb)
        return sb.toString().replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
    }

    private fun extractRawText(node: Node): String {
        val sb = StringBuilder()
        appendRawText(node, sb)
        return sb.toString().replace("\r", "").replace("\n", "")
    }

    private fun appendRawText(node: Node, sb: StringBuilder) {
        if (node.nodeType == Node.TEXT_NODE || node.nodeType == Node.CDATA_SECTION_NODE) {
            sb.append(node.nodeValue.orEmpty())
        } else {
            val children = node.childNodes
            for (i in 0 until children.length) {
                appendRawText(children.item(i), sb)
            }
        }
    }

    private fun parseTtmlTimestamp(raw: String?): Long? {
        val v = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            v.endsWith("ms", ignoreCase = true) -> v.dropLast(2).trim().toDoubleOrNull()?.toLong()
            v.endsWith("s", ignoreCase = true) -> v.dropLast(1).trim().toDoubleOrNull()?.times(1000.0)?.toLong()
            v.endsWith("m", ignoreCase = true) -> v.dropLast(1).trim().toDoubleOrNull()?.times(60_000.0)?.toLong()
            v.endsWith("h", ignoreCase = true) -> v.dropLast(1).trim().toDoubleOrNull()?.times(3_600_000.0)?.toLong()
            v.contains(":") -> {
                val parts = v.split(":")
                val sec = parts.lastOrNull()?.toDoubleOrNull() ?: return null
                val min = if (parts.size >= 2) parts[parts.size - 2].toDoubleOrNull() ?: 0.0 else 0.0
                val hr = if (parts.size >= 3) parts[parts.size - 3].toDoubleOrNull() ?: 0.0 else 0.0
                ((hr * 3600.0 + min * 60.0 + sec) * 1000.0).toLong()
            }
            else -> v.toDoubleOrNull()?.times(1000.0)?.toLong()
        }
    }

    private fun normalizeVoiceRoleId(raw: String): String {
        val trimmed = raw.trim().lowercase()
        VOICE_NUMBER_ROLE_REGEX.matchEntire(trimmed)?.let { m ->
            return "v${m.groupValues[1]}"
        }
        return trimmed
    }

    private class DuetRoleTracker {
        private var prevSoloRole: String? = null
        private var prevSoloSide: String? = null
        private var currentInheritedSide: String? = null

        fun isStaffRole(roleName: String): Boolean {
            val lower = roleName.trim().lowercase()
            if (lower in STAFF_ROLE_EXACT) return true
            return STAFF_ROLE_KEYWORDS.any { lower.contains(it) }
        }

        fun extractInvisibleRole(raw: String): Pair<String?, String> {
            MULTI_VOICE_ROLE_PREFIX_REGEX.matchEntire(raw)?.let { m ->
                return "v1000" to m.groupValues[1].trimStart()
            }
            INVISIBLE_ROLE_PREFIX_REGEX.matchEntire(raw)?.let { m ->
                return normalizeVoiceRoleId(m.groupValues[1]) to m.groupValues[2].trimStart()
            }
            BRACKET_ROLE_PREFIX_REGEX.matchEntire(raw)?.let { m ->
                return normalizeVoiceRoleId(m.groupValues[1]) to m.groupValues[2].trimStart()
            }
            TIMED_INVISIBLE_ROLE_REGEX.find(raw)?.let { m ->
                if (m.range.first == 0) {
                    return normalizeVoiceRoleId(m.groupValues[2]) to (m.groupValues[1] + raw.substring(m.range.last + 1).trimStart())
                }
            }
            SPACE_VOICE_ROLE_PREFIX_REGEX.matchEntire(raw)?.let { m ->
                return normalizeVoiceRoleId(m.groupValues[1]) to m.groupValues[2].trimStart()
            }
            return null to raw
        }

        fun extractVisibleRole(plainText: String): String? {
            val match = VISIBLE_ROLE_PREFIX_REGEX.find(plainText.trimStart()) ?: return null
            val candidate = match.groupValues[1].trim()
            if (candidate.isEmpty() || candidate.toLongOrNull() != null) return null
            if (isStaffRole(candidate)) return null
            return candidate
        }

        fun resolve(invisibleRole: String?, visibleRole: String?, isBgLine: Boolean): Pair<String?, Boolean> {
            if (isBgLine) return null to false
            val tag = invisibleRole ?: visibleRole
            if (tag.isNullOrBlank()) {
                return currentInheritedSide to false
            }
            val lower = tag.trim().lowercase()
            if (lower in BG_ROLE_NAMES) {
                return "v2" to true
            }
            if (lower in GROUP_ROLE_NAMES) {
                currentInheritedSide = "v1"
                return "v1" to true
            }
            val side = when (lower) {
                "v1" -> {
                    prevSoloRole = lower
                    prevSoloSide = "v1"
                    "v1"
                }
                "v2" -> {
                    prevSoloRole = lower
                    prevSoloSide = "v2"
                    "v2"
                }
                else -> {
                    val resolved = when {
                        prevSoloSide == null -> "v1"
                        lower == prevSoloRole -> prevSoloSide
                        else -> if (prevSoloSide == "v1") "v2" else "v1"
                    }
                    prevSoloRole = lower
                    prevSoloSide = resolved
                    resolved
                }
            }
            currentInheritedSide = side
            return side to true
        }
    }

    private data class LrcEntry(
        val timeMs: Long,
        val endTimeMs: Long,
        val text: String,
        val words: List<LyricWordSpan>,
        val agent: String? = null,
        val backgroundText: String? = null,
        val backgroundWords: List<LyricWordSpan> = emptyList(),
        val backgroundStartMs: Long = -1L,
        val backgroundEndMs: Long = -1L,
        val hasExplicitRole: Boolean = false,
        val translation: String? = null,
        val pronunciation: String? = null
    )

    fun parseLyricText(rawText: String, source: String): ParsedLyrics {
        if (rawText.isBlank()) return ParsedLyrics.EMPTY
        val cleanRaw = rawText.removePrefix("\uFEFF")
        val trimmed = cleanRaw.trimStart()
        if (trimmed.startsWith("<") &&
            (trimmed.contains("<tt", ignoreCase = true) ||
                (trimmed.contains("<p", ignoreCase = true) && trimmed.contains("begin=", ignoreCase = true)))
        ) {
            val ttmlParsed = parseTtml(cleanRaw, if (source == "内嵌歌词" || source == "DB 歌词") "$source · TTML" else "TTML")
            if (ttmlParsed.lines.isNotEmpty()) return ttmlParsed
        }

        parseYrc(cleanRaw, source)?.let { return it }
        parseQrc(cleanRaw, source)?.let { return it }
        parseKrc(cleanRaw, source)?.let { return it }
        parseLyricify(cleanRaw, source)?.let { return it }

        var offsetMs = 0L
        val entries = ArrayList<LrcEntry>()
        val roleTracker = DuetRoleTracker()
        val sameTimeHasRole = HashMap<Long, Boolean>()

        for (rawLine in cleanRaw.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            val offsetMatch = OFFSET_REGEX.find(line)
            if (offsetMatch != null) {
                offsetMs = offsetMatch.groupValues[1].toLongOrNull() ?: 0L
                continue
            }
            if (META_TAG_REGEX.matches(line)) continue

            val bgStandalone = BG_WRAPPER_REGEX.matchEntire(line)
            if (bgStandalone != null) {
                val bgBody = bgStandalone.groupValues[1].trim()
                val words = parseBgInlineWords(bgBody, 0L, offsetMs)
                val bgText = if (words.isNotEmpty()) {
                    words.joinToString("") { it.text }.trim()
                } else {
                    TIME_TAG_REGEX.replace(INLINE_WORD_TIME_REGEX.replace(bgBody, ""), "").trim()
                }
                if (bgText.isNotEmpty() && !PLACEHOLDER_SLASH_REGEX.matches(bgText)) {
                    val bStart = words.firstOrNull()?.beginMs ?: 0L
                    val bEnd = words.lastOrNull()?.endMs ?: -1L
                    entries.add(
                        LrcEntry(
                            timeMs = bStart,
                            endTimeMs = bEnd,
                            text = "",
                            words = emptyList(),
                            agent = null,
                            backgroundText = bgText,
                            backgroundWords = words,
                            backgroundStartMs = bStart,
                            backgroundEndMs = bEnd
                        )
                    )
                }
                continue
            }

            val matches = TIME_TAG_REGEX.findAll(line).toList()
            if (matches.isEmpty()) {
                val (untimedRole, untimedRest) = roleTracker.extractInvisibleRole(line)
                if (untimedRole != null && untimedRest.trim().isEmpty()) {
                    roleTracker.resolve(untimedRole, null, false)
                }
                continue
            }

            val leadingTimes = ArrayList<Long>()
            var pos = 0
            for (m in matches) {
                if (m.range.first == pos) {
                    leadingTimes.add(parseTimestampMs(m))
                    pos = m.range.last + 1
                } else {
                    break
                }
            }
            if (leadingTimes.isEmpty()) continue
            val distinctLeadingTimes = leadingTimes.distinct()

            var bodyRaw = line.substring(pos).trim()
            if (bodyRaw.isEmpty()) continue

            val translationMatch = TRANSLATION_LINE_PREFIX_REGEX.matchEntire(bodyRaw)
            if (translationMatch != null) {
                val translationText = translationMatch.groupValues[1].trim()
                if (translationText.isNotEmpty()) {
                    for (t in distinctLeadingTimes) {
                        entries.add(
                            LrcEntry(
                                timeMs = (t - offsetMs).coerceAtLeast(0L),
                                endTimeMs = -1L,
                                text = "",
                                words = emptyList(),
                                translation = translationText
                            )
                        )
                    }
                }
                continue
            }

            var isBgLine = false
            BG_WRAPPER_REGEX.matchEntire(bodyRaw)?.let { bgM ->
                isBgLine = true
                bodyRaw = bgM.groupValues[1].trim()
            }

            val (invisibleRole, cleanedRoleBody) = roleTracker.extractInvisibleRole(bodyRaw)
            bodyRaw = cleanedRoleBody
            if (invisibleRole != null &&
                INLINE_WORD_TIME_REGEX.replace(TIME_TAG_REGEX.replace(bodyRaw, ""), "").trim().isEmpty()
            ) {
                roleTracker.resolve(invisibleRole, null, isBgLine)
                continue
            }

            val trailingTags = TIME_TAG_REGEX.findAll(bodyRaw).toList()
            val trailingEndMs = trailingTags.lastOrNull()?.let { (parseTimestampMs(it) - offsetMs).coerceAtLeast(0L) } ?: -1L
            val inlineAngleTags = INLINE_WORD_TIME_REGEX.findAll(bodyRaw).toList()

            // Support BOTH `<mm:ss.xxx>` inline word LRC AND `[mm:ss.xxx]` inline bracketed word LRC
            // (e.g. `[00:39.109]光[00:39.957]の[00:40.086]し...`)
            val bracketWordMode = inlineAngleTags.isEmpty() &&
                distinctLeadingTimes.size == 1 &&
                trailingTags.size >= 2
            val inlineTags = if (inlineAngleTags.isNotEmpty()) inlineAngleTags else if (bracketWordMode) trailingTags else emptyList()

            if (inlineTags.isNotEmpty() && distinctLeadingTimes.size == 1) {
                val baseStart = (distinctLeadingTimes[0] - offsetMs).coerceAtLeast(0L)
                val wordList = ArrayList<LyricWordSpan>(inlineTags.size + 1)
                val prefixText = TIME_TAG_REGEX.replace(bodyRaw.substring(0, inlineTags[0].range.first), "")
                val firstTagMs = (parseTimestampMs(inlineTags[0]) - offsetMs).coerceAtLeast(0L)
                if (prefixText.isNotEmpty()) {
                    wordList.add(LyricWordSpan(baseStart, max(firstTagMs, baseStart + 1L), prefixText))
                }
                for (i in inlineTags.indices) {
                    val tag = inlineTags[i]
                    val startMs = (parseTimestampMs(tag) - offsetMs).coerceAtLeast(0L)
                    val segEndIdx = if (i + 1 < inlineTags.size) inlineTags[i + 1].range.first else bodyRaw.length
                    val rawSeg = bodyRaw.substring(tag.range.last + 1, segEndIdx)
                    val segText = TIME_TAG_REGEX.replace(INLINE_WORD_TIME_REGEX.replace(rawSeg, ""), "")
                    val endMs = when {
                        i + 1 < inlineTags.size -> (parseTimestampMs(inlineTags[i + 1]) - offsetMs).coerceAtLeast(startMs + 1L)
                        !bracketWordMode && trailingEndMs > startMs -> trailingEndMs
                        else -> startMs + 500L
                    }
                    if (segText.isNotEmpty()) {
                        wordList.add(LyricWordSpan(startMs, max(endMs, startMs + 1L), segText))
                    }
                }
                val plainText = wordList.joinToString("") { it.text }.trim()
                if (plainText.isNotEmpty() && !PLACEHOLDER_SLASH_REGEX.matches(plainText)) {
                    val allowVisible = invisibleRole == null && !isBgLine && sameTimeHasRole[baseStart] != false
                    val visibleRole = if (allowVisible) roleTracker.extractVisibleRole(plainText) else null
                    val (resolvedAgent, hasExplicitRole) = roleTracker.resolve(invisibleRole, visibleRole, isBgLine)
                    sameTimeHasRole[baseStart] = sameTimeHasRole[baseStart] == true || hasExplicitRole
                    val lineEnd = max(
                        trailingEndMs,
                        wordList.lastOrNull()?.endMs ?: (baseStart + 3000L)
                    )
                    if (isBgLine) {
                        val bStart = wordList.firstOrNull()?.beginMs ?: baseStart
                        entries.add(
                            LrcEntry(
                                timeMs = bStart,
                                endTimeMs = lineEnd,
                                text = "",
                                words = emptyList(),
                                agent = resolvedAgent,
                                backgroundText = plainText,
                                backgroundWords = if (wordList.size > 1) wordList else emptyList(),
                                backgroundStartMs = bStart,
                                backgroundEndMs = lineEnd,
                                hasExplicitRole = hasExplicitRole
                            )
                        )
                    } else {
                        entries.add(
                            LrcEntry(
                                timeMs = baseStart,
                                endTimeMs = lineEnd,
                                text = plainText,
                                words = wordList,
                                agent = resolvedAgent,
                                hasExplicitRole = hasExplicitRole
                            )
                        )
                    }
                }
            } else {
                val strippedBody = TIME_TAG_REGEX.replace(bodyRaw, "").trim()
                if (strippedBody.isEmpty()) continue
                val plainText = INLINE_WORD_TIME_REGEX.replace(strippedBody, "").trim()
                if (plainText.isEmpty() || PLACEHOLDER_SLASH_REGEX.matches(plainText)) continue

                val firstTimeMs = (distinctLeadingTimes[0] - offsetMs).coerceAtLeast(0L)
                val allowVisible = invisibleRole == null && !isBgLine && sameTimeHasRole[firstTimeMs] != false
                val visibleRole = if (allowVisible) roleTracker.extractVisibleRole(plainText) else null
                val (resolvedAgent, hasExplicitRole) = roleTracker.resolve(invisibleRole, visibleRole, isBgLine)

                for (t in distinctLeadingTimes) {
                    val startMs = (t - offsetMs).coerceAtLeast(0L)
                    sameTimeHasRole[startMs] = sameTimeHasRole[startMs] == true || hasExplicitRole
                    val endMs = if (distinctLeadingTimes.size == 1 && trailingEndMs > startMs) trailingEndMs else -1L
                    if (isBgLine) {
                        entries.add(
                            LrcEntry(
                                timeMs = startMs,
                                endTimeMs = endMs,
                                text = "",
                                words = emptyList(),
                                agent = resolvedAgent,
                                backgroundText = plainText,
                                backgroundStartMs = startMs,
                                backgroundEndMs = endMs,
                                hasExplicitRole = hasExplicitRole
                            )
                        )
                    } else {
                        entries.add(
                            LrcEntry(
                                timeMs = startMs,
                                endTimeMs = endMs,
                                text = plainText,
                                words = emptyList(),
                                agent = resolvedAgent,
                                hasExplicitRole = hasExplicitRole
                            )
                        )
                    }
                }
            }
        }

        if (entries.isNotEmpty()) {
            val finalized = finalizeLrcEntries(entries)
            val resolvedSource = if (source == "LRC" && finalized.any { it.hasExplicitWordTiming || it.words.size > 1 }) {
                "逐字 LRC"
            } else {
                source
            }
            return ParsedLyrics(lines = finalized, synced = true, source = resolvedSource)
        }

        val plainLines = cleanRaw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !META_TAG_REGEX.matches(it) }
            .map { LyricLine(timeMs = -1L, text = it) }
        return if (plainLines.isNotEmpty()) {
            ParsedLyrics(lines = plainLines, synced = false, source = source)
        } else {
            ParsedLyrics.EMPTY
        }
    }

    private fun parseBgInlineWords(body: String, fallbackStartMs: Long, offsetMs: Long): List<LyricWordSpan> {
        val tags = INLINE_WORD_TIME_REGEX.findAll(body).toList().ifEmpty {
            TIME_TAG_REGEX.findAll(body).toList()
        }
        if (tags.isEmpty()) return emptyList()
        val out = ArrayList<LyricWordSpan>(tags.size)
        for (i in tags.indices) {
            val tag = tags[i]
            val startMs = (parseTimestampMs(tag) - offsetMs).coerceAtLeast(fallbackStartMs.coerceAtLeast(0L))
            val nextIdx = if (i + 1 < tags.size) tags[i + 1].range.first else body.length
            val txt = TIME_TAG_REGEX.replace(INLINE_WORD_TIME_REGEX.replace(body.substring(tag.range.last + 1, nextIdx), ""), "")
            val endMs = if (i + 1 < tags.size) {
                (parseTimestampMs(tags[i + 1]) - offsetMs).coerceAtLeast(startMs + 1L)
            } else {
                startMs + 500L
            }
            if (txt.isNotEmpty()) {
                out.add(LyricWordSpan(startMs, max(endMs, startMs + 1L), txt))
            }
        }
        return out
    }

    private fun finalizeLrcEntries(entries: List<LrcEntry>): List<LyricLine> {
        val sorted = entries.sortedBy { it.timeMs }
        val byTime = LinkedHashMap<Long, MutableList<LrcEntry>>()
        for (e in sorted) {
            byTime.getOrPut(e.timeMs) { ArrayList(2) }.add(e)
        }

        val merged = ArrayList<LyricLine>(sorted.size)
        for ((_, group) in byTime) {
            val distinctDuetAgents = group.mapNotNull { entry ->
                entry.agent?.takeIf { entry.text.isNotBlank() && (it == "v1" || it == "v2") }
            }.distinct()

            if (distinctDuetAgents.size >= 2) {
                // Keep opposite duet voices at the same timestamp as independent sung lines
                val subGroups = LinkedHashMap<String?, MutableList<LrcEntry>>()
                val order = listOf("v1", "v2")
                for (key in order) {
                    val items = group.filter { it.agent == key }
                    if (items.isNotEmpty()) subGroups[key] = items.toMutableList()
                }
                val rest = group.filter { it.agent !in order }
                if (rest.isNotEmpty()) subGroups[null] = rest.toMutableList()

                for ((_, sub) in subGroups) {
                    emitMergedSubGroup(sub, merged)
                }
            } else {
                emitMergedSubGroup(group, merged)
            }
        }

        val withBg = attachBackgroundEntries(merged)
        val guarded = enforceDuetSoloGuard(withBg)
        return fillMissingEndTimes(guarded)
    }

    private fun emitMergedSubGroup(group: List<LrcEntry>, out: MutableList<LyricLine>) {
        if (group.size == 1) {
            val e = group[0]
            out.add(e.toLyricLine())
            return
        }

        // Preserve two independently word-timed vocal tracks at the same timestamp
        val multiWordEntries = group.filter { it.words.size > 1 && it.text.isNotBlank() }
        if (multiWordEntries.size >= 2 &&
            group.none { e -> e !== multiWordEntries.first() && isLikelyPronunciationLine(e.text, multiWordEntries.first().text) }
        ) {
            for (e in group) {
                out.add(e.toLyricLine())
            }
            return
        }

        val hasKanaCompanion = group.any { isKanaPronunciationLine(it.text) }
        val cjkEntries = group.filter { CJK_CHAR_REGEX.containsMatchIn(it.text) && it.text.isNotBlank() }
        val primary = when {
            multiWordEntries.isNotEmpty() -> multiWordEntries.first()
            hasKanaCompanion && cjkEntries.isNotEmpty() -> cjkEntries.first()
            cjkEntries.size >= 2 -> cjkEntries.firstOrNull { JAPANESE_KANA_REGEX.containsMatchIn(it.text) } ?: cjkEntries.first()
            else -> group.firstOrNull { it.text.isNotBlank() } ?: group.first()
        }

        val primaryText = primary.text
        val primaryHasCjk = CJK_CHAR_REGEX.containsMatchIn(primaryText)
        val pronEntry = if (primaryHasCjk) {
            group.firstOrNull { it !== primary && it.text.isNotBlank() && isKanaPronunciationLine(it.text) }
                ?: if (group.size >= 3 || isLikelyPronunciationLine(group.firstOrNull { it !== primary }?.text.orEmpty(), primaryText)) {
                    group.firstOrNull { it !== primary && it.text.isNotBlank() && isLatinPronunciationLine(it.text) }
                } else null
        } else null

        val transParts = ArrayList<String>()
        for (e in group) {
            if (e === primary || e === pronEntry) continue
            val t = e.text.trim()
            if (t.isNotEmpty() && t != primaryText && t !in transParts && e.backgroundText.isNullOrBlank()) {
                transParts.add(t)
            }
            val explicitTranslation = e.translation?.trim()
            if (!explicitTranslation.isNullOrEmpty() &&
                explicitTranslation != primaryText &&
                explicitTranslation !in transParts
            ) {
                transParts.add(explicitTranslation)
            }
        }
        val bgCandidate = group.firstOrNull { it !== primary && !it.backgroundText.isNullOrBlank() }
        val resolvedEnd = listOfNotNull(
            primary.endTimeMs.takeIf { it > primary.timeMs },
            bgCandidate?.endTimeMs?.takeIf { it > primary.timeMs },
            group.mapNotNull { it.endTimeMs.takeIf { end -> end > primary.timeMs } }.maxOrNull()
        ).maxOrNull() ?: primary.endTimeMs

        out.add(
            LyricLine(
                timeMs = primary.timeMs,
                text = primary.text,
                translation = transParts.joinToString("\n").takeIf { it.isNotBlank() } ?: primary.translation,
                endTimeMs = resolvedEnd,
                words = primary.words,
                pronunciation = primary.pronunciation ?: pronEntry?.text?.trim(),
                backgroundText = primary.backgroundText ?: bgCandidate?.backgroundText,
                backgroundWords = primary.backgroundWords.ifEmpty { bgCandidate?.backgroundWords.orEmpty() },
                backgroundStartMs = primary.backgroundStartMs.takeIf { it >= 0L } ?: bgCandidate?.backgroundStartMs ?: -1L,
                backgroundEndMs = primary.backgroundEndMs.takeIf { it >= 0L } ?: bgCandidate?.backgroundEndMs ?: -1L,
                hasExplicitWordTiming = primary.words.size > 1,
                agent = primary.agent ?: group.firstNotNullOfOrNull { it.agent }
            )
        )
    }

    private fun LrcEntry.toLyricLine(): LyricLine = LyricLine(
        timeMs = timeMs,
        text = text,
        translation = translation,
        endTimeMs = endTimeMs,
        words = words,
        pronunciation = pronunciation,
        backgroundText = backgroundText,
        backgroundWords = backgroundWords,
        backgroundStartMs = backgroundStartMs,
        backgroundEndMs = backgroundEndMs,
        hasExplicitWordTiming = words.size > 1,
        agent = agent
    )

    private fun attachBackgroundEntries(lines: List<LyricLine>): List<LyricLine> {
        val result = ArrayList<LyricLine>(lines.size)
        for (line in lines.sortedBy { it.timeMs }) {
            if (line.text.isBlank() && !line.backgroundText.isNullOrBlank()) {
                val targetIdx = result.indexOfLast { target ->
                    target.text.isNotBlank() && target.backgroundText.isNullOrBlank() && (
                        kotlin.math.abs(target.timeMs - line.timeMs) <= 1500L ||
                            (line.timeMs >= target.timeMs &&
                                line.timeMs <= (target.endTimeMs.takeIf { it > target.timeMs } ?: (target.timeMs + 4000L)))
                        )
                }
                if (targetIdx >= 0) {
                    val target = result[targetIdx]
                    val mergedEnd = max(target.endTimeMs, line.endTimeMs)
                    result[targetIdx] = target.copy(
                        backgroundText = line.backgroundText,
                        backgroundWords = target.backgroundWords.ifEmpty { line.backgroundWords },
                        backgroundStartMs = target.backgroundStartMs.takeIf { it >= 0L }
                            ?: line.backgroundStartMs.takeIf { it >= 0L }
                            ?: line.timeMs,
                        backgroundEndMs = target.backgroundEndMs.takeIf { it >= 0L }
                            ?: line.backgroundEndMs.takeIf { it >= 0L }
                            ?: line.endTimeMs,
                        endTimeMs = mergedEnd
                    )
                } else {
                    result.add(line)
                }
            } else {
                result.add(line)
            }
        }
        return result
    }

    private fun isKanaPronunciationLine(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || CJK_CHAR_REGEX.findAll(t).any { it.value[0] !in '\u3040'..'\u30ff' }) return false
        return JAPANESE_KANA_REGEX.containsMatchIn(t)
    }

    private fun isLatinPronunciationLine(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || CJK_CHAR_REGEX.containsMatchIn(t)) return false
        return LATIN_CHAR_REGEX.containsMatchIn(t)
    }

    private fun isLikelyPronunciationLine(candidate: String, primary: String): Boolean {
        val t = candidate.trim()
        if (t.isEmpty()) return false
        if (isKanaPronunciationLine(t)) return true
        if (!CJK_CHAR_REGEX.containsMatchIn(primary) || !isLatinPronunciationLine(t)) return false
        if (JAPANESE_KANA_REGEX.containsMatchIn(primary)) return true
        val words = t.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size < 2) return false
        val toneMarks = "āēīōūǖáéíóúǎěǐǒǔàèìòùǜ"
        return t.any { it in toneMarks } || (t == t.lowercase() && words.all { it.length in 1..8 })
    }

    private fun parseYrc(content: String, source: String): ParsedLyrics? {
        val lines = content.lines().map { it.trim() }
        val matched = lines.filter { KRC_YRC_LINE_REGEX.matches(it) && YRC_WORD_REGEX.containsMatchIn(it) }
        if (matched.isEmpty()) return null
        val tracker = DuetRoleTracker()
        val out = ArrayList<LyricLine>(matched.size)
        for (raw in lines) {
            if (raw.isEmpty() || raw.startsWith("{")) continue
            val m = KRC_YRC_LINE_REGEX.matchEntire(raw) ?: continue
            val start = m.groupValues[1].toLongOrNull() ?: continue
            val dur = m.groupValues[2].toLongOrNull() ?: 0L
            var body = m.groupValues[3]
            val (invRole, cleaned) = tracker.extractInvisibleRole(body)
            body = cleaned
            val markers = YRC_WORD_REGEX.findAll(body).toList()
            if (markers.isEmpty()) {
                val plain = body.trim()
                if (plain.isEmpty() || PLACEHOLDER_SLASH_REGEX.matches(plain)) continue
                val visRole = if (invRole == null) tracker.extractVisibleRole(plain) else null
                val (agent, _) = tracker.resolve(invRole, visRole, false)
                out.add(LyricLine(start, plain, endTimeMs = if (dur > 0L) start + dur else -1L, agent = agent))
                continue
            }
            val words = ArrayList<LyricWordSpan>(markers.size)
            markers.forEachIndexed { idx, wm ->
                val wb = wm.groupValues[1].toLongOrNull() ?: return@forEachIndexed
                val wd = wm.groupValues[2].toLongOrNull() ?: 0L
                val segEnd = markers.getOrNull(idx + 1)?.range?.first ?: body.length
                val txt = body.substring(wm.range.last + 1, segEnd)
                if (txt.isNotEmpty()) words.add(LyricWordSpan(wb, wb + wd.coerceAtLeast(1L), txt))
            }
            if (words.isEmpty()) continue
            val plain = words.joinToString("") { it.text }.trim()
            if (plain.isEmpty() || PLACEHOLDER_SLASH_REGEX.matches(plain)) continue
            val visRole = if (invRole == null) tracker.extractVisibleRole(plain) else null
            val (agent, _) = tracker.resolve(invRole, visRole, false)
            val lineEnd = max(start + dur, words.last().endMs)
            out.add(
                LyricLine(
                    timeMs = words.first().beginMs,
                    text = plain,
                    endTimeMs = lineEnd,
                    words = if (words.size > 1) words else emptyList(),
                    hasExplicitWordTiming = words.size > 1,
                    agent = agent
                )
            )
        }
        if (out.isEmpty()) return null
        val sorted = enforceDuetSoloGuard(out.sortedBy { it.timeMs })
        return ParsedLyrics(fillMissingEndTimes(sorted), synced = true, source = if (source == "LRC") "YRC" else source)
    }

    private fun parseQrc(content: String, source: String): ParsedLyrics? {
        val rawLines = content.lines().map { it.trim() }
        val headers = rawLines.mapNotNull { KRC_YRC_LINE_REGEX.matchEntire(it) }
        if (headers.isEmpty() ||
            headers.any { KRC_WORD_REGEX.containsMatchIn(it.groupValues[3]) } ||
            headers.none { QRC_WORD_REGEX.containsMatchIn(it.groupValues[3]) }
        ) return null
        val tracker = DuetRoleTracker()
        val out = ArrayList<LyricLine>(headers.size)
        for (h in headers) {
            val start = h.groupValues[1].toLongOrNull() ?: continue
            val dur = h.groupValues[2].toLongOrNull() ?: 0L
            var body = h.groupValues[3]
            val (invRole, cleaned) = tracker.extractInvisibleRole(body)
            body = cleaned
            val markers = QRC_WORD_REGEX.findAll(body).toList()
            val words = ArrayList<LyricWordSpan>(markers.size)
            for (wm in markers) {
                val txt = wm.groupValues[1]
                val wb = wm.groupValues[2].toLongOrNull() ?: continue
                val wd = wm.groupValues[3].toLongOrNull() ?: 0L
                if (txt.isNotEmpty()) words.add(LyricWordSpan(wb, wb + wd.coerceAtLeast(1L), txt))
            }
            val plain = if (words.isEmpty()) body.trim() else words.joinToString("") { it.text }.trim()
            if (plain.isEmpty() || PLACEHOLDER_SLASH_REGEX.matches(plain)) continue
            val visRole = if (invRole == null) tracker.extractVisibleRole(plain) else null
            val (agent, _) = tracker.resolve(invRole, visRole, false)
            val lineEnd = max(start + dur, words.lastOrNull()?.endMs ?: (start + 3000L))
            out.add(
                LyricLine(
                    timeMs = start,
                    text = plain,
                    endTimeMs = lineEnd,
                    words = if (words.size > 1) words else emptyList(),
                    hasExplicitWordTiming = words.size > 1,
                    agent = agent
                )
            )
        }
        if (out.isEmpty()) return null
        val sorted = enforceDuetSoloGuard(out.sortedBy { it.timeMs })
        return ParsedLyrics(fillMissingEndTimes(sorted), synced = true, source = if (source == "LRC") "QRC" else source)
    }

    private fun parseKrc(content: String, source: String): ParsedLyrics? {
        val rawLines = content.lines().map { it.trim() }
        if (rawLines.none { KRC_YRC_LINE_REGEX.matches(it) && KRC_WORD_REGEX.containsMatchIn(it) }) return null
        val transList = ArrayList<String>()
        val romaList = ArrayList<List<String>>()
        rawLines.firstOrNull { it.startsWith("[language:", ignoreCase = true) }?.let { header ->
            runCatching {
                val b64 = header.substringAfter(":").substringBeforeLast("]").trim()
                val obj = JSONObject(String(Base64.decode(b64, Base64.DEFAULT), StandardCharsets.UTF_8))
                val arr = obj.optJSONArray("content")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val rows = item.optJSONArray("lyricContent") ?: continue
                        when (item.optInt("type", -1)) {
                            1 -> for (r in 0 until rows.length()) {
                                val parts = rows.optJSONArray(r) ?: continue
                                transList.add((0 until parts.length()).joinToString("") { parts.optString(it) }.trim())
                            }
                            0 -> for (r in 0 until rows.length()) {
                                val parts = rows.optJSONArray(r) ?: continue
                                val row = (0 until parts.length()).map { idx ->
                                    val sub = parts.optJSONArray(idx)
                                    if (sub != null) (0 until sub.length()).joinToString("") { sub.optString(it) } else parts.optString(idx)
                                }
                                romaList.add(row)
                            }
                        }
                    }
                }
            }
        }
        val tracker = DuetRoleTracker()
        val out = ArrayList<LyricLine>(rawLines.size)
        var lyricIdx = 0
        for (raw in rawLines) {
            val h = KRC_YRC_LINE_REGEX.matchEntire(raw) ?: continue
            val lineStart = h.groupValues[1].toLongOrNull() ?: continue
            val lineDur = h.groupValues[2].toLongOrNull() ?: 0L
            var body = h.groupValues[3]
            val (invRole, cleaned) = tracker.extractInvisibleRole(body)
            body = cleaned
            val markers = KRC_WORD_REGEX.findAll(body).toList()
            if (markers.isEmpty()) {
                val plain = body.trim()
                if (plain.isEmpty() || PLACEHOLDER_SLASH_REGEX.matches(plain)) continue
                val curIdx = lyricIdx++
                val visRole = if (invRole == null) tracker.extractVisibleRole(plain) else null
                val (agent, _) = tracker.resolve(invRole, visRole, false)
                val roma = romaList.getOrNull(curIdx)?.filter { it.isNotBlank() }?.joinToString(" ")?.takeIf { it.isNotBlank() }
                val trans = transList.getOrNull(curIdx)?.takeIf { it.isNotBlank() }
                out.add(LyricLine(lineStart, plain, trans, if (lineDur > 0L) lineStart + lineDur else -1L, pronunciation = roma, agent = agent))
                continue
            }
            val words = ArrayList<LyricWordSpan>(markers.size)
            markers.forEachIndexed { idx, wm ->
                val txtEnd = markers.getOrNull(idx + 1)?.range?.first ?: body.length
                val txt = body.substring(wm.range.last + 1, txtEnd)
                if (txt.isEmpty()) return@forEachIndexed
                val wOff = wm.groupValues[1].toLongOrNull() ?: 0L
                val wDur = wm.groupValues[2].toLongOrNull() ?: 0L
                val wb = lineStart + wOff
                words.add(LyricWordSpan(wb, wb + wDur.coerceAtLeast(1L), txt))
            }
            if (words.isEmpty()) continue
            val curIdx = lyricIdx++
            val plain = words.joinToString("") { it.text }.trim()
            if (plain.isEmpty() || PLACEHOLDER_SLASH_REGEX.matches(plain)) continue
            val visRole = if (invRole == null) tracker.extractVisibleRole(plain) else null
            val (agent, _) = tracker.resolve(invRole, visRole, false)
            val roma = romaList.getOrNull(curIdx)?.filter { it.isNotBlank() }?.joinToString(" ")?.takeIf { it.isNotBlank() }
            val trans = transList.getOrNull(curIdx)?.takeIf { it.isNotBlank() }
            val lineEnd = max(lineStart + lineDur, words.last().endMs)
            out.add(
                LyricLine(
                    timeMs = words.first().beginMs,
                    text = plain,
                    translation = trans,
                    endTimeMs = lineEnd,
                    words = if (words.size > 1) words else emptyList(),
                    pronunciation = roma,
                    hasExplicitWordTiming = words.size > 1,
                    agent = agent
                )
            )
        }
        if (out.isEmpty()) return null
        val sorted = enforceDuetSoloGuard(out.sortedBy { it.timeMs })
        return ParsedLyrics(fillMissingEndTimes(sorted), synced = true, source = if (source == "LRC") "KRC" else source)
    }

    private fun parseLyricify(content: String, source: String): ParsedLyrics? {
        val rawLines = content.lines().map { it.trim() }
        if (rawLines.none { !KRC_YRC_LINE_REGEX.matches(it) && QRC_WORD_REGEX.containsMatchIn(it) }) return null
        val parsed = ArrayList<LyricLine>(rawLines.size)
        for (line in rawLines) {
            if (line.isEmpty() || META_TAG_REGEX.matches(line)) continue
            val attr = LYRICIFY_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val body = LYRICIFY_ATTR_REGEX.replace(line, "")
            val words = QRC_WORD_REGEX.findAll(body).mapNotNull { m ->
                val txt = m.groupValues[1]
                val wb = m.groupValues[2].toLongOrNull() ?: return@mapNotNull null
                val wd = m.groupValues[3].toLongOrNull() ?: return@mapNotNull null
                LyricWordSpan(wb, wb + wd.coerceAtLeast(1L), txt)
            }.toList()
            if (words.isEmpty()) continue
            val plain = words.joinToString("") { it.text }.trim()
            if (plain.isEmpty() || PLACEHOLDER_SLASH_REGEX.matches(plain)) continue
            val isBg = attr != null && attr !in 0..5
            val agent = if (attr == 2 || attr == 5 || attr == 8) "v2" else "v1"
            val start = words.first().beginMs
            val end = words.last().endMs
            if (isBg) {
                parsed.add(
                    LyricLine(
                        timeMs = start,
                        text = "",
                        endTimeMs = end,
                        backgroundText = plain,
                        backgroundWords = if (words.size > 1) words else emptyList(),
                        backgroundStartMs = start,
                        backgroundEndMs = end,
                        isTtml = true,
                        agent = agent
                    )
                )
            } else {
                parsed.add(
                    LyricLine(
                        timeMs = start,
                        text = plain,
                        endTimeMs = end,
                        words = if (words.size > 1) words else emptyList(),
                        isTtml = true,
                        hasExplicitWordTiming = words.size > 1,
                        agent = agent
                    )
                )
            }
        }
        if (parsed.isEmpty()) return null
        val attached = enforceDuetSoloGuard(attachBackgroundEntries(parsed))
        return ParsedLyrics(fillMissingEndTimes(attached), synced = true, source = if (source == "LRC") "逐字 LRC" else source)
    }

    private fun fillMissingEndTimes(lines: List<LyricLine>): List<LyricLine> {
        if (lines.isEmpty()) return lines
        return lines.mapIndexed { idx, line ->
            var followingStart: Long? = null
            for (j in (idx + 1) until lines.size) {
                if (lines[j].timeMs > line.timeMs) {
                    followingStart = lines[j].timeMs
                    break
                }
            }
            val resolvedEnd = when {
                line.endTimeMs > line.timeMs -> line.endTimeMs
                line.words.isNotEmpty() -> max(line.words.last().endMs, line.timeMs + 1L)
                followingStart != null && followingStart > line.timeMs -> followingStart
                else -> line.timeMs + 3500L
            }
            if (resolvedEnd != line.endTimeMs) line.copy(endTimeMs = resolvedEnd) else line
        }
    }

    private fun parseTimestampMs(match: MatchResult): Long {
        val min = match.groupValues[1].toLongOrNull() ?: 0L
        val sec = match.groupValues[2].toLongOrNull() ?: 0L
        val fracStr = match.groupValues[3]
        val ms = when (fracStr.length) {
            0 -> 0L
            1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
            2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
            else -> fracStr.substring(0, 3).toLongOrNull() ?: 0L
        }
        return min * 60_000L + sec * 1_000L + ms
    }

    private fun readTextAutoEncoding(bytes: ByteArray): String {
        if (bytes.size >= 2) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
            }
            if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
            }
        }
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        }
        val utf8 = String(bytes, StandardCharsets.UTF_8)
        if (!utf8.contains('\uFFFD')) return utf8
        return try {
            String(bytes, Charset.forName("GB18030"))
        } catch (_: Throwable) {
            utf8
        }
    }

    // --- Pure Kotlin Embedded Tag Readers (MP4/M4A, FLAC, ID3v2 MP3) ---

    internal fun readEmbeddedLyrics(file: File): String? = extractEmbeddedLyrics(file)

    private fun extractEmbeddedLyrics(file: File): String? {
        return try {
            when (file.extension.lowercase()) {
                "m4a", "mp4", "alac", "aac" -> readMp4Lyrics(file)
                "flac" -> readFlacLyrics(file)
                "mp3" -> readId3v2Lyrics(file)
                else -> null
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Embedded lyrics read failed for ${file.name}: ${t.message}")
            null
        }
    }

    private fun readMp4Lyrics(file: File): String? {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val moov = findMp4Atom(raf, 0L, len, "moov") ?: return null
            val udta = findMp4Atom(raf, moov.contentStart, moov.end, "udta") ?: return null
            val meta = findMp4Atom(raf, udta.contentStart, udta.end, "meta") ?: return null
            // 'meta' is a fullbox: 4 bytes version+flags before children
            val ilst = findMp4Atom(raf, meta.contentStart + 4, meta.end, "ilst") ?: return null
            val lyr = findMp4Atom(raf, ilst.contentStart, ilst.end, "\u00A9lyr") ?: return null
            val data = findMp4Atom(raf, lyr.contentStart, lyr.end, "data") ?: return null
            // 'data' atom has 8-byte header (type/flags + locale) before UTF-8 payload
            val payloadStart = data.contentStart + 8
            val payloadLen = (data.end - payloadStart).toInt()
            if (payloadLen <= 0 || payloadLen > 1024 * 1024) return null
            val buf = ByteArray(payloadLen)
            raf.seek(payloadStart)
            raf.readFully(buf)
            return String(buf, StandardCharsets.UTF_8)
        }
    }

    private data class Mp4Atom(val contentStart: Long, val end: Long)

    private fun findMp4Atom(raf: RandomAccessFile, start: Long, end: Long, target: String): Mp4Atom? {
        var pos = start
        val hdr = ByteArray(8)
        while (pos + 8 <= end) {
            raf.seek(pos)
            if (raf.read(hdr) != 8) break
            val bb = ByteBuffer.wrap(hdr)
            var size = bb.int.toLong() and 0xFFFFFFFFL
            val type = String(hdr, 4, 4, StandardCharsets.ISO_8859_1)
            var headerSize = 8L
            if (size == 1L) {
                if (pos + 16 > end) break
                val ext = ByteArray(8)
                raf.readFully(ext)
                size = ByteBuffer.wrap(ext).long
                headerSize = 16L
            } else if (size == 0L) {
                size = end - pos
            }
            if (size < headerSize || pos + size > end) break
            if (type == target) {
                return Mp4Atom(pos + headerSize, pos + size)
            }
            pos += size
        }
        return null
    }

    private fun readFlacLyrics(file: File): String? {
        RandomAccessFile(file, "r").use { raf ->
            val magic = ByteArray(4)
            if (raf.read(magic) != 4 || String(magic, StandardCharsets.US_ASCII) != "fLaC") return null
            var isLast = false
            val hdr = ByteArray(4)
            while (!isLast) {
                if (raf.read(hdr) != 4) break
                val first = hdr[0].toInt() and 0xFF
                isLast = (first and 0x80) != 0
                val blockType = first and 0x7F
                val blockSize = ((hdr[1].toInt() and 0xFF) shl 16) or
                    ((hdr[2].toInt() and 0xFF) shl 8) or
                    (hdr[3].toInt() and 0xFF)
                if (blockType == 4 && blockSize in 8..(2 * 1024 * 1024)) {
                    val data = ByteArray(blockSize)
                    raf.readFully(data)
                    return parseVorbisCommentLyrics(data)
                } else {
                    raf.seek(raf.filePointer + blockSize)
                }
            }
        }
        return null
    }

    private fun parseVorbisCommentLyrics(data: ByteArray): String? {
        var idx = 0
        fun readLEInt(): Int {
            if (idx + 4 > data.size) return -1
            val v = (data[idx].toInt() and 0xFF) or
                ((data[idx + 1].toInt() and 0xFF) shl 8) or
                ((data[idx + 2].toInt() and 0xFF) shl 16) or
                ((data[idx + 3].toInt() and 0xFF) shl 24)
            idx += 4
            return v
        }
        val vendorLen = readLEInt()
        if (vendorLen < 0 || idx + vendorLen > data.size) return null
        idx += vendorLen
        val count = readLEInt()
        if (count < 0) return null
        var unsynced: String? = null
        for (i in 0 until count) {
            val len = readLEInt()
            if (len < 0 || idx + len > data.size) break
            val comment = String(data, idx, len, StandardCharsets.UTF_8)
            idx += len
            val eq = comment.indexOf('=')
            if (eq > 0) {
                val key = comment.substring(0, eq).uppercase()
                val value = comment.substring(eq + 1)
                if (key == "LYRICS" || key == "SYNCEDLYRICS") return value
                if (key == "UNSYNCEDLYRICS" && unsynced == null) unsynced = value
            }
        }
        return unsynced
    }

    private fun readId3v2Lyrics(file: File): String? {
        RandomAccessFile(file, "r").use { raf ->
            val hdr = ByteArray(10)
            if (raf.read(hdr) != 10) return null
            if (hdr[0] != 'I'.code.toByte() || hdr[1] != 'D'.code.toByte() || hdr[2] != '3'.code.toByte()) {
                return null
            }
            val majorVersion = hdr[3].toInt() and 0xFF
            val tagSize = ((hdr[6].toInt() and 0x7F) shl 21) or
                ((hdr[7].toInt() and 0x7F) shl 14) or
                ((hdr[8].toInt() and 0x7F) shl 7) or
                (hdr[9].toInt() and 0x7F)
            if (tagSize <= 0 || tagSize > 16 * 1024 * 1024) return null
            val tagBytes = ByteArray(tagSize)
            raf.readFully(tagBytes)

            var pos = 0
            while (pos + 10 <= tagBytes.size) {
                val frameId = String(tagBytes, pos, 4, StandardCharsets.ISO_8859_1)
                if (frameId[0] == '\u0000') break
                val frameSize = if (majorVersion >= 4) {
                    ((tagBytes[pos + 4].toInt() and 0x7F) shl 21) or
                        ((tagBytes[pos + 5].toInt() and 0x7F) shl 14) or
                        ((tagBytes[pos + 6].toInt() and 0x7F) shl 7) or
                        (tagBytes[pos + 7].toInt() and 0x7F)
                } else {
                    ((tagBytes[pos + 4].toInt() and 0xFF) shl 24) or
                        ((tagBytes[pos + 5].toInt() and 0xFF) shl 16) or
                        ((tagBytes[pos + 6].toInt() and 0xFF) shl 8) or
                        (tagBytes[pos + 7].toInt() and 0xFF)
                }
                pos += 10
                if (frameSize <= 0 || pos + frameSize > tagBytes.size) break
                if (frameId == "USLT") {
                    return decodeId3Uslt(tagBytes, pos, frameSize)
                }
                pos += frameSize
            }
        }
        return null
    }

    private fun decodeId3Uslt(data: ByteArray, offset: Int, length: Int): String? {
        if (length < 5) return null
        val encoding = data[offset].toInt() and 0xFF
        // Skip encoding(1) + language(3) + content descriptor (null-terminated)
        val charset = when (encoding) {
            1 -> StandardCharsets.UTF_16
            2 -> StandardCharsets.UTF_16BE
            3 -> StandardCharsets.UTF_8
            else -> StandardCharsets.ISO_8859_1
        }
        var p = offset + 4
        val end = offset + length
        if (encoding == 1 || encoding == 2) {
            while (p + 1 < end) {
                if (data[p] == 0.toByte() && data[p + 1] == 0.toByte()) {
                    p += 2
                    break
                }
                p += 2
            }
        } else {
            while (p < end) {
                if (data[p] == 0.toByte()) {
                    p++
                    break
                }
                p++
            }
        }
        if (p >= end) return null
        return String(data, p, end - p, charset)
    }

    fun findAudioFilePathByGuid(guid: Long): String? {
        if (guid == 0L) return null
        val dbFile = resolveDbFile(null) ?: return null
        return try {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery(
                    """
                    SELECT d.path, m.filename
                    FROM plist_music_details m
                    LEFT JOIN plist_directory d ON m.loc = d.guid
                    WHERE m.guid = ?
                    LIMIT 1
                    """.trimIndent(),
                    arrayOf(guid.toString())
                ).use { c ->
                    if (c.moveToFirst()) {
                        val dir = c.getString(0)
                        val name = c.getString(1)
                        if (!dir.isNullOrBlank() && !name.isNullOrBlank()) {
                            File(dir, name).absolutePath
                        } else null
                    } else null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun findQueueTracks(currentGuid: Long, plistPosRaw: String?): List<QueueTrackItem> {
        val dbFile = resolveDbFile(null) ?: return emptyList()
        return try {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val rawPos = plistPosRaw?.takeIf { it.isNotBlank() }
                    ?: db.rawQuery(
                        "SELECT data FROM settings WHERE name = 'SETTING__PLIST_POS' LIMIT 1",
                        null
                    ).use { c -> if (c.moveToFirst()) c.getString(0) else null }

                val pGuid = rawPos?.let { PGUID_REGEX.find(it)?.groupValues?.get(1)?.toLongOrNull() } ?: 0L
                val pType = rawPos?.let { PTYPE_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: 0

                // 1. Dynamic queue if non-empty and active
                val queued = queryTrackRowsFast(
                    db,
                    """
                    SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                    FROM plist_queue_music_v2 q
                    JOIN plist_music_details m ON q.music = m.guid
                    ORDER BY q.sorder, q.rowid
                    """.trimIndent(),
                    null,
                    currentGuid,
                    pGuid.takeIf { it != 0L },
                    pType
                )
                if (queued.isNotEmpty() && (currentGuid == 0L || queued.any { it.guid == currentGuid })) {
                    return queued
                }

                // 2. Playlist (PTYPE=10)
                if (pType == 10 && pGuid != 0L) {
                    val items = queryPlaylistTracks(db, pGuid, currentGuid)
                    if (items.isNotEmpty()) return items
                }

                // 3. Directory (PTYPE=9 / folder)
                if ((pType == 9 || pType == 1) && pGuid != 0L) {
                    val items = queryFolderTracks(db, pGuid, currentGuid)
                    if (items.isNotEmpty()) return items
                }

                // 4. Album (PTYPE=4) or Artist (PTYPE=2) container
                if (pType == 4 && pGuid != 0L) {
                    val items = queryTrackRowsFast(
                        db,
                        """
                        SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                        FROM plist_music_details m
                        WHERE m.album = ?
                        ORDER BY COALESCE(m.disc_nr, 0), COALESCE(m.track_nr, 0), m.filename
                        """.trimIndent(),
                        arrayOf(pGuid.toString()),
                        currentGuid,
                        pGuid,
                        4
                    )
                    if (items.isNotEmpty()) return items
                }
                if (pType == 2 && pGuid != 0L) {
                    val items = queryTrackRowsFast(
                        db,
                        """
                        SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                        FROM plist_music_details m
                        WHERE m.artist = ?
                        ORDER BY COALESCE(m.album, 0), COALESCE(m.disc_nr, 0), COALESCE(m.track_nr, 0), m.filename
                        """.trimIndent(),
                        arrayOf(pGuid.toString()),
                        currentGuid,
                        pGuid,
                        2
                    )
                    if (items.isNotEmpty()) return items
                }

                // 5. Fallback via currentGuid's playlist or directory
                if (currentGuid != 0L) {
                    val foundPlist = db.rawQuery(
                        "SELECT plist FROM plist_music WHERE guid = ? LIMIT 1",
                        arrayOf(currentGuid.toString())
                    ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
                    if (foundPlist != null) {
                        val items = queryPlaylistTracks(db, foundPlist, currentGuid)
                        if (items.isNotEmpty()) return items
                    }

                    val foundLoc = db.rawQuery(
                        "SELECT loc FROM plist_music_details WHERE guid = ? LIMIT 1",
                        arrayOf(currentGuid.toString())
                    ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
                    if (foundLoc != null) {
                        val items = queryFolderTracks(db, foundLoc, currentGuid)
                        if (items.isNotEmpty()) return items
                    }
                }

                // 6. Last resort: any populated playlist
                if (pGuid != 0L) {
                    val items = queryPlaylistTracks(db, pGuid, currentGuid)
                    if (items.isNotEmpty()) return items
                }
                emptyList()
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: findQueueTracks error: ${t.message}")
            emptyList()
        }
    }

    fun findHistoryTracks(currentGuid: Long, limit: Int = 30): List<QueueTrackItem> {
        val dbFile = resolveDbFile(null) ?: return emptyList()
        val capped = limit.coerceIn(1, 80)
        return try {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val guids = ArrayList<Long>(capped + 10)
                db.rawQuery(
                    "SELECT guid FROM plist_recently_played_v2 GROUP BY guid ORDER BY MAX(timestamp) DESC LIMIT ?",
                    arrayOf((capped + 10).toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val g = c.getLong(0)
                        if (g != 0L) guids.add(g)
                    }
                }
                if (guids.isEmpty()) return emptyList()
                val detailMap = enrichTrackDetailsFromDb(db, guids)
                val result = ArrayList<QueueTrackItem>(capped)
                for (g in guids) {
                    val item = detailMap[g] ?: continue
                    if (isPlaceholderTrackMeta(item.title, item.artist, item.filePath)) continue
                    result.add(item.copy(isCurrent = (g == currentGuid), isHistory = true))
                    if (result.size >= capped) break
                }
                result
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: findHistoryTracks error: ${t.message}")
            emptyList()
        }
    }

    fun enrichTrackDetails(guids: Collection<Long>): Map<Long, QueueTrackItem> {
        if (guids.isEmpty()) return emptyMap()
        val cleanGuids = guids.filter { it != 0L }.distinct()
        if (cleanGuids.isEmpty()) return emptyMap()
        val missing = cleanGuids.filter { !trackDetailCache.containsKey(it) }
        if (missing.isEmpty()) {
            val map = HashMap<Long, QueueTrackItem>(cleanGuids.size)
            for (g in cleanGuids) {
                trackDetailCache[g]?.let { map[g] = it }
            }
            return map
        }
        val dbFile = resolveDbFile(null) ?: return emptyMap()
        return runCatching {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                enrichTrackDetailsFromDb(db, cleanGuids)
            }
        }.getOrDefault(emptyMap())
    }

    private fun queryPlaylistTracks(
        db: SQLiteDatabase,
        plistGuid: Long,
        currentGuid: Long,
        containerType: Int = 2
    ): List<QueueTrackItem> {
        return queryTrackRowsFast(
            db,
            """
            SELECT pm.guid, m.title, m.artist, m.album, m.loc, m.filename
            FROM plist_music pm
            JOIN plist_music_details m ON pm.guid = m.guid
            WHERE pm.plist = ?
            GROUP BY pm.guid
            ORDER BY COALESCE(pm.plorder, pm.rowid), pm.rowid
            """.trimIndent(),
            arrayOf(plistGuid.toString()),
            currentGuid,
            plistGuid,
            containerType
        )
    }

    private fun queryFolderTracks(db: SQLiteDatabase, locGuid: Long, currentGuid: Long): List<QueueTrackItem> {
        return queryTrackRowsFast(
            db,
            """
            SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
            FROM plist_music_details m
            WHERE m.loc = ?
            ORDER BY COALESCE(m.disc_nr, 0), COALESCE(m.track_nr, 0), m.filename
            """.trimIndent(),
            arrayOf(locGuid.toString()),
            currentGuid,
            locGuid,
            9
        )
    }

    private fun queryContainerTracks(
        db: SQLiteDatabase,
        pType: Int,
        pGuid: Long,
        currentGuid: Long
    ): List<QueueTrackItem> {
        return when (pType) {
            2 -> queryPlaylistTracks(db, pGuid, currentGuid, 2)
            3 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_music_details m
                WHERE m.genre = ?
                ORDER BY LOWER(COALESCE(NULLIF(m.title, ''), m.filename)), m.filename
                """.trimIndent(),
                arrayOf(pGuid.toString()),
                currentGuid,
                pGuid,
                3
            )
            4 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_music_details m
                WHERE m.artist = ?
                ORDER BY COALESCE(m.album, 0), COALESCE(m.disc_nr, 0), COALESCE(m.track_nr, 0), m.filename
                """.trimIndent(),
                arrayOf(pGuid.toString()),
                currentGuid,
                pGuid,
                4
            ).sortedBy { it.album.lowercase() }
            5 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_music_details m
                WHERE m.album = ?
                ORDER BY COALESCE(m.disc_nr, 0), COALESCE(m.track_nr, 0), m.filename
                """.trimIndent(),
                arrayOf(pGuid.toString()),
                currentGuid,
                pGuid,
                5
            )
            6 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_music_details m
                ORDER BY LOWER(COALESCE(NULLIF(m.title, ''), m.filename)), m.filename
                """.trimIndent(),
                null,
                currentGuid,
                pGuid,
                6
            )
            7 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_queue_music_v2 q
                JOIN plist_music_details m ON q.music = m.guid
                WHERE q.queue = ?
                ORDER BY q.sorder ASC, q.rowid ASC
                """.trimIndent(),
                arrayOf(pGuid.toString()),
                currentGuid,
                pGuid,
                7
            )
            9 -> {
                val direct = queryFolderTracks(db, pGuid, currentGuid)
                if (direct.isNotEmpty()) direct else queryPlaylistTracks(db, pGuid, currentGuid, 9)
            }
            10 -> {
                val srcTracks = queryPlaylistTracks(db, pGuid, currentGuid, 10)
                if (srcTracks.isNotEmpty()) srcTracks else queryFolderTracks(db, pGuid, currentGuid)
            }
            11 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM rating_music r
                JOIN plist_music_details m ON r.guid = m.guid
                WHERE r.user = ?
                ORDER BY r.auto DESC, m.filename
                """.trimIndent(),
                arrayOf(pGuid.toString()),
                currentGuid,
                pGuid,
                11
            )
            19 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_recently_added ra
                JOIN plist_music_details m ON ra.guid = m.guid
                ORDER BY ra.timestamp DESC
                """.trimIndent(),
                null,
                currentGuid,
                pGuid,
                19
            )
            20 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_recently_played_v2 rp
                JOIN plist_music_details m ON rp.guid = m.guid
                ORDER BY rp.timestamp DESC
                """.trimIndent(),
                null,
                currentGuid,
                pGuid,
                20
            )
            27 -> queryTrackRowsFast(
                db,
                """
                SELECT m.guid, m.title, m.artist, m.album, m.loc, m.filename
                FROM plist_most_played mp
                JOIN plist_music_details m ON mp.guid = m.guid
                ORDER BY mp.times_play DESC
                """.trimIndent(),
                null,
                currentGuid,
                pGuid,
                27
            )
            else -> emptyList()
        }
    }

    fun resolveQueueAndHistory(
        context: Context?,
        currentGuid: Long,
        livePType: Int,
        livePGuid: Long,
        plistPosRaw: String?,
        shuffleEnabled: Boolean,
        shuffleSeed: Long,
        memHistory: List<QueueTrackItem>,
        includeHistory: Boolean = true
    ): Pair<List<QueueTrackItem>, List<QueueTrackItem>?> {
        val dbFile = resolveDbFile(context)
            ?: return emptyList<QueueTrackItem>() to if (includeHistory) memHistory.take(30) else null
        val nowMs = SystemClock.elapsedRealtime()
        val expectedKey = if (livePType > 0 && (livePGuid != 0L || livePType in setOf(6, 19, 20, 27))) {
            "$livePType:$livePGuid"
        } else {
            ""
        }
        val cachedHit = synchronized(queueCacheLock) {
            if (expectedKey.isNotEmpty() &&
                cachedContainerKey == expectedKey &&
                (nowMs - cachedContainerAtMs) < CONTAINER_CACHE_TTL_MS &&
                cachedContainerTracks.isNotEmpty() &&
                (currentGuid == 0L || cachedContainerTracks.any { it.guid == currentGuid })
            ) {
                cachedContainerTracks
            } else null
        }

        var sharedDb: SQLiteDatabase? = null
        fun openDbOnce(): SQLiteDatabase {
            return sharedDb ?: SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY
            ).also { sharedDb = it }
        }

        return try {
            val baseTracks: List<QueueTrackItem> = runCatching {
                if (cachedHit != null) {
                    cachedHit.map { item ->
                        val isCur = (currentGuid != 0L && item.guid == currentGuid)
                        if (item.isCurrent == isCur) item else item.copy(isCurrent = isCur)
                    }
                } else {
                    loadBaseQueueWithDb(openDbOnce(), nowMs, currentGuid, livePType, livePGuid, plistPosRaw)
                }
            }.onFailure {
                XposedBridge.log("$TAG: resolveQueueAndHistory queue err: ${it.message}")
            }.getOrDefault(emptyList())

            val orderedQueue = orderQueueItems(baseTracks, currentGuid, shuffleEnabled, shuffleSeed)

            val historyItems: List<QueueTrackItem>? = if (!includeHistory) {
                null
            } else {
                runCatching {
                    buildMergedHistoryWithDb(openDbOnce(), currentGuid, memHistory)
                }.onFailure {
                    XposedBridge.log("$TAG: resolveQueueAndHistory history err: ${it.message}")
                }.getOrDefault(memHistory.take(30))
            }

            orderedQueue to historyItems
        } finally {
            runCatching { sharedDb?.close() }
        }
    }

    private fun loadBaseQueueWithDb(
        db: SQLiteDatabase,
        nowMs: Long,
        currentGuid: Long,
        livePType: Int,
        livePGuid: Long,
        plistPosRaw: String?
    ): List<QueueTrackItem> {
        fun tryCandidate(pType: Int, pGuid: Long): List<QueueTrackItem>? {
            if (pType <= 0 || (pGuid == 0L && pType !in setOf(6, 19, 20, 27))) return null
            val list = queryContainerTracks(db, pType, pGuid, currentGuid)
            if (list.isEmpty()) return null
            if (currentGuid != 0L && list.none { it.guid == currentGuid }) return null
            synchronized(queueCacheLock) {
                cachedContainerKey = "$pType:$pGuid"
                cachedContainerAtMs = nowMs
                cachedContainerTracks = list
            }
            return list
        }

        tryCandidate(livePType, livePGuid)?.let { return it }

        val posStr = plistPosRaw?.takeIf { it.isNotBlank() } ?: runCatching {
            db.rawQuery("SELECT data FROM settings WHERE name = 'SETTING__PLIST_POS' LIMIT 1", null)
                .use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()

        if (!posStr.isNullOrBlank()) {
            val sType = PTYPE_REGEX.find(posStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val sGuid = PGUID_REGEX.find(posStr)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            tryCandidate(sType, sGuid)?.let { return it }
        }

        if (currentGuid != 0L) {
            val loc = runCatching {
                db.rawQuery("SELECT loc FROM plist_music_details WHERE guid = ? LIMIT 1", arrayOf(currentGuid.toString()))
                    .use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            }.getOrDefault(0L)
            if (loc != 0L) {
                tryCandidate(9, loc)?.let { return it }
            }
            val plist = runCatching {
                db.rawQuery("SELECT plist FROM plist_music WHERE guid = ? LIMIT 1", arrayOf(currentGuid.toString()))
                    .use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            }.getOrDefault(0L)
            if (plist != 0L) {
                tryCandidate(2, plist)?.let { return it }
                tryCandidate(10, plist)?.let { return it }
            }
        }

        tryCandidate(6, 5L)?.let { return it }
        return emptyList()
    }

    fun queryHistoryMerged(
        context: Context?,
        currentGuid: Long,
        memHistory: List<QueueTrackItem>
    ): List<QueueTrackItem> {
        val dbFile = resolveDbFile(context) ?: return memHistory.take(30)
        return runCatching {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                buildMergedHistoryWithDb(db, currentGuid, memHistory)
            }
        }.getOrDefault(memHistory.take(30))
    }

    fun enrichOrderedGuids(
        context: Context?,
        guids: List<Long>,
        currentGuid: Long,
        pType: Int,
        pGuid: Long
    ): List<QueueTrackItem> {
        if (guids.isEmpty()) return emptyList()
        val detailsMap = HashMap<Long, QueueTrackItem>(guids.size)
        val missing = ArrayList<Long>()
        val missingSeen = HashSet<Long>()
        for (g in guids) {
            if (g == 0L) continue
            val cached = trackDetailCache[g]
            if (cached != null) {
                detailsMap[g] = cached
            } else if (missingSeen.add(g)) {
                missing.add(g)
            }
        }
        if (missing.isNotEmpty()) {
            val dbFile = resolveDbFile(context)
            if (dbFile != null) {
                val loaded = runCatching {
                    SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                        enrichTrackDetailsFromDb(db, missing)
                    }
                }.getOrDefault(emptyMap())
                detailsMap.putAll(loaded)
            }
        }

        return guids.map { g ->
            val d = detailsMap[g]
            val mediaId = if (pType > 0 && g != 0L) {
                buildTrackMediaId(pGuid, pType, g, 0L)
            } else {
                d?.mediaId
            }
            if (d != null) {
                d.copy(
                    mediaId = mediaId ?: d.mediaId,
                    isCurrent = (g != 0L && g == currentGuid)
                )
            } else {
                QueueTrackItem(
                    guid = g,
                    title = "Track #$g",
                    artist = "Unknown Artist",
                    album = "",
                    mediaId = mediaId,
                    isCurrent = (g != 0L && g == currentGuid)
                )
            }
        }
    }

    fun browseTabRoot(
        mpCls: Class<*>,
        context: Context?,
        tab: QueueTab,
        currentGuid: Long
    ): List<LibraryBrowseItem> {
        return when (tab) {
            QueueTab.PLAYLISTS -> {
                val folders = browseMlibPath(mpCls, context, "TOP:8,ITR:0,POS:0|", currentGuid)
                val playlists = browseMlibPath(mpCls, context, "TOP:0,ITR:0,POS:0|", currentGuid)
                    .filterNot { it.isGroup && it.containerType == 20 }
                val merged = LinkedHashMap<String, LibraryBrowseItem>(folders.size + playlists.size)
                for (item in folders) {
                    val key = if (item.isGroup) item.browsePath else item.playMediaId
                    if (key.isNotBlank()) merged[key] = item
                }
                for (item in playlists) {
                    val key = if (item.isGroup) item.browsePath else item.playMediaId
                    if (key.isNotBlank() && !merged.containsKey(key)) merged[key] = item
                }
                if (merged.isNotEmpty()) {
                    merged.values.toList()
                } else {
                    browseMlibPath(mpCls, context, "TOP:13,ITR:0,POS:0|", currentGuid)
                }
            }
            QueueTab.RATINGS -> {
                browseMlibPath(mpCls, context, "TOP:10,ITR:0,POS:0|", currentGuid).map { item ->
                    if (item.isGroup && item.containerType == 11) {
                        val stars = item.containerGuid.toInt().coerceIn(0, 5)
                        val starLabel = if (stars in 1..5) {
                            "${"★".repeat(stars)}${"☆".repeat(5 - stars)} ($stars 星)"
                        } else if (item.title.isNotBlank()) {
                            item.title
                        } else {
                            "未评分"
                        }
                        item.copy(title = starLabel)
                    } else item
                }
            }
            QueueTab.ARTISTS -> browseMlibPath(mpCls, context, "TOP:1,ITR:0,POS:0|", currentGuid)
            QueueTab.GENRES -> browseMlibPath(mpCls, context, "TOP:4,ITR:0,POS:0|", currentGuid)
            QueueTab.ALBUMS -> browseMlibPath(mpCls, context, "TOP:3,ITR:0,POS:0|", currentGuid)
            else -> emptyList()
        }
    }

    fun browseMlibPath(
        mpCls: Class<*>,
        context: Context?,
        parentPath: String,
        currentGuid: Long
    ): List<LibraryBrowseItem> {
        val rawArr = runCatching {
            XposedHelpers.callStaticMethod(mpCls, "APPMlibTreeLeaf", parentPath, "browse") as? Array<*>
        }.onFailure {
            XposedBridge.log("$TAG: APPMlibTreeLeaf browse($parentPath) failed: ${it.message}")
        }.getOrNull() ?: return emptyList()

        val draft = ArrayList<LibraryBrowseItem>(rawArr.size)
        val leafGuids = ArrayList<Long>()
        val parentPType = PTYPE_REGEX.find(parentPath)?.groupValues?.get(1)?.toIntOrNull()
            ?: TYPE_REGEX.find(parentPath)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val parentPGuid = PGUID_REGEX.find(parentPath)?.groupValues?.get(1)?.toLongOrNull()
            ?: GUID_REGEX.find(parentPath)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

        for (raw in rawArr) {
            if (raw == null) continue
            val isGroup = runCatching { XposedHelpers.getBooleanField(raw, "group") }.getOrDefault(false)
            val id = runCatching { XposedHelpers.getObjectField(raw, "id") as? String }.getOrNull().orEmpty()
            val title = runCatching { XposedHelpers.getObjectField(raw, "title") as? String }.getOrNull().orEmpty()
            val subtitle = runCatching { XposedHelpers.getObjectField(raw, "subtitle") as? String }.getOrNull().orEmpty()
            val icon = runCatching { XposedHelpers.getObjectField(raw, "icon") as? String }.getOrNull()
            if (id.isBlank()) continue

            if (isGroup) {
                val childPath = if (parentPath.endsWith("|")) "$parentPath$id" else "$parentPath;$id"
                val cType = TYPE_REGEX.find(id)?.groupValues?.get(1)?.toIntOrNull()
                    ?: PTYPE_REGEX.find(id)?.groupValues?.get(1)?.toIntOrNull() ?: parentPType
                val cGuid = GUID_REGEX.find(id)?.groupValues?.get(1)?.toLongOrNull()
                    ?: PGUID_REGEX.find(id)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                draft.add(
                    LibraryBrowseItem(
                        isGroup = true,
                        title = title.ifBlank { subtitle.ifBlank { id } },
                        subtitle = subtitle,
                        browsePath = childPath,
                        containerType = cType,
                        containerGuid = cGuid,
                        iconPath = icon
                    )
                )
            } else {
                val eGuid = EGUID_REGEX.find(id)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val pType = PTYPE_REGEX.find(id)?.groupValues?.get(1)?.toIntOrNull() ?: parentPType
                val pGuid = PGUID_REGEX.find(id)?.groupValues?.get(1)?.toLongOrNull() ?: parentPGuid
                val playId = "$id!$parentPath"
                if (eGuid != 0L) leafGuids.add(eGuid)
                draft.add(
                    LibraryBrowseItem(
                        isGroup = false,
                        title = title.ifBlank { "Unknown Track" },
                        subtitle = subtitle,
                        playMediaId = playId,
                        guid = eGuid,
                        containerType = pType,
                        containerGuid = pGuid,
                        iconPath = icon,
                        isCurrent = (eGuid != 0L && eGuid == currentGuid)
                    )
                )
            }
        }

        val detailMap = if (leafGuids.isNotEmpty()) {
            val dbFile = resolveDbFile(context)
            if (dbFile != null) {
                runCatching {
                    SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                        enrichTrackDetailsFromDb(db, leafGuids)
                    }
                }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
        } else {
            emptyMap()
        }

        return draft.map { item ->
            if (item.isGroup) {
                item
            } else {
                val (fallbackArtist, fallbackAlbum) = sanitizeRawTrackSubtitle(item.subtitle)
                val d = if (item.guid != 0L) detailMap[item.guid] else null
                if (d != null) {
                    val cleanArtist = d.artist.takeIf {
                        it.isNotBlank() && !it.equals("Unknown Artist", ignoreCase = true)
                    } ?: fallbackArtist.ifBlank { d.artist }
                    val cleanAlbum = d.album.ifBlank { fallbackAlbum }
                    item.copy(
                        subtitle = cleanArtist,
                        filePath = d.filePath,
                        coverPath = d.coverPath,
                        album = cleanAlbum,
                        durationSec = d.durationSec,
                        trackNr = d.trackNr,
                        discNr = d.discNr,
                        fileTime = d.fileTime
                    )
                } else {
                    item.copy(
                        subtitle = fallbackArtist,
                        album = item.album.ifBlank { fallbackAlbum }
                    )
                }
            }
        }
    }

    internal fun sanitizeRawTrackSubtitle(raw: String): Pair<String, String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "" to ""
        val prefixRegex = Regex("""^\s*\d+(?:\s*/\s*\d+)?\s*[-–—.]\s*""")
        val hadLeadingIndex = prefixRegex.containsMatchIn(trimmed)
        val cleaned = trimmed.replaceFirst(prefixRegex, "").trim()
        if (cleaned.isEmpty()) return "" to ""

        val spacedParts = cleaned.split(Regex("""\s+[-–—]\s+"""))
        if (spacedParts.size >= 2) {
            val artist = spacedParts[0].trim()
            val album = spacedParts.drop(1).joinToString(" - ").trim()
            return artist to album
        }
        if (hadLeadingIndex && cleaned.contains('-')) {
            val tightParts = cleaned.split('-', limit = 2)
            if (tightParts.size == 2) {
                return tightParts[0].trim() to tightParts[1].trim()
            }
        }
        return cleaned to ""
    }

    internal fun formatTrackSubtitle(artist: String, album: String): String {
        val cleanArtist = artist.trim().takeUnless { it.equals("Unknown Artist", ignoreCase = true) }.orEmpty()
        val cleanAlbum = album.trim()
        return when {
            cleanArtist.isNotEmpty() && cleanAlbum.isNotEmpty() && !cleanAlbum.equals(cleanArtist, ignoreCase = true) ->
                "$cleanArtist · $cleanAlbum"
            cleanArtist.isNotEmpty() -> cleanArtist
            cleanAlbum.isNotEmpty() -> cleanAlbum
            else -> "Unknown Artist"
        }
    }

    internal fun filterAndSortBrowseItems(
        items: List<LibraryBrowseItem>,
        query: String,
        sortMode: BrowseSortMode,
        chart: ChartSortData? = null,
        fallbackSortMode: BrowseSortMode = BrowseSortMode.NEUTRON_DEFAULT
    ): List<LibraryBrowseItem> {
        if (items.isEmpty()) return items
        val tokens = query.trim().lowercase(Locale.ROOT)
            .split(Regex("""\s+"""))
            .filter { it.isNotEmpty() }
        val filtered = if (tokens.isEmpty()) {
            items
        } else {
            items.filter { item ->
                val namePart = item.filePath?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
                val hay = buildString {
                    append(item.title).append('\n')
                    append(item.subtitle).append('\n')
                    append(item.album).append('\n')
                    append(namePart)
                }.lowercase(Locale.ROOT)
                tokens.all { tok -> hay.contains(tok) }
            }
        }
        if (filtered.size <= 1 || sortMode == BrowseSortMode.NEUTRON_DEFAULT) {
            return filtered
        }
        if (sortMode == BrowseSortMode.NEUTRON_REVERSE) {
            return filtered.asReversed()
        }
        if (sortMode.isChart) {
            val fallbackMode = fallbackSortMode.takeUnless { it.isChart }
                ?: BrowseSortMode.NEUTRON_DEFAULT
            val fallbackSorted = filterAndSortBrowseItems(
                filtered,
                "",
                fallbackMode
            )
            if (chart == null || chart.isEmpty) return fallbackSorted
            return sortBrowseItemsByChart(
                filtered,
                chart,
                descending = sortMode == BrowseSortMode.CHART_DESC,
                fallbackSorted = fallbackSorted
            )
        }

        val collator = Collator.getInstance(Locale.CHINA).apply {
            strength = Collator.PRIMARY
        }

        fun compareText(a: String, b: String): Int {
            val ta = a.trim()
            val tb = b.trim()
            if (ta.isEmpty() && tb.isEmpty()) return 0
            if (ta.isEmpty()) return 1
            if (tb.isEmpty()) return -1
            val c = collator.compare(ta, tb)
            return if (c != 0) c else ta.compareTo(tb, ignoreCase = true)
        }

        fun compareDiscTrack(a: LibraryBrowseItem, b: LibraryBrowseItem): Int {
            val da = if (a.discNr > 0) a.discNr else Int.MAX_VALUE
            val db = if (b.discNr > 0) b.discNr else Int.MAX_VALUE
            if (da != db) return da.compareTo(db)
            val ta = if (a.trackNr > 0) a.trackNr else Int.MAX_VALUE
            val tb = if (b.trackNr > 0) b.trackNr else Int.MAX_VALUE
            return ta.compareTo(tb)
        }

        val indexed = filtered.mapIndexed { idx, item -> idx to item }
        val sorted = indexed.sortedWith { pa, pb ->
            val a = pa.second
            val b = pb.second
            if (a.isGroup != b.isGroup) {
                return@sortedWith if (a.isGroup) -1 else 1
            }
            val cmp = when (sortMode) {
                BrowseSortMode.NEUTRON_DEFAULT,
                BrowseSortMode.NEUTRON_REVERSE,
                BrowseSortMode.CHART_ASC,
                BrowseSortMode.CHART_DESC -> 0
                BrowseSortMode.TITLE_ASC -> compareText(a.title, b.title)
                BrowseSortMode.TITLE_DESC -> compareText(b.title, a.title)
                BrowseSortMode.ARTIST_ASC -> {
                    val c = compareText(a.subtitle, b.subtitle)
                    if (c != 0) c else compareText(a.title, b.title)
                }
                BrowseSortMode.ALBUM_ASC -> {
                    val c = compareText(a.album, b.album)
                    if (c != 0) {
                        c
                    } else {
                        val tc = compareDiscTrack(a, b)
                        if (tc != 0) tc else compareText(a.title, b.title)
                    }
                }
                BrowseSortMode.DATE_DESC -> {
                    val c = b.fileTime.compareTo(a.fileTime)
                    if (c != 0) c else compareText(a.title, b.title)
                }
                BrowseSortMode.DATE_ASC -> {
                    val fa = if (a.fileTime > 0L) a.fileTime else Long.MAX_VALUE
                    val fb = if (b.fileTime > 0L) b.fileTime else Long.MAX_VALUE
                    val c = fa.compareTo(fb)
                    if (c != 0) c else compareText(a.title, b.title)
                }
                BrowseSortMode.TRACK_ASC -> {
                    val tc = compareDiscTrack(a, b)
                    if (tc != 0) tc else compareText(a.title, b.title)
                }
                BrowseSortMode.DURATION_ASC -> {
                    val da = if (a.durationSec > 0L) a.durationSec else Long.MAX_VALUE
                    val db = if (b.durationSec > 0L) b.durationSec else Long.MAX_VALUE
                    val c = da.compareTo(db)
                    if (c != 0) c else compareText(a.title, b.title)
                }
                BrowseSortMode.DURATION_DESC -> {
                    val c = b.durationSec.compareTo(a.durationSec)
                    if (c != 0) c else compareText(a.title, b.title)
                }
            }
            if (cmp != 0) cmp else pa.first.compareTo(pb.first)
        }
        return sorted.map { it.second }
    }

    fun persistPlaylistTrackOrder(context: Context?, pType: Int, pGuid: Long, orderedGuids: List<Long>) {
        if ((pType != 2 && pType != 7) || pGuid == 0L || orderedGuids.isEmpty()) return
        val dbFile = resolveDbFile(context) ?: return
        runCatching {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.beginTransaction()
                try {
                    if (pType == 2) {
                        val stmt = db.compileStatement("UPDATE plist_music SET plorder = ? WHERE plist = ? AND guid = ?")
                        orderedGuids.forEachIndexed { idx, guid ->
                            stmt.clearBindings()
                            stmt.bindLong(1, idx.toLong())
                            stmt.bindLong(2, pGuid)
                            stmt.bindLong(3, guid)
                            stmt.executeUpdateDelete()
                        }
                        stmt.close()
                    } else {
                        val stmt = db.compileStatement("UPDATE plist_queue_music_v2 SET sorder = ? WHERE queue = ? AND music = ?")
                        orderedGuids.forEachIndexed { idx, guid ->
                            stmt.clearBindings()
                            stmt.bindLong(1, idx.toLong())
                            stmt.bindLong(2, pGuid)
                            stmt.bindLong(3, guid)
                            stmt.executeUpdateDelete()
                        }
                        stmt.close()
                    }
                    db.setTransactionSuccessful()
                    synchronized(queueCacheLock) {
                        cachedContainerKey = ""
                    }
                } finally {
                    db.endTransaction()
                }
            }
        }.onFailure {
            XposedBridge.log("$TAG: persistPlaylistTrackOrder(type=$pType guid=$pGuid) err: ${it.message}")
        }
    }

    private fun buildMergedHistoryWithDb(
        db: SQLiteDatabase,
        currentGuid: Long,
        memHistory: List<QueueTrackItem>
    ): List<QueueTrackItem> {
        val dbHistoryGuids = ArrayList<Long>(40)
        db.rawQuery(
            "SELECT guid FROM plist_recently_played_v2 GROUP BY guid ORDER BY MAX(timestamp) DESC LIMIT 40",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val g = c.getLong(0)
                if (g != 0L) dbHistoryGuids.add(g)
            }
        }
        val allGuids = ArrayList<Long>(memHistory.size + dbHistoryGuids.size)
        for (m in memHistory) {
            if (m.guid != 0L) allGuids.add(m.guid)
        }
        allGuids.addAll(dbHistoryGuids)
        val detailMap = if (allGuids.isNotEmpty()) enrichTrackDetailsFromDb(db, allGuids) else emptyMap()

        val merged = ArrayList<QueueTrackItem>(memHistory.size + dbHistoryGuids.size)
        val seen = HashSet<Long>()
        for (m in memHistory) {
            if (isPlaceholderTrackMeta(m.title, m.artist, m.filePath)) continue
            if (m.guid != 0L && !seen.add(m.guid)) continue
            val d = detailMap[m.guid]
            if (d != null && isPlaceholderTrackMeta(d.title, d.artist, d.filePath)) continue
            merged.add(
                if (d != null) {
                    d.copy(isCurrent = (m.guid != 0L && m.guid == currentGuid), isHistory = true)
                } else {
                    m.copy(isCurrent = (m.guid != 0L && m.guid == currentGuid), isHistory = true)
                }
            )
        }
        for (g in dbHistoryGuids) {
            if (!seen.add(g)) continue
            val d = detailMap[g] ?: continue
            if (isPlaceholderTrackMeta(d.title, d.artist, d.filePath)) continue
            merged.add(d.copy(isCurrent = (g == currentGuid), isHistory = true))
        }
        return merged.take(30)
    }

    internal fun isPlaceholderTrackMeta(
        title: String?,
        artist: String? = null,
        filePath: String? = null
    ): Boolean {
        val t = title?.trim().orEmpty()
        if (t.isEmpty()) return filePath.isNullOrBlank()
        val lower = t.lowercase()
        if (lower == "-/-" || lower == "..." || lower == "…" || lower == "loading" || lower == "loading...") return true
        if (lower.startsWith("服务正在加载") ||
            lower.startsWith("服務正在載入") ||
            lower.startsWith("正在加载") ||
            lower.startsWith("正在載入") ||
            lower.startsWith("加载中") ||
            lower.startsWith("载入中") ||
            lower.startsWith("service is loading") ||
            lower.startsWith("service loading") ||
            lower.startsWith("starting service") ||
            lower.startsWith("initializing")
        ) return true
        val a = artist?.trim()?.lowercase().orEmpty()
        if (a.startsWith("服务正在加载") || a.startsWith("service is loading")) return true
        return false
    }

    private fun getOrLoadLookupTables(db: SQLiteDatabase, forceRefresh: Boolean = false): DbLookupTables {
        val now = SystemClock.elapsedRealtime()
        val existing = cachedLookupTables
        if (!forceRefresh && existing != null && (now - existing.loadedAtMs) < LOOKUP_CACHE_TTL_MS) {
            return existing
        }
        synchronized(dbLookupLock) {
            val recheck = cachedLookupTables
            val recheckNow = SystemClock.elapsedRealtime()
            if (!forceRefresh && recheck != null && (recheckNow - recheck.loadedAtMs) < LOOKUP_CACHE_TTL_MS) {
                return recheck
            }
            val artists = HashMap<Long, String>(9216)
            db.rawQuery("SELECT guid, name FROM plist_artist", null).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1)
                    if (!name.isNullOrBlank()) artists[c.getLong(0)] = name
                }
            }
            val albums = HashMap<Long, String>(20480)
            db.rawQuery("SELECT guid, name FROM plist_album", null).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1)
                    if (!name.isNullOrBlank()) albums[c.getLong(0)] = name
                }
            }
            val dirs = HashMap<Long, String>(16384)
            db.rawQuery("SELECT guid, path FROM plist_directory", null).use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(1)
                    if (!path.isNullOrBlank()) dirs[c.getLong(0)] = path
                }
            }
            val arts = HashMap<Long, String>(16384)
            db.rawQuery("SELECT loc, path FROM plist_art", null).use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(1)
                    if (!path.isNullOrBlank()) {
                        arts.putIfAbsent(c.getLong(0), path)
                    }
                }
            }
            return DbLookupTables(recheckNow, artists, albums, dirs, arts).also {
                cachedLookupTables = it
            }
        }
    }

    private fun cacheTrackDetail(item: QueueTrackItem) {
        if (item.guid == 0L) return
        if (trackDetailCache.size > MAX_TRACK_DETAIL_CACHE) {
            trackDetailCache.clear()
        }
        trackDetailCache[item.guid] = if (!item.isCurrent && !item.isHistory) {
            item
        } else {
            item.copy(isCurrent = false, isHistory = false)
        }
    }

    private fun enrichTrackDetailsFromDb(db: SQLiteDatabase, guids: List<Long>): Map<Long, QueueTrackItem> {
        val clean = guids.filter { it != 0L }.distinct()
        if (clean.isEmpty()) return emptyMap()
        val map = HashMap<Long, QueueTrackItem>(clean.size)
        val missing = ArrayList<Long>()
        for (g in clean) {
            val cached = trackDetailCache[g]
            if (cached != null && cached.hasSortMeta) {
                map[g] = cached
            } else {
                missing.add(g)
            }
        }
        if (missing.isEmpty()) return map

        if (missing.size > 20_000) {
            val lookup = getOrLoadLookupTables(db)
            val missingSet = missing.toHashSet()
            db.rawQuery(
                "SELECT guid, title, artist, album, loc, filename, COALESCE(duration, 0), COALESCE(track_nr, 0), COALESCE(disc_nr, 0), COALESCE(filetime, 0) FROM plist_music_details",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val guid = c.getLong(0)
                    if (!missingSet.contains(guid)) continue
                    val item = buildTrackItemFromRow(
                        lookup = lookup,
                        guid = guid,
                        rawTitle = c.getString(1),
                        artistId = c.getLong(2),
                        albumId = c.getLong(3),
                        locId = c.getLong(4),
                        filename = c.getString(5),
                        currentGuid = 0L,
                        containerGuid = null,
                        containerType = 0,
                        isHistory = false,
                        durationSec = c.getLong(6),
                        trackNr = c.getInt(7),
                        discNr = c.getInt(8),
                        fileTime = c.getLong(9),
                        hasSortMeta = true
                    )
                    cacheTrackDetail(item)
                    map[guid] = item
                }
            }
            return map
        }

        for (chunk in missing.chunked(900)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = Array(chunk.size) { i -> chunk[i].toString() }
            val list = queryTrackRowsFast(
                db,
                """
                SELECT guid, title, artist, album, loc, filename, COALESCE(duration, 0), COALESCE(track_nr, 0), COALESCE(disc_nr, 0), COALESCE(filetime, 0)
                FROM plist_music_details
                WHERE guid IN ($placeholders)
                """.trimIndent(),
                args,
                0L,
                null,
                0
            )
            for (item in list) {
                if (item.guid != 0L) map[item.guid] = item
            }
        }
        return map
    }

    fun orderQueueItems(
        baseTracks: List<QueueTrackItem>,
        currentGuid: Long,
        shuffleEnabled: Boolean,
        shuffleSeed: Long
    ): List<QueueTrackItem> {
        if (baseTracks.size <= 1) return baseTracks
        val working: List<QueueTrackItem> = if (!shuffleEnabled) {
            baseTracks
        } else {
            val shuffled = ArrayList(baseTracks)
            val rng = java.util.Random(shuffleSeed)
            for (i in shuffled.size - 1 downTo 1) {
                val j = rng.nextInt(i + 1)
                val tmp = shuffled[i]
                shuffled[i] = shuffled[j]
                shuffled[j] = tmp
            }
            shuffled
        }
        val curIdx = if (currentGuid != 0L) working.indexOfFirst { it.guid == currentGuid } else -1
        if (curIdx < 0) return working
        val rotated = ArrayList<QueueTrackItem>(working.size)
        for (i in 1 until working.size) {
            rotated.add(working[(curIdx + i) % working.size])
        }
        rotated.add(working[curIdx])
        return rotated
    }

    private fun buildTrackMediaId(
        containerGuid: Long?,
        containerType: Int,
        guid: Long,
        rowLoc: Long
    ): String? {
        return when {
            containerGuid != null && containerType > 0 && guid != 0L && (containerGuid != 0L || containerType in setOf(6, 19, 20, 27)) -> {
                if (containerType == 2 || containerType == 10) {
                    "PGUID:$containerGuid;PTYPE:$containerType;EGUID:$guid;EPRGR:0!TOP:0,ITR:0,POS:0|TYPE:$containerType,GUID:$containerGuid"
                } else {
                    "PGUID:$containerGuid;PTYPE:$containerType;EGUID:$guid;EPRGR:0!"
                }
            }
            guid != 0L && rowLoc != 0L -> {
                "PGUID:$rowLoc;PTYPE:9;EGUID:$guid;EPRGR:0!"
            }
            else -> null
        }
    }

    private fun buildTrackItemFromRow(
        lookup: DbLookupTables,
        guid: Long,
        rawTitle: String?,
        artistId: Long,
        albumId: Long,
        locId: Long,
        filename: String?,
        currentGuid: Long,
        containerGuid: Long?,
        containerType: Int,
        isHistory: Boolean,
        durationSec: Long = 0L,
        trackNr: Int = 0,
        discNr: Int = 0,
        fileTime: Long = 0L,
        hasSortMeta: Boolean = false
    ): QueueTrackItem {
        val title = rawTitle.orEmpty()
        val artist = lookup.artists[artistId].orEmpty()
        val album = lookup.albums[albumId].orEmpty()
        val dir = lookup.dirs[locId]
        val artFile = lookup.arts[locId]
        val filePath = if (!dir.isNullOrBlank() && !filename.isNullOrBlank()) {
            File(dir, filename).absolutePath
        } else null
        val coverPath = if (!dir.isNullOrBlank() && !artFile.isNullOrBlank()) {
            File(dir, artFile).absolutePath
        } else null
        val mediaId = buildTrackMediaId(containerGuid, containerType, guid, locId)
        return QueueTrackItem(
            guid = guid,
            title = title.ifBlank { filename ?: "Unknown Track" },
            artist = artist.ifBlank { album.ifBlank { "Unknown Artist" } },
            album = album,
            filePath = filePath,
            coverPath = coverPath,
            mediaId = mediaId,
            isCurrent = (guid != 0L && guid == currentGuid),
            isHistory = isHistory,
            durationSec = durationSec,
            trackNr = trackNr,
            discNr = discNr,
            fileTime = fileTime,
            hasSortMeta = hasSortMeta
        )
    }

    private fun queryTrackRowsFast(
        db: SQLiteDatabase,
        sql: String,
        args: Array<String>?,
        currentGuid: Long,
        containerGuid: Long?,
        containerType: Int,
        isHistory: Boolean = false
    ): List<QueueTrackItem> {
        val lookup = getOrLoadLookupTables(db)
        val result = ArrayList<QueueTrackItem>()
        db.rawQuery(sql, args).use { c ->
            val hasSortCols = c.columnCount >= 10
            while (c.moveToNext()) {
                val item = buildTrackItemFromRow(
                    lookup = lookup,
                    guid = c.getLong(0),
                    rawTitle = c.getString(1),
                    artistId = c.getLong(2),
                    albumId = c.getLong(3),
                    locId = c.getLong(4),
                    filename = c.getString(5),
                    currentGuid = currentGuid,
                    containerGuid = containerGuid,
                    containerType = containerType,
                    isHistory = isHistory,
                    durationSec = if (hasSortCols) c.getLong(6) else 0L,
                    trackNr = if (hasSortCols) c.getInt(7) else 0,
                    discNr = if (hasSortCols) c.getInt(8) else 0,
                    fileTime = if (hasSortCols) c.getLong(9) else 0L,
                    hasSortMeta = hasSortCols
                )
                cacheTrackDetail(item)
                result.add(item)
            }
        }
        return result
    }

    fun getCachedCoverThumbnail(guid: Long): Bitmap? {
        if (guid == 0L) return null
        return coverCache.get(guid)
    }

    fun loadCoverThumbnail(item: QueueTrackItem, targetPx: Int): Bitmap? {
        if (item.guid != 0L) {
            coverCache.get(item.guid)?.let { if (!it.isRecycled) return it }
            if (noCoverCache.get(item.guid) == true) return null
        }
        val side = targetPx.coerceIn(64, 240)
        var bmp: Bitmap? = null

        val fPath = item.filePath
        if (!fPath.isNullOrBlank() && File(fPath).isFile) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(fPath)
                val embedded = retriever.embeddedPicture
                if (embedded != null && embedded.isNotEmpty()) {
                    bmp = decodeSampledBytes(embedded, side)
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { retriever.release() }
            }
        }

        if (bmp == null) {
            val cPath = item.coverPath
            if (!cPath.isNullOrBlank() && File(cPath).isFile) {
                bmp = decodeSampledFile(cPath, side)
            }
        }

        if (item.guid != 0L) {
            if (bmp != null) {
                coverCache.put(item.guid, bmp)
            } else {
                noCoverCache.put(item.guid, true)
            }
        }
        return bmp
    }

    private fun decodeSampledBytes(bytes: ByteArray, reqSide: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        opts.inSampleSize = computeInSampleSize(opts.outWidth, opts.outHeight, reqSide)
        opts.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun decodeSampledFile(path: String, reqSide: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        opts.inSampleSize = computeInSampleSize(opts.outWidth, opts.outHeight, reqSide)
        opts.inJustDecodeBounds = false
        return BitmapFactory.decodeFile(path, opts)
    }

    private fun computeInSampleSize(w: Int, h: Int, req: Int): Int {
        var sample = 1
        while ((w / (sample * 2)) >= req && (h / (sample * 2)) >= req) {
            sample *= 2
        }
        return sample
    }
}
