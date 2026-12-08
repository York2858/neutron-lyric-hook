package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricTranslationWriterTest {
    private fun lyrics(vararg lines: LyricLine) = ParsedLyrics(
        lines = lines.toList(),
        synced = true,
        source = "LRC",
        hasAiTranslation = true
    )

    @Test
    fun appendsLrcTranslationLines() {
        val raw = "[00:10.00]Hello\n[00:12.00]World\n"
        val out = LyricTranslationWriter.apply(
            raw,
            lyrics(
                LyricLine(10_000L, "Hello", translation = "你好"),
                LyricLine(12_000L, "World", translation = "世界")
            ),
            "lrc"
        )
        assertEquals(
            "[00:10.00]Hello\n[00:12.00]World\n[00:10.000]\u200B你好\n[00:12.000]\u200B世界\n",
            out
        )
    }

    @Test
    fun appendsTtmlTranslationParagraphsInsideBody() {
        val raw = "<tt><body><p begin=\"00:00:10.000\" end=\"00:00:12.000\">Hello</p></body></tt>"
        val out = LyricTranslationWriter.apply(
            raw,
            lyrics(LyricLine(10_000L, "Hello", translation = "你好", endTimeMs = 12_000L)),
            "ttml"
        )
        assertTrue(out, out.contains("<p begin=\"00:00:10.000\" end=\"00:00:12.000\" songPart=\"Translation\">你好</p>"))
        assertTrue(out.indexOf("songPart=\"Translation\"") < out.indexOf("</body>"))
    }

    @Test
    fun skipsWhenNotAiTranslated() {
        val raw = "[00:10.00]Hello\n"
        val plain = ParsedLyrics(listOf(LyricLine(10_000L, "Hello")), synced = true, source = "LRC")
        assertEquals(raw, LyricTranslationWriter.apply(raw, plain, "lrc"))
    }

    @Test
    fun accountsForExistingLrcOffsetTag() {
        val raw = "[offset:+500]\n[00:10.00]Hello\n"
        val out = LyricTranslationWriter.apply(
            raw,
            lyrics(LyricLine(9_500L, "Hello", translation = "你好")),
            "lrc"
        )
        assertTrue(out.contains("[00:10.000]\u200B你好"))
    }
}
