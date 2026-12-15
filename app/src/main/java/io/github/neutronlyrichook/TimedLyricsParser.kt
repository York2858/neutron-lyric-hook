package io.github.neutronlyrichook

import android.util.Base64
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import kotlin.math.max

internal object TimedLyricsParser {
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
    private val VISIBLE_ROLE_PREFIX_REGEX = Regex("""^([^\s:：]{1,15})\s*[:：]""")
    private val KRC_YRC_LINE_REGEX = Regex("""^\[(\d+),(\d+)](.*)$""")
    private val KRC_WORD_REGEX = Regex("""<(\d+),(\d+),\d+>""")
    private val YRC_WORD_REGEX = Regex("""\((\d+),(\d+),\d+\)""")
    private val QRC_WORD_REGEX = Regex("""(.*?)\((\d+),(\d+)\)""")
    private val LYRICIFY_ATTR_REGEX = Regex("""^\[(\d+)]""")
    private val PLACEHOLDER_SLASH_REGEX = Regex("""^[／/\s]+$""")
    private val CJK_CHAR_REGEX = Regex("[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\u1100-\u11ff\u3130-\u318f\uac00-\ud7af]")
    private val JAPANESE_KANA_REGEX = Regex("[\u3040-\u30ff]")
    private val LATIN_CHAR_REGEX = Regex("[A-Za-z]")
    private val GROUP_ROLE_NAMES = setOf("合", "合唱", "both", "all", "together", "v1000")
    private val BG_ROLE_NAMES = setOf("bg", "和声", "和音", "伴唱", "chorus", "harmony", "backing", "bvo")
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
        val pronunciation: String? = null,
        val pronunciationWords: List<LyricWordSpan> = emptyList()
    )

    fun parseLyricText(rawText: String, source: String): ParsedLyrics {
        if (rawText.isBlank()) return ParsedLyrics.EMPTY
        val cleanRaw = rawText.removePrefix("\uFEFF")
        val trimmed = cleanRaw.trimStart()
        if (trimmed.startsWith("<") &&
            (trimmed.contains("<tt", ignoreCase = true) ||
                (trimmed.contains("<p", ignoreCase = true) && trimmed.contains("begin=", ignoreCase = true)))
        ) {
            val ttmlParsed = TtmlLyricsParser.parseTtml(cleanRaw, if (source == "内嵌歌词" || source == "DB 歌词") "$source · TTML" else "TTML")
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
            multiWordEntries.isNotEmpty() ->
                multiWordEntries.firstOrNull { CJK_CHAR_REGEX.containsMatchIn(it.text) } ?: multiWordEntries.first()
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

        val pronWords = primary.pronunciationWords.ifEmpty {
            pronEntry?.words?.takeIf {
                it.size > 1 || (it.size == 1 && it[0].endMs > it[0].beginMs)
            }.orEmpty()
        }
        out.add(
            LyricLine(
                timeMs = primary.timeMs,
                text = primary.text,
                translation = transParts.joinToString("\n").takeIf { it.isNotBlank() } ?: primary.translation,
                endTimeMs = resolvedEnd,
                words = primary.words,
                pronunciation = primary.pronunciation ?: pronEntry?.text?.trim(),
                pronunciationWords = pronWords,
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
        pronunciationWords = pronunciationWords,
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
            val romaRow = romaList.getOrNull(curIdx)
            val romaWords = if (romaRow != null && romaRow.size == words.size && words.size > 1) {
                buildKrcPronunciationWords(words, romaRow)
            } else {
                emptyList()
            }
            val roma = if (romaWords.isNotEmpty()) {
                romaWords.joinToString("") { it.text }.trim().takeIf { it.isNotBlank() }
            } else {
                romaRow?.filter { it.isNotBlank() }?.joinToString(" ")?.takeIf { it.isNotBlank() }
            }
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
                    pronunciationWords = romaWords,
                    hasExplicitWordTiming = words.size > 1,
                    agent = agent
                )
            )
        }
        if (out.isEmpty()) return null
        val sorted = enforceDuetSoloGuard(out.sortedBy { it.timeMs })
        return ParsedLyrics(fillMissingEndTimes(sorted), synced = true, source = if (source == "LRC") "KRC" else source)
    }

    internal fun buildKrcPronunciationWords(
        words: List<LyricWordSpan>,
        romaRow: List<String>
    ): List<LyricWordSpan> {
        if (romaRow.size != words.size || words.size <= 1) return emptyList()
        val rawSpans = ArrayList<LyricWordSpan>(words.size)
        for (idx in words.indices) {
            val token = romaRow[idx].trim()
            if (token.isEmpty()) continue
            val w = words[idx]
            rawSpans.add(LyricWordSpan(w.beginMs, w.endMs, token))
        }
        if (rawSpans.size <= 1) return emptyList()
        return rawSpans.mapIndexed { idx, span ->
            val needSpace = idx < rawSpans.lastIndex &&
                span.text.last().let { it.code < 128 && !it.isWhitespace() }
            if (needSpace) span.copy(text = span.text + " ") else span
        }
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
}
