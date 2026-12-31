package com.example.model

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.example.ai.AiBrushAnalysis
import com.example.ai.AiBrushAnalysisResult
import com.example.ai.AiBrushGenerator
import com.example.image.BackgroundRemovalEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class CustomBrushRenderMode(val label: String) {
  STAMP("Stamp"),
  STRETCH("Stretch"),
}

@Immutable
data class CustomImageBrush(
  val id: String,
  val name: String,
  val stampFilePath: String,
  val widthPx: Int,
  val heightPx: Int,
  val dominantColorHex: String = "#0F172A",
  val renderMode: CustomBrushRenderMode = CustomBrushRenderMode.STRETCH,
  val spacingPct: Float = 10f,
  val followPath: Boolean = true,
  val tintWithColor: Boolean = false,
  val defaultWidthPx: Float = 160f,
  val createdAtMs: Long = System.currentTimeMillis(),
  val isPhotoshopBrush: Boolean = false,
  val useSoftTip: Boolean = false,
  val scatterPct: Float = 0f,
  val scatterCount: Int = 1,
  val sizeJitterPct: Float = 0f,
  val angleJitterPct: Float = 0f,
  val flowPct: Float = 100f,
  val defaultAngleDeg: Float = 0f,
  val defaultRoundnessPct: Float = 100f,
  val flipX: Boolean = false,
  val flipY: Boolean = false,
  val category: String = CustomBrushStore.DEFAULT_IMAGE_CATEGORY,
)

data class CustomBrushCreationOutcome(
  val brush: CustomImageBrush,
  val usedAiVision: Boolean,
  val notice: String? = null,
)

/**
 * Memory-safe LRU bitmap cache for custom image brush stamps:
 * - Original full-color ARGB_8888 Android Bitmap
 * - Compose ImageBitmap wrapper
 * - Crisp zero-halo pure-black vector mask Bitmap (for BLACK & TINT modes with ZERO white fringe)
 */
object CustomBrushBitmapCache {
  private const val MAX_ANDROID_CACHE_BYTES = 48 * 1024 * 1024
  private const val MAX_MASK_CACHE_BYTES = 24 * 1024 * 1024
  private const val MAX_COMPOSE_ENTRIES = 16
  private val androidCache =
    object : LruCache<String, Bitmap>(MAX_ANDROID_CACHE_BYTES) {
      override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }
  private val composeCache = object : LruCache<String, ImageBitmap>(MAX_COMPOSE_ENTRIES) {}
  private val vectorMaskCache =
    object : LruCache<String, Bitmap>(MAX_MASK_CACHE_BYTES) {
      override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

  fun getAndroidBitmap(path: String?): Bitmap? {
    if (path.isNullOrBlank()) return null
    androidCache.get(path)?.let { if (!it.isRecycled) return it }
    val file = File(path)
    if (!file.exists() || !file.isFile) return null
    val decoded =
      runCatching {
        BitmapFactory.decodeFile(
          file.absolutePath,
          BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
        )
      }.getOrNull() ?: return null
    androidCache.put(path, decoded)
    return decoded
  }

  fun getComposeBitmap(path: String?): ImageBitmap? {
    if (path.isNullOrBlank()) return null
    composeCache.get(path)?.let { return it }
    val bmp = getAndroidBitmap(path) ?: return null
    val img = bmp.asImageBitmap()
    composeCache.put(path, img)
    return img
  }

  /**
   * Produces a razor-sharp, vector-crisp pure-black (`#000000`) alpha mask from the stamp bitmap.
   * Faint compression dust is forced to alpha 0 and bristle edges are tightened cleanly with zero
   * white or gray stroke halo.
   */
  fun getVectorMaskBitmap(path: String?): Bitmap? {
    if (path.isNullOrBlank()) return null
    vectorMaskCache.get(path)?.let { if (!it.isRecycled) return it }
    val src = getAndroidBitmap(path) ?: return null
    val w = src.width
    val h = src.height
    if (w < 1 || h < 1) return null
    val pixels = IntArray(w * h)
    src.getPixels(pixels, 0, w, 0, 0, w, h)
    for (i in pixels.indices) {
      val a = AndroidColor.alpha(pixels[i])
      val outA =
        when {
          a <= 36 -> 0
          a >= 145 -> 255
          else -> {
            // Smooth vector-crisp edge transition between faint dust and solid bristle ink
            val t = (a - 36f) / (145f - 36f)
            val s = t * t * (3f - 2f * t)
            (s * 255f).roundToInt().coerceIn(0, 255)
          }
        }
      pixels[i] = (outA shl 24) // Pure #000000 RGB with crisp alpha
    }
    val mask = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    vectorMaskCache.put(path, mask)
    return mask
  }

  fun evict(path: String?) {
    if (path.isNullOrBlank()) return
    androidCache.remove(path)
    composeCache.remove(path)
    vectorMaskCache.remove(path)
    CustomBrushVectorizer.evict(path)
  }
}

/**
 * Local JSON + PNG persistence for user-created image brushes in `filesDir/custom_brushes/`.
 */
object CustomBrushStore {
  private const val DIR_NAME = "custom_brushes"
  private const val META_FILE = "brushes.json"
  const val DEFAULT_IMAGE_CATEGORY = "Image Brushes"
  const val DEFAULT_PS_CATEGORY = "Photoshop Brushes"

  private val trailingNumberRegex = Regex("[\\s_\\-#]+\\d+$")

  private fun inferBasePackPrefix(name: String): String {
    val cleaned = name.trim().replace(trailingNumberRegex, "").trim()
    return if (cleaned.length >= 3) cleaned else ""
  }

  private fun dir(context: Context): File =
    File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

  private fun metaFile(context: Context): File = File(dir(context), META_FILE)

  suspend fun loadAll(context: Context): List<CustomImageBrush> = withContext(Dispatchers.IO) {
    val file = metaFile(context)
    if (!file.exists()) return@withContext emptyList()
    runCatching {
      val arr = JSONArray(file.readText())
      // First pass: collect raw entries so legacy .abr brushes without a stored category
      // can be grouped cleanly by shared prefix (e.g. "Smoke Brush 1", "Smoke Brush 2" -> "Smoke Brush")
      val rawObjs = ArrayList<JSONObject>(arr.length())
      val legacyPrefixCounts = HashMap<String, Int>()
      for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val stampPath = obj.optString("stampFilePath", "")
        if (stampPath.isBlank() || !File(stampPath).exists()) continue
        rawObjs.add(obj)
        val storedCat = obj.optString("category", "").trim()
        val isPs = obj.optBoolean("isPhotoshopBrush", false)
        if (storedCat.isEmpty() && isPs) {
          val prefix = inferBasePackPrefix(obj.optString("name", ""))
          if (prefix.isNotEmpty()) {
            val key = prefix.lowercase()
            legacyPrefixCounts[key] = (legacyPrefixCounts[key] ?: 0) + 1
          }
        }
      }

      buildList {
        for (obj in rawObjs) {
          val stampPath = obj.optString("stampFilePath", "")
          val mode =
            runCatching { CustomBrushRenderMode.valueOf(obj.optString("renderMode", "STRETCH")) }
              .getOrDefault(CustomBrushRenderMode.STRETCH)
          val name = obj.optString("name", "Image Brush")
          val isPs = obj.optBoolean("isPhotoshopBrush", false)
          val storedCat = obj.optString("category", "").trim()
          val resolvedCategory =
            when {
              storedCat.isNotEmpty() -> storedCat
              isPs -> {
                val prefix = inferBasePackPrefix(name)
                if (prefix.isNotEmpty() && (legacyPrefixCounts[prefix.lowercase()] ?: 0) >= 2) {
                  prefix
                } else {
                  DEFAULT_PS_CATEGORY
                }
              }
              else -> DEFAULT_IMAGE_CATEGORY
            }
          add(
            CustomImageBrush(
              id = obj.optString("id", newId()),
              name = name,
              stampFilePath = stampPath,
              widthPx = obj.optInt("widthPx", 256).coerceAtLeast(1),
              heightPx = obj.optInt("heightPx", 128).coerceAtLeast(1),
              dominantColorHex = obj.optString("dominantColorHex", "#0F172A"),
              renderMode = mode,
              spacingPct = obj.optDouble("spacingPct", 10.0).toFloat().coerceIn(5f, 150f),
              followPath = obj.optBoolean("followPath", true),
              tintWithColor = obj.optBoolean("tintWithColor", false),
              defaultWidthPx = obj.optDouble("defaultWidthPx", 160.0).toFloat().coerceIn(8f, 1600f),
              createdAtMs = obj.optLong("createdAtMs", 0L),
              isPhotoshopBrush = isPs,
              useSoftTip = obj.optBoolean("useSoftTip", false),
              scatterPct = obj.optDouble("scatterPct", 0.0).toFloat().coerceIn(0f, 300f),
              scatterCount = obj.optInt("scatterCount", 1).coerceIn(1, 8),
              sizeJitterPct = obj.optDouble("sizeJitterPct", 0.0).toFloat().coerceIn(0f, 100f),
              angleJitterPct = obj.optDouble("angleJitterPct", 0.0).toFloat().coerceIn(0f, 100f),
              flowPct = obj.optDouble("flowPct", 100.0).toFloat().coerceIn(10f, 100f),
              defaultAngleDeg = obj.optDouble("defaultAngleDeg", 0.0).toFloat().coerceIn(-180f, 180f),
              defaultRoundnessPct = obj.optDouble("defaultRoundnessPct", 100.0).toFloat().coerceIn(10f, 100f),
              flipX = obj.optBoolean("flipX", false),
              flipY = obj.optBoolean("flipY", false),
              category = resolvedCategory,
            )
          )
          // Pre-trace/load vector compound paths on IO thread so even existing saved brushes draw razor-sharp immediately
          CustomBrushVectorizer.getOrTrace(stampPath)
        }
      }
    }.getOrDefault(emptyList())
  }

  suspend fun saveAll(context: Context, brushes: List<CustomImageBrush>) = withContext(Dispatchers.IO) {
    runCatching {
      val arr = JSONArray()
      brushes.forEach { b ->
        arr.put(
          JSONObject().apply {
            put("id", b.id)
            put("name", b.name)
            put("stampFilePath", b.stampFilePath)
            put("widthPx", b.widthPx)
            put("heightPx", b.heightPx)
            put("dominantColorHex", b.dominantColorHex)
            put("renderMode", b.renderMode.name)
            put("spacingPct", b.spacingPct.toDouble())
            put("followPath", b.followPath)
            put("tintWithColor", b.tintWithColor)
            put("defaultWidthPx", b.defaultWidthPx.toDouble())
            put("createdAtMs", b.createdAtMs)
            put("isPhotoshopBrush", b.isPhotoshopBrush)
            put("useSoftTip", b.useSoftTip)
            put("scatterPct", b.scatterPct.toDouble())
            put("scatterCount", b.scatterCount)
            put("sizeJitterPct", b.sizeJitterPct.toDouble())
            put("angleJitterPct", b.angleJitterPct.toDouble())
            put("flowPct", b.flowPct.toDouble())
            put("defaultAngleDeg", b.defaultAngleDeg.toDouble())
            put("defaultRoundnessPct", b.defaultRoundnessPct.toDouble())
            put("flipX", b.flipX)
            put("flipY", b.flipY)
            put("category", b.category)
          }
        )
      }
      metaFile(context).writeText(arr.toString())
    }
  }

  suspend fun deleteStampFile(path: String) = withContext(Dispatchers.IO) {
    CustomBrushBitmapCache.evict(path)
    CustomBrushVectorizer.deleteSidecar(path)
    runCatching { File(path).delete() }
  }

  fun newStampFile(context: Context, brushId: String): File =
    File(dir(context), "stamp_$brushId.png")
}

/**
 * Extracts an ultra-crisp, zero-halo, vector-quality transparent brush stamp/ribbon from a user image.
 * - Uses temp-file + ImageDecoder (ALLOCATOR_SOFTWARE) for Samsung One UI / HEIC / AVIF / WebP / PNG / JPG.
 * - Uses Gemini Vision AI analysis ([AiBrushGenerator]) for exact bounding box, background classification, and orientation.
 * - Uses PCA principal-axis auto-straightening so diagonal strokes align strictly horizontally for seamless curve bending.
 * - Decontaminates edge RGB aggressively against the background color so ZERO white/gray stroke halo ever appears.
 * - Outputs sharp 1024px ARGB_8888 PNG suitable for up to full 1080×1080 artboard strokes.
 */
object CustomBrushExtractor {
  private const val TAG = "CustomBrushExtractor"
  private const val MAX_DECODE_DIM = 2048
  private const val MAX_STAMP_DIM = 1536

  suspend fun createBrushFromUri(
    context: Context,
    uri: Uri,
    brushNumber: Int,
    onStatusUpdate: (String) -> Unit = {},
  ): Result<CustomBrushCreationOutcome> = withContext(Dispatchers.IO) {
    var tempSourceFile: File? = null
    var sourceBmp: Bitmap? = null
    try {
      onStatusUpdate("Loading image…")
      tempSourceFile = copyUriToTempFile(context, uri)
        ?: return@withContext Result.failure(
          IllegalStateException("Could not read selected image file. Please try another photo.")
        )

      sourceBmp = decodeFileToSoftwareArgb8888(tempSourceFile, MAX_DECODE_DIM)
        ?: return@withContext Result.failure(
          IllegalStateException("Unsupported or corrupted image format. Please choose a PNG, JPG, or WebP image.")
        )

      onStatusUpdate("AI analyzing brush stroke…")
      val aiResult = AiBrushGenerator.analyzeBrushImage(context, sourceBmp)

      val analysis: AiBrushAnalysis?
      val usedAi: Boolean
      val notice: String?

      when (aiResult) {
        is AiBrushAnalysisResult.Success -> {
          analysis = aiResult.analysis
          usedAi = true
          notice = null
        }
        AiBrushAnalysisResult.FirebaseNotConfigured -> {
          analysis = null
          usedAi = false
          notice = "AI Vision needs Firebase setup — created clean cutout locally."
        }
        is AiBrushAnalysisResult.Error -> {
          val lower = aiResult.message.lowercase()
          val isBillingOrAvailability =
            "free tier" in lower ||
              "billing" in lower ||
              "project-unavailable" in lower ||
              "not available" in lower ||
              "quota" in lower ||
              "429" in lower ||
              "403" in lower ||
              "503" in lower ||
              "timed out" in lower ||
              "unable to resolve" in lower ||
              "network" in lower
          if (isBillingOrAvailability) {
            Log.w(TAG, "Cloud AI Vision unavailable (${aiResult.message}); extracting with on-device vector engine.")
            analysis = null
            usedAi = false
            notice =
              if ("billing" in lower || "free tier" in lower) {
                "Vector Engine (Gemini AI needs billing)"
              } else {
                "Vector Engine (AI temporarily unavailable)"
              }
          } else {
            return@withContext Result.failure(IllegalStateException(aiResult.message))
          }
        }
      }

      onStatusUpdate("Vectorizing exact brush…")
      val brush =
        extractExactBrushFromBitmap(
          context = context,
          source = sourceBmp,
          fallbackName = "Brush #$brushNumber",
          aiAnalysis = analysis,
        )

      Result.success(
        CustomBrushCreationOutcome(
          brush = brush,
          usedAiVision = usedAi,
          notice = notice,
        )
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: OutOfMemoryError) {
      Log.e(TAG, "OOM while creating brush from image", e)
      Result.failure(IllegalStateException("Image is too large for device memory. Please try a smaller photo."))
    } catch (e: Exception) {
      Log.e(TAG, "Failed to create brush from image", e)
      val detail = e.localizedMessage?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
      Result.failure(IllegalStateException("Brush extraction failed: $detail"))
    } finally {
      if (sourceBmp != null && !sourceBmp.isRecycled) sourceBmp.recycle()
      tempSourceFile?.delete()
    }
  }

  private fun copyUriToTempFile(context: Context, uri: Uri): File? {
    val cacheDir = File(context.cacheDir, "brush_import").apply { if (!exists()) mkdirs() }
    val outFile = File(cacheDir, "src_${System.nanoTime()}.bin")
    return try {
      val stream = context.contentResolver.openInputStream(uri)
        ?: run {
          Log.e(TAG, "openInputStream returned null for uri=$uri")
          return null
        }
      stream.use { input ->
        FileOutputStream(outFile).use { output ->
          val copied = input.copyTo(output)
          if (copied <= 0L) {
            outFile.delete()
            Log.e(TAG, "Copied 0 bytes from uri=$uri")
            return null
          }
        }
      }
      outFile
    } catch (e: Exception) {
      Log.e(TAG, "Failed copying uri=$uri to temp file", e)
      outFile.delete()
      null
    }
  }

  private fun decodeFileToSoftwareArgb8888(file: File, maxDim: Int): Bitmap? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      val decoded = runCatching {
        val source = ImageDecoder.createSource(file)
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
          decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
          decoder.isMutableRequired = false
          val w = info.size.width.coerceAtLeast(1)
          val h = info.size.height.coerceAtLeast(1)
          val largest = max(w, h)
          if (largest > maxDim) {
            val scale = maxDim.toFloat() / largest.toFloat()
            decoder.setTargetSize(
              (w * scale).roundToInt().coerceAtLeast(1),
              (h * scale).roundToInt().coerceAtLeast(1),
            )
          }
        }
      }.onFailure { err ->
        Log.w(TAG, "ImageDecoder failed, falling back to BitmapFactory", err)
      }.getOrNull()

      if (decoded != null) {
        return ensureSoftwareArgb8888(decoded)
      }
    }

    return try {
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(file.absolutePath, bounds)
      val srcW = bounds.outWidth
      val srcH = bounds.outHeight
      if (srcW <= 0 || srcH <= 0) {
        val raw = BitmapFactory.decodeFile(
          file.absolutePath,
          BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
        ) ?: return null
        val scaled = downscaleBitmap(raw, maxDim)
        if (scaled !== raw && !raw.isRecycled) raw.recycle()
        return ensureSoftwareArgb8888(scaled)
      }

      var inSample = 1
      var curMax = max(srcW, srcH)
      while (curMax / inSample > maxDim * 2) {
        inSample *= 2
      }
      val raw = BitmapFactory.decodeFile(
        file.absolutePath,
        BitmapFactory.Options().apply {
          inSampleSize = inSample
          inPreferredConfig = Bitmap.Config.ARGB_8888
        },
      ) ?: return null

      val oriented = applyExifOrientation(raw, file)
      if (oriented !== raw && !raw.isRecycled) raw.recycle()
      val scaled = downscaleBitmap(oriented, maxDim)
      if (scaled !== oriented && !oriented.isRecycled) oriented.recycle()
      ensureSoftwareArgb8888(scaled)
    } catch (e: Exception) {
      Log.e(TAG, "BitmapFactory fallback failed", e)
      null
    }
  }

  private fun ensureSoftwareArgb8888(bmp: Bitmap): Bitmap {
    if (bmp.config == Bitmap.Config.ARGB_8888) return bmp
    val converted = bmp.copy(Bitmap.Config.ARGB_8888, false)
    if (!bmp.isRecycled) bmp.recycle()
    return converted ?: throw IllegalStateException("Could not convert image to ARGB_8888")
  }

  private fun downscaleBitmap(raw: Bitmap, maxDim: Int): Bitmap {
    val maxSide = max(raw.width, raw.height)
    if (maxSide <= maxDim) return raw
    val ratio = maxDim.toFloat() / maxSide.toFloat()
    val sw = (raw.width * ratio).roundToInt().coerceAtLeast(1)
    val sh = (raw.height * ratio).roundToInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(raw, sw, sh, true)
  }

  private fun applyExifOrientation(bitmap: Bitmap, file: File): Bitmap {
    val orientation = runCatching {
      FileInputStream(file).use { input ->
        ExifInterface(input).getAttributeInt(
          ExifInterface.TAG_ORIENTATION,
          ExifInterface.ORIENTATION_NORMAL,
        )
      }
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    val matrix = Matrix()
    when (orientation) {
      ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
      ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
      ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
      ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
      else -> return bitmap
    }
    return runCatching {
      Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }.getOrDefault(bitmap)
  }

  private suspend fun extractExactBrushFromBitmap(
    context: Context,
    source: Bitmap,
    fallbackName: String,
    aiAnalysis: AiBrushAnalysis?,
  ): CustomImageBrush {
    // 1. Apply AI-guided crop box (if provided) with a 2% margin so bristles aren't clipped
    val regionBmp =
      if (aiAnalysis != null) {
        val rawX1 = (aiAnalysis.cropX1 / 1000f * source.width).toInt()
        val rawY1 = (aiAnalysis.cropY1 / 1000f * source.height).toInt()
        val rawX2 = (aiAnalysis.cropX2 / 1000f * source.width).toInt()
        val rawY2 = (aiAnalysis.cropY2 / 1000f * source.height).toInt()
        val bw = (rawX2 - rawX1).coerceAtLeast(8)
        val bh = (rawY2 - rawY1).coerceAtLeast(8)
        val padX = (bw * 0.02f).roundToInt().coerceAtLeast(2)
        val padY = (bh * 0.02f).roundToInt().coerceAtLeast(2)
        val cx = (rawX1 - padX).coerceIn(0, (source.width - 2).coerceAtLeast(0))
        val cy = (rawY1 - padY).coerceIn(0, (source.height - 2).coerceAtLeast(0))
        val cw = (rawX2 + padX - cx).coerceIn(1, source.width - cx)
        val ch = (rawY2 + padY - cy).coerceIn(1, source.height - cy)
        Bitmap.createBitmap(source, cx, cy, cw, ch)
      } else {
        source
      }

    var isolatedBmp: Bitmap? = null
    var rotatedBmp: Bitmap? = null
    try {
      val w = regionBmp.width
      val h = regionBmp.height
      if (w < 2 || h < 2) {
        throw IllegalStateException("Detected brush region is too small.")
      }

      val pixels = IntArray(w * h)
      regionBmp.getPixels(pixels, 0, w, 0, 0, w, h)

      // Check existing meaningful alpha
      var transparentCount = 0
      val sampleStep = max(1, (w * h) / 2048)
      var sampledTotal = 0
      var sIdx = 0
      while (sIdx < pixels.size) {
        if (AndroidColor.alpha(pixels[sIdx]) < 210) transparentCount++
        sampledTotal++
        sIdx += sampleStep
      }
      val hasRealAlpha = sampledTotal > 0 && transparentCount.toFloat() / sampledTotal.toFloat() > 0.04f

      // 2. Isolate brush pixels BEFORE rotation so PCA orientation sees only the true brush mark
      isolatedBmp =
        when {
          hasRealAlpha || aiAnalysis?.backgroundType == "TRANSPARENT" -> {
            Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
          }
          aiAnalysis?.backgroundType == "COMPLEX" -> {
            tryMlKitCutout(context, regionBmp)
              ?: matteSolidBackgroundCrisp(
                pixels = pixels,
                w = w,
                h = h,
                aiBgHex = aiAnalysis.backgroundHex,
                aiTolerance = aiAnalysis.edgeTolerance,
              )
          }
          else -> {
            val borderStd = estimateBorderVariance(pixels, w, h)
            val cutout =
              if (aiAnalysis == null && borderStd > 42f) {
                tryMlKitCutout(context, regionBmp)
              } else {
                null
              }
            cutout
              ?: matteSolidBackgroundCrisp(
                pixels = pixels,
                w = w,
                h = h,
                aiBgHex = aiAnalysis?.backgroundHex,
                aiTolerance = aiAnalysis?.edgeTolerance,
              )
          }
        }

      // 3. Measure PCA principal axis angle so diagonal/vertical strokes (like 45° paint slashes)
      //    are automatically aligned strictly horizontal left-to-right for seamless curve warping!
      val pcaInfo = computePrincipalAxis(isolatedBmp)
      val angleToStraightenDeg: Float =
        when {
          pcaInfo != null && pcaInfo.elongation >= 1.45f -> -pcaInfo.angleDeg
          aiAnalysis != null && abs(aiAnalysis.rotationDeg) >= 5f && aiAnalysis.renderMode == "STRETCH" ->
            aiAnalysis.rotationDeg
          else -> 0f
        }

      rotatedBmp =
        if (abs(angleToStraightenDeg) >= 4f && (aiAnalysis?.renderMode != "STAMP" || (pcaInfo?.elongation ?: 0f) >= 1.7f)) {
          val m = Matrix().apply { postRotate(angleToStraightenDeg) }
          val r = Bitmap.createBitmap(isolatedBmp, 0, 0, isolatedBmp.width, isolatedBmp.height, m, true)
          ensureSoftwareArgb8888(r)
        } else {
          isolatedBmp
        }

      // 4. Trim strictly around isolated opaque pixels (no blank top/bottom/side margins!)
      val trimmed = trimTransparentBounds(rotatedBmp)
      if (trimmed !== rotatedBmp && rotatedBmp !== isolatedBmp && !rotatedBmp.isRecycled) rotatedBmp.recycle()

      // 5. Final crisp edge cleanup pass so rotated bilinear interpolation never introduces fringe
      val crisp = tightenAlphaCrisp(trimmed)
      if (crisp !== trimmed && trimmed !== isolatedBmp && !trimmed.isRecycled) trimmed.recycle()

      // 6. Scale max dimension to MAX_STAMP_DIM (1536px) for razor-sharp quality even at full artboard width
      val orientedStamp = downscaleBitmap(crisp, MAX_STAMP_DIM)
      if (orientedStamp !== crisp && !crisp.isRecycled) crisp.recycle()

      // 7. Dominant color & brush mode
      val domHex = aiAnalysis?.dominantColorHex ?: computeDominantColorHex(orientedStamp)
      val finalAspect = orientedStamp.width.toFloat() / orientedStamp.height.toFloat().coerceAtLeast(1f)
      val isElongated = finalAspect >= 1.45f || (pcaInfo?.elongation ?: 0f) >= 1.55f
      val renderMode =
        when {
          isElongated -> CustomBrushRenderMode.STRETCH
          aiAnalysis?.renderMode == "STAMP" -> CustomBrushRenderMode.STAMP
          else -> CustomBrushRenderMode.STRETCH
        }

      val spacingPct = aiAnalysis?.spacingPct ?: if (renderMode == CustomBrushRenderMode.STRETCH) 10f else 14f
      val followPath = aiAnalysis?.followPath ?: true
      // Default to a generous, usable brush size right away (140 pt on 1080px artboard)
      val defaultWidth =
        if (renderMode == CustomBrushRenderMode.STRETCH) {
          (aiAnalysis?.defaultWidthPx?.coerceAtLeast(110f) ?: 140f)
        } else {
          (aiAnalysis?.defaultWidthPx?.coerceAtLeast(96f) ?: 120f)
        }
      val brushName = aiAnalysis?.brushName ?: fallbackName

      val id = newId()
      val stampFile = CustomBrushStore.newStampFile(context, id)
      FileOutputStream(stampFile).use { out ->
        orientedStamp.compress(Bitmap.CompressFormat.PNG, 100, out)
      }

      // Trace and persist true Adobe Illustrator–style vector compound path contours
      CustomBrushVectorizer.traceAndSave(stampFile.absolutePath, orientedStamp)

      val isPureInkBlack =
        (aiAnalysis?.isMonochrome == true && isDarkColorHex(domHex)) ||
          isMonochromeDarkInk(orientedStamp)
      val finalColorHex = if (isPureInkBlack) "#000000" else domHex

      val result =
        CustomImageBrush(
          id = id,
          name = brushName,
          stampFilePath = stampFile.absolutePath,
          widthPx = orientedStamp.width,
          heightPx = orientedStamp.height,
          dominantColorHex = finalColorHex,
          renderMode = renderMode,
          spacingPct = spacingPct,
          followPath = followPath,
          // Pure black ink brushes default to crisp vector BLACK fill; colored/gradient brushes keep original IMAGE colors clipped to vector silhouette
          tintWithColor = isPureInkBlack,
          defaultWidthPx = defaultWidth,
          category = CustomBrushStore.DEFAULT_IMAGE_CATEGORY,
        )
      if (!orientedStamp.isRecycled) orientedStamp.recycle()
      return result
    } finally {
      if (rotatedBmp != null && rotatedBmp !== isolatedBmp && !rotatedBmp.isRecycled) rotatedBmp.recycle()
      if (isolatedBmp != null && !isolatedBmp.isRecycled) isolatedBmp.recycle()
      if (regionBmp !== source && !regionBmp.isRecycled) regionBmp.recycle()
    }
  }

  private fun estimateBorderVariance(pixels: IntArray, w: Int, h: Int): Float {
    val rs = ArrayList<Int>(w + h)
    val gs = ArrayList<Int>(w + h)
    val bs = ArrayList<Int>(w + h)
    val stepX = max(1, w / 32)
    val stepY = max(1, h / 32)
    var x = 0
    while (x < w) {
      val top = pixels[x]
      val bot = pixels[(h - 1) * w + x]
      rs.add(AndroidColor.red(top)); gs.add(AndroidColor.green(top)); bs.add(AndroidColor.blue(top))
      rs.add(AndroidColor.red(bot)); gs.add(AndroidColor.green(bot)); bs.add(AndroidColor.blue(bot))
      x += stepX
    }
    var y = 0
    while (y < h) {
      val left = pixels[y * w]
      val right = pixels[y * w + (w - 1)]
      rs.add(AndroidColor.red(left)); gs.add(AndroidColor.green(left)); bs.add(AndroidColor.blue(left))
      rs.add(AndroidColor.red(right)); gs.add(AndroidColor.green(right)); bs.add(AndroidColor.blue(right))
      y += stepY
    }
    if (rs.isEmpty()) return 0f
    rs.sort(); gs.sort(); bs.sort()
    val mid = rs.size / 2
    val bgR = rs[mid].toFloat()
    val bgG = gs[mid].toFloat()
    val bgB = bs[mid].toFloat()
    var sum = 0f
    for (k in rs.indices) {
      val dr = rs[k] - bgR
      val dg = gs[k] - bgG
      val db = bs[k] - bgB
      sum += sqrt(dr * dr + dg * dg + db * db)
    }
    return sum / rs.size
  }

  private fun isDarkColorHex(hex: String): Boolean =
    runCatching {
      val c = AndroidColor.parseColor(hex)
      val lum = 0.299f * AndroidColor.red(c) + 0.587f * AndroidColor.green(c) + 0.114f * AndroidColor.blue(c)
      lum < 58f
    }.getOrDefault(false)

  private fun isMonochromeDarkInk(bmp: Bitmap): Boolean {
    val w = bmp.width
    val h = bmp.height
    val step = max(1, max(w, h) / 64)
    var count = 0
    var darkNeutral = 0
    var y = 0
    while (y < h) {
      var x = 0
      while (x < w) {
        val c = bmp.getPixel(x, y)
        if (AndroidColor.alpha(c) > 120) {
          val r = AndroidColor.red(c)
          val g = AndroidColor.green(c)
          val b = AndroidColor.blue(c)
          val maxC = max(r, max(g, b))
          val minC = min(r, min(g, b))
          val lum = 0.299f * r + 0.587f * g + 0.114f * b
          if (lum < 68f && (maxC - minC) < 28) darkNeutral++
          count++
        }
        x += step
      }
      y += step
    }
    return count > 10 && (darkNeutral.toFloat() / count.toFloat()) > 0.78f
  }

  private data class PcaAxis(val angleDeg: Float, val elongation: Float)

  private fun computePrincipalAxis(bmp: Bitmap): PcaAxis? {
    val w = bmp.width
    val h = bmp.height
    val step = max(1, max(w, h) / 140)
    var sw = 0.0
    var mx = 0.0
    var my = 0.0
    var y = 0
    while (y < h) {
      var x = 0
      while (x < w) {
        val a = AndroidColor.alpha(bmp.getPixel(x, y))
        if (a > 30) {
          val wt = a / 255.0
          sw += wt
          mx += x * wt
          my += y * wt
        }
        x += step
      }
      y += step
    }
    if (sw < 10.0) return null
    val cx = mx / sw
    val cy = my / sw

    var cxx = 0.0
    var cyy = 0.0
    var cxy = 0.0
    y = 0
    while (y < h) {
      var x = 0
      while (x < w) {
        val a = AndroidColor.alpha(bmp.getPixel(x, y))
        if (a > 30) {
          val wt = a / 255.0
          val dx = x - cx
          val dy = y - cy
          cxx += wt * dx * dx
          cyy += wt * dy * dy
          cxy += wt * dx * dy
        }
        x += step
      }
      y += step
    }
    val diff = cxx - cyy
    val disc = sqrt(diff * diff + 4.0 * cxy * cxy)
    val l1 = 0.5 * (cxx + cyy + disc)
    val l2 = (0.5 * (cxx + cyy - disc)).coerceAtLeast(1e-6)
    val elongation = sqrt(l1 / l2).toFloat()
    val thetaRad = 0.5 * atan2(2.0 * cxy, diff)
    val angleDeg = (thetaRad * 180.0 / PI).toFloat()
    return PcaAxis(angleDeg = angleDeg, elongation = elongation)
  }

  private suspend fun tryMlKitCutout(context: Context, bmp: Bitmap): Bitmap? {
    val tmpDir = File(context.cacheDir, "brush_import").apply { if (!exists()) mkdirs() }
    val tmpFile = File(tmpDir, "crop_${System.nanoTime()}.png")
    var cutoutPath: String? = null
    return try {
      FileOutputStream(tmpFile).use { out ->
        bmp.compress(Bitmap.CompressFormat.PNG, 95, out)
      }
      val res = BackgroundRemovalEngine.removeBackground(context, tmpFile.absolutePath).getOrNull()
        ?: return null
      cutoutPath = res.cutoutFilePath
      val decoded = BitmapFactory.decodeFile(
        cutoutPath,
        BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
      ) ?: return null
      ensureSoftwareArgb8888(decoded)
    } catch (e: Exception) {
      Log.w(TAG, "ML Kit background cutout failed for complex brush image", e)
      null
    } finally {
      tmpFile.delete()
      cutoutPath?.let { runCatching { File(it).delete() } }
    }
  }

  /**
   * High-precision background removal + aggressive edge color decontamination so NO white/pale
   * stroke halo appears around orange, colorful, or black ink brushes.
   */
  private fun matteSolidBackgroundCrisp(
    pixels: IntArray,
    w: Int,
    h: Int,
    aiBgHex: String?,
    aiTolerance: Float?,
  ): Bitmap {
    // 1. Sample perimeter median background color
    val rs = ArrayList<Int>(w * 2 + h * 2)
    val gs = ArrayList<Int>(w * 2 + h * 2)
    val bs = ArrayList<Int>(w * 2 + h * 2)
    val stepX = max(1, w / 48)
    val stepY = max(1, h / 48)
    var x = 0
    while (x < w) {
      val top = pixels[x]
      val bot = pixels[(h - 1) * w + x]
      rs.add(AndroidColor.red(top)); gs.add(AndroidColor.green(top)); bs.add(AndroidColor.blue(top))
      rs.add(AndroidColor.red(bot)); gs.add(AndroidColor.green(bot)); bs.add(AndroidColor.blue(bot))
      x += stepX
    }
    var y = 0
    while (y < h) {
      val left = pixels[y * w]
      val right = pixels[y * w + (w - 1)]
      rs.add(AndroidColor.red(left)); gs.add(AndroidColor.green(left)); bs.add(AndroidColor.blue(left))
      rs.add(AndroidColor.red(right)); gs.add(AndroidColor.green(right)); bs.add(AndroidColor.blue(right))
      y += stepY
    }

    var bgR = 255f
    var bgG = 255f
    var bgB = 255f
    var bgStd = 0f
    if (rs.isNotEmpty()) {
      rs.sort(); gs.sort(); bs.sort()
      val mid = rs.size / 2
      bgR = rs[mid].toFloat()
      bgG = gs[mid].toFloat()
      bgB = bs[mid].toFloat()
      var distSum = 0f
      for (k in rs.indices) {
        val dr = rs[k] - bgR
        val dg = gs[k] - bgG
        val db = bs[k] - bgB
        distSum += sqrt(dr * dr + dg * dg + db * db)
      }
      bgStd = distSum / rs.size
    }

    if (bgStd > 38f && !aiBgHex.isNullOrBlank()) {
      runCatching {
        val c = AndroidColor.parseColor(aiBgHex)
        bgR = AndroidColor.red(c).toFloat()
        bgG = AndroidColor.green(c).toFloat()
        bgB = AndroidColor.blue(c).toFloat()
      }
    }

    val bgLum = 0.299f * bgR + 0.587f * bgG + 0.114f * bgB
    val isLightBg = bgLum > 190f
    // Slightly higher dust floor on white/near-white JPEGs removes faint white fringe completely
    val defaultLow = (if (isLightBg) 24f else 18f) + bgStd * 0.9f
    val lowThresh = (max(aiTolerance ?: defaultLow, if (isLightBg) 22f else 14f)).coerceIn(14f, 70f)
    val highThresh = (lowThresh + 44f).coerceAtMost(148f)

    // 2. Estimate strong core foreground color (used to pull fringe pixels cleanly away from white)
    var coreR = 0.0
    var coreG = 0.0
    var coreB = 0.0
    var coreCnt = 0
    val sampleStep = max(1, pixels.size / 4096)
    var si = 0
    while (si < pixels.size) {
      val c = pixels[si]
      val r = AndroidColor.red(c)
      val g = AndroidColor.green(c)
      val b = AndroidColor.blue(c)
      val dist = sqrt((r - bgR) * (r - bgR) + (g - bgG) * (g - bgG) + (b - bgB) * (b - bgB))
      if (dist > highThresh) {
        coreR += r; coreG += g; coreB += b; coreCnt++
      }
      si += sampleStep
    }
    val hasCore = coreCnt > 0
    val fgCoreR = if (hasCore) (coreR / coreCnt).toFloat() else 0f
    val fgCoreG = if (hasCore) (coreG / coreCnt).toFloat() else 0f
    val fgCoreB = if (hasCore) (coreB / coreCnt).toFloat() else 0f

    // 3. Soft alpha matte + aggressive fringe decontamination (kills white strokes/halos completely!)
    val outPixels = IntArray(pixels.size)
    var fgCount = 0
    for (i in pixels.indices) {
      val c = pixels[i]
      val origA = AndroidColor.alpha(c)
      val r = AndroidColor.red(c)
      val g = AndroidColor.green(c)
      val b = AndroidColor.blue(c)
      val dr = r - bgR
      val dg = g - bgG
      val db = b - bgB
      val dist = sqrt(dr * dr + dg * dg + db * db)
      val rawAlphaF =
        when {
          dist <= lowThresh -> 0f
          dist >= highThresh -> 1f
          else -> {
            val t = (dist - lowThresh) / (highThresh - lowThresh)
            // Crisp smoothstep ramp for clean vector-sharp bristles
            t * t * (3f - 2f * t)
          }
        }
      val newA = (origA * rawAlphaF).roundToInt().coerceIn(0, 255)
      var outR = r
      var outG = g
      var outB = b
      if (newA in 1..248) {
        val aF = rawAlphaF.coerceAtLeast(0.25f)
        // Un-premultiply background color bleed
        var unR = ((r - bgR * (1f - aF)) / aF).coerceIn(0f, 255f)
        var unG = ((g - bgG * (1f - aF)) / aF).coerceIn(0f, 255f)
        var unB = ((b - bgB * (1f - aF)) / aF).coerceIn(0f, 255f)
        // For soft outer edges, pull pale halo RGB straight toward core foreground color
        if (hasCore && isLightBg && rawAlphaF < 0.72f) {
          val pull = ((0.72f - rawAlphaF) / 0.72f).coerceIn(0f, 1f) * 0.85f
          unR = unR * (1f - pull) + fgCoreR * pull
          unG = unG * (1f - pull) + fgCoreG * pull
          unB = unB * (1f - pull) + fgCoreB * pull
        }
        outR = unR.roundToInt().coerceIn(0, 255)
        outG = unG.roundToInt().coerceIn(0, 255)
        outB = unB.roundToInt().coerceIn(0, 255)
      }
      if (newA > 16) fgCount++
      outPixels[i] = AndroidColor.argb(newA, outR, outG, outB)
    }

    val minKeep = (pixels.size * 0.008f).toInt().coerceAtLeast(6)
    val finalPixels = if (fgCount < minKeep) pixels else outPixels
    return Bitmap.createBitmap(finalPixels, w, h, Bitmap.Config.ARGB_8888)
  }

  /**
   * Eliminates ultra-faint residual alpha noise produced by bilinear rotation so edges stay
   * crisp and vector-clean with zero haze/stroke halo.
   */
  private fun tightenAlphaCrisp(bmp: Bitmap): Bitmap {
    val w = bmp.width
    val h = bmp.height
    val pixels = IntArray(w * h)
    bmp.getPixels(pixels, 0, w, 0, 0, w, h)
    for (i in pixels.indices) {
      val c = pixels[i]
      val a = AndroidColor.alpha(c)
      if (a in 1..19) {
        pixels[i] = 0
      } else if (a in 20..220) {
        val boosted = (a * 1.18f).roundToInt().coerceIn(0, 255)
        pixels[i] = (boosted shl 24) or (c and 0x00FFFFFF)
      }
    }
    return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
  }

  private fun trimTransparentBounds(bmp: Bitmap): Bitmap {
    val w = bmp.width
    val h = bmp.height
    val pixels = IntArray(w * h)
    bmp.getPixels(pixels, 0, w, 0, 0, w, h)
    var minX = w
    var minY = h
    var maxX = -1
    var maxY = -1
    for (y in 0 until h) {
      val row = y * w
      for (x in 0 until w) {
        if (AndroidColor.alpha(pixels[row + x]) > 22) {
          if (x < minX) minX = x
          if (y < minY) minY = y
          if (x > maxX) maxX = x
          if (y > maxY) maxY = y
        }
      }
    }
    if (maxX < minX || maxY < minY) return bmp
    val padX = ((maxX - minX + 1) * 0.01f).roundToInt().coerceAtLeast(1)
    val padY = ((maxY - minY + 1) * 0.01f).roundToInt().coerceAtLeast(1)
    val cx = (minX - padX).coerceAtLeast(0)
    val cy = (minY - padY).coerceAtLeast(0)
    val cw = (maxX + padX - cx + 1).coerceAtMost(w - cx).coerceAtLeast(1)
    val ch = (maxY + padY - cy + 1).coerceAtMost(h - cy).coerceAtLeast(1)
    if (cx == 0 && cy == 0 && cw == w && ch == h) return bmp
    return Bitmap.createBitmap(bmp, cx, cy, cw, ch)
  }

  private fun computeDominantColorHex(bmp: Bitmap): String {
    val w = bmp.width
    val h = bmp.height
    val pixels = IntArray(w * h)
    bmp.getPixels(pixels, 0, w, 0, 0, w, h)
    val step = max(1, pixels.size / 4096)
    var sr = 0.0
    var sg = 0.0
    var sb = 0.0
    var sw = 0.0
    var i = 0
    while (i < pixels.size) {
      val c = pixels[i]
      val a = AndroidColor.alpha(c)
      if (a > 24) {
        val wt = a / 255.0
        sr += AndroidColor.red(c) * wt
        sg += AndroidColor.green(c) * wt
        sb += AndroidColor.blue(c) * wt
        sw += wt
      }
      i += step
    }
    if (sw <= 0.0) return "#0F172A"
    val r = (sr / sw).roundToInt().coerceIn(0, 255)
    val g = (sg / sw).roundToInt().coerceIn(0, 255)
    val b = (sb / sw).roundToInt().coerceIn(0, 255)
    return String.format(java.util.Locale.US, "#%02X%02X%02X", r, g, b)
  }
}
