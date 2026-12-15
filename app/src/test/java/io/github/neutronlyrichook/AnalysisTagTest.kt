package io.github.neutronlyrichook

import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AnalysisTagTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun separateActionsOnlyUpdateTheRequestedTag() {
        assertNull(AnalysisMode.gain(0))
        assertNull(AnalysisMode.gain(-1))
        for (mode in AnalysisMode.entries) {
            for (v in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) assertNull(mode.tags(v))
        }
        assertNull(AnalysisMode.BPM.tags(65536f))
        assertNull(AnalysisMode.BPM.tags(99.5f))
        assertNull(AnalysisMode.BPM.tags(142f)!!.trackGain)
        for (mode in listOf(AnalysisMode.PEAK, AnalysisMode.R128)) {
            assertEquals(mode, AnalysisMode.gain(mode.code))
            assertNull(mode.tags(0.5f)!!.bpm)
            assertEquals("-6.02 dB", mode.tags(0.5f)!!.trackGain)
        }
    }

    @Test fun convertsAmplitudeAndIgnoresUnavailableGain() {
        assertEquals("-6.02 dB", AnalysisTags(142, 0.5f).trackGain)
        assertEquals("+6.02 dB", AnalysisTags(null, 2f).trackGain)
        assertEquals("+0.00 dB", AnalysisTags(null, 1f).trackGain)
        for (v in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertNull(AnalysisTags(90, v).trackGain)
        }
    }

    @Test fun albumUsesGatedEnergyAcrossTracksAndLargestPeak() {
        fun measure(peak: Double, vararg blocks: Double) =
            GainMeasurement.read(AnalysisMode.R128, doubleArrayOf(0.5, peak, -18.0, *blocks))!!
        val a = measure(0.7, 0.00001, 0.01, 0.01)
        val b = measure(1.03, 0.04)
        val result = GainMeasurement.album(AnalysisMode.R128, listOf(a, b))!!
        assertEquals(-18.0 + 0.691 - 10 * kotlin.math.log10(0.02), result.first, 1e-6)
        assertEquals(1.03, result.second, 0.0)
        assertNull(GainMeasurement.album(AnalysisMode.R128, listOf(a, measure(1.0))))
        assertNull(GainMeasurement.album(AnalysisMode.R128, listOf(a, b.copy(tags = b.tags.copy(reference = -16.0)))))
        assertNull(GainMeasurement.read(AnalysisMode.PEAK, doubleArrayOf(1.0, Double.NaN, -18.0)))
        assertEquals(-6.0206, GainMeasurement.album(AnalysisMode.PEAK, listOf(a, b))!!.first, 0.0001)
    }

    @Test fun preservesAudioAndExistingGainWhenOnlyBpmIsAvailable() {
        val audio = ByteArray(256) { it.toByte() }
        val files = mapOf(
            "song.mp3" to (byteArrayOf(-1, -5) + audio),
            "song.flac" to ("fLaC".toByteArray() + byteArrayOf(-128, 0, 0, 34) + ByteArray(34) + audio),
            "song.m4a" to (box("ftyp", "M4A ".toByteArray()) + box("moov", box("free", ByteArray(24))) + box("mdat", audio))
        )
        for ((name, bytes) in files) {
            val file = folder.newFile(name)
            file.writeBytes(bytes)
            assertTrue(AudioTagWriter.writeAnalysis(file, AnalysisTags(100, 2f)))
            assertTrue(AudioTagWriter.writeAnalysis(file, AnalysisTags(128, 0.5f)))
            assertTrue(AudioTagWriter.writeAnalysis(file, AnalysisTags(142, 0f)))
            val album = AnalysisTags(null, 0.5f, 0.75, -18.0, -5.25, 0.99)
            repeat(2) { assertTrue(AudioTagWriter.writeAnalysis(file, album)) }
            assertTrue(AudioTagWriter.writeAnalysis(file, AnalysisTags(null, 0.25f, 0.80, -18.0)))
            assertTrue(AudioTagWriter.writeAnalysis(file, AnalysisMode.BPM.tags(142f)!!))
            val updated = file.readBytes()
            assertTrue(updated.takeLast(audio.size).toByteArray().contentEquals(audio))
            val text = String(updated, Charsets.ISO_8859_1)
            assertEquals(1, text.split("REPLAYGAIN_TRACK_GAIN").size - 1)
            for ((key, value) in album.copy(linearGain = 0.25f, peak = 0.80).replayGain) {
                assertEquals(1, text.split(key).size - 1)
                assertTrue(text.contains(value))
            }
            assertTrue(text.contains("-12.04 dB"))
            assertFalse(text.contains("-6.02 dB"))
            assertFalse(text.contains("+6.02 dB"))
            val key = when (file.extension) {
                "m4a" -> "tmpo"
                "mp3" -> "TBPM"
                else -> "BPM="
            }
            assertEquals(1, text.split(key).size - 1)
            if (key == "tmpo") {
                val at = text.indexOf("tmpo") + 4
                val data = ByteBuffer.wrap(updated, at, 18)
                assertEquals(18, data.int)
                assertEquals(0x64617461, data.int)
                assertEquals(21, data.int)
                assertEquals(0, data.int)
                assertEquals(142, data.short.toInt())
            } else assertTrue(text.contains("142"))
        }
    }

    @Test fun acceptsTimestampRollbackButProtectsSameSizeEdits() {
        val file = folder.newFile("timestamp.mp3")
        file.writeBytes(byteArrayOf(-1, -5) + ByteArray(4096))
        val source = AnalysisSource(file)
        assertTrue(file.setLastModified(file.lastModified() - 60_000))
        val tags = AnalysisTags(117, 0f)
        assertTrue(AudioTagWriter.writeAnalysis(file, tags, source))
        val next = AnalysisSource(file)
        val time = file.lastModified()
        val changed = file.readBytes().also { it[it.lastIndex] = 17 }
        file.writeBytes(changed)
        assertTrue(file.setLastModified(time))
        org.junit.Assert.assertThrows(AnalysisSource.SourceChanged::class.java) {
            AudioTagWriter.writeAnalysis(file, AnalysisTags(null, 0.5f), next)
        }
        assertTrue(changed.contentEquals(file.readBytes()))
        assertEquals(listOf(file), folder.root.listFiles()!!.toList())
    }

    @Test fun leavesUnsupportedFilesUntouched() {
        val file = folder.newFile("bad.m4a")
        file.writeText("untouched")
        assertFalse(AudioTagWriter.writeAnalysis(file, AnalysisTags(90, 0f)))
        assertEquals("untouched", file.readText())
    }

    @Test fun identifiesAnalyzablePlaylistGroupsOnlyOnPlaylistsTab() {
        val userPlaylist = LibraryBrowseItem(true, "我的歌单", containerType = 2, containerGuid = 42L)
        val folderGroup = LibraryBrowseItem(true, "无损目录", containerType = 9, containerGuid = 99L)
        val sourceGroup = LibraryBrowseItem(true, "本地源", containerType = 10, containerGuid = 1L)
        val recentGroup = LibraryBrowseItem(true, "最近添加", containerType = 19, containerGuid = 0L)
        val customBrowse = LibraryBrowseItem(true, "M3U", browsePath = "TOP:0,ITR:0,POS:0|TYPE:2,GUID:7")
        val track = LibraryBrowseItem(false, "Song", guid = 123L, containerType = 2, containerGuid = 42L)

        assertTrue(BpmAnalysis.isAnalyzablePlaylistGroup(QueueTab.PLAYLISTS, userPlaylist))
        assertTrue(BpmAnalysis.isAnalyzablePlaylistGroup(QueueTab.PLAYLISTS, folderGroup))
        assertTrue(BpmAnalysis.isAnalyzablePlaylistGroup(QueueTab.PLAYLISTS, sourceGroup))
        assertTrue(BpmAnalysis.isAnalyzablePlaylistGroup(QueueTab.PLAYLISTS, recentGroup))
        assertTrue(BpmAnalysis.isAnalyzablePlaylistGroup(QueueTab.PLAYLISTS, customBrowse))
        assertFalse(BpmAnalysis.isAnalyzablePlaylistGroup(QueueTab.PLAYLISTS, track))
        assertFalse(BpmAnalysis.isAnalyzablePlaylistGroup(QueueTab.ARTISTS, userPlaylist))
        assertFalse(BpmAnalysis.isAnalyzablePlaylistGroup(QueueTab.ALBUMS, userPlaylist))
    }

    @Test fun plansScopedPlaylistTracksWith115AndWithoutPartialAlbumGain() {
        val refs = listOf(
            ScopedTrackRef(1L, album = 100L, dirPath = "/storage/emulated/0/Music/A"),
            ScopedTrackRef(2L, album = 100L, dirPath = "/storage/emulated/0/Music/A"),
            ScopedTrackRef(2L, album = 100L, dirPath = "/storage/emulated/0/Music/A"), // duplicate
            ScopedTrackRef(3L, album = 200L, dirPath = "/storage/emulated/0/Music/B"),
            ScopedTrackRef(4L, album = 100L, dirPath = "http://127.0.0.1:11500/p115/3"),
            ScopedTrackRef(5L, album = 300L, dirPath = "smb://host/music")
        )
        val libraryAlbumCounts = mapOf(100L to 3, 200L to 10)

        val bpmPlan = BpmAnalysis.planScopedGroups(AnalysisMode.BPM, refs, libraryAlbumCounts)
        assertEquals(5, bpmPlan.totalFound)
        assertEquals(1, bpmPlan.remoteCount)
        assertEquals(mapOf(0L to listOf(1L, 2L, 3L, 4L)), bpmPlan.groups)

        val gainPlan = BpmAnalysis.planScopedGroups(AnalysisMode.R128, refs, libraryAlbumCounts)
        assertEquals(5, gainPlan.totalFound)
        assertEquals(1, gainPlan.remoteCount)
        assertEquals(mapOf(100L to listOf(1L, 2L, 4L), 0L to listOf(3L)), gainPlan.groups)

        val remoteOnly = BpmAnalysis.planScopedGroups(
            AnalysisMode.R128,
            listOf(ScopedTrackRef(9L, album = 10L, dirPath = "http://127.0.0.1:11500/p115/3"))
        )
        assertEquals(mapOf(0L to listOf(9L)), remoteOnly.groups)
        assertEquals(0, remoteOnly.remoteCount)

        assertEquals(listOf(0x8000_0001L, Int.MIN_VALUE.toLong() + 1L), BpmAnalysis.guidVariants(0x8000_0001L))
        assertEquals(listOf(42L), BpmAnalysis.guidVariants(42L))
    }

    @Test fun analysisTrackKeepsLoopbackUrlAndOptionalLocalFile() {
        val root = "http://127.0.0.1:47115/p115/secret/r/3/"
        val remotePath = joinTrackPath(root, "/Live%20Song.flac")
        assertEquals(root + "Live%20Song.flac", remotePath)
        assertTrue(AnalysisTrack(1L, remotePath, null, 0, 0, 0).isRemote)
        val local = File(folder.root, "Live Song.flac")
        assertEquals(local.absolutePath, joinTrackPath(folder.root.path, local.name))
        assertFalse(AnalysisTrack(2L, local.absolutePath, local, 0, 0, 0).isRemote)
    }

    private fun box(name: String, bytes: ByteArray) = ByteBuffer.allocate(8 + bytes.size)
        .putInt(8 + bytes.size).put(name.toByteArray()).put(bytes).array()
}
