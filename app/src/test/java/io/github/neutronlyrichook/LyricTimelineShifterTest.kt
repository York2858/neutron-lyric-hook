package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Test

class LyricTimelineShifterTest {
    @Test
    fun shiftsLrcAndOffsetTag() {
        val input = "\uFEFF[ar:Artist]\n[offset:+500]\n[00:10.00][00:20.50]hello <00:21.000>world\n"
        val out = LyricTimelineShifter.shift(input, 1200, "lrc")
        assertEquals(
            "\uFEFF[ar:Artist]\n[00:10.70][00:21.20]hello <00:21.700>world\n",
            out
        )
    }

    @Test
    fun shiftsTtmlBeginEndButNotDur() {
        val input = "<tt><body><p begin=\"00:00:10.000\" end=\"00:00:12.500\">" +
            "<span begin=\"10.5s\" dur=\"1.5s\">Hi</span></p></body></tt>"
        val out = LyricTimelineShifter.shift(input, 1500, "ttml")
        assertEquals(
            "<tt><body><p begin=\"00:00:11.500\" end=\"00:00:14.000\">" +
                "<span begin=\"12s\" dur=\"1.5s\">Hi</span></p></body></tt>",
            out
        )
    }

    @Test
    fun shiftsYrcLineAndWordStarts() {
        val input = "[1000,500](1000,200,0)Hello (1200,300,0)world"
        val out = LyricTimelineShifter.shift(input, 250, "yrc")
        assertEquals("[1250,500](1250,200,0)Hello (1450,300,0)world", out)
    }

    @Test
    fun shiftsQrcAndLyricify() {
        val input = "[1000,500]Hello(1000,200) world(1200,300)"
        val out = LyricTimelineShifter.shift(input, -200, "qrc")
        assertEquals("[800,500]Hello(800,200) world(1000,300)", out)
    }

    @Test
    fun leavesKrcWordOffsetsRelative() {
        val input = "[1000,500]Hello<0,200,0> world<200,300,0>"
        val out = LyricTimelineShifter.shift(input, 250, "krc")
        assertEquals("[1250,500]Hello<0,200,0> world<200,300,0>", out)
    }
}
