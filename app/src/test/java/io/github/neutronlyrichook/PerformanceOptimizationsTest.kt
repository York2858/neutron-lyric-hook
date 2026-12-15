package io.github.neutronlyrichook

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class PerformanceOptimizationsTest {

    @Test
    fun legacyWholeSecondStampMigrationAvoidsFalseReloads() {
        val legacy = TrackStamp(size = 4407L, modified = 1_797_104_917_000L)
        val sameSecondWithMs = TrackStamp(size = 4407L, modified = 1_797_104_917_506L)
        assertFalse(sameSecondWithMs.needsReload(legacy, 1_797_104_917L, previousWholeSecOnly = true))
        assertTrue(sameSecondWithMs.copy(size = 4423L).needsReload(legacy, 1_797_104_917L, previousWholeSecOnly = true))
        assertTrue(TrackStamp(4407L, 1_797_104_918_120L).needsReload(legacy, 1_797_104_917L, previousWholeSecOnly = true))
        // Once migrated to exact ms (previousWholeSecOnly = false), sub-second changes trigger reload.
        assertTrue(sameSecondWithMs.copy(modified = 1_797_104_917_800L).needsReload(sameSecondWithMs, 1_797_104_917L, false))
    }

    @Test
    fun fastTagParserMatchesRegexSemanticsIncludingWordBoundaries() {
        val leaf = "PGUID:-9201600669687546218;PTYPE:10;EGUID:-9223372036854775808;EPRGR:0!TOP:0,ITR:0,POS:0|TYPE:2,GUID:42"
        assertEquals(-9201600669687546218L, NeutronLibraryBrowser.parseTaggedLong(leaf, "PGUID:"))
        assertEquals(10, NeutronLibraryBrowser.parseTaggedInt(leaf, "PTYPE:"))
        assertEquals(Long.MIN_VALUE, NeutronLibraryBrowser.parseTaggedLong(leaf, "EGUID:"))
        // Word-boundary check must skip PTYPE:10 / PGUID:... and find TYPE:2 / GUID:42.
        assertEquals(2, NeutronLibraryBrowser.parseTaggedInt(leaf, "TYPE:", requireWordBoundary = true))
        assertEquals(42L, NeutronLibraryBrowser.parseTaggedLong(leaf, "GUID:", requireWordBoundary = true))
        assertNull(NeutronLibraryBrowser.parseTaggedInt("PTYPE:10", "TYPE:", requireWordBoundary = true))
        assertNull(NeutronLibraryBrowser.parseTaggedLong("PGUID:99", "GUID:", requireWordBoundary = true))
    }

    @Test
    fun joinNormalizedPathHandlesTrailingSlashesAndNulls() {
        assertEquals("/storage/emulated/0/Music/song.flac", TrackCatalog.joinNormalizedPath("/storage/emulated/0/Music", "song.flac"))
        assertEquals("/storage/emulated/0/Music/song.flac", TrackCatalog.joinNormalizedPath("/storage/emulated/0/Music/", "song.flac"))
        assertNull(TrackCatalog.joinNormalizedPath(null, "song.flac"))
        assertNull(TrackCatalog.joinNormalizedPath("/storage/emulated/0/Music", ""))
    }

    @Test
    fun fastEmbeddedCoverReaderParsesFlacPictureAndSkipsArtlessFlac() {
        val dir = Files.createTempDirectory("nlh-cover-test").toFile()
        try {
            val payload = ByteArray(32) { i -> (0xA0 + i).toByte() }
            val withArt = File(dir, "with_art.flac")
            withArt.writeBytes(buildSyntheticFlac(payload))
            val found = QueueCoverRepository.extractEmbeddedArtworkFast(withArt)
            assertTrue("Expected Found for FLAC with PICTURE block", found is QueueCoverRepository.FastEmbeddedResult.Found)
            assertArrayEquals(payload, (found as QueueCoverRepository.FastEmbeddedResult.Found).bytes)

            val noArt = File(dir, "no_art.flac")
            noArt.writeBytes(buildSyntheticFlac(null))
            val missing = QueueCoverRepository.extractEmbeddedArtworkFast(noArt)
            assertTrue("Expected DefinitelyNone for FLAC without PICTURE block", missing === QueueCoverRepository.FastEmbeddedResult.DefinitelyNone)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fastEmbeddedCoverReaderParsesId3ApicAndSkipsArtlessMp3() {
        val dir = Files.createTempDirectory("nlh-mp3-cover-test").toFile()
        try {
            val jpegStub = ByteArray(24) { i -> (0xD0 + i).toByte() }
            val withApic = File(dir, "with_apic.mp3")
            withApic.writeBytes(buildSyntheticId3Mp3(jpegStub, v24 = false))
            val found23 = QueueCoverRepository.extractEmbeddedArtworkFast(withApic)
            assertTrue("Expected Found for ID3v2.3 APIC", found23 is QueueCoverRepository.FastEmbeddedResult.Found)
            assertArrayEquals(jpegStub, (found23 as QueueCoverRepository.FastEmbeddedResult.Found).bytes)

            val withApic24 = File(dir, "with_apic24.mp3")
            withApic24.writeBytes(buildSyntheticId3Mp3(jpegStub, v24 = true))
            val found24 = QueueCoverRepository.extractEmbeddedArtworkFast(withApic24)
            assertTrue("Expected Found for ID3v2.4 APIC", found24 is QueueCoverRepository.FastEmbeddedResult.Found)
            assertArrayEquals(jpegStub, (found24 as QueueCoverRepository.FastEmbeddedResult.Found).bytes)

            val noApic = File(dir, "no_apic.mp3")
            noApic.writeBytes(buildSyntheticId3Mp3(null, v24 = false))
            val missing = QueueCoverRepository.extractEmbeddedArtworkFast(noApic)
            assertTrue("Expected DefinitelyNone for ID3v2 without APIC", missing === QueueCoverRepository.FastEmbeddedResult.DefinitelyNone)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun browseIndexFilterHandlesMultiTokenWhitespaceQueries() {
        val items = listOf(
            LibraryBrowseItem(isGroup = false, title = "Windy Summer", subtitle = "Anri", album = "Timely!!", guid = 1L),
            LibraryBrowseItem(isGroup = false, title = "Cat's Eye", subtitle = "Anri", album = "Timely!!", guid = 2L),
            LibraryBrowseItem(isGroup = false, title = "Summer Breeze", subtitle = "Tatsuro", album = "For You", guid = 3L)
        )
        val index = BrowseIndex(items)
        assertEquals(listOf(1L), index.filter(items, "  anri   summer  ").map { it.guid })
        // 前缀匹配 "Summer Breeze" 应排在包含匹配 "Windy Summer" 之前
        assertEquals(listOf(3L, 1L), index.filter(items, "summer").map { it.guid })
        assertEquals(3, index.filter(items, "   ").size)
    }

    @Test
    fun browseIndexFilterRanksExactAndPrefixMatchesAheadOfTailItems() {
        val items = listOf(
            LibraryBrowseItem(isGroup = false, title = "Other Track", subtitle = "Someone", album = "Misc", filePath = "/music/晴天_demo.flac", guid = 1L),
            LibraryBrowseItem(isGroup = false, title = "七里香", subtitle = "周杰伦", album = "晴天精选", guid = 2L),
            LibraryBrowseItem(isGroup = false, title = "某首歌", subtitle = "晴天乐队", album = "Album", guid = 3L),
            LibraryBrowseItem(isGroup = false, title = "一首关于晴天的长歌", subtitle = "A", album = "B", guid = 4L),
            LibraryBrowseItem(isGroup = false, title = "小晴天", subtitle = "A", album = "B", guid = 5L),
            LibraryBrowseItem(isGroup = false, title = "晴天 (2024演唱会完整版)", subtitle = "周杰伦", album = "Live", guid = 6L),
            LibraryBrowseItem(isGroup = false, title = "晴天 (Live)", subtitle = "周杰伦", album = "Live", guid = 7L),
            LibraryBrowseItem(isGroup = false, title = "晴天", subtitle = "周杰伦", album = "叶惠美", guid = 8L)
        )
        val index = BrowseIndex(items)
        // 原本排在最后的完全匹配 "晴天" 必须置顶，依次是短前缀、长前缀、短包含、长包含、歌手、专辑、仅文件名
        assertEquals(listOf(8L, 7L, 6L, 5L, 4L, 3L, 2L, 1L), index.filter(items, "晴天").map { it.guid })
    }

    @Test
    fun browseIndexFilterRanksMultiTokenCrossFieldAndPreservesOrderOnTies() {
        val items = listOf(
            LibraryBrowseItem(isGroup = false, title = "夜曲", subtitle = "周杰伦", album = "十一月的萧邦", filePath = "/music/晴天.flac", guid = 1L),
            LibraryBrowseItem(isGroup = false, title = "以父之名", subtitle = "周杰伦", album = "叶惠美", guid = 2L),
            LibraryBrowseItem(isGroup = false, title = "那年的晴天", subtitle = "周杰伦", album = "合集", guid = 3L),
            LibraryBrowseItem(isGroup = false, title = "晴天 (Live)", subtitle = "周杰伦", album = "演唱会", guid = 4L),
            LibraryBrowseItem(isGroup = false, title = "稻香", subtitle = "周杰伦", album = "魔杰座", guid = 5L),
            LibraryBrowseItem(isGroup = false, title = "晴天", subtitle = "周杰伦", album = "叶惠美", guid = 6L)
        )
        val index = BrowseIndex(items)
        // 跨字段多词：精确标题 > 前缀标题 > 包含标题 > 仅文件名命中
        assertEquals(listOf(6L, 4L, 3L, 1L), index.filter(items, "周杰伦 晴天").map { it.guid })
        // 同为精确歌手匹配时，完整保留原列表顺序
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), index.filter(items, "周杰伦").map { it.guid })
    }

    private fun buildSyntheticFlac(pictureBytes: ByteArray?): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray())
        // STREAMINFO (type 0, last if no picture, len 34)
        out.write(if (pictureBytes == null) 0x80 else 0x00)
        out.write(byteArrayOf(0, 0, 34))
        out.write(ByteArray(34))
        if (pictureBytes != null) {
            val pic = ByteArrayOutputStream()
            fun writeBe32(v: Int) {
                pic.write((v ushr 24) and 0xFF)
                pic.write((v ushr 16) and 0xFF)
                pic.write((v ushr 8) and 0xFF)
                pic.write(v and 0xFF)
            }
            writeBe32(3) // front cover
            val mime = "image/jpeg".toByteArray()
            writeBe32(mime.size)
            pic.write(mime)
            writeBe32(0) // empty description
            writeBe32(100); writeBe32(100); writeBe32(24); writeBe32(0)
            writeBe32(pictureBytes.size)
            pic.write(pictureBytes)
            val body = pic.toByteArray()
            out.write(0x86) // last=1, type=6 (PICTURE)
            out.write((body.size ushr 16) and 0xFF)
            out.write((body.size ushr 8) and 0xFF)
            out.write(body.size and 0xFF)
            out.write(body)
        }
        out.write(ByteArray(32)) // dummy audio tail
        return out.toByteArray()
    }

    private fun buildSyntheticId3Mp3(apicBytes: ByteArray?, v24: Boolean): ByteArray {
        val frames = ByteArrayOutputStream()
        fun writeFrameSize(size: Int) {
            if (v24) {
                frames.write((size ushr 21) and 0x7F)
                frames.write((size ushr 14) and 0x7F)
                frames.write((size ushr 7) and 0x7F)
                frames.write(size and 0x7F)
            } else {
                frames.write((size ushr 24) and 0xFF)
                frames.write((size ushr 16) and 0xFF)
                frames.write((size ushr 8) and 0xFF)
                frames.write(size and 0xFF)
            }
        }
        // TIT2 frame
        val tit2Payload = byteArrayOf(3) + "Test Title".toByteArray()
        frames.write("TIT2".toByteArray())
        writeFrameSize(tit2Payload.size)
        frames.write(byteArrayOf(0, 0))
        frames.write(tit2Payload)
        if (apicBytes != null) {
            val apic = ByteArrayOutputStream()
            apic.write(0) // ISO-8859-1
            apic.write("image/jpeg".toByteArray())
            apic.write(0)
            apic.write(3) // front cover
            apic.write(0) // empty description NUL
            apic.write(apicBytes)
            val apicPayload = apic.toByteArray()
            frames.write("APIC".toByteArray())
            writeFrameSize(apicPayload.size)
            frames.write(byteArrayOf(0, 0))
            frames.write(apicPayload)
        }
        val tagBody = frames.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray())
        out.write(if (v24) 4 else 3)
        out.write(0)
        out.write(0)
        out.write((tagBody.size ushr 21) and 0x7F)
        out.write((tagBody.size ushr 14) and 0x7F)
        out.write((tagBody.size ushr 7) and 0x7F)
        out.write(tagBody.size and 0x7F)
        out.write(tagBody)
        out.write(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00))
        return out.toByteArray()
    }
}
