package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SongCommentsTest {
    private fun candidate(
        id: String,
        title: String,
        artist: String,
        album: String = "",
        durationMs: Long = 0L,
        platform: CommentPlatform = CommentPlatform.NE
    ) = PlatformSong(
        id = id,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        platform = platform
    )

    @Test
    fun picksExactTitleArtistCandidateAndRejectsWrongArtist() {
        val exact = candidate("1", "特别的人", "方大同", "危险世界", 273_000L)
        val cover = candidate("2", "特别的人", "完全不同歌手", "危险世界", 273_000L)
        val title = "特别的人"
        val artist = "方大同"
        val exactScore = CommentMatchUtils.scoreCommentCandidate(exact, title, artist, "危险世界", 273_000L)
        val coverScore = CommentMatchUtils.scoreCommentCandidate(cover, title, artist, "危险世界", 273_000L)
        assertTrue(exactScore > 0.9)
        assertTrue(exactScore > coverScore)

        val best = CommentMatchUtils.pickBestMatch(title, artist, "危险世界", 273_000L, listOf(cover, exact))
        assertNotNull(best)
        assertEquals("1", best!!.first.id)
    }

    @Test
    fun returnsNoMatchWhenCandidatesAreUnrelated() {
        val unrelated = candidate("9", "zzzzzzzz", "qqqqqqqq", "xxxxxxxx", 10_000L)
        assertNull(CommentMatchUtils.pickBestMatch("特别的人", "方大同", "", 273_000L, listOf(unrelated)))
        assertNull(CommentMatchUtils.pickBestMatch("特别的人", "方大同", "", 273_000L, emptyList()))
    }

    @Test
    fun penalizesVersionMismatchAndStripsArtistFromTitle() {
        val studio = candidate("1", "特别的人", "方大同")
        val live = candidate("2", "特别的人 (Live)", "方大同")
        val studioScore = CommentMatchUtils.scoreCommentCandidate(studio, "特别的人", "方大同", "", 0L)
        val liveScore = CommentMatchUtils.scoreCommentCandidate(live, "特别的人", "方大同", "", 0L)
        assertTrue(studioScore > liveScore)

        assertEquals("特别的人", CommentMatchUtils.titleWithoutArtist("方大同 特别的人", "方大同"))
        assertEquals("- 特别的人", CommentMatchUtils.titleWithoutArtist("方大同 - 特别的人", "方大同"))
        assertEquals("特别的人", CommentMatchUtils.titleWithoutArtist("特别的人", "方大同"))
        assertEquals("特别的人", CommentMatchUtils.titleWithoutArtist("特别的人", " "))
        assertEquals("方大同 特别的人", CommentMatchUtils.buildQuery(" 方大同 ", " 特别的人 "))
    }

    @Test
    fun mergesAllSourcesInterleavedAndSortedPerMode() {
        val neComments = MusicCommentPage(
            comments = listOf(
                MusicComment(id = "a", userName = "A", content = "a", likedCount = 10, timeMillis = 100L, source = CommentPlatform.NE),
                MusicComment(id = "b", userName = "B", content = "b", likedCount = 5, timeMillis = 300L, source = CommentPlatform.NE)
            ),
            total = 2, page = 1, pageSize = 20, hasMore = false
        )
        val qmComments = MusicCommentPage(
            comments = listOf(
                MusicComment(id = "c", userName = "C", content = "c", likedCount = 8, timeMillis = 200L, source = CommentPlatform.QM),
                MusicComment(id = "d", userName = "D", content = "d", likedCount = 8, timeMillis = 400L, source = CommentPlatform.QM)
            ),
            total = 2, page = 1, pageSize = 20, hasMore = false
        )

        val hot = CommentMergeUtils.mergeAllPages(listOf(neComments, qmComments), CommentSort.HOT)
        assertEquals(listOf("a", "d", "c", "b"), hot.map { it.id })

        val latest = CommentMergeUtils.mergeAllPages(listOf(neComments, qmComments), CommentSort.LATEST)
        assertEquals(listOf("d", "b", "c", "a"), latest.map { it.id })

        assertTrue(CommentMergeUtils.mergeAllPages(emptyList(), CommentSort.HOT).isEmpty())
        assertTrue(
            CommentMergeUtils.mergeAllPages(
                listOf(MusicCommentPage(emptyList(), 0, 1, 20, false)),
                CommentSort.HOT
            ).isEmpty()
        )
    }

    @Test
    fun mergeAllPagesDeduplicatesSameSourceScopeAndId() {
        val first = MusicCommentPage(
            comments = listOf(MusicComment(id = "1", userName = "A", content = "first", likedCount = 1, source = CommentPlatform.NE, scope = CommentScope.SONG)),
            total = 1, page = 1, pageSize = 20, hasMore = true
        )
        val second = MusicCommentPage(
            comments = listOf(MusicComment(id = "1", userName = "A", content = "second", likedCount = 2, source = CommentPlatform.NE, scope = CommentScope.SONG)),
            total = 1, page = 2, pageSize = 20, hasMore = false
        )
        val merged = CommentMergeUtils.mergeAllPages(listOf(first, second), CommentSort.HOT)
        assertEquals(1, merged.size)
    }

    @Test
    fun formatsCountsAndMetaLines() {
        assertEquals("9999", SongCommentsFormat.formatCount(9_999))
        assertEquals("1.0万", SongCommentsFormat.formatCount(10_000))
        assertEquals("1.2万", SongCommentsFormat.formatCount(12_345))
        assertEquals(
            "北京 · 网易云音乐",
            SongCommentsFormat.metaLine(
                MusicComment(id = "1", userName = "A", content = "x", location = "北京", source = CommentPlatform.NE)
            )
        )
        assertEquals("", SongCommentsFormat.formatTime(0L))
        assertEquals(
            "QQ音乐",
            SongCommentsFormat.metaLine(MusicComment(id = "1", userName = "A", content = "x", source = CommentPlatform.QM))
        )
    }

    @Test
    fun detectsSameAlbumOnlyWhenTitleAndArtistMatch() {
        assertTrue(CommentMatchUtils.isSameAlbum("Fearless", "Taylor Swift", " fearless ", " taylor swift "))
        assertTrue(
            CommentMatchUtils.isSameAlbum(
                "Fearless (Taylor's Version)", "Taylor Swift",
                "fearless (taylor’s version)", "taylor swift"
            )
        )
        assertFalse(
            CommentMatchUtils.isSameAlbum(
                "Fearless", "Taylor Swift", "Fearless (Taylor's Version)", "Taylor Swift"
            )
        )
        assertFalse(CommentMatchUtils.isSameAlbum("Fearless", "Taylor Swift", "Speak Now", "Taylor Swift"))
        // 同名专辑属于不同歌手时不能当成同一张专辑
        assertFalse(CommentMatchUtils.isSameAlbum("Greatest Hits", "Queen", "Greatest Hits", "ABBA"))
        assertFalse(CommentMatchUtils.isSameAlbum("", "", "", ""))
        assertFalse(CommentMatchUtils.isSameAlbum("Fearless", "Taylor Swift", "Fearless", ""))
        assertFalse(CommentMatchUtils.isSameAlbum("Fearless", "", "Fearless", ""))
    }
}
