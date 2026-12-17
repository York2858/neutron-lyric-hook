package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PlaylistIconsAndMorphTest {
    @Test
    fun playlistRootMapsFourPinnedIconsAndIgnoresOtherGroups() {
        val folders = LibraryBrowseItem(
            isGroup = true,
            title = "All Folders",
            browsePath = "TOP:8,ITR:0,POS:0|TYPE:18,GUID:0",
            containerType = 18
        )
        val recent = LibraryBrowseItem(
            isGroup = true,
            title = "Recently Added",
            browsePath = "TOP:0,ITR:0,POS:0|TYPE:19,GUID:0",
            containerType = 19
        )
        val userPlaylist = LibraryBrowseItem(
            isGroup = true,
            title = "收藏歌单",
            browsePath = "TOP:0,ITR:0,POS:0|TYPE:2,GUID:101",
            containerType = 2,
            containerGuid = 101L
        )
        val userFolder = LibraryBrowseItem(
            isGroup = true,
            title = "华语",
            browsePath = "TOP:8,ITR:0,POS:0|TYPE:9,GUID:202",
            containerType = 9,
            containerGuid = 202L
        )

        val built = PlaylistRoot.build(listOf(folders, recent, userPlaylist, userFolder))
        assertEquals(PlaylistRoot.MEMORIES, built[0].browsePath)
        assertEquals("ic_playlist_chart", PlaylistRoot.iconName(built[0]))
        assertEquals("ic_playlist_all_songs", PlaylistRoot.iconName(built[1]))
        assertEquals("ic_playlist_all_folders", PlaylistRoot.iconName(built[2]))
        assertEquals("ic_playlist_chart", PlaylistRoot.iconName(built[3]))
        assertEquals("ic_playlist_recently_added", PlaylistRoot.iconName(built[4]))
        assertNull(PlaylistRoot.iconName(userPlaylist))
        assertNull(PlaylistRoot.iconName(userFolder))
        assertNull(
            PlaylistRoot.iconName(
                LibraryBrowseItem(isGroup = false, title = "Song", browsePath = PlaylistRoot.ALL, containerType = 6)
            )
        )
    }

    @Test
    fun playlistRootIconMatchesFallbackAllFoldersItem() {
        val built = PlaylistRoot.build(emptyList())
        assertEquals(PlaylistRoot.MEMORIES, built[0].browsePath)
        assertEquals("ic_playlist_chart", PlaylistRoot.iconName(built[0]))
        assertEquals("ic_playlist_all_songs", PlaylistRoot.iconName(built[1]))
        assertEquals("ic_playlist_all_folders", PlaylistRoot.iconName(built[2]))
        assertEquals("ic_playlist_chart", PlaylistRoot.iconName(built[3]))
        assertEquals("ic_playlist_recently_added", PlaylistRoot.iconName(built[4]))
    }

    @Test
    fun artistCoverIndexMatchesExactCaseSanitizedAndCollabFallback() {
        val root = File("/storage/emulated/0/Music/艺术家封面")
        val snapshot = ArtistCoverIndex.buildSnapshotFromFiles(
            listOf(
                File(root, "Adele.jpg"),
                File(root, "Alex Warren.jpg"),
                File(root, "Alex Warren & ROSÉ.jpg"),
                File(root, "Bebe Rexha.jpg"),
                File(root, "Billie Eilish.png"),
                File(root, "AC_DC.webp"),
                File(root, "notes.txt")
            )
        )

        assertEquals(File(root, "Adele.jpg").absolutePath, snapshot.resolve("Adele"))
        assertEquals(File(root, "Adele.jpg").absolutePath, snapshot.resolve("adele"))
        assertEquals(File(root, "Alex Warren & ROSÉ.jpg").absolutePath, snapshot.resolve("Alex Warren & ROSÉ"))
        assertEquals(File(root, "Alex Warren.jpg").absolutePath, snapshot.resolve("Alex Warren"))
        assertEquals(File(root, "Bebe Rexha.jpg").absolutePath, snapshot.resolve("Bebe Rexha"))
        assertEquals(File(root, "Billie Eilish.png").absolutePath, snapshot.resolve("Billie Eilish & Khalid"))
        assertEquals(File(root, "Billie Eilish.png").absolutePath, snapshot.resolve("Billie Eilish feat. Someone"))
        assertEquals(File(root, "AC_DC.webp").absolutePath, snapshot.resolve("AC/DC"))
        assertNull(snapshot.resolve("notes"))
        assertNull(snapshot.resolve("Unknown Artist"))
    }

    @Test
    fun portraitMetaMorphFadesInPlaceWithoutSlidingAcrossCover() {
        // Settled endpoints
        assertEquals(PortraitMetaMorphState(atCompactTop = false, alpha = 1f), computePortraitMetaMorph(0f, opening = true))
        assertEquals(PortraitMetaMorphState(atCompactTop = true, alpha = 1f), computePortraitMetaMorph(1f, opening = true))
        assertEquals(PortraitMetaMorphState(atCompactTop = false, alpha = 1f), computePortraitMetaMorph(0f, opening = false))
        assertEquals(PortraitMetaMorphState(atCompactTop = true, alpha = 1f), computePortraitMetaMorph(1f, opening = false))

        // Opening (COVER -> LYRICS/QUEUE): fade out at bottom, hidden crossover, fade in at top
        val openOut = computePortraitMetaMorph(0.17f, opening = true)
        assertFalse(openOut.atCompactTop)
        assertTrue(openOut.alpha in 0.1f..0.9f)

        val openGap = computePortraitMetaMorph(0.45f, opening = true)
        assertTrue(openGap.atCompactTop)
        assertEquals(0f, openGap.alpha, 0.0001f)

        val openIn = computePortraitMetaMorph(0.76f, opening = true)
        assertTrue(openIn.atCompactTop)
        assertTrue(openIn.alpha in 0.1f..0.9f)

        // Closing (LYRICS/QUEUE -> COVER): fade out at top, hidden crossover, fade in at bottom
        val closeOut = computePortraitMetaMorph(0.83f, opening = false)
        assertTrue(closeOut.atCompactTop)
        assertTrue(closeOut.alpha in 0.1f..0.9f)

        val closeGap = computePortraitMetaMorph(0.55f, opening = false)
        assertFalse(closeGap.atCompactTop)
        assertEquals(0f, closeGap.alpha, 0.0001f)

        val closeIn = computePortraitMetaMorph(0.24f, opening = false)
        assertFalse(closeIn.atCompactTop)
        assertTrue(closeIn.alpha in 0.1f..0.9f)
    }
}
