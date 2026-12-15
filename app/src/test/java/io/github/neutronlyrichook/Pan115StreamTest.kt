package io.github.neutronlyrichook

import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Pan115StreamTest {
    private val secret = "exampleSecret_-1234567"
    private val name = "中文 #?+%.flac"
    private val route = "r/7/album/" + pan115RouteSegment(name)
    private val entry = Pan115FileRecord(1, "8", "9", route, 15, 16, name, "cloud1", 5, 0, "",
        Pan115Metadata())

    @Test fun urlPathsPreserveAuthorityAndSpecialCharacters() {
        val root = "http://127.0.0.1:47115/p115/$secret/r/7/album/"
        val encoded = pan115EncodeSegment(name)
        assertEquals("http://127.0.0.1:47115/p115/$secret/$route", TrackCatalog.joinNormalizedPath(root, encoded))
        assertEquals("/music/track.flac", TrackCatalog.joinNormalizedPath("/music/", "track.flac"))
        assertTrue(isRemoteTrackPath(root))
        assertTrue(isRemoteTrackPath("smb://server/album"))
        assertFalse(isRemoteTrackPath("/music/smb:/album"))
        assertTrue(LibraryScanSource(1, "", listOf(LibraryScanSource.Root(3, root))).isPan115)
        assertEquals(name, pan115DisplayName(encoded))
        assertEquals("a+b", pan115DecodePath("a+b"))
        assertEquals("%ZZ", pan115DecodePath("%ZZ"))
        assertEquals("%2E%2E", pan115RouteSegment(".."))
        assertFalse(isPan115Audio("video.mp4"))
        assertTrue(isPan115Audio("song.M4A"))
    }

    @Test fun requestLineAcceptsRawSpacesAndChoosesExactBeforeDecodedOrQueryStripped() {
        val raw = "/p115/$secret/r/7/album/$name"
        val line = Pan115StreamProtocol.requestLine("GET $raw HTTP/1.1")
        assertEquals(raw, line?.target)
        assertTrue(route in Pan115StreamProtocol.routes(raw, secret))
        assertEquals(route, Pan115StreamProtocol.routes("/p115/$secret/$route?extra=1", secret)
            .first { it == route })
        assertEquals(route, Pan115StreamProtocol.routes("/p115/$secret/" + route.replace("%", "%25"), secret)[1])
        assertTrue(Pan115StreamProtocol.routes("/p115/wrong/$route", secret).isEmpty())
        assertNull(Pan115StreamProtocol.requestLine("GET /test FTP/1.0"))
        assertFalse(Pan115StreamProtocol.firstByte(206, "bytes 12-100/200"))
        assertTrue(Pan115StreamProtocol.firstByte(206, "bytes 0-100/200"))
        assertNull(Pan115StreamProtocol.redirect(URI("https://origin.example/a"), "http://origin.example/b"))
        assertEquals(URI("https://origin.example/b"),
            Pan115StreamProtocol.redirect(URI("https://origin.example/a"), "/b"))
    }

    @Test fun headUsesIndexAndWrongSecretReturns404WithoutCloudRequest() {
        val cloud = AtomicInteger()
        val client = client { _, _, _ -> cloud.incrementAndGet(); Pan115HttpResponse(500, "") }
        Pan115StreamServer.bind(0, secret, ::find, client, onPrefix = { _, _ -> }).use { proxy ->
            proxy.start()
            val response = request(proxy.port, "HEAD /p115/$secret/$route HTTP/1.1")
            assertTrue(response.startsWith("HTTP/1.1 200"))
            assertTrue(response.contains("Content-Length: 5\r\n"))
            assertTrue(response.contains("Content-Type: audio/flac\r\n"))
            assertTrue(response.endsWith("\r\n\r\n"))
            assertTrue(request(proxy.port, "HEAD /p115/Wrong/$route HTTP/1.1").startsWith("HTTP/1.1 404"))
            assertEquals(0, cloud.get())
        }
    }

    @Test fun getForwardsRangeAndAgentAcrossRedirectAndRefreshesExpiredCachedLinkOnce() {
        val cloud = AtomicInteger()
        val seen = mutableListOf<TestConnection>()
        val sniffed = CountDownLatch(1)
        val client = client { uri, body, type ->
            assertEquals("/open/ufile/downurl", uri.path)
            assertTrue(type!!.startsWith("multipart/form-data; boundary="))
            assertTrue(body!!.decodeToString().contains("name=\"pick_code\"\r\n\r\ncloud1\r\n"))
            Pan115HttpResponse(200, if (cloud.incrementAndGet() == 1) "initial" else "replacement")
        }
        Pan115StreamServer.bind(0, secret, ::find, client, openConnection = { uri ->
            val next = when (uri.path) {
                "/initial" -> if (seen.any { it.url.path == "/initial" }) TestConnection(uri, 403)
                    else TestConnection(uri, 302, mapOf("Location" to "/redirect"))
                "/redirect" -> TestConnection(uri, 206,
                    mapOf("Content-Range" to "bytes 0-4/5", "Content-Length" to "5"), "audio")
                else -> TestConnection(uri, 206, mapOf("Content-Range" to "bytes 2-4/5", "Content-Length" to "3"), "dio")
            }
            seen.add(next)
            next
        }) { file, bytes ->
            assertEquals(entry.guid, file.guid)
            assertEquals("audio", bytes.decodeToString())
            sniffed.countDown()
        }.use { proxy ->
            proxy.start()
            val first = request(proxy.port, "GET /p115/$secret/$route HTTP/1.1", "Range: bytes=0-")
            assertTrue(first.startsWith("HTTP/1.1 206"))
            assertTrue(first.endsWith("audio"))
            assertTrue(sniffed.await(2, SECONDS))
            val second = request(proxy.port, "GET /p115/$secret/$route HTTP/1.1", "Range: bytes=2-")
            assertTrue(second.contains("Content-Range: bytes 2-4/5"))
            assertTrue(second.endsWith("dio"))
            assertEquals(2, cloud.get())
            assertEquals(listOf("/initial", "/redirect", "/initial", "/replacement"), seen.map { it.url.path })
            assertEquals(listOf("bytes=0-", "bytes=0-", "bytes=2-", "bytes=2-"), seen.map { it.getRequestProperty("Range") })
            assertTrue(seen.all { !it.instanceFollowRedirects && it.getRequestProperty("User-Agent") == PAN115_USER_AGENT &&
                it.getRequestProperty("Accept-Encoding") == "identity" && it.disconnected })
        }
    }

    @Test fun metadataRangeFetchReusesLinkEvenWhenFlacPrefixAlreadyHasDuration() {
        fun block(type: Int, bytes: ByteArray) = ByteBuffer.allocate(4 + bytes.size)
            .putInt((type shl 24) or bytes.size).put(bytes).array()
        val info = ByteBuffer.allocate(34).putLong(10, (44100L shl 44) or (1L shl 41) or (15L shl 36) or 88200L)
        val artist = "ARTIST=Real singer".toByteArray()
        val tags = ByteBuffer.allocate(12 + artist.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0).putInt(1).putInt(artist.size).put(artist).array()
        val bytes = "fLaC".toByteArray() + block(0, info.array()) + block(6, ByteArray(600 * 1024)) + block(0x84, tags)
        val file = entry.copy(size = bytes.size.toLong())
        val prefix = bytes.copyOf(PAN115_META_BYTES)
        assertEquals(2000L, Pan115MetadataParser.parse(prefix, file.name, file.size).tags.durationMs)

        val lookups = AtomicInteger()
        val connection = client { _, _, _ -> lookups.incrementAndGet(); Pan115HttpResponse(200, "tags") }
        val ranges = mutableListOf<LongRange>()
        Pan115StreamServer.bind(0, secret, ::find, connection, openConnection = { uri ->
            object : HttpURLConnection(uri.toURL()) {
                private val range: LongRange get() {
                    val bounds = getRequestProperty("Range").removePrefix("bytes=").split('-')
                    return bounds[0].toLong()..bounds[1].toLong()
                }
                override fun getResponseCode() = 206
                override fun getHeaderField(name: String) = if (name == "Content-Range") {
                    "bytes ${range.first}-${range.last}/${bytes.size}"
                } else null
                override fun getInputStream(): ByteArrayInputStream {
                    val selected = range
                    ranges.add(selected)
                    return ByteArrayInputStream(bytes, selected.first.toInt(), (selected.last - selected.first + 1).toInt())
                }
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun connect() = Unit
            }
        }, onPrefix = { _, _ -> }).use { proxy ->
            val parsed = proxy.readTags(file, "11", Pan115Cancellation())
            assertEquals("Real singer", parsed.tags.artist)
            assertEquals(2000L, parsed.tags.durationMs)
            assertEquals(1, lookups.get())
            assertEquals(0L until PAN115_META_BYTES.toLong(), ranges.first())
            assertTrue(ranges.size > 1)
            assertTrue(ranges.zipWithNext().all { (before, after) -> before.last + 1 == after.first })
            assertEquals(bytes.lastIndex.toLong(), ranges.last().last)
        }
    }

    private fun find(path: String, account: String) = entry.takeIf { it.route == path && account == "11" }

    private fun client(transport: (URI, ByteArray?, String?) -> Pan115HttpResponse): Pan115Client {
        val store = Pan115MemorySession(Pan115Session(Pan115Account("11", "Test"), Pan115Tokens("token", "refresh", null)))
        return Pan115Client(store, Pan115RequestQueue(normalSpacing = 0),
            Pan115HttpTransport { uri, _, body, type, _, _ -> transport(uri, body, type) },
            parseResponse = {
                pan115Success(pan115Fixture("8" to pan115Fixture("pick_code" to "cloud1",
                    "url" to pan115Fixture("url" to "https://cdn.example/$it"))))
            })
    }

    private fun request(port: Int, line: String, header: String = ""): String = Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 3000
        val message = line + "\r\n" + (if (header.isEmpty()) "" else "$header\r\n") + "\r\n"
        socket.getOutputStream().write(message.toByteArray())
        socket.getInputStream().bufferedReader().readText()
    }

    private class TestConnection(
        uri: URI, val status: Int, val headers: Map<String, String> = emptyMap(), val body: String = ""
    ) : HttpURLConnection(uri.toURL()) {
        var disconnected = false
        override fun getResponseCode() = status
        override fun getHeaderField(name: String) = headers[name]
        override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun connect() = Unit
    }
}
