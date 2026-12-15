package io.github.neutronlyrichook

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.SystemClock
import android.view.TextureView
import android.view.View
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeoutException

internal class CoverVideoController(
    mainHandler: Handler,
    private val host: VideoBackdropView,
    private val albumMiddle: () -> Int
) {
    private companion object {
        const val DEBOUNCE_MS = 200L
        const val HIDDEN_RELEASE_MS = 10_000L
        const val FIRST_FRAME_TIMEOUT_MS = 2_000L
        const val FRAME_READ_ATTEMPTS = 3
        const val FRAME_READ_RETRY_MS = 16L
        const val SEAM_SAMPLE_SIZE = 48
        const val SEAM_SAMPLE_MS = 1_800L
        const val SLOW_SEAM_SAMPLE_MS = 4_000L
        const val SLOW_READBACK_NS = 12_000_000L
    }

    data class FrameAppearance(val bitmap: Bitmap, val palette: HalcyonPalette)

    private data class Track(val guid: Long, val album: String, val artist: String, val title: String)

    private val handler = Handler(mainHandler.looper)
    private val indexExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "NLH-CoverIdx").apply { isDaemon = true }
    }
    private var player: CoverVideoPlayer? = null
    private var lookup: Future<*>? = null
    private var lookupScheduled = false
    private var gen = 0L
    private var track: Track? = null
    private var resolved = false
    private var matchedFile: File? = null
    private var failedForActivation = false
    private var source: CoverVideoPlayer.Source? = null
    private var output: CoverVideoPlayer.Output? = null
    private var hostAttached = host.isAttachedToWindow
    private var surfaceListener: TextureView.SurfaceTextureListener? = null
    private var firstFrameStartedMs: Long? = null
    private var hasFrame = false
    private var firstFrameAppearance: FrameAppearance? = null
    val visibleAppearance: FrameAppearance?
        get() = firstFrameAppearance.takeIf { host.isVideoVisible }
    private var active = false
    private var enabled = true
    private var playbackRequested = false
    private var playbackPlaying = false
    private var onCover = false
    private var released = false
    // The main handler owns the readback bitmap. The decoder and backdrop worker never receive it.
    private var seamSampleBitmap: Bitmap? = null
    private var seamSampleScheduled = false
    private var seamSampleIntervalMs = SEAM_SAMPLE_MS
    private var consecutiveSlowReads = 0

    private val debounce = Runnable {
        lookupScheduled = false
        val current = track
        if (current != null && active) startLookup(current)
    }
    private val releaseWhenHidden = Runnable { if (!active) stopPlayback() }
    private val seamSampleTick = Runnable {
        seamSampleScheduled = false
        if (canSampleSeam()) {
            sampleSeamColor()
            updateSeamSampling()
        }
    }
    private val firstFrameTimeout = Runnable {
        if (output != null && !hasFrame && active) {
            failPlayback(TimeoutException("No first frame within ${FIRST_FRAME_TIMEOUT_MS} ms"))
        }
    }
    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            hostAttached = true
            refresh()
        }

        override fun onViewDetachedFromWindow(view: View) {
            hostAttached = false
            refresh()
        }
    }

    init {
        host.addOnAttachStateChangeListener(attachListener)
    }

    fun onTrack(guid: Long, album: String, artist: String, title: String) {
        if (released) return
        val current = track
        if (current?.guid == guid && current.album == album && current.artist == artist && current.title == title) return
        track = Track(guid, album, artist, title)
        resetTrack()
        refresh()
    }

    fun setPlaybackRequested(
        requested: Boolean,
        playing: Boolean,
        onCover: Boolean = false,
        releaseImmediately: Boolean = false
    ) {
        if (released) return
        if (playbackRequested != requested || playbackPlaying != playing || this.onCover != onCover) {
            val resumingPlayback = playing && !playbackPlaying
            if (resumingPlayback) failedForActivation = false
            val returning = onCover && !this.onCover
            if (returning) failedForActivation = false
            this.onCover = onCover
            playbackRequested = requested
            playbackPlaying = playing
            refresh(if (resumingPlayback) SEAM_SAMPLE_MS else seamSampleIntervalMs)
            if (returning && active && lookupScheduled) {
                handler.removeCallbacks(debounce)
                debounce.run()
            }
        }
        if (releaseImmediately && !requested && source != null) {
            handler.removeCallbacks(releaseWhenHidden)
            stopPlayback()
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (released || this.enabled == enabled) return
        this.enabled = enabled
        resetTrack()
        refresh()
    }

    fun release() {
        if (released) return
        released = true
        resetTrack()
        handler.removeCallbacksAndMessages(null)
        seamSampleBitmap?.recycle()
        seamSampleBitmap = null
        indexExecutor.shutdownNow()
        player?.release()
        player = null
        host.removeOnAttachStateChangeListener(attachListener)
    }

    private fun resetTrack() {
        gen++
        handler.removeCallbacks(debounce)
        lookupScheduled = false
        lookup?.cancel(false)
        lookup = null
        resolved = false
        matchedFile = null
        failedForActivation = false
        stopPlayback()
    }

    private fun refresh(nextSeamSampleDelayMs: Long = seamSampleIntervalMs) {
        val shouldPlay = !released && enabled && playbackRequested &&
            hostAttached && host.isHardwareAccelerated
        if (active != shouldPlay) {
            active = shouldPlay
            failedForActivation = false
            handler.removeCallbacks(releaseWhenHidden)
            if (!active && source != null) handler.postDelayed(releaseWhenHidden, HIDDEN_RELEASE_MS)
        }
        if (active) {
            val current = track
            if (!resolved && lookup == null && !lookupScheduled && !current?.album.isNullOrBlank()) {
                lookupScheduled = true
                handler.postDelayed(debounce, DEBOUNCE_MS)
            }
            val file = matchedFile
            if (surfaceListener == null && file != null && !failedForActivation) {
                source = source ?: CoverVideoPlayer.Source(file)
                attachSurface()
            }
            if (output?.firstFrameSampled == true) showVideo()
        } else {
            host.hideVideo()
            cancelFirstFrameTimeout()
        }
        // 切页保留解码器和纹理；窗口隐藏时才启动延迟释放。
        if (!playbackPlaying) cancelFirstFrameTimeout()
        updatePlayer(CoverVideoTransition.shouldDecode(active, playbackPlaying, onCover, hasFrame))
        updateSeamSampling(nextSeamSampleDelayMs)
    }

    private fun startLookup(track: Track) {
        val token = gen
        lookup = indexExecutor.submit {
            val match = try {
                VideoCoverIndex.resolve(track.album, track.artist)
            } catch (error: Exception) {
                videoCoverLog("error resolving video cover", error)
                null
            }
            handler.post {
                if (released || token != gen) return@post
                lookup = null
                resolved = true
                matchedFile = match?.file
                if (match != null) {
                    videoCoverLog("match album='${track.album}' tier=${match.tier} file=${match.file.name}")
                }
                refresh()
            }
        }
    }

    private fun attachSurface() {
        val listener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                if (surfaceListener !== this) return
                output = CoverVideoPlayer.Output(texture)
                videoCoverLog("surface available ${width}x$height")
                refresh()
            }

            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                if (surfaceListener === this && output?.texture === texture) {
                    clearOutput()
                }
                return true
            }

            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
                val current = output ?: return
                if (surfaceListener !== this || current.texture !== texture || hasFrame) return
                if (current.firstFrameNs == Long.MIN_VALUE) return
                hasFrame = true
                val elapsed = firstFrameStartedMs?.let { SystemClock.elapsedRealtime() - it }
                cancelFirstFrameTimeout()
                videoCoverLog("firstFrame file=${matchedFile?.name} ms=${elapsed ?: "paused"}")
                // 退出 TextureView 的更新回调后再读回，解码器会暂时保留这一帧。
                handler.post { captureFirstFrame(current) }
            }
        }
        surfaceListener = listener
        host.attachVideoSurface(listener)
    }

    private fun captureFirstFrame(current: CoverVideoPlayer.Output, attempt: Int = 1) {
        if (output !== current) return
        val lastAttempt = attempt == FRAME_READ_ATTEMPTS
        // TextureView 的更新回调可能早于渲染线程更新纹理时间戳。
        val sample = if (lastAttempt || current.texture.timestamp != 0L) host.captureFrameSample() else null
        if (sample != null && sample.hasReadablePixels(allowBlack = lastAttempt)) {
            val palette = HalcyonPalette.fromVideoFrame(sample)
            firstFrameAppearance = FrameAppearance(sample, palette)
            videoCoverLog("palette from video accent=#${Integer.toHexString(palette.accent)}")
        } else {
            sample?.recycle()
            if (!lastAttempt) {
                handler.postDelayed({ captureFirstFrame(current, attempt + 1) }, FRAME_READ_RETRY_MS)
                return
            }
            videoCoverLog("first frame readback unavailable file=${matchedFile?.name}")
        }
        if (active) showVideo()
        if (!onCover) updatePlayer(active = false)
        player?.finishFirstFrameSampling(current)
    }

    private fun showVideo() {
        if (host.seamColor == null) {
            val appearance = firstFrameAppearance
            val middle = appearance?.palette?.middle ?: albumMiddle()
            val seam = appearance?.let { extractSeamColor(it.bitmap, middle) } ?: VideoSeamColor.limit(middle)
            host.setSeamColors(seam, HalcyonPalette.darkenColor(seam, 0.36f), animate = false)
        }
        host.showVideo()
    }

    fun updateSeamSampling(delayMs: Long = seamSampleIntervalMs) {
        if (!canSampleSeam()) {
            stopSeamSampling()
        } else if (!seamSampleScheduled) {
            seamSampleScheduled = true
            handler.postDelayed(seamSampleTick, delayMs)
        }
    }

    private fun canSampleSeam() = !released && active && onCover && playbackPlaying && host.isVideoVisible

    private fun stopSeamSampling() {
        if (seamSampleScheduled) {
            handler.removeCallbacks(seamSampleTick)
            seamSampleScheduled = false
        }
        host.stopSeamAnimation()
    }

    private fun sampleSeamColor() {
        val current = host.seamColor ?: return
        // Normalized sampling permits one bitmap across changes to the TextureView's aspect ratio.
        val bitmap = seamSampleBitmap ?: Bitmap.createBitmap(SEAM_SAMPLE_SIZE, SEAM_SAMPLE_SIZE, Bitmap.Config.ARGB_8888)
            .also { seamSampleBitmap = it }
        val readNs = host.readSeamSample(bitmap) ?: return
        if (seamSampleIntervalMs == SEAM_SAMPLE_MS) {
            consecutiveSlowReads = if (readNs > SLOW_READBACK_NS) consecutiveSlowReads + 1 else 0
            if (consecutiveSlowReads >= 2) seamSampleIntervalMs = SLOW_SEAM_SAMPLE_MS
        }

        val middle = firstFrameAppearance?.palette?.middle ?: albumMiddle()
        val next = extractSeamColor(bitmap, middle) ?: return
        if (VideoSeamColor.hasVisibleChange(current, next)) {
            host.setSeamColors(next, HalcyonPalette.darkenColor(next, 0.36f), animate = true)
        }
    }

    private fun extractSeamColor(bitmap: Bitmap, middle: Int): Int? =
        HalcyonPalette.extractEdgeSeamColor(bitmap, middle, host.cropScaleY, host.cropScaleX)

    private fun Bitmap.hasReadablePixels(allowBlack: Boolean): Boolean {
        val step = (minOf(width, height) / 36).coerceAtLeast(1)
        for (y in 0 until height step step) {
            for (x in 0 until width step step) {
                val pixel = getPixel(x, y)
                if (Color.alpha(pixel) > 24 && (allowBlack || pixel and 0x00FFFFFF != 0)) return true
            }
        }
        return false
    }

    private fun updatePlayer(active: Boolean) {
        val currentOutput = output
        if (active && currentOutput != null) {
            if (!hasFrame && firstFrameStartedMs == null) {
                firstFrameStartedMs = SystemClock.elapsedRealtime()
                handler.postDelayed(firstFrameTimeout, FIRST_FRAME_TIMEOUT_MS)
            }
            if (player == null) {
                player = CoverVideoPlayer(
                    handler,
                    onVideoSize = { token, width, height, rotation ->
                        if (output === token) host.setVideoContentSize(width, height, rotation)
                    },
                    onError = { token, error ->
                        if (output === token) failPlayback(error)
                    }
                )
            }
        }
        player?.update(source, currentOutput, active && currentOutput != null)
    }

    private fun cancelFirstFrameTimeout() {
        handler.removeCallbacks(firstFrameTimeout)
        firstFrameStartedMs = null
    }

    private fun clearOutput() {
        cancelFirstFrameTimeout()
        stopSeamSampling()
        seamSampleIntervalMs = SEAM_SAMPLE_MS
        consecutiveSlowReads = 0
        output = null
        hasFrame = false
        firstFrameAppearance = null
        host.hideVideo()
        updatePlayer(active = false)
    }

    private fun detachSurface() {
        surfaceListener = null
        clearOutput()
        host.detachVideo()
    }

    private fun stopPlayback() {
        source = null
        detachSurface()
    }

    private fun failPlayback(error: Exception) {
        val file = matchedFile ?: return
        if (error !is TimeoutException) failedForActivation = true
        videoCoverLog("error file=${file.name}", error)
        stopPlayback()
    }
}
