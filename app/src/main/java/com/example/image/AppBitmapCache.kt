package com.example.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max

/**
 * Bounded, thread-safe in-memory cache + sampled off-thread bitmap decoder.
 * Avoids repeated synchronous BitmapFactory.decodeFile() calls on the main thread
 * and caps thumbnail memory usage for carousels and grids.
 */
object AppBitmapCache {
  private data class CachedEntry(
    val imageBitmap: ImageBitmap,
    val signature: String,
    val sizeKb: Int,
  )

  private val maxCacheKb: Int =
    ((Runtime.getRuntime().maxMemory() / 1024L) / 12L)
      .toInt()
      .coerceIn(4 * 1024, 32 * 1024)

  private val lru =
    object : LruCache<String, CachedEntry>(maxCacheKb) {
      override fun sizeOf(key: String, value: CachedEntry): Int = value.sizeKb
    }

  private val lastSignatureByPath = ConcurrentHashMap<String, String>()

  private fun cacheKey(path: String, maxDim: Int): String = "$path|$maxDim"

  /**
   * Fast main-thread safe lookup with zero disk I/O.
   */
  fun peekCached(path: String?, maxDim: Int): ImageBitmap? {
    if (path.isNullOrBlank()) return null
    val entry = lru.get(cacheKey(path, maxDim)) ?: return null
    val expectedSig = lastSignatureByPath[path]
    return if (expectedSig == null || entry.signature == expectedSig) entry.imageBitmap else null
  }

  fun invalidate(path: String?) {
    if (path.isNullOrBlank()) return
    lastSignatureByPath.remove(path)
    // Remove common bucket keys without blocking
    val prefix = "$path|"
    val keys = lru.snapshot().keys.filter { it.startsWith(prefix) }
    keys.forEach { lru.remove(it) }
  }

  /**
   * Evicts cached bitmaps gracefully under Android memory pressure.
   * Separates running-state levels (5..15) from background levels (20..80) so
   * TRIM_MEMORY_UI_HIDDEN (20) does not mistakenly match TRIM_MEMORY_RUNNING_CRITICAL (15).
   */
  @Suppress("DEPRECATION")
  fun trimMemory(level: Int) {
    when {
      level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
        level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
        lru.evictAll()
        lastSignatureByPath.clear()
      }
      level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
        lru.trimToSize(maxCacheKb / 3)
      }
      level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> {
        lru.trimToSize(maxCacheKb / 2)
      }
      level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
        lru.trimToSize((maxCacheKb * 2) / 3)
      }
    }
  }

  fun clearAll() {
    lru.evictAll()
    lastSignatureByPath.clear()
  }

  /**
   * Must be called from a background dispatcher (e.g., Dispatchers.IO).
   */
  fun decodeOrGet(path: String?, maxDim: Int): ImageBitmap? {
    if (path.isNullOrBlank()) return null
    return try {
      val file = File(path)
      if (!file.exists() || !file.isFile) return null
      val sig = "${file.lastModified()}_${file.length()}"
      val key = cacheKey(path, maxDim)
      val existing = lru.get(key)
      if (existing != null && existing.signature == sig) {
        lastSignatureByPath[path] = sig
        return existing.imageBitmap
      }

      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(file.absolutePath, bounds)
      if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

      var sample = 1
      while (max(bounds.outWidth / sample, bounds.outHeight / sample) > maxDim) {
        sample *= 2
      }
      val opts =
        BitmapFactory.Options().apply {
          inSampleSize = sample
          inPreferredConfig = Bitmap.Config.ARGB_8888
        }
      val decoded: Bitmap? =
        try {
          BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: OutOfMemoryError) {
          lru.trimToSize(maxCacheKb / 4)
          opts.inSampleSize = sample * 2
          opts.inPreferredConfig = Bitmap.Config.RGB_565
          try {
            BitmapFactory.decodeFile(file.absolutePath, opts)
          } catch (_: OutOfMemoryError) {
            null
          }
        }
      val img = decoded?.asImageBitmap() ?: return null
      val kb = ((decoded.allocationByteCount) / 1024).coerceAtLeast(1)
      lastSignatureByPath[path] = sig
      lru.put(key, CachedEntry(imageBitmap = img, signature = sig, sizeKb = kb))
      img
    } catch (_: Throwable) {
      null
    }
  }
}
