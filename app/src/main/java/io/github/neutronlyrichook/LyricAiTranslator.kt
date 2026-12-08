package io.github.neutronlyrichook

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.SystemClock
import de.robv.android.xposed.XposedBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern
import java.util.zip.GZIPInputStream

/**
 * AI translation configuration aligned with `lyricon-source` (`AiConfig` + `AiTranslationOptions`).
 */
data class AiTranslationConfig(
    val baseUrl: String = LyricAiTranslator.DEFAULT_OPENAI_BASE_URL,
    val apiKey: String = "",
    val model: String = "",
    val temperature: Float = 0.7f,
    val topP: Float = 1.0f,
    val presencePenalty: Float = 0.3f,
    val frequencyPenalty: Float = 0.3f,
    val targetLanguage: String = "简体中文",
    val stylePrompt: String = LyricAiTranslator.DEFAULT_STYLE_PROMPT,
    val ignoreChinese: Boolean = true,
    val autoTranslate: Boolean = false,
    val googleFallback: Boolean = true,
    val googleBaseUrl: String = LyricAiTranslator.DEFAULT_GOOGLE_URL,
    val bingFallback: Boolean = true,
    val bingBaseUrl: String = LyricAiTranslator.DEFAULT_BING_URL
) {
    val isAiUsable: Boolean
        get() = baseUrl.isNotBlank() && model.isNotBlank() &&
            (apiKey.isNotBlank() || baseUrl.trim().startsWith("http://", ignoreCase = true))

    val hasAnyEngine: Boolean
        get() = isAiUsable || googleFallback || bingFallback
}

class AiTranslationConfigStore(context: Context) {
    private val appCtx = context.applicationContext ?: context
    private val prefs: SharedPreferences =
        appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun load(): AiTranslationConfig = AiTranslationConfig(
        baseUrl = prefs.getString("base_url", LyricAiTranslator.DEFAULT_OPENAI_BASE_URL)
            ?.ifBlank { LyricAiTranslator.DEFAULT_OPENAI_BASE_URL }
            ?: LyricAiTranslator.DEFAULT_OPENAI_BASE_URL,
        apiKey = prefs.getString("api_key", "") ?: "",
        model = prefs.getString("model", "") ?: "",
        temperature = prefs.getFloat("temperature", 0.7f).coerceIn(0f, 2f),
        topP = prefs.getFloat("top_p", 1.0f).coerceIn(0f, 1f),
        presencePenalty = prefs.getFloat("presence_penalty", 0.3f).coerceIn(-2f, 2f),
        frequencyPenalty = prefs.getFloat("frequency_penalty", 0.3f).coerceIn(-2f, 2f),
        targetLanguage = prefs.getString("target_language", "简体中文")?.ifBlank { "简体中文" } ?: "简体中文",
        stylePrompt = prefs.getString("style_prompt", LyricAiTranslator.DEFAULT_STYLE_PROMPT)
            ?.ifBlank { LyricAiTranslator.DEFAULT_STYLE_PROMPT }
            ?: LyricAiTranslator.DEFAULT_STYLE_PROMPT,
        ignoreChinese = prefs.getBoolean("ignore_chinese", true),
        autoTranslate = prefs.getBoolean("auto_translate", false),
        googleFallback = prefs.getBoolean("google_fallback", true),
        googleBaseUrl = prefs.getString("google_url", LyricAiTranslator.DEFAULT_GOOGLE_URL)
            ?.ifBlank { LyricAiTranslator.DEFAULT_GOOGLE_URL }
            ?: LyricAiTranslator.DEFAULT_GOOGLE_URL,
        bingFallback = prefs.getBoolean("bing_fallback", true),
        bingBaseUrl = prefs.getString("bing_url", LyricAiTranslator.DEFAULT_BING_URL)
            ?.ifBlank { LyricAiTranslator.DEFAULT_BING_URL }
            ?: LyricAiTranslator.DEFAULT_BING_URL
    )

    fun save(cfg: AiTranslationConfig) {
        prefs.edit()
            .putString("base_url", cfg.baseUrl.trim())
            .putString("api_key", cfg.apiKey.trim())
            .putString("model", cfg.model.trim())
            .putFloat("temperature", cfg.temperature.coerceIn(0f, 2f))
            .putFloat("top_p", cfg.topP.coerceIn(0f, 1f))
            .putFloat("presence_penalty", cfg.presencePenalty.coerceIn(-2f, 2f))
            .putFloat("frequency_penalty", cfg.frequencyPenalty.coerceIn(-2f, 2f))
            .putString("target_language", cfg.targetLanguage.trim().ifBlank { "简体中文" })
            .putString("style_prompt", cfg.stylePrompt.ifBlank { LyricAiTranslator.DEFAULT_STYLE_PROMPT })
            .putBoolean("ignore_chinese", cfg.ignoreChinese)
            .putBoolean("auto_translate", cfg.autoTranslate)
            .putBoolean("google_fallback", cfg.googleFallback)
            .putString("google_url", cfg.googleBaseUrl.trim().ifBlank { LyricAiTranslator.DEFAULT_GOOGLE_URL })
            .putBoolean("bing_fallback", cfg.bingFallback)
            .putString("bing_url", cfg.bingBaseUrl.trim().ifBlank { LyricAiTranslator.DEFAULT_BING_URL })
            .apply()
    }

    fun resetDefaults(): AiTranslationConfig {
        prefs.edit().clear().apply()
        return AiTranslationConfig()
    }

    companion object {
        private const val PREF_NAME = "neutron_lyric_ai_prefs"
    }
}

data class AiTranslationItem(
    val index: Int,
    val translation: String
)

data class AiTranslateResult(
    val items: List<AiTranslationItem>,
    val engineLabel: String,
    val errorMessage: String? = null,
    val skippedReason: String? = null
)

/**
 * Pure Android SDK port of `lyricon-source`'s AI lyric translation pipeline:
 * - OpenAI-compatible Chat Completions SSE streaming (`stream: true`, `response_format: json_object`)
 * - Lyricon system/user prompt & strict validated JSON parser (+ incremental 300ms streaming parser)
 * - Health-gated 10s fallback racing Google Translate (`gtx`) & Bing Web Translate (`cn.bing.com`)
 * - L1 LRU memory + L2 SQLite persistent cache (`neutron_lyric_ai_cache.db`)
 */
object LyricAiTranslator {
    private const val TAG = "NeutronLyricHook"

    const val DEFAULT_OPENAI_BASE_URL = "https://api.openai.com/v1"
    const val DEFAULT_GOOGLE_URL = "https://translate.googleapis.com/translate_a/single"
    const val DEFAULT_BING_URL = "https://cn.bing.com"
    const val DEFAULT_STYLE_PROMPT =
        "语境迁移：贴合背景、身份和情感。\n" +
            "隐喻转化：替换为本地惯用比喻，舍字面保意境。\n" +
            "曲风适配：民谣克制留白，摇滚直接锋利，说唱押韵顺 flow。\n" +
            "习惯优先：完全用目标语言习惯用语和自然语序，杜绝翻译腔。"

    private const val AI_FIRST_CONTENT_TIMEOUT_MS = 10_000L
    private const val AI_STREAM_DEADLINE_MS = 120_000L
    private const val PARTIAL_EMIT_INTERVAL_MS = 300L
    private const val FALLBACK_MAX_BATCH_CHARS = 1500
    private const val BING_SESSION_TTL_MS = 10 * 60_000L
    private const val MAX_MEMORY_CACHE_SIZE = 500
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"

    private val FENCE_START_JSON = Regex("""^```json\s*\n?""", RegexOption.IGNORE_CASE)
    private val FENCE_START_GENERIC = Regex("""^```\s*\n?""")
    private val FENCE_END = Regex("""\n?```\s*$""")
    private val LANG_TAG_REGEX = Regex("""[a-zA-Z]{2,3}(-[a-zA-Z]{2,4})?""")
    private val BING_IG_REGEX = Regex("""IG:"([^"]+)"""")
    private val BING_IID_REGEX = Regex("""data-iid="(translator\.[^"]+)"""")
    private val BING_HELPER_REGEX =
        Regex("""params_AbusePreventionHelper\s*=\s*\[\s*(\d+)\s*,\s*"([^"]+)"\s*,\s*\d+\s*]""")

    private data class CacheEntry(
        val items: List<AiTranslationItem>,
        val engineLabel: String
    )

    private val memoryCache: MutableMap<String, CacheEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, CacheEntry>(MAX_MEMORY_CACHE_SIZE, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
                return size > MAX_MEMORY_CACHE_SIZE
            }
        }
    )

    private data class BingSession(
        val ig: String,
        val iid: String,
        val key: String,
        val token: String,
        val cookie: String,
        val fetchedAtMs: Long
    )

    private val bingSessions = ConcurrentHashMap<String, BingSession>()
    private val dbLock = Any()

    @Volatile
    private var dbHelper: CacheDbHelper? = null

    private fun getDbHelper(context: Context): CacheDbHelper {
        dbHelper?.let { return it }
        synchronized(dbLock) {
            dbHelper?.let { return it }
            val created = CacheDbHelper(context.applicationContext ?: context)
            dbHelper = created
            return created
        }
    }

    private class CacheDbHelper(context: Context) :
        SQLiteOpenHelper(context, "neutron_lyric_ai_cache.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS ai_cache (
                    cache_key TEXT PRIMARY KEY,
                    content_hash TEXT NOT NULL,
                    translation_json TEXT NOT NULL,
                    engine TEXT NOT NULL,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_ai_content_hash ON ai_cache(content_hash)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS ai_cache")
            onCreate(db)
        }
    }

    // --- Text Policy (Lyricon aligned) ---

    fun isUsableLyricTranslation(original: String?, translation: String?): Boolean {
        if (translation.isNullOrBlank()) return false
        if (original.isNullOrBlank()) return true
        return comparableText(original) != comparableText(translation)
    }

    private fun comparableText(value: String): String {
        val normalized = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val sb = StringBuilder(normalized.length)
        var i = 0
        while (i < normalized.length) {
            val cp = normalized.codePointAt(i)
            if (Character.isLetterOrDigit(cp)) {
                sb.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    fun shouldTranslateLyric(text: String, targetLanguage: String?): Boolean {
        val hasLetter = hasAnyLetter(text)
        if (!hasLetter) return false
        if (!isChineseTarget(targetLanguage)) return true
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (Character.isLetter(cp) && Character.UnicodeScript.of(cp) != Character.UnicodeScript.HAN) {
                return true
            }
            i += Character.charCount(cp)
        }
        return false
    }

    private fun hasAnyLetter(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (Character.isLetter(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun isChineseTarget(targetLanguage: String?): Boolean {
        val raw = targetLanguage?.trim()?.takeIf { it.isNotEmpty() }
            ?: Locale.getDefault().toLanguageTag()
        val lower = raw.lowercase(Locale.ROOT)
        return lower == "zh" ||
            lower.startsWith("zh-") ||
            lower.startsWith("zh_") ||
            lower.contains("chinese") ||
            raw.contains("中文") ||
            raw.contains("汉语") ||
            raw.contains("漢語") ||
            raw.contains("简体") ||
            raw.contains("簡體") ||
            raw.contains("繁体") ||
            raw.contains("繁體")
    }

    fun isFullyChineseSong(lines: List<LyricLine>): Boolean {
        if (lines.isEmpty()) return false
        for (line in lines) {
            val text = line.text
            for (ch in text) {
                if (ch.isWhitespace() || ch.isDigit() || (!ch.isLetterOrDigit() && !ch.isWhitespace())) {
                    continue
                }
                if (!isChineseChar(ch)) return false
            }
        }
        return true
    }

    private fun isChineseChar(ch: Char): Boolean {
        val ub = Character.UnicodeBlock.of(ch)
        return ub == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            ub == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
            ub == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            ub == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B ||
            ub == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
            ub == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS ||
            ub == Character.UnicodeBlock.GENERAL_PUNCTUATION
    }

    // --- Cache Helpers ---

    private fun buildCacheKey(
        config: AiTranslationConfig,
        title: String,
        artist: String,
        lines: List<LyricLine>,
        requestIndices: List<Int>
    ): Pair<String, String> {
        val contentSb = StringBuilder()
        contentSb.append("lang=").append(config.targetLanguage.trim()).append('\n')
        contentSb.append("title=").append(title.trim()).append('\n')
        contentSb.append("artist=").append(artist.trim()).append('\n')
        lines.forEachIndexed { idx, line ->
            contentSb.append(idx).append(':').append(line.text.trim()).append('\n')
        }
        val contentHash = md5Hex(contentSb.toString())

        val keySb = StringBuilder()
        keySb.append("policy=2\n")
        keySb.append("baseUrl=").append(config.baseUrl.trim()).append('\n')
        keySb.append("model=").append(config.model.trim()).append('\n')
        keySb.append("target=").append(config.targetLanguage.trim()).append('\n')
        keySb.append("style=").append(config.stylePrompt).append('\n')
        keySb.append("requested=").append(requestIndices.joinToString(",")).append('\n')
        keySb.append("content=").append(contentHash)
        return md5Hex(keySb.toString()) to contentHash
    }

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(StandardCharsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (v < 16) sb.append('0')
            sb.append(v.toString(16))
        }
        return sb.toString()
    }

    private fun lookupCache(context: Context, cacheKey: String, contentHash: String): CacheEntry? {
        memoryCache[cacheKey]?.let { return it }
        memoryCache["hash:$contentHash"]?.let { return it }
        synchronized(dbLock) {
            return runCatching {
                val db = getDbHelper(context).readableDatabase
                val entry = queryCacheRow(db, "cache_key = ?", arrayOf(cacheKey))
                    ?: queryCacheRow(db, "content_hash = ? ORDER BY updated_at DESC LIMIT 1", arrayOf(contentHash))
                if (entry != null) {
                    memoryCache[cacheKey] = entry
                    memoryCache["hash:$contentHash"] = entry
                }
                entry
            }.getOrNull()
        }
    }

    private fun queryCacheRow(db: SQLiteDatabase, selection: String, args: Array<String>): CacheEntry? {
        db.rawQuery(
            "SELECT translation_json, engine FROM ai_cache WHERE $selection",
            args
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val jsonStr = cursor.getString(0) ?: return null
            val engine = cursor.getString(1) ?: "AI"
            val arr = runCatching { JSONArray(jsonStr) }.getOrNull() ?: return null
            val items = ArrayList<AiTranslationItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val idx = obj.optInt("index", -1)
                val tran = obj.optString("tran", "").trim()
                if (idx >= 0 && tran.isNotEmpty()) {
                    items.add(AiTranslationItem(idx, tran))
                }
            }
            return if (items.isNotEmpty()) CacheEntry(items, engine) else null
        }
    }

    private fun saveCache(
        context: Context,
        cacheKey: String,
        contentHash: String,
        entry: CacheEntry
    ) {
        if (entry.items.isEmpty()) return
        memoryCache[cacheKey] = entry
        memoryCache["hash:$contentHash"] = entry
        val arr = JSONArray()
        for (it in entry.items) {
            arr.put(JSONObject().put("index", it.index).put("tran", it.translation))
        }
        synchronized(dbLock) {
            runCatching {
                val db = getDbHelper(context).writableDatabase
                val values = ContentValues().apply {
                    put("cache_key", cacheKey)
                    put("content_hash", contentHash)
                    put("translation_json", arr.toString())
                    put("engine", entry.engineLabel)
                    put("updated_at", System.currentTimeMillis())
                }
                db.insertWithOnConflict("ai_cache", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }.onFailure {
                XposedBridge.log("$TAG: ai saveCache failed: ${it.message}")
            }
        }
    }

    fun clearCache(context: Context) {
        memoryCache.clear()
        synchronized(dbLock) {
            runCatching {
                getDbHelper(context).writableDatabase.delete("ai_cache", null, null)
            }
        }
    }

    fun getCacheCount(context: Context): Int {
        synchronized(dbLock) {
            return runCatching {
                getDbHelper(context).readableDatabase
                    .rawQuery("SELECT COUNT(*) FROM ai_cache", null).use { c ->
                        if (c.moveToFirst()) c.getInt(0) else 0
                    }
            }.getOrDefault(0)
        }
    }

    fun applyCachedIfAvailable(
        context: Context,
        title: String,
        artist: String,
        lyrics: ParsedLyrics
    ): ParsedLyrics? {
        if (lyrics.lines.isEmpty()) return null
        val config = AiTranslationConfigStore(context).load()
        if (config.ignoreChinese && isFullyChineseSong(lyrics.lines)) return null
        val reqItems = buildRequestItems(lyrics.lines, config.targetLanguage, clearExisting = false)
        if (reqItems.isEmpty()) return null
        val (cacheKey, contentHash) = buildCacheKey(
            config = config,
            title = title,
            artist = artist,
            lines = lyrics.lines,
            requestIndices = reqItems.map { it.first }
        )
        val cached = lookupCache(context, cacheKey, contentHash) ?: return null
        return applyTranslations(
            lyrics = lyrics,
            items = cached.items,
            clearExistingFirst = false,
            markAi = true
        )
    }

    fun applyTranslations(
        lyrics: ParsedLyrics,
        items: List<AiTranslationItem>,
        clearExistingFirst: Boolean = false,
        markAi: Boolean = true
    ): ParsedLyrics {
        if (lyrics.lines.isEmpty() || items.isEmpty()) return lyrics
        val byIndex = items.associateBy { it.index }
        var applied = 0
        val newLines = lyrics.lines.mapIndexed { idx, line ->
            val candidate = byIndex[idx]?.translation?.trim()
            val curExisting = if (clearExistingFirst) null else line.translation
            if (isUsableLyricTranslation(line.text, candidate) &&
                !isUsableLyricTranslation(line.text, curExisting)
            ) {
                applied++
                line.copy(translation = candidate)
            } else if (clearExistingFirst && line.translation != null) {
                line.copy(translation = null)
            } else {
                line
            }
        }
        return if (applied == 0 && !clearExistingFirst) {
            lyrics
        } else {
            lyrics.copy(
                lines = newLines,
                hasAiTranslation = lyrics.hasAiTranslation || (markAi && applied > 0)
            )
        }
    }

    private fun buildRequestItems(
        lines: List<LyricLine>,
        targetLanguage: String,
        clearExisting: Boolean
    ): List<Pair<Int, String>> {
        val out = ArrayList<Pair<Int, String>>(lines.size)
        lines.forEachIndexed { idx, line ->
            val src = line.text.trim()
            val existing = if (clearExisting) null else line.translation
            if (shouldTranslateLyric(src, targetLanguage) && !isUsableLyricTranslation(src, existing)) {
                out.add(idx to src)
            }
        }
        return out
    }

    // --- Main Health-Gated Translation Entrypoint ---

    fun translateLyrics(
        context: Context,
        title: String,
        artist: String,
        lyrics: ParsedLyrics,
        config: AiTranslationConfig,
        forceRefresh: Boolean = false,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onPartial: ((List<AiTranslationItem>) -> Unit)? = null
    ): AiTranslateResult {
        if (lyrics.lines.isEmpty()) {
            return AiTranslateResult(emptyList(), "", skippedReason = "当前歌曲暂无歌词")
        }
        if (!forceRefresh && config.ignoreChinese && isFullyChineseSong(lyrics.lines)) {
            return AiTranslateResult(emptyList(), "", skippedReason = "当前为纯中文歌词，已自动忽略")
        }
        val reqItems = buildRequestItems(lyrics.lines, config.targetLanguage, clearExisting = forceRefresh)
        if (reqItems.isEmpty()) {
            return AiTranslateResult(emptyList(), "", skippedReason = "当前歌词已有可用译文或无需翻译")
        }
        if (!config.hasAnyEngine) {
            return AiTranslateResult(emptyList(), "", errorMessage = "请先配置 AI 接口或启用备用翻译引擎")
        }

        val (cacheKey, contentHash) = buildCacheKey(
            config = config,
            title = title,
            artist = artist,
            lines = lyrics.lines,
            requestIndices = reqItems.map { it.first }
        )

        if (!forceRefresh) {
            lookupCache(context, cacheKey, contentHash)?.let { cached ->
                onPartial?.invoke(cached.items)
                return AiTranslateResult(cached.items, "${cached.engineLabel} (缓存)")
            }
        }

        val sources = reqItems.toMap()

        if (!config.isAiUsable) {
            val fb = runFallbacksInParallel(reqItems, config, cancelFlag)
            return if (fb.first.isNotEmpty()) {
                val entry = CacheEntry(fb.first, fb.second)
                saveCache(context, cacheKey, contentHash, entry)
                onPartial?.invoke(fb.first)
                AiTranslateResult(fb.first, fb.second)
            } else {
                AiTranslateResult(emptyList(), "", errorMessage = fb.third ?: "备用翻译引擎失败")
            }
        }

        // Health-gated execution: launch AI SSE stream, wait 10s for first delta.content.
        val healthLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
        val aiItemsRef = AtomicReference<List<AiTranslationItem>?>(null)
        val aiErrRef = AtomicReference<String?>(null)
        val activeHandleRef = AtomicReference<Closeable?>(null)

        val aiThread = Thread {
            try {
                val items = requestOpenAiWithRetry(
                    title = title,
                    artist = artist,
                    reqItems = reqItems,
                    sources = sources,
                    config = config,
                    cancelFlag = cancelFlag,
                    activeHandleRef = activeHandleRef,
                    onHealthy = { healthLatch.countDown() },
                    onPartial = onPartial
                )
                aiItemsRef.set(items)
            } catch (t: Throwable) {
                aiErrRef.set(redactSecret(t.message ?: t.javaClass.simpleName, config.apiKey))
            } finally {
                healthLatch.countDown()
                doneLatch.countDown()
            }
        }.apply {
            name = "NeutronAiTranslate"
            isDaemon = true
            start()
        }

        // Wait up to 10s for AI health signal OR early completion
        val deadlineWaitStart = SystemClock.elapsedRealtime()
        while (!cancelFlag.get()) {
            if (healthLatch.await(150, TimeUnit.MILLISECONDS)) break
            if (SystemClock.elapsedRealtime() - deadlineWaitStart >= AI_FIRST_CONTENT_TIMEOUT_MS) break
        }
        if (cancelFlag.get()) {
            runCatching { activeHandleRef.get()?.close() }
            return AiTranslateResult(emptyList(), "", skippedReason = "已取消 AI 翻译")
        }

        val aiEarlyResult = aiItemsRef.get()
        if (aiEarlyResult != null) {
            val entry = CacheEntry(aiEarlyResult, "AI (${config.model})")
            saveCache(context, cacheKey, contentHash, entry)
            return AiTranslateResult(aiEarlyResult, entry.engineLabel)
        }

        // If AI is not yet done: check if AI became healthy without failing; if not healthy or already failed, start fallbacks!
        var fallbackWinner: Triple<List<AiTranslationItem>, String, String?>? = null
        val fallbackLatch = CountDownLatch(1)
        val fallbackStarted = (aiErrRef.get() != null || healthLatch.count > 0) &&
            (config.googleFallback || config.bingFallback)
        if (fallbackStarted) {
            Thread {
                val fb = runFallbacksInParallel(reqItems, config, cancelFlag)
                if (fb.first.isNotEmpty() && !cancelFlag.get() && aiItemsRef.get() == null) {
                    fallbackWinner = fb
                    onPartial?.invoke(fb.first)
                } else if (fb.first.isEmpty()) {
                    fallbackWinner = fb
                }
                fallbackLatch.countDown()
            }.apply {
                name = "NeutronFallbackTranslate"
                isDaemon = true
                start()
            }
        } else {
            fallbackLatch.countDown()
        }

        // Wait for AI stream up to remaining 120s deadline
        while (!cancelFlag.get()) {
            if (doneLatch.await(200, TimeUnit.MILLISECONDS)) break
            if (SystemClock.elapsedRealtime() - deadlineWaitStart >= AI_STREAM_DEADLINE_MS) {
                runCatching { activeHandleRef.get()?.close() }
                aiErrRef.compareAndSet(null, "AI 响应超时 (120s)")
                break
            }
        }
        if (cancelFlag.get()) {
            runCatching { activeHandleRef.get()?.close() }
            return AiTranslateResult(emptyList(), "", skippedReason = "已取消 AI 翻译")
        }

        val finalAi = aiItemsRef.get()
        if (!finalAi.isNullOrEmpty()) {
            val entry = CacheEntry(finalAi, "AI (${config.model})")
            saveCache(context, cacheKey, contentHash, entry)
            return AiTranslateResult(finalAi, entry.engineLabel)
        }

        // AI failed/timed out -> ensure fallback ran (even if AI had emitted health token earlier then failed!)
        if (!fallbackStarted && (config.googleFallback || config.bingFallback)) {
            val fb = runFallbacksInParallel(reqItems, config, cancelFlag)
            if (fb.first.isNotEmpty()) {
                val entry = CacheEntry(fb.first, fb.second)
                saveCache(context, cacheKey, contentHash, entry)
                onPartial?.invoke(fb.first)
                return AiTranslateResult(fb.first, fb.second, errorMessage = aiErrRef.get())
            }
            return AiTranslateResult(
                emptyList(),
                "",
                errorMessage = aiErrRef.get() ?: fb.third ?: "翻译失败"
            )
        }

        fallbackLatch.await(30, TimeUnit.SECONDS)
        val fb = fallbackWinner
        if (fb != null && fb.first.isNotEmpty()) {
            val entry = CacheEntry(fb.first, fb.second)
            saveCache(context, cacheKey, contentHash, entry)
            return AiTranslateResult(fb.first, fb.second, errorMessage = aiErrRef.get())
        }
        runCatching { aiThread.interrupt() }
        return AiTranslateResult(
            emptyList(),
            "",
            errorMessage = aiErrRef.get() ?: fb?.third ?: "AI 翻译失败"
        )
    }

    // --- OpenAI Chat Completions (SSE + JSON) ---

    private fun buildSystemPrompt(
        title: String,
        artist: String,
        config: AiTranslationConfig
    ): String {
        val target = config.targetLanguage.trim().ifBlank {
            Locale.getDefault().displayLanguage.ifBlank { "简体中文" }
        }.replace('\n', ' ').replace('\r', ' ')
        val cleanTitle = title.ifBlank { "Unknown Track" }.replace('\n', ' ').replace('\r', ' ')
        val cleanArtist = artist.ifBlank { "Unknown Artist" }.replace('\n', ' ').replace('\r', ' ')
        val style = config.stylePrompt.ifBlank { DEFAULT_STYLE_PROMPT }
        return """你是歌词翻译引擎api。

# 元数据
目标语言："$target"
歌曲："$cleanTitle"
歌手名："$cleanArtist"

# 规则
1. 请求已排除可确定无需翻译的行。剩余纯目标语言行、纯数字/标点/空白、无意义衬词(如 la la la)，只把 index 放入 skipped 数组，不要复制原文作为译文。
2. 非目标语言或语言归属不明的行必须翻译，放入 translated 数组；中外文混合行保留中文并翻译外文部分。
3. 使用原 index，升序，不重复。每个输入 index 必须且只能出现在 translated 或 skipped 之一，不新增或遗漏。
4. 译文自然流畅，不加括号注释，严格保持 index 对应。禁止原样返回原文或只修改大小写、空白、标点冒充译文。

# 示例（目标语言为简体中文时）
输入JSON："{"lyrics":[{"index":0,"src":"Hello"},{"index":1,"src":"你好"}]}"
输出JSON："{"translated":[{"index":0,"tran":"你好"}],"skipped":[1]}"

# 风格要求（仅用于译文措辞，不得破坏上述协议）
```
$style
```"""
    }

    private fun buildUserPrompt(reqItems: List<Pair<Int, String>>): String {
        val arr = JSONArray()
        for ((idx, src) in reqItems) {
            arr.put(JSONObject().put("index", idx).put("src", src))
        }
        return JSONObject().put("lyrics", arr).toString()
    }

    private fun requestOpenAiWithRetry(
        title: String,
        artist: String,
        reqItems: List<Pair<Int, String>>,
        sources: Map<Int, String>,
        config: AiTranslationConfig,
        cancelFlag: AtomicBoolean,
        activeHandleRef: AtomicReference<Closeable?>,
        onHealthy: () -> Unit,
        onPartial: ((List<AiTranslationItem>) -> Unit)?
    ): List<AiTranslationItem> {
        return try {
            requestOpenAiOnce(
                title, artist, reqItems, sources, config, useJsonResponseFormat = true,
                cancelFlag = cancelFlag, activeHandleRef = activeHandleRef,
                onHealthy = onHealthy, onPartial = onPartial
            )
        } catch (e: HttpStatusException) {
            val lower = e.body.lowercase(Locale.ROOT)
            if (e.code == 400 && (lower.contains("response_format") || lower.contains("json_object"))) {
                requestOpenAiOnce(
                    title, artist, reqItems, sources, config, useJsonResponseFormat = false,
                    cancelFlag = cancelFlag, activeHandleRef = activeHandleRef,
                    onHealthy = onHealthy, onPartial = onPartial
                )
            } else {
                throw e
            }
        }
    }

    private class HttpStatusException(val code: Int, val body: String, message: String) : RuntimeException(message)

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

    private fun requestOpenAiOnce(
        title: String,
        artist: String,
        reqItems: List<Pair<Int, String>>,
        sources: Map<Int, String>,
        config: AiTranslationConfig,
        useJsonResponseFormat: Boolean,
        cancelFlag: AtomicBoolean,
        activeHandleRef: AtomicReference<Closeable?>,
        onHealthy: () -> Unit,
        onPartial: ((List<AiTranslationItem>) -> Unit)?
    ): List<AiTranslationItem> {
        val normalizedBase = normalizeEndpointUrl(config.baseUrl).trimEnd('/')
        if (normalizedBase.isEmpty()) throw IllegalArgumentException("Base URL 不能为空")
        val endpoint = if (normalizedBase.endsWith("/chat/completions", ignoreCase = true)) {
            normalizedBase
        } else {
            "$normalizedBase/chat/completions"
        }
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", buildSystemPrompt(title, artist, config)))
            .put(JSONObject().put("role", "user").put("content", buildUserPrompt(reqItems)))

        val bodyObj = JSONObject()
            .put("model", config.model.trim())
            .put("messages", messages)
            .put("temperature", config.temperature.toDouble())
            .put("top_p", config.topP.toDouble())
            .put("presence_penalty", config.presencePenalty.toDouble())
            .put("frequency_penalty", config.frequencyPenalty.toDouble())
            .put("stream", true)
        if (useJsonResponseFormat) {
            bodyObj.put("response_format", JSONObject().put("type", "json_object"))
        }

        val reqHeaders = LinkedHashMap<String, String>().apply {
            val key = config.apiKey.trim()
            if (key.isNotEmpty()) {
                put("Authorization", "Bearer $key")
            }
            put("Content-Type", "application/json; charset=UTF-8")
            put("Accept", "text/event-stream, application/json")
        }
        val payloadBytes = bodyObj.toString().toByteArray(StandardCharsets.UTF_8)

        openHttpExchange(
            urlStr = endpoint,
            method = "POST",
            headers = reqHeaders,
            bodyBytes = payloadBytes,
            connectTimeoutMs = 15_000,
            readTimeoutMs = 60_000,
            followRedirects = true,
            activeHandleRef = activeHandleRef
        ).use { resp ->
            val code = resp.code
            val stream = resp.bodyStream
            if (code !in 200..299) {
                val errBody = stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                throw HttpStatusException(
                    code,
                    errBody,
                    classifyHttpError(code, errBody)
                )
            }
            val contentType = resp.contentType.lowercase(Locale.ROOT)
            if (contentType.contains("application/json") && !contentType.contains("text/event-stream")) {
                val raw = stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                val root = JSONObject(raw)
                val msg = root.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content", "").orEmpty()
                if (msg.isBlank()) throw IllegalStateException("AI 返回空内容")
                onHealthy()
                return parseValidatedAiResponse(msg, sources)
            }

            // SSE stream parsing
            val fullText = StringBuilder()
            val parser = StreamingTranslationParser(sources)
            var healthyCalled = false
            var lastEmitMs = 0L

            BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                var line: String?
                while (!cancelFlag.get()) {
                    line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    if (!trimmed.startsWith("data:")) continue
                    val payload = trimmed.substring(5).trim()
                    if (payload == "[DONE]") break

                    val chunk = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                    val delta = chunk.optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("delta") ?: continue
                    // Note: ignore `reasoning_content` / `reasoning` as health signal, keep only `content` verbatim!
                    val content = if (delta.has("content") && !delta.isNull("content")) {
                        delta.optString("content", "")
                    } else {
                        ""
                    }
                    if (content.isNotEmpty()) {
                        if (!healthyCalled) {
                            healthyCalled = true
                            onHealthy()
                        }
                        fullText.append(content)
                        val added = parser.append(content)
                        if (added && onPartial != null) {
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastEmitMs >= PARTIAL_EMIT_INTERVAL_MS) {
                                lastEmitMs = now
                                val partial = parser.snapshot()
                                if (partial.isNotEmpty()) {
                                    onPartial(partial)
                                }
                            }
                        }
                    }
                }
            }
            val finalStr = fullText.toString().trim()
            if (finalStr.isEmpty()) {
                throw IllegalStateException("AI 返回空内容")
            }
            return parseValidatedAiResponse(finalStr, sources)
        }
    }

    private fun classifyHttpError(code: Int, body: String): String {
        val lower = body.lowercase(Locale.ROOT)
        return when {
            code == 401 -> "AI 接口鉴权失败 (401)：请检查 API Key"
            code == 402 || (code == 429 && Regex("""quota|balance|credit|billing""").containsMatchIn(lower)) ->
                "AI 账户额度不足 ($code)"
            code == 403 -> "AI 接口访问被拒绝 (403)"
            code == 404 -> "AI 接口路径无效 (404)：请检查 Base URL"
            code == 429 -> "AI 请求频率受限 (429)"
            code in 500..599 -> "AI 服务端异常 ($code)"
            else -> "AI 请求失败 (HTTP $code)"
        }
    }

    /**
     * Port of Lyricon's incremental `StreamingTranslationParser`: extracts completed `{"index":...,"tran":"..."}` objects during SSE streaming.
     */
    private class StreamingTranslationParser(private val sources: Map<Int, String>) {
        private val buffer = StringBuilder()
        private var scanPos = 0
        private var inString = false
        private var escaped = false
        private val braceStack = ArrayDeque<Int>()
        private val items = LinkedHashMap<Int, AiTranslationItem>()

        fun append(delta: String): Boolean {
            if (delta.isEmpty()) return false
            buffer.append(delta)
            var added = false
            while (scanPos < buffer.length) {
                val ch = buffer[scanPos]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '{' -> braceStack.addLast(scanPos)
                        '}' -> {
                            val start = braceStack.removeLastOrNull()
                            if (start != null) {
                                val objText = buffer.substring(start, scanPos + 1)
                                if (tryParseObject(objText)) {
                                    added = true
                                }
                            }
                        }
                    }
                }
                scanPos++
            }
            return added
        }

        private fun tryParseObject(text: String): Boolean {
            if (!text.contains("\"tran\"")) return false
            val obj = runCatching { JSONObject(text) }.getOrNull() ?: return false
            if (!obj.has("index") || !obj.has("tran")) return false
            val idx = obj.optInt("index", -1)
            val src = sources[idx] ?: return false
            val tran = obj.optString("tran", "").trim()
            if (tran.isEmpty() || !isUsableLyricTranslation(src, tran) || items.containsKey(idx)) {
                return false
            }
            items[idx] = AiTranslationItem(idx, tran)
            return true
        }

        fun snapshot(): List<AiTranslationItem> = items.values.sortedBy { it.index }
    }

    internal fun parseValidatedAiResponse(
        rawContent: String,
        sources: Map<Int, String>
    ): List<AiTranslationItem> {
        val jsonObj = runCatching { JSONObject(rawContent.trim()) }.getOrNull() ?: run {
            val cleaned = rawContent.trim()
                .replace(FENCE_START_JSON, "")
                .replace(FENCE_START_GENERIC, "")
                .replace(FENCE_END, "")
                .trim()
            runCatching { JSONObject(cleaned) }.getOrNull()
                ?: throw IllegalStateException("AI 返回格式错误，无法解析 JSON")
        }

        val translatedArr = jsonObj.optJSONArray("translated")
            ?: throw IllegalStateException("AI 响应缺少 translated 字段")
        val skippedSet = HashSet<Int>()
        jsonObj.optJSONArray("skipped")?.let { arr ->
            for (i in 0 until arr.length()) {
                val idx = arr.optInt(i, -1)
                if (idx in sources) skippedSet.add(idx)
            }
        }

        val itemsMap = LinkedHashMap<Int, AiTranslationItem>()
        for (i in 0 until translatedArr.length()) {
            val obj = translatedArr.optJSONObject(i) ?: continue
            val idx = obj.optInt("index", -1)
            if (idx !in sources || itemsMap.containsKey(idx)) continue
            val tran = obj.optString("tran", "").trim()
            if (tran.isEmpty()) continue
            if (idx in skippedSet) {
                throw IllegalStateException("AI 响应存在冲突 index=$idx")
            }
            val src = sources.getValue(idx)
            if (!isUsableLyricTranslation(src, tran)) {
                throw IllegalStateException("AI 直接返回了未翻译原文")
            }
            itemsMap[idx] = AiTranslationItem(idx, tran)
        }

        val missing = sources.keys - itemsMap.keys - skippedSet
        if (missing.isNotEmpty() && itemsMap.isEmpty()) {
            throw IllegalStateException("AI 响应结果不完整")
        }
        return itemsMap.values.sortedBy { it.index }
    }

    // --- Fetch Available Models (Lyricon AiConfigEditPage parity) ---

    fun fetchAvailableModels(baseUrl: String, apiKey: String): Result<List<String>> {
        return runCatching {
            val key = apiKey.trim()
            val urls = buildModelListUrls(baseUrl)
            if (urls.isEmpty()) throw IllegalArgumentException("Base URL 不能为空")
            val reqHeaders = LinkedHashMap<String, String>().apply {
                if (key.isNotEmpty()) put("Authorization", "Bearer $key")
                put("Accept", "application/json")
            }
            var lastErr: Throwable? = null
            for (u in urls) {
                try {
                    openHttpExchange(
                        urlStr = u,
                        method = "GET",
                        headers = reqHeaders,
                        connectTimeoutMs = 15_000,
                        readTimeoutMs = 30_000
                    ).use { resp ->
                        val code = resp.code
                        if (code == 404) {
                            lastErr = IllegalStateException("404: $u")
                            return@use
                        }
                        if (code !in 200..299) {
                            val errBody = resp.bodyStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                            throw IllegalStateException(classifyHttpError(code, errBody))
                        }
                        val body = resp.bodyStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                        return@runCatching parseModelsResponse(body)
                    }
                } catch (t: Throwable) {
                    lastErr = t
                }
            }
            throw lastErr ?: IllegalStateException("拉取模型列表失败")
        }
    }

    private fun buildModelListUrls(baseUrl: String): List<String> {
        val trimmed = normalizeEndpointUrl(baseUrl).trimEnd('/')
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.endsWith("/models", ignoreCase = true)) return listOf(trimmed)
        val root = trimmed
            .replace(Regex("""/(?:chat/completions|completions|responses|messages)$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex(""":(?:generateContent|streamGenerateContent)$""", RegexOption.IGNORE_CASE), "")
            .trimEnd('/')
            .removeSuffix("/models")
        return buildList {
            add("$root/models")
            if (!root.endsWith("/v1", ignoreCase = true)) {
                add("$root/v1/models")
            }
        }
    }

    private fun parseModelsResponse(body: String): List<String> {
        val trimmed = body.trim()
        val arr = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            else -> {
                val obj = JSONObject(trimmed)
                obj.optJSONArray("data") ?: obj.optJSONArray("models")
                    ?: throw IllegalStateException("未找到模型列表字段")
            }
        }
        val models = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val entry = arr.opt(i)
            val id = when (entry) {
                is String -> entry
                is JSONObject -> {
                    entry.optString("id", "").ifBlank {
                        entry.optString("name", "").removePrefix("models/")
                    }
                }
                else -> ""
            }.trim()
            if (id.isNotEmpty()) models.add(id)
        }
        return models.sorted()
    }

    // --- Google & Bing Fallback Engines (Lyricon parity) ---

    private fun runFallbacksInParallel(
        reqItems: List<Pair<Int, String>>,
        config: AiTranslationConfig,
        cancelFlag: AtomicBoolean
    ): Triple<List<AiTranslationItem>, String, String?> {
        val engines = ArrayList<Pair<String, () -> List<AiTranslationItem>>>(2)
        if (config.bingFallback) {
            engines.add("Bing 翻译" to { translateViaBing(reqItems, config, cancelFlag) })
        }
        if (config.googleFallback) {
            engines.add("Google 翻译" to { translateViaGoogle(reqItems, config, cancelFlag) })
        }
        if (engines.isEmpty()) {
            return Triple(emptyList(), "", "未启用备用翻译引擎")
        }
        val winner = AtomicReference<Pair<List<AiTranslationItem>, String>?>(null)
        val errors = Collections.synchronizedList(ArrayList<String>())
        val doneLatch = CountDownLatch(1)
        val allLatch = CountDownLatch(engines.size)

        for ((label, runner) in engines) {
            Thread {
                try {
                    val items = runner()
                    if (items.isNotEmpty() && winner.compareAndSet(null, items to label)) {
                        doneLatch.countDown()
                    }
                } catch (t: Throwable) {
                    errors.add("$label: ${t.message ?: t.javaClass.simpleName}")
                } finally {
                    allLatch.countDown()
                    if (allLatch.count == 0L) doneLatch.countDown()
                }
            }.apply {
                isDaemon = true
                start()
            }
        }

        doneLatch.await(35, TimeUnit.SECONDS)
        val win = winner.get()
        return if (win != null) {
            Triple(win.first, win.second, null)
        } else {
            Triple(emptyList(), "", errors.firstOrNull() ?: "备用翻译失败")
        }
    }

    private fun normalizeGoogleLanguage(raw: String?): String {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: Locale.getDefault().toLanguageTag()
        val lower = trimmed.lowercase(Locale.ROOT)
        return when {
            lower in setOf("zh-tw", "zh-hant", "zh-hant-tw") ||
                trimmed.contains("繁体") || trimmed.contains("繁體") -> "zh-TW"
            lower.startsWith("zh") || trimmed.contains("中文") || trimmed.contains("汉语") ||
                trimmed.contains("漢語") || lower.contains("chinese") -> "zh-CN"
            trimmed == "英语" || trimmed == "英文" || lower.startsWith("english") -> "en"
            trimmed == "日语" || trimmed == "日文" || lower == "japanese" -> "ja"
            trimmed == "韩语" || trimmed == "韩文" || lower == "korean" -> "ko"
            trimmed == "法语" || lower == "french" -> "fr"
            trimmed == "德语" || lower == "german" -> "de"
            trimmed == "俄语" || lower == "russian" -> "ru"
            trimmed == "西班牙语" || lower == "spanish" -> "es"
            trimmed == "葡萄牙语" || lower == "portuguese" -> "pt"
            LANG_TAG_REGEX.matches(trimmed) -> trimmed
            else -> "zh-CN"
        }
    }

    private fun normalizeBingLanguage(raw: String?): String {
        val g = normalizeGoogleLanguage(raw)
        return when (g.lowercase(Locale.ROOT)) {
            "zh", "zh-cn", "zh-hans" -> "zh-Hans"
            "zh-tw", "zh-hant" -> "zh-Hant"
            else -> g
        }
    }

    private fun translateViaGoogle(
        reqItems: List<Pair<Int, String>>,
        config: AiTranslationConfig,
        cancelFlag: AtomicBoolean
    ): List<AiTranslationItem> {
        val tl = normalizeGoogleLanguage(config.targetLanguage)
        val base = normalizeEndpointUrl(config.googleBaseUrl.ifBlank { DEFAULT_GOOGLE_URL })
            .ifBlank { DEFAULT_GOOGLE_URL }
        val results = ArrayList<AiTranslationItem>(reqItems.size)
        for (batch in chunkItemsByChars(reqItems, FALLBACK_MAX_BATCH_CHARS)) {
            if (cancelFlag.get()) break
            val joined = batch.joinToString("\n") { it.second }
            val rows = googleTranslateText(base, tl, joined)
                .replace("\r\n", "\n")
                .split('\n')
            if (rows.size == batch.size && rows.none { it.isBlank() }) {
                batch.forEachIndexed { idx, (lineIdx, orig) ->
                    val tr = rows[idx].trim()
                    if (isUsableLyricTranslation(orig, tr)) {
                        results.add(AiTranslationItem(lineIdx, tr))
                    }
                }
            } else {
                for ((lineIdx, orig) in batch) {
                    if (cancelFlag.get()) break
                    val tr = googleTranslateText(base, tl, orig).replace('\n', ' ').trim()
                    if (isUsableLyricTranslation(orig, tr)) {
                        results.add(AiTranslationItem(lineIdx, tr))
                    }
                }
            }
        }
        return results
    }

    private fun googleTranslateText(baseUrl: String, tl: String, text: String): String {
        val q = URLEncoder.encode(text, "UTF-8")
        val sep = if (baseUrl.contains("?")) "&" else "?"
        val url = "${baseUrl}${sep}client=gtx&sl=auto&tl=${URLEncoder.encode(tl, "UTF-8")}&dt=t&q=$q"
        openHttpExchange(
            urlStr = url,
            method = "GET",
            headers = mapOf("User-Agent" to "Mozilla/5.0"),
            connectTimeoutMs = 12_000,
            readTimeoutMs = 25_000
        ).use { resp ->
            val code = resp.code
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val body = resp.bodyStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val root = JSONArray(body)
            val segments = root.optJSONArray(0) ?: throw IllegalStateException("Google 格式异常")
            val sb = StringBuilder()
            for (i in 0 until segments.length()) {
                val seg = segments.optJSONArray(i) ?: continue
                val piece = seg.optString(0, "")
                if (piece.isNotEmpty() && piece != "null") sb.append(piece)
            }
            val out = sb.toString()
            if (out.isBlank()) throw IllegalStateException("Google 返回空结果")
            return out
        }
    }

    private fun translateViaBing(
        reqItems: List<Pair<Int, String>>,
        config: AiTranslationConfig,
        cancelFlag: AtomicBoolean
    ): List<AiTranslationItem> {
        val toLang = normalizeBingLanguage(config.targetLanguage)
        val base = normalizeEndpointUrl(config.bingBaseUrl.ifBlank { DEFAULT_BING_URL })
            .trimEnd('/')
            .ifBlank { DEFAULT_BING_URL }
        val results = ArrayList<AiTranslationItem>(reqItems.size)
        for (batch in chunkItemsByChars(reqItems, FALLBACK_MAX_BATCH_CHARS)) {
            if (cancelFlag.get()) break
            val joined = batch.joinToString("\n") { it.second }
            val rows = bingTranslateTextWithRetry(base, toLang, joined)
                .replace("\r\n", "\n")
                .split('\n')
            if (rows.size == batch.size && rows.none { it.isBlank() }) {
                batch.forEachIndexed { idx, (lineIdx, orig) ->
                    val tr = rows[idx].trim()
                    if (isUsableLyricTranslation(orig, tr)) {
                        results.add(AiTranslationItem(lineIdx, tr))
                    }
                }
            } else {
                for ((lineIdx, orig) in batch) {
                    if (cancelFlag.get()) break
                    val tr = bingTranslateTextWithRetry(base, toLang, orig).replace('\n', ' ').trim()
                    if (isUsableLyricTranslation(orig, tr)) {
                        results.add(AiTranslationItem(lineIdx, tr))
                    }
                }
            }
        }
        return results
    }

    private fun getOrFetchBingSession(base: String, forceRefresh: Boolean = false): BingSession {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            bingSessions[base]?.let { cached ->
                if (now - cached.fetchedAtMs < BING_SESSION_TTL_MS) return cached
            }
        }
        openHttpExchange(
            urlStr = "$base/translator",
            method = "GET",
            headers = mapOf("User-Agent" to BROWSER_UA),
            connectTimeoutMs = 10_000,
            readTimeoutMs = 25_000,
            followRedirects = true
        ).use { resp ->
            val code = resp.code
            if (code !in 200..299) throw IllegalStateException("Bing 会话失败 ($code)")
            val html = resp.bodyStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val ig = BING_IG_REGEX.find(html)?.groupValues?.getOrNull(1)
                ?: throw IllegalStateException("Bing 会话缺少 IG")
            val iid = BING_IID_REGEX.find(html)?.groupValues?.getOrNull(1)
                ?: throw IllegalStateException("Bing 会话缺少 IID")
            val helper = BING_HELPER_REGEX.find(html)
                ?: throw IllegalStateException("Bing 会话缺少 Token")
            val cookies = resp.headers("Set-Cookie")
                .mapNotNull { it.substringBefore(';').trim().takeIf { c -> c.isNotEmpty() } }
                .joinToString("; ")
            return BingSession(
                ig = ig,
                iid = iid,
                key = helper.groupValues[1],
                token = helper.groupValues[2],
                cookie = cookies,
                fetchedAtMs = System.currentTimeMillis()
            ).also { bingSessions[base] = it }
        }
    }

    private fun bingTranslateTextWithRetry(base: String, toLang: String, text: String): String {
        var session = getOrFetchBingSession(base, forceRefresh = false)
        repeat(2) { attempt ->
            val postUrl = "$base/ttranslatev3?isVertical=1&IG=${URLEncoder.encode(session.ig, "UTF-8")}" +
                "&IID=${URLEncoder.encode(session.iid, "UTF-8")}"
            val form = "fromLang=auto-detect&to=${URLEncoder.encode(toLang, "UTF-8")}" +
                "&text=${URLEncoder.encode(text, "UTF-8")}" +
                "&token=${URLEncoder.encode(session.token, "UTF-8")}" +
                "&key=${URLEncoder.encode(session.key, "UTF-8")}"
            val reqHeaders = LinkedHashMap<String, String>().apply {
                put("User-Agent", BROWSER_UA)
                put("Referer", "$base/translator")
                if (session.cookie.isNotEmpty()) put("Cookie", session.cookie)
                put("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            }
            openHttpExchange(
                urlStr = postUrl,
                method = "POST",
                headers = reqHeaders,
                bodyBytes = form.toByteArray(StandardCharsets.UTF_8),
                connectTimeoutMs = 10_000,
                readTimeoutMs = 25_000,
                followRedirects = true
            ).use { resp ->
                val code = resp.code
                if ((code == 401 || code == 403) && attempt == 0) {
                    bingSessions.remove(base)
                    session = getOrFetchBingSession(base, forceRefresh = true)
                    return@repeat
                }
                if (code !in 200..299) throw IllegalStateException("Bing HTTP $code")
                val body = resp.bodyStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                val root = JSONArray(body)
                val out = root.optJSONObject(0)
                    ?.optJSONArray("translations")
                    ?.optJSONObject(0)
                    ?.optString("text", "")
                    .orEmpty()
                if (out.isBlank()) throw IllegalStateException("Bing 返回空结果")
                return out
            }
        }
        throw IllegalStateException("Bing 翻译失败")
    }

    private fun chunkItemsByChars(
        items: List<Pair<Int, String>>,
        maxChars: Int
    ): List<List<Pair<Int, String>>> {
        val chunks = ArrayList<List<Pair<Int, String>>>()
        var current = ArrayList<Pair<Int, String>>()
        var charCount = 0
        for (item in items) {
            val itemLen = item.second.length + if (current.isEmpty()) 0 else 1
            if (current.isNotEmpty() && charCount + itemLen > maxChars) {
                chunks.add(current)
                current = ArrayList()
                charCount = 0
            }
            current.add(item)
            charCount += if (current.size == 1) item.second.length else item.second.length + 1
        }
        if (current.isNotEmpty()) chunks.add(current)
        return chunks
    }

    internal fun redactSecret(message: String, secret: String): String {
        var sanitized = message
        val cleanSecret = secret.trim()
        if (cleanSecret.isNotEmpty()) {
            sanitized = sanitized.replace(cleanSecret, "***")
        }
        sanitized = sanitized
            .replace(Regex("""(?i)Bearer\s+\S+"""), "Bearer ***")
            .replace(Regex("""sk-[A-Za-z0-9_-]{8,}"""), "sk-***")
            .replace(Regex("""(?i)(api[_-]?key|authorization|token)=([^&\s]+)"""), "$1=***")
        return if (sanitized.length > 300) sanitized.take(300) + "..." else sanitized
    }
}
