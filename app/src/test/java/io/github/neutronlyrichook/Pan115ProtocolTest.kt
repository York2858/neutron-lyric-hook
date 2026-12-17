package io.github.neutronlyrichook

import java.io.ByteArrayInputStream
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun pan115Fixture(vararg fields: Pair<String, Any?>) = Pan115JsonObject(mapOf(*fields))
internal fun pan115Success(data: Any) = pan115Fixture("state" to true, "data" to data)

internal class Pan115MemorySession(initial: Pan115Session? = null) : Pan115SessionStore {
    @Volatile var current = initial
    val writes = mutableListOf<Pan115Session>()
    override fun loadSession() = current
    override fun saveSession(session: Pan115Session) {
        writes += session
        current = session
    }
    override fun clearSession() {
        current = null
    }
}

class Pan115ProtocolTest {
    @Test fun cloudDirectoryTitlesUseSourceNamesAndDecodeOnlyCloudRoutes() {
        val root = "http://127.0.0.1:47115/p115/secret/r/42"
        val sourceNames = mapOf("42" to "收藏 · 现场")
        assertEquals("收藏 · 现场", pan115DirectoryDisplayName("$root/", sourceNames::get))
        assertEquals("中文 (Live)+", pan115DirectoryDisplayName("$root/%E4%B8%AD%E6%96%87%20(Live)+", sourceNames::get))
        assertNull(pan115DirectoryDisplayName("/storage/music/Literal%20Folder", sourceNames::get))
        assertNull(pan115DirectoryDisplayName("/storage/p115/secret/r/42/Literal%20Folder", sourceNames::get))
        assertNull(pan115DirectoryDisplayName(root) { null })
    }

    @Test fun legacyRowsWithIncompleteTagsReturnToUnenriched() {
        assertEquals(PAN115_UNENRICHED, pan115LegacyEnrichState("", "Real album", 1500, "Source"))
        assertEquals(PAN115_UNENRICHED, pan115LegacyEnrichState("Singer", "", 1500, "Source"))
        assertEquals(PAN115_UNENRICHED, pan115LegacyEnrichState("Singer", "Source", 1500, "Source"))
        assertEquals(PAN115_UNENRICHED, pan115LegacyEnrichState("Singer", "Real album", 0, "Source"))
        assertEquals(PAN115_PARSED_TAGS_OK, pan115LegacyEnrichState("Singer", "Real album", 1500, "Source"))
    }

    @Test fun playbackUsesParsedTagsAndIgnoresEnrichmentForADifferentTrack() {
        val meta = Pan115CachedMeta(17, "Real title", "Real artist", "Real album", "Band", 4500, PAN115_PARSED_TAGS_OK)
        val current = PlaybackSnapshot(guid = 17, title = "Stale title", artist = "Unknown Artist", album = "Old album")
        val next = applyPan115PlaybackMetadata(current, 17, meta)!!
        assertEquals("Real title", next.title)
        assertEquals("Real artist", next.artist)
        assertEquals("Real album", next.album)
        assertEquals(4500L, next.durationMs)
        assertNull(applyPan115PlaybackMetadata(current.copy(guid = 18), 17, meta))
        assertNull(applyPan115PlaybackMetadata(current, 17, meta.copy(guid = 18)))

        val guess = meta.copy(enrichState = PAN115_UNENRICHED)
        assertEquals("Stale title", applyPan115PlaybackMetadata(current, 17, guess)!!.title)
        assertEquals("Real artist", applyPan115PlaybackMetadata(current, 17, guess)!!.artist)
        assertEquals("Real title", pan115PlaybackField("Encoded%20title.flac", guess.title, guess.enrichState, isTitle = true))
        assertEquals("现场 Mix.flac", pan115PlaybackField("http://127.0.0.1:47115/p115/secret/r/3/%E7%8E%B0%E5%9C%BA%20Mix.flac",
            null, null, isTitle = true))
        assertEquals("", pan115PlaybackField("http://127.0.0.1:47115/p115/secret/r/3/", null, null))
    }
    @Test fun importedTokensValidatePairsAndHandleOpenListJson() {
        assertEquals("access~1" to "refresh+2==", Pan115Client.parseImportedTokens(" access~1 ", " refresh+2== "))
        assertEquals("aaa" to "bbb", Pan115Client.parseImportedTokens("{fixture}", "") {
            pan115Fixture("data" to pan115Fixture("access_token" to "aaa", "refresh_token" to "bbb"))
        })
        for ((a, b) in listOf("x" to "x", "valid" to "a b", "" to "refresh", "a".repeat(4097) to "r")) {
            val error = assertThrows(Pan115Exception::class.java) { Pan115Client.parseImportedTokens(a, b) }
            assertEquals(Pan115Problem.INVALID_IMPORT, error.problem)
        }
    }

    @Test fun directoriesRejectIncompletePagesAndNormalizeTimestamps() {
        val dir = pan115Fixture("fid" to "31", "fn" to "CD1", "fc" to 0)
        val track = pan115Fixture("fid" to 32, "fn" to "a.flac", "fc" to "1", "pc" to "pick01", "fs" to 200,
            "upt" to 1_740_436_500, "uet" to "1740436511555", "sha1" to "DEADBEEF")
        val page = Pan115Client.parseListing(pan115Fixture("data" to listOf(dir, track), "count" to 3, "offset" to 0,
            "path" to listOf(pan115Fixture("cid" to "0", "name" to "root"), pan115Fixture("cid" to "80", "name" to "Music"))),
            0, 500, true)
        assertEquals(2, page.nextOffset)
        assertEquals(listOf(Pan115Folder("80", "Music")), page.path)
        assertTrue(page.entries[0].isDirectory)
        assertEquals(1_740_436_511_555L, page.entries[1].modified)
        assertEquals(200L, page.entries[1].size)
        assertEquals("DEADBEEF", page.entries[1].sha1)
        for (bad in listOf(
            pan115Fixture("data" to emptyList<Any>(), "count" to 2),
            pan115Fixture("data" to listOf(dir), "offset" to 1),
            pan115Fixture("data" to listOf(dir, dir), "count" to 2),
            pan115Fixture("data" to listOf(dir, track), "count" to 1),
            pan115Fixture("data" to listOf(pan115Fixture("fid" to 1, "fn" to "a.flac", "fc" to 1)))
        )) assertThrows(Pan115Exception::class.java) { Pan115Client.parseListing(bad, 0, 500, true) }
        assertNull(Pan115Client.parseListing(pan115Fixture("data" to emptyList<Any>(), "offset" to 2),
            2, 500, true).nextOffset)
    }

    @Test fun downurlMatchesPickCodeAndRejectsUnsafeTargets() {
        fun entry(code: String, uri: String) = pan115Fixture("pick_code" to code, "url" to pan115Fixture("url" to uri))
        val valid = "https://cdn.example.com/file?x=1"
        val response = pan115Fixture("1" to entry("other", "https://cdn.example.com/other"), "2" to entry("pick", valid))
        assertEquals(URI(valid), Pan115Client.parseDownUrl(response, "pick"))
        for (unsafe in listOf("http://cdn.example.com", "https://user@cdn.example.com", "https://cdn.example.com/a#fragment")) {
            assertThrows(Pan115Exception::class.java) { Pan115Client.parseDownUrl(pan115Fixture("2" to entry("pick", unsafe)), "pick") }
        }
        assertThrows(Pan115Exception::class.java) { Pan115Client.parseDownUrl(response, "missing") }
    }

    @Test fun importRefreshChecksNewProfileBeforeReadingFiles() {
        val store = Pan115MemorySession()
        val fixture = mapOf(
            "old-profile" to pan115Success(pan115Fixture("user_id" to "10", "user_name" to "Original")),
            "new-profile" to pan115Success(pan115Fixture("user_id" to "20", "user_name" to "Different")),
            "rotated" to pan115Success(pan115Fixture("access_token" to "next", "refresh_token" to "nextRefresh", "expires_in" to 1800))
        )
        val refreshed = AtomicInteger()
        val transport = Pan115HttpTransport { uri, bearer, body, type, _, _ ->
            when (uri.path) {
                "/open/user/info" -> Pan115HttpResponse(200, if (bearer == "old") "old-profile" else "new-profile")
                "/open/refreshToken" -> {
                    assertEquals("passportapi.115.com", uri.host)
                    assertNull(bearer)
                    assertTrue(type!!.startsWith("application/x-www-form-urlencoded"))
                    assertEquals("refresh_token=originalRefresh", body!!.decodeToString())
                    refreshed.incrementAndGet()
                    Pan115HttpResponse(200, "rotated")
                }
                "/open/ufile/files" -> {
                    assertEquals("old", bearer)
                    Pan115HttpResponse(401, "")
                }
                else -> error("Unexpected endpoint")
            }
        }
        val client = Pan115Client(store, Pan115RequestQueue(normalSpacing = 0), transport, { 0L }, fixture::getValue)
        assertEquals("10", client.importTokens("old", "originalRefresh").id)
        val error = assertThrows(Pan115Exception::class.java) { client.listFiles("0") }
        assertEquals(Pan115Problem.ACCOUNT_MISMATCH, error.problem)
        assertEquals(1, refreshed.get())
        assertEquals(2, store.writes.size)
        assertTrue(store.writes.last().tokens.needsAccountCheck)
        assertNull(store.current)
    }

    @Test fun simultaneousExpirySharesOneRefresh() {
        val store = Pan115MemorySession(Pan115Session(Pan115Account("10", "User"), Pan115Tokens("old", "refresh", 10L)))
        val refreshes = AtomicInteger()
        val issued = pan115Success(pan115Fixture("access_token" to "renewed", "refresh_token" to "renewedRefresh", "expires_in" to 1800))
        val files = pan115Fixture("state" to 1, "data" to emptyList<Any>(), "count" to 0)
        val release = CountDownLatch(1)
        val refreshing = CountDownLatch(1)
        val transport = Pan115HttpTransport { uri, bearer, _, _, _, _ ->
            if (uri.path == "/open/refreshToken") {
                refreshes.incrementAndGet()
                refreshing.countDown()
                assertTrue(release.await(5, SECONDS))
                Pan115HttpResponse(200, "issued")
            } else {
                assertEquals("renewed", bearer)
                Pan115HttpResponse(200, "files")
            }
        }
        val client = Pan115Client(store, Pan115RequestQueue(normalSpacing = 0), transport, { 0L },
            mapOf("issued" to issued, "files" to files)::getValue)
        val threads = Executors.newFixedThreadPool(6)
        try {
            val results = (1..6).map { threads.submit<Pan115Listing> { client.listFiles("0") } }
            assertTrue(refreshing.await(5, SECONDS))
            release.countDown()
            results.forEach { assertTrue(it.get(5, SECONDS).entries.isEmpty()) }
            assertEquals(1, refreshes.get())
            assertEquals(1, store.writes.size)
            assertFalse(store.writes.single().tokens.needsAccountCheck)
        } finally {
            release.countDown()
            threads.shutdownNow()
        }
    }

    @Test fun terminalErrorClearsPersistedSession() {
        val store = Pan115MemorySession(Pan115Session(Pan115Account("1", "Test"), Pan115Tokens("abc", "def", null)))
        val client = Pan115Client(store, Pan115RequestQueue(normalSpacing = 0),
            Pan115HttpTransport { _, _, _, _, _, _ -> Pan115HttpResponse(200, "terminal") },
            parseResponse = { pan115Fixture("state" to false, "errno" to 40140137) })
        assertEquals(40140137, assertThrows(Pan115Exception::class.java) { client.listFiles("0") }.code)
        assertNull(store.current)
        assertNull(client.account())
    }

    @Test fun hashingProofSignatureAndPartSizingUseWireFormats() {
        val input = ByteArray(200_000) { (it % 251).toByte() }
        val hashes = Pan115UploadProtocol.hashes(ByteArrayInputStream(input), input.size.toLong())
        assertEquals("564E3CEA4A332298880258B2896477CE725866E4", hashes.preid)
        assertEquals("4FA3B414B52F18A8B007ACC492540659F310282D", hashes.fileid)
        assertEquals("QV1uZiEYwinGrT+VDCRwKg==", hashes.contentMd5)
        val range = Pan115UploadProtocol.range("bytes=123-10000", input.size.toLong())
        assertEquals(123L..10000L, range)
        assertEquals("B6DF7610F0050D462DD64CAC9D0760653DAE248C",
            Pan115UploadProtocol.proof(ByteArrayInputStream(input), range))
        assertThrows(Pan115Exception::class.java) { Pan115UploadProtocol.range("5-8", 8) }
        assertThrows(Pan115Exception::class.java) { Pan115UploadProtocol.range("bytes=8-5", 10) }
        assertEquals("51t4xk7dauBHgXpDm2273gfPQWQ=", Pan115UploadProtocol.signature("PUT", "abc",
            "application/octet-stream", "Thu, 01 Jan 1970 00:00:00 GMT",
            linkedMapOf("x-oss-security-token" to "sts", "X-OSS-CALLBACK" to " dGVzdA== "),
            "/bucket/hello world?partNumber=1&uploadId=xyz", "secret"))
        assertEquals(10L * 1024 * 1024, Pan115UploadProtocol.partSize(200L * 1024 * 1024))
        assertEquals(100_000_001L, Pan115UploadProtocol.partSize(1_000_000_000_001L))
    }

    @Test fun uploadInitRunsProofThenInstantUploadWithoutOss() {
        val store = Pan115MemorySession(Pan115Session(Pan115Account("1", "Test"), Pan115Tokens("abc", "def", null)))
        val calls = mutableListOf<String>()
        val first = pan115Fixture("status" to 7, "sign_check" to "bytes=0-2", "sign_key" to "proof", "pick_code" to "pick")
        val second = pan115Fixture("status" to 2)
        assertSame(first, pan115UploadMap(listOf(first)))
        val client = Pan115Client(store, Pan115RequestQueue(normalSpacing = 0),
            Pan115HttpTransport { uri, bearer, body, type, _, _ ->
                assertEquals("/open/upload/init", uri.path)
                assertEquals("abc", bearer)
                assertTrue(type!!.startsWith("application/x-www-form-urlencoded"))
                calls.add(body!!.decodeToString())
                Pan115HttpResponse(200, calls.size.toString())
            }, parseResponse = { if (it == "1") pan115Success(listOf(first)) else pan115Success(second) })
        assertTrue(client.uploadFile("1", "42", "a+b.flac", 3, { "abc".byteInputStream() }, Pan115Cancellation()) {})
        assertEquals(2, calls.size)
        assertTrue(calls[0].contains("file_name=a%2Bb.flac&file_size=3&target=U_1_42"))
        assertFalse(calls[0].contains("sign_val="))
        assertTrue(calls[1].contains("sign_val=A9993E364706816ABA3E25717850C26C9CD0D89D"))
        assertTrue(calls[1].contains("sign_key=proof&pick_code=pick"))
    }

    @Test fun callbackDistinguishesSuccessThrottleAndDirectoryVerification() {
        assertEquals(Pan115CallbackResult.SUCCESS, Pan115UploadProtocol.callback(200, "json") { pan115Fixture("state" to 1) })
        assertEquals(Pan115CallbackResult.FAILED, Pan115UploadProtocol.callback(200, "json") { pan115Fixture("state" to false) })
        assertEquals(Pan115CallbackResult.VERIFY, Pan115UploadProtocol.callback(203, "<Error/>") { pan115Invalid() })
        assertEquals(Pan115CallbackResult.VERIFY, Pan115UploadProtocol.callback(204, "") { pan115Invalid() })
        assertEquals(Pan115CallbackResult.THROTTLED, Pan115UploadProtocol.callback(203, "Too Many Callback Requests"))
        assertEquals(Pan115CallbackResult.FAILED, Pan115UploadProtocol.callback(500, ""))
        assertEquals(3000L, pan115RetryDelay("3"))
        assertEquals(60_000L, pan115RetryDelay(null))
    }

    @Test fun albumGuidSeparatesSameNamedAlbumsByDifferentArtists() {
        fun albumGuidFor(artist: String, album: String, albumArtist: String = ""): String {
            val metadata = Pan115Metadata(
                title = "Track", artist = artist, album = album, albumArtist = albumArtist,
                durationMs = 1_000, codec = "flac"
            )
            val row = Pan115FileRecord(
                4, "88", "9", "r/9/track.flac", -12, 22, "track.flac", "pick", 250,
                1_740_436_511_555, "hash", metadata
            )
            val sql = Pan115TrackSql(::pan115Fnv64).upsert(row)
                .single { it.startsWith("INSERT OR IGNORE INTO plist_album(") }
            return sql.substringAfter("VALUES (").substringBefore(",")
        }
        val queen = albumGuidFor("Queen", "Greatest Hits")
        val abba = albumGuidFor("ABBA", "Greatest Hits")
        assertEquals(queen, albumGuidFor("Queen", "Greatest Hits"))
        assertNotEquals(queen, abba)
        // 同一张合辑（ALBUMARTIST 相同）里的不同曲目歌手仍归入同一张专辑
        val compilationA = albumGuidFor("Artist A", "Now 100", albumArtist = "Various Artists")
        val compilationB = albumGuidFor("Artist B", "Now 100", albumArtist = "Various Artists")
        assertEquals(compilationA, compilationB)
        assertNotEquals(queen, compilationA)
    }

    @Test fun hostSqlPreservesLocalReferencesAndEscapesCloudMetadata() {
        val metadata = Pan115Metadata(title = "A\u0000' B", artist = "小提琴手", durationMs = 231133,
            disc = 2, track = 3, codec = "flac")
        val row = Pan115FileRecord(4, "88", "9", "r/9/name%23%3F.flac", -12, 22, "name#?.flac",
            "pick", 250, 1_740_436_511_555, "hash", metadata)
        val statements = Pan115TrackSql(::pan115Fnv64).upsert(row)
        assertTrue(statements.any { it.startsWith("INSERT OR IGNORE INTO plist_music(guid,plist)") })
        val detail = statements.single { it.startsWith("INSERT OR REPLACE INTO plist_music_details") }
        for (word in listOf("'A'' B'", "'name%23%3F.flac'", "'FMT<flac>'", ",231133,", ",1740436511)")) {
            assertTrue(detail.contains(word))
        }
        assertFalse(detail.contains('\u0000'))
        assertTrue(detail.contains("563740693"))
        val deletes = Pan115TrackSql(::pan115Fnv64).remove(-12, 4)
        assertEquals("DELETE FROM plist_music WHERE guid=-12 AND plist=4", deletes.first())
        assertTrue(deletes.drop(1).all { "NOT EXISTS (SELECT 1 FROM plist_music WHERE guid=-12)" in it &&
            "NOT EXISTS (SELECT 1 FROM plist_queue_music_v2 WHERE music=-12)" in it })
        assertNotEquals(0L, pan115Fnv64("r/9/中文.flac"))
    }
}
