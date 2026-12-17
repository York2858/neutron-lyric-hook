package io.github.neutronlyrichook

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.util.LruCache
import java.util.concurrent.Executors

/** Small async bitmap loader + memory cache for comment avatars, covers and attached images. */
internal class CommentsImageLoader(private val handler: Handler) {
    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount.coerceAtLeast(1)
    }
    private val executor = Executors.newFixedThreadPool(3) { runnable ->
        Thread(runnable, "NLH-CommentsImage").apply { isDaemon = true }
    }

    private fun cacheKey(url: String, targetPx: Int): String = "$url|$targetPx"

    fun getCached(url: String, targetPx: Int): Bitmap? {
        if (url.isBlank()) return null
        return cache.get(cacheKey(url, targetPx))?.takeIf { !it.isRecycled }
    }

    fun load(url: String, targetPx: Int, onLoaded: (Bitmap) -> Unit) {
        if (url.isBlank()) return
        val key = cacheKey(url, targetPx)
        cache.get(key)?.takeIf { !it.isRecycled }?.let {
            onLoaded(it)
            return
        }
        executor.execute {
            val bitmap = fetch(url, targetPx) ?: return@execute
            cache.put(key, bitmap)
            handler.post { onLoaded(bitmap) }
        }
    }

    fun release() {
        executor.shutdownNow()
        cache.evictAll()
    }

    private fun fetch(url: String, targetPx: Int): Bitmap? {
        return try {
            val resp = CommentHttp.request(
                url = url,
                method = "GET",
                headers = mapOf(
                    "Accept" to "image/avif,image/webp,image/apng,image/*,*/*;q=0.8",
                    "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
                ),
                connectTimeoutMs = 10_000,
                readTimeoutMs = 15_000
            )
            if (!resp.isSuccessful || resp.body.isEmpty()) return null
            val bytes = resp.body
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            val want = targetPx.coerceAtLeast(1)
            while (bounds.outWidth / (sample * 2) >= want && bounds.outHeight / (sample * 2) >= want) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }
}
