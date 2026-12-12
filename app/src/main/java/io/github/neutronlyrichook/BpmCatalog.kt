package io.github.neutronlyrichook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log

internal data class BpmFilter(val min: Int, val max: Int) {
    init { require(min in 1..max) }
    fun matches(item: LibraryBrowseItem) = !item.isGroup && item.bpm in min..max
    val label get() = if (min == max) "$min BPM" else "$min–$max BPM"
}

internal object BpmCatalog {
    const val ALL = "bpm:all"

    data class Scene(val id: String, val title: String, val range: IntRange) {
        val path = "bpm:scene:$id"
    }

    // Scenes are independent shortcuts. The same tempo can suit multiple activities.
    private val scenes = listOf(
        Scene("sleep", "睡觉", 1..70),
        Scene("study", "学习", 60..100),
        Scene("exercise", "运动", 120..180),
        Scene("work", "工作", 90..120),
        Scene("cycling", "骑车", 100..150)
    ).associateBy { it.path }

    fun scene(path: String?): Scene? = scenes[path]

    fun open(context: Context?): SQLiteDatabase {
        val file = TrackCatalog.resolveDbFile(context) ?: error("找不到中子曲库")
        return LibrarySnapshot.open(file)
    }

    // Keep mutable analysis results out of the long-lived track detail cache.
    fun values(context: Context?, guids: List<Long>): Map<Long, Int> {
        if (guids.isEmpty()) return emptyMap()
        HookEntry.readBpms(guids)?.let { values ->
            return buildMap {
                for (i in values.indices) if (values[i] > 0) put(guids[i], values[i])
            }
        }
        return runCatching {
            open(context).use { db ->
                val result = HashMap<Long, Int>()
                val sql = "SELECT guid,bpm FROM plist_music_bpm WHERE bpm > 0"
                val small = guids.size <= 900
                val where = if (small) " AND guid IN (${guids.joinToString(",") { "?" }})" else ""
                val args = if (small) Array(guids.size) { guids[it].toString() } else null
                db.rawQuery(sql + where, args).use { c ->
                    while (c.moveToNext()) result[c.getLong(0)] = c.getInt(1)
                }
                result
            }
        }.getOrDefault(emptyMap())
    }

    fun groups(counts: Map<Int, Int>): List<LibraryBrowseItem> = buildList {
        fun group(title: String, path: String, count: Int) {
            add(LibraryBrowseItem(true, title, "$count 首", browsePath = path))
        }
        group("全部歌曲", ALL, counts.values.sum())
        for (scene in scenes.values) {
            val count = counts.entries.sumOf { (bpm, n) -> if (bpm in scene.range) n else 0 }
            group(scene.title, scene.path, count)
        }
        counts[0]?.let { group("未分析", "bpm:0", it) }
    }

    fun tracksFor(path: String, ids: List<Long>, bpms: Map<Long, Int>): List<Long> {
        if (path == ALL) return ids
        val range = scene(path)?.range
            ?: path.removePrefix("bpm:").toIntOrNull()?.let { it..it }
            ?: return emptyList()
        return ids.filter { (bpms[it] ?: 0) in range }
    }

    fun ids(db: SQLiteDatabase, ordered: Boolean = false): List<Long> = buildList {
        val order = if (ordered) " ORDER BY title COLLATE NOCASE" else ""
        db.rawQuery("SELECT guid FROM plist_music_details WHERE guid<>0$order", null).use { c ->
            while (c.moveToNext()) add(c.getLong(0))
        }
    }

    fun browse(context: Context?, path: String?, current: Long): List<LibraryBrowseItem> = try {
        open(context).use { db ->
            val ids = ids(db, ordered = path != null)
            val bpms = values(context, ids)
            if (path == null) {
                groups(ids.groupingBy { bpms[it] ?: 0 }.eachCount())
            } else {
                val tracks = tracksFor(path, ids, bpms)
                val details = TrackCatalog.enrichTrackDetailsFromDb(db, tracks)
                tracks.mapNotNull { guid ->
                    val bpm = bpms[guid] ?: 0
                    val t = details[guid] ?: return@mapNotNull null
                    val id = TrackCatalog.buildTrackMediaId(0L, 6, guid, 0L) ?: return@mapNotNull null
                    LibraryBrowseItem(false, t.title, t.artist, browsePath = path, playMediaId = id, guid = guid,
                        containerType = 6, filePath = t.filePath, coverPath = t.coverPath,
                        isCurrent = guid == current, album = t.album, durationSec = t.durationSec,
                        trackNr = t.trackNr, discNr = t.discNr, fileTime = t.fileTime, bpm = bpm)
                }
            }
        }
    } catch (e: Exception) {
        Log.w("NeutronLyricHook", "BPM browse failed", e)
        emptyList()
    }
}
