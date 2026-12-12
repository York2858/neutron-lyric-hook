package io.github.neutronlyrichook

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.LruCache
import java.io.File

internal object QueueCoverRepository {
    // Keep the old 192-entry ceiling and bound the cost of large or non-square thumbnails.
    private const val CACHE_BYTES = 24 * 1024 * 1024
    private val coverCache = object : LruCache<Long, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: Long, value: Bitmap): Int =
            value.allocationByteCount.coerceAtLeast(CACHE_BYTES / 192)
    }
    private val noCoverCache = LruCache<Long, Boolean>(2048)

    fun isKnownMissing(guid: Long): Boolean = guid != 0L && noCoverCache.get(guid) == true

    fun getCachedCoverThumbnail(guid: Long): Bitmap? {
        if (guid == 0L) return null
        return coverCache.get(guid)
    }

    fun loadCoverThumbnail(item: QueueTrackItem, targetPx: Int): Bitmap? {
        if (item.guid != 0L) {
            coverCache.get(item.guid)?.let { if (!it.isRecycled) return it }
            if (isKnownMissing(item.guid)) return null
        }
        val side = targetPx.coerceIn(64, 240)
        var bmp: Bitmap? = null

        val fPath = item.filePath
        if (!fPath.isNullOrBlank() && File(fPath).isFile) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(fPath)
                val embedded = retriever.embeddedPicture
                if (embedded != null && embedded.isNotEmpty()) {
                    bmp = decodeSampledBytes(embedded, side)
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { retriever.release() }
            }
        }

        if (bmp == null) {
            val cPath = item.coverPath
            if (!cPath.isNullOrBlank() && File(cPath).isFile) {
                bmp = decodeSampledFile(cPath, side)
            }
        }

        if (item.guid != 0L) {
            if (bmp != null) {
                if (bmp.allocationByteCount <= CACHE_BYTES) coverCache.put(item.guid, bmp)
            } else {
                noCoverCache.put(item.guid, true)
            }
        }
        return bmp
    }

    private fun decodeSampledBytes(bytes: ByteArray, reqSide: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        opts.inSampleSize = computeInSampleSize(opts.outWidth, opts.outHeight, reqSide)
        opts.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun decodeSampledFile(path: String, reqSide: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        opts.inSampleSize = computeInSampleSize(opts.outWidth, opts.outHeight, reqSide)
        opts.inJustDecodeBounds = false
        return BitmapFactory.decodeFile(path, opts)
    }

    private fun computeInSampleSize(w: Int, h: Int, req: Int): Int {
        var sample = 1
        while ((w / (sample * 2)) >= req && (h / (sample * 2)) >= req) {
            sample *= 2
        }
        return sample
    }
}
