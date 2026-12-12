package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricInfoPayloadTest {

    private fun line(
        timeMs: Long,
        text: String,
        translation: String? = null,
        endTimeMs: Long = -1L,
        words: List<LyricWordSpan> = emptyList()
    ) = LyricLine(
        timeMs = timeMs,
        text = text,
        translation = translation,
        endTimeMs = endTimeMs,
        words = words
    )

    private fun snapshot(
        lines: List<LyricLine>,
        title: String = "示例歌曲",
        artist: String = "示例歌手",
        album: String = "示例专辑",
        guid: Long = 42L,
        durationMs: Long = 180_000L
    ) = PlaybackSnapshot(
        guid = guid,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        lyrics = ParsedLyrics(lines, synced = true, source = "test")
    )

    @Test
    fun lineLrcUsesAbsoluteTimesAndAppliesOffset() {
        val lines = listOf(line(10_000, "第一句"), line(14_500, "第二句"))
        assertEquals(
            "[00:10.500]第一句\n[00:15.000]第二句\n",
            LyricInfoPayload.buildLineLrc(lines, offsetMs = 500)
        )
    }

    @Test
    fun negativeShiftIsClampedWithoutGoingBackwards() {
        val lines = listOf(line(200, "早"), line(10_000, "晚"))
        assertEquals(
            "[00:00.000]早\n[00:08.000]晚\n",
            LyricInfoPayload.buildLineLrc(lines, offsetMs = -2_000)
        )
    }

    @Test
    fun rawLrcUsesWordTimesAndTrailingEndTag() {
        val words = listOf(
            LyricWordSpan(10_000, 10_700, "第一"),
            LyricWordSpan(10_700, 12_000, "句")
        )
        val lines = listOf(line(10_000, "第一句", endTimeMs = 13_000, words = words))
        assertEquals(
            "[00:10.000]<00:10.000>第一<00:10.700>句<00:12.000>\n",
            LyricInfoPayload.buildRawLrc(lines, offsetMs = 0)
        )
    }

    @Test
    fun rawLrcOmittedWhenOnlyLineTimingExists() {
        val lines = listOf(line(10_000, "第一句"), line(14_500, "第二句"))
        assertNull(LyricInfoPayload.buildRawLrc(lines, offsetMs = 0))
        val json = LyricInfoPayload.build(snapshot(lines), offsetMs = 0, generation = 1)
        assertFalse(json.contains("rawLyric"))
        assertTrue(json.contains("lyric"))
    }

    @Test
    fun translationLaneSkipsEchoesAndDuplicateTimes() {
        val lines = listOf(
            line(10_000, "第一句", translation = "First line"),
            line(14_500, "第二句", translation = "第二句"),
            line(18_000, "第三句", translation = "Third line"),
            line(18_000, "第四句", translation = "Fourth line")
        )
        assertEquals(
            "[00:10.000]First line\n[00:18.000]Third line\n",
            LyricInfoPayload.buildTranslationLrc(lines, offsetMs = 0)
        )
    }

    @Test
    fun payloadContainsIdentityAndBothLanes() {
        val words = listOf(
            LyricWordSpan(10_000, 10_700, "第一"),
            LyricWordSpan(10_700, 12_000, "句")
        )
        val lines = listOf(
            line(10_000, "第一句", translation = "First line", endTimeMs = 12_000, words = words)
        )
        val json = LyricInfoPayload.build(snapshot(lines), offsetMs = 0, generation = 7)
        assertTrue(json.contains("\"songName\":\"示例歌曲\""))
        assertTrue(json.contains("\"artist\":\"示例歌手\""))
        assertTrue(json.contains("\"album\":\"示例专辑\""))
        assertTrue(json.contains("\"songId\":\"42\""))
        assertTrue(json.contains("\"lyricType\":0"))
        assertTrue(json.contains("\"sessionGeneration\":7"))
        assertTrue(json.contains("\"noLyric\":false"))
        assertTrue(json.contains("\"lyric\":\"[00:10.000]第一句\\n\""))
        assertTrue(json.contains("\"rawLyric\":\"[00:10.000]<00:10.000>第一<00:10.700>句<00:12.000>\\n\""))
        assertTrue(json.contains("\"translationLyric\":\"[00:10.000]First line\\n\""))
    }

    @Test
    fun payloadUsesNoLyricWhenNothingIsTimed() {
        val lines = listOf(line(-1L, "未同步歌词"))
        val json = LyricInfoPayload.build(snapshot(lines), offsetMs = 0, generation = 3)
        assertTrue(json.contains("\"noLyric\":true"))
        assertFalse(json.contains("\"lyric\":"))
        assertFalse(json.contains("rawLyric"))
    }

    @Test
    fun jsonEscapesQuotesBackslashesAndNewlines() {
        val lines = listOf(line(1_000, "a \"b\" \\ c\nnext"))
        val json = LyricInfoPayload.build(snapshot(lines), offsetMs = 0, generation = 1)
        // Text newlines become spaces in lyric lanes; quotes/backslashes are JSON-escaped.
        assertTrue(json.contains("[00:01.000]a \\\"b\\\" \\\\ c next"))
        assertFalse(json.contains("[00:01.000]a \"b\""))
    }

    @Test
    fun rawLrcKeepsInstrumentalMarkersWithoutFakeWords() {
        val words = listOf(
            LyricWordSpan(10_000, 10_700, "第一"),
            LyricWordSpan(10_700, 12_000, "句")
        )
        val lines = listOf(
            line(8_000, "Line only"),
            line(5_000, "♪"),
            line(10_000, "第一句", endTimeMs = 12_000, words = words)
        )
        assertEquals(
            "[00:08.000]Line only\n[00:05.000]♪\n[00:10.000]<00:10.000>第一<00:10.700>句<00:12.000>\n",
            LyricInfoPayload.buildRawLrc(lines, offsetMs = 0)
        )
    }

    @Test
    fun forceNoLyricClearsPreviousPayload() {
        val lines = listOf(line(10_000, "第一句"))
        val json = LyricInfoPayload.build(
            snapshot(lines),
            offsetMs = 0,
            generation = 4,
            forceNoLyric = true
        )
        assertTrue(json.contains("\"noLyric\":true"))
        assertFalse(json.contains("\"lyric\":"))
    }

    @Test
    fun tracksWithoutGuidStillGetStableTrackKey() {
        val snap = snapshot(emptyList(), guid = 0L)
        assertTrue(LyricInfoPayload.trackKey(snap).startsWith("t|"))
        assertTrue(LyricInfoPayload.trackKey(snap).contains("示例歌曲"))
    }

    @Test
    fun preservesPaddingAndMinutesBeyondTwoDigits() {
        val lines = listOf(line(7, "a"), line(61_012, "b"), line(6_059_999, "c"))
        assertEquals("[00:00.007]a\n[01:01.012]b\n[100:59.999]c\n", LyricInfoPayload.buildLineLrc(lines, 0))
    }

    @Test
    fun ignoresEmptyWordsAndFallsBackForReversedOrEarlyWordTimes() {
        val lines = listOf(
            line(0, "ok", words = listOf(
                LyricWordSpan(100, 200, "ok"), LyricWordSpan(0, 1, "")
            )),
            line(300, "reversed", words = listOf(
                LyricWordSpan(500, 600, "rev"), LyricWordSpan(400, 500, "ersed")
            )),
            line(700, "early", words = listOf(LyricWordSpan(699, 800, "early")))
        )
        assertEquals(
            "[00:00.000]<00:00.100>ok<00:00.200>\n[00:00.300]reversed\n[00:00.700]early\n",
            LyricInfoPayload.buildRawLrc(lines, 0)
        )
    }
}
