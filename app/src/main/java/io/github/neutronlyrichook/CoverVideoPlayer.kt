package io.github.neutronlyrichook

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.File
import java.io.FileInputStream
import java.io.IOException

internal class CoverVideoPlayer(
    private val mainHandler: Handler,
    private val onVideoSize: (Output, Int, Int, Int) -> Unit,
    private val onError: (Output, Exception) -> Unit
) {
    // 每次切歌和 Surface 重建各自有独立的身份，用引用校验过期请求。
    class Source(val file: File)

    class Output(val texture: SurfaceTexture) {
        @Volatile var firstFrameNs = Long.MIN_VALUE
        @Volatile var firstFrameSampled = false
    }

    private data class Request(val source: Source? = null, val output: Output? = null, val playing: Boolean = false)

    private class Video(val source: Source, val extractor: MediaExtractor, val format: MediaFormat) {
        val rotation = format.intOr(MediaFormat.KEY_ROTATION, 0)
        val firstSampleUs = extractor.sampleTime
        val frameNs = 1_000_000_000L / runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE) }
            .getOrDefault(30).coerceIn(1, 240)
        var lastRenderedUs = Long.MIN_VALUE
    }

    private data class Frame(val index: Int, val ptsUs: Long, val hasImage: Boolean, val endOfStream: Boolean)

    private val thread = HandlerThread("NLH-CoverVideo").apply { start() }
    private val decoderHandler = Handler(thread.looper)
    @Volatile private var requested = Request()
    private var released = false
    private val reconcile = Runnable { reconcileRequest() }

    // 以下媒体资源仅由解码线程访问。
    private var video: Video? = null
    private var decoder: Decoder? = null

    fun update(source: Source?, output: Output?, playing: Boolean) {
        val next = Request(source, output, playing)
        if (released || requested == next) return
        requested = next
        decoderHandler.removeCallbacks(reconcile)
        decoderHandler.post(reconcile)
    }

    fun finishFirstFrameSampling(output: Output) {
        output.firstFrameSampled = true
        decoderHandler.post(reconcile)
    }

    fun release() {
        if (released) return
        released = true
        requested = Request()
        decoderHandler.removeCallbacks(reconcile)
        decoderHandler.post {
            try {
                closeVideo()
            } finally {
                thread.quitSafely()
            }
        }
    }

    private fun reconcileRequest() {
        val next = requested
        if (video?.source !== next.source) closeVideo()
        if (decoder?.output !== next.output) closeDecoder()
        val output = next.output ?: return
        val source = next.source ?: return
        if (!next.playing) {
            decoder?.pause()
            return
        }
        if (!isCurrent(source, output)) return
        try {
            val currentVideo = video ?: openVideo(source).also { video = it }
            if (!isCurrent(source, output) || !requested.playing) return
            val current = decoder ?: configureDecoder(currentVideo, output) ?: return
            current.pump()
        } catch (error: Exception) {
            fail(source, output, error)
        }
    }

    private fun openVideo(source: Source): Video {
        val extractor = MediaExtractor()
        try {
            // setDataSource 会复制 fd，调用返回即可关闭自己的 fd。
            FileInputStream(source.file).use { extractor.setDataSource(it.fd) }
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    extractor.selectTrack(index)
                    return Video(source, extractor, format).also {
                        check(it.firstSampleUs >= 0L) { "Video track has no samples" }
                    }
                }
            }
            error("No video track")
        } catch (error: Exception) {
            releaseResource { extractor.release() }
            if (error is IOException || error is SecurityException) VideoCoverIndex.invalidate()
            throw error
        }
    }

    private fun configureDecoder(prior: Video, output: Output): Decoder? {
        val resumeUs = prior.lastRenderedUs
        val video = if (resumeUs == Long.MIN_VALUE) {
            if (prior.extractor.sampleTime == prior.firstSampleUs) prior else rewindSource(prior)
        } else {
            prior.extractor.seekTo(resumeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            if (prior.extractor.sampleTime < 0L) rewindSource(prior) else prior
        }
        // 部分没有索引的 fMP4 只能回到开头。避免后台追解整段视频。
        val discardBeforeUs = if (resumeUs != Long.MIN_VALUE &&
            video.extractor.sampleTime in (resumeUs - 2_000_000L)..resumeUs
        ) resumeUs else Long.MIN_VALUE
        val format = video.format
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
            ?: error("Unsupported format: $format")
        if (!isCurrent(video.source, output) || !requested.playing) return null
        val surface = Surface(output.texture)
        val codec = try {
            MediaCodec.createByCodecName(name)
        } catch (error: Exception) {
            releaseResource { surface.release() }
            throw error
        }
        val current = Decoder(video, output, surface, codec, discardBeforeUs)
        decoder = current
        if (!isCurrent(video.source, output)) {
            closeDecoder()
            return null
        }
        codec.setCallback(current, decoderHandler)
        codec.configure(format, surface, null, 0)
        if (!isCurrent(video.source, output) || !requested.playing) {
            closeDecoder()
            return null
        }
        current.publishSize(format)
        codec.start()
        current.started = true
        videoCoverLog("codec=$name file=${video.source.file.name} format=$format")
        return current
    }

    private inner class Decoder(
        var video: Video,
        val output: Output,
        val surface: Surface,
        val codec: MediaCodec,
        private var discardBeforeUs: Long
    ) : MediaCodec.Callback() {
        var started = false
        private val input = ArrayDeque<Int>()
        private val frames = ArrayDeque<Frame>()
        private var inputEnded = false
        private var flushing = false
        private var needsStart = false
        private var loopHasImage = false
        private var awaitingFirstFrameSample = false
        private var baseNs: Long? = null
        private var lastFrameDueNs: Long? = null
        private val render = Runnable { guarded { renderNext() } }
        private val restart = Runnable {
            guarded {
                flushing = false
                needsStart = true
                pump()
            }
        }

        private fun isCurrent() = decoder === this && isCurrent(video.source, output)
        private fun canPlay() = isCurrent() && requested.playing

        private inline fun guarded(action: () -> Unit) {
            if (!isCurrent()) return
            try {
                action()
            } catch (error: Exception) {
                fail(video.source, output, error)
            }
        }

        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = guarded {
            if (!flushing && !needsStart && !inputEnded) {
                input.addLast(index)
                feedInput()
            }
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = guarded {
            if (!flushing && !needsStart) {
                frames.addLast(Frame(
                    index,
                    info.presentationTimeUs,
                    info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0,
                    info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                ))
                if (frames.size == 1) renderNext()
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = guarded {
            publishSize(format)
        }

        override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) {
            if (isCurrent()) fail(video.source, output, error)
        }

        fun publishSize(format: MediaFormat) {
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            val cropWidth = format.intOr("crop-right", width - 1) - format.intOr("crop-left", 0) + 1
            val cropHeight = format.intOr("crop-bottom", height - 1) - format.intOr("crop-top", 0) + 1
            val rotation = video.rotation
            mainHandler.post { onVideoSize(output, cropWidth, cropHeight, rotation) }
        }

        fun pause() {
            decoderHandler.removeCallbacks(render)
            baseNs = null
            lastFrameDueNs = null
        }

        fun pump() {
            if (!canPlay() || flushing) return
            if (needsStart) {
                codec.start() // 异步 MediaCodec 在 flush 后需要重新 start。
                needsStart = false
            }
            feedInput()
            renderNext()
        }

        private fun feedInput() {
            while (input.isNotEmpty() && !inputEnded && canPlay()) {
                val index = input.first()
                val extractor = video.extractor
                val buffer = checkNotNull(codec.getInputBuffer(index))
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (!canPlay()) return
                input.removeFirst()
                if (size < 0) {
                    inputEnded = true
                    codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                } else {
                    check(extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0) {
                        "Encrypted video track"
                    }
                    val pts = extractor.sampleTime
                    codec.queueInputBuffer(index, 0, size, pts, 0)
                    extractor.advance()
                }
            }
        }

        private fun renderNext() {
            decoderHandler.removeCallbacks(render)
            if (awaitingFirstFrameSample) {
                if (!output.firstFrameSampled || !canPlay()) return
                awaitingFirstFrameSample = false
                if (video.lastRenderedUs != Long.MIN_VALUE) {
                    // 从取样完成时续播，避免等待主线程时累积的延迟导致丢帧。
                    val nowNs = System.nanoTime()
                    baseNs = nowNs - video.lastRenderedUs * 1_000L
                    lastFrameDueNs = nowNs
                }
            }
            while (frames.isNotEmpty() && canPlay()) {
                val frame = frames.first()
                val display = frame.hasImage && frame.ptsUs >= discardBeforeUs
                val nowNs = System.nanoTime()
                val dueNs = when {
                    display -> {
                        val ptsNs = frame.ptsUs * 1_000L
                        val base = baseNs ?: (nowNs - ptsNs).also { baseNs = it }
                        base + ptsNs
                    }
                    frame.endOfStream -> lastFrameDueNs?.plus(video.frameNs) ?: nowNs
                    else -> nowNs
                }
                val delayNs = dueNs - nowNs
                if (delayNs > 0L) {
                    decoderHandler.postDelayed(render, (delayNs + 999_999L) / 1_000_000L)
                    return
                }
                if (!canPlay()) return
                frames.removeFirst()
                if (display && (!loopHasImage || -delayNs <= video.frameNs)) {
                    if (output.firstFrameNs == Long.MIN_VALUE) {
                        awaitingFirstFrameSample = true
                        output.firstFrameNs = nowNs
                        videoCoverLog("first frame released pts=${frame.ptsUs} ts=$nowNs")
                    }
                    codec.releaseOutputBuffer(frame.index, nowNs)
                    video.lastRenderedUs = frame.ptsUs
                    lastFrameDueNs = dueNs
                    discardBeforeUs = Long.MIN_VALUE
                    loopHasImage = true
                } else {
                    codec.releaseOutputBuffer(frame.index, false)
                }
                if (frame.endOfStream) {
                    rewind()
                    return
                }
                if (awaitingFirstFrameSample) return
            }
        }

        private fun rewind() {
            check(loopHasImage) { "Video ended without a displayable frame" }
            video = rewindSource(video)
            video.lastRenderedUs = Long.MIN_VALUE
            pause()
            input.clear()
            frames.clear()
            inputEnded = false
            loopHasImage = false
            flushing = true
            codec.flush()
            // 先让旧的 buffer 回调出队，它们的索引在 flush 后已经失效。
            decoderHandler.post(restart)
        }

        fun close() {
            decoderHandler.removeCallbacks(render)
            decoderHandler.removeCallbacks(restart)
            try {
                if (started) releaseResource { codec.stop() }
            } finally {
                releaseResource { codec.release() }
                releaseResource { surface.release() }
            }
        }
    }

    private fun rewindSource(prior: Video): Video {
        prior.extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        if (prior.extractor.sampleTime == prior.firstSampleUs) return prior
        // 个别 fMP4 extractor 在 EOS 后无法 seek，重新打开视频轨即可从头读取。
        return openVideo(prior.source).also {
            video = it
            releaseResource { prior.extractor.release() }
        }
    }

    private fun isCurrent(source: Source, output: Output): Boolean {
        val request = requested
        return request.source === source && request.output === output
    }

    private fun fail(source: Source, output: Output, error: Exception) {
        closeVideo()
        if (isCurrent(source, output)) mainHandler.post { onError(output, error) }
    }

    private fun closeDecoder() {
        val old = decoder
        decoder = null
        old?.close()
    }

    private fun closeVideo() {
        closeDecoder()
        val old = video
        video = null
        if (old != null) releaseResource { old.extractor.release() }
    }

    private inline fun releaseResource(release: () -> Unit) {
        try {
            release()
        } catch (error: Exception) {
            videoCoverLog("error releasing video resources", error)
        }
    }
}

private fun MediaFormat.intOr(key: String, default: Int): Int =
    if (containsKey(key)) getInteger(key) else default
