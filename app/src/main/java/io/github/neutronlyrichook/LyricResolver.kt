package io.github.neutronlyrichook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import de.robv.android.xposed.XposedBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlin.math.max

import io.github.neutronlyrichook.TrackCatalog.findDbLyrics
import io.github.neutronlyrichook.TrackCatalog.resolveDbFile

object LyricResolver {
    private val INSTRUMENTAL_PLACEHOLDER_REGEX = Regex(
        """^(?:纯音乐[，,\s]*请欣赏|純音樂[，,\s]*請欣賞|纯音乐|純音樂|instrumental(?:\s*only)?|music\s*only|no\s*lyrics?)$""",
        RegexOption.IGNORE_CASE
    )
    private val NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}]""")
    private val TRACK_PREFIX_REGEX = Regex("""^\s*\d+[._\-\s]+""")
    private val BRACKET_SUFFIX_REGEX = Regex("""\s*[\(\[（【].*?[\)\]）】]\s*""")
    private val LYRIC_EXTS = setOf("ttml", "lrc", "elrc", "yrc", "qrc", "krc", "lys")

    private class CachedDirLyrics(val lastModified: Long, val lyricFiles: List<File>, val subDirs: List<File>)
    private val dirListingCache = object : LinkedHashMap<String, CachedDirLyrics>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedDirLyrics>?): Boolean = size > 128
    }

    private fun listDirCached(dir: File): CachedDirLyrics? {
        val mtime = dir.lastModified()
        val key = dir.absolutePath
        synchronized(dirListingCache) {
            val cached = dirListingCache[key]
            if (cached != null && cached.lastModified == mtime && mtime != 0L) return cached
        }
        val entries = dir.listFiles() ?: return null
        val lyrics = ArrayList<File>(4)
        val subs = ArrayList<File>(4)
        for (f in entries) {
            val name = f.name
            if (name.startsWith(".")) continue
            val dot = name.lastIndexOf('.')
            if (dot > 0 && dot + 1 < name.length) {
                val ext = name.substring(dot + 1).lowercase()
                if (ext in LYRIC_EXTS && f.isFile) {
                    lyrics.add(f)
                    continue
                }
            }
            if (f.isDirectory && !name.equals(".thumbnails", ignoreCase = true)) {
                subs.add(f)
            }
        }
        val entry = CachedDirLyrics(mtime, lyrics, subs)
        synchronized(dirListingCache) { dirListingCache[key] = entry }
        return entry
    }

    private const val TAG = "NeutronLyricHook"
    private val LOCAL_PROVIDER_URIS = listOf(
        Uri.parse("content://io.github.proify.lyricon.localprovider.state"),
        Uri.parse("content://io.github.proify.lyricon.localprovider.XposedService")
    )

    fun resolve(guid: Long, title: String, artist: String): ParsedLyrics =
        resolve(null, guid, title, artist)

    fun resolve(context: Context?, guid: Long, title: String, artist: String): ParsedLyrics {
        val dbAudio = TrackCatalog.findTrackAudioInfoByGuid(context, guid)
        val trackPath = dbAudio?.filePath ?: TrackCatalog.findAudioFilePathByGuid(context, guid)
        val remote = isRemoteTrackPath(trackPath)
        val remoteName = trackPath?.takeIf { remote }?.let(::pan115DisplayName)
        val quality = detectAudioQuality(
            trackPath = trackPath,
            dbFormatUid = dbAudio?.formatUid,
            dbFormat = dbAudio?.format,
            remoteMeta = if (remote) Pan115Runtime.getAudioMeta(guid) else null
        )
        val audioFile = trackPath?.takeUnless { remote }?.let { File(it) }?.takeIf { it.exists() }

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

        val matchingFiles = collectCandidateLyricFiles(context, audioFile, title, artist, remoteName?.substringBeforeLast('.'))
        for ((file, tierBonus) in matchingFiles) {
            val parsed = parseLyricFile(file)
            considerCandidate(parsed, tierBonus)
        }

        // 2. Embedded tags in the audio file & Neutron's sqlite plist_lyrics table
        if (audioFile != null) {
            EmbeddedLyricsReader.readEmbeddedLyrics(audioFile)?.let { embedded ->
                considerCandidate(parseLyricText(embedded, source = "内嵌歌词"), basePriority = 40)
            }
        }
        var hasPan115ExternalLyric = false
        if (remote) {
            Pan115Runtime.getExternalLyrics(guid)?.let { (extLyrics, sourceLabel) ->
                val parsed = parseLyricText(extLyrics, source = sourceLabel)
                if (parsed.lines.isNotEmpty()) {
                    hasPan115ExternalLyric = true
                    considerCandidate(parsed, basePriority = 75)
                }
            }
            Pan115Runtime.getCachedEmbeddedLyrics(guid)?.let { embedded ->
                considerCandidate(parseLyricText(embedded, source = "内嵌歌词"), basePriority = 40)
            }
        }
        findDbLyrics(context, guid)?.let { dbRaw ->
            considerCandidate(parseLyricText(dbRaw, source = "DB 歌词"), basePriority = 30)
        }

        // 3. Fallback (or upgrade to word-by-word/duet if no local word-timed/TTML exists): 本地歌词支持
        val currentBest = bestLocal
        val currentPlaceholder = currentBest != null && isPlaceholderLyrics(currentBest)
        if (!hasPan115ExternalLyric && context != null && (currentBest == null || currentPlaceholder || !currentBest.hasWordTiming || !currentBest.hasDuet)) {
            queryLocalProvider(context, title, artist, if (remote) remoteName else trackPath)?.let { lp ->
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
            qualityLabel = quality.label,
            qualityDetail = quality.detail,
            isLossless = quality.isLossless,
            audioPath = audioFile?.absolutePath
        )
            ?: ParsedLyrics.EMPTY.copy(
                qualityLabel = quality.label,
                qualityDetail = quality.detail,
                isLossless = quality.isLossless,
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

    private fun detectAudioQuality(
        trackPath: String?,
        dbFormatUid: String?,
        dbFormat: String?,
        remoteMeta: Pan115Metadata?
    ): AudioQualityInfo {
        if (trackPath.isNullOrBlank()) return AudioQualityInfo("", "", false)
        val remote = isRemoteTrackPath(trackPath)
        val displayName = if (remote) pan115DisplayName(trackPath) else File(trackPath).name
        val ext = displayName.substringAfterLast('.', "").lowercase()

        val parsedDb = AudioQualityClassifier.parseNeutronFormat(dbFormatUid, dbFormat)
        var codec = parsedDb.codec
        var bits = parsedDb.bits
        var sampleRate = parsedDb.sampleRate

        if (remote && remoteMeta != null) {
            val remoteCodec = AudioQualityClassifier.normalizeCodec(remoteMeta.codec, null)
            if (codec.isBlank() || (codec == "aac" && remoteCodec == "alac")) codec = remoteCodec
            if (bits <= 0 && remoteMeta.bits in 1..64) bits = remoteMeta.bits
            if (sampleRate < 8_000 && remoteMeta.sampleRate >= 8_000) sampleRate = remoteMeta.sampleRate
        }

        if (!remote && (codec.isBlank() || sampleRate < 8_000 || (ext in setOf("m4a", "m4b", "mp4") && codec == "aac" && bits <= 0))) {
            probeLocalAudioHeader(File(trackPath))?.let { probed ->
                val probedCodec = AudioQualityClassifier.normalizeCodec(probed.codec, null)
                if (probedCodec.isNotBlank() && (codec.isBlank() || (codec == "aac" && probedCodec == "alac"))) {
                    codec = probedCodec
                }
                if (bits <= 0 && probed.bits in 1..64) bits = probed.bits
                if (sampleRate < 8_000 && probed.sampleRate >= 8_000) sampleRate = probed.sampleRate
            }
        }

        val finalCodec = AudioQualityClassifier.normalizeCodec(codec, ext)
        return AudioQualityClassifier.classify(finalCodec, bits, sampleRate)
    }

    private fun probeLocalAudioHeader(file: File): Pan115Metadata? {
        if (!file.isFile || !file.canRead()) return null
        return runCatching {
            val size = file.length()
            if (size <= 0L) return@runCatching null
            val chunkSize = 64 * 1024
            java.io.RandomAccessFile(file, "r").use { raf ->
                val headLen = minOf(size, chunkSize.toLong()).toInt()
                val head = ByteArray(headLen)
                raf.readFully(head)
                val tail = if (size > headLen) {
                    val tailLen = minOf(size - headLen, chunkSize.toLong()).toInt()
                    val buf = ByteArray(tailLen)
                    raf.seek(size - tailLen)
                    raf.readFully(buf)
                    buf
                } else null
                Pan115MetadataParser.parse(head, file.name, size, tail).tags
            }
        }.getOrNull()
    }

    private fun collectFallbackDirs(context: Context?, excludePath: String?): List<Pair<File, Int>> {
        val seen = LinkedHashMap<String, Pair<File, Int>>()
        fun addDir(path: String?, priority: Int) {
            if (path.isNullOrBlank()) return
            val f = File(path)
            if (!f.isDirectory || f.name.equals(".thumbnails", ignoreCase = true)) return
            val key = f.absolutePath
            if (key == excludePath) return
            val prev = seen[key]
            if (prev == null || priority > prev.second) {
                seen[key] = f to priority
            }
        }

        // Top-level configured music roots only (never every album directory in plist_directory,
        // which would trigger thousands of FUSE readdir/stat calls on 10k+ song libraries).
        resolveDbFile(context)?.let { dbFile ->
            runCatching {
                LibrarySnapshot.open(dbFile).use { db ->
                    db.rawQuery("SELECT path FROM plist_directory_top_level", null).use { c ->
                        while (c.moveToNext()) addDir(c.getString(0)?.takeIf { it.startsWith('/') }, 65)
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
        artist: String,
        remoteBaseName: String? = null
    ): List<Pair<File, Int>> {
        val baseName = remoteBaseName ?: audioFile?.nameWithoutExtension.orEmpty()
        val normBase = comparable(baseName)
        val normTitle = comparable(title)
        val normArtist = comparable(artist)
        val cleanedTitle = title.replace(TRACK_PREFIX_REGEX, "").trim()
        val normCleanTitle = comparable(cleanedTitle)
        val shortTitle = cleanedTitle.replace(BRACKET_SUFFIX_REGEX, " ").trim()
        val normShortTitle = comparable(shortTitle)

        val seenPaths = HashSet<String>()
        val results = ArrayList<Pair<File, Int>>()

        fun matchScore(file: File, dirPriority: Int): Int? {
            val ext = file.extension.lowercase()
            if (ext !in LYRIC_EXTS) return null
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

        fun scanDir(dir: File, dirPriority: Int, depth: Int, maxDepth: Int) {
            val listing = listDirCached(dir) ?: return
            for (f in listing.lyricFiles) {
                val s = matchScore(f, dirPriority)
                if (s != null && seenPaths.add(f.absolutePath)) {
                    results.add(f to s)
                }
            }
            if (depth < maxDepth) {
                // Cap subdirectory traversal so huge flat album roots never trigger hundreds of FUSE calls.
                val subLimit = if (dirPriority >= 80) 8 else 24
                var scanned = 0
                for (sub in listing.subDirs) {
                    if (++scanned > subLimit) break
                    scanDir(sub, dirPriority - 5, depth + 1, maxDepth)
                }
            }
        }

        // Highest priority: same folder as audio file (always checked first).
        val sameFolder = audioFile?.parentFile?.takeIf { it.isDirectory }
        if (sameFolder != null) {
            scanDir(sameFolder, 80, 0, maxDepth = 1)
            // Fast exit when same-folder already contains an exact TTML / word-timed match.
            if (results.any { it.second >= 145 }) {
                return results
            }
        }

        val sameFolderKey = sameFolder?.absolutePath
        for ((dir, priority) in collectFallbackDirs(context, sameFolderKey)) {
            scanDir(dir, priority, 0, maxDepth = if (priority <= 50) 1 else 0)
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
                val explicitRomaWords = parseWordsArr(
                    item.optJSONArray("romaWords")
                        ?: item.optJSONArray("pronunciationWords")
                        ?: item.optJSONArray("transliterationWords"),
                    begin,
                    end
                )
                val secondaryIsReading = !roma.isNullOrBlank() && secondaryText == roma
                val bgText = if (secondaryIsReading) null else secondaryText
                val bgWords = if (secondaryIsReading) emptyList() else secondaryWords
                val pronWords = explicitRomaWords.ifEmpty {
                    if (secondaryIsReading) secondaryWords else emptyList()
                }.takeIf { it.size > 1 || (it.size == 1 && it[0].endMs > it[0].beginMs) }.orEmpty()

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
                            pronunciationWords = pronWords,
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

    fun parseTtml(rawXml: String, source: String = "TTML"): ParsedLyrics =
        TtmlLyricsParser.parseTtml(rawXml, source)

    fun parseLyricText(rawText: String, source: String): ParsedLyrics =
        TimedLyricsParser.parseLyricText(rawText, source)
}
