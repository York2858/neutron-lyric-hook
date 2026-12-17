package io.github.neutronlyrichook

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal data class AlbumArtistInfo(val albumArtist: String, val year: Int = 0)

/**
 * Resolves the album artist identity of a track from its own tags.
 *
 * Neutron's built-in album table is keyed by album title, so albums with the same title by
 * different artists share one album GUID. The module therefore groups tracks by album title and
 * each track's ALBUMARTIST tag (falling back to the track artist) instead of trusting the host GUID.
 */
internal object AlbumIdentity {
    private const val MAX_CACHE_ENTRIES = 4096

    private data class Cached(val stamp: String, val info: AlbumArtistInfo)

    private val cache = ConcurrentHashMap<String, Cached>()

    fun normalizeArtist(raw: String?): String = raw?.trim().orEmpty().lowercase(Locale.ROOT)

    fun albumArtistKey(albumArtist: String?, trackArtist: String?): String =
        normalizeArtist(albumArtist).ifEmpty { normalizeArtist(trackArtist) }

    /** Grouping key for tracks that belong to the same album. */
    fun groupKey(albumGuid: Long, album: String, albumArtist: String?, trackArtist: String?): String {
        val artistKey = albumArtistKey(albumArtist, trackArtist)
        return if (albumGuid != 0L) {
            "g:$albumGuid\u0000$artistKey"
        } else {
            "n:${album.trim().lowercase(Locale.ROOT)}\u0000$artistKey"
        }
    }

    fun resolve(
        guid: Long,
        filePath: String?,
        fallbackArtist: String,
        fallbackAlbumArtist: String = ""
    ): AlbumArtistInfo {
        val fallback = fallbackAlbumArtist.trim().ifEmpty { fallbackArtist.trim() }
        val pan115 = isPan115SourcePath(filePath) ||
            (guid != 0L && Pan115Runtime.loaded()?.isPan115Track(guid) == true)
        if (pan115) {
            if (guid == 0L) return AlbumArtistInfo(fallback)
            val key = "pan115:$guid"
            cache[key]?.let { return it.info }
            val meta = runCatching { Pan115Runtime.getAudioMeta(guid) }.getOrNull()
                ?: return AlbumArtistInfo(fallback)
            val info = AlbumArtistInfo(
                albumArtist = meta.albumArtist.trim()
                    .ifEmpty { meta.artist.trim() }
                    .ifEmpty { fallback },
                year = meta.year
            )
            put(key, "pan115", info)
            return info
        }
        val path = filePath?.takeIf { it.isNotBlank() && !isRemoteTrackPath(it) }
            ?: return AlbumArtistInfo(fallback)
        val file = File(path)
        if (!file.isFile || !file.canRead()) return AlbumArtistInfo(fallback)
        val stamp = "${file.length()}:${file.lastModified()}"
        val key = "local:$path"
        cache[key]?.takeIf { it.stamp == stamp }?.let { return it.info }
        val parsed = runCatching { readLocalAlbumInfo(file) }.getOrNull()
        val info = AlbumArtistInfo(
            albumArtist = parsed?.albumArtist?.trim().orEmpty().ifEmpty { fallback },
            year = parsed?.year ?: 0
        )
        put(key, stamp, info)
        return info
    }

    private fun put(key: String, stamp: String, info: AlbumArtistInfo) {
        if (cache.size >= MAX_CACHE_ENTRIES) cache.clear()
        cache[key] = Cached(stamp, info)
    }

    private fun readLocalAlbumInfo(file: File): AlbumArtistInfo? {
        val size = file.length()
        if (size <= 0L) return null
        RandomAccessFile(file, "r").use { raf ->
            val prefixSize = minOf(size, PAN115_META_BYTES.toLong()).toInt()
            var head = ByteArray(prefixSize)
            raf.readFully(head)
            var tail: ByteArray? = null

            fun readRange(start: Long, endExclusive: Long): ByteArray {
                val safeStart = start.coerceIn(0L, size)
                val safeEnd = endExclusive.coerceIn(safeStart, size)
                val length = (safeEnd - safeStart).toInt()
                val out = ByteArray(length)
                if (length > 0) {
                    raf.seek(safeStart)
                    raf.readFully(out)
                }
                return out
            }

            when (pan115Extension(file.name)) {
                "m4a", "m4b", "alac" -> {
                    val moov = Pan115MetadataParser.mp4MoovRange(head, size)
                    if (moov != null) {
                        tail = if (moov.first < prefixSize) {
                            head.copyOfRange(moov.first.toInt(), prefixSize) + readRange(prefixSize.toLong(), moov.last + 1)
                        } else {
                            readRange(moov.first, moov.last + 1)
                        }
                    } else if (size > prefixSize && !Pan115MetadataParser.hasCompleteMoov(head)) {
                        val tailSize = minOf(size, PAN115_META_BYTES.toLong())
                        tail = readRange(size - tailSize, size)
                    }
                }
                "flac" -> {
                    val limit = minOf(size, PAN115_MAX_MOOV_BYTES.toLong())
                    while (true) {
                        val range = Pan115MetadataParser.flacMetadataRange(head, size) ?: break
                        val end = maxOf(range.last + 1, head.size * 2L).coerceAtMost(limit)
                        if (end <= head.size) break
                        val more = readRange(head.size.toLong(), end)
                        if (more.isEmpty()) break
                        head += more
                    }
                }
                "mp3" -> Pan115MetadataParser.id3v2Range(head, size)?.let { range ->
                    val end = minOf(range.last + 1 + 4096, size, PAN115_MAX_MOOV_BYTES.toLong())
                    if (end > head.size) head += readRange(head.size.toLong(), end)
                }
                "ogg", "oga", "opus" -> if (size > prefixSize) {
                    val tailSize = minOf(size, PAN115_META_BYTES.toLong())
                    tail = readRange(size - tailSize, size)
                }
            }
            val tags = Pan115MetadataParser.parse(head, file.name, size, tail).tags
            return AlbumArtistInfo(tags.albumArtist.trim(), tags.year)
        }
    }
}
