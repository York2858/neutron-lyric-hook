package io.github.neutronlyrichook

import android.content.Context
import java.util.Locale

internal fun pan115SqlQuote(value: String) = "'" + value.replace("\u0000", "").replace("'", "''") + "'"

internal fun pan115Fnv64(value: String): Long {
    var hash = -3750763034362895579L
    for (byte in value.toByteArray()) {
        hash = (hash xor (byte.toLong() and 255)) * 1099511628211L
    }
    return if (hash == 0L) 1L else hash
}

internal class Pan115LibraryWriter(
    private val context: Context,
    private val db: Pan115IndexDb,
    private val prefix: () -> String
) {
    fun nextSourceId(): Int {
        val source = TrackCatalog.resolveDbFile(context) ?: throw Pan115Exception(Pan115Problem.HOST_DATABASE)
        LibrarySnapshot.invalidate()
        val maxHost = try {
            LibrarySnapshot.open(source).use { copy ->
                copy.rawQuery("SELECT COALESCE(MAX(guid),0) FROM plist WHERE guid BETWEEN 1 AND 2147483647", null)
                    .use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            }
        } catch (_: Exception) {
            throw Pan115Exception(Pan115Problem.HOST_DATABASE)
        }
        val next = maxOf(maxHost, db.sources(true).maxOfOrNull { it.id.toLong() } ?: 0L) + 1
        if (next > Int.MAX_VALUE) throw Pan115Exception(Pan115Problem.HOST_DATABASE)
        return next.toInt()
    }

    fun pathGuid(route: String): Long = hash(prefix() + route)

    fun apply(source: Pan115SourceRecord): Boolean {
        val removing = db.isRemoving(source.id)
        val rootRoute = "r/${source.rootCid}"
        val root = db.dir(source.id, source.rootCid, includeDeleted = removing)
        var changed = false
        if (!removing) {
            val rootGuid = root?.guid ?: pathGuid(rootRoute)
            val sourceGuard = "SELECT 1 FROM plist_directory_top_level WHERE plist=${source.id} AND guid=$rootGuid " +
                "AND path=${pan115SqlQuote(prefix() + rootRoute)}"
            val name = pan115SqlQuote(source.name)
            val path = pan115SqlQuote(prefix() + rootRoute)
            batch(listOf(
                "INSERT INTO plist(guid,name,data) SELECT ${source.id},$name," +
                    "'AutoRefresh:0;Ignore:0;IgnoreUser:0;MetaFilename:0' WHERE NOT EXISTS ($sourceGuard)",
                "INSERT OR IGNORE INTO plist_directory(guid,parent,path) VALUES ($rootGuid,$rootGuid,$path)",
                "INSERT OR IGNORE INTO plist_directory_top_level(guid,plist,path) VALUES ($rootGuid,${source.id},$path)",
                "UPDATE plist SET name=$name WHERE guid=${source.id} AND name<>$name AND EXISTS ($sourceGuard)"
            ))
        }
        while (true) {
            val dirs = db.pendingDirs(source.id, false, 150)
            if (dirs.isEmpty()) break
            batch(dirs.map { dir ->
                "INSERT OR REPLACE INTO plist_directory(guid,parent,path) VALUES " +
                    "(${dir.guid},${dir.parent},${pan115SqlQuote(prefix() + dir.route)})"
            })
            db.acknowledgeDirs(dirs, false)
            changed = true
        }
        val prunePlayed = RecentlyAddedPruner.isEnabled(context)
        val sql = Pan115TrackSql(::hash, prunePlayed) { guid ->
            prunePlayed && RecentlyAddedPruner.isRecordedPlayed(context, guid)
        }
        while (true) {
            val files = db.pendingFiles(source.id, false, 150)
            if (files.isEmpty()) break
            batch(files.flatMap(sql::upsert))
            db.acknowledgeFiles(files, false)
            changed = true
        }
        while (true) {
            val files = db.pendingFiles(source.id, true, 150)
            if (files.isEmpty()) break
            batch(files.filterNot { db.hasActiveGuid(source.id, it.guid) }.flatMap { sql.remove(it.guid, source.id) })
            db.acknowledgeFiles(files, true)
            changed = true
        }
        if (removing && root != null) {
            val rootGuard = "plist=${source.id} AND guid=${root.guid} AND path=${pan115SqlQuote(prefix() + root.route)}"
            batch(listOf(
                "DELETE FROM plist WHERE guid=${source.id} AND EXISTS " +
                    "(SELECT 1 FROM plist_directory_top_level WHERE $rootGuard) " +
                    "AND NOT EXISTS (SELECT 1 FROM plist_music WHERE plist=${source.id})",
                "DELETE FROM plist_directory_top_level WHERE $rootGuard"
            ))
        }
        while (true) {
            val dirs = db.pendingDirs(source.id, true, 150)
            if (dirs.isEmpty()) break
            batch(dirs.map { dir ->
                "DELETE FROM plist_directory WHERE guid=${dir.guid} AND " +
                    "NOT EXISTS (SELECT 1 FROM plist_music_details WHERE loc=${dir.guid}) AND " +
                    "NOT EXISTS (SELECT 1 FROM plist_directory WHERE parent=${dir.guid} AND guid<>${dir.guid}) AND " +
                    "NOT EXISTS (SELECT 1 FROM plist_directory_top_level WHERE guid=${dir.guid})"
            })
            db.acknowledgeDirs(dirs, true)
            changed = true
        }
        if (removing) db.finishRemoval(source.id)
        return changed || removing
    }

    fun migratePort(secret: String, port: Int) {
        val next = "http://127.0.0.1:$port/p115/$secret/"
        val from = (47115..47135).filter { it != port }.map { "http://127.0.0.1:$it/p115/$secret/" }
        batch(listOf("plist_directory", "plist_directory_top_level").flatMap { table ->
            from.map { old ->
                "UPDATE $table SET path=REPLACE(path,${pan115SqlQuote(old)},${pan115SqlQuote(next)}) " +
                    "WHERE substr(path,1,${old.length})=${pan115SqlQuote(old)}"
            }
        })
    }

    private fun batch(statements: List<String>) {
        if (statements.isNotEmpty() && !HookEntry.execHostSqlBatch(statements)) {
            throw Pan115Exception(Pan115Problem.HOST_DATABASE)
        }
    }

    private fun hash(value: String) = HookEntry.hashNeutronPath(value).takeIf { it != 0L } ?: pan115Fnv64(value)
}

internal class Pan115TrackSql(
    private val hash: (String) -> Long,
    private val preventPlayedBackflow: Boolean = false,
    private val isRecordedPlayed: (Long) -> Boolean = { false }
) {
    fun upsert(file: Pan115FileRecord): List<String> {
        val tags = file.metadata
        val artist = hash(tags.artist)
        val albumArtistName = tags.albumArtist.ifBlank { tags.artist }
        val albumArtist = hash(albumArtistName)
        val albumKey = listOf(albumArtistName, tags.album, tags.year.takeIf { it > 0 }?.toString().orEmpty())
            .joinToString("\u001F")
        val album = hash(albumKey)
        val composer = hash(tags.composer)
        val guid = file.guid
        val name = pan115SqlQuote(file.route.substringAfterLast('/'))
        val title = pan115SqlQuote(tags.title)
        val formatUid = pan115SqlQuote(tags.formatUid)
        val format = pan115SqlQuote(tags.format)
        val genreName = tags.genre.ifBlank { "None" }
        val genreId = if (genreName == "None") 563740693L else (hash(genreName.lowercase(Locale.ROOT)) and 0xffffffff)
            .takeIf { it != 0L } ?: 1
        val genre = "(SELECT guid FROM plist_genre WHERE name=${pan115SqlQuote(genreName)} ORDER BY guid LIMIT 1)"
        val timestamp = (file.modified / 1000).coerceAtLeast(0)
        return buildList {
            fun entity(table: String, id: Long, value: String) {
                add("INSERT OR IGNORE INTO $table(guid,name) VALUES ($id,${pan115SqlQuote(value)})")
            }
            entity("plist_artist", artist, tags.artist)
            if (albumArtist != artist) entity("plist_artist", albumArtist, albumArtistName)
            entity("plist_composer", composer, tags.composer)
            add("INSERT OR IGNORE INTO plist_genre(guid,name) SELECT $genreId,${pan115SqlQuote(genreName)} " +
                "WHERE NOT EXISTS (SELECT 1 FROM plist_genre WHERE name=${pan115SqlQuote(genreName)})")
            add("INSERT OR IGNORE INTO plist_album(guid,name,artist) VALUES ($album,${pan115SqlQuote(tags.album)},$albumArtist)")
            add("INSERT OR IGNORE INTO plist_album_artist(guid,artist) VALUES ($album,$artist)")
            if (albumArtist != artist) add("INSERT OR IGNORE INTO plist_album_artist(guid,artist) VALUES ($album,$albumArtist)")
            add("INSERT OR IGNORE INTO plist_album_composer(guid,composer) VALUES ($album,$composer)")
            add("INSERT OR IGNORE INTO plist_music(guid,plist) VALUES ($guid,${file.sourceId})")
            add("INSERT OR REPLACE INTO plist_music_details(" +
                "guid,loc,filename,format_uid,format,duration,artist,album,genre,cue,track_nr,title,disc_nr,composer,filetime) VALUES " +
                "($guid,${file.dirGuid},$name,$formatUid,$format,${tags.durationMs},$artist,$album," +
                "COALESCE($genre,$genreId),0,${tags.track},$title,${tags.disc},$composer,$timestamp)")
            if (!preventPlayedBackflow || !isRecordedPlayed(guid)) {
                add(RecentlyAddedPruneSql.buildPan115InsertSql(guid, System.currentTimeMillis() / 1000, preventPlayedBackflow))
            }
        }
    }

    fun remove(guid: Long, source: Int): List<String> {
        val notReferenced = "NOT EXISTS (SELECT 1 FROM plist_music WHERE guid=$guid) AND " +
            "NOT EXISTS (SELECT 1 FROM plist_queue_music_v2 WHERE music=$guid)"
        return listOf(
            "DELETE FROM plist_music WHERE guid=$guid AND plist=$source",
            "DELETE FROM plist_music_details WHERE guid=$guid AND $notReferenced",
            "DELETE FROM plist_recently_added WHERE guid=$guid AND $notReferenced"
        )
    }
}
