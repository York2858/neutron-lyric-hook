package io.github.neutronlyrichook

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal class Pan115IndexDb(context: Context) : SQLiteOpenHelper(
    context, File(context.noBackupFilesDir, "nlh-pan115-index.db").absolutePath, null, 3
) {
    // Do not enable WAL on this private index DB: keeping an Android SQLite WAL/-shm
    // mapping open during Neutron's native startup causes APPRunOneFrame() to return -1.
    override fun onConfigure(db: SQLiteDatabase) {
        db.disableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE pan115_sources (
              id INTEGER PRIMARY KEY, account_id TEXT NOT NULL, root_cid TEXT NOT NULL UNIQUE,
              name TEXT NOT NULL, removing INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE pan115_dirs (
              source_id INTEGER NOT NULL, cid TEXT NOT NULL, route_path TEXT NOT NULL,
              guid INTEGER NOT NULL, parent INTEGER NOT NULL, dirty INTEGER NOT NULL, deleted INTEGER NOT NULL,
              name TEXT NOT NULL DEFAULT '',
              PRIMARY KEY (source_id, cid)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE pan115_files (
              source_id INTEGER NOT NULL, fid TEXT NOT NULL, cid TEXT NOT NULL, route_path TEXT NOT NULL,
              guid INTEGER NOT NULL, dir_guid INTEGER NOT NULL, name TEXT NOT NULL, pick_code TEXT NOT NULL,
              size INTEGER NOT NULL, modified INTEGER NOT NULL, sha1 TEXT NOT NULL,
              metadata TEXT NOT NULL, meta_enriched INTEGER NOT NULL, dirty INTEGER NOT NULL, deleted INTEGER NOT NULL,
              enrich_state INTEGER NOT NULL DEFAULT 0,
              PRIMARY KEY (source_id, fid)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX pan115_files_route ON pan115_files(route_path, deleted)")
        db.execSQL("CREATE INDEX pan115_files_guid ON pan115_files(guid, deleted)")
        db.execSQL("CREATE INDEX pan115_dirs_guid ON pan115_dirs(guid, deleted)")
        db.execSQL("""
            CREATE TABLE pan115_upload_items (
              id INTEGER PRIMARY KEY, account_id TEXT NOT NULL, root_cid TEXT NOT NULL,
              uri TEXT NOT NULL, name TEXT NOT NULL, dirs TEXT NOT NULL, size INTEGER NOT NULL,
              skip_existing INTEGER NOT NULL, state TEXT NOT NULL, error TEXT NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX pan115_upload_state ON pan115_upload_items(account_id, state, id)")
        createLyricsTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // SQLiteOpenHelper runs the upgrade and version bump in one transaction.
        if (oldVersion < 2) createLyricsTable(db)
        if (oldVersion >= 3) return
        addColumnIfMissing(db, "pan115_dirs", "name", "TEXT NOT NULL DEFAULT ''")
        addColumnIfMissing(db, "pan115_files", "enrich_state", "INTEGER NOT NULL DEFAULT 0")
        db.rawQuery("""
            SELECT d.rowid,d.cid,d.route_path,s.root_cid,s.name FROM pan115_dirs d
            JOIN pan115_sources s ON s.id=d.source_id WHERE d.name=''
        """.trimIndent(), null).use { c ->
            while (c.moveToNext()) {
                val name = if (c.getString(1) == c.getString(3)) c.getString(4)
                    else pan115DecodeSegment(c.getString(2).substringAfterLast('/'))
                db.execSQL("UPDATE pan115_dirs SET name=? WHERE rowid=?", arrayOf(name, c.getLong(0)))
            }
        }
        db.rawQuery("""
            SELECT f.rowid,f.metadata,s.name,f.cid=s.root_cid,f.meta_enriched FROM pan115_files f
            JOIN pan115_sources s ON s.id=f.source_id WHERE f.enrich_state=0 AND (f.meta_enriched=1 OR f.cid=s.root_cid)
        """.trimIndent(), null).use { c ->
            while (c.moveToNext()) {
                val tags = runCatching { JSONObject(c.getString(1)) }.getOrNull()
                val sourceName = c.getString(2)
                val wasEnriched = c.getInt(4) != 0
                if (wasEnriched) {
                    val state = if (tags == null) PAN115_UNENRICHED else pan115LegacyEnrichState(
                        tags.optString("artist"), tags.optString("album"), tags.optLong("duration"), sourceName
                    )
                    db.execSQL("UPDATE pan115_files SET meta_enriched=?,enrich_state=? WHERE rowid=?",
                        arrayOf<Any>((state != PAN115_UNENRICHED).asInt, state, c.getLong(0)))
                }
                if (c.getInt(3) != 0 && tags != null && tags.optString("album") == sourceName) {
                    db.execSQL("UPDATE pan115_files SET metadata=?,dirty=1 WHERE rowid=?",
                        arrayOf<Any>(tags.put("album", "").toString(), c.getLong(0)))
                }
            }
        }
    }

    private fun addColumnIfMissing(db: SQLiteDatabase, table: String, column: String, definition: String) {
        val exists = db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            generateSequence { if (c.moveToNext()) c.getString(1) else null }.any { it == column }
        }
        if (!exists) db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
    }

    private fun createLyricsTable(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS pan115_lyrics (
              source_id INTEGER NOT NULL, fid TEXT NOT NULL, cid TEXT NOT NULL,
              stem_key TEXT NOT NULL, name TEXT NOT NULL, ext TEXT NOT NULL,
              pick_code TEXT NOT NULL, size INTEGER NOT NULL, modified INTEGER NOT NULL,
              PRIMARY KEY (source_id, fid)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS pan115_lyrics_lookup ON pan115_lyrics(source_id, cid, stem_key)")
    }

    fun sources(includeRemoving: Boolean = false): List<Pan115SourceRecord> =
        query("SELECT id,account_id,root_cid,name FROM pan115_sources" +
            (if (includeRemoving) "" else " WHERE removing=0") + " ORDER BY id", ::source)

    fun isRemoving(id: Int) = query("SELECT removing FROM pan115_sources WHERE id=?", { it.getInt(0) != 0 }, id)
        .firstOrNull() == true

    fun addSource(source: Pan115SourceRecord, root: Pan115DirRecord) = transaction { db ->
        db.insertOrThrow("pan115_sources", null, ContentValues().apply {
            put("id", source.id)
            put("account_id", source.accountId)
            put("root_cid", source.rootCid)
            put("name", source.name)
        })
        putDir(db, root)
    }

    fun renameSource(source: Pan115SourceRecord) = transaction { db ->
        db.execSQL("UPDATE pan115_sources SET name=? WHERE id=?", arrayOf<Any>(source.name, source.id))
        db.execSQL("UPDATE pan115_dirs SET name=? WHERE source_id=? AND cid=?",
            arrayOf<Any>(source.name, source.id, source.rootCid))
    }

    fun stageRemoval(id: Int) = transaction { db ->
        db.execSQL("UPDATE pan115_sources SET removing=1 WHERE id=?", arrayOf(id))
        for (table in listOf("pan115_dirs", "pan115_files")) {
            db.execSQL("UPDATE $table SET deleted=1,dirty=1 WHERE source_id=?", arrayOf(id))
        }
    }

    fun finishRemoval(id: Int) = transaction { db ->
        for (table in listOf("pan115_sources", "pan115_dirs", "pan115_files", "pan115_lyrics")) {
            db.delete(table, if (table == "pan115_sources") "id=?" else "source_id=?", arrayOf(id.toString()))
        }
    }

    fun replaceLyricsForDirs(
        source: Int,
        scannedCids: Collection<String>,
        removedCids: Collection<String>,
        lyrics: Collection<Pan115LyricRecord>
    ) = transaction { db ->
        for (cid in scannedCids) {
            db.delete("pan115_lyrics", "source_id=? AND cid=?", arrayOf(source.toString(), cid))
        }
        for (cid in removedCids) {
            db.delete("pan115_lyrics", "source_id=? AND cid=?", arrayOf(source.toString(), cid))
        }
        for (item in lyrics) putLyric(db, item)
    }

    fun upsertLyric(record: Pan115LyricRecord) = transaction { db ->
        db.delete("pan115_lyrics", "source_id=? AND cid=? AND name=?", arrayOf(record.sourceId.toString(), record.cid, record.name))
        putLyric(db, record)
    }

    fun lyricsForTrack(source: Int, cid: String, stemKey: String): List<Pan115LyricRecord> =
        query(
            "SELECT source_id,fid,cid,stem_key,name,ext,pick_code,size,modified FROM pan115_lyrics WHERE source_id=? AND cid=? AND stem_key=?",
            ::lyric, source, cid, stemKey
        )

    private fun putLyric(db: SQLiteDatabase, record: Pan115LyricRecord) {
        db.insertWithOnConflict("pan115_lyrics", null, ContentValues().apply {
            put("source_id", record.sourceId)
            put("fid", record.fileId)
            put("cid", record.cid)
            put("stem_key", record.stemKey)
            put("name", record.name)
            put("ext", record.ext)
            put("pick_code", record.pickCode)
            put("size", record.size)
            put("modified", record.modified)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun lyric(c: Cursor) = Pan115LyricRecord(
        c.getInt(0), c.getString(1), c.getString(2), c.getString(3),
        c.getString(4), c.getString(5), c.getString(6), c.getLong(7), c.getLong(8)
    )

    fun dirs(source: Int, includeDeleted: Boolean = false) =
        query(dirSelect + " WHERE source_id=?" + if (includeDeleted) "" else " AND deleted=0", ::dir, source)
    fun allDirNames(): Map<Long, String> = query(
        "SELECT guid,name FROM pan115_dirs WHERE deleted=0 AND name<>''", { it.getLong(0) to it.getString(1) }
    ).toMap()
    fun dir(source: Int, cid: String, includeDeleted: Boolean = false) =
        query(dirSelect + " WHERE source_id=? AND cid=?" + if (includeDeleted) "" else " AND deleted=0",
            ::dir, source, cid).firstOrNull()
    fun files(source: Int) = query("$fileSelect WHERE source_id=? AND deleted=0", ::file, source)
    fun allTrackGuids(): List<Long> = query("SELECT DISTINCT guid FROM pan115_files WHERE deleted=0", { it.getLong(0) })
    fun fileByGuid(guid: Long) =
        query("$fileSelect WHERE guid=? AND deleted=0 LIMIT 1", ::file, guid).firstOrNull()
    fun hasActiveGuid(guid: Long) = query("SELECT 1 FROM pan115_files WHERE guid=? AND deleted=0 LIMIT 1",
        { it.getInt(0) }, guid).isNotEmpty()
    fun hasActiveGuid(source: Int, guid: Long) =
        query("SELECT 1 FROM pan115_files WHERE source_id=? AND guid=? AND deleted=0 LIMIT 1",
            { it.getInt(0) }, source, guid).isNotEmpty()

    fun findRoute(route: String, account: String?): Pan115FileRecord? {
        if (account == null) return null
        return query("$fileSelect WHERE route_path=? AND deleted=0 AND source_id IN " +
            "(SELECT id FROM pan115_sources WHERE account_id=? AND removing=0) LIMIT 1", ::file, route, account)
            .firstOrNull()
    }

    fun stageScan(
        source: Int, dirs: Collection<Pan115DirRecord>, files: Collection<Pan115FileRecord>,
        removedCids: Collection<String>, removedFiles: Collection<String>
    ) = transaction { db ->
        for (dir in dirs) putDir(db, dir)
        for (file in files) putFile(db, file)
        for (cid in removedCids) db.execSQL("UPDATE pan115_dirs SET deleted=1,dirty=1 WHERE source_id=? AND cid=?",
            arrayOf<Any>(source, cid))
        for (id in removedFiles) db.execSQL("UPDATE pan115_files SET deleted=1,dirty=1 WHERE source_id=? AND fid=?",
            arrayOf<Any>(source, id))
    }

    fun stageEnriched(record: Pan115FileRecord) = transaction { putFile(it, record) }

    private fun putDir(db: SQLiteDatabase, dir: Pan115DirRecord) {
        val id = db.insertWithOnConflict("pan115_dirs", null, ContentValues().apply {
            put("source_id", dir.sourceId)
            put("cid", dir.cid)
            put("route_path", dir.route)
            put("guid", dir.guid)
            put("parent", dir.parent)
            put("name", dir.name)
            put("dirty", 1)
            put("deleted", 0)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        check(id != -1L)
    }

    private fun putFile(db: SQLiteDatabase, record: Pan115FileRecord) {
        val metadata = record.metadata
        val tags = JSONObject().put("title", metadata.title).put("artist", metadata.artist).put("album", metadata.album)
            .put("albumArtist", metadata.albumArtist).put("composer", metadata.composer).put("genre", metadata.genre)
            .put("year", metadata.year).put("disc", metadata.disc).put("track", metadata.track)
            .put("duration", metadata.durationMs).put("codec", metadata.codec).put("channels", metadata.channels)
            .put("bits", metadata.bits).put("rate", metadata.sampleRate)
        val id = db.insertWithOnConflict("pan115_files", null, ContentValues().apply {
            put("source_id", record.sourceId)
            put("fid", record.fileId)
            put("cid", record.cid)
            put("route_path", record.route)
            put("guid", record.guid)
            put("dir_guid", record.dirGuid)
            put("name", record.name)
            put("pick_code", record.pickCode)
            put("size", record.size)
            put("modified", record.modified)
            put("sha1", record.sha1)
            put("metadata", tags.toString())
            put("meta_enriched", if (record.enriched) 1 else 0)
            put("enrich_state", record.enrichState)
            put("dirty", 1)
            put("deleted", 0)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        check(id != -1L)
    }

    fun pendingDirs(source: Int, deleted: Boolean, limit: Int) =
        query("$dirSelect WHERE source_id=? AND deleted=? AND dirty=1 ORDER BY length(route_path) " +
            (if (deleted) "DESC" else "ASC") + " LIMIT ?", ::dir, source, deleted.asInt, limit)
    fun pendingFiles(source: Int, deleted: Boolean, limit: Int) =
        query("$fileSelect WHERE source_id=? AND deleted=? AND dirty=1 LIMIT ?",
            ::file, source, deleted.asInt, limit)

    fun acknowledgeDirs(rows: List<Pan115DirRecord>, deleted: Boolean) =
        acknowledge("pan115_dirs", "cid", rows.map { it.sourceId to it.cid }, deleted)
    fun acknowledgeFiles(rows: List<Pan115FileRecord>, deleted: Boolean) =
        acknowledge("pan115_files", "fid", rows.map { it.sourceId to it.fileId }, deleted)

    private fun acknowledge(table: String, column: String, keys: List<Pair<Int, String>>, deleted: Boolean) =
        transaction { db ->
            for ((source, key) in keys) {
                val args = arrayOf<Any>(source, key)
                if (deleted) db.execSQL("DELETE FROM $table WHERE source_id=? AND $column=?", args)
                else db.execSQL("UPDATE $table SET dirty=0 WHERE source_id=? AND $column=?", args)
            }
        }

    fun addUploads(items: List<Pan115UploadItem>) = transaction { db ->
        for (item in items) db.insertOrThrow("pan115_upload_items", null, ContentValues().apply {
            put("account_id", item.accountId)
            put("root_cid", item.rootCid)
            put("uri", item.uri)
            put("name", item.name)
            put("dirs", JSONArray(item.directories).toString())
            put("size", item.size)
            put("skip_existing", item.skipExisting.asInt)
            put("state", item.state.name)
            put("error", "")
        })
    }

    fun uploads(account: String, states: Set<Pan115UploadState>): List<Pan115UploadItem> {
        if (states.isEmpty()) return emptyList()
        val stateFilter = states.joinToString(",") { "'${it.name}'" }
        return query("SELECT id,account_id,root_cid,uri,name,dirs,size,skip_existing,state,error " +
            "FROM pan115_upload_items WHERE account_id=? AND state IN ($stateFilter) ORDER BY id", ::upload, account)
    }

    fun setUploadState(id: Long, state: Pan115UploadState, error: String = "") {
        writableDatabase.execSQL("UPDATE pan115_upload_items SET state=?,error=? WHERE id=?", arrayOf<Any>(state.name, error, id))
    }

    fun recoverUploads() {
        writableDatabase.execSQL("UPDATE pan115_upload_items SET state='FAILED',error='上传中断' WHERE state='RUNNING'")
    }

    fun pruneUploads(account: String) {
        writableDatabase.execSQL("DELETE FROM pan115_upload_items WHERE account_id=? AND state IN ('DONE','SKIPPED')",
            arrayOf(account))
    }

    private fun <T> query(sql: String, map: (Cursor) -> T, vararg args: Any): List<T> =
        readableDatabase.rawQuery(sql, args.map(Any::toString).toTypedArray()).use { cursor ->
            buildList { while (cursor.moveToNext()) add(map(cursor)) }
        }

    private fun transaction(action: (SQLiteDatabase) -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            action(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun source(c: Cursor) = Pan115SourceRecord(c.getInt(0), c.getString(1), c.getString(2), c.getString(3))
    private fun dir(c: Cursor) = Pan115DirRecord(
        c.getInt(0), c.getString(1), c.getString(2), c.getLong(3), c.getLong(4), c.getString(5)
    )
    private fun file(c: Cursor): Pan115FileRecord {
        val tags = runCatching { JSONObject(c.getString(11)) }.getOrElse { JSONObject() }
        val metadata = Pan115Metadata(tags.optString("title"), tags.optString("artist"), tags.optString("album"),
            tags.optString("albumArtist"), tags.optString("composer"), tags.optString("genre"),
            tags.optInt("year"), tags.optInt("disc"), tags.optInt("track"), tags.optLong("duration"),
            tags.optString("codec"), tags.optInt("channels"), tags.optInt("bits"), tags.optInt("rate"))
        return Pan115FileRecord(c.getInt(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4), c.getLong(5),
            c.getString(6), c.getString(7), c.getLong(8), c.getLong(9), c.getString(10), metadata,
            c.getInt(12) != 0, c.getInt(13))
    }

    private fun upload(c: Cursor): Pan115UploadItem {
        val dirs = JSONArray(c.getString(5))
        return Pan115UploadItem(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4),
            List(dirs.length(), dirs::getString), c.getLong(6), c.getInt(7) != 0,
            Pan115UploadState.valueOf(c.getString(8)), c.getString(9))
    }

    private val Boolean.asInt get() = if (this) 1 else 0

    private companion object {
        const val dirSelect = "SELECT source_id,cid,route_path,guid,parent,name FROM pan115_dirs"
        const val fileSelect = "SELECT source_id,fid,cid,route_path,guid,dir_guid,name,pick_code,size,modified,sha1," +
            "metadata,meta_enriched,enrich_state FROM pan115_files"
    }
}
