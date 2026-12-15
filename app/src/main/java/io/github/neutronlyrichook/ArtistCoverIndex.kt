package io.github.neutronlyrichook

import android.os.SystemClock
import java.io.File
import java.util.Locale

internal object ArtistCoverIndex {
    const val DEFAULT_DIR = "/storage/emulated/0/Music/艺术家封面"
    private const val CACHE_TTL_MS = 60_000L
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
    private val ILLEGAL_FILENAME_CHARS = Regex("""[\\/:*?"<>|]""")
    private val MULTI_SPACE = Regex("""\s+""")
    private val COLLAB_SPLITTER = Regex("""\s*(?:&|/|、|;|,)\s*|\s+(?:feat\.?|ft\.?|featuring|×|x)\s+""", RegexOption.IGNORE_CASE)

    internal class Snapshot(
        val loadedAtMs: Long,
        private val exact: Map<String, String>,
        private val lower: Map<String, String>,
        private val sanitized: Map<String, String>
    ) {
        fun resolve(artistName: String?): String? {
            val trimmed = artistName?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            lookupSingle(trimmed)?.let { return it }
            val primary = COLLAB_SPLITTER.split(trimmed, limit = 2).firstOrNull()?.trim().orEmpty()
            if (primary.isNotEmpty() && primary != trimmed) {
                lookupSingle(primary)?.let { return it }
            }
            return null
        }

        private fun lookupSingle(name: String): String? {
            exact[name]?.let { return it }
            val folded = name.lowercase(Locale.ROOT)
            lower[folded]?.let { return it }
            val norm = normalizeKey(name)
            if (norm.isNotEmpty()) {
                sanitized[norm]?.let { return it }
            }
            return null
        }
    }

    private val lock = Any()
    @Volatile private var cached: Snapshot? = null

    fun invalidate() {
        synchronized(lock) {
            cached = null
        }
    }

    fun findCoverPath(artistName: String?): String? {
        val trimmed = artistName?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return getOrLoadSnapshot().resolve(trimmed)
    }

    internal fun buildSnapshotFromDirectory(dir: File, loadedAtMs: Long = 0L): Snapshot {
        val files = dir.listFiles()?.filter { it.isFile } ?: emptyList()
        return buildSnapshotFromFiles(files, loadedAtMs)
    }

    internal fun buildSnapshotFromFiles(files: List<File>, loadedAtMs: Long = 0L): Snapshot {
        if (files.isEmpty()) return Snapshot(loadedAtMs, emptyMap(), emptyMap(), emptyMap())
        val exact = HashMap<String, String>(files.size * 2)
        val lower = HashMap<String, String>(files.size * 2)
        val sanitized = HashMap<String, String>(files.size * 2)
        // Sort deterministically so base names like "Artist.jpg" are preferred over "Artist_1.jpg" or uppercase ext duplicates.
        val sorted = files.sortedBy { it.name.lowercase(Locale.ROOT) }
        for (file in sorted) {
            val ext = file.extension.lowercase(Locale.ROOT)
            if (ext !in IMAGE_EXTENSIONS) continue
            val stem = file.nameWithoutExtension.trim()
            if (stem.isEmpty()) continue
            val path = file.absolutePath
            exact.putIfAbsent(stem, path)
            lower.putIfAbsent(stem.lowercase(Locale.ROOT), path)
            val norm = normalizeKey(stem)
            if (norm.isNotEmpty()) sanitized.putIfAbsent(norm, path)
        }
        return Snapshot(loadedAtMs, exact, lower, sanitized)
    }

    internal fun normalizeKey(raw: String): String {
        val replaced = ILLEGAL_FILENAME_CHARS.replace(raw.trim(), " ")
        return MULTI_SPACE.replace(replaced.replace('_', ' '), " ").trim().lowercase(Locale.ROOT)
    }

    private fun getOrLoadSnapshot(): Snapshot {
        val now = SystemClock.elapsedRealtime()
        val existing = cached
        if (existing != null && (now - existing.loadedAtMs) < CACHE_TTL_MS) {
            return existing
        }
        synchronized(lock) {
            val recheck = cached
            val recheckNow = SystemClock.elapsedRealtime()
            if (recheck != null && (recheckNow - recheck.loadedAtMs) < CACHE_TTL_MS) {
                return recheck
            }
            return buildSnapshotFromDirectory(File(DEFAULT_DIR), recheckNow).also { cached = it }
        }
    }
}
