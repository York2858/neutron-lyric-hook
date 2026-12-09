package io.github.neutronlyrichook

import android.content.Context
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import de.robv.android.xposed.XposedBridge
import io.github.proify.lyricon.lyric.model.LyricWord
import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.provider.ConnectionListener
import io.github.proify.lyricon.provider.LyriconFactory
import io.github.proify.lyricon.provider.LyriconProvider
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

/** Publishes the selected Neutron session on Lyricon's own provider channel. */
internal object NeutronLyriconPublisher {
    private const val TAG = "NeutronLyricHook"
    private val worker = Executors.newSingleThreadExecutor()
    private var provider: LyriconProvider? = null
    private var sessionRef: WeakReference<MediaSession>? = null
    private var lastSong: Song? = null
    private var lastPlayback: PlaybackAnchor? = null

    private data class PlaybackAnchor(val state: Int, val position: Long, val speed: Float, val updatedAt: Long)

    fun updateSong(
        context: Context,
        session: MediaSession,
        snapshot: PlaybackSnapshot,
        mediaId: String?,
        offsetMs: Int,
        includeLyrics: Boolean,
        isCurrent: () -> Boolean
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return
        submit {
            if (!isCurrent()) return@submit
            val publisher = provider ?: createProvider(context).also { provider = it }
            if (sessionRef?.get() !== session) {
                sessionRef = WeakReference(session)
                lastSong = null
                lastPlayback = null
            }
            val song = buildSong(snapshot, mediaId, offsetMs, includeLyrics)
            if (!isCurrent()) return@submit
            if (song != lastSong) {
                val sent = publisher.player.setSong(song)
                lastSong = song
                XposedBridge.log("$TAG: Lyricon song lines=${song.lyrics.orEmpty().size} delivered=$sent")
            }
            publishPlayback(publisher, session.controller.playbackState)
        }
    }

    fun onPlaybackStateChanged(session: MediaSession) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return
        submit {
            val publisher = provider ?: return@submit
            if (sessionRef?.get() === session) publishPlayback(publisher, session.controller.playbackState)
        }
    }

    fun disconnect() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return
        submit {
            val publisher = provider
            provider = null
            sessionRef = null
            lastSong = null
            lastPlayback = null
            publisher?.destroy()
        }
    }

    private fun createProvider(context: Context): LyriconProvider = LyriconFactory.createProvider(
        context = context,
        providerPackageName = LyricInfoPayload.PROVIDER,
        playerPackageName = context.packageName
    ).apply {
        player.setDisplayTranslation(true)
        player.setDisplayRoma(true)
        service.addConnectionListener(object : ConnectionListener {
            override fun onConnected(provider: LyriconProvider) = logConnected()
            override fun onReconnected(provider: LyriconProvider) = logConnected()
            override fun onDisconnected(provider: LyriconProvider) = Unit
            override fun onConnectTimeout(provider: LyriconProvider) = Unit
        })
        register()
    }

    private fun logConnected() = XposedBridge.log("$TAG: Lyricon provider connected")

    private fun publishPlayback(publisher: LyriconProvider, state: PlaybackState?) {
        if (state == null) {
            if (lastPlayback != null) publisher.player.setPlaybackState(false)
            lastPlayback = null
            return
        }
        val anchor = PlaybackAnchor(state.state, state.position, state.playbackSpeed, state.lastPositionUpdateTime)
        if (lastPlayback == anchor) return
        publisher.player.setPlaybackState(state)
        lastPlayback = anchor
    }

    private fun submit(block: () -> Unit) {
        worker.execute {
            runCatching(block).onFailure {
                XposedBridge.log("$TAG: Lyricon publication failed: ${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    internal fun buildSong(
        snapshot: PlaybackSnapshot,
        mediaId: String?,
        offsetMs: Int,
        includeLyrics: Boolean
    ): Song {
        val lines = if (includeLyrics) {
            snapshot.lyrics.lines.filter { it.timeMs >= 0 && it.text.isNotBlank() }.sortedBy { it.timeMs }
        } else emptyList()
        val ends = computeLineEndTimes(lines)
        val lyrics = lines.mapIndexedNotNull { index, line ->
            val begin = shifted(line.timeMs, offsetMs)
            val end = shifted(ends[index], offsetMs)
            if (end <= begin) return@mapIndexedNotNull null
            RichLyricLine(
                begin = begin,
                end = end,
                isAlignedRight = line.agent.equals("v2", ignoreCase = true),
                text = line.text,
                words = lyricWords(line.words, offsetMs),
                secondary = line.backgroundText,
                secondaryWords = lyricWords(line.backgroundWords, offsetMs),
                translation = line.translation ?: line.backgroundTranslation,
                roma = line.pronunciation
            )
        }
        return Song(
            id = mediaId ?: LyricInfoPayload.trackKey(snapshot),
            name = snapshot.title,
            artist = snapshot.artist,
            duration = snapshot.durationMs,
            lyrics = lyrics.takeIf { it.isNotEmpty() }
        )
    }

    private fun lyricWords(words: List<LyricWordSpan>, offsetMs: Int): List<LyricWord>? {
        if (words.isEmpty()) return null
        val converted = words.mapNotNull { word ->
            val begin = shifted(word.beginMs, offsetMs)
            val end = shifted(word.endMs, offsetMs)
            if (end > begin) LyricWord(begin = begin, end = end, text = word.text) else null
        }
        // Lyricon regenerates text from words. Keep the original line if clipping removed a word.
        return converted.takeIf { it.size == words.size }
    }

    private fun shifted(ms: Long, offsetMs: Int): Long = (ms + offsetMs).coerceAtLeast(0)
}
