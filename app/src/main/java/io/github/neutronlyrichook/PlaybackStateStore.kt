package io.github.neutronlyrichook

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.Rating
import android.media.session.MediaSession
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object PlaybackStateStore {
    private const val TAG = "NeutronLyricHook"

    interface Listener {
        fun onSnapshotChanged(snapshot: PlaybackSnapshot)
        fun onLyricsScreenStateChanged(open: Boolean)
        fun onQueueInvalidated() {}
    }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val lyricExecutor = Executors.newSingleThreadExecutor()
    private val queueExecutor = Executors.newSingleThreadExecutor()
    private val aiTranslateExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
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
    private var lastResolvedGuid: Long = Long.MIN_VALUE

    @Volatile
    private var lastResolvedTitle: String = ""

    @Volatile
    private var localProviderTitle: String = ""

    @Volatile
    private var localProviderLyrics: ParsedLyrics? = null

    @Volatile
    private var ignoreModeRefreshUntilMs: Long = 0L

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

    @Volatile
    private var shuffleTransitionTarget: Boolean? = null

    @Volatile
    private var prefetchedLiveQueue: LiveActiveQueue? = null

    @Volatile
    private var prefetchedLiveQueueAtMs: Long = 0L

    @Volatile
    private var mediaSessionRef: WeakReference<MediaSession>? = null

    @Volatile
    private var heartTypeAppliedSessionHash: Int = 0

    @Volatile
    private var lastMediaMetadata: MediaMetadata? = null

    @Volatile
    private var lastSyncedHeartState: Boolean? = null

    fun isShuffleTransitionInProgress(): Boolean = shuffleTransitionTarget != null

    fun onMediaSessionObserved(session: MediaSession) {
        mediaSessionRef = WeakReference(session)
        val idHash = System.identityHashCode(session)
        if (heartTypeAppliedSessionHash != idHash) {
            heartTypeAppliedSessionHash = idHash
            HookEntry.applyHeartRatingType(session)
        }
    }

    fun decorateMediaMetadataWithHeart(orig: MediaMetadata): MediaMetadata {
        lastMediaMetadata = orig
        val metaTitle = runCatching { orig.getString(MediaMetadata.METADATA_KEY_TITLE) }.getOrNull().orEmpty()
        val isFav = if (metaTitle.isBlank() || snapshot.title.isBlank() || metaTitle == snapshot.title) {
            snapshot.isFavorited
        } else {
            val origRating = runCatching {
                orig.getRating(MediaMetadata.METADATA_KEY_USER_RATING)
                    ?: orig.getRating(MediaMetadata.METADATA_KEY_RATING)
            }.getOrNull()
            if (origRating != null && origRating.ratingStyle == Rating.RATING_5_STARS && origRating.isRated) {
                origRating.starRating >= 5f
            } else {
                snapshot.isFavorited
            }
        }
        lastSyncedHeartState = isFav
        return MediaMetadata.Builder(orig)
            .putRating(MediaMetadata.METADATA_KEY_USER_RATING, Rating.newHeartRating(isFav))
            .build()
    }

    private fun syncMediaSessionFavoriteRating(force: Boolean = false) {
        val block = Runnable {
            val session = mediaSessionRef?.get() ?: return@Runnable
            val baseMeta = lastMediaMetadata ?: return@Runnable
            val isFav = snapshot.isFavorited
            if (!force && lastSyncedHeartState == isFav) return@Runnable
            val updatedMeta = MediaMetadata.Builder(baseMeta)
                .putRating(MediaMetadata.METADATA_KEY_USER_RATING, Rating.newHeartRating(isFav))
                .build()
            lastSyncedHeartState = isFav
            HookEntry.pushHeartRatingToMediaSession(session, updatedMeta)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) block.run() else mainHandler.post(block)
    }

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
    }

    fun detachService(service: Any) {
        if (serviceRef?.get() === service) {
            serviceRef = null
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
            val (shuffleOn, repeatMode) = readModesFromService(service)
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
                ratingOverride = rating,
                shuffleOverride = shuffleOn,
                repeatOverride = repeatMode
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
        ratingOverride: Int? = null,
        shuffleOverride: Boolean? = null,
        repeatOverride: RepeatMode? = null
    ) {
        serviceRef = WeakReference(service)
        val isPlaying = (state and 1) == 1
        val trackChanged = guid != snapshot.guid || title != snapshot.title
        val resolvedArt = albumArt ?: if (trackChanged) {
            runCatching { XposedHelpers.callMethod(service, "q2") as? Bitmap }.getOrNull()
        } else {
            snapshot.albumArt
        }
        val liveRating = ratingOverride
            ?: runCatching { XposedHelpers.getIntField(service, "t") }.getOrDefault(
                if (trackChanged) 0 else snapshot.rating
            )
        val modes = if (shuffleOverride != null && repeatOverride != null) {
            shuffleOverride to repeatOverride
        } else {
            readModesFromService(service)
        }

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
        if (trackChanged) {
            HookEntry.getLiveActiveContainer()?.let { (liveGuid, liveType, _) ->
                if (liveType > 0 && (liveGuid != 0L || liveType in setOf(6, 19, 20, 27))) {
                    activeContainerGuid = liveGuid
                    activeContainerType = liveType
                }
            }
        }
        onShuffleTransition(lastKnownShuffleEnabled, modes.first)
        val updated = previous.copy(
            guid = guid,
            title = title,
            artist = artist,
            album = album,
            positionMs = posMs.coerceAtLeast(0L),
            durationMs = durationMs.coerceAtLeast(0L),
            isPlaying = isPlaying,
            rating = liveRating.coerceIn(0, 5),
            shuffleEnabled = modes.first,
            repeatMode = modes.second,
            positionUpdatedRealtimeMs = SystemClock.elapsedRealtime(),
            albumArt = resolvedArt,
            lyrics = if (trackChanged) ParsedLyrics.EMPTY else snapshot.lyrics
        )
        if (trackChanged && (previous.guid != 0L || previous.title.isNotBlank())) {
            recordSessionHistory(previous)
        }
        snapshot = updated
        notifyListeners(updated)
        if (trackChanged || updated.isFavorited != previous.isFavorited) {
            syncMediaSessionFavoriteRating(force = trackChanged)
        }

        if (trackChanged && modes.first) {
            queueExecutor.execute {
                val live = HookEntry.getLiveActiveQueue() ?: return@execute
                syncNativeShuffleInternal(live, guid, forceFreshHint = false)
            }
        }

        if (trackChanged || (guid != 0L && guid != lastResolvedGuid) || title != lastResolvedTitle) {
            lastResolvedGuid = guid
            lastResolvedTitle = title
            loadLyricsAsync(guid, title, artist)
        }
    }

    private fun recordSessionHistory(prev: PlaybackSnapshot) {
        if (prev.guid == 0L || LyricResolver.isPlaceholderTrackMeta(prev.title, prev.artist)) return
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
        val updated = snapshot.copy(
            positionMs = posMs.coerceAtLeast(0L),
            durationMs = if (dur > 0L) dur else snapshot.durationMs,
            positionUpdatedRealtimeMs = SystemClock.elapsedRealtime()
        )
        snapshot = updated
        notifyListeners(updated)
    }

    fun onAlbumArtUpdated(bitmap: Bitmap?) {
        val updated = snapshot.copy(albumArt = bitmap)
        snapshot = updated
        notifyListeners(updated)
    }

    fun onRatingUpdated(service: Any, guid: Long, rating: Int) {
        serviceRef = WeakReference(service)
        val current = snapshot
        if (current.guid != 0L && current.guid != guid) return
        val normalized = rating.coerceIn(0, 5)
        if (current.rating == normalized) return
        val updated = current.copy(rating = normalized)
        snapshot = updated
        notifyListeners(updated)
        syncMediaSessionFavoriteRating()
    }

    fun onUserRatingCommand(service: Any, rating: Int) {
        serviceRef = WeakReference(service)
        val current = snapshot
        val normalized = rating.coerceIn(0, 5)
        if (current.rating != normalized) {
            val updated = current.copy(rating = normalized)
            snapshot = updated
            notifyListeners(updated)
        }
        syncMediaSessionFavoriteRating()
        AudioTagWriter.writeRatingAsync(service as? Context, current.guid, normalized, current.title)
    }

    fun onLocalProviderMetadataJson(metaTitle: String, rawJson: String) {
        lyricExecutor.execute {
            val (songName, parsed) = LyricResolver.parseLocalProviderMetadataJson(rawJson) ?: return@execute
            val keyTitle = songName.ifBlank { metaTitle }.trim()
            if (keyTitle.isBlank()) return@execute
            localProviderTitle = keyTitle
            localProviderLyrics = parsed

            val current = snapshot
            val matchesCurrent = current.title.equals(keyTitle, ignoreCase = true) ||
                current.title.contains(keyTitle, ignoreCase = true) ||
                keyTitle.contains(current.title, ignoreCase = true)
            if (matchesCurrent && current.title.isNotBlank()) {
                val curLyrics = current.lyrics
                val curPlaceholder = LyricResolver.isPlaceholderLyrics(curLyrics)
                val lpPlaceholder = LyricResolver.isPlaceholderLyrics(parsed)
                val shouldUpgrade = curLyrics.lines.isEmpty() ||
                    (!lpPlaceholder &&
                        (curPlaceholder ||
                            ((!curLyrics.hasDuet || parsed.hasDuet) &&
                                ((!curLyrics.hasWordTiming && parsed.hasWordTiming) ||
                                    (!curLyrics.hasDuet && parsed.hasDuet)))))
                if (shouldUpgrade) {
                    val upgraded = parsed.copy(
                        qualityLabel = curLyrics.qualityLabel,
                        isLossless = curLyrics.isLossless
                    )
                    val updated = current.copy(lyrics = upgraded)
                    snapshot = updated
                    notifyListeners(updated)
                }
            }
        }
    }

    private fun loadLyricsAsync(guid: Long, title: String, artist: String) {
        val context = (serviceRef?.get() as? android.content.Context)?.applicationContext
            ?: serviceRef?.get() as? android.content.Context
        lyricExecutor.execute {
            var resolved = LyricResolver.resolve(context, guid, title, artist)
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
                        isLossless = resolved.isLossless
                    )
                }
            }
            val current = snapshot
            if (current.guid == guid && current.title == title) {
                var finalResolved = resolved
                if (context != null && finalResolved.lines.isNotEmpty()) {
                    LyricAiTranslator.applyCachedIfAvailable(context, title, artist, finalResolved)?.let {
                        finalResolved = it
                    }
                }
                val updated = current.copy(lyrics = finalResolved)
                snapshot = updated
                notifyListeners(updated)

                if (context != null && finalResolved.lines.isNotEmpty() && !finalResolved.hasAiTranslation) {
                    val aiCfg = AiTranslationConfigStore(context).load()
                    if (aiCfg.autoTranslate && aiCfg.hasAnyEngine) {
                        triggerAiTranslation(context, forceRefresh = false, onStatus = null)
                    }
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
        val snap = snapshot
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
                        val cur = snapshot
                        if (cur.guid == snap.guid && cur.title == snap.title) {
                            val updatedLyrics = LyricAiTranslator.applyTranslations(
                                lyrics = baseLyrics,
                                items = partialItems,
                                clearExistingFirst = forceRefresh,
                                markAi = true
                            )
                            val next = cur.copy(lyrics = updatedLyrics)
                            snapshot = next
                            notifyListeners(next)
                        }
                    }
                )
                if (!cancelFlag.get() && res.items.isNotEmpty()) {
                    val cur = snapshot
                    if (cur.guid == snap.guid && cur.title == snap.title) {
                        val updatedLyrics = LyricAiTranslator.applyTranslations(
                            lyrics = baseLyrics,
                            items = res.items,
                            clearExistingFirst = forceRefresh,
                            markAi = true
                        )
                        val next = cur.copy(lyrics = updatedLyrics)
                        snapshot = next
                        notifyListeners(next)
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

    private fun notifyListeners(s: PlaybackSnapshot) {
        for (l in listeners) {
            l.onSnapshotChanged(s)
        }
    }

    fun findActiveLineIndex(
        lines: List<LyricLine>,
        posMs: Long,
        precomputedEndTimesMs: LongArray? = null
    ): Int {
        if (lines.isEmpty()) return -1
        if (lines[0].timeMs < 0L) return -1
        val endTimes = precomputedEndTimesMs?.takeIf { it.size == lines.size } ?: computeLineEndTimes(lines)
        for (i in lines.indices.reversed()) {
            val line = lines[i]
            val visible = line.text.isNotBlank() ||
                !line.backgroundText.isNullOrBlank() ||
                !line.translation.isNullOrBlank() ||
                !line.pronunciation.isNullOrBlank()
            if (!visible) continue
            if (posMs >= line.timeMs && posMs < endTimes[i]) {
                return i
            }
        }
        for (i in lines.indices.reversed()) {
            val line = lines[i]
            val visible = line.text.isNotBlank() ||
                !line.backgroundText.isNullOrBlank() ||
                !line.translation.isNullOrBlank() ||
                !line.pronunciation.isNullOrBlank()
            if (visible && posMs >= line.timeMs) {
                return i
            }
        }
        return -1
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
            val updated = snapshot.copy(
                positionMs = clamped,
                positionUpdatedRealtimeMs = SystemClock.elapsedRealtime()
            )
            snapshot = updated
            notifyListeners(updated)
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

    fun setFavoriteRating(favorited: Boolean) {
        val block = Runnable {
            val service = serviceRef?.get() ?: return@Runnable
            val current = snapshot
            val targetRating = if (favorited) 5 else 0
            try {
                XposedHelpers.callMethod(service, "U3", 33, targetRating)
                val updated = current.copy(rating = targetRating)
                snapshot = updated
                notifyListeners(updated)
                syncMediaSessionFavoriteRating(force = true)
            } catch (t: Throwable) {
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
        lastKnownShuffleEnabled = next
        prefetchedLiveQueue = null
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

    private fun onShuffleTransition(prev: Boolean, next: Boolean) {
        if (prev == next) return
        val gen = prepareShuffleTransitionState(next)
        startShuffleTransitionPoll(
            targetShuffled = next,
            forceFresh = next,
            gen = gen,
            startMs = SystemClock.elapsedRealtime(),
            attempt = 0
        )
    }

    private fun startShuffleTransitionPoll(
        targetShuffled: Boolean,
        forceFresh: Boolean,
        gen: Long,
        startMs: Long,
        attempt: Int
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
                            startShuffleTransitionPoll(targetShuffled, forceFresh, gen, startMs, attempt + 1)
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
                        prefetchedLiveQueue = updated
                        prefetchedLiveQueueAtMs = SystemClock.elapsedRealtime()
                    }
                }

                if (gen == shuffleTransitionGen.get()) {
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

    fun refreshModes(service: Any? = serviceRef?.get(), force: Boolean = false) {
        val target = service ?: return
        if (!force && SystemClock.elapsedRealtime() < ignoreModeRefreshUntilMs) return
        val (shuffleOn, repeatMode) = readModesFromService(target)
        onShuffleTransition(lastKnownShuffleEnabled, shuffleOn)
        val current = snapshot
        if (current.shuffleEnabled != shuffleOn || current.repeatMode != repeatMode) {
            val updated = current.copy(shuffleEnabled = shuffleOn, repeatMode = repeatMode)
            snapshot = updated
            notifyListeners(updated)
        }
    }

    fun toggleShuffle() {
        val service = serviceRef?.get() ?: return
        val cl = service.javaClass.classLoader
        val prev = snapshot.shuffleEnabled
        val next = !prev
        ignoreModeRefreshUntilMs = SystemClock.elapsedRealtime() + 450L
        val gen = prepareShuffleTransitionState(next)
        val block = Runnable {
            try {
                val updated = snapshot.copy(shuffleEnabled = next)
                snapshot = updated
                notifyListeners(updated)

                val t0 = SystemClock.elapsedRealtime()
                // T4(boolean) already sets NeutronMPService.G and calls z4("Shuffle", "1"/"0", true) -> APPSettingSet.
                // Avoid duplicate APPSettingSet calls that trigger C++ shuffle rebuild twice on large lists.
                val calledT4 = runCatching {
                    XposedHelpers.callMethod(service, "T4", next)
                }.isSuccess
                if (!calledT4) {
                    appSettingSet("Shuffle", if (next) "1" else "0", true, cl)
                }
                XposedBridge.log("$TAG: toggleShuffle(next=$next) T4 took ${SystemClock.elapsedRealtime() - t0}ms")
                startShuffleTransitionPoll(
                    targetShuffled = next,
                    forceFresh = next,
                    gen = gen,
                    startMs = t0,
                    attempt = 0
                )
                mainHandler.postDelayed({ refreshModes(service, force = true) }, 500L)
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: toggleShuffle failed: ${t.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) block.run() else mainHandler.post(block)
    }

    fun cycleRepeatMode() {
        val service = serviceRef?.get() ?: return
        val cl = service.javaClass.classLoader
        val next = when (snapshot.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        ignoreModeRefreshUntilMs = SystemClock.elapsedRealtime() + 450L
        val block = Runnable {
            try {
                when (next) {
                    RepeatMode.OFF -> {
                        // APPSettingSet("LoopMode", "None", true) calls 0x2fd558(0) directly without triggering PbModeToggle step (0x3991b8).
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
                val updated = snapshot.copy(repeatMode = next)
                snapshot = updated
                notifyListeners(updated)
                mainHandler.postDelayed({ refreshModes(service, force = true) }, 500L)
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: cycleRepeatMode failed: ${t.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) block.run() else mainHandler.post(block)
    }

    private fun updateActiveContainerFromMediaId(mediaId: String?) {
        if (mediaId.isNullOrBlank()) return
        val pType = LyricResolver.PTYPE_REGEX.find(mediaId)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val pGuid = LyricResolver.PGUID_REGEX.find(mediaId)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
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
                (nowMs - prefetchedLiveQueueAtMs) < 1500L && it.isShuffled == shuffleEnabled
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
                val curPos = synced.currentIndex.takeIf { it in synced.guids.indices }
                    ?: if (currentGuid != 0L) synced.guids.indexOf(currentGuid) else -1
                val rotatedGuids = if (curPos >= 0 && synced.guids.size > 1) {
                    val rotated = ArrayList<Long>(synced.guids.size)
                    for (i in 1 until synced.guids.size) {
                        rotated.add(synced.guids[(curPos + i) % synced.guids.size])
                    }
                    rotated.add(synced.guids[curPos])
                    rotated
                } else {
                    synced.guids
                }
                LyricResolver.enrichOrderedGuids(
                    context = ctx,
                    guids = rotatedGuids,
                    currentGuid = currentGuid,
                    pType = synced.pType,
                    pGuid = synced.pGuid
                )
            } else {
                emptyList()
            }
            var fallbackHistory: List<QueueTrackItem>? = null
            val queueItems: List<QueueTrackItem> = nativeItems.ifEmpty {
                val resolved = LyricResolver.resolveQueueAndHistory(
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
                fallbackHistory ?: LyricResolver.queryHistoryMerged(ctx, currentGuid, memHistory)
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

    fun browseLibraryAsync(
        tab: QueueTab,
        path: String?,
        onLoaded: (List<LibraryBrowseItem>) -> Unit
    ) {
        val service = serviceRef?.get()
        val ctx = (service as? Context)?.applicationContext ?: (service as? Context)
        val mpCls = findNeutronMPClass(service?.javaClass?.classLoader)
        val curGuid = snapshot.guid
        queueExecutor.execute {
            if (mpCls == null) {
                onLoaded(emptyList())
                return@execute
            }
            val items = if (path == null) {
                LyricResolver.browseTabRoot(mpCls, ctx, tab, curGuid)
            } else {
                LyricResolver.browseMlibPath(mpCls, ctx, path, curGuid)
            }
            onLoaded(items)
        }
    }

    fun playLibraryTrack(item: LibraryBrowseItem) {
        val service = serviceRef?.get() ?: return
        val mpCls = findNeutronMPClass(service.javaClass.classLoader) ?: return
        val mediaId = item.playMediaId.takeIf { it.isNotBlank() } ?: return
        val newPType = LyricResolver.PTYPE_REGEX.find(mediaId)?.groupValues?.get(1)?.toIntOrNull()
            ?: item.containerType
        val newPGuid = LyricResolver.PGUID_REGEX.find(mediaId)?.groupValues?.get(1)?.toLongOrNull()
            ?: item.containerGuid
        val newKey = if (newPType > 0) "$newPType:$newPGuid" else ""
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
            }.onFailure {
                XposedBridge.log("$TAG: playLibraryTrack failed for $mediaId: ${it.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) block.run() else mainHandler.post(block)
    }

    fun reorderActiveQueueTrack(
        fromGuid: Long,
        toGuid: Long,
        placeAfter: Boolean,
        updatedDisplayOrderGuids: List<Long>,
        pTypeOverride: Int = 0,
        pGuidOverride: Long = 0L
    ) {
        val service = serviceRef?.get()
        val ctx = (service as? Context)?.applicationContext ?: (service as? Context)
        queueExecutor.execute {
            val moved = HookEntry.moveLiveActiveQueueTrack(fromGuid, toGuid, placeAfter)
            val live = HookEntry.getLiveActiveQueue()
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
                LyricResolver.persistPlaylistTrackOrder(ctx, effType, effGuid, persistGuids)
            }
            XposedBridge.log("$TAG: reorderActiveQueueTrack from=$fromGuid to=$toGuid after=$placeAfter moved=$moved")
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
