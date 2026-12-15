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
    fun needsReload(previous: TrackStamp?, catalogSeconds: Long, previousWholeSecOnly: Boolean = false): Boolean =
        when {
            previous == null -> modified / 1000 != catalogSeconds
            previousWholeSecOnly -> size != previous.size || (modified / 1000) * 1000 != previous.modified
            else -> this != previous
        }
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

    private fun savePacked(index: AtomicFile, packed: LongArray) {
        val count = packed.size / 3
        val stream = index.startWrite()
        try {
            val output = DataOutputStream(stream.buffered())
            output.writeInt(count)
            var i = 0
            while (i + 2 < packed.size) {
                output.writeLong(packed[i])
                output.writeLong(packed[i + 1])
                output.writeLong(packed[i + 2])
                i += 3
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
            val hash = file.path.hashCode()
            val rootV2 = File(requireNotNull(context).cacheDir, "nlh-tags-v2-$hash")
            val rootV1 = File(context.cacheDir, "nlh-tags-v1-$hash")
            fun indexV2(source: LibraryScanSource) = AtomicFile(File(rootV2, "${source.guid}.bin"))
            fun indexV1(source: LibraryScanSource) = AtomicFile(File(rootV1, "${source.guid}.bin"))
            if (!incremental) {
                local.forEach {
                    indexV2(it).delete()
                    indexV1(it).delete()
                }
                return Result()
            }

            // Fast native path: queries Neutron's live SQLite directly (zero DB+WAL copy),
            // stats in parallel across worker threads, decodes changed files in parallel,
            // and commits metadata updates in 64-track SQLite transactions.
            val processedGuids = HashSet<Long>()
            val remainingFallback = ArrayList<LibraryScanSource>()
            for (source in local) {
                val cacheV2 = indexV2(source)
                val cacheV1 = indexV1(source)
                val hasV2 = cacheV2.baseFile.isFile
                val old = if (hasV2) read(cacheV2) else read(cacheV1)
                val wholeSecOnly = !hasV2 && old.isNotEmpty()
                val roots = source.roots.filter { it.path.startsWith('/') }.map { it.path.trimEnd('/') + "/" }
                val prevGuids = LongArray(old.size)
                val prevSizes = LongArray(old.size)
                val prevMods = LongArray(old.size)
                var idx = 0
                for ((g, s) in old) {
                    prevGuids[idx] = g
                    prevSizes[idx] = s.size
                    prevMods[idx] = s.modified
                    idx++
                }
                val skipArr = if (processedGuids.isEmpty()) LongArray(0) else processedGuids.toLongArray()
                val baseChecked = checked
                val baseUpdated = updated
                val baseFailed = failed
                val nativeRes = HookEntry.refreshSourceMetadata(
                    source = source.guid,
                    roots = roots,
                    prevGuids = prevGuids,
                    prevSizes = prevSizes,
                    prevModifieds = prevMods,
                    prevWholeSecOnly = wholeSecOnly,
                    skipGuids = skipArr
                ) { c, u, f ->
                    onProgress(Result(baseChecked + c, baseUpdated + u, baseFailed + f))
                }
                if (nativeRes == null) {
                    remainingFallback.add(source)
                    continue
                }
                checked += nativeRes.checked
                updated += nativeRes.updated
                failed += nativeRes.failed
                if (nativeRes.cacheChanged) {
                    savePacked(cacheV2, nativeRes.packedStamps)
                    if (cacheV1.baseFile.isFile) cacheV1.delete()
                }
                if (nativeRes.updated > 0 && nativeRes.packedStamps.isNotEmpty()) {
                    var i = 0
                    while (i + 2 < nativeRes.packedStamps.size) {
                        val g = nativeRes.packedStamps[i]
                        val s = nativeRes.packedStamps[i + 1]
                        val m = nativeRes.packedStamps[i + 2]
                        val prev = old[g]
                        if (prev == null || prev.size != s || prev.modified != m) {
                            processedGuids.add(g)
                        }
                        i += 3
                    }
                }
            }

            if (remainingFallback.isEmpty()) {
                return Result(checked, updated, failed)
            }

            LibrarySnapshot.open(file, afterSourceRefresh = true).use { db ->
                val sql = """
                    SELECT m.guid, d.path, m.filename, m.filetime
                    FROM plist_music p JOIN plist_music_details m ON m.guid = p.guid
                    JOIN plist_directory d ON d.guid = m.loc
                    WHERE p.plist = ? AND COALESCE(m.cue, 0) = 0 AND m.guid != 0
                """.trimIndent()
                val processed = HashMap<Long, TrackStamp>()
                for (source in remainingFallback) {
                    val cache = indexV2(source)
                    val cacheV1 = indexV1(source)
                    val hasV2 = cache.baseFile.isFile
                    val old = if (hasV2) read(cache) else read(cacheV1)
                    val wholeSecOnly = !hasV2 && old.isNotEmpty()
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
                            if (stamp.needsReload(previous, cursor.getLong(3), wholeSecOnly) &&
                                guid !in processedGuids && processed[guid] != stamp) {
                                if (!HookEntry.reloadMetadata(source.guid, guid, track.path, stamp)) {
                                    failed++
                                    if (previous != null) next[guid] = previous
                                    continue
                                }
                                processed[guid] = stamp
                                processedGuids.add(guid)
                                updated++
                                if (updated % 8 == 0) onProgress(Result(checked, updated, failed))
                            }
                            next[guid] = stamp
                        }
                    }
                    if (wholeSecOnly || next != old) {
                        save(cache, next)
                        if (cacheV1.baseFile.isFile) cacheV1.delete()
                    }
                }
            }
            Result(checked, updated, failed)
        } catch (error: Exception) {
            Log.w("NeutronLyricHook", "Metadata refresh incomplete", error)
            Result(checked, updated, failed, incomplete = true)
        }
    }
}
