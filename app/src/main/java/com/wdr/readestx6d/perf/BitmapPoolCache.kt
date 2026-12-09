package com.wdr.readestx6d.perf

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.io.InputStream

/**
 * Memory-bounded Bitmap cache tuned for Mali-T760 MP2 GPU & Android 5.1 ART heap limits.
 *
 * - Prefers RGB_565 (2 bytes/pixel vs 4 bytes/pixel for ARGB_8888), halving texture upload
 *   bandwidth on Mali-T760 MP2 and doubling effective cache capacity for covers & comic pages.
 * - Uses power-of-two inSampleSize downsampling before decoding to avoid temporary giant allocations.
 */
object BitmapPoolCache {

    // Cap cache strictly at 6MB..12MB on Android 5.1 (where Bitmap pixels live in Dalvik/ART heap)
    private val maxCacheKb: Int = run {
        val maxMemKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        (maxMemKb / 16).coerceIn(6 * 1024, 12 * 1024)
    }

    private val cache = object : LruCache<String, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.byteCount / 1024).coerceAtLeast(1)
        }
    }

    fun get(key: String): Bitmap? = cache.get(key)?.takeIf { !it.isRecycled }

    fun put(key: String, bitmap: Bitmap) {
        if (!bitmap.isRecycled) {
            cache.put(key, bitmap)
        }
    }

    fun trimHalf() {
        cache.trimToSize(maxCacheKb / 2)
    }

    fun trimToQuarter() {
        cache.trimToSize(maxCacheKb / 4)
    }

    fun evictPrefix(prefix: String) {
        val keys = cache.snapshot().keys
        for (k in keys) {
            if (k.startsWith(prefix)) {
                cache.remove(k)
            }
        }
    }

    fun clearAll() {
        cache.evictAll()
    }

    /**
     * Decode a file with subsampling and RGB_565 config for minimal RAM & GPU upload cost.
     */
    fun decodeSampledFile(
        file: File,
        reqWidth: Int,
        reqHeight: Int,
        preferRgb565: Boolean = true
    ): Bitmap? {
        if (!file.exists() || file.length() == 0L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val opts = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
            inPreferredConfig = if (preferRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        return try {
            BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: OutOfMemoryError) {
            clearAll()
            opts.inSampleSize *= 2
            try {
                BitmapFactory.decodeFile(file.absolutePath, opts)
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun decodeSampledBytes(
        bytes: ByteArray,
        reqWidth: Int,
        reqHeight: Int,
        preferRgb565: Boolean = true
    ): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val opts = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
            inPreferredConfig = if (preferRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: OutOfMemoryError) {
            clearAll()
            null
        }
    }

    fun decodeSampledStream(
        openStream: () -> InputStream?,
        reqWidth: Int,
        reqHeight: Int,
        preferRgb565: Boolean = true
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = openStream() ?: return null
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val opts = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
            inPreferredConfig = if (preferRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        return try {
            openStream()?.use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (_: OutOfMemoryError) {
            clearAll()
            null
        }
    }

    fun calculateInSampleSize(width: Int, height: Int, reqWidth: Int, reqHeight: Int): Int {
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight = height / 2
            val halfWidth = width / 2
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize.coerceAtLeast(1)
    }
}
