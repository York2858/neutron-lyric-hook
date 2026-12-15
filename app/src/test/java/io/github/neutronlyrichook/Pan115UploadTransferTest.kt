package io.github.neutronlyrichook

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Pan115UploadTransferTest {
    @Test fun preparedHashAvoidsRereadingFileBeforeOssTransfer() {
        val client = client(
            api = { Pan115HttpResponse(200, if (it.path.endsWith("init")) "init" else "sts") },
            open = { TestOssConnection(it, 200, "callback") }
        )
        val hashes = Pan115UploadProtocol.hashes("abc".byteInputStream(), 3)
        var opened = 0
        val stages = mutableListOf<Pan115UploadStage>()
        val positions = mutableListOf<Long>()
        assertFalse(client.uploadFile("7", "42", "a.flac", 3, { opened++; "abc".byteInputStream() },
            Pan115Cancellation(), hashes, { stages += it }) { positions += it })
        assertEquals(1, opened)
        assertEquals(listOf(0L, 3L), positions)
        assertEquals(listOf(Pan115UploadStage.INITIALIZE, Pan115UploadStage.CREDENTIALS,
            Pan115UploadStage.SEND, Pan115UploadStage.CONFIRM), stages)
    }

    @Test fun smallPutUsesFixedLengthAndConfirmsAmbiguousCallbackThroughPagedListing() {
        val requests = mutableListOf<String>()
        val oss = mutableListOf<TestOssConnection>()
        val client = client(
            api = { uri ->
                requests += uri.path + if (uri.rawQuery == null) "" else "?" + uri.rawQuery
                val body = when (uri.path) {
                    "/open/upload/init" -> "init"
                    "/open/upload/get_token" -> "sts"
                    else -> if ("offset=0" in uri.rawQuery) "first" else "hit"
                }
                Pan115HttpResponse(200, body)
            },
            open = { uri -> TestOssConnection(uri, 203, "<Error>callback timeout</Error>").also(oss::add) }
        )
        assertFalse(client.uploadFile("7", "42", "a.flac", 3, { "abc".byteInputStream() }, Pan115Cancellation()) {})
        assertEquals(4, requests.size)
        assertTrue(requests[2].contains("offset=0"))
        assertTrue(requests[3].contains("offset=1"))
        val put = oss.single()
        assertEquals("PUT", put.requestMethod)
        assertEquals("https://bucket-test.oss-cn-test.aliyuncs.com/music/a%20name.flac", put.url.toString())
        assertEquals("kAFQmDzST7DWlj99KOF/cg==", put.getRequestProperty("Content-MD5"))
        assertEquals("application/octet-stream", put.getRequestProperty("Content-Type"))
        assertEquals("Y2FsbGJhY2s=", put.getRequestProperty("x-oss-callback"))
        assertEquals("e2V4dHJhfQ==", put.getRequestProperty("x-oss-callback-var"))
        assertEquals("token", put.getRequestProperty("x-oss-security-token"))
        assertTrue(put.getRequestProperty("Authorization").startsWith("OSS STS.TEST:"))
        assertEquals(PAN115_USER_AGENT, put.getRequestProperty("User-Agent"))
        assertEquals(3L, put.length)
        assertEquals(3L, put.bytes)
        assertTrue(put.disconnected)
    }

    @Test fun multipartStreamsAllBytesRetriesOnePartAndSignsCompleteWithCallbacks() {
        val size = 100L * 1024 * 1024 + 1L
        val oss = mutableListOf<TestOssConnection>()
        var stsRequests = 0
        val client = client(
            api = { uri ->
                if (uri.path.endsWith("get_token")) {
                    stsRequests++
                    Pan115HttpResponse(200, "sts")
                } else Pan115HttpResponse(200, "init")
            },
            open = { uri ->
                val q = uri.rawQuery.orEmpty()
                val connection = when {
                    q == "uploads" -> TestOssConnection(uri, 200, "<InitiateMultipartUploadResult><UploadId>v1+id</UploadId></InitiateMultipartUploadResult>")
                    q.startsWith("partNumber=2&") && oss.none { it.url.query.startsWith("partNumber=2&") } ->
                        TestOssConnection(uri, 503, "")
                    q.startsWith("partNumber=") -> TestOssConnection(uri, 200, "", etag = "\"etag\"")
                    else -> TestOssConnection(uri, 200, "callback", capture = true)
                }
                connection.also(oss::add)
            }
        )
        assertFalse(client.uploadFile("7", "42", "a.flac", size, { CountingInput(size) }, Pan115Cancellation()) {})
        assertEquals(1, stsRequests)
        assertEquals("POST", oss.first().requestMethod)
        assertEquals("uploads", oss.first().url.query)
        assertEquals("POST", oss.last().requestMethod)
        assertEquals("uploadId=v1%2Bid", oss.last().url.query)
        val parts = oss.filter { it.requestMethod == "PUT" }
        assertEquals(12, parts.size)
        assertEquals(size, parts.filter { it.status == 200 }.sumOf { it.bytes })
        assertTrue(parts.all { it.length == it.bytes && it.getRequestProperty("x-oss-callback") == null })
        assertEquals(1L, parts.last().length)
        assertNotNull(oss.last().getRequestProperty("x-oss-callback"))
        assertNotNull(oss.last().getRequestProperty("x-oss-callback-var"))
        val xml = oss.last().body.toString(Charsets.UTF_8.name())
        assertTrue(xml.startsWith("<CompleteMultipartUpload>"))
        assertTrue(xml.contains("<PartNumber>11</PartNumber><ETag>&quot;etag&quot;</ETag>"))
        assertTrue(oss.all { it.disconnected })
    }

    @Test fun localFileAndDirectoryPlansFilterAudioAndPreserveFolderHierarchy() {
        val root = Files.createTempDirectory("pan115-local-plan-").toFile()
        try {
            val album = File(root, "Fearless #1").apply { mkdirs() }
            val disc2 = File(album, "Disc 2").apply { mkdirs() }
            val hidden = File(album, ".hidden").apply { mkdirs() }
            val track1 = File(album, "01 Song A.flac").apply { writeBytes(ByteArray(128) { 1 }) }
            val track2 = File(disc2, "02 Song B.m4a").apply { writeBytes(ByteArray(256) { 2 }) }
            File(album, "cover.jpg").writeBytes(ByteArray(32))
            File(album, "video.mp4").writeBytes(ByteArray(64))
            File(hidden, "secret.mp3").writeBytes(ByteArray(64))

            val single = Pan115UploadManager.buildLocalFilePlan(track1, "7", "99", track1.toURI().toString())
            assertEquals(1, single.files.size)
            assertEquals(0, single.directoryCount)
            assertEquals(128L, single.bytes)
            assertEquals("01 Song A.flac", single.files.single().name)
            assertEquals(emptyList<String>(), single.files.single().directories)

            val folder = Pan115UploadManager.buildLocalDirectoryPlan(album, "7", "99") { it.toURI().toString() }
            assertEquals(2, folder.files.size)
            assertEquals(2, folder.directoryCount)
            assertEquals(384L, folder.bytes)
            assertEquals(listOf("Fearless #1"), folder.files[0].directories)
            assertEquals(track1.name, folder.files[0].name)
            assertEquals(listOf("Fearless #1", "Disc 2"), folder.files[1].directories)
            assertEquals(track2.name, folder.files[1].name)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun lyricoStubRoundTripsTagsAndDetectsExternalLyricFormat() {
        val sampleLrc = "[00:01.00]Hello 115\n[00:05.00]World"
        val stub = Pan115LyricoBridge.buildMinimalTaggedMp3("Fearless", "Taylor Swift", "Fearless", sampleLrc)
        val parsed = Pan115MetadataParser.parse(stub, "01 Fearless.mp3", stub.size.toLong())
        assertEquals("Fearless", parsed.tags.title)
        assertEquals("Taylor Swift", parsed.tags.artist)
        assertEquals("Fearless", parsed.tags.album)
        assertEquals(sampleLrc, parsed.lyrics)

        val temp = Files.createTempFile("pan115-stub-", ".mp3").toFile()
        try {
            temp.writeBytes(stub)
            assertEquals(sampleLrc, EmbeddedLyricsReader.readEmbeddedLyrics(temp))
        } finally {
            temp.delete()
        }

        assertEquals("ttml", Pan115LyricoBridge.detectLyricExtension("<tt xmlns=\"http://www.w3.org/ns/ttml\"></tt>", "lrc"))
        assertEquals("lrc", Pan115LyricoBridge.detectLyricExtension(sampleLrc, null))
        assertEquals("qrc", Pan115LyricoBridge.detectLyricExtension("[0,100]hi", "qrc"))
        assertTrue(pan115LyricPriority("ttml") > pan115LyricPriority("lrc"))
        assertTrue(pan115LyricPriority("lrc") > pan115LyricPriority("txt"))
    }

    @Test fun ossUploaderAcceptsLrcAndTtmlLyricsAndRejectsDisallowedExtensions() {
        val oss = mutableListOf<TestOssConnection>()
        val client = client(
            api = { uri ->
                when (uri.path) {
                    "/open/upload/init" -> Pan115HttpResponse(200, "init")
                    "/open/upload/get_token" -> Pan115HttpResponse(200, "sts")
                    else -> error(uri)
                }
            },
            open = { uri -> TestOssConnection(uri, 200, "callback").also(oss::add) }
        )
        val payload = "[00:01.00]Lyrico cloud sync test".toByteArray()
        client.uploadFile("7", "99", "44. Obsessed.lrc", payload.size.toLong(), { payload.inputStream() }, Pan115Cancellation()) {}
        client.uploadFile("7", "99", "44. Obsessed.ttml", payload.size.toLong(), { payload.inputStream() }, Pan115Cancellation()) {}
        assertEquals(2, oss.size)
        assertTrue(oss.all { it.requestMethod == "PUT" && it.bytes == payload.size.toLong() })

        val rejected = runCatching {
            client.uploadFile("7", "99", "cover.jpg", 4L, { byteArrayOf(1, 2, 3, 4).inputStream() }, Pan115Cancellation()) {}
        }.exceptionOrNull() as? Pan115Exception
        assertEquals(Pan115Problem.LOCAL_FILE, rejected?.problem)
    }

    private fun client(api: (URI) -> Pan115HttpResponse, open: (URI) -> HttpURLConnection): Pan115Client {
        val store = Pan115MemorySession(Pan115Session(Pan115Account("7", "Test"), Pan115Tokens("access", "refresh", null)))
        val init = pan115Success(pan115Fixture("status" to 1, "bucket" to "bucket-test", "object" to "music/a name.flac",
            "callback" to pan115Fixture("callback" to "callback", "callback_var" to "{extra}")))
        val sts = pan115Success(pan115Fixture("endpoint" to "http://oss-cn-test.aliyuncs.com", "AccessKeyId" to "STS.TEST",
            "AccessKeySecret" to "secret", "SecurityToken" to "token", "Expiration" to "2030-01-01T00:00:00Z"))
        fun page(id: Int, name: String, size: Int) = pan115Fixture("state" to true, "offset" to id - 1, "count" to 2,
            "data" to listOf(pan115Fixture("fid" to id, "fn" to name, "fc" to 1, "fs" to size, "pc" to "abc")))
        return Pan115Client(store, Pan115RequestQueue(normalSpacing = 0),
            Pan115HttpTransport { uri, _, _, _, _, _ -> api(uri) }, { 0L },
            mapOf("init" to init, "sts" to sts, "first" to page(1, "other.flac", 3), "hit" to page(2, "a.flac", 3),
                "callback" to pan115Fixture("state" to true))::getValue, open)
    }

    private class CountingInput(private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining == 0L) return -1
            remaining--
            return 0
        }
        override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
            if (count == 0) return 0
            if (remaining == 0L) return -1
            val length = minOf(remaining, count.toLong()).toInt()
            bytes.fill(0, offset, offset + length)
            remaining -= length
            return length
        }
        override fun skip(n: Long): Long = minOf(n, remaining).also { remaining -= it }
    }

    private class TestOssConnection(
        uri: URI, val status: Int, private val payload: String,
        private val etag: String? = null, private val capture: Boolean = false
    ) : HttpURLConnection(uri.toURL()) {
        val body = ByteArrayOutputStream()
        var bytes = 0L
        val length: Long get() = fixedContentLengthLong
        var disconnected = false

        override fun getOutputStream() = object : OutputStream() {
            override fun write(b: Int) { bytes++; if (capture) body.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { bytes += len; if (capture) body.write(b, off, len) }
        }
        override fun getResponseCode() = status
        override fun getInputStream() = payload.byteInputStream()
        override fun getErrorStream() = payload.byteInputStream()
        override fun getHeaderField(name: String) = if (name == "ETag") etag else null
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun connect() = Unit
    }
}
