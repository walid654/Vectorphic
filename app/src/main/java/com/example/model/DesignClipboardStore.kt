package com.example.model

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Snapshot of copied in-app elements shared across the entire process so users can
 * Copy in one design/project, navigate Home, open or create another project, and Paste
 * the exact same elements at their exact original dimensions and relative layout.
 */
data class DesignClipboardPayload(
  val elements: List<CanvasElement>,
  val sourceDesignId: String,
  val sourceWidthPx: Int,
  val sourceHeightPx: Int,
  val copiedAtMillis: Long = System.currentTimeMillis(),
)

object DesignClipboardStore {
  @Volatile private var payload: DesignClipboardPayload? = null
  @Volatile private var lastObservedSystemClipTimestamp: Long = 0L

  fun copy(
    elements: List<CanvasElement>,
    sourceDesignId: String,
    sourceWidthPx: Int,
    sourceHeightPx: Int,
    context: Context? = null,
  ) {
    if (elements.isEmpty()) return
    payload =
      DesignClipboardPayload(
        elements = elements.toList(),
        sourceDesignId = sourceDesignId,
        sourceWidthPx = sourceWidthPx.coerceAtLeast(1),
        sourceHeightPx = sourceHeightPx.coerceAtLeast(1),
        copiedAtMillis = System.currentTimeMillis(),
      )
    if (context != null) {
      val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
      val ts = cm?.primaryClipDescription?.timestamp ?: 0L
      if (ts > 0L) {
        lastObservedSystemClipTimestamp = maxOf(lastObservedSystemClipTimestamp, ts)
      }
    }
  }

  fun peek(): DesignClipboardPayload? = payload

  fun hasElements(): Boolean = !payload?.elements.isNullOrEmpty()

  fun markSystemClipHandled(timestamp: Long) {
    if (timestamp > 0L) {
      lastObservedSystemClipTimestamp = maxOf(lastObservedSystemClipTimestamp, timestamp)
    }
  }

  fun getLastHandledSystemClipTimestamp(): Long = lastObservedSystemClipTimestamp

  /**
   * Returns true if the Android system clipboard currently appears to hold an image URI,
   * HTML `<img src>`, data-URI image, or direct image URL.
   * Safe to call on the main thread (never performs network I/O or bitmap decoding).
   */
  fun hasSystemClipboardImageCandidate(context: Context): Boolean {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
    if (!cm.hasPrimaryClip()) return false
    val desc = cm.primaryClipDescription ?: return false
    if (
      desc.hasMimeType("image/*") ||
      desc.hasMimeType("image/png") ||
      desc.hasMimeType("image/jpeg") ||
      desc.hasMimeType("image/webp") ||
      desc.hasMimeType("image/gif")
    ) {
      return true
    }
    val clip = cm.primaryClip ?: return false
    if (clip.itemCount <= 0) return false
    val item = clip.getItemAt(0)
    val uri = item.uri
    if (uri != null) {
      val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty()
      if (mime.startsWith("image/", ignoreCase = true)) return true
      val uriStr = uri.toString().lowercase()
      if (isLikelyImageUrlOrPath(uriStr)) return true
    }
    val html = item.htmlText.orEmpty()
    if (extractImgSrcFromHtml(html) != null) return true
    val text = item.text?.toString()?.trim().orEmpty()
    if (text.startsWith("data:image/", ignoreCase = true)) return true
    if (looksLikeWebImageUrl(text)) return true
    return desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_URILIST)
  }

  /**
   * Returns true when the system clipboard holds an image candidate that is NEWER than
   * the last in-app copy (or when there is no in-app copy yet).
   */
  fun shouldPreferSystemImageClipboard(context: Context): Boolean {
    if (!hasSystemClipboardImageCandidate(context)) return false
    val internal = payload ?: return true
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
    val sysTs = cm.primaryClipDescription?.timestamp ?: 0L
    // If Android provides a clip timestamp, prefer system image when newer than both
    // the last handled clip and the last in-app copy timestamp.
    return if (sysTs > 0L) {
      sysTs > lastObservedSystemClipTimestamp && sysTs > internal.copiedAtMillis
    } else {
      false
    }
  }

  /**
   * Reads a copied image from the Android system clipboard (URI from Chrome/gallery/Gboard,
   * HTML `<img src="...">`, `data:image/...;base64,...`, or direct `http/https` image URL),
   * validates that it decodes as a real image, and saves a durable copy in internal storage.
   */
  suspend fun importImageFromSystemClipboard(context: Context): Result<Pair<File, String>> =
    withContext(Dispatchers.IO) {
      try {
        val cm =
          context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return@withContext Result.failure(IllegalStateException("Clipboard unavailable"))
        val clip =
          cm.primaryClip
            ?: return@withContext Result.failure(IllegalStateException("Clipboard is empty"))
        if (clip.itemCount <= 0) {
          return@withContext Result.failure(IllegalStateException("Clipboard is empty"))
        }
        val sysTs = clip.description?.timestamp ?: 0L
        val item = clip.getItemAt(0)

        // 1. Direct content:// or file:// image URI (e.g., Chrome "Copy image", Gallery, Gboard)
        val uri = item.uri
        if (uri != null) {
          val saved = copyUriImageToInternalFile(context, uri)
          if (saved != null) {
            markSystemClipHandled(sysTs)
            return@withContext Result.success(saved to "Pasted Image")
          }
        }

        // 2. HTML snippet containing <img src="...">
        val htmlSrc = extractImgSrcFromHtml(item.htmlText.orEmpty())
        if (!htmlSrc.isNullOrBlank()) {
          val saved =
            when {
              htmlSrc.startsWith("data:image/", ignoreCase = true) ->
                decodeDataUriImageToFile(context, htmlSrc)
              htmlSrc.startsWith("http://", ignoreCase = true) ||
                htmlSrc.startsWith("https://", ignoreCase = true) ->
                downloadUrlImageToFile(context, htmlSrc)
              else -> null
            }
          if (saved != null) {
            markSystemClipHandled(sysTs)
            return@withContext Result.success(saved to "Web Image")
          }
        }

        // 3. Plain text data URI or direct web image URL
        val text = item.text?.toString()?.trim().orEmpty()
        if (text.startsWith("data:image/", ignoreCase = true)) {
          val saved = decodeDataUriImageToFile(context, text)
          if (saved != null) {
            markSystemClipHandled(sysTs)
            return@withContext Result.success(saved to "Pasted Image")
          }
        }
        if (text.startsWith("http://", ignoreCase = true) || text.startsWith("https://", ignoreCase = true)) {
          val saved = downloadUrlImageToFile(context, text)
          if (saved != null) {
            markSystemClipHandled(sysTs)
            return@withContext Result.success(saved to "Web Image")
          }
        }

        Result.failure(IllegalStateException("No image found on clipboard"))
      } catch (e: Exception) {
        Result.failure(e)
      }
    }

  private fun pastedUploadsDir(context: Context): File =
    File(context.filesDir, "uploads").apply { mkdirs() }

  private fun copyUriImageToInternalFile(context: Context, uri: Uri): File? {
    return runCatching {
      val mime = context.contentResolver.getType(uri).orEmpty().lowercase()
      val ext =
        when {
          mime.contains("png") -> "png"
          mime.contains("webp") -> "webp"
          mime.contains("gif") -> "gif"
          mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
          else -> "png"
        }
      val bytes =
        context.contentResolver.openInputStream(uri)?.use { input ->
          readBoundedBytes(input, MAX_IMAGE_BYTES)
        } ?: return null
      if (bytes.isEmpty()) return null
      if (!canDecodeImageBytes(bytes)) return null
      val outFile = File(pastedUploadsDir(context), "pasted_${UUID.randomUUID()}.$ext")
      FileOutputStream(outFile).use { it.write(bytes) }
      outFile
    }.getOrNull()
  }

  private fun decodeDataUriImageToFile(context: Context, dataUri: String): File? {
    return runCatching {
      val commaIdx = dataUri.indexOf(',')
      if (commaIdx <= 0) return null
      val header = dataUri.substring(0, commaIdx).lowercase()
      if (!header.contains(";base64")) return null
      val b64 = dataUri.substring(commaIdx + 1).trim()
      val bytes = Base64.decode(b64, Base64.DEFAULT)
      if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) return null
      if (!canDecodeImageBytes(bytes)) return null
      val ext =
        when {
          header.contains("png") -> "png"
          header.contains("webp") -> "webp"
          else -> "jpg"
        }
      val outFile = File(pastedUploadsDir(context), "pasted_${UUID.randomUUID()}.$ext")
      FileOutputStream(outFile).use { it.write(bytes) }
      outFile
    }.getOrNull()
  }

  private fun downloadUrlImageToFile(context: Context, urlString: String): File? {
    var conn: HttpURLConnection? = null
    return try {
      val url = URL(urlString)
      val protocol = url.protocol.lowercase()
      if (protocol != "http" && protocol != "https") return null
      conn =
        (url.openConnection() as HttpURLConnection).apply {
          connectTimeout = 10_000
          readTimeout = 15_000
          instanceFollowRedirects = true
          requestMethod = "GET"
          setRequestProperty("User-Agent", "Mozilla/5.0 (Android) Vectorphic/1.0")
          setRequestProperty("Accept", "image/webp,image/png,image/jpeg,image/*;q=0.9,*/*;q=0.5")
        }
      val code = conn.responseCode
      if (code !in 200..299) return null
      val contentType = conn.contentType.orEmpty().lowercase()
      val bytes =
        conn.inputStream.use { input ->
          readBoundedBytes(input, MAX_IMAGE_BYTES)
        } ?: return null
      if (bytes.isEmpty()) return null
      if (!canDecodeImageBytes(bytes)) return null
      val ext =
        when {
          contentType.contains("png") -> "png"
          contentType.contains("webp") -> "webp"
          contentType.contains("gif") -> "gif"
          contentType.contains("jpeg") || contentType.contains("jpg") -> "jpg"
          urlString.lowercase().contains(".png") -> "png"
          urlString.lowercase().contains(".webp") -> "webp"
          else -> {
            // Re-encode unknown valid bitmap stream safely to PNG
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val outFile = File(pastedUploadsDir(context), "pasted_${UUID.randomUUID()}.png")
            FileOutputStream(outFile).use { out ->
              bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            bmp.recycle()
            return outFile
          }
        }
      val outFile = File(pastedUploadsDir(context), "pasted_${UUID.randomUUID()}.$ext")
      FileOutputStream(outFile).use { it.write(bytes) }
      outFile
    } catch (_: Exception) {
      null
    } finally {
      conn?.disconnect()
    }
  }

  private fun canDecodeImageBytes(bytes: ByteArray): Boolean {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    return opts.outWidth > 0 && opts.outHeight > 0
  }

  private fun readBoundedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray? {
    val bos = ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    var total = 0
    while (true) {
      val read = input.read(buf)
      if (read <= 0) break
      total += read
      if (total > maxBytes) return null
      bos.write(buf, 0, read)
    }
    return bos.toByteArray()
  }

  private val IMG_SRC_REGEX = Regex("""<img[^>]+src\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

  private fun extractImgSrcFromHtml(html: String): String? {
    if (html.isBlank()) return null
    val match = IMG_SRC_REGEX.find(html) ?: return null
    return match.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
      ?.replace("&amp;", "&")
  }

  private fun looksLikeWebImageUrl(raw: String): Boolean {
    val s = raw.lowercase()
    if (!s.startsWith("http://") && !s.startsWith("https://")) return false
    if (s.contains(' ') || s.contains('\n')) return false
    return isLikelyImageUrlOrPath(s)
  }

  private fun isLikelyImageUrlOrPath(lower: String): Boolean {
    val pathOnly = lower.substringBefore('?').substringBefore('#')
    return pathOnly.endsWith(".png") ||
      pathOnly.endsWith(".jpg") ||
      pathOnly.endsWith(".jpeg") ||
      pathOnly.endsWith(".webp") ||
      pathOnly.endsWith(".gif") ||
      pathOnly.endsWith(".bmp") ||
      lower.contains("format=png") ||
      lower.contains("format=jpg") ||
      lower.contains("format=webp") ||
      lower.contains("images.unsplash.com") ||
      lower.contains("lh3.googleusercontent.com")
  }

  private const val MAX_IMAGE_BYTES = 20 * 1024 * 1024 // 20 MB safety cap
}
