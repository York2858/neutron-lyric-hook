package io.github.neutronlyrichook

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes

internal data class TrackStamp(val size: Long, val modified: Long) {
    fun needsReload(previous: TrackStamp?, catalogSeconds: Long): Boolean =
        if (previous != null) this != previous else modified / 1000 != catalogSeconds
}

internal object MetadataRefresh {
    data class Result(val checked: Int = 0, val updated: Int = 0, val failed: Int = 0, val incomplete: Boolean = false)

    private fun read(index: AtomicFile): MutableMap<Long, TrackStamp> = try {
        DataInputStream(index.openRead().buffered()).use { input ->
            val count = input.readInt()
            if (count < 0 || index.baseFile.length() != 4L + 24L * count) throw IOException("Invalid file index")
            HashMap<Long, TrackStamp>(count).apply {
                repeat(count) { put(input.readLong(), TrackStamp(input.readLong(), input.readLong())) }
            }
        }
    } catch (_: IOException) {
        hashMapOf()
    }

    private fun save(index: AtomicFile, stamps: Map<Long, TrackStamp>) {
        val stream = index.startWrite()
        try {
            val output = DataOutputStream(stream.buffered())
            output.writeInt(stamps.size)
            for ((guid, stamp) in stamps) {
                output.writeLong(guid)
                output.writeLong(stamp.size)
                output.writeLong(stamp.modified)
            }
            output.flush()
            index.finishWrite(stream)
        } catch (error: Exception) {
            index.failWrite(stream)
            throw error
        }
    }

    fun refresh(
        context: Context?,
        sources: List<LibraryScanSource>,
        incremental: Boolean,
        onProgress: (Result) -> Unit
    ): Result {
        var checked = 0
        var updated = 0
        var failed = 0
        return try {
            val local = sources.filter { source -> source.roots.any { it.path.startsWith('/') } }
            if (local.isEmpty()) return Result()
            val file = TrackCatalog.resolveDbFile(context) ?: return Result(incomplete = true)
            val root = File(requireNotNull(context).cacheDir, "nlh-tags-v1-${file.path.hashCode()}")
            fun index(source: LibraryScanSource) = AtomicFile(File(root, "${source.guid}.bin"))
            if (!incremental) {
                local.forEach { index(it).delete() }
                return Result()
            }
            LibrarySnapshot.open(file, afterSourceRefresh = true).use { db ->
                val sql = """
                    SELECT m.guid, d.path, m.filename, m.filetime
                    FROM plist_music p JOIN plist_music_details m ON m.guid = p.guid
                    JOIN plist_directory d ON d.guid = m.loc
                    WHERE p.plist = ? AND COALESCE(m.cue, 0) = 0 AND m.guid != 0
                """.trimIndent()
                val processed = HashMap<Long, TrackStamp>()
                for (source in local) {
                    val cache = index(source)
                    val old = read(cache)
                    val next = HashMap<Long, TrackStamp>(old.size)
                    val roots = source.roots.map { it.path.trimEnd('/') + "/" }
                    db.rawQuery(sql, arrayOf(source.guid.toString())).use { cursor ->
                        while (cursor.moveToNext()) {
                            val guid = cursor.getLong(0)
                            val directory = cursor.getString(1) ?: continue
                            val name = cursor.getString(2) ?: continue
                            if (!directory.startsWith('/') || '/' in name || name.isBlank() ||
                                name == "." || name == ".." || "/../" in "$directory/") continue
                            val track = File(directory, name)
                            if (roots.none { track.path.startsWith(it) }) continue
                            checked++
                            if (checked % 512 == 0) onProgress(Result(checked, updated, failed))
                            val previous = old[guid]
                            val stamp = try {
                                val attrs = Files.readAttributes(track.toPath(), BasicFileAttributes::class.java)
                                if (attrs.isRegularFile && attrs.size() > 0L)
                                    TrackStamp(attrs.size(), attrs.lastModifiedTime().toMillis()) else null
                            } catch (_: IOException) {
                                null
                            } catch (_: SecurityException) {
                                null
                            }
                            if (stamp == null) {
                                failed++
                                if (previous != null) next[guid] = previous
                                continue
                            }
                            if (stamp.needsReload(previous, cursor.getLong(3)) && processed[guid] != stamp) {
                                if (!HookEntry.reloadMetadata(source.guid, guid, track.path, stamp)) {
                                    failed++
                                    if (previous != null) next[guid] = previous
                                    continue
                                }
                                processed[guid] = stamp
                                updated++
                                if (updated % 8 == 0) onProgress(Result(checked, updated, failed))
                            }
                            next[guid] = stamp
                        }
                    }
                    if (next != old) save(cache, next)
                }
            }
            Result(checked, updated, failed)
        } catch (error: Exception) {
            Log.w("NeutronLyricHook", "Metadata refresh incomplete", error)
            Result(checked, updated, failed, incomplete = true)
        }
    }
}
