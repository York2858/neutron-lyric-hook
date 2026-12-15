package io.github.neutronlyrichook

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.Rating
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.widget.Toast
import de.robv.android.xposed.XposedBridge
import org.json.JSONObject
import java.lang.ref.WeakReference

internal class PlaybackMediaSession(
    private val mainHandler: Handler,
    private val serviceContext: () -> Context?
) {
    private val snapshot: PlaybackSnapshot get() = PlaybackStateStore.snapshot

    companion object {
        const val LYRIC_INFO_KEY = LockscreenMediaCommand.LYRIC_INFO
        private const val TAG = "NeutronLyricHook"
        private const val FAVORITE_CHANGED_EVENT = "io.github.neutronlyrichook.event.FAVORITE_CHANGED"
        private const val FAVORITE_CONFIRMATION_TIMEOUT_MS = 3_000L
    }

    @Volatile
    private var mediaSessionRef: WeakReference<MediaSession>? = null

    private class PendingFavoriteAnnouncement(
        session: MediaSession,
        val guid: Long,
        val rating: Int
    ) {
        val session = WeakReference(session)
        val expiresAt = SystemClock.elapsedRealtime() + FAVORITE_CONFIRMATION_TIMEOUT_MS
    }

    @Volatile
    private var pendingFavoriteAnnouncement: PendingFavoriteAnnouncement? = null

    @Volatile
    private var heartTypeAppliedSessionHash: Int = 0

    @Volatile
    private var lastSyncedHeartState: Boolean? = null

    // --- lyricInfo published on the player's own MediaSession (ColorOS bridge contract) ---

    private val LOCKSCREEN_ACTION_OWNER = "io.github.neutronlyrichook.lockscreen_translation"
    private val MAX_METADATA_BYTES = 512 * 1024
    private val LYRIC_INFO_OFFSET_DEBOUNCE_MS = 150L

    private data class LyricPublication(
        val session: WeakReference<MediaSession>,
        val trackKey: String,
        val json: String,
        val translated: Boolean
    )

    @Volatile
    private var lyricPublication: LyricPublication? = null

    @Volatile
    private var lockscreenHeartSession: WeakReference<MediaSession>? = null

    @Volatile
    private var lyricInfoLastLyrics: ParsedLyrics? = null

    @Volatile
    private var lyricInfoLastSnapshotIdentity: String = ""

    @Volatile
    private var lyricInfoTrackIdentity: String = ""

    @Volatile
    private var lyricInfoGeneration: Int = 0

    @Volatile
    private var lyricInfoOffsetHintKey: String = ""

    @Volatile
    private var lyricInfoOffsetHintMs: Int = 0

    private val lyricInfoPublishRunnable = Runnable { publishLyricInfoNow() }

    fun onMediaSessionObserved(session: MediaSession) {
        val previous = mediaSessionRef?.get()
        if (previous === session || (previous?.isActive == true && !session.isActive)) return
        mediaSessionRef = WeakReference(session)
        val idHash = System.identityHashCode(session)
        if (heartTypeAppliedSessionHash != idHash) {
            heartTypeAppliedSessionHash = idHash
            HookEntry.applyHeartRatingType(session)
        }
        if (snapshot.title.isNotBlank()) scheduleLyricInfoPublish(0L)
    }

    fun currentTrackMediaId(current: PlaybackSnapshot): String? {
        return try {
            val metadata = mediaSessionRef?.get()?.controller?.metadata ?: return null
            if (current.guid == 0L && !metadataMatchesSnapshot(metadata, current)) return null
            metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.trim()
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: read current track media ID failed: ${t.message}")
            null
        }
    }

    fun decorateMediaMetadataWithHeart(orig: MediaMetadata): MediaMetadata {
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

    fun syncMediaSessionFavoriteRating(force: Boolean = false) {
        val block = Runnable {
            val session = mediaSessionRef?.get() ?: return@Runnable
            val baseMeta = session.controller.metadata ?: return@Runnable
            if (!metadataMatchesSnapshot(baseMeta, snapshot)) return@Runnable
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

    internal fun ownsLyricInfo(json: String): Boolean =
        runCatching { JSONObject(json).optString("source") == LyricInfoPayload.SOURCE }.getOrDefault(false)

    fun retainPublishedLyrics(session: MediaSession, meta: MediaMetadata): MediaMetadata {
        val existing = meta.getString(LYRIC_INFO_KEY).orEmpty()
        if (existing.isNotBlank() && !ownsLyricInfo(existing)) return meta
        val snap = snapshot
        val cached = lyricPublication?.takeIf {
            it.session.get() === session && it.trackKey == LyricInfoPayload.trackKey(snap) &&
                metadataMatchesSnapshot(meta, snap)
        }
        if (cached == null) {
            return if (existing.isBlank()) meta else MediaMetadata.Builder(meta).putString(LYRIC_INFO_KEY, null).build()
        }
        if (existing == cached.json) return meta
        return metadataWithLyrics(meta, cached.json) ?: meta
    }

    fun onHostMetadataPublished(session: MediaSession) {
        if (mediaSessionRef?.get() === session) scheduleLyricInfoPublish(0L)
    }

    fun decoratePan115Metadata(meta: MediaMetadata, previous: PlaybackSnapshot = snapshot): MediaMetadata {
        val current = snapshot
        val mediaId = meta.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty()
        val hostTitle = meta.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val hostArtist = meta.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
        val hostAlbum = meta.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        val hostGuid = mediaId.toLongOrNull()
            ?: NeutronLibraryBrowser.EGUID_REGEX.find(mediaId)?.groupValues?.get(1)?.toLongOrNull()
        val sameTrack = current.guid != 0L && PlaybackStateStore.isCurrentPan115Track(current.guid) &&
            if (hostGuid != null) hostGuid == current.guid else (
                PlaybackStateStore.matchesPan115HostFields(current.guid, hostTitle, hostArtist, hostAlbum) ||
                    (current.guid == previous.guid && metadataMatchesSnapshot(meta, previous))
                )
        val identifiedCloud = hostGuid != null && PlaybackStateStore.isCurrentPan115Track(hostGuid)
        if (!sameTrack && !identifiedCloud && listOf(mediaId, hostTitle, hostArtist, hostAlbum).none(::isPan115SourcePath)) return meta
        val title = if (sameTrack) current.title else pan115PlaybackField(hostTitle, null, null, isTitle = true)
        val artist = if (sameTrack) current.artist else pan115PlaybackField(hostArtist, null, null)
        val album = if (sameTrack) current.album else pan115PlaybackField(hostAlbum, null, null)
        val builder = MediaMetadata.Builder(meta)
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artist)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, album)
        if (isPan115SourcePath(mediaId)) builder.putString(MediaMetadata.METADATA_KEY_MEDIA_ID, hostGuid?.toString())
        for (key in listOf(MediaMetadata.METADATA_KEY_MEDIA_URI, MediaMetadata.METADATA_KEY_ART_URI,
            MediaMetadata.METADATA_KEY_ALBUM_ART_URI, MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)) {
            if (isPan115SourcePath(meta.getString(key))) builder.putString(key, null)
        }
        if (sameTrack) {
            if (current.durationMs > 0) builder.putLong(MediaMetadata.METADATA_KEY_DURATION, current.durationMs)
            if (meta.description.iconBitmap == null) current.albumArt?.let { art ->
                val side = maxOf(art.width, art.height)
                val image = if (side <= 256) art else Bitmap.createScaledBitmap(
                    art, (art.width * 256 / side).coerceAtLeast(1), (art.height * 256 / side).coerceAtLeast(1), true
                )
                builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, image)
            }
        }
        return builder.build()
    }

    fun syncPan115Metadata(previous: PlaybackSnapshot) {
        mainHandler.post {
            if (snapshot.guid != previous.guid) return@post
            val session = mediaSessionRef?.get() ?: return@post
            val base = session.controller.metadata ?: return@post
            val updated = decoratePan115Metadata(base, previous)
            if (updated !== base) HookEntry.pushHeartRatingToMediaSession(session, updated)
        }
    }

    fun onHostPlaybackStatePublished(session: MediaSession) {
        if (mediaSessionRef?.get() === session) NeutronLyriconPublisher.onPlaybackStateChanged(session)
    }

    internal fun handleLockscreenCommand(session: MediaSession, action: String, track: LockscreenMediaCommand.Track) {
        mainHandler.post {
            if (mediaSessionRef?.get() !== session) return@post
            val metadata = session.controller.metadata ?: return@post
            if (LockscreenMediaCommand.track(metadata) != track) return@post
            if (action == LockscreenMediaCommand.BIND_HEART) {
                if (lockscreenHeartSession?.get() !== session) {
                    lockscreenHeartSession = WeakReference(session)
                    refreshLockscreenActions(session)
                }
                return@post
            }
            if (!metadataMatchesSnapshot(metadata, snapshot)) return@post
            if (action == LockscreenMediaCommand.TOGGLE_HEART) {
                PlaybackStateStore.setFavoriteRating(!snapshot.isFavorited, session)
                return@post
            }
            val context = serviceContext() ?: return@post
            if (PlaybackStateStore.isAiTranslatingCurrentTrack()) {
                Toast.makeText(context, "正在翻译当前歌曲", Toast.LENGTH_SHORT).show()
                return@post
            }
            Toast.makeText(context, "正在请求歌词翻译", Toast.LENGTH_SHORT).show()
            PlaybackStateStore.triggerAiTranslation(context) { message ->
                if (mediaSessionRef?.get() === session &&
                    session.controller.metadata?.let(LockscreenMediaCommand::track) == track
                ) {
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun decorateLockscreenActions(session: MediaSession, state: PlaybackState): PlaybackState {
        val publication = lyricPublication
        val translationAction = state.customActions.firstOrNull { it.action == LockscreenMediaCommand.BRIDGE_TRANSLATION }
        val ours = translationAction?.extras?.getBoolean(LOCKSCREEN_ACTION_OWNER) == true
        val shouldAdd = lockscreenHeartSession?.get() === session &&
            publication?.session?.get() === session && publication.translated &&
            publication.trackKey == LyricInfoPayload.trackKey(snapshot)
        val actions = state.actions or PlaybackState.ACTION_SET_RATING
        if (!shouldAdd && ours) {
            return PlaybackState.Builder()
                .setState(state.state, state.position, state.playbackSpeed, state.lastPositionUpdateTime)
                .setBufferedPosition(state.bufferedPosition)
                .setActions(actions)
                .setErrorMessage(state.errorMessage)
                .setActiveQueueItemId(state.activeQueueItemId)
                .setExtras(state.extras)
                .apply { state.customActions.filterNot { it === translationAction }.forEach(::addCustomAction) }
                .build()
        }
        if (shouldAdd && translationAction == null) {
            val action = PlaybackState.CustomAction.Builder(
                LockscreenMediaCommand.BRIDGE_TRANSLATION, "翻译", android.R.drawable.ic_menu_manage
            ).setExtras(Bundle().apply { putBoolean(LOCKSCREEN_ACTION_OWNER, true) }).build()
            return PlaybackState.Builder(state).setActions(actions).addCustomAction(action).build()
        }
        return if (actions == state.actions) state else PlaybackState.Builder(state).setActions(actions).build()
    }

    private fun refreshLockscreenActions(session: MediaSession) {
        if (lockscreenHeartSession?.get() !== session) return
        runCatching {
            val state = session.controller.playbackState ?: return
            val next = decorateLockscreenActions(session, state)
            if (next !== state) session.setPlaybackState(next)
        }.onFailure {
            XposedBridge.log("$TAG: lockscreen action refresh failed: ${it.javaClass.simpleName}")
        }
    }

    private fun updateLyricPublication(session: MediaSession, next: LyricPublication?) {
        val previous = lyricPublication
        lyricPublication = next
        if ((previous?.translated == true) != (next?.translated == true) ||
            (next?.translated == true && previous?.session?.get() !== session)
        ) refreshLockscreenActions(session)
    }

    /**
     * Live lyric offset (including drag preview) for the current track. The offset is
     * also written into the published timeline so ColorOS keeps in sync in real time.
     */
    fun updateActiveLyricOffset(offsetKey: String, offsetMs: Int) {
        val clamped = offsetMs.coerceIn(-5000, 5000)
        if (offsetKey == lyricInfoOffsetHintKey && clamped == lyricInfoOffsetHintMs) return
        lyricInfoOffsetHintKey = offsetKey
        lyricInfoOffsetHintMs = clamped
        if (offsetKey.isNotBlank()) {
            scheduleLyricInfoPublish(LYRIC_INFO_OFFSET_DEBOUNCE_MS)
        }
    }

    private fun scheduleLyricInfoPublish(delayMs: Long) {
        mainHandler.removeCallbacks(lyricInfoPublishRunnable)
        if (delayMs <= 0L) {
            mainHandler.post(lyricInfoPublishRunnable)
        } else {
            mainHandler.postDelayed(lyricInfoPublishRunnable, delayMs)
        }
    }

    fun maybePublishLyricInfoForSnapshot(s: PlaybackSnapshot) {
        val identity = LyricInfoPayload.trackKey(s)
        if (s.lyrics === lyricInfoLastLyrics && identity == lyricInfoLastSnapshotIdentity) return
        lyricInfoLastLyrics = s.lyrics
        lyricInfoLastSnapshotIdentity = identity
        scheduleLyricInfoPublish(0L)
    }

    private fun publishLyricInfoNow() {
        val session = mediaSessionRef?.get() ?: return
        val base = runCatching { session.controller.metadata }.getOrNull()
        if (base == null) {
            updateLyricPublication(session, null)
            return
        }
        val snap = snapshot
        val hostJson = base.getString(LYRIC_INFO_KEY).orEmpty()
        if (!metadataMatchesSnapshot(base, snap)) {
            updateLyricPublication(session, null)
            return
        }

        val offsetMs = currentLyricOffsetMs(snap)
        val forceNoLyric = LyricResolver.isPlaceholderLyrics(snap.lyrics)
        val mediaId = base.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() }
        serviceContext()?.let { context ->
            NeutronLyriconPublisher.updateSong(context, session, snap, mediaId, offsetMs, !forceNoLyric) {
                val current = snapshot
                mediaSessionRef?.get() === session && current.guid == snap.guid &&
                    current.title == snap.title && current.lyrics === snap.lyrics
            }
        }
        if (hostJson.isNotBlank() && !ownsLyricInfo(hostJson)) {
            updateLyricPublication(session, null)
            return
        }

        val identity = LyricInfoPayload.trackKey(snap)
        if (identity != lyricInfoTrackIdentity) {
            lyricInfoTrackIdentity = identity
            lyricInfoGeneration++
        }

        if (hostJson.isBlank() && (forceNoLyric || snap.lyrics.lines.none { it.timeMs >= 0 && it.text.isNotBlank() })) {
            updateLyricPublication(session, null)
            return
        }

        fun encode(includeRawLyric: Boolean) = LyricInfoPayload.build(
            snap, offsetMs, lyricInfoGeneration, mediaId, includeRawLyric, forceNoLyric
        )
        var json = encode(includeRawLyric = true)
        var updated = if (json == hostJson) base else metadataWithLyrics(base, json)
        if (updated == null) {
            json = encode(includeRawLyric = false)
            updated = if (json == hostJson) base else metadataWithLyrics(base, json)
        }
        if (updated == null) {
            XposedBridge.log("$TAG: lyricInfo skipped because metadata exceeds the parcel budget")
            return
        }

        if (mediaSessionRef?.get() !== session || LyricInfoPayload.trackKey(snapshot) != identity) return
        if (updated !== base && !HookEntry.pushLyricInfoToMediaSession(session, updated, json)) return

        val payload = JSONObject(json)
        val hasTranslation = payload.optString("translationLyric").isNotBlank()
        updateLyricPublication(session, LyricPublication(WeakReference(session), identity, json, hasTranslation))
        if (updated !== base) {
            XposedBridge.log("$TAG: lyricInfo published generation=$lyricInfoGeneration offsetMs=$offsetMs " +
                "lines=${payload.optString("lyric").lineSequence().count { it.isNotBlank() }} " +
                "wordTiming=${payload.has("rawLyric")} translation=$hasTranslation")
        }
    }

    private fun metadataWithLyrics(base: MediaMetadata, json: String): MediaMetadata? {
        val updated = MediaMetadata.Builder(base).putString(LYRIC_INFO_KEY, json).build()
        val parcel = Parcel.obtain()
        return try {
            updated.writeToParcel(parcel, 0)
            updated.takeIf { parcel.dataSize() <= MAX_METADATA_BYTES }
        } finally {
            parcel.recycle()
        }
    }

    private fun metadataMatchesSnapshot(meta: MediaMetadata, snap: PlaybackSnapshot): Boolean {
        val mediaId = runCatching { meta.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) }
            .getOrNull()
            ?.trim()
            .orEmpty()
        if (mediaId.isNotEmpty() && snap.guid != 0L && mediaId == snap.guid.toString()) return true
        NeutronLibraryBrowser.EGUID_REGEX.find(mediaId)?.groupValues?.get(1)?.toLongOrNull()?.let {
            return snap.guid != 0L && it == snap.guid
        }
        val title = runCatching { meta.getString(MediaMetadata.METADATA_KEY_TITLE) }
            .getOrNull()
            ?.trim()
            .orEmpty()
        if (title.isEmpty()) return false
        val want = snap.title.trim()
        if (want.isEmpty()) return false
        if (!title.equals(want, ignoreCase = true)) return false
        val artist = meta.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty().trim()
        val album = meta.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty().trim()
        return (artist.isBlank() || snap.artist.isBlank() || artist.equals(snap.artist.trim(), ignoreCase = true)) &&
            (album.isBlank() || snap.album.isBlank() || album.equals(snap.album.trim(), ignoreCase = true))
    }

    private fun currentLyricOffsetMs(snap: PlaybackSnapshot): Int {
        val key = LyricSettingsStore.trackOffsetKey(snap.guid, snap.title, snap.artist)
        if (key.isBlank()) return 0
        if (key == lyricInfoOffsetHintKey) return lyricInfoOffsetHintMs
        val ctx = serviceContext() ?: return 0
        return runCatching { LyricSettingsStore(ctx).getTrackOffsetMs(key) }.getOrDefault(0)
    }

    // U3 queues the command. z3 applies the rating reported back by Neutron's player.
    fun onFavoriteRatingConfirmed(guid: Long, rating: Int) {
        val pending = pendingFavoriteAnnouncement ?: return
        if (pending.guid != guid || pending.rating != rating) return
        mainHandler.post {
            if (pendingFavoriteAnnouncement !== pending) return@post
            pendingFavoriteAnnouncement = null
            if (SystemClock.elapsedRealtime() >= pending.expiresAt || snapshot.guid != guid) return@post
            val session = pending.session.get() ?: return@post
            if (mediaSessionRef?.get() !== session || !session.isActive) return@post
            runCatching {
                val extras = Bundle().apply { putInt("rating", rating) }
                session.sendSessionEvent(FAVORITE_CHANGED_EVENT, extras)
                XposedBridge.log("$TAG: sent confirmed favorite event, favorite=${rating == 5}")
            }.onFailure {
                XposedBridge.log("$TAG: confirmed favorite event failed: ${it.message}")
            }
        }
    }

    fun prepareFavoriteAnnouncement(
        requestSession: MediaSession?,
        current: PlaybackSnapshot,
        favorited: Boolean,
        targetRating: Int,
        readRating: () -> Int
    ) {
        val previous = pendingFavoriteAnnouncement?.takeIf {
            it.session.get() === requestSession && it.guid == current.guid &&
                SystemClock.elapsedRealtime() < it.expiresAt
        }
        val pending = if (requestSession != null && requestSession === mediaSessionRef?.get() && current.guid != 0L) {
            val expectedRating = previous?.rating ?: readRating()
            when {
                previous?.rating == targetRating -> previous
                (expectedRating >= 5) != favorited -> PendingFavoriteAnnouncement(requestSession, current.guid, targetRating)
                else -> null
            }
        } else null
        pendingFavoriteAnnouncement = pending
    }

    fun cancelFavoriteAnnouncement() {
        pendingFavoriteAnnouncement = null
    }
}
