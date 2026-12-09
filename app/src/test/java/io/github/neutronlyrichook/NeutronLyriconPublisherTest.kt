package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NeutronLyriconPublisherTest {
    @Test
    fun publishesRichLyricsWithTheTrackOffset() {
        val snapshot = snapshot(
            LyricLine(
                timeMs = 1_000,
                endTimeMs = 3_000,
                text = "Hello",
                translation = "你好",
                pronunciation = "hello",
                words = listOf(LyricWordSpan(1_000, 3_000, "Hello")),
                backgroundText = "Again",
                backgroundWords = listOf(LyricWordSpan(1_500, 2_500, "Again")),
                agent = "v2"
            )
        )
        val song = NeutronLyriconPublisher.buildSong(snapshot, "track-id", 300, true)
        val line = song.lyrics!!.single()

        assertEquals("track-id", song.id)
        assertEquals("Title", song.name)
        assertEquals(10_000L, song.duration)
        assertEquals(1_300L, line.begin)
        assertEquals(3_300L, line.end)
        assertEquals(1_300L, line.words!!.single().begin)
        assertEquals(1_800L, line.secondaryWords!!.single().begin)
        assertEquals(true, line.isAlignedRight)
        assertEquals("你好", line.translation)
        assertEquals("hello", line.roma)
    }

    @Test
    fun keepsTheFullLineWhenTheOffsetClipsAWord() {
        val snapshot = snapshot(
            LyricLine(
                timeMs = 0,
                endTimeMs = 1_000,
                text = "Hello there",
                words = listOf(LyricWordSpan(0, 200, "Hello "), LyricWordSpan(200, 1_000, "there"))
            )
        )
        val line = NeutronLyriconPublisher.buildSong(snapshot, null, -300, true).lyrics!!.single()
        assertEquals(0L, line.begin)
        assertEquals(700L, line.end)
        assertEquals("Hello there", line.text)
        assertNull(line.words)
    }

    @Test
    fun publishesTrackIdentityWithNoLyricsWhileTheyAreUnavailable() {
        val song = NeutronLyriconPublisher.buildSong(
            snapshot(LyricLine(0, "Placeholder")), null, 0, false
        )
        assertEquals("Title", song.name)
        assertEquals("Artist", song.artist)
        assertNull(song.lyrics)
    }

    private fun snapshot(vararg lines: LyricLine) = PlaybackSnapshot(
        guid = 42,
        title = "Title",
        artist = "Artist",
        durationMs = 10_000,
        lyrics = ParsedLyrics(lines.toList(), synced = true, source = "test")
    )
}
