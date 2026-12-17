package io.github.neutronlyrichook

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.media.session.MediaSession
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.io.File
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object PlaybackStateStore {
    private const val TAG = "NeutronLyricHook"
    private const val EXTERNAL_LYRICS_EDIT_TTL_MS = 10 * 60 * 1000L

    internal data class ExternalLyricsFile(val path: String, val size: Long, val modifiedAtMs: Long)

    private data class ExternalLyricsEdit(
        val guid: Long,
        val title: String,
        val launchedAtMs: Long,
        val fileBeforeEdit: ExternalLyricsFile?,
        val requestId: Long
    ) {
        fun matches(current: PlaybackSnapshot): Boolean =
            guid == current.guid && (guid != 0L || title == current.title)
    }

    interface Listener {
        fun onSnapshotChanged(snapshot: PlaybackSnapshot)
        fun onLyricsScreenStateChanged(open: Boolean)
        fun onQueueInvalidated() {}
        fun onLibraryInvalidated() {}
        fun onLibraryScanProgressChanged() {}
    }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val lyricExecutor = Executors.newSingleThreadExecutor()
    private val queueExecutor = Executors.newSingleThreadExecutor()
    private val libraryExecutor = Executors.newSingleThreadExecutor()
    private val aiTranslateExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val snapshotLock = Any()
    private var pendingExternalLyricsEdit: ExternalLyricsEdit? = null
    private var externalLyricsEditRequestId = 0L
    private var lyricResolveGen = 0L
    private val modeConfirmation = PlaybackModeConfirmation()
    private var modeService: WeakReference<Any>? = null
    private val modeRefreshQueued = AtomicBoolean()
    private val modeRefresh = Runnable {
        modeRefreshQueued.set(false)
        readAndPublishModes()
    }
    private val confirmModes = Runnable { readAndPublishModes() }
    private val invalidateLibrary = Runnable {
        libraryExecutor.execute {
            TrackCatalog.invalidate()
            QueueRepository.invalidateTrackCache()
            mainHandler.post {
                for (listener in listeners) listener.onLibraryInvalidated()
            }
        }
    }
    internal val mediaSession by lazy {
        PlaybackMediaSession(mainHandler) { (serviceRef?.get() as? Context)?.applicationContext }
    }
    @Volatile var lastHostReloadRequestedAtMs = 0L
        private set
    private var hostReloadImmediate = false
    private val reloadHostLibrary = Runnable {
        val immediate = hostReloadImmediate
        hostReloadImmediate = false
        if ((immediate || !BpmAnalysis.deferHostReload()) && HookEntry.reloadHostLibrary()) {
            lastHostReloadRequestedAtMs = SystemClock.elapsedRealtime()
        }
    }
    private data class HostTrackFields(val guid: Long, val title: String, val artist: String, val album: String)
    @Volatile private var pan115HostTrack: HostTrackFields? = null
    private val historyLock = Any()
    private val sessionHistory = ArrayDeque<QueueTrackItem>()

    @Volatile
    private var activeAiCancelFlag: AtomicBoolean? = null

    @Volatile
    private var activeAiTrackKey: String? = null

    @Volatile
    private var isAiTranslating: Boolean = false

    @Volatile
    private var serviceRef: WeakReference<Any>? = null

    @Volatile
    var snapshot: PlaybackSnapshot = PlaybackSnapshot()
        private set

    @Volatile
    var isNativeLyricsOpen: Boolean = false
        private set

    @Volatile
    var isOverlaySessionActive: Boolean = false
        private set

    val isLyricsUiVisible: Boolean
        get() = isNativeLyricsOpen || isOverlaySessionActive

    @Volatile
    private var cachedMediaIdMap: Map<String, String> = emptyMap()

    @Volatile
    private var localProviderTitle: String = ""

    @Volatile
    private var localProviderLyrics: ParsedLyrics? = null

    @Volatile
    private var activeContainerType: Int = 0

    @Volatile
    private var activeContainerGuid: Long = 0L

    @Volatile
    private var shuffleSessionSeed: Long = SystemClock.elapsedRealtimeNanos()

    private val shuffleLock = Any()
    private var lockedShuffleContainerKey: String = ""
    private var lockedShuffleGuids: MutableList<Long> = mutableListOf()

    @Volatile
    private var pendingFreshShuffle: Boolean = false

    @Volatile
    private var lastKnownShuffleEnabled: Boolean = false

    private val shuffleTransitionGen = AtomicLong(0L)
    private val POLL_DELAYS_MS = longArrayOf(0L, 15L, 25L, 40L, 60L, 80L, 120L, 160L, 220L)
    private val BROWSE_ORDER_POLL_DELAYS_MS = longArrayOf(40, 40, 60, 80, 100, 140, 180, 240, 320, 450)
    private val SAVED_ORDER_POLL_DELAYS_MS = longArrayOf(0, 80, 160, 320, 640, 1200, 2400, 4000)
    private const val BROWSE_ORDER_VERIFY_DELAY_MS = 250L
    private val browseOrderGen = AtomicLong(0L)
    private val savedOrderRequest = AtomicLong(0L)
    private val pendingLinearOrderLock = Any()
    private var pendingLinearOrder: BrowsePlayOrderPlan? = null
    private var lastOverlaySortedContainerKey: String? = null
    private var lastObservedBrowseContainer: Pair<Int, Long>? = null

    @Volatile
    private var shuffleTransitionTarget: Boolean? = null

    @Volatile
    private var prefetchedLiveQueue: LiveActiveQueue? = null

    @Volatile
    private var prefetchedLiveQueueAtMs: Long = 0L

    fun isShuffleTransitionInProgress(): Boolean = shuffleTransitionTarget != null

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onSnapshotChanged(snapshot)
        listener.onLyricsScreenStateChanged(isLyricsUiVisible)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun setNativeLyricsOpen(open: Boolean) {
        isNativeLyricsOpen = open
        if (open) {
            isOverlaySessionActive = true
            notifyScreenState(true)
        } else if (!isOverlaySessionActive) {
            notifyScreenState(false)
        } else {
            // Neutron destroyed its native LyricsWidget while our overlay is open (e.g. track switch):
            // keep overlay active so track switching stays inside Lyrics/Queue instead of flashing cover.
            syncFromService()
        }
    }

    fun setOverlaySessionActive(active: Boolean) {
        isOverlaySessionActive = active
        notifyScreenState(isLyricsUiVisible)
    }

    fun forceCloseOverlay() {
        isNativeLyricsOpen = false
        isOverlaySessionActive = false
        notifyScreenState(false)
    }

    private fun notifyScreenState(visible: Boolean) {
        for (l in listeners) {
            l.onLyricsScreenStateChanged(visible)
        }
    }

    fun attachService(service: Any) {
        serviceRef = WeakReference(service)
        syncFromService(service)
        val request = savedOrderRequest.incrementAndGet()
        scheduleSavedBrowseOrderRestore(service, request, restoreMode = true)
    }

    fun detachService(service: Any) {
        if (serviceRef?.get() === service) {
            serviceRef = null
            (service as? Context)?.let { MusicMemories.observe(it, null) }
            NeutronLyriconPublisher.disconnect()
        }
    }

    fun syncFromService(service: Any? = serviceRef?.get()) {
        if (service == null) return
        try {
            val state = XposedHelpers.getIntField(service, "m")
            val guid = XposedHelpers.getLongField(service, "o")
            val artist = (XposedHelpers.getObjectField(service, "p") as? String).orEmpty()
            val album = (XposedHelpers.getObjectField(service, "r") as? String).orEmpty()
            val title = (XposedHelpers.getObjectField(service, "s") as? String).orEmpty()
            val posMs = XposedHelpers.getLongField(service, "v").coerceAtLeast(0L)
            val durMs = XposedHelpers.getLongField(service, "u").coerceAtLeast(0L)
            val rating = runCatching { XposedHelpers.getIntField(service, "t") }.getOrDefault(snapshot.rating)
            val art = runCatching { XposedHelpers.callMethod(service, "q2") as? Bitmap }.getOrNull()
                ?: runCatching { XposedHelpers.getObjectField(service, "m0") as? Bitmap }.getOrNull()

            onTrackState(
                service = service,
                state = state,
                guid = guid,
                artist = artist,
                album = album,
                title = title,
                posMs = posMs,
                durationMs = durMs,
                albumArt = art,
                ratingOverride = rating
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: syncFromService error: ${t.message}")
        }
    }

    fun onTrackState(
        service: Any,
        state: Int,
        guid: Long,
        artist: String,
        album: String,
        title: String,
        posMs: Long,
        durationMs: Long,
        albumArt: Bitmap? = null,
        ratingOverride: Int? = null
    ) {
        serviceRef = WeakReference(service)
        val isPlaying = (state and 1) == 1
        if (isPlaying && guid != 0L) {
            (service as? android.content.Context)?.let { RecentlyAddedPruner.onTrackPlayed(it, guid) }
        }
        val runtime = Pan115Runtime.loaded()
        val hasPan115Path = isPan115SourcePath(title) || isPan115SourcePath(artist) || isPan115SourcePath(album)
        val cached = runtime?.cachedMetadata(guid, hasPan115Path)
        val isPan115 = hasPan115Path || cached != null || runtime?.isPan115Track(guid) == true
        pan115HostTrack = if (isPan115) HostTrackFields(guid, title, artist, album) else null
        val safeTitle = if (isPan115) pan115PlaybackField(title, cached?.title, cached?.enrichState, isTitle = true)
            else if (isRemoteTrackPath(title)) pan115DisplayName(title) else title
        val safeArtist = if (isPan115) pan115PlaybackField(artist, cached?.artist, cached?.enrichState)
            else artist.takeUnless(::isRemoteTrackPath).orEmpty()
        val safeAlbum = if (isPan115) pan115PlaybackField(album, cached?.album, cached?.enrichState)
            else album.takeUnless(::isRemoteTrackPath).orEmpty()
        val trackChanged = guid != snapshot.guid || (guid == 0L && safeTitle != snapshot.title)
        val resolvedArt = albumArt ?: if (trackChanged) {
            runCatching { XposedHelpers.callMethod(service, "q2") as? Bitmap }.getOrNull()
        } else {
            snapshot.albumArt
        }
        val liveRating = ratingOverride
            ?: runCatching { XposedHelpers.getIntField(service, "t") }.getOrDefault(
                if (trackChanged) 0 else snapshot.rating
            )
        refreshModes(service)

        val previous = snapshot
        if (trackChanged && (previous.guid != 0L || previous.title.isNotBlank())) {
            val appCtx = (service as? android.content.Context)?.applicationContext
            if (appCtx != null) {
                val previousKey = LyricSettingsStore.trackOffsetKey(previous.guid, previous.title, previous.artist)
                if (previousKey.isNotBlank()) {
                    val previousOffset = LyricSettingsStore(appCtx).getTrackOffsetMs(previousKey)
                    val hasAiTranslation = previous.lyrics.hasAiTranslation &&
                        previous.lyrics.lines.any { !it.translation.isNullOrBlank() }
                    if (previousOffset != 0 || hasAiTranslation) {
                        LyricOffsetBaker.bakeOnTrackChange(appCtx, previous, previousOffset, hasAiTranslation)
                    }
                }
            }
        }
        val browseGen = browseOrderGen.get()
        val hasBrowseOrder = synchronized(pendingLinearOrderLock) {
            pendingLinearOrder != null || lastOverlaySortedContainerKey != null
        }
        if (trackChanged || hasBrowseOrder) {
            HookEntry.getLiveActiveContainer()?.let { (liveGuid, liveType, _) ->
                if (BrowseQueueOrderPlanner.isValidContainer(liveType, liveGuid)) {
                    activeContainerGuid = liveGuid
                    activeContainerType = liveType
                    observeBrowseContainer(liveType, liveGuid, browseGen)
                }
            }
        }
        if (trackChanged && (previous.guid != 0L || previous.title.isNotBlank())) {
            recordSessionHistory(previous)
        }
        var resolveLyrics = false
        publishSnapshot { current ->
            val changed = guid != current.guid || (guid == 0L && safeTitle != current.title)
            val metaChanged = safeTitle != current.title || safeArtist != current.artist
            resolveLyrics = changed || (metaChanged && (!isPan115 || !current.lyrics.hasPan115LocalLyrics()))
            if (resolveLyrics) lyricResolveGen++
            current.copy(
                guid = guid,
                title = safeTitle,
                artist = safeArtist,
                album = safeAlbum,
                positionMs = posMs.coerceAtLeast(0L),
                durationMs = cached?.durationMs?.takeIf { it > 0L && (cached.enrichState == PAN115_PARSED_TAGS_OK || durationMs <= 0L) }
                    ?: durationMs.coerceAtLeast(0L),
                isPlaying = isPlaying,
                rating = liveRating.coerceIn(0, 5),
                positionUpdatedRealtimeMs = SystemClock.elapsedRealtime(),
                albumArt = resolvedArt,
                lyrics = if (changed || (metaChanged && !isPan115)) ParsedLyrics.EMPTY else current.lyrics
            )
        }
        (service as? Context)?.let { MusicMemories.observe(it, snapshot) }
        if (trackChanged || (liveRating >= 5) != previous.isFavorited) {
            mediaSession.syncMediaSessionFavoriteRating(force = trackChanged)
        }

        if (trackChanged && snapshot.shuffleEnabled) {
            queueExecutor.execute {
                if (!snapshot.shuffleEnabled || snapshot.guid != guid) return@execute
                val live = HookEntry.getLiveActiveQueue() ?: return@execute
                syncNativeShuffleInternal(live, guid, forceFreshHint = false)
            }
        }

        if (isPan115 && (trackChanged || safeTitle != previous.title || safeArtist != previous.artist || safeAlbum != previous.album)) {
            mediaSession.syncPan115Metadata(snapshot)
        }
        if (resolveLyrics) loadLyricsAsync(guid, safeTitle, safeArtist)
    }

    private fun recordSessionHistory(prev: PlaybackSnapshot) {
        if (prev.guid == 0L || TrackCatalog.isPlaceholderTrackMeta(prev.title, prev.artist)) return
        synchronized(historyLock) {
            val iter = sessionHistory.iterator()
            while (iter.hasNext()) {
                val e = iter.next()
                if ((prev.guid != 0L && e.guid == prev.guid) ||
                    (prev.guid == 0L && e.title == prev.title && e.artist == prev.artist)
                ) {
                    iter.remove()
                }
            }
            sessionHistory.addFirst(
                QueueTrackItem(
                    guid = prev.guid,
                    title = prev.title.ifBlank { "Unknown Track" },
                    artist = prev.artist.ifBlank { "Unknown Artist" },
                    album = prev.album,
                    isCurrent = false,
                    isHistory = true
                )
            )
            while (sessionHistory.size > 40) {
                sessionHistory.removeLast()
            }
        }
    }

    fun onProgress(posMs: Long, remMs: Long) {
        val dur = (posMs + remMs).coerceAtLeast(0L)
        publishSnapshot { current ->
            current.copy(
                positionMs = posMs.coerceAtLeast(0L),
                durationMs = if (dur > 0L) dur else current.durationMs,
                positionUpdatedRealtimeMs = SystemClock.elapsedRealtime()
            )
        }
    }

    fun onAlbumArtUpdated(bitmap: Bitmap?) {
        publishSnapshot { it.copy(albumArt = bitmap) }
    }

    fun onRatingUpdated(service: Any, guid: Long, rating: Int) {
        serviceRef = WeakReference(service)
        val normalized = rating.coerceIn(0, 5)
        val changed = publishSnapshot { current ->
            if ((current.guid != 0L && current.guid != guid) || current.rating == normalized) {
                return@publishSnapshot null
            }
            current.copy(rating = normalized)
        }
        if (!changed) return
        mediaSession.syncMediaSessionFavoriteRating()
    }

    fun onUserRatingCommand(service: Any, rating: Int) {
        serviceRef = WeakReference(service)
        val current = snapshot
        val normalized = rating.coerceIn(0, 5)
        if (current.rating != normalized) {
            publishSnapshot { it.copy(rating = normalized) }
        }
        mediaSession.syncMediaSessionFavoriteRating()
        AudioTagWriter.writeRatingAsync(service as? Context, current.guid, normalized, current.title)
    }

    fun onLocalProviderMetadataJson(metaTitle: String, rawJson: String) {
        lyricExecutor.execute {
            val (songName, parsed) = LyricResolver.parseLocalProviderMetadataJson(rawJson) ?: return@execute
            val keyTitle = songName.ifBlank { metaTitle }.trim()
            if (keyTitle.isBlank()) return@execute
            localProviderTitle = keyTitle
            localProviderLyrics = parsed

            publishSnapshot { current ->
                val matchesCurrent = current.title.equals(keyTitle, ignoreCase = true) ||
                    current.title.contains(keyTitle, ignoreCase = true) ||
                    keyTitle.contains(current.title, ignoreCase = true)
                if (!matchesCurrent || current.title.isBlank()) return@publishSnapshot null
                val curLyrics = current.lyrics
                val curPlaceholder = LyricResolver.isPlaceholderLyrics(curLyrics)
                val lpPlaceholder = LyricResolver.isPlaceholderLyrics(parsed)
                val shouldUpgrade = curLyrics.lines.isEmpty() ||
                    (!lpPlaceholder &&
                        (curPlaceholder ||
                            ((!curLyrics.hasDuet || parsed.hasDuet) &&
                                ((!curLyrics.hasWordTiming && parsed.hasWordTiming) ||
                                    (!curLyrics.hasDuet && parsed.hasDuet)))))
                if (!shouldUpgrade) return@publishSnapshot null
                val upgraded = parsed.copy(
                    qualityLabel = curLyrics.qualityLabel,
                    qualityDetail = curLyrics.qualityDetail,
                    isLossless = curLyrics.isLossless,
                    audioPath = curLyrics.audioPath
                )
                current.copy(lyrics = upgraded)
            }
        }
    }

    internal fun readExternalLyricsFile(path: String): ExternalLyricsFile? {
        return try {
            val attributes = Files.readAttributes(File(path).toPath(), BasicFileAttributes::class.java)
            if (!attributes.isRegularFile) {
                XposedBridge.log("$TAG: external lyrics edit target is not a regular file: $path")
                return null
            }
            ExternalLyricsFile(path, attributes.size(), attributes.lastModifiedTime().toMillis())
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: external lyrics edit could not stat $path: ${t.message}")
            null
        }
    }

    internal fun markLyricsForRefreshAfterExternalEdit(guid: Long, title: String, fileBeforeEdit: ExternalLyricsFile?) {
        synchronized(snapshotLock) {
            pendingExternalLyricsEdit = ExternalLyricsEdit(
                guid, title, SystemClock.elapsedRealtime(), fileBeforeEdit, ++externalLyricsEditRequestId
            )
        }
    }

    fun refreshLyricsAfterExternalEditIfNeeded() {
        Pan115LyricoBridge.onHostResume((serviceRef?.get() as? Context)?.applicationContext)
        val (edit, current, generation) = synchronized(snapshotLock) {
            val edit = pendingExternalLyricsEdit ?: return
            if (SystemClock.elapsedRealtime() - edit.launchedAtMs >= EXTERNAL_LYRICS_EDIT_TTL_MS) {
                pendingExternalLyricsEdit = null
                return
            }
            val current = snapshot
            if (!edit.matches(current)) return
            pendingExternalLyricsEdit = null
            val generation = if (LyricResolver.isPlaceholderLyrics(current.lyrics)) ++lyricResolveGen else null
            Triple(edit, current, generation)
        }
        if (generation != null) {
            resolveLyricsAsync(current.guid, current.title, current.artist, generation, onlyIfMissing = true)
        }
        edit.fileBeforeEdit?.let { before ->
            lyricExecutor.execute {
                val after = readExternalLyricsFile(before.path) ?: return@execute
                if (after != before) {
                    mainHandler.post {
                        reopenTrackAfterExternalLyricsEdit(edit)
                        refreshLyricsAfterFileEdit(edit)
                    }
                }
            }
        }
    }

    /** 文件被外部编辑改写后强制重读歌词（不限于原先无歌词的情况），并覆盖之前 onlyIfMissing 的解析代次。 */
    private fun refreshLyricsAfterFileEdit(edit: ExternalLyricsEdit) {
        val current = snapshotForExternalLyricsEdit(edit) ?: return
        val generation = synchronized(snapshotLock) { ++lyricResolveGen }
        resolveLyricsAsync(current.guid, current.title, current.artist, generation, onlyIfMissing = false)
    }

    private fun snapshotForExternalLyricsEdit(edit: ExternalLyricsEdit): PlaybackSnapshot? = synchronized(snapshotLock) {
        snapshot.takeIf { edit.requestId == externalLyricsEditRequestId && edit.matches(it) }
    }

    private fun reopenTrackAfterExternalLyricsEdit(edit: ExternalLyricsEdit) {
        try {
            val current = snapshotForExternalLyricsEdit(edit) ?: return
            val service = serviceRef?.get()
            val mpClass = service?.let { findNeutronMPClass(it.javaClass.classLoader) }
            if (service == null || mpClass == null) {
                XposedBridge.log("$TAG: external lyrics edit could not reopen guid=${edit.guid}: playback service unavailable")
                return
            }
            val mediaId = mediaIdForExternalLyricsReopen(current)
            if (mediaId == null) {
                XposedBridge.log("$TAG: external lyrics edit could not reopen guid=${edit.guid}: playable media ID unavailable")
                return
            }
            val targetGuid = current.guid
            val targetTitle = current.title
            val restorePositionMs = current.estimatedPositionMs(SystemClock.elapsedRealtime())
            val wasPlaying = current.isPlaying
            // 原地重写文件后，Neutron 仍在用旧解码器读旧偏移（表现为电流声），
            // 对当前曲目重复 play 不会重新打开文件；这里自动执行「切到下一首再切回当前曲目」，
            // 强制释放并重建解码器，最后恢复进度和播放状态。
            try {
                XposedHelpers.callStaticMethod(service.javaClass, "E", service, 2)
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: external lyrics edit reload away failed for guid=${edit.guid}: ${t.message}")
                return
            }
            XposedBridge.log(
                "$TAG: external lyrics edit reload away guid=${edit.guid} mediaId=$mediaId wasPlaying=$wasPlaying pos=$restorePositionMs"
            )
            pollReloadAway(service, mpClass, edit, mediaId, targetGuid, targetTitle, restorePositionMs, wasPlaying, 0)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: external lyrics edit could not reopen guid=${edit.guid}: ${t.message}")
        }
    }

    private fun trackMatches(s: PlaybackSnapshot, guid: Long, title: String): Boolean =
        if (guid != 0L) s.guid == guid else s.title == title

    private fun isSameEditRequest(edit: ExternalLyricsEdit): Boolean =
        synchronized(snapshotLock) { edit.requestId == externalLyricsEditRequestId }

    private fun pollReloadAway(
        service: Any,
        mpClass: Class<*>,
        edit: ExternalLyricsEdit,
        mediaId: String,
        targetGuid: Long,
        targetTitle: String,
        restorePositionMs: Long,
        wasPlaying: Boolean,
        attempt: Int
    ) {
        if (serviceRef?.get() !== service || !isSameEditRequest(edit)) return
        val current = snapshot
        if (!trackMatches(current, targetGuid, targetTitle)) {
            mainHandler.postDelayed({
                playTrackAfterReloadAway(service, mpClass, edit, mediaId, targetGuid, targetTitle, restorePositionMs, wasPlaying)
            }, 240L)
            return
        }
        if (attempt >= 24) {
            XposedBridge.log("$TAG: external lyrics edit reload away-timeout guid=${edit.guid}")
            playTrackAfterReloadAway(service, mpClass, edit, mediaId, targetGuid, targetTitle, restorePositionMs, wasPlaying)
            return
        }
        mainHandler.postDelayed({
            pollReloadAway(service, mpClass, edit, mediaId, targetGuid, targetTitle, restorePositionMs, wasPlaying, attempt + 1)
        }, 80L)
    }

    private fun playTrackAfterReloadAway(
        service: Any,
        mpClass: Class<*>,
        edit: ExternalLyricsEdit,
        mediaId: String,
        targetGuid: Long,
        targetTitle: String,
        restorePositionMs: Long,
        wasPlaying: Boolean
    ) {
        if (serviceRef?.get() !== service || !isSameEditRequest(edit)) return
        try {
            XposedHelpers.callStaticMethod(mpClass, "APPMlibTreeLeaf", mediaId, "play")
            XposedBridge.log("$TAG: external lyrics edit reload back guid=${edit.guid} mediaId=$mediaId")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: external lyrics edit could not reopen guid=${edit.guid}: ${t.message}")
            return
        }
        pollReloadBack(service, edit, targetGuid, targetTitle, restorePositionMs, wasPlaying, 0)
    }

    private fun pollReloadBack(
        service: Any,
        edit: ExternalLyricsEdit,
        targetGuid: Long,
        targetTitle: String,
        restorePositionMs: Long,
        wasPlaying: Boolean,
        attempt: Int
    ) {
        if (serviceRef?.get() !== service || !isSameEditRequest(edit)) return
        val current = snapshot
        if (trackMatches(current, targetGuid, targetTitle)) {
            mainHandler.postDelayed({
                restoreAfterReload(service, edit, targetGuid, targetTitle, restorePositionMs, wasPlaying)
            }, 320L)
            return
        }
        if (attempt >= 40) {
            XposedBridge.log("$TAG: external lyrics edit reload back-timeout guid=${edit.guid}")
            return
        }
        mainHandler.postDelayed({
            pollReloadBack(service, edit, targetGuid, targetTitle, restorePositionMs, wasPlaying, attempt + 1)
        }, 80L)
    }

    private fun restoreAfterReload(
        service: Any,
        edit: ExternalLyricsEdit,
        targetGuid: Long,
        targetTitle: String,
        restorePositionMs: Long,
        wasPlaying: Boolean
    ) {
        if (serviceRef?.get() !== service || !isSameEditRequest(edit)) return
        val current = snapshot
        if (!trackMatches(current, targetGuid, targetTitle)) {
            XposedBridge.log("$TAG: external lyrics edit reload abandoned guid=${edit.guid} current=${current.guid}")
            return
        }
        try {
            seekTo(restorePositionMs)
            if (wasPlaying) {
                if (!snapshot.isPlaying) {
                    runCatching { XposedHelpers.callStaticMethod(service.javaClass, "E", service, 1) }
                }
            } else {
                // Send an explicit pause because the replay state may still be catching up.
                XposedHelpers.callStaticMethod(service.javaClass, "E", service, 0)
            }
            XposedBridge.log(
                "$TAG: external lyrics edit reload restored guid=${edit.guid} pos=$restorePositionMs playing=$wasPlaying"
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: external lyrics edit could not restore playback for guid=${edit.guid}: ${t.message}")
        }
    }

    private fun mediaIdForExternalLyricsReopen(current: PlaybackSnapshot): String? {
        HookEntry.getLiveActiveContainer()?.let { (containerGuid, containerType, _) ->
            TrackCatalog.buildTrackMediaId(containerGuid, containerType, current.guid, 0L)?.let { return it }
        }
        mediaSession.currentTrackMediaId(current)?.takeIf { it.isPlayableMediaIdFor(current.guid) }?.let { return it }
        if (current.guid == 0L) return null
        return cachedMediaIdMap[current.title.lowercase()]?.takeIf { it.isPlayableMediaIdFor(current.guid) }
            ?: TrackCatalog.trackDetailCache[current.guid]?.mediaId?.takeIf { it.isPlayableMediaIdFor(current.guid) }
    }

    private fun String.isPlayableMediaIdFor(guid: Long): Boolean {
        val mediaGuid = NeutronLibraryBrowser.EGUID_REGEX.find(this)?.groupValues?.get(1)?.toLongOrNull()
        return mediaGuid != null && mediaGuid != 0L && (guid == 0L || guid == mediaGuid) &&
            NeutronLibraryBrowser.PGUID_REGEX.containsMatchIn(this) && NeutronLibraryBrowser.PTYPE_REGEX.containsMatchIn(this)
    }

    private fun loadLyricsAsync(guid: Long, title: String, artist: String) {
        val generation = synchronized(snapshotLock) {
            if (snapshot.guid != guid || snapshot.title != title || snapshot.artist != artist) return
            ++lyricResolveGen
        }
        resolveLyricsAsync(guid, title, artist, generation)
    }

    private fun resolveLyricsAsync(
        guid: Long,
        title: String,
        artist: String,
        generation: Long,
        onlyIfMissing: Boolean = false
    ) {
        val context = (serviceRef?.get() as? Context)?.let { it.applicationContext ?: it }
        lyricExecutor.execute {
            if (synchronized(snapshotLock) { generation != lyricResolveGen }) return@execute
            var resolved = runCatching { LyricResolver.resolve(context, guid, title, artist) }.getOrElse {
                XposedBridge.log("$TAG: resolve lyrics failed for guid=$guid: ${it.message}")
                return@execute
            }
            val cachedLp = localProviderLyrics
            val lpMatches = cachedLp != null && title.isNotBlank() && (
                title.equals(localProviderTitle, ignoreCase = true) ||
                    title.contains(localProviderTitle, ignoreCase = true) ||
                    localProviderTitle.contains(title, ignoreCase = true)
                )
            val resolvedPlaceholder = LyricResolver.isPlaceholderLyrics(resolved)
            if (lpMatches && cachedLp != null) {
                val lpPlaceholder = LyricResolver.isPlaceholderLyrics(cachedLp)
                val shouldUseCachedLp = resolved.lines.isEmpty() ||
                    (!lpPlaceholder &&
                        (resolvedPlaceholder ||
                            ((!resolved.hasDuet || cachedLp.hasDuet) &&
                                ((!resolved.hasWordTiming && cachedLp.hasWordTiming) ||
                                    (!resolved.hasDuet && cachedLp.hasDuet)))))
                if (shouldUseCachedLp) {
                    resolved = cachedLp.copy(
                        qualityLabel = resolved.qualityLabel,
                        qualityDetail = resolved.qualityDetail,
                        isLossless = resolved.isLossless,
                        audioPath = resolved.audioPath
                    )
                }
            }
            val finalResolved = if (context != null && resolved.lines.isNotEmpty()) {
                LyricAiTranslator.applyCachedIfAvailable(context, title, artist, resolved) ?: resolved
            } else {
                resolved
            }
            val published = publishSnapshot { current ->
                if (generation != lyricResolveGen || current.guid != guid || current.title != title ||
                    (onlyIfMissing && !LyricResolver.isPlaceholderLyrics(current.lyrics))
                ) return@publishSnapshot null
                current.copy(lyrics = finalResolved)
            }

            if (published && context != null && finalResolved.lines.isNotEmpty() && !finalResolved.hasAiTranslation) {
                val aiCfg = AiTranslationConfigStore(context).load()
                if (aiCfg.autoTranslate && aiCfg.hasAnyEngine && snapshot.lyrics === finalResolved) {
                    triggerAiTranslation(context, forceRefresh = false, onStatus = null)
                }
            }
        }
    }

    fun isAiTranslatingCurrentTrack(): Boolean {
        if (!isAiTranslating) return false
        val s = snapshot
        return activeAiTrackKey == "${s.guid}:${s.title}"
    }

    fun cancelAiTranslation() {
        activeAiCancelFlag?.set(true)
        activeAiCancelFlag = null
        activeAiTrackKey = null
        isAiTranslating = false
    }

    fun triggerAiTranslation(
        context: Context,
        forceRefresh: Boolean = false,
        onStatus: ((String) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext ?: context
        val (snap, generation) = synchronized(snapshotLock) { snapshot to lyricResolveGen }
        val baseLyrics = snap.lyrics
        if (baseLyrics.lines.isEmpty()) {
            onStatus?.let { cb -> mainHandler.post { cb("当前歌曲暂无歌词") } }
            return
        }
        cancelAiTranslation()
        val cancelFlag = AtomicBoolean(false)
        val trackKey = "${snap.guid}:${snap.title}"
        activeAiCancelFlag = cancelFlag
        activeAiTrackKey = trackKey
        isAiTranslating = true

        aiTranslateExecutor.execute {
            val config = AiTranslationConfigStore(appCtx).load()
            try {
                val res = LyricAiTranslator.translateLyrics(
                    context = appCtx,
                    title = snap.title,
                    artist = snap.artist,
                    lyrics = baseLyrics,
                    config = config,
                    forceRefresh = forceRefresh,
                    cancelFlag = cancelFlag,
                    onPartial = { partialItems ->
                        if (cancelFlag.get()) return@translateLyrics
                        val updatedLyrics = LyricAiTranslator.applyTranslations(
                            lyrics = baseLyrics,
                            items = partialItems,
                            clearExistingFirst = forceRefresh,
                            markAi = true
                        )
                        publishSnapshot { current ->
                            if (generation != lyricResolveGen) return@publishSnapshot null
                            current.copy(lyrics = updatedLyrics)
                        }
                    }
                )
                if (!cancelFlag.get() && res.items.isNotEmpty()) {
                    val updatedLyrics = LyricAiTranslator.applyTranslations(
                        lyrics = baseLyrics,
                        items = res.items,
                        clearExistingFirst = forceRefresh,
                        markAi = true
                    )
                    publishSnapshot { current ->
                        if (generation != lyricResolveGen) return@publishSnapshot null
                        current.copy(lyrics = updatedLyrics)
                    }
                }
                val msg = when {
                    cancelFlag.get() -> null
                    res.items.isNotEmpty() -> "${res.engineLabel} 完成（${res.items.size} 行）"
                    !res.skippedReason.isNullOrBlank() -> res.skippedReason
                    !res.errorMessage.isNullOrBlank() -> res.errorMessage
                    else -> "翻译未产生可用结果"
                }
                if (msg != null && onStatus != null) {
                    mainHandler.post { onStatus(msg) }
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: triggerAiTranslation failed: ${t.message}")
                val errMsg = LyricAiTranslator.redactSecret(t.message ?: "AI 翻译失败", config.apiKey)
                onStatus?.let { cb -> mainHandler.post { cb(errMsg) } }
            } finally {
                if (activeAiCancelFlag === cancelFlag) {
                    isAiTranslating = false
                    activeAiCancelFlag = null
                    activeAiTrackKey = null
                }
            }
        }
    }

    // Apply concurrent playback and lyric updates to the latest snapshot.
    private inline fun publishSnapshot(update: (PlaybackSnapshot) -> PlaybackSnapshot?): Boolean {
        val updated = synchronized(snapshotLock) {
            val next = update(snapshot) ?: return false
            snapshot = next
            next
        }
        notifyListeners(updated)
        return true
    }

    private fun publishModes(shuffle: Boolean = snapshot.shuffleEnabled, repeat: RepeatMode = snapshot.repeatMode) {
        val updated = synchronized(snapshotLock) {
            val current = snapshot
            if (current.shuffleEnabled == shuffle && current.repeatMode == repeat) return
            current.copy(shuffleEnabled = shuffle, repeatMode = repeat).also { snapshot = it }
        }
        notifyListeners(updated)
    }

    private fun notifyListeners(s: PlaybackSnapshot) {
        mediaSession.maybePublishLyricInfoForSnapshot(s)
        for (l in listeners) {
            l.onSnapshotChanged(s)
        }
    }

    fun seekTo(targetMs: Long) {
        val service = serviceRef?.get() ?: return
        val clamped = if (snapshot.durationMs > 0L) {
            targetMs.coerceIn(0L, snapshot.durationMs)
        } else {
            targetMs.coerceAtLeast(0L)
        }
        try {
            XposedHelpers.callMethod(service, "W3", 31, 0, clamped)
            publishSnapshot { current ->
                current.copy(
                    positionMs = clamped,
                    positionUpdatedRealtimeMs = SystemClock.elapsedRealtime()
                )
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: seekTo failed: ${t.message}")
        }
    }

    fun seekAndPlay(targetMs: Long) {
        seekTo(targetMs)
        val service = serviceRef?.get() ?: return
        if (!snapshot.isPlaying) {
            runCatching {
                XposedHelpers.callStaticMethod(service.javaClass, "E", service, 1)
            }.onFailure {
                XposedBridge.log("$TAG: seekAndPlay resume failed: ${it.message}")
            }
        }
    }

    fun togglePlayPause() {
        val service = serviceRef?.get() ?: return
        val action = if (snapshot.isPlaying) 0 else 1
        try {
            XposedHelpers.callStaticMethod(service.javaClass, "E", service, action)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: togglePlayPause failed: ${t.message}")
        }
    }

    fun skipNext() {
        val service = serviceRef?.get() ?: return
        try {
            XposedHelpers.callStaticMethod(service.javaClass, "E", service, 2)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: skipNext failed: ${t.message}")
        }
    }

    fun skipPrevious() {
        val service = serviceRef?.get() ?: return
        try {
            XposedHelpers.callStaticMethod(service.javaClass, "E", service, 3)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: skipPrevious failed: ${t.message}")
        }
    }

    fun toggleFavoriteRating() {
        setFavoriteRating(!snapshot.isFavorited)
    }

    fun setFavoriteRating(favorited: Boolean, requestSession: MediaSession? = null) {
        val block = Runnable {
            val service = serviceRef?.get() ?: return@Runnable
            val current = snapshot
            val targetRating = if (favorited) 5 else 0
            mediaSession.prepareFavoriteAnnouncement(requestSession, current, favorited, targetRating) {
                runCatching { XposedHelpers.getIntField(service, "t") }.getOrDefault(current.rating)
            }
            try {
                XposedHelpers.callMethod(service, "U3", 33, targetRating)
                publishSnapshot { it.copy(rating = targetRating) }
                mediaSession.syncMediaSessionFavoriteRating(force = true)
            } catch (t: Throwable) {
                mediaSession.cancelFavoriteAnnouncement()
                XposedBridge.log("$TAG: setFavoriteRating($favorited) failed: ${t.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) block.run() else mainHandler.post(block)
    }

    private fun findNeutronMPClass(cl: ClassLoader?): Class<*>? {
        val loader = cl ?: serviceRef?.get()?.javaClass?.classLoader ?: return null
        return XposedHelpers.findClassIfExists("com.neutroncode.mp.NeutronMP", loader)
    }

    private fun appSettingGet(key: String, cl: ClassLoader? = null): String? {
        val mpCls = findNeutronMPClass(cl) ?: return null
        return runCatching {
            XposedHelpers.callStaticMethod(mpCls, "APPSettingGet", key) as? String
        }.getOrNull()
    }

    private fun appSettingSet(key: String, value: String, save: Boolean = true, cl: ClassLoader? = null) {
        val mpCls = findNeutronMPClass(cl) ?: return
        runCatching {
            XposedHelpers.callStaticMethod(mpCls, "APPSettingSet", key, value, save)
        }.onFailure {
            XposedBridge.log("$TAG: APPSettingSet($key=$value) failed: ${it.message}")
        }
    }

    private fun readModesFromService(service: Any): Pair<Boolean, RepeatMode> {
        val cl = service.javaClass.classLoader
        val shuffleStr = appSettingGet("Shuffle", cl)
        val loopStr = appSettingGet("Loop", cl)
        val loopModeStr = appSettingGet("LoopMode", cl)

        val shuffleOn = when (shuffleStr) {
            "1" -> true
            "0" -> false
            else -> runCatching { XposedHelpers.getBooleanField(service, "G") }.getOrDefault(snapshot.shuffleEnabled)
        }
        val loopOn = when (loopStr) {
            "1" -> true
            "0" -> false
            else -> runCatching { XposedHelpers.getBooleanField(service, "H") }.getOrDefault(snapshot.repeatMode != RepeatMode.OFF)
        }
        val modeInt = runCatching { XposedHelpers.getIntField(service, "I") }.getOrDefault(-1)
        val repeatMode = when {
            !loopOn || loopModeStr == "None" -> RepeatMode.OFF
            loopModeStr == "Sequential" || loopModeStr == "ListOnce" || loopModeStr == "SingleNext" -> RepeatMode.OFF
            loopModeStr == "Track" || (loopModeStr == null && modeInt == 1) -> RepeatMode.ONE
            else -> RepeatMode.ALL
        }
        XposedBridge.log("$TAG: readModes shuffle=$shuffleStr loop=$loopStr loopMode=$loopModeStr I=$modeInt -> shuf=$shuffleOn rep=$repeatMode")
        return shuffleOn to repeatMode
    }

    private fun prepareShuffleTransitionState(next: Boolean): Long {
        synchronized(pendingLinearOrderLock) {
            browseOrderGen.incrementAndGet()
            if (next) pendingLinearOrder = null
            lastKnownShuffleEnabled = next
            prefetchedLiveQueue = null
        }
        if (next) {
            shuffleSessionSeed = SystemClock.elapsedRealtimeNanos()
            synchronized(shuffleLock) {
                pendingFreshShuffle = true
                lockedShuffleGuids.clear()
            }
        } else {
            synchronized(shuffleLock) {
                pendingFreshShuffle = false
                lockedShuffleGuids.clear()
                lockedShuffleContainerKey = ""
            }
        }
        val gen = shuffleTransitionGen.incrementAndGet()
        shuffleTransitionTarget = next
        return gen
    }

    private fun startShuffleTransitionPoll(
        targetShuffled: Boolean,
        forceFresh: Boolean,
        gen: Long,
        startMs: Long,
        attempt: Int,
        browseGen: Long = browseOrderGen.get(),
        rememberMode: Boolean = false
    ) {
        val delayMs = POLL_DELAYS_MS.getOrElse(attempt) { 220L }
        val task = Runnable {
            queueExecutor.execute {
                if (gen != shuffleTransitionGen.get()) return@execute
                if (!HookEntry.isNativeHookReady()) {
                    if (gen == shuffleTransitionGen.get()) {
                        shuffleTransitionTarget = null
                        notifyQueueInvalidated()
                    }
                    return@execute
                }
                val container = HookEntry.getLiveActiveContainer()
                if (container == null || container.third != targetShuffled) {
                    if (attempt + 1 < POLL_DELAYS_MS.size && snapshot.shuffleEnabled == targetShuffled) {
                        val nextDelay = POLL_DELAYS_MS[attempt + 1]
                        mainHandler.postDelayed({
                            startShuffleTransitionPoll(targetShuffled, forceFresh, gen, startMs, attempt + 1, browseGen, rememberMode)
                        }, nextDelay)
                    } else if (gen == shuffleTransitionGen.get()) {
                        shuffleTransitionTarget = null
                        notifyQueueInvalidated()
                    }
                    return@execute
                }

                if (targetShuffled) {
                    val curGuid = snapshot.guid.takeIf { it != 0L } ?: 0L
                    synchronized(shuffleLock) {
                        HookEntry.applyDeterministicShuffleOrder(null, curGuid, forceFresh)
                        val updated = HookEntry.getLiveActiveQueue()
                        if (updated != null && updated.guids.isNotEmpty()) {
                            lockedShuffleContainerKey = "${updated.pType}:${updated.pGuid}"
                            lockedShuffleGuids = updated.guids.toMutableList()
                            pendingFreshShuffle = false
                            prefetchedLiveQueue = updated
                            prefetchedLiveQueueAtMs = SystemClock.elapsedRealtime()
                        }
                    }
                } else {
                    val updated = HookEntry.getLiveActiveQueue()
                    if (updated != null && !updated.isShuffled && updated.guids.isNotEmpty()) {
                        val plan = synchronized(pendingLinearOrderLock) {
                            if (browseGen != browseOrderGen.get()) return@synchronized null
                            prefetchedLiveQueue = updated
                            prefetchedLiveQueueAtMs = SystemClock.elapsedRealtime()
                            pendingLinearOrder?.takeIf { it.matchesContainer(updated.pType, updated.pGuid) }
                        }
                        if (plan != null) {
                            // 关闭随机后仍是同一容器才补排，此时当前曲目可能已自然播放到下一首。
                            applyBrowseLinearOrder(plan, browseGen, updated)
                        } else {
                            val service = serviceRef?.get()
                            val saved = (service as? Context)?.let { BrowseQueueOrderFile(it).load() }
                            if (saved != null) restoreSavedBrowseOrder(saved, updated, browseGen)
                        }
                    }
                }

                if (gen == shuffleTransitionGen.get()) {
                    if (rememberMode) rememberSavedShuffleMode(targetShuffled, container)
                    shuffleTransitionTarget = null
                }
                XposedBridge.log(
                    "$TAG: shuffleTransition(target=$targetShuffled) ready in ${SystemClock.elapsedRealtime() - startMs}ms (attempt=$attempt, tracks=${prefetchedLiveQueue?.guids?.size ?: 0})"
                )
                notifyQueueInvalidated()
            }
        }
        if (delayMs <= 0L) task.run() else mainHandler.postDelayed(task, delayMs)
    }

    private fun scheduleShuffleSync(forceFresh: Boolean, retriesLeft: Int) {
        queueExecutor.execute {
            val live = HookEntry.getLiveActiveQueue()
            if (live == null || !live.isShuffled) {
                if (snapshot.shuffleEnabled && retriesLeft > 0) {
                    mainHandler.postDelayed({ scheduleShuffleSync(forceFresh, retriesLeft - 1) }, 140L)
                }
                return@execute
            }
            val curGuid = snapshot.guid.takeIf { it != 0L } ?: live.currentGuid
            syncNativeShuffleInternal(live, curGuid, forceFresh)
            notifyQueueInvalidated()
        }
    }

    private fun notifyQueueInvalidated() {
        for (l in listeners) {
            l.onQueueInvalidated()
        }
    }

    data class LibraryScanProgress(
        val completedSources: Int,
        val totalSources: Int,
        val scannedFiles: Long? = null,
        val sourceName: String? = null,
        val incremental: Boolean = false,
        val changedSources: Int = 0,
        val checkingTags: Boolean = false,
        val checkedFiles: Int = 0,
        val updatedTags: Int = 0,
        val failedTags: Int = 0,
        val incomplete: Boolean = false,
        val idleSeconds: Long = 0
    ) {
        val action: String get() = if (incremental) "增量刷新" else "全量扫描"
        val hasChanges: Boolean get() = changedSources > 0 || updatedTags > 0
        val needsRetry: Boolean get() = failedTags > 0 || incomplete
        val status: String get() = when {
            finished && incremental && needsRetry -> "部分标签未能刷新"
            finished && incremental && !hasChanges -> "未检测到变化"
            finished -> if (incremental) "刷新完成" else "扫描完成"
            waiting -> "等待进度更新"
            checkingTags -> "正在检查歌曲标签"
            totalSources == 0 -> "正在准备$action"
            else -> "正在$action"
        }
        val waiting: Boolean get() = !finished && idleSeconds >= 30
        fun sameCounts(other: LibraryScanProgress) =
            completedSources == other.completedSources && totalSources == other.totalSources && scannedFiles == other.scannedFiles &&
                checkingTags == other.checkingTags && checkedFiles == other.checkedFiles && updatedTags == other.updatedTags

        val singleSource: Boolean get() = totalSources == 1 || (totalSources == 0 && sourceName != null)
        val finished: Boolean get() = !checkingTags && totalSources > 0 && completedSources == totalSources
        val percent: Int? get() =
            if (!checkingTags && totalSources > 0) (completedSources * 100L / totalSources).toInt() else null
    }

    var libraryScanProgress: LibraryScanProgress? = null
        private set
    private var lastScanChange = 0L
    private var pendingSources = emptyList<LibraryScanSource>()
    private val scanWatch = object : Runnable {
        override fun run() {
            val progress = libraryScanProgress?.takeUnless { it.finished } ?: return
            val seconds = (SystemClock.elapsedRealtime() - lastScanChange) / 1000
            if (seconds >= 30) publishLibraryScanProgress(progress.copy(idleSeconds = seconds))
            mainHandler.postDelayed(this, 5_000L)
        }
    }
    private val clearLibraryScanProgress = Runnable { publishLibraryScanProgress(null) }

    internal fun loadLibraryScanScope(
        sourceRootPath: String?,
        tracks: List<LibraryBrowseItem>,
        onLoaded: (LibraryScanScope?) -> Unit
    ) {
        val context = (serviceRef?.get() as? Context)?.applicationContext
        libraryExecutor.execute {
            val scope = TrackCatalog.readLibraryScanScope(context, sourceRootPath, tracks)
            mainHandler.post { onLoaded(scope) }
        }
    }

    internal fun requestLibraryUpdate(sources: List<LibraryScanSource>, incremental: Boolean, onUnavailable: () -> Unit) {
        if (sources.isEmpty() || libraryScanProgress?.finished == false) return
        mainHandler.removeCallbacks(clearLibraryScanProgress)
        pendingSources = sources
        val sourceName = sources.singleOrNull()?.label
        publishLibraryScanProgress(LibraryScanProgress(0, 0, sourceName = sourceName, incremental = incremental))
        val sourceIds = IntArray(sources.size) { sources[it].guid.toInt() }
        libraryExecutor.execute {
            LibrarySnapshot.beginScan()
            if (!HookEntry.requestLibraryUpdate(sourceIds, incremental)) {
                LibrarySnapshot.endScan()
                mainHandler.post {
                    pendingSources = emptyList()
                    publishLibraryScanProgress(null)
                    onUnavailable()
                }
            }
        }
    }

    fun onLibraryScanProgress(completedSources: Int, totalSources: Int, scannedFiles: Long, changedSources: Int) {
        mainHandler.post {
            if (pendingSources.isEmpty()) return@post
            val progress = LibraryScanProgress(
                completedSources,
                totalSources,
                scannedFiles.takeIf { it >= 0 },
                libraryScanProgress?.sourceName,
                incremental = libraryScanProgress?.incremental == true,
                changedSources = changedSources
            )
            if (libraryScanProgress?.sameCounts(progress) == true) return@post
            if (!progress.finished) {
                publishLibraryScanProgress(progress)
                return@post
            }
            val sources = pendingSources
            pendingSources = emptyList()
            val context = (serviceRef?.get() as? Context)?.applicationContext
            if (progress.incremental) publishLibraryScanProgress(progress.copy(checkingTags = true))
            libraryExecutor.execute {
                fun withTags(result: MetadataRefresh.Result, checking: Boolean) = progress.copy(
                    checkingTags = checking, checkedFiles = result.checked, updatedTags = result.updated,
                    failedTags = result.failed, incomplete = result.incomplete
                )
                var libraryChanged = !progress.incremental
                val result = try {
                    MetadataRefresh.refresh(context, sources, progress.incremental) { partial ->
                        mainHandler.post { publishLibraryScanProgress(withTags(partial, true)) }
                    }.also { res ->
                        libraryChanged = !progress.incremental || withTags(res, false).hasChanges
                    }
                } finally {
                    LibrarySnapshot.endScan(forceRefresh = libraryChanged)
                }
                val finished = withTags(result, false)
                resetBrowsePath = libraryChanged
                mainHandler.post {
                    publishLibraryScanProgress(finished)
                    if (libraryChanged) onLibraryDatabaseUpdated()
                    mainHandler.postDelayed(clearLibraryScanProgress, 3_000L)
                }
            }
        }
    }

    private fun publishLibraryScanProgress(progress: LibraryScanProgress?) {
        if (progress == null || progress.finished) {
            mainHandler.removeCallbacks(scanWatch)
        } else if (libraryScanProgress?.sameCounts(progress) != true) {
            lastScanChange = SystemClock.elapsedRealtime()
            mainHandler.removeCallbacks(scanWatch)
            mainHandler.postDelayed(scanWatch, 30_000L)
        }
        libraryScanProgress = progress
        for (listener in listeners) listener.onLibraryScanProgressChanged()
    }

    fun onLibraryDatabaseUpdated() {
        mainHandler.post {
            mainHandler.removeCallbacks(invalidateLibrary)
            mainHandler.postDelayed(invalidateLibrary, 250L)
        }
    }

    fun notifyExternalLibraryChanged(reloadHost: Boolean = true, immediate: Boolean = true) {
        LibrarySnapshot.invalidate()
        mainHandler.post {
            resetBrowsePath = true
            if (reloadHost && (immediate || !hostReloadImmediate)) {
                mainHandler.removeCallbacks(reloadHostLibrary)
                hostReloadImmediate = immediate
                mainHandler.postDelayed(reloadHostLibrary, if (immediate) 150L else 1500L)
            }
            onLibraryDatabaseUpdated()
            serviceRef?.get()?.let { service ->
                runCatching { XposedHelpers.callMethod(service, "j3", "DB_UPDATED", "") }
            }
        }
    }

    internal fun isCurrentPan115Track(guid: Long): Boolean =
        pan115HostTrack?.guid == guid || Pan115Runtime.loaded()?.isPan115Track(guid) == true

    internal fun matchesPan115HostFields(guid: Long, title: String, artist: String, album: String): Boolean {
        val host = pan115HostTrack ?: return false
        return host.guid == guid && title.isNotBlank() && host.title == title &&
            (artist.isBlank() || host.artist == artist) && (album.isBlank() || host.album == album)
    }

    internal fun onPan115TrackEnriched(guid: Long, meta: Pan115CachedMeta, coverFile: File?) {
        mainHandler.post {
            val previous = snapshot
            var updated: PlaybackSnapshot? = null
            var lyricsChanged = false
            publishSnapshot { current ->
                val next = applyPan115PlaybackMetadata(current, guid, meta) ?: return@publishSnapshot null
                lyricsChanged = (next.title != current.title || next.artist != current.artist) &&
                    !current.lyrics.hasPan115LocalLyrics()
                if (lyricsChanged) lyricResolveGen++
                updated = next
                next.takeUnless { it == current }
            }
            val next = updated ?: return@post
            if (next != previous) {
                (serviceRef?.get() as? Context)?.let { MusicMemories.observe(it, snapshot) }
                mediaSession.syncPan115Metadata(previous)
            }
            if (lyricsChanged) loadLyricsAsync(guid, next.title, next.artist)
            if (coverFile != null && next.albumArt == null) {
                libraryExecutor.execute {
                    val bitmap = QueueCoverRepository.decodeSampledFile(coverFile.absolutePath, 512) ?: return@execute
                    mainHandler.post {
                        val prior = snapshot
                        if (publishSnapshot { current ->
                            current.takeIf { it.guid == guid && it.albumArt == null }?.copy(albumArt = bitmap)
                        }) mediaSession.syncPan115Metadata(prior)
                    }
                }
            }
        }
    }

    fun refreshPan115Lyrics(guid: Long) {
        val current = snapshot
        if (guid == current.guid && guid != 0L) loadLyricsAsync(guid, current.title, current.artist)
    }

    private fun syncNativeShuffleInternal(
        initialLive: LiveActiveQueue,
        curGuidHint: Long,
        forceFreshHint: Boolean
    ): LiveActiveQueue {
        synchronized(shuffleLock) {
            if (!initialLive.isShuffled) return initialLive
            val key = "${initialLive.pType}:${initialLive.pGuid}"
            val targetCur = curGuidHint.takeIf { it != 0L } ?: initialLive.currentGuid
            val needFresh = forceFreshHint || pendingFreshShuffle
            val needInitLock = needFresh || key != lockedShuffleContainerKey || lockedShuffleGuids.isEmpty()

            if (needInitLock) {
                HookEntry.applyDeterministicShuffleOrder(null, targetCur, needFresh)
                val updated = HookEntry.getLiveActiveQueue()?.takeIf { it.guids.isNotEmpty() } ?: initialLive
                lockedShuffleContainerKey = key
                lockedShuffleGuids = updated.guids.toMutableList()
                pendingFreshShuffle = false
                return updated
            }

            if (initialLive.guids != lockedShuffleGuids) {
                HookEntry.applyDeterministicShuffleOrder(lockedShuffleGuids.toLongArray(), targetCur, false)
                return HookEntry.getLiveActiveQueue()?.takeIf { it.guids.isNotEmpty() } ?: initialLive
            }
            return initialLive
        }
    }

    fun refreshModes(service: Any) {
        if (serviceRef?.get() !== service) return
        if (modeRefreshQueued.compareAndSet(false, true)) mainHandler.post(modeRefresh)
    }

    // The main looper owns mode commands and their readback. A callback from Neutron
    // can run before the new settings arrive, so wait only for the mode being changed.
    private fun readAndPublishModes() {
        val service = serviceRef?.get() ?: return
        resetModeConfirmationForService(service)
        val now = SystemClock.uptimeMillis()
        if (!modeConfirmation.isShufflePending(now) || !modeConfirmation.isRepeatSettling(now)) {
            val (hostShuffle, hostRepeat) = readModesFromService(service)
            val current = snapshot
            val shuffle = if (modeConfirmation.isShufflePending(now)) current.shuffleEnabled else hostShuffle
            val repeat = modeConfirmation.resolveRepeat(now, hostRepeat)
            if (lastKnownShuffleEnabled != shuffle) {
                val gen = prepareShuffleTransitionState(shuffle)
                publishModes(shuffle, repeat)
                startShuffleTransitionPoll(shuffle, shuffle, gen, SystemClock.elapsedRealtime(), attempt = 0)
            } else {
                publishModes(shuffle, repeat)
            }
        }
        scheduleModeConfirmation(now)
    }

    private fun resetModeConfirmationForService(service: Any) {
        if (modeService?.get() === service) return
        modeService = WeakReference(service)
        modeConfirmation.clear()
    }

    private fun scheduleModeConfirmation(now: Long) {
        mainHandler.removeCallbacks(confirmModes)
        modeConfirmation.nextCheckAt(now)?.let { mainHandler.postAtTime(confirmModes, it) }
    }

    fun toggleShuffle() {
        setShuffleEnabled(!snapshot.shuffleEnabled)
    }

    fun setShuffleEnabled(enabled: Boolean) {
        val block = Runnable {
            val service = serviceRef?.get() ?: return@Runnable
            if (snapshot.shuffleEnabled == enabled) return@Runnable
            savedOrderRequest.incrementAndGet()
            setShuffleMode(service, enabled, remember = true)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) block.run() else mainHandler.post(block)
    }

    private fun setShuffleMode(service: Any, next: Boolean, remember: Boolean) {
        resetModeConfirmationForService(service)
        modeConfirmation.expectShuffle(SystemClock.uptimeMillis())
        val gen = prepareShuffleTransitionState(next)
        publishModes(shuffle = next)
        val started = SystemClock.elapsedRealtime()
        val calledT4 = runCatching { XposedHelpers.callMethod(service, "T4", next) }.isSuccess
        if (!calledT4) appSettingSet("Shuffle", if (next) "1" else "0", true, service.javaClass.classLoader)
        XposedBridge.log("$TAG: setShuffleMode(next=$next) T4 took ${SystemClock.elapsedRealtime() - started}ms")
        startShuffleTransitionPoll(next, next, gen, started, attempt = 0, rememberMode = remember)
        refreshModes(service)
    }

    fun cycleRepeatMode() {
        val block = Runnable {
            val service = serviceRef?.get() ?: return@Runnable
            val next = when (snapshot.repeatMode) {
                RepeatMode.OFF -> RepeatMode.ALL
                RepeatMode.ALL -> RepeatMode.ONE
                RepeatMode.ONE -> RepeatMode.OFF
            }
            resetModeConfirmationForService(service)
            modeConfirmation.expectRepeat(SystemClock.uptimeMillis(), next)
            publishModes(repeat = next)

            val cl = service.javaClass.classLoader
            when (next) {
                RepeatMode.OFF -> {
                    appSettingSet("LoopMode", "None", true, cl)
                    runCatching { XposedHelpers.setBooleanField(service, "H", false) }
                }
                RepeatMode.ALL -> {
                    appSettingSet("LoopMode", "List", true, cl)
                    runCatching { XposedHelpers.setIntField(service, "I", 3) }
                    runCatching { XposedHelpers.setBooleanField(service, "H", true) }
                }
                RepeatMode.ONE -> {
                    appSettingSet("LoopMode", "Track", true, cl)
                    runCatching { XposedHelpers.setIntField(service, "I", 4) }
                    runCatching { XposedHelpers.setBooleanField(service, "H", true) }
                }
            }
            refreshModes(service)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) block.run() else mainHandler.post(block)
    }

    private fun updateActiveContainerFromMediaId(mediaId: String?) {
        if (mediaId.isNullOrBlank()) return
        val pType = NeutronLibraryBrowser.PTYPE_REGEX.find(mediaId)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val pGuid = NeutronLibraryBrowser.PGUID_REGEX.find(mediaId)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        if (pType > 0 && (pGuid != 0L || pType in setOf(6, 19, 20, 27))) {
            activeContainerType = pType
            activeContainerGuid = pGuid
        }
    }

    fun loadQueueAndHistoryAsync(
        includeHistory: Boolean = true,
        onLoaded: (queue: List<QueueTrackItem>, history: List<QueueTrackItem>?) -> Unit
    ) {
        val service = serviceRef?.get()
        val ctx = (service as? Context)?.applicationContext ?: (service as? Context)
        val snap = snapshot
        val currentGuid = snap.guid
        val shuffleEnabled = snap.shuffleEnabled
        val seed = shuffleSessionSeed
        val memHistory = if (includeHistory) synchronized(historyLock) { sessionHistory.toList() } else emptyList()
        queueExecutor.execute {
            val tLoad = SystemClock.elapsedRealtime()
            val nativeActive = HookEntry.getLiveActiveContainer()
            val livePType = nativeActive?.second?.takeIf { it > 0 } ?: activeContainerType
            val livePGuid = nativeActive?.first?.takeIf { nativeActive.second > 0 } ?: activeContainerGuid
            if (livePType > 0 && (livePGuid != 0L || livePType in setOf(6, 19, 20, 27))) {
                activeContainerType = livePType
                activeContainerGuid = livePGuid
            }

            val nowMs = SystemClock.elapsedRealtime()
            val prefetched = prefetchedLiveQueue?.takeIf {
                (nowMs - prefetchedLiveQueueAtMs) < 1500L && it.isShuffled == shuffleEnabled &&
                    it.currentGuid == currentGuid && it.pType == livePType && it.pGuid == livePGuid
            }
            val fromPrefetch = prefetched != null
            if (fromPrefetch) {
                prefetchedLiveQueue = null
            }

            val liveRaw = prefetched ?: HookEntry.getLiveActiveQueue()
            val nativeItems: List<QueueTrackItem> = if (liveRaw != null &&
                liveRaw.guids.isNotEmpty() &&
                liveRaw.isShuffled == shuffleEnabled
            ) {
                val synced = if (shuffleEnabled && liveRaw.isShuffled && !(fromPrefetch && !pendingFreshShuffle)) {
                    syncNativeShuffleInternal(liveRaw, currentGuid, forceFreshHint = false)
                } else {
                    liveRaw
                }
                if (synced.pType > 0 && (synced.pGuid != 0L || synced.pType in setOf(6, 19, 20, 27))) {
                    activeContainerType = synced.pType
                    activeContainerGuid = synced.pGuid
                }
                val playingGuid = currentGuid.takeIf { it != 0L } ?: synced.currentGuid
                QueueRepository.enrichOrderedGuids(
                    context = ctx,
                    guids = QueueRepository.orderLiveQueueGuids(synced, playingGuid),
                    currentGuid = playingGuid,
                    pType = synced.pType,
                    pGuid = synced.pGuid
                )
            } else {
                emptyList()
            }
            var fallbackHistory: List<QueueTrackItem>? = null
            val queueItems: List<QueueTrackItem> = nativeItems.ifEmpty {
                val resolved = QueueRepository.resolveQueueAndHistory(
                    context = ctx,
                    currentGuid = currentGuid,
                    livePType = livePType,
                    livePGuid = livePGuid,
                    plistPosRaw = null,
                    shuffleEnabled = shuffleEnabled,
                    shuffleSeed = seed,
                    memHistory = memHistory,
                    includeHistory = includeHistory
                )
                fallbackHistory = resolved.second
                resolved.first.also { items ->
                    if (activeContainerType == 0) {
                        updateActiveContainerFromMediaId(items.firstOrNull()?.mediaId)
                    }
                }
            }
            val historyItems = if (includeHistory) {
                fallbackHistory ?: QueueRepository.queryHistoryMerged(ctx, currentGuid, memHistory)
            } else {
                null
            }
            XposedBridge.log(
                "$TAG: loadQueueAndHistoryAsync(shuf=$shuffleEnabled, hist=$includeHistory) count=${queueItems.size} took ${SystemClock.elapsedRealtime() - tLoad}ms"
            )
            onLoaded(queueItems, historyItems)
        }
    }

    fun loadQueueAsync(onLoaded: (List<QueueTrackItem>) -> Unit) {
        loadQueueAndHistoryAsync(includeHistory = false) { queue, _ -> onLoaded(queue) }
    }

    // Accessed exclusively on libraryExecutor. Neutron may otherwise reuse
    // the last open folder even after its database membership changed.
    private var resetBrowsePath = false

    fun browseLibraryAsync(
        tab: QueueTab,
        path: String?,
        onLoaded: (List<LibraryBrowseItem>) -> Unit
    ) {
        val service = serviceRef?.get()
        val ctx = (service as? Context)?.applicationContext ?: (service as? Context)
        val mpCls = findNeutronMPClass(service?.javaClass?.classLoader)
        val curGuid = snapshot.guid
        libraryExecutor.execute {
            if (mpCls == null) {
                onLoaded(emptyList())
                return@execute
            }
            if (tab == QueueTab.BPM) {
                onLoaded(BpmCatalog.browse(ctx, path, curGuid))
                return@execute
            }
            val refreshPlaylist = resetBrowsePath && tab == QueueTab.PLAYLISTS
            if (refreshPlaylist) {
                resetBrowsePath = false
                if (path != null) NeutronLibraryBrowser.browseTabRoot(mpCls, ctx, tab, curGuid)
            }
            val items = if (path == null) {
                NeutronLibraryBrowser.browseTabRoot(mpCls, ctx, tab, curGuid)
            } else {
                NeutronLibraryBrowser.browseMlibPath(mpCls, ctx, path, curGuid)
            }
            onLoaded(items)
        }
    }

    internal fun browseContainerTrackGuids(
        context: Context?,
        browsePath: String,
        maxDepth: Int = 6,
        maxCalls: Int = 64
    ): List<Long> {
        if (browsePath.isBlank()) return emptyList()
        val service = serviceRef?.get()
        val ctx = context?.applicationContext ?: (service as? Context)?.applicationContext ?: (service as? Context)
        val mpCls = findNeutronMPClass(service?.javaClass?.classLoader ?: ctx?.classLoader) ?: return emptyList()
        return runCatching {
            libraryExecutor.submit<List<Long>> {
                val collected = LinkedHashSet<Long>()
                val visited = HashSet<String>()
                val queue = ArrayDeque<Pair<String, Int>>()
                queue.add(browsePath to 0)
                visited.add(browsePath)
                var calls = 0
                while (queue.isNotEmpty() && calls < maxCalls) {
                    val (path, depth) = queue.removeFirst()
                    calls++
                    val children = NeutronLibraryBrowser.browseMlibPath(mpCls, ctx, path, 0L)
                    for (child in children) {
                        if (!child.isGroup) {
                            if (child.guid != 0L) collected.add(child.guid)
                        } else if (depth < maxDepth && child.browsePath.isNotBlank() && visited.add(child.browsePath)) {
                            queue.add(child.browsePath to (depth + 1))
                        }
                    }
                }
                collected.toList()
            }.get(15, java.util.concurrent.TimeUnit.SECONDS)
        }.getOrDefault(emptyList())
    }

    /**
     * 在“歌单”标签中定位正在播放歌曲所在的层级。
     * 在 [libraryExecutor] 上串行执行，调用方负责在主线程应用结果。
     */
    internal fun locatePlaylistTrackAsync(
        targetGuid: Long,
        cachedRootItems: List<LibraryBrowseItem>?,
        isCancelled: () -> Boolean,
        onResolved: (PlaylistLocateResult) -> Unit
    ) {
        val service = serviceRef?.get()
        val ctx = (service as? Context)?.applicationContext ?: (service as? Context)
        val mpCls = findNeutronMPClass(service?.javaClass?.classLoader)
        libraryExecutor.execute {
            if (isCancelled() || mpCls == null || targetGuid == 0L) {
                onResolved(PlaylistLocateResult(false, emptyList(), null))
                return@execute
            }
            val live = runCatching { HookEntry.getLiveActiveContainer() }.getOrNull()
            val liveType = live?.second?.takeIf { it > 0 } ?: activeContainerType
            val liveGuid = live?.takeIf { it.second > 0 }?.first?.takeIf { it != 0L }
                ?: activeContainerGuid
            val started = SystemClock.elapsedRealtime()
            val result = runCatching {
                NeutronLibraryBrowser.resolvePlaylistTrackChain(
                    mpCls = mpCls,
                    context = ctx,
                    targetGuid = targetGuid,
                    liveActiveType = liveType,
                    liveActiveGuid = liveGuid,
                    cachedRootItems = if (resetBrowsePath) null else cachedRootItems,
                    isCancelled = isCancelled
                )
            }.getOrElse {
                XposedBridge.log("$TAG: playlist locate failed for $targetGuid: ${it.message}")
                PlaylistLocateResult(false, emptyList(), null)
            }
            if (!isCancelled()) {
                XposedBridge.log(
                    "$TAG: playlist locate target=$targetGuid live=$liveType/$liveGuid " +
                        "found=${result.found} levels=${result.levels.size} " +
                        "took=${SystemClock.elapsedRealtime() - started}ms"
                )
            }
            onResolved(result)
        }
    }

    private fun BrowsePlayOrderPlan.matchesContainer(pType: Int, pGuid: Long): Boolean =
        BrowseQueueOrderPlanner.containersMatch(pType, pGuid, containerType, containerGuid)

    // 调用方持有 pendingLinearOrderLock。类型 9 和 10 是同一容器的两种表示。
    private fun lastOverlayOrderMatches(pType: Int, pGuid: Long): Boolean {
        val key = lastOverlaySortedContainerKey ?: return false
        return if (pType in 9..10) key == "9:$pGuid" || key == "10:$pGuid" else key == "$pType:$pGuid"
    }

    private fun observeBrowseContainer(pType: Int, pGuid: Long, gen: Long) {
        synchronized(pendingLinearOrderLock) {
            if (gen != browseOrderGen.get()) return
            val previous = lastObservedBrowseContainer
            lastObservedBrowseContainer = pType to pGuid
            // 宿主可能仍在构建新队列。再次读到上一容器时，保留新点播的等待计划。
            if (previous != null &&
                BrowseQueueOrderPlanner.containersMatch(pType, pGuid, previous.first, previous.second)
            ) return
            if (pendingLinearOrder?.matchesContainer(pType, pGuid) == false ||
                (lastOverlaySortedContainerKey != null && !lastOverlayOrderMatches(pType, pGuid))
            ) {
                pendingLinearOrder = null
                lastOverlaySortedContainerKey = null
                prefetchedLiveQueue = null
                browseOrderGen.incrementAndGet()
            }
        }
    }

    internal fun libraryPlayRequestId(): Long = savedOrderRequest.get()

    fun playLibraryTrack(item: LibraryBrowseItem, orderPlan: BrowsePlayOrderPlan? = null) {
        val service = serviceRef?.get() ?: return
        val mpCls = findNeutronMPClass(service.javaClass.classLoader) ?: return
        val mediaId = item.playMediaId.takeIf { it.isNotBlank() } ?: return
        savedOrderRequest.incrementAndGet()
        val (newPType, newPGuid) = BrowseQueueOrderPlanner.resolveContainerIdentity(item)
        val newKey = if (newPType > 0) "$newPType:$newPGuid" else ""
        val gen: Long
        val planToApply: BrowsePlayOrderPlan?
        synchronized(pendingLinearOrderLock) {
            gen = browseOrderGen.incrementAndGet()
            prefetchedLiveQueue = null
            val wasOverlaySorted = lastOverlayOrderMatches(newPType, newPGuid)
            if (!wasOverlaySorted) lastOverlaySortedContainerKey = null
            pendingLinearOrder = orderPlan?.takeUnless { it.sortMode == BrowseSortMode.NEUTRON_DEFAULT }
            planToApply = orderPlan?.takeIf { it.sortMode != BrowseSortMode.NEUTRON_DEFAULT || wasOverlaySorted }
        }
        synchronized(shuffleLock) {
            if (newKey.isNotEmpty() && newKey != lockedShuffleContainerKey) {
                lockedShuffleGuids.clear()
                lockedShuffleContainerKey = ""
            }
        }
        updateActiveContainerFromMediaId(mediaId)
        val block = Runnable {
            runCatching {
                XposedHelpers.callStaticMethod(mpCls, "APPMlibTreeLeaf", mediaId, "play")
            }.onSuccess {
                val context = service as? Context
                if (context != null && (orderPlan == null || orderPlan.sortMode == BrowseSortMode.NEUTRON_DEFAULT)) {
                    queueExecutor.execute {
                        if (gen == browseOrderGen.get()) {
                            BrowseQueueOrderFile(context).clear()
                        }
                    }
                }
                if (planToApply != null && HookEntry.isNativeHookReady()) {
                    scheduleBrowseOrderApply(planToApply, gen, attempt = 0, isPostVerify = false)
                }
            }.onFailure {
                synchronized(pendingLinearOrderLock) {
                    if (gen == browseOrderGen.get()) pendingLinearOrder = null
                }
                XposedBridge.log("$TAG: playLibraryTrack failed for $mediaId: ${it.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) block.run() else mainHandler.post(block)
    }

    private fun scheduleSavedBrowseOrderRestore(service: Any, request: Long, restoreMode: Boolean = false) {
        val context = service as? Context ?: return
        queueExecutor.execute {
            if (!isSavedOrderRequestCurrent(service, request)) return@execute
            val saved = BrowseQueueOrderFile(context).load() ?: return@execute
            pollSavedBrowseOrder(service, saved, request, restoreMode, 0)
        }
    }

    private fun isSavedOrderRequestCurrent(service: Any, request: Long): Boolean =
        request == savedOrderRequest.get() && serviceRef?.get() === service

    private fun pollSavedBrowseOrder(
        service: Any,
        saved: SavedBrowseQueueOrder,
        request: Long,
        restoreMode: Boolean,
        attempt: Int
    ) {
        val delay = if (restoreMode && attempt == 0) 1200L else SAVED_ORDER_POLL_DELAYS_MS[attempt]
        mainHandler.postDelayed({
            queueExecutor.execute {
                if (!isSavedOrderRequestCurrent(service, request)) return@execute
                val active = HookEntry.getLiveActiveContainer()
                val live = active?.takeIf {
                    BrowseQueueOrderPlanner.containersMatch(it.second, it.first, saved.type, saved.guid)
                }?.let { HookEntry.getLiveActiveQueue() }
                if (live != null && (!restoreMode || live.currentGuid == snapshot.guid) && saved.matches(live)) {
                    if (restoreMode && live.isShuffled != saved.shuffled) {
                        mainHandler.post {
                            if (!isSavedOrderRequestCurrent(service, request)) return@post
                            val current = HookEntry.getLiveActiveContainer() ?: return@post
                            if (BrowseQueueOrderPlanner.containersMatch(current.second, current.first, saved.type, saved.guid) &&
                                current.third != saved.shuffled) {
                                setShuffleMode(service, saved.shuffled, remember = false)
                            }
                        }
                        return@execute
                    }
                    if (live.isShuffled || restoreSavedBrowseOrder(saved, live, browseOrderGen.get())) return@execute
                }
                if (attempt + 1 < SAVED_ORDER_POLL_DELAYS_MS.size) {
                    pollSavedBrowseOrder(service, saved, request, restoreMode, attempt + 1)
                }
            }
        }, delay)
    }

    private fun restoreSavedBrowseOrder(saved: SavedBrowseQueueOrder, live: LiveActiveQueue, gen: Long): Boolean {
        val plan = saved.restorePlan(live) ?: return false
        val outcome = applyBrowseLinearOrder(plan, gen, live, persist = false)
        if (!outcome.hasAppliedOrder) return false
        synchronized(pendingLinearOrderLock) {
            if (gen != browseOrderGen.get()) return false
            pendingLinearOrder = plan
        }
        if (outcome != LinearReorderOutcome.ALREADY_ORDERED) notifyQueueInvalidated()
        return true
    }

    private val LinearReorderOutcome.hasAppliedOrder: Boolean
        get() = this == LinearReorderOutcome.ALREADY_ORDERED ||
            this == LinearReorderOutcome.REORDERED_LIS ||
            this == LinearReorderOutcome.REORDERED_SEQUENTIAL_FALLBACK

    private fun scheduleBrowseOrderApply(
        plan: BrowsePlayOrderPlan,
        gen: Long,
        attempt: Int,
        isPostVerify: Boolean
    ) {
        val delay = if (isPostVerify) BROWSE_ORDER_VERIFY_DELAY_MS else BROWSE_ORDER_POLL_DELAYS_MS[attempt]
        mainHandler.postDelayed({
            queueExecutor.execute {
                if (gen != browseOrderGen.get()) return@execute
                val live = HookEntry.getLiveActiveQueue()
                if (live == null || !plan.matchesContainer(live.pType, live.pGuid) || live.currentGuid != plan.clickedGuid) {
                    if (!isPostVerify && attempt + 1 < BROWSE_ORDER_POLL_DELAYS_MS.size) {
                        scheduleBrowseOrderApply(plan, gen, attempt + 1, isPostVerify = false)
                    }
                    return@execute
                }
                observeBrowseContainer(live.pType, live.pGuid, gen)
                // 宿主可能先公布当前曲目，再填充完整队列。
                if (!BrowseQueueOrderPlanner.sameUniqueGuidSet(live.guids, plan.desiredGuids)) {
                    if (!isPostVerify && attempt + 1 < BROWSE_ORDER_POLL_DELAYS_MS.size) {
                        scheduleBrowseOrderApply(plan, gen, attempt + 1, isPostVerify = false)
                    } else {
                        XposedBridge.log("$TAG: browseQueueOrder container=${plan.containerKey} GUID set mismatch")
                    }
                    return@execute
                }

                if (live.isShuffled || lastKnownShuffleEnabled) {
                    saveBrowseOrder(plan, gen, shuffled = live.isShuffled)
                    return@execute
                }

                val outcome = applyBrowseLinearOrder(plan, gen, live, persist = !isPostVerify)
                when (outcome) {
                    LinearReorderOutcome.ALREADY_ORDERED,
                    LinearReorderOutcome.REORDERED_LIS,
                    LinearReorderOutcome.REORDERED_SEQUENTIAL_FALLBACK -> {
                        if (outcome != LinearReorderOutcome.ALREADY_ORDERED) notifyQueueInvalidated()
                        if (!isPostVerify && plan.sortMode != BrowseSortMode.NEUTRON_DEFAULT) {
                            scheduleBrowseOrderApply(plan, gen, attempt = 0, isPostVerify = true)
                        }
                    }
                    LinearReorderOutcome.ABORTED_MOVE_FAILED,
                    LinearReorderOutcome.FAILED_VERIFY_MISMATCH -> notifyQueueInvalidated()
                    else -> Unit
                }
            }
        }, delay)
    }

    private fun applyBrowseLinearOrder(
        plan: BrowsePlayOrderPlan,
        gen: Long,
        initialQueue: LiveActiveQueue? = null,
        persist: Boolean = true
    ): LinearReorderOutcome {
        val started = SystemClock.elapsedRealtime()
        val outcome = BrowseQueueOrderPlanner.applyLinearOrder(
            desiredGuids = plan.desiredGuids,
            expectedType = plan.containerType,
            expectedGuid = plan.containerGuid,
            currentQueueProvider = { HookEntry.getLiveActiveQueue() },
            containerCheck = { HookEntry.getLiveActiveContainer() },
            isCancelled = { gen != browseOrderGen.get() },
            moveBatch = HookEntry::applyLinearQueueMoves,
            initialQueue = initialQueue
        )
        XposedBridge.log(
            "$TAG: browseQueueOrder container=${plan.containerKey} sort=${plan.sortMode} outcome=$outcome" +
                " count=${plan.desiredGuids.size} took ${SystemClock.elapsedRealtime() - started}ms"
        )
        when (outcome) {
            LinearReorderOutcome.ALREADY_ORDERED,
            LinearReorderOutcome.REORDERED_LIS,
            LinearReorderOutcome.REORDERED_SEQUENTIAL_FALLBACK -> {
                val latest = HookEntry.getLiveActiveQueue()
                synchronized(pendingLinearOrderLock) {
                    if (gen != browseOrderGen.get()) return LinearReorderOutcome.ABORTED_CANCELLED
                    lastOverlaySortedContainerKey = plan.containerKey.takeUnless {
                        plan.sortMode == BrowseSortMode.NEUTRON_DEFAULT
                    }
                    prefetchedLiveQueue = latest?.takeIf {
                        !it.isShuffled && plan.matchesContainer(it.pType, it.pGuid)
                    }
                    prefetchedLiveQueueAtMs = SystemClock.elapsedRealtime()
                }
                if (persist) saveBrowseOrder(plan, gen)
            }
            LinearReorderOutcome.ABORTED_MOVE_FAILED,
            LinearReorderOutcome.FAILED_VERIFY_MISMATCH -> {
                // 失败可能发生在部分移动之后，清掉旧缓存，让界面读取宿主实际顺序。
                synchronized(pendingLinearOrderLock) {
                    if (gen == browseOrderGen.get()) prefetchedLiveQueue = null
                }
            }
            else -> Unit
        }
        return outcome
    }

    private fun saveBrowseOrder(plan: BrowsePlayOrderPlan, gen: Long, shuffled: Boolean = false) {
        val context = serviceRef?.get() as? Context ?: return
        if (plan.sortMode == BrowseSortMode.NEUTRON_DEFAULT || gen != browseOrderGen.get()) return
        BrowseQueueOrderFile(context).save(
            SavedBrowseQueueOrder(plan.containerType, plan.containerGuid, plan.sortMode, plan.desiredGuids, shuffled)
        )
    }

    private fun rememberSavedShuffleMode(shuffled: Boolean, container: Triple<Long, Int, Boolean>) {
        val context = serviceRef?.get() as? Context ?: return
        val file = BrowseQueueOrderFile(context)
        val saved = file.load() ?: return
        if (saved.shuffled != shuffled &&
            BrowseQueueOrderPlanner.containersMatch(container.second, container.first, saved.type, saved.guid)
        ) file.save(saved.copy(shuffled = shuffled))
    }

    fun reorderActiveQueueTrack(
        fromGuid: Long,
        toGuid: Long,
        placeAfter: Boolean,
        updatedDisplayOrderGuids: List<Long>,
        pTypeOverride: Int = 0,
        pGuidOverride: Long = 0L
    ) {
        savedOrderRequest.incrementAndGet()
        val gen = synchronized(pendingLinearOrderLock) {
            pendingLinearOrder = null
            prefetchedLiveQueue = null
            browseOrderGen.incrementAndGet()
        }
        val service = serviceRef?.get()
        val ctx = (service as? Context)?.applicationContext ?: (service as? Context)
        queueExecutor.execute {
            val moved = HookEntry.moveLiveActiveQueueTrack(fromGuid, toGuid, placeAfter)
            val live = HookEntry.getLiveActiveQueue()
            if (moved && live != null && ctx != null && gen == browseOrderGen.get()) {
                val file = BrowseQueueOrderFile(ctx)
                val saved = file.load()
                if (saved?.restorePlan(live) != null) file.save(saved.copy(guids = live.guids))
            }
            if (live != null && live.isShuffled) {
                synchronized(shuffleLock) {
                    lockedShuffleContainerKey = "${live.pType}:${live.pGuid}"
                    lockedShuffleGuids = live.guids.toMutableList()
                }
            }
            val effType = if (live != null && live.pType > 0) live.pType else pTypeOverride
            val effGuid = if (live != null && live.pGuid != 0L) live.pGuid else pGuidOverride
            if ((effType == 2 || effType == 7) && effGuid != 0L && updatedDisplayOrderGuids.isNotEmpty()) {
                val persistGuids = if (live != null && !live.isShuffled && live.guids.isNotEmpty()) {
                    live.guids
                } else {
                    updatedDisplayOrderGuids
                }
                QueueRepository.persistPlaylistTrackOrder(ctx, effType, effGuid, persistGuids)
            }
            XposedBridge.log("$TAG: reorderActiveQueueTrack from=$fromGuid to=$toGuid after=$placeAfter moved=$moved")
        }
    }

    private fun rememberInsertedShuffleOrder(queue: LiveActiveQueue) {
        if (!queue.isShuffled) return
        lockedShuffleContainerKey = "${queue.pType}:${queue.pGuid}"
        lockedShuffleGuids = queue.guids.toMutableList()
        pendingFreshShuffle = false
    }

    fun addToActiveQueue(context: Context, playLater: Boolean, loadGuids: () -> List<Long>) {
        addToActiveQueue(context, playLater, onResult = { _, _ -> }, loadGuids = loadGuids)
    }

    internal fun addToActiveQueue(
        context: Context,
        playLater: Boolean,
        onResult: (added: Int, requested: Int) -> Unit,
        loadGuids: () -> List<Long>
    ) {
        val appContext = context.applicationContext
        queueExecutor.execute {
            val container = HookEntry.getLiveActiveContainer()
            val guids = if (container == null) emptyList() else runCatching(loadGuids).getOrDefault(emptyList())
            val added = when {
                container == null -> -2
                guids.isEmpty() -> 0
                else -> {
                    val before = HookEntry.getLiveActiveQueue()
                    if (before == null) {
                        -2
                    } else if (before.pType != container.second || before.pGuid != container.first) {
                        -3
                    } else {
                        val result = synchronized(shuffleLock) {
                            val result = HookEntry.insertActiveQueueTracks(
                                guids.toLongArray(), playLater, before
                            )
                            if (result > 0) {
                                val after = HookEntry.getLiveActiveQueue()
                                if (after != null && after.pType == before.pType && after.pGuid == before.pGuid) {
                                    rememberInsertedShuffleOrder(after)
                                }
                            }
                            result
                        }
                        if (result > 0) {
                            savedOrderRequest.incrementAndGet()
                            synchronized(pendingLinearOrderLock) {
                                pendingLinearOrder = null
                                prefetchedLiveQueue = null
                                browseOrderGen.incrementAndGet()
                            }
                            notifyQueueInvalidated()
                        }
                        result
                    }
                }
            }
            mainHandler.post {
                onResult(added, guids.size)
                val message = when {
                    added == -1 -> "此版本的中子播放器暂不支持加入队列"
                    added == -2 -> "请先播放一首歌曲，建立播放队列"
                    added == -4 -> "当前播放队列暂时无法插入曲目"
                    added == -3 -> "播放队列已切换，请重试"
                    added == 0 -> "无法加入播放队列"
                    added < guids.size -> "已加入 ${added} 首，${guids.size - added} 首未加入"
                    playLater && added > 1 -> "已将 ${added} 首歌曲加入稍后播放"
                    playLater -> "已加入稍后播放"
                    else -> "已将 ${added} 首歌曲加入队列"
                }
                android.widget.Toast.makeText(appContext, message, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun closeNativeLyricsIfOpen(activity: Activity) {
        if (!HookEntry.isNativeLyricsWidgetOpen() && !isNativeLyricsOpen) return
        val mpCls = findNeutronMPClass(activity.classLoader ?: serviceRef?.get()?.javaClass?.classLoader) ?: return
        val renderMgr = runCatching { XposedHelpers.getObjectField(activity, "a") }.getOrNull() ?: return
        val glView = findGlSurfaceViewField(renderMgr) ?: return
        val action = Runnable {
            if (HookEntry.isNativeLyricsWidgetOpen()) {
                runCatching { XposedHelpers.callStaticMethod(mpCls, "UIOnBackButton") }
            }
        }
        val posted = runCatching { XposedHelpers.callMethod(glView, "p", action) }.isSuccess
        if (!posted) {
            runCatching { XposedHelpers.callMethod(glView, "queueEvent", action) }
        }
    }

    private fun findGlSurfaceViewField(renderMgr: Any): Any? {
        runCatching { XposedHelpers.getObjectField(renderMgr, "g") }.getOrNull()?.let { candidate ->
            if (candidate.javaClass.methods.any { it.name == "p" && it.parameterCount == 1 }) {
                return candidate
            }
        }
        for (f in renderMgr.javaClass.declaredFields) {
            f.isAccessible = true
            val v = runCatching { f.get(renderMgr) }.getOrNull() ?: continue
            val name = v.javaClass.name
            if (name.contains("GLSurfaceView") ||
                v.javaClass.superclass?.name?.contains("GLSurfaceView") == true
            ) {
                return v
            }
        }
        return null
    }

    fun playQueueTrack(item: QueueTrackItem, queueList: List<QueueTrackItem>) {
        val request = savedOrderRequest.incrementAndGet()
        synchronized(pendingLinearOrderLock) {
            prefetchedLiveQueue = null
            browseOrderGen.incrementAndGet()
        }
        val service = serviceRef?.get() ?: return
        val cl = service.javaClass.classLoader
        val mpCls = findNeutronMPClass(cl)
        val rawMediaId = item.mediaId ?: cachedMediaIdMap[item.title.lowercase()]
        val mediaId = if (!rawMediaId.isNullOrBlank()) {
            rawMediaId
        } else if (item.guid != 0L && activeContainerType > 0) {
            "PGUID:$activeContainerGuid;PTYPE:$activeContainerType;EGUID:${item.guid};EPRGR:0!"
        } else null
        updateActiveContainerFromMediaId(mediaId)
        XposedBridge.log("$TAG: playQueueTrack title=${item.title} guid=${item.guid} mediaId=$mediaId")
        val block = Runnable {
            if (mpCls != null && !mediaId.isNullOrBlank()) {
                try {
                    XposedHelpers.callStaticMethod(mpCls, "APPMlibTreeLeaf", mediaId, "play")
                    if (snapshot.shuffleEnabled) {
                        mainHandler.postDelayed({ scheduleShuffleSync(forceFresh = false, retriesLeft = 2) }, 140L)
                    } else {
                        scheduleSavedBrowseOrderRestore(service, request)
                    }
                    return@Runnable
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG: APPMlibTreeLeaf play failed for $mediaId: ${t.message}")
                }
            }
            if (!snapshot.shuffleEnabled) {
                val curIdx = queueList.indexOfFirst { it.guid == snapshot.guid }
                val dstIdx = queueList.indexOfFirst { it.guid == item.guid }
                if (curIdx >= 0 && dstIdx >= 0 && curIdx != dstIdx) {
                    val delta = dstIdx - curIdx
                    val cmd = if (delta > 0) 2 else 3
                    val steps = kotlin.math.abs(delta).coerceAtMost(8)
                    for (i in 0 until steps) {
                        mainHandler.postDelayed({
                            runCatching { XposedHelpers.callStaticMethod(service.javaClass, "E", service, cmd) }
                        }, i * 180L)
                    }
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) block.run() else mainHandler.post(block)
    }
}
