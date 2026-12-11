package io.github.neutronlyrichook

import kotlin.math.max

internal val VOICE_NUMBER_ROLE_REGEX = Regex(
    """^(?:v|voice\s*[-_]?\s*)(\d+)$""",
    RegexOption.IGNORE_CASE
)

internal val STAFF_ROLE_EXACT = setOf(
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
internal val STAFF_ROLE_KEYWORDS = listOf(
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
internal fun enforceDuetSoloGuard(lines: List<LyricLine>): List<LyricLine> {
    if (lines.any { it.agent.equals("v2", ignoreCase = true) }) return lines
    return lines.map { if (it.agent != null) it.copy(agent = null) else it }
}

internal fun normalizeVoiceRoleId(raw: String): String {
    val trimmed = raw.trim().lowercase()
    VOICE_NUMBER_ROLE_REGEX.matchEntire(trimmed)?.let { m ->
        return "v${m.groupValues[1]}"
    }
    return trimmed
}

internal fun fillMissingEndTimes(lines: List<LyricLine>): List<LyricLine> {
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
