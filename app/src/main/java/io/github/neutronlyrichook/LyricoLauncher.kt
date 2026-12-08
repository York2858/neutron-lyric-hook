package io.github.neutronlyrichook

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import de.robv.android.xposed.XposedBridge
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Launches Lyrico (`com.lonx.lyrico`) pages matching `lyricon-source`'s `ImmersiveLyricsState`
 * (`openAlbumPage` / `openArtistPage`) and `MusicTagLauncher` (song tag editor via `MediaStore` URI).
 */
object LyricoLauncher {
    private const val TAG = "NeutronLyricHook"

    private const val LYRICO_PACKAGE = "com.lonx.lyrico"
    private const val ACTION_OPEN_PAGE = "com.lonx.lyrico.action.OPEN_PAGE"
    private const val EXTRA_OPEN_TARGET = "com.lonx.lyrico.extra.OPEN_TARGET"
    private const val EXTRA_TITLE = "com.lonx.lyrico.extra.TITLE"
    private const val EXTRA_ARTIST = "com.lonx.lyrico.extra.ARTIST"
    private const val EXTRA_ALBUM = "com.lonx.lyrico.extra.ALBUM"
    private const val OPEN_TARGET_ALBUM = "album"
    private const val OPEN_TARGET_ARTIST = "artist"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "NeutronLyricoLauncher").apply { isDaemon = true }
    }
    private val launchingSongTags = AtomicBoolean(false)

    private data class ResolvedAudio(
        val uri: Uri,
        val mime: String
    )

    fun openAlbumPage(context: Context, snapshot: PlaybackSnapshot) {
        openLyricoPage(context, OPEN_TARGET_ALBUM, snapshot)
    }

    fun openArtistPage(context: Context, snapshot: PlaybackSnapshot) {
        openLyricoPage(context, OPEN_TARGET_ARTIST, snapshot)
    }

    fun openLyricoPage(context: Context, target: String, snapshot: PlaybackSnapshot) {
        val title = snapshot.title.trim()
        val artist = snapshot.artist.trim()
        val album = snapshot.album.trim()

        val missing = when (target) {
            OPEN_TARGET_ALBUM -> when {
                album.isBlank() -> "当前歌曲没有专辑信息"
                artist.isBlank() -> "当前歌曲没有歌手信息"
                else -> null
            }
            OPEN_TARGET_ARTIST -> if (artist.isBlank()) "当前歌曲没有歌手信息" else null
            else -> null
        }
        if (missing != null) {
            showToast(context, missing)
            return
        }

        val intent = Intent(ACTION_OPEN_PAGE)
            .putExtra(EXTRA_OPEN_TARGET, target)
            .putExtra(EXTRA_TITLE, title)
            .putExtra(EXTRA_ARTIST, artist)
            .putExtra(EXTRA_ALBUM, album)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        if (!startResolvedLyrico(context, intent)) {
            showToast(context, "未找到支持该页面的 Lyrico，请先安装新版")
        }
    }

    fun openSongTags(context: Context, snapshot: PlaybackSnapshot) {
        if (!launchingSongTags.compareAndSet(false, true)) return
        val appCtx = context.applicationContext ?: context
        val guid = snapshot.guid
        val title = snapshot.title.trim()
        val artist = snapshot.artist.trim()
        val album = snapshot.album.trim()
        val durationMs = snapshot.durationMs

        ioExecutor.execute {
            try {
                val trackPath = LyricResolver.findAudioFilePathByGuid(appCtx, guid)
                val resolved = resolveAudioUri(appCtx, trackPath, title, artist, album, durationMs)
                if (resolved == null) {
                    XposedBridge.log("$TAG: openSongTags failed to resolve audio URI for guid=$guid path=$trackPath title=$title")
                    showToast(context, "未找到当前歌曲的本地音乐文件")
                    return@execute
                }

                val openIntent = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(resolved.uri, resolved.mime)
                    .apply {
                        clipData = ClipData.newRawUri(title.ifBlank { "audio" }, resolved.uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }

                mainHandler.post {
                    if (!startResolvedLyrico(context, openIntent)) {
                        showToast(context, "未找到支持所选音乐文件的 Lyrico，请先安装")
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: openSongTags exception: ${t.message}")
                showToast(context, "打开 Lyrico 失败")
            } finally {
                launchingSongTags.set(false)
            }
        }
    }

    private fun startResolvedLyrico(context: Context, baseIntent: Intent): Boolean {
        val activity = resolveLyricoActivity(context, baseIntent)
        if (activity != null) {
            val explicit = Intent(baseIntent).setComponent(ComponentName(activity.packageName, activity.name))
            try {
                context.startActivity(explicit)
                return true
            } catch (e: ActivityNotFoundException) {
                XposedBridge.log("$TAG: startResolvedLyrico ActivityNotFound: ${e.message}")
            } catch (e: SecurityException) {
                XposedBridge.log("$TAG: startResolvedLyrico SecurityException: ${e.message}")
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: startResolvedLyrico error: ${t.message}")
            }
        }

        // Package visibility fallback if queryIntentActivities returns empty
        for (pkg in arrayOf(LYRICO_PACKAGE, "$LYRICO_PACKAGE.debug")) {
            try {
                context.startActivity(Intent(baseIntent).setPackage(pkg))
                return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    @Suppress("DEPRECATION")
    private fun resolveLyricoActivity(context: Context, intent: Intent): ActivityInfo? {
        return try {
            context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                .asSequence()
                .map { it.activityInfo }
                .filter { info ->
                    val pkg = info.packageName
                    (pkg == LYRICO_PACKAGE || pkg.startsWith("$LYRICO_PACKAGE.")) &&
                        info.exported &&
                        info.enabled &&
                        info.applicationInfo.enabled
                }
                .sortedWith(compareBy({ it.packageName != LYRICO_PACKAGE }, { it.packageName }))
                .firstOrNull()
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: resolveLyricoActivity failed: ${t.message}")
            null
        }
    }

    private fun resolveAudioUri(
        context: Context,
        trackPath: String?,
        title: String,
        artist: String,
        album: String,
        durationMs: Long
    ): ResolvedAudio? {
        val extMime = mimeFromPath(trackPath)
        val pathVariants = buildPathVariants(trackPath)

        // 1. Exact MediaStore DATA lookup
        for (candidatePath in pathVariants) {
            queryMediaStoreByPath(context, candidatePath)?.let { (uri, dbMime) ->
                if (isUriReadable(context, uri)) {
                    return ResolvedAudio(uri, normalizeAudioMime(context, uri, dbMime, extMime))
                }
            }
        }

        // 2. Fallback MediaStore lookup by title + metadata scoring
        if (title.isNotBlank()) {
            queryMediaStoreByTitle(context, title, artist, album, durationMs, trackPath)?.let { (uri, dbMime) ->
                if (isUriReadable(context, uri)) {
                    return ResolvedAudio(uri, normalizeAudioMime(context, uri, dbMime, extMime))
                }
            }
        }

        // 3. Last resort: if file exists on disk, request MediaScanner to index it into a content:// URI
        val existingFile = pathVariants.asSequence().map(::File).firstOrNull { it.isFile }
        if (existingFile != null) {
            val scanned = scanFileToContentUri(context, existingFile.absolutePath)
            if (scanned != null && isUriReadable(context, scanned)) {
                return ResolvedAudio(scanned, normalizeAudioMime(context, scanned, null, extMime))
            }
        }

        return null
    }

    @Suppress("DEPRECATION")
    private fun queryMediaStoreByPath(context: Context, path: String): Pair<Uri, String?>? {
        val cols = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.MIME_TYPE)
        return try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                cols,
                "${MediaStore.MediaColumns.DATA} = ?",
                arrayOf(path),
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val id = c.getLong(0)
                    val mime = c.getString(1)
                    ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id) to mime
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun queryMediaStoreByTitle(
        context: Context,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        trackPath: String?
    ): Pair<Uri, String?>? {
        val cols = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.MediaColumns.DATA
        )
        val expectedFileName = trackPath?.let { File(it).name }?.lowercase().orEmpty()
        val normTitle = title.trim().lowercase()
        val normArtist = artist.trim().lowercase()
        val normAlbum = album.trim().lowercase()

        var bestUri: Uri? = null
        var bestMime: String? = null
        var bestScore = Int.MIN_VALUE

        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                cols,
                "${MediaStore.Audio.Media.TITLE} = ? COLLATE NOCASE",
                arrayOf(title.trim()),
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val rowTitle = c.getString(1).orEmpty().trim().lowercase()
                    val rowArtist = c.getString(2).orEmpty().trim().lowercase()
                    val rowAlbum = c.getString(3).orEmpty().trim().lowercase()
                    val rowDur = c.getLong(4)
                    val rowMime = c.getString(5)
                    val rowPath = c.getString(6).orEmpty()

                    var score = 0
                    if (rowTitle == normTitle) score += 20
                    if (expectedFileName.isNotEmpty() && File(rowPath).name.lowercase() == expectedFileName) {
                        score += 60
                    }
                    if (normArtist.isNotEmpty() && rowArtist.isNotEmpty()) {
                        if (rowArtist == normArtist) score += 25
                        else if (rowArtist.contains(normArtist) || normArtist.contains(rowArtist)) score += 12
                    }
                    if (normAlbum.isNotEmpty() && rowAlbum.isNotEmpty()) {
                        if (rowAlbum == normAlbum) score += 15
                        else if (rowAlbum.contains(normAlbum) || normAlbum.contains(rowAlbum)) score += 8
                    }
                    if (durationMs > 0L && rowDur > 0L) {
                        val diff = abs(durationMs - rowDur)
                        when {
                            diff <= 1500L -> score += 20
                            diff <= 4000L -> score += 8
                            else -> score -= 15
                        }
                    }

                    if (score > bestScore) {
                        bestScore = score
                        bestUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                        bestMime = rowMime
                    }
                }
            }
        } catch (_: Throwable) {
            return null
        }

        val resolved = bestUri ?: return null
        return if (bestScore > 0) resolved to bestMime else null
    }

    private fun scanFileToContentUri(context: Context, absPath: String): Uri? {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<Uri?>(null)
        return try {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(absPath),
                null
            ) { _, uri ->
                if (uri != null && uri.scheme == "content") {
                    ref.set(uri)
                }
                latch.countDown()
            }
            latch.await(1500L, TimeUnit.MILLISECONDS)
            ref.get()
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildPathVariants(path: String?): List<String> {
        if (path.isNullOrBlank()) return emptyList()
        val out = LinkedHashSet<String>(4)
        out.add(path)
        runCatching { File(path).canonicalPath }.getOrNull()?.let { out.add(it) }
        if (path.startsWith("/sdcard/")) {
            out.add("/storage/emulated/0/" + path.removePrefix("/sdcard/"))
        } else if (path.startsWith("/storage/emulated/0/")) {
            out.add("/sdcard/" + path.removePrefix("/storage/emulated/0/"))
        }
        return out.toList()
    }

    private fun isUriReadable(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (_: Throwable) {
            false
        }
    }

    private fun normalizeAudioMime(
        context: Context,
        uri: Uri,
        dbMime: String?,
        extMime: String?
    ): String {
        val resolvedType = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        return resolvedType?.takeIf { it.startsWith("audio/") }
            ?: dbMime?.takeIf { it.startsWith("audio/") }
            ?: extMime
            ?: "audio/*"
    }

    private fun mimeFromPath(path: String?): String? {
        if (path.isNullOrBlank()) return null
        return when (File(path).extension.lowercase()) {
            "flac" -> "audio/flac"
            "mp3" -> "audio/mpeg"
            "m4a", "mp4" -> "audio/mp4"
            "wav" -> "audio/wav"
            "ogg", "oga" -> "audio/ogg"
            "opus" -> "audio/opus"
            "aac" -> "audio/aac"
            "ape" -> "audio/x-ape"
            "wv" -> "audio/x-wavpack"
            "dsf", "dff" -> "audio/dsd"
            "aiff", "aif" -> "audio/aiff"
            else -> null
        }
    }

    private fun showToast(context: Context, message: String) {
        mainHandler.post {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }
}
