package io.github.neutronlyrichook

import de.robv.android.xposed.XposedBridge
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.max

internal object TtmlLyricsParser {
    private const val TAG = "NeutronLyricHook"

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
            val transliterationMap = parseTtmlTransliterationMap(document)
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
                val inlineRoman = extractInlineRoleTimed(p, "x-roman", pStart, pEndCand)
                var romanization = inlineRoman?.first
                var romanWords: List<LyricWordSpan> = inlineRoman?.second.orEmpty()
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
                    transliterationMap[pKey]?.let { entry ->
                        romanization = entry.text
                        romanWords = entry.words
                    }
                } else if (romanWords.isEmpty() && !pKey.isNullOrBlank()) {
                    transliterationMap[pKey]?.takeIf { it.words.isNotEmpty() }?.let { entry ->
                        romanWords = entry.words
                        if (entry.text.isNotBlank()) romanization = entry.text
                    }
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
                        pronunciationWords = romanWords,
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
            if (hasTtmlRole(node, "x-bg")) return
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

    private data class TtmlTransliteration(val text: String, val words: List<LyricWordSpan>)

    private fun parseTtmlTransliterationMap(doc: org.w3c.dom.Document): Map<String, TtmlTransliteration> {
        val root = doc.documentElement ?: return emptyMap()
        val groups = ArrayList<Element>()
        collectElements(root, "transliterations", groups)
        if (groups.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, TtmlTransliteration>()
        val texts = ArrayList<Element>()
        for (g in groups) {
            texts.clear()
            collectElements(g, "text", texts)
            for (t in texts) {
                val key = attr(t, "for") ?: continue
                val cloned = t.cloneNode(true) as? Element ?: continue
                stripRoleSpans(cloned, "x-bg")
                stripRoleSpans(cloned, "x-translation")
                val words = if (hasExplicitTimedSpans(cloned)) {
                    val start = findFirstTimedSpanBegin(cloned) ?: 0L
                    extractTtmlWords(cloned, start, null)
                } else {
                    emptyList()
                }
                val value = if (words.isNotEmpty()) {
                    words.joinToString("") { it.text }.trim()
                } else {
                    (attr(t, "text") ?: extractPlainText(cloned)).trim()
                }
                if (value.isNotEmpty()) {
                    val prev = map[key]
                    if (prev == null || (prev.words.isEmpty() && words.isNotEmpty())) {
                        map[key] = TtmlTransliteration(value, words)
                    }
                }
            }
        }
        return map
    }

    private fun stripRoleSpans(root: Element, role: String) {
        val spans = ArrayList<Element>()
        collectElements(root, "span", spans)
        for (sp in spans) {
            if (sp !== root && hasTtmlRole(sp, role)) {
                sp.parentNode?.removeChild(sp)
            }
        }
    }

    private fun hasExplicitTimedSpans(el: Element): Boolean {
        val spans = ArrayList<Element>()
        collectElements(el, "span", spans)
        var timedCount = 0
        for (sp in spans) {
            if (sp === el || hasTtmlRole(sp, "x-bg") || hasTtmlRole(sp, "x-translation")) continue
            if (parseTtmlTimestamp(attr(sp, "begin")) != null) {
                timedCount++
                if (timedCount >= 2) return true
                if (parseTtmlTimestamp(attr(sp, "end")) != null || parseTtmlTimestamp(attr(sp, "dur")) != null) {
                    return true
                }
            }
        }
        return false
    }

    private fun extractInlineRoleTimed(
        p: Element,
        role: String,
        lineStart: Long,
        lineEnd: Long?
    ): Pair<String, List<LyricWordSpan>>? {
        val children = p.childNodes
        for (i in 0 until children.length) {
            val el = children.item(i) as? Element ?: continue
            if (hasTtmlRole(el, role)) {
                val words = if (hasExplicitTimedSpans(el)) {
                    val start = findFirstTimedSpanBegin(el) ?: lineStart
                    extractTtmlWords(el, start, lineEnd)
                } else {
                    emptyList()
                }
                val text = if (words.isNotEmpty()) {
                    words.joinToString("") { it.text }.trim()
                } else {
                    extractPlainText(el)
                }
                if (text.isNotEmpty()) return text to words
            }
        }
        return null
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
}
