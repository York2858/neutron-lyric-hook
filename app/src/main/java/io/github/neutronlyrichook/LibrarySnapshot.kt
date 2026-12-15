package io.github.neutronlyrichook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

// Neutron uses its own SQLite build. Never let Android SQLite reset the WAL
// index (-shm) mapped by that build. Open only a private copy of the DB + WAL.
internal object LibrarySnapshot {
    @Volatile private var cache: File? = null
    private var current: SQLiteDatabase? = null
    private var key: Stamp? = null

    private val retired = mutableListOf<SQLiteDatabase>()
    private var scanning = false
    private var externalWritePending = false
    private val deferredWrites = linkedMapOf<Pair<Int, Long>, () -> Unit>()

    // Freeze the last complete view until Neutron finishes its batch. In
    // particular, don't publish a source while its rows are being rebuilt.
    @Synchronized
    fun beginScan() {
        scanning = true
    }

    @Synchronized
    fun endScan(forceRefresh: Boolean = true) {
        scanning = false
        if (forceRefresh || externalWritePending) key = null
        externalWritePending = false
        val pending = deferredWrites.values.toList()
        deferredWrites.clear()
        pending.forEach { it() }
    }

    @Synchronized
    fun invalidate() {
        if (scanning) externalWritePending = true else key = null
    }

    private fun copyFileFast(src: File, dst: File) {
        FileInputStream(src).channel.use { input ->
            FileOutputStream(dst).channel.use { output ->
                val total = input.size()
                var pos = 0L
                while (pos < total) {
                    val n = input.transferTo(pos, total - pos, output)
                    if (n <= 0L) break
                    pos += n
                }
            }
        }
    }

    // A queue drag is the one remaining direct database write. Keep only
    // the latest order per playlist if the user moves several songs.
    @Synchronized
    fun persistOrder(type: Int, guid: Long, write: () -> Unit) {
        if (scanning) deferredWrites[type to guid] = write else write()
    }

    fun init(context: Context) {
        cache = File(context.cacheDir, "nlh-library")
    }

    private data class Stamp(val source: File, val bytes: Long, val time: Long, val walBytes: Long, val walTime: Long)

    @Synchronized
    fun open(source: File, afterSourceRefresh: Boolean = false): SQLiteDatabase {
        val root = cache ?: throw IOException("Library cache not initialized")
        val wal = File(source.path + "-wal")
        fun stamp() = Stamp(source, source.length(), source.lastModified(), wal.length(), wal.lastModified())
        val previous = current
        retired.removeAll { db ->
            if (db.isOpen) false else {
                SQLiteDatabase.deleteDatabase(File(db.path))
                true
            }
        }
        if (!afterSourceRefresh && previous != null && previous.isOpen &&
            (if (scanning) key?.source == source else key == stamp())) {
            previous.acquireReference()
            return previous
        }
        if (scanning && !afterSourceRefresh) throw IOException("No pre-scan snapshot for this library")
        if (!root.isDirectory && !root.mkdirs()) throw IOException("Cannot create library cache")
        if (previous == null) root.listFiles()?.filter { it.name.startsWith("snapshot-") }?.forEach { it.delete() }
        repeat(3) {
            val before = stamp()
            val copy = File.createTempFile("snapshot-", ".db", root)
            var fresh: SQLiteDatabase? = null
            try {
                copyFileFast(source, copy)
                if (before.walBytes > 0) copyFileFast(wal, File(copy.path + "-wal"))
                if (before != stamp()) return@repeat
                fresh = SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READWRITE)
                fresh.rawQuery("SELECT 1 FROM plist_music_details LIMIT 1", null).use { it.moveToFirst() }
                current = fresh
                key = before
                if (previous != null) {
                    previous.close()
                    if (previous.isOpen) retired.add(previous)
                    else SQLiteDatabase.deleteDatabase(File(previous.path))
                }
                fresh.acquireReference()
                return fresh
            } finally {
                if (fresh == null || fresh !== current) {
                    fresh?.close()
                    SQLiteDatabase.deleteDatabase(copy)
                }
            }
        }
        throw IOException("Library is changing")
    }
}
