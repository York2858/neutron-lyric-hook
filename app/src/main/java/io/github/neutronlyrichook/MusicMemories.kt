package io.github.neutronlyrichook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal enum class MemoryCategory(val label: String) {
    ARTIST("最爱艺术家"), SONG("最爱歌曲"), ALBUM("最爱专辑")
}

internal data class MemoryRank(
    val name: String,
    val subtitle: String,
    val duration: Long,
    val track: QueueTrackItem,
    val albumGuid: Long = 0L,
    val inLibrary: Boolean = false,
)

internal data class MusicMemoryMonth(
    val firstMonth: YearMonth,
    val total: Long,
    val rankings: Map<MemoryCategory, List<MemoryRank>>,
)

internal object MusicMemories {
    private const val CHECKPOINT_MS = 5_000L

    // A missed series of checkpoints cannot establish that playback continued during the gap.
    internal fun observedPlaybackDuration(elapsedMs: Long): Long =
        if (elapsedMs > CHECKPOINT_MS * 3) CHECKPOINT_MS else elapsedMs.coerceAtLeast(0L)

    internal fun usableLabel(value: String?): String? =
        value?.trim()?.takeUnless { it.isEmpty() || isRemoteTrackPath(it) }

    private data class Track(val guid: Long, val title: String, val artist: String, val album: String) {
        val key: String get() = if (guid != 0L) guid.toString() else "$title\u0000$artist\u0000$album"

        fun isPlayable(): Boolean {
            if (TrackCatalog.isPlaceholderTrackMeta(title, artist)) return false
            // Neutron reports library scan progress through the same playback callback.
            if (!artist.equals("Neutron Music Player", ignoreCase = true)) return true
            return album !in setOf("正在进行的任务", "正在進行的工作", "Ongoing tasks", "Ongoing Tasks") &&
                !title.contains("正在扫描") && !title.contains("正在掃描") &&
                !title.contains("scanning", ignoreCase = true)
        }
    }

    private data class Segment(val track: Track, val wallTime: Long, val elapsed: Long, val zone: ZoneId)
    private data class RecordedTrack(val track: Track, val duration: Long)
    private data class Album(val guid: Long, val title: String, val artist: String)

    private val writer = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "NLH-MusicMemories").apply { isDaemon = true }
    }
    private var active: Segment? = null
    private var checkpoint: ScheduledFuture<*>? = null
    @Volatile private var database: Store? = null

    @Synchronized
    fun observe(context: Context, snapshot: PlaybackSnapshot?) {
        val track = snapshot?.takeIf { it.isPlaying }
            ?.let { Track(it.guid, it.title.trim(), it.artist.trim(), it.album.trim()) }
            ?.takeIf(Track::isPlayable)
        val zone = ZoneId.systemDefault()
        val previous = active
        if (previous?.track == track && (track == null || previous?.zone == zone)) return
        val now = SystemClock.elapsedRealtime()
        val wallTime = System.currentTimeMillis()
        val store = store(context)
        if (previous != null) writer.execute { flush(store, previous, now) }
        active = track?.let { Segment(it, wallTime, now, zone) }
        if (track == null) {
            checkpoint?.cancel(false)
            checkpoint = null
        } else if (checkpoint == null) {
            checkpoint = writer.scheduleWithFixedDelay({ checkpoint(store) }, CHECKPOINT_MS, CHECKPOINT_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun checkpoint(store: Store) {
        val (previous, now) = synchronized(this) {
            val playing = active ?: return
            val elapsed = SystemClock.elapsedRealtime()
            active = playing.copy(wallTime = System.currentTimeMillis(), elapsed = elapsed, zone = ZoneId.systemDefault())
            playing to elapsed
        }
        flush(store, previous, now)
    }

    private fun flush(store: Store, segment: Segment, now: Long) {
        val duration = observedPlaybackDuration(now - segment.elapsed)
        if (duration == 0L) return
        runCatching {
            store.record(segment.track, segment.wallTime, duration, segment.zone)
        }.onFailure { Log.e("NeutronLyricHook", "Unable to store listening time", it) }
    }

    fun load(context: Context, month: YearMonth): MusicMemoryMonth {
        val store = store(context)
        writer.submit { checkpoint(store) }.get()
        val recorded = store.tracks(month).filter { it.track.isPlayable() }
        val guids = recorded.map { it.track.guid }.filter { it != 0L }.distinct()
        val details = mutableMapOf<Long, QueueTrackItem>()
        val matched = mutableMapOf<Track, Long>()
        val albums = mutableMapOf<Long, Album>()
        val libraryLabels = mutableMapOf<Long, Track>()
        TrackCatalog.resolveDbFile(context)?.takeIf { recorded.isNotEmpty() }?.let { source ->
            runCatching {
                LibrarySnapshot.open(source).use { db ->
                    details += TrackCatalog.enrichTrackDetailsFromDb(db, guids)
                    val unmatched = recorded.map { it.track }.filterNot { it.guid in details }
                    matched += matchLibraryTracks(db, unmatched)
                    details += TrackCatalog.enrichTrackDetailsFromDb(db, matched.values.toList())
                    for (chunk in (guids + matched.values).distinct().chunked(900)) {
                        val arguments = chunk.map(Long::toString).toTypedArray()
                        val placeholders = chunk.joinToString(",") { "?" }
                        db.rawQuery(
                            """
                            SELECT t.guid, a.guid, a.name, p.name, t.title, performer.name
                            FROM plist_music_details t
                            LEFT JOIN plist_album a ON a.guid = t.album
                            LEFT JOIN plist_artist p ON p.guid = a.artist
                            LEFT JOIN plist_artist performer ON performer.guid = t.artist
                            WHERE t.guid IN ($placeholders)
                            """.trimIndent(), arguments
                        ).use { rows ->
                            while (rows.moveToNext()) {
                                val guid = rows.getLong(0)
                                val albumName = usableLabel(rows.getString(2))
                                libraryLabels[guid] = Track(
                                    guid, usableLabel(rows.getString(4)).orEmpty(),
                                    usableLabel(rows.getString(5)).orEmpty(), albumName.orEmpty()
                                )
                                if (albumName != null) albums[guid] =
                                    Album(rows.getLong(1), albumName, usableLabel(rows.getString(3)).orEmpty())
                            }
                        }
                    }
                }
            }.onFailure { Log.w("NeutronLyricHook", "Unable to enrich memories from library", it) }
        }
        val records = recorded.map { record ->
            val guid = matched[record.track] ?: return@map record
            record.copy(track = record.track.copy(guid = guid))
        }.groupBy { it.track.key }.values.map { group ->
            val ordered = group.sortedByDescending { it.duration }
            val first = ordered.first().track
            val current = libraryLabels[first.guid]
            val title = usableLabel(current?.title)?.takeUnless { TrackCatalog.isPlaceholderTrackMeta(it, current?.artist) }
            RecordedTrack(
                first.copy(
                    title = title ?: ordered.firstNotNullOfOrNull { usableLabel(it.track.title) } ?: first.title,
                    artist = usableLabel(current?.artist) ?: ordered.firstNotNullOfOrNull { usableLabel(it.track.artist) }.orEmpty(),
                    album = usableLabel(current?.album) ?: ordered.firstNotNullOfOrNull { usableLabel(it.track.album) }.orEmpty()
                ),
                group.sumOf { it.duration }
            )
        }
        fun RecordedTrack.item() = details[track.guid]
            ?: QueueTrackItem(track.guid, track.title, track.artist, track.album)
        fun List<MemoryRank>.ranked() = sortedWith(
            compareByDescending<MemoryRank> { it.duration }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                .thenBy { it.track.guid }
        )
        val artists = records.flatMap { record ->
            MediaDetailRepository.splitArtistNames(record.track.artist)
                .mapNotNull(::usableLabel)
                .distinctBy { it.filterNot(Char::isWhitespace).lowercase() }
                .map { it to record }
        }.groupBy { (name, _) -> name.filterNot(Char::isWhitespace).lowercase() }
            .values.map { group ->
                val (name, sample) = group.maxBy { it.second.duration }
                MemoryRank(name, "", group.sumOf { it.second.duration }, sample.item())
            }.ranked()
        val songs = records.map {
            MemoryRank(it.track.title, it.track.artist, it.duration, it.item(), inLibrary = it.track.guid in details)
        }.ranked()
        fun resolvedAlbumArtist(record: RecordedTrack): String {
            val track = record.track
            val detail = details[track.guid]
            val fallbackArtist = usableLabel(detail?.artist) ?: usableLabel(track.artist).orEmpty()
            return AlbumIdentity.resolve(
                guid = track.guid,
                filePath = detail?.filePath,
                fallbackArtist = fallbackArtist,
                fallbackAlbumArtist = albums[track.guid]?.artist.orEmpty()
            ).albumArtist
        }
        val releases = records.mapNotNull { record ->
            val track = record.track
            val album = albums[track.guid] ?: usableLabel(track.album)
                ?.let { Album(0L, it, track.artist) }
            album?.let { it to record }
        }.groupBy { (album, record) ->
            AlbumIdentity.groupKey(album.guid, album.title, resolvedAlbumArtist(record), record.track.artist)
        }.values.map { group ->
            val (album, sample) = group.maxBy { it.second.duration }
            val artist = resolvedAlbumArtist(sample).ifBlank { album.artist.ifBlank { sample.track.artist } }
            MemoryRank(album.title, artist, group.sumOf { it.second.duration }, sample.item(), album.guid)
        }.ranked()
        return MusicMemoryMonth(
            store.firstMonth() ?: YearMonth.now(),
            records.sumOf { it.duration },
            mapOf(MemoryCategory.ARTIST to artists, MemoryCategory.SONG to songs, MemoryCategory.ALBUM to releases)
        )
    }

    private fun matchLibraryTracks(db: SQLiteDatabase, tracks: List<Track>): Map<Track, Long> {
        if (tracks.isEmpty()) return emptyMap()
        // File-open playback can report a temporary GUID. Match the song against the library
        // only when its metadata resolves to one candidate.
        val candidates = mutableMapOf<String, MutableList<Track>>()
        for (titles in tracks.map { it.title }.distinct().chunked(900)) {
            val placeholders = titles.joinToString(",") { "?" }
            db.rawQuery(
                """
                SELECT t.guid, t.title, COALESCE(p.name, ''), COALESCE(a.name, '')
                FROM plist_music_details t
                LEFT JOIN plist_artist p ON p.guid = t.artist
                LEFT JOIN plist_album a ON a.guid = t.album
                WHERE t.title COLLATE NOCASE IN ($placeholders)
                """.trimIndent(),
                titles.toTypedArray()
            ).use { rows ->
                while (rows.moveToNext()) {
                    val candidate = Track(rows.getLong(0), rows.getString(1), rows.getString(2), rows.getString(3))
                    candidates.getOrPut(candidate.title.lowercase()) { mutableListOf() }.add(candidate)
                }
            }
        }
        return tracks.mapNotNull { track ->
            candidates[track.title.lowercase()].orEmpty().filter { candidate ->
                (track.artist.isBlank() || track.artist.filterNot(Char::isWhitespace)
                    .equals(candidate.artist.filterNot(Char::isWhitespace), ignoreCase = true)) &&
                    (track.album.isBlank() || track.album.equals(candidate.album, ignoreCase = true))
            }.singleOrNull()?.let { track to it.guid }
        }.toMap()
    }

    private fun store(context: Context): Store = database ?: synchronized(this) {
        database ?: Store(context.applicationContext).also { database = it }
    }

    private class Store(context: Context) : SQLiteOpenHelper(
        context, File(context.noBackupFilesDir, "nlh-music-memories.db").absolutePath, null, 1
    ) {
        // Match Pan115IndexDb: an Android SQLite WAL mapping interferes with Neutron's native startup.
        override fun onConfigure(db: SQLiteDatabase) {
            db.disableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE listening (
                    month TEXT NOT NULL,
                    track_key TEXT NOT NULL,
                    guid INTEGER NOT NULL,
                    title TEXT NOT NULL,
                    artist TEXT NOT NULL,
                    album TEXT NOT NULL,
                    duration INTEGER NOT NULL,
                    PRIMARY KEY (month, track_key)
                )
            """.trimIndent())
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

        fun record(track: Track, start: Long, duration: Long, zone: ZoneId) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                var cursor = start
                val end = start + duration
                while (cursor < end) {
                    val month = YearMonth.from(Instant.ofEpochMilli(cursor).atZone(zone))
                    val boundary = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
                    val next = minOf(end, boundary)
                    db.execSQL(
                        "INSERT OR IGNORE INTO listening VALUES (?, ?, ?, ?, ?, ?, 0)",
                        arrayOf<Any>(month.toString(), track.key, track.guid, track.title, track.artist, track.album)
                    )
                    db.execSQL(
                        """UPDATE listening SET duration = duration + ?, title = ?,
                           artist = COALESCE(NULLIF(?, ''), artist), album = COALESCE(NULLIF(?, ''), album)
                           WHERE month = ? AND track_key = ?""",
                        arrayOf<Any>(next - cursor, track.title, track.artist, track.album, month.toString(), track.key)
                    )
                    cursor = next
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        fun firstMonth(): YearMonth? = readableDatabase.rawQuery("SELECT MIN(month) FROM listening", null).use {
            if (it.moveToFirst() && !it.isNull(0)) YearMonth.parse(it.getString(0)) else null
        }

        fun tracks(month: YearMonth): List<RecordedTrack> = readableDatabase.rawQuery(
            "SELECT guid, title, artist, album, duration FROM listening WHERE month = ? ORDER BY track_key",
            arrayOf(month.toString())
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val track = Track(rows.getLong(0), rows.getString(1), rows.getString(2), rows.getString(3))
                    add(RecordedTrack(track, rows.getLong(4)))
                }
            }
        }
    }
}
