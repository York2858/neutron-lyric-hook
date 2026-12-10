package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VideoCoverIndexTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun matchesQuotedAndRemasteredAlbums() {
        val index = index("_Heroes_ (2017 Remaster).mp4", "Heaven or Las Vegas.mp4")
        assertEquals("_Heroes_ (2017 Remaster).mp4", index.resolve("\"Heroes\" (2017 Remaster)", "David Bowie")?.file?.name)
        assertEquals(6, index.resolve("\"Heroes\" [Deluxe]", "David Bowie")?.tier)
        assertEquals("Heaven or Las Vegas.mp4", index.resolve("Heaven Or Las Vegas (Remastered)", "")?.file?.name)
    }

    @Test
    fun normalizesCurlyQuotesAndDecomposedAccents() {
        val index = index("Wouldn't It Be Nice.mp4", "Jóga.mp4")
        assertEquals(2, index.resolve("Wouldn’t It Be Nice", "")?.tier)
        assertEquals(2, index.resolve("Jo\u0301ga", "Björk")?.tier)
    }

    @Test
    fun matchesSingleSuffixInOneDirectionOnly() {
        val index = index("Die With A Smile - Single.mp4", "God Only Knows.mp4")
        assertEquals("Die With A Smile - Single.mp4", index.resolve("Die With A Smile", "")?.file?.name)
        assertEquals(5, index.resolve("Die With A Smile", "")?.tier)
        assertEquals(2, index.resolve("Die With A Smile - Single", "")?.tier)
        assertNull(index.resolve("God Only Knows - Single", "for KING & COUNTRY"))
        assertNull(index.resolve("God Only Knows - Single (Deluxe)", "for KING & COUNTRY"))
    }

    @Test
    fun matchesArtistPrefixWithAndWithoutSpaces() {
        val index = index("Talking Heads-Remain In Light.mp4", "Björk - Homogenic.mp4", "R.E.M. - Green.mp4")
        assertEquals(3, index.resolve("Remain In Light", "Talking Heads")?.tier)
        assertEquals("Björk - Homogenic.mp4", index.resolve("Homogenic", "Björk")?.file?.name)
        assertEquals("R.E.M. - Green.mp4", index.resolve("Green", "R.E.M.")?.file?.name)
        assertNull(index.resolve("Remain In Light", "Other Artist"))
    }

    @Test
    fun prefersExactAlbumOverOtherMatches() {
        val index = index("Homogenic.mp4", "Björk - Homogenic.mp4", "Homogenic - Single.mp4")
        assertEquals("Homogenic.mp4", index.resolve("Homogenic", "Björk")?.file?.name)
    }

    @Test
    fun keepsSymbolsDistinctFromIllegalFilenameCharacters() {
        assertNull(index("÷ (Deluxe).mp4").resolve("? (Deluxe)", ""))
        assertNull(index("_ (Deluxe).mp4").resolve("÷ (Deluxe)", ""))
        assertEquals("÷", VideoCoverIndex.looseKey("÷"))
    }

    @Test
    fun ignoresCaseWhitespaceAndTrailingDots() {
        val index = index("Remain in Light.MP4")
        assertEquals(2, index.resolve("  remain   IN  light .   ", "")?.tier)
    }

    @Test
    fun emptyAlbumCannotMatchArtistOrLooseKey() {
        assertNull(index("Björk.mp4", "_.mp4").resolve("   ", "Björk"))
    }

    @Test
    fun missingDirectoryProducesAnEmptyIndex() {
        val index = VideoCoverIndex.buildFromDirectory(File(temporaryFolder.root, "missing"))
        assertEquals(0, index.fileCount)
        assertNull(index.resolve("Homogenic", "Björk"))
    }

    @Test
    fun ambiguousLooseMatchReturnsNullButExactMatchStillWorks() {
        val index = index("Post (Remastered).mp4", "Post (Deluxe Edition).mp4")
        assertNull(index.resolve("Post", "Björk"))
        assertNull(index.resolve("Post", "Björk"))
        assertEquals(2, index.resolve("Post (Remastered)", "Björk")?.tier)
    }

    private fun index(vararg names: String) = VideoCoverIndex.buildFromNames(names.toList(), temporaryFolder.root)
}
