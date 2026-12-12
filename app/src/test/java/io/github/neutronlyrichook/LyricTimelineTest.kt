package io.github.neutronlyrichook

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LyricTimelineTest {
    @Test
    fun cachesWithinAnIntervalAndSeeksAcrossBothEdges() {
        val timeline = LyricTimeline(listOf(
            LyricLine(8_000, "first", endTimeMs = 10_000),
            LyricLine(17_000, "second", endTimeMs = 19_000)
        ), synced = true)

        val intro = timeline.highlightAt(0)
        assertEquals(LyricInterlude(0, 8_000, 0), intro.interlude)
        assertSame(intro, timeline.highlightAt(7_999))
        val first = timeline.highlightAt(8_000)
        assertEquals(LyricTimeline.Highlight(0, setOf(0), null, 0), first)
        assertSame(first, timeline.highlightAt(9_999))
        val gap = timeline.highlightAt(10_000)
        assertEquals(LyricTimeline.Highlight(-1, emptySet(), LyricInterlude(10_000, 17_000, 1), 1), gap)
        assertEquals(1, timeline.highlightAt(17_000).primary)
        assertEquals(1, timeline.highlightAt(25_000).primary)
        assertEquals(gap, timeline.highlightAt(16_999))
        assertEquals(first, timeline.highlightAt(8_123))
        assertEquals(intro, timeline.highlightAt(123))
    }

    @Test
    fun followsEarlierSingerAfterShorterOverlappingLineEnds() {
        val timeline = LyricTimeline(listOf(
            LyricLine(100, "lead", endTimeMs = 6_000, isTtml = true),
            LyricLine(200, "left", endTimeMs = 3_000, agent = "v1"),
            LyricLine(200, "right", endTimeMs = 2_000, agent = "v2"),
            LyricLine(4_000, " ", endTimeMs = 4_100),
            LyricLine(8_000, "", backgroundText = "echo", backgroundEndMs = 9_000)
        ), synced = true)
        assertEquals(-1, timeline.highlightAt(99).primary)
        assertEquals(LyricTimeline.Highlight(2, setOf(0, 1, 2), null, 1), timeline.highlightAt(200))
        assertEquals(LyricTimeline.Highlight(1, setOf(0, 1), null, 1), timeline.highlightAt(2_000))
        assertEquals(LyricTimeline.Highlight(0, setOf(0), null, 0), timeline.highlightAt(4_010))
        assertEquals(2, timeline.highlightAt(6_000).primary)
        assertEquals(4, timeline.highlightAt(8_000).primary)
        assertEquals(0, timeline.highlightAt(3_000).primary)
    }

    @Test
    fun resolvesRepeatedTimestampsAndUnsortedInput() {
        val lines = listOf(
            LyricLine(500, "a"), LyricLine(500, "b"), LyricLine(100, "c"), LyricLine(900, "d")
        )
        assertArrayEquals(longArrayOf(900, 900, 900, 4_900), computeLineEndTimes(lines))
        val timeline = LyricTimeline(lines, synced = true)
        assertEquals(setOf(0, 1, 2), timeline.highlightAt(501).active)
        assertEquals(setOf(2), timeline.highlightAt(499).active)
        assertEquals(setOf(3), timeline.highlightAt(900).active)
    }

    @Test
    fun handlesLargeUntimedLyricsAndEmptyInput() {
        val lyrics = List(10_000) { LyricLine(-1, "unsynced") }
        assertArrayEquals(LongArray(lyrics.size) { 3_999 }, computeLineEndTimes(lyrics))
        assertEquals(-1, LyricTimeline(emptyList(), true).highlightAt(0).primary)
    }
}
