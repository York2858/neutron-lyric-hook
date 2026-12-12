package io.github.neutronlyrichook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

import io.github.neutronlyrichook.TrackCatalog.enrichTrackDetailsFromDb
import io.github.neutronlyrichook.TrackCatalog.resolveDbFile

internal object NeutronLibraryBrowser {
    private const val TAG = "NeutronLyricHook"

    internal val PGUID_REGEX = Regex("""PGUID:(-?\d+)""")
    internal val PTYPE_REGEX = Regex("""PTYPE:(-?\d+)""")
    internal val EGUID_REGEX = Regex("""EGUID:(-?\d+)""")
    internal val TYPE_REGEX = Regex("""\bTYPE:(-?\d+)""")
    internal val GUID_REGEX = Regex("""\bGUID:(-?\d+)""")

    fun browseTabRoot(
        mpCls: Class<*>,
        context: Context?,
        tab: QueueTab,
        currentGuid: Long
    ): List<LibraryBrowseItem> {
        return when (tab) {
            QueueTab.MOST_PLAYED -> browseMostPlayed(context, currentGuid)
            QueueTab.PLAYLISTS -> {
                val folders = browseMlibPath(mpCls, context, "TOP:8,ITR:0,POS:0|", currentGuid)
                val playlists = browseMlibPath(mpCls, context, "TOP:0,ITR:0,POS:0|", currentGuid)
                    .filterNot { it.isGroup && it.containerType == 20 }
                val merged = LinkedHashMap<String, LibraryBrowseItem>(folders.size + playlists.size)
                for (item in folders) {
                    val key = if (item.isGroup) item.browsePath else item.playMediaId
                    if (key.isNotBlank()) merged[key] = item
                }
                for (item in playlists) {
                    val key = if (item.isGroup) item.browsePath else item.playMediaId
                    if (key.isNotBlank() && !merged.containsKey(key)) merged[key] = item
                }
                if (merged.isNotEmpty()) {
                    merged.values.toList()
                } else {
                    browseMlibPath(mpCls, context, "TOP:13,ITR:0,POS:0|", currentGuid)
                }
            }
            QueueTab.RATINGS -> {
                browseMlibPath(mpCls, context, "TOP:10,ITR:0,POS:0|", currentGuid).map { item ->
                    if (item.isGroup && item.containerType == 11) {
                        val stars = item.containerGuid.toInt().coerceIn(0, 5)
                        val starLabel = if (stars in 1..5) {
                            "${"★".repeat(stars)}${"☆".repeat(5 - stars)} ($stars 星)"
                        } else if (item.title.isNotBlank()) {
                            item.title
                        } else {
                            "未评分"
                        }
                        item.copy(title = starLabel)
                    } else item
                }
            }
            QueueTab.ARTISTS -> browseMlibPath(mpCls, context, "TOP:1,ITR:0,POS:0|", currentGuid)
            QueueTab.GENRES -> browseMlibPath(mpCls, context, "TOP:4,ITR:0,POS:0|", currentGuid)
            QueueTab.ALBUMS -> browseMlibPath(mpCls, context, "TOP:3,ITR:0,POS:0|", currentGuid)
            else -> emptyList()
        }
    }

    private fun browseMostPlayed(context: Context?, currentGuid: Long): List<LibraryBrowseItem> {
        val dbFile = resolveDbFile(context) ?: return emptyList()
        return runCatching {
            LibrarySnapshot.open(dbFile).use { db ->
                val counts = linkedMapOf<Long, Long>()
                db.rawQuery(
                    "SELECT guid, times_play FROM plist_most_played WHERE times_play > 0 ORDER BY times_play DESC",
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        counts.putIfAbsent(cursor.getLong(0), cursor.getLong(1))
                    }
                }
                val details = enrichTrackDetailsFromDb(db, counts.keys.toList())
                mostPlayedItems(counts, details, currentGuid)
            }
        }.onFailure {
            XposedBridge.log("$TAG: browseMostPlayed failed: ${it.message}")
        }.getOrDefault(emptyList())
    }

    internal fun mostPlayedItems(
        counts: Map<Long, Long>,
        details: Map<Long, QueueTrackItem>,
        currentGuid: Long
    ): List<LibraryBrowseItem> = counts.mapNotNull { (guid, count) ->
        val track = details[guid] ?: return@mapNotNull null
        if (TrackCatalog.isPlaceholderTrackMeta(track.title, track.artist, track.filePath)) return@mapNotNull null
        val mediaId = TrackCatalog.buildTrackMediaId(0L, 27, guid, 0L) ?: return@mapNotNull null
        LibraryBrowseItem(
            isGroup = false,
            title = track.title,
            subtitle = track.artist,
            album = track.album,
            playCount = count,
            playMediaId = mediaId,
            guid = guid,
            containerType = 27,
            filePath = track.filePath,
            coverPath = track.coverPath,
            isCurrent = guid == currentGuid,
            durationSec = track.durationSec,
            trackNr = track.trackNr,
            discNr = track.discNr,
            fileTime = track.fileTime
        )
    }

    fun browseMlibPath(
        mpCls: Class<*>,
        context: Context?,
        parentPath: String,
        currentGuid: Long
    ): List<LibraryBrowseItem> {
        val rawArr = runCatching {
            XposedHelpers.callStaticMethod(mpCls, "APPMlibTreeLeaf", parentPath, "browse") as? Array<*>
        }.onFailure {
            XposedBridge.log("$TAG: APPMlibTreeLeaf browse($parentPath) failed: ${it.message}")
        }.getOrNull() ?: return emptyList()

        val draft = ArrayList<LibraryBrowseItem>(rawArr.size)
        val leafGuids = ArrayList<Long>()
        val parentPType = PTYPE_REGEX.find(parentPath)?.groupValues?.get(1)?.toIntOrNull()
            ?: TYPE_REGEX.find(parentPath)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val parentPGuid = PGUID_REGEX.find(parentPath)?.groupValues?.get(1)?.toLongOrNull()
            ?: GUID_REGEX.find(parentPath)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

        for (raw in rawArr) {
            if (raw == null) continue
            val isGroup = runCatching { XposedHelpers.getBooleanField(raw, "group") }.getOrDefault(false)
            val id = runCatching { XposedHelpers.getObjectField(raw, "id") as? String }.getOrNull().orEmpty()
            val title = runCatching { XposedHelpers.getObjectField(raw, "title") as? String }.getOrNull().orEmpty()
            val subtitle = runCatching { XposedHelpers.getObjectField(raw, "subtitle") as? String }.getOrNull().orEmpty()
            val icon = runCatching { XposedHelpers.getObjectField(raw, "icon") as? String }.getOrNull()
            if (id.isBlank()) continue

            if (isGroup) {
                val childPath = if (parentPath.endsWith("|")) "$parentPath$id" else "$parentPath;$id"
                val cType = TYPE_REGEX.find(id)?.groupValues?.get(1)?.toIntOrNull()
                    ?: PTYPE_REGEX.find(id)?.groupValues?.get(1)?.toIntOrNull() ?: parentPType
                val cGuid = GUID_REGEX.find(id)?.groupValues?.get(1)?.toLongOrNull()
                    ?: PGUID_REGEX.find(id)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                draft.add(
                    LibraryBrowseItem(
                        isGroup = true,
                        title = title.ifBlank { subtitle.ifBlank { id } },
                        subtitle = subtitle,
                        browsePath = childPath,
                        containerType = cType,
                        containerGuid = cGuid,
                        iconPath = icon
                    )
                )
            } else {
                val eGuid = EGUID_REGEX.find(id)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val pType = PTYPE_REGEX.find(id)?.groupValues?.get(1)?.toIntOrNull() ?: parentPType
                val pGuid = PGUID_REGEX.find(id)?.groupValues?.get(1)?.toLongOrNull() ?: parentPGuid
                val playId = "$id!$parentPath"
                if (eGuid != 0L) leafGuids.add(eGuid)
                draft.add(
                    LibraryBrowseItem(
                        isGroup = false,
                        title = title.ifBlank { "Unknown Track" },
                        subtitle = subtitle,
                        playMediaId = playId,
                        guid = eGuid,
                        containerType = pType,
                        containerGuid = pGuid,
                        iconPath = icon,
                        isCurrent = (eGuid != 0L && eGuid == currentGuid)
                    )
                )
            }
        }

        val detailMap = if (leafGuids.isNotEmpty()) {
            val dbFile = resolveDbFile(context)
            if (dbFile != null) {
                runCatching {
                    LibrarySnapshot.open(dbFile).use { db ->
                        enrichTrackDetailsFromDb(db, leafGuids)
                    }
                }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
        } else {
            emptyMap()
        }

        for (index in draft.indices) {
            val item = draft[index]
            if (item.isGroup) continue
            val details = detailMap[item.guid]
            val artist = details?.artist?.takeIf {
                it.isNotBlank() && !it.equals("Unknown Artist", ignoreCase = true)
            }
            val album = details?.album?.takeIf(String::isNotBlank)
            val fallback = if (artist == null || album == null) sanitizeRawTrackSubtitle(item.subtitle) else null
            draft[index] = if (details != null) {
                item.copy(
                    title = details.title.ifBlank { item.title },
                    subtitle = artist ?: fallback?.first.orEmpty().ifBlank { details.artist },
                    filePath = details.filePath,
                    coverPath = details.coverPath,
                    album = album ?: fallback?.second.orEmpty(),
                    durationSec = details.durationSec,
                    trackNr = details.trackNr,
                    discNr = details.discNr,
                    fileTime = details.fileTime
                )
            } else {
                item.copy(subtitle = fallback?.first.orEmpty(), album = item.album.ifBlank { fallback?.second.orEmpty() })
            }
        }
        return draft
    }

    internal fun sanitizeRawTrackSubtitle(raw: String): Pair<String, String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "" to ""
        val prefixRegex = Regex("""^\s*\d+(?:\s*/\s*\d+)?\s*[-–—.]\s*""")
        val hadLeadingIndex = prefixRegex.containsMatchIn(trimmed)
        val cleaned = trimmed.replaceFirst(prefixRegex, "").trim()
        if (cleaned.isEmpty()) return "" to ""

        val spacedParts = cleaned.split(Regex("""\s+[-–—]\s+"""))
        if (spacedParts.size >= 2) {
            val artist = spacedParts[0].trim()
            val album = spacedParts.drop(1).joinToString(" - ").trim()
            return artist to album
        }
        if (hadLeadingIndex && cleaned.contains('-')) {
            val tightParts = cleaned.split('-', limit = 2)
            if (tightParts.size == 2) {
                return tightParts[0].trim() to tightParts[1].trim()
            }
        }
        return cleaned to ""
    }

    internal fun formatTrackSubtitle(artist: String, album: String): String {
        val cleanArtist = artist.trim().takeUnless { it.equals("Unknown Artist", ignoreCase = true) }.orEmpty()
        val cleanAlbum = album.trim()
        return when {
            cleanArtist.isNotEmpty() && cleanAlbum.isNotEmpty() && !cleanAlbum.equals(cleanArtist, ignoreCase = true) ->
                "$cleanArtist · $cleanAlbum"
            cleanArtist.isNotEmpty() -> cleanArtist
            cleanAlbum.isNotEmpty() -> cleanAlbum
            else -> "Unknown Artist"
        }
    }
}
