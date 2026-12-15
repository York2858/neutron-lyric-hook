package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class PronunciationWordTimingTest {

    @Test
    fun ttmlWordTimedTransliterationExtractsPronunciationWords() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tt xmlns="http://www.w3.org/ns/ttml"
                xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
                xmlns:itunes="http://music.apple.com/lyric-ttml-internal">
              <head>
                <metadata>
                  <iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                    <transliterations>
                      <transliteration xml:lang="ja-Latn">
                        <text for="L1"><span begin="00:10.000" end="00:10.400">ki</span><span begin="00:10.400" end="00:10.800">mi</span> <span begin="00:10.800" end="00:11.200">no</span><span ttm:role="x-bg"><span begin="00:11.300" end="00:11.800">(oh)</span></span></text>
                        <text for="L2">plain static romaji</text>
                      </transliteration>
                    </transliterations>
                  </iTunesMetadata>
                </metadata>
              </head>
              <body>
                <div>
                  <p begin="00:10.000" end="00:11.500" itunes:key="L1"><span begin="00:10.000" end="00:10.800">君</span><span begin="00:10.800" end="00:11.200">の</span></p>
                  <p begin="00:12.000" end="00:14.000" itunes:key="L2"><span begin="00:12.000" end="00:13.000">空</span><span begin="00:13.000" end="00:14.000">へ</span></p>
                </div>
              </body>
            </tt>
        """.trimIndent()

        val parsed = TtmlLyricsParser.parseTtml(xml)
        assertEquals(2, parsed.lines.size)

        val l1 = parsed.lines[0]
        assertEquals("kimi no", l1.pronunciation)
        assertEquals(3, l1.pronunciationWords.size)
        assertEquals(LyricWordSpan(10_000L, 10_400L, "ki"), l1.pronunciationWords[0])
        assertEquals(LyricWordSpan(10_400L, 10_800L, "mi "), l1.pronunciationWords[1])
        assertEquals(LyricWordSpan(10_800L, 11_200L, "no"), l1.pronunciationWords[2])

        val l2 = parsed.lines[1]
        assertEquals("plain static romaji", l2.pronunciation)
        assertTrue("Untimed transliteration must remain static", l2.pronunciationWords.isEmpty())
    }

    @Test
    fun ttmlInlineRomanSupportsWordTimedAndKeepsUntimedStatic() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body>
                <div>
                  <p begin="00:05.000" end="00:07.000">
                    <span begin="00:05.000" end="00:06.000">夢</span><span begin="00:06.000" end="00:07.000">へ</span>
                    <span ttm:role="x-roman"><span begin="00:05.000" end="00:05.500">yu</span><span begin="00:05.500" end="00:06.000">me</span> <span begin="00:06.000" end="00:07.000">e</span></span>
                  </p>
                  <p begin="00:08.000" end="00:10.000">
                    <span begin="00:08.000" end="00:10.000">星</span>
                    <span ttm:role="x-roman" begin="00:08.000" end="00:10.000">hoshi</span>
                  </p>
                </div>
              </body>
            </tt>
        """.trimIndent()

        val parsed = TtmlLyricsParser.parseTtml(xml)
        assertEquals(2, parsed.lines.size)
        assertEquals("yume e", parsed.lines[0].pronunciation)
        assertEquals(3, parsed.lines[0].pronunciationWords.size)
        assertEquals(5_000L, parsed.lines[0].pronunciationWords[0].beginMs)
        assertEquals(6_000L, parsed.lines[0].pronunciationWords[2].beginMs)

        assertEquals("hoshi", parsed.lines[1].pronunciation)
        assertTrue("Container-level x-roman without word spans must stay static", parsed.lines[1].pronunciationWords.isEmpty())
    }

    @Test
    fun enhancedLrcPreservesWordTimedPronunciationCompanionAndKeepsPlainStatic() {
        val lrc = """
            [00:10.00]<00:10.00>君<00:10.50>の<00:11.00>名<00:11.50>
            [00:10.00]<00:10.00>ki <00:10.50>mi <00:11.00>no <00:11.30>na<00:11.50>
            [00:15.00]<00:15.00>空<00:15.50>へ<00:16.00>
            [00:15.00]sora e
        """.trimIndent()

        val parsed = TimedLyricsParser.parseLyricText(lrc, source = "LRC")
        assertEquals(2, parsed.lines.size)

        val l1 = parsed.lines[0]
        assertEquals("君の名", l1.text)
        assertEquals("ki mi no na", l1.pronunciation)
        assertEquals(4, l1.pronunciationWords.size)
        assertEquals(10_000L, l1.pronunciationWords[0].beginMs)
        assertEquals(11_300L, l1.pronunciationWords[3].beginMs)

        val l2 = parsed.lines[1]
        assertEquals("空へ", l2.text)
        assertEquals("sora e", l2.pronunciation)
        assertTrue("Line-timed romaji must remain static", l2.pronunciationWords.isEmpty())
    }

    @Test
    fun krcMapsAlignedPerWordRomajiToWordSpans() {
        val krc = "[10000,1500]<0,500,0>君<500,500,0>の<1000,500,0>名"
        val parsed = TimedLyricsParser.parseLyricText(krc, source = "KRC")
        assertEquals(1, parsed.lines.size)
        val words = parsed.lines[0].words
        assertEquals(3, words.size)

        val aligned = TimedLyricsParser.buildKrcPronunciationWords(words, listOf("ki", "mi", "no"))
        assertEquals(3, aligned.size)
        assertEquals(LyricWordSpan(10_000L, 10_500L, "ki "), aligned[0])
        assertEquals(LyricWordSpan(10_500L, 11_000L, "mi "), aligned[1])
        assertEquals(LyricWordSpan(11_000L, 11_500L, "no"), aligned[2])

        val mismatched = TimedLyricsParser.buildKrcPronunciationWords(words, listOf("kimi no"))
        assertTrue("Unaligned KRC romaji must stay static", mismatched.isEmpty())
    }
}
