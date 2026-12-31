package com.example.model

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.util.zip.ZipInputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * In-memory preview of a single brush tip extracted from a Photoshop `.abr` file before the user
 * confirms adding it to their library.
 */
@Immutable
data class AbrBrushEntry(
  val tempId: String,
  val name: String,
  val widthPx: Int,
  val heightPx: Int,
  val previewBitmap: Bitmap,
  val defaultDiameterPx: Float = 160f,
  val spacingPct: Float = 18f,
  val angleDeg: Float = 0f,
  val roundnessPct: Float = 100f,
  val scatterPct: Float = 0f,
  val scatterCount: Int = 1,
  val sizeJitterPct: Float = 0f,
  val angleJitterPct: Float = 0f,
  val flowPct: Float = 100f,
  val flipX: Boolean = false,
  val flipY: Boolean = false,
  val isRoundComputed: Boolean = false,
)

data class AbrPackParseResult(
  val packName: String,
  val abrVersion: Int,
  val brushes: List<AbrBrushEntry>,
)

/**
 * Pure-Kotlin binary parser for Adobe Photoshop Brush (`.abr`) files.
 *
 * Supports:
 * - Legacy `.abr` v1 & v2 (computed + sampled tips, raw & PackBits RLE, 8/16-bit)
 * - Modern `.abr` v6.1, v6.2, v7, v9, v10 (`8BIM samp` + `8BIM desc` Action Descriptor metadata)
 *
 * Preserves soft 8-bit grayscale alpha tips (smoke, clouds, watercolor, grunge, splatter,
 * hair, sparkles, foliage) plus authentic Photoshop dynamics (Spacing, Angle, Roundness,
 * Scatter, Count, Size/Angle Jitter, Flow, Flip X/Y).
 */
object AbrBrushParser {
  private const val TAG = "AbrBrushParser"
  private const val MAX_SINGLE_TIP_DIM = 1280
  private const val MAX_TIP_DIM_SMALL_PACK = 1024
  private const val MAX_TIP_DIM_MEDIUM_PACK = 768
  private const val MAX_TIP_DIM_LARGE_PACK = 640
  private const val MAX_BRUSHES_PER_PACK = 80
  private const val MAX_FILE_BYTES = 120 * 1024 * 1024 // 120 MB safety guard
  private const val MAX_SAMPLE_DIM = 10_000

  private fun adaptiveMaxTipDim(brushCountSoFar: Int): Int =
    when {
      brushCountSoFar <= 12 -> MAX_TIP_DIM_SMALL_PACK
      brushCountSoFar <= 30 -> MAX_TIP_DIM_MEDIUM_PACK
      else -> MAX_TIP_DIM_LARGE_PACK
    }

  private data class PsDescriptorMeta(
    val sampleKey: String? = null,
    val name: String? = null,
    val diameterPx: Float? = null,
    val spacingPct: Float? = null,
    val angleDeg: Float? = null,
    val roundnessPct: Float? = null,
    val scatterPct: Float? = null,
    val scatterCount: Int? = null,
    val sizeJitterPct: Float? = null,
    val angleJitterPct: Float? = null,
    val flowPct: Float? = null,
    val flipX: Boolean = false,
    val flipY: Boolean = false,
  )

  private data class RawSampleTip(
    val sampleKey: String,
    val name: String?,
    val spacingPct: Float?,
    val bitmap: Bitmap,
    val originalWidth: Int,
    val originalHeight: Int,
  )

  suspend fun parseFromUri(
    context: Context,
    uri: Uri,
    displayName: String? = null,
  ): Result<AbrPackParseResult> = withContext(Dispatchers.IO) {
    try {
      val stream = context.contentResolver.openInputStream(uri)
        ?: return@withContext Result.failure(IllegalStateException("Could not open the selected .abr file."))

      val bytes = stream.use { input ->
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(16 * 1024)
        var total = 0
        while (true) {
          val n = input.read(chunk)
          if (n <= 0) break
          total += n
          if (total > MAX_FILE_BYTES) {
            return@withContext Result.failure(
              IllegalStateException("ABR file is too large (max 120 MB).")
            )
          }
          buf.write(chunk, 0, n)
        }
        buf.toByteArray()
      }

      if (bytes.size < 8) {
        return@withContext Result.failure(
          IllegalStateException("This file is empty or not a valid Photoshop .abr brush.")
        )
      }

      val cleanPackName =
        (displayName ?: "Photoshop Pack")
          .substringAfterLast('/')
          .substringBeforeLast('.')
          .trim()
          .ifBlank { "Photoshop Pack" }

      parseBytes(bytes, cleanPackName)
    } catch (e: OutOfMemoryError) {
      Log.e(TAG, "OOM while parsing ABR file", e)
      Result.failure(IllegalStateException("This .abr pack is too large for device memory. Try a smaller pack."))
    } catch (e: Exception) {
      Log.e(TAG, "Failed parsing ABR file", e)
      val msg = e.localizedMessage?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
      Result.failure(IllegalStateException("Could not read .abr brush: $msg"))
    }
  }

  /**
   * Parses raw bytes from a Photoshop `.abr` file, a `.zip` brush pack containing `.abr` files,
   * a wrapped/offset `.abr` file (such as files with an embedded preview header before `8BIM`),
   * or a standalone raster brush image (JPEG/PNG/WebP/GIF/BMP) misnamed or picked as `.abr`.
   */
  internal fun parseBytes(
    bytes: ByteArray,
    packName: String,
    allowZip: Boolean = true,
  ): Result<AbrPackParseResult> {
    if (bytes.size < 8) {
      return Result.failure(
        IllegalStateException("This file is empty or not a valid Photoshop .abr brush.")
      )
    }

    val cleanPackName = packName.trim().ifBlank { "Photoshop Pack" }
    val reader = BigEndianReader(bytes)
    val majorVersion = reader.readU16()

    // 1. Standard Photoshop .abr header (v1, v2, v6, v7, v8, v9, v10)
    if (majorVersion in SUPPORTED_ABR_VERSIONS) {
      val parsed =
        if (majorVersion <= 2) {
          parseLegacyV1V2(reader, majorVersion, cleanPackName)
        } else {
          parseModernV6Plus(reader, majorVersion, cleanPackName)
        }
      if (parsed.brushes.isNotEmpty()) {
        return Result.success(parsed)
      }
      // Some non-standard files happen to start with a valid u16 version but store 8BIM deeper in
      val embeddedOffset = findAbr8BimOffset(bytes)
      if (embeddedOffset >= 0) {
        val fallback = parseFrom8BimOffset(bytes, embeddedOffset, cleanPackName)
        if (fallback.brushes.isNotEmpty()) return Result.success(fallback)
      }
      return Result.failure(
        IllegalStateException("No usable brush tips found inside this .abr file.")
      )
    }

    // 2. ZIP brush pack downloaded from the web containing .abr files inside
    if (allowZip && isZipArchive(bytes)) {
      val zipResult = parseAbrFromZip(bytes, cleanPackName)
      if (zipResult != null && zipResult.brushes.isNotEmpty()) {
        return Result.success(zipResult)
      }
    }

    // 3. Wrapped/prefixed .abr file (e.g. MacBinary or embedded JPEG/thumbnail header before 8BIMsamp)
    val embedded8Bim = findAbr8BimOffset(bytes)
    if (embedded8Bim >= 0) {
      val parsed = parseFrom8BimOffset(bytes, embedded8Bim, cleanPackName)
      if (parsed.brushes.isNotEmpty()) {
        return Result.success(parsed)
      }
    }

    // 4. Standalone image file (e.g. JPEG 0xFFD8 / 65496, PNG, WebP, GIF, BMP)
    if (isRasterImageHeader(bytes)) {
      val imgEntry = decodeImageAsBrushEntry(bytes, cleanPackName)
      if (imgEntry != null) {
        return Result.success(
          AbrPackParseResult(
            packName = cleanPackName,
            abrVersion = 0,
            brushes = listOf(imgEntry),
          )
        )
      }
    }

    // 5. Helpful human-readable error explaining what the file actually is
    val hexHeader = "0x${majorVersion.toString(16).uppercase().padStart(4, '0')}"
    val detectedFormat =
      when {
        isRarArchive(bytes) -> "RAR archive — please extract the .abr file first."
        isSevenZipArchive(bytes) -> "7z archive — please extract the .abr file first."
        isZipArchive(bytes) -> "ZIP archive without usable .abr brush files inside."
        isRasterImageHeader(bytes) -> "image file ($hexHeader) that could not be decoded as a brush."
        else -> "unsupported format ($hexHeader / version $majorVersion)."
      }
    return Result.failure(
      IllegalStateException("Could not import this file: $detectedFormat Please choose a Photoshop .abr, .zip brush pack, or PNG/JPG brush image.")
    )
  }

  private val SUPPORTED_ABR_VERSIONS = setOf(1, 2, 6, 7, 8, 9, 10)

  private fun isZipArchive(bytes: ByteArray): Boolean =
    bytes.size >= 4 &&
      bytes[0] == 0x50.toByte() &&
      bytes[1] == 0x4B.toByte() &&
      (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte() || bytes[2] == 0x07.toByte())

  private fun isRarArchive(bytes: ByteArray): Boolean =
    bytes.size >= 4 &&
      bytes[0] == 0x52.toByte() &&
      bytes[1] == 0x61.toByte() &&
      bytes[2] == 0x72.toByte() &&
      bytes[3] == 0x21.toByte()

  private fun isSevenZipArchive(bytes: ByteArray): Boolean =
    bytes.size >= 6 &&
      bytes[0] == 0x37.toByte() &&
      bytes[1] == 0x7A.toByte() &&
      bytes[2] == 0xBC.toByte() &&
      bytes[3] == 0xAF.toByte()

  private fun isRasterImageHeader(bytes: ByteArray): Boolean {
    if (bytes.size < 4) return false
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    val b2 = bytes[2].toInt() and 0xFF
    val b3 = bytes[3].toInt() and 0xFF
    val isJpeg = b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF
    val isPng = b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47
    val isGif = b0 == 'G'.code && b1 == 'I'.code && b2 == 'F'.code && b3 == '8'.code
    val isBmp = b0 == 'B'.code && b1 == 'M'.code
    val isWebp =
      bytes.size >= 12 &&
        b0 == 'R'.code && b1 == 'I'.code && b2 == 'F'.code && b3 == 'F'.code &&
        bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
    return isJpeg || isPng || isGif || isBmp || isWebp
  }

  private fun findAbr8BimOffset(bytes: ByteArray): Int {
    var pos = 0
    while (pos + 8 <= bytes.size) {
      val idx = findNext8Bim(bytes, pos, bytes.size)
      if (idx < 0 || idx + 8 > bytes.size) return -1
      val key = String(bytes, idx + 4, 4, Charsets.ISO_8859_1)
      if (key == "samp" || key == "desc" || key == "patt") {
        return idx
      }
      pos = idx + 4
    }
    return -1
  }

  private fun parseFrom8BimOffset(
    bytes: ByteArray,
    bimOffset: Int,
    packName: String,
  ): AbrPackParseResult {
    var majorVersion = 6
    var subVersion = 2
    if (bimOffset >= 4) {
      val r = BigEndianReader(bytes, bimOffset - 4)
      val candMajor = r.readU16()
      val candSub = r.readU16()
      if (candMajor in setOf(6, 7, 8, 9, 10) && candSub in 0..4) {
        majorVersion = candMajor
        subVersion = candSub
      }
    }
    val primary =
      parseModernV6Plus(
        reader = BigEndianReader(bytes, bimOffset),
        majorVersion = majorVersion,
        packName = packName,
        subVersionOverride = subVersion,
      )
    if (primary.brushes.isNotEmpty()) return primary
    val altSub = if (subVersion == 2) 1 else 2
    return parseModernV6Plus(
      reader = BigEndianReader(bytes, bimOffset),
      majorVersion = majorVersion,
      packName = packName,
      subVersionOverride = altSub,
    )
  }

  private fun parseAbrFromZip(bytes: ByteArray, packName: String): AbrPackParseResult? {
    val combined = ArrayList<AbrBrushEntry>()
    var totalUncompressed = 0L
    var resolvedVersion = 6
    var resolvedPackName = packName
    var entryCount = 0

    runCatching {
      ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
        while (combined.size < MAX_BRUSHES_PER_PACK && entryCount < 64) {
          val entry = zis.nextEntry ?: break
          entryCount++
          val name = entry.name
          if (entry.isDirectory || name.startsWith("__MACOSX/", ignoreCase = true) || name.substringAfterLast('/').startsWith(".")) {
            zis.closeEntry()
            continue
          }
          if (!name.endsWith(".abr", ignoreCase = true)) {
            zis.closeEntry()
            continue
          }
          val out = ByteArrayOutputStream()
          val chunk = ByteArray(16 * 1024)
          var tooLarge = false
          while (true) {
            val n = zis.read(chunk)
            if (n <= 0) break
            totalUncompressed += n
            if (totalUncompressed > MAX_FILE_BYTES) {
              tooLarge = true
              break
            }
            out.write(chunk, 0, n)
          }
          zis.closeEntry()
          if (tooLarge) break

          val innerBytes = out.toByteArray()
          val innerName = name.substringAfterLast('/').substringBeforeLast('.').trim().ifBlank { packName }
          val innerRes = parseBytes(innerBytes, innerName, allowZip = false)
          val innerPack = innerRes.getOrNull()
          if (innerPack != null && innerPack.brushes.isNotEmpty()) {
            resolvedVersion = innerPack.abrVersion
            if (combined.isEmpty()) resolvedPackName = innerPack.packName
            val remainingSlots = MAX_BRUSHES_PER_PACK - combined.size
            combined.addAll(innerPack.brushes.take(remainingSlots))
          }
        }
      }
    }.onFailure {
      Log.w(TAG, "Failed extracting .abr from ZIP archive", it)
    }

    return if (combined.isNotEmpty()) {
      AbrPackParseResult(resolvedPackName, resolvedVersion, combined)
    } else {
      null
    }
  }

  /**
   * Converts a raster image (JPEG/PNG/WebP/GIF/BMP) into a crisp ARGB_8888 grayscale-alpha
   * Photoshop-style brush tip (`#000000` RGB + smooth alpha channel).
   */
  private fun decodeImageAsBrushEntry(
    bytes: ByteArray,
    packName: String,
  ): AbrBrushEntry? {
    val bounds =
      BitmapFactory.Options().apply {
        inJustDecodeBounds = true
      }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sampleSize = 1
    while (max(bounds.outWidth / sampleSize, bounds.outHeight / sampleSize) > MAX_SINGLE_TIP_DIM * 2) {
      sampleSize *= 2
    }
    val decodeOpts =
      BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }
    val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
    val srcW = raw.width
    val srcH = raw.height
    val srcPixels = IntArray(srcW * srcH)
    raw.getPixels(srcPixels, 0, srcW, 0, 0, srcW, srcH)
    raw.recycle()

    // Check if the image already carries meaningful transparency
    var transparentCount = 0
    val sampleStep = max(1, (srcW * srcH) / 4096)
    var sampled = 0
    var i = 0
    while (i < srcPixels.size) {
      if (((srcPixels[i] ushr 24) and 0xFF) < 235) transparentCount++
      sampled++
      i += sampleStep
    }
    val hasAlpha = transparentCount > sampled / 20

    // Estimate background luminance from border pixels when image is opaque (e.g. JPEG)
    var bgLumSum = 0.0
    var bgCount = 0
    for (x in 0 until srcW step max(1, srcW / 32)) {
      bgLumSum += pixelLuma(srcPixels[x])
      bgLumSum += pixelLuma(srcPixels[(srcH - 1) * srcW + x])
      bgCount += 2
    }
    for (y in 0 until srcH step max(1, srcH / 32)) {
      bgLumSum += pixelLuma(srcPixels[y * srcW])
      bgLumSum += pixelLuma(srcPixels[y * srcW + (srcW - 1)])
      bgCount += 2
    }
    val bgLum = if (bgCount > 0) (bgLumSum / bgCount).toFloat() else 255f
    val invertForDarkBg = !hasAlpha && bgLum < 128f

    val alphaMask = ByteArray(srcW * srcH)
    var minX = srcW
    var minY = srcH
    var maxX = -1
    var maxY = -1
    var maxAlpha = 0

    for (y in 0 until srcH) {
      val rowOff = y * srcW
      for (x in 0 until srcW) {
        val c = srcPixels[rowOff + x]
        val a =
          if (hasAlpha) {
            (c ushr 24) and 0xFF
          } else {
            val lum = pixelLuma(c)
            val rawInk =
              if (invertForDarkBg) {
                ((lum - bgLum).coerceAtLeast(0f) / (255f - bgLum).coerceAtLeast(16f)) * 255f
              } else {
                ((bgLum - lum).coerceAtLeast(0f) / bgLum.coerceAtLeast(16f)) * 255f
              }
            if (rawInk < 14f) 0 else rawInk.roundToInt().coerceIn(0, 255)
          }
        alphaMask[rowOff + x] = a.toByte()
        if (a > maxAlpha) maxAlpha = a
        if (a > 8) {
          if (x < minX) minX = x
          if (y < minY) minY = y
          if (x > maxX) maxX = x
          if (y > maxY) maxY = y
        }
      }
    }

    if (maxAlpha < 12 || maxX < minX || maxY < minY) return null

    val pad = max(1, (max(maxX - minX, maxY - minY) * 0.02f).roundToInt())
    val cx = (minX - pad).coerceAtLeast(0)
    val cy = (minY - pad).coerceAtLeast(0)
    val cw = (maxX + pad - cx + 1).coerceAtMost(srcW - cx).coerceAtLeast(1)
    val ch = (maxY + pad - cy + 1).coerceAtMost(srcH - cy).coerceAtLeast(1)

    val tipBitmap =
      downsampleAlphaMaskToBitmap(
        alphaMask = alphaMask,
        srcW = srcW,
        srcH = srcH,
        cropX = cx,
        cropY = cy,
        cropW = cw,
        cropH = ch,
        maxDim = MAX_SINGLE_TIP_DIM,
      )
    return AbrBrushEntry(
      tempId = "img_abr_${System.nanoTime()}",
      name = packName.take(28),
      widthPx = tipBitmap.width,
      heightPx = tipBitmap.height,
      previewBitmap = tipBitmap,
      defaultDiameterPx = recommendDiameter(bounds.outWidth, bounds.outHeight),
      spacingPct = 14f,
    )
  }

  private fun pixelLuma(argb: Int): Float {
    val r = (argb ushr 16) and 0xFF
    val g = (argb ushr 8) and 0xFF
    val b = argb and 0xFF
    return 0.299f * r + 0.587f * g + 0.114f * b
  }

  /**
   * Saves one confirmed [AbrBrushEntry] as a permanent PNG stamp inside `filesDir/custom_brushes/`
   * and returns the configured [CustomImageBrush] ready to draw just like Photoshop.
   */
  suspend fun persistEntry(
    context: Context,
    entry: AbrBrushEntry,
    categoryName: String = CustomBrushStore.DEFAULT_PS_CATEGORY,
  ): CustomImageBrush = withContext(Dispatchers.IO) {
    val id = newId()
    val stampFile = CustomBrushStore.newStampFile(context, id)
    FileOutputStream(stampFile).use { out ->
      entry.previewBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    }

    // Auto-select infinite-resolution VECTOR mode for crisp/solid tips, while preserving smooth
    // high-res soft grayscale raster tips for genuinely feathered brushes (smoke/cloud/airbrush).
    val useSoftTip = shouldDefaultToSoftTip(entry.previewBitmap)

    // Trace HD vector compound path so crisp brushes draw mathematically razor-sharp immediately
    // and soft brushes can still switch TIP <-> VECTOR anytime!
    runCatching { CustomBrushVectorizer.traceAndSave(stampFile.absolutePath, entry.previewBitmap) }

    val cleanCategory =
      categoryName.trim().take(36).ifBlank { CustomBrushStore.DEFAULT_PS_CATEGORY }

    CustomImageBrush(
      id = id,
      name = entry.name.take(28).ifBlank { "PS Brush" },
      stampFilePath = stampFile.absolutePath,
      widthPx = entry.widthPx,
      heightPx = entry.heightPx,
      dominantColorHex = "#000000",
      // Photoshop brushes paint via dynamic tip stamping just like Photoshop!
      renderMode = CustomBrushRenderMode.STAMP,
      spacingPct = entry.spacingPct.coerceIn(5f, 250f),
      followPath = false, // Photoshop default: orientation follows brush Angle + Angle Jitter
      tintWithColor = true, // Always paint in the active foreground color just like Photoshop
      defaultWidthPx = entry.defaultDiameterPx.coerceIn(16f, 640f),
      isPhotoshopBrush = true,
      useSoftTip = useSoftTip,
      scatterPct = entry.scatterPct.coerceIn(0f, 300f),
      scatterCount = entry.scatterCount.coerceIn(1, 8),
      sizeJitterPct = entry.sizeJitterPct.coerceIn(0f, 100f),
      angleJitterPct = entry.angleJitterPct.coerceIn(0f, 100f),
      flowPct = entry.flowPct.coerceIn(10f, 100f),
      defaultAngleDeg = entry.angleDeg.coerceIn(-180f, 180f),
      defaultRoundnessPct = entry.roundnessPct.coerceIn(10f, 100f),
      flipX = entry.flipX,
      flipY = entry.flipY,
      category = cleanCategory,
    )
  }

  private fun parseLegacyV1V2(
    reader: BigEndianReader,
    version: Int,
    packName: String,
  ): AbrPackParseResult {
    val count = reader.readU16().coerceAtMost(MAX_BRUSHES_PER_PACK * 2)
    val out = ArrayList<AbrBrushEntry>(min(count, MAX_BRUSHES_PER_PACK))

    for (idx in 0 until count) {
      if (out.size >= MAX_BRUSHES_PER_PACK) break
      if (reader.remaining < 6) break
      val brushType = reader.readU16()
      val brushSize = reader.readU32Long()
      if (brushSize <= 0L || brushSize > reader.remaining) break
      val entryEnd = reader.pos + brushSize.toInt()

      if (brushType == 2) {
        // Sampled brush tip
        runCatching {
          reader.skip(4) // misc
          val spacingRaw = reader.readU16().toFloat()
          val spacingPct = if (spacingRaw in 1f..1000f) spacingRaw else 18f
          val name =
            if (version == 2) {
              readPhotoshopUnicodeString(reader)?.trim()?.ifBlank { null }
            } else {
              null
            }
          if (reader.pos + 1 + 8 + 16 + 3 > entryEnd) return@runCatching
          reader.skip(1) // antialiasing
          reader.skip(8) // short bounds
          val top = reader.readI32()
          val left = reader.readI32()
          val bottom = reader.readI32()
          val right = reader.readI32()
          val depth = reader.readU16()
          val compression = reader.readU8()

          val rawW = right - left
          val rawH = bottom - top
          if (rawW in 1..MAX_SAMPLE_DIM && rawH in 1..MAX_SAMPLE_DIM && (depth == 8 || depth == 16)) {
            val bmp =
              decodeGrayscaleTipBitmap(
                reader = reader,
                entryEnd = entryEnd,
                rawW = rawW,
                rawH = rawH,
                depth = depth,
                compression = compression,
                maxTipDim = adaptiveMaxTipDim(count),
              )
            if (bmp != null) {
              val finalName = name ?: "$packName ${out.size + 1}"
              out.add(
                AbrBrushEntry(
                  tempId = "abr_${idx}_${System.nanoTime()}",
                  name = finalName.take(28),
                  widthPx = bmp.width,
                  heightPx = bmp.height,
                  previewBitmap = bmp,
                  defaultDiameterPx = recommendDiameter(rawW, rawH),
                  spacingPct = spacingPct.coerceIn(5f, 200f),
                )
              )
            }
          }
        }.onFailure {
          Log.w(TAG, "Skipping malformed legacy brush #$idx", it)
        }
      }
      reader.pos = entryEnd
    }
    return AbrPackParseResult(packName, version, out)
  }

  private fun parseModernV6Plus(
    reader: BigEndianReader,
    majorVersion: Int,
    packName: String,
    subVersionOverride: Int? = null,
  ): AbrPackParseResult {
    val subVersion =
      if (subVersionOverride != null) {
        subVersionOverride
      } else {
        if (reader.remaining < 2) return AbrPackParseResult(packName, majorVersion, emptyList())
        reader.readU16()
      }
    val samples = ArrayList<RawSampleTip>()
    val descMetaList = ArrayList<PsDescriptorMeta>()

    while (reader.remaining >= 12) {
      val sig = reader.readAscii(4)
      if (sig != "8BIM" && sig != "8B64") {
        // Re-align by scanning forward for the next 8BIM marker if minor padding appeared
        val nextOffset = findNext8Bim(reader.data, reader.pos - 3, reader.data.size)
        if (nextOffset < 0) break
        reader.pos = nextOffset
        continue
      }
      val key = reader.readAscii(4)
      val sectionLenLong =
        if (sig == "8B64" && reader.remaining >= 8) {
          reader.readI64()
        } else {
          reader.readU32Long()
        }
      if (sectionLenLong < 0L || sectionLenLong > reader.remaining) break
      val sectionStart = reader.pos
      val sectionLen = sectionLenLong.toInt()
      val sectionEnd = sectionStart + sectionLen

      when (key) {
        "samp" -> {
          parseSampSection(reader, sectionStart, sectionEnd, subVersion, samples)
        }
        "desc" -> {
          runCatching {
            parseDescSection(reader, sectionStart, sectionEnd, descMetaList)
          }.onFailure {
            Log.w(TAG, "Could not parse optional ABR desc metadata (continuing with tips)", it)
          }
        }
      }

      // Advance past padded 8BIM section boundary (Adobe aligns sections to 4 bytes)
      val paddedEnd = sectionStart + ((sectionLen + 3) and 3.inv())
      reader.pos = paddedEnd.coerceIn(sectionEnd, reader.data.size)
    }

    // Match each extracted sample tip with its Photoshop descriptor metadata by UUID (or order fallback)
    val metaByKey = LinkedHashMap<String, PsDescriptorMeta>()
    for (m in descMetaList) {
      if (!m.sampleKey.isNullOrBlank()) {
        metaByKey[m.sampleKey] = m
      }
    }

    val entries = ArrayList<AbrBrushEntry>(samples.size)
    for (i in samples.indices) {
      val s = samples[i]
      val matchedMeta =
        metaByKey[s.sampleKey]
          ?: metaByKey[s.sampleKey.lowercase()]
          ?: descMetaList.getOrNull(i)?.takeIf { it.sampleKey.isNullOrBlank() || descMetaList.size == samples.size }

      val brushName =
        (matchedMeta?.name ?: s.name)
          ?.trim()
          ?.ifBlank { null }
          ?: "$packName ${i + 1}"
      val spacing = (matchedMeta?.spacingPct ?: s.spacingPct ?: 18f).coerceIn(5f, 250f)
      val diameter = recommendDiameter(s.originalWidth, s.originalHeight, matchedMeta?.diameterPx)

      entries.add(
        AbrBrushEntry(
          tempId = "abr_${i}_${System.nanoTime()}",
          name = brushName.take(28),
          widthPx = s.bitmap.width,
          heightPx = s.bitmap.height,
          previewBitmap = s.bitmap,
          defaultDiameterPx = diameter,
          spacingPct = spacing,
          angleDeg = (matchedMeta?.angleDeg ?: 0f).coerceIn(-180f, 180f),
          roundnessPct = (matchedMeta?.roundnessPct ?: 100f).coerceIn(10f, 100f),
          scatterPct = (matchedMeta?.scatterPct ?: 0f).coerceIn(0f, 300f),
          scatterCount = (matchedMeta?.scatterCount ?: 1).coerceIn(1, 8),
          sizeJitterPct = (matchedMeta?.sizeJitterPct ?: 0f).coerceIn(0f, 100f),
          angleJitterPct = (matchedMeta?.angleJitterPct ?: 0f).coerceIn(0f, 100f),
          flowPct = (matchedMeta?.flowPct ?: 100f).coerceIn(10f, 100f),
          flipX = matchedMeta?.flipX ?: false,
          flipY = matchedMeta?.flipY ?: false,
        )
      )
    }

    return AbrPackParseResult(packName, majorVersion, entries)
  }

  private fun parseSampSection(
    reader: BigEndianReader,
    sectionStart: Int,
    sectionEnd: Int,
    subVersion: Int,
    out: MutableList<RawSampleTip>,
  ) {
    reader.pos = sectionStart
    while (reader.pos + 4 <= sectionEnd && out.size < MAX_BRUSHES_PER_PACK) {
      val sampleSizeLong = reader.readU32Long()
      if (sampleSizeLong <= 0L) break
      val entryStart = reader.pos
      val alignedLen = ((sampleSizeLong + 3L) and 3L.inv()).toInt()
      val entryEnd = (entryStart + sampleSizeLong.toInt()).coerceAtMost(sectionEnd)
      val nextEntry = (entryStart + alignedLen).coerceIn(entryEnd, sectionEnd)

      if (entryEnd - entryStart >= 24) {
        runCatching {
          val idLen = reader.readU8()
          val sampleKey =
            if (idLen in 1..128 && entryStart + 1 + idLen <= entryEnd) {
              reader.readAscii(idLen).trim('\u0000', ' ')
            } else {
              ""
            }

          val headerOffset = locateSampleHeaderOffset(reader.data, entryStart, entryEnd, idLen, subVersion)
          if (headerOffset >= 0 && headerOffset + 19 <= entryEnd) {
            reader.pos = headerOffset
            val top = reader.readI32()
            val left = reader.readI32()
            val bottom = reader.readI32()
            val right = reader.readI32()
            val depth = reader.readU16()
            val compression = reader.readU8()
            val rawW = right - left
            val rawH = bottom - top

            val bmp =
              decodeGrayscaleTipBitmap(
                reader = reader,
                entryEnd = entryEnd,
                rawW = rawW,
                rawH = rawH,
                depth = depth,
                compression = compression,
                maxTipDim = adaptiveMaxTipDim(out.size + 1),
              )
            if (bmp != null) {
              out.add(
                RawSampleTip(
                  sampleKey = sampleKey,
                  name = null,
                  spacingPct = null,
                  bitmap = bmp,
                  originalWidth = rawW,
                  originalHeight = rawH,
                )
              )
            }
          }
        }.onFailure {
          Log.w(TAG, "Skipped unreadable ABR v6 sample at offset $entryStart", it)
        }
      }

      if (nextEntry <= entryStart) break
      reader.pos = nextEntry
    }
  }

  /**
   * Finds the exact `(top, left, bottom, right, depth, compression)` header offset inside a
   * Photoshop v6.1 / v6.2 / v7 / v10 `samp` entry. Checks exact standard offsets first, then
   * probes nearby offsets for non-Adobe third-party exporters (Procreate, Krita, older ABR tools).
   */
  private fun locateSampleHeaderOffset(
    data: ByteArray,
    entryStart: Int,
    entryEnd: Int,
    idLen: Int,
    subVersion: Int,
  ): Int {
    val candidates = LinkedHashSet<Int>()
    val afterId = entryStart + 1 + idLen.coerceIn(0, 128)
    if (subVersion == 2) {
      candidates.add(afterId + 264) // Exact Photoshop v6.2+ offset (301 when idLen == 36)
      candidates.add(entryStart + 301)
      candidates.add(afterId + 10)
      candidates.add(entryStart + 47)
    } else {
      candidates.add(afterId + 10) // Exact Photoshop v6.1 offset (47 when idLen == 36)
      candidates.add(entryStart + 47)
      candidates.add(afterId + 264)
      candidates.add(entryStart + 301)
    }
    // Check minor +-4 byte padding offsets used by some exporters
    for (base in listOf(afterId + 264, afterId + 10)) {
      for (delta in intArrayOf(-1, 1, -2, 2, 4, -4)) {
        candidates.add(base + delta)
      }
    }

    for (off in candidates) {
      if (isValidSampleHeader(data, off, entryEnd)) return off
    }

    // Fallback scan inside preamble window (up to 360 bytes) for exact valid header + payload fit
    val scanStart = afterId.coerceAtLeast(entryStart)
    val scanEnd = (entryStart + 360).coerceAtMost(entryEnd - 19)
    for (off in scanStart..scanEnd) {
      if (isValidSampleHeader(data, off, entryEnd)) return off
    }
    return -1
  }

  private fun isValidSampleHeader(data: ByteArray, off: Int, entryEnd: Int): Boolean {
    if (off < 0 || off + 19 > entryEnd) return false
    val r = BigEndianReader(data, off)
    val top = r.readI32()
    val left = r.readI32()
    val bottom = r.readI32()
    val right = r.readI32()
    val depth = r.readU16()
    val compression = r.readU8()

    if (depth != 8 && depth != 16) return false
    if (compression != 0 && compression != 1) return false
    val w = right - left
    val h = bottom - top
    if (w !in 4..MAX_SAMPLE_DIM || h !in 4..MAX_SAMPLE_DIM) return false
    if (abs(top) > 20_000 || abs(left) > 20_000) return false

    val remaining = entryEnd - (off + 19)
    return if (compression == 0) {
      val expected = w.toLong() * h.toLong() * (depth / 8).toLong()
      expected in 1..remaining.toLong()
    } else {
      // PackBits RLE starts with `h` uint16 row byte counts
      val rowTableBytes = h.toLong() * 2L
      if (rowTableBytes > remaining) return false
      var sumRowBytes = 0L
      for (i in 0 until h) {
        val len = r.readU16()
        if (len <= 0 || len > w * (depth / 8) * 2 + 128) return false
        sumRowBytes += len
      }
      rowTableBytes + sumRowBytes <= remaining.toLong() + 16L
    }
  }

  private fun decodeGrayscaleTipBitmap(
    reader: BigEndianReader,
    entryEnd: Int,
    rawW: Int,
    rawH: Int,
    depth: Int,
    compression: Int,
    maxTipDim: Int = MAX_TIP_DIM_SMALL_PACK,
  ): Bitmap? {
    if (rawW <= 0 || rawH <= 0) return null
    val bytesPerSample = if (depth == 16) 2 else 1
    val rowBytes = rawW * bytesPerSample
    val gray = ByteArray(rawW * rawH)

    if (compression == 0) {
      val rowBuf = ByteArray(rowBytes)
      for (y in 0 until rawH) {
        if (reader.pos + rowBytes > entryEnd) break
        System.arraycopy(reader.data, reader.pos, rowBuf, 0, rowBytes)
        reader.pos += rowBytes
        val dstOff = y * rawW
        for (x in 0 until rawW) {
          gray[dstOff + x] = rowBuf[x * bytesPerSample]
        }
      }
    } else if (compression == 1) {
      if (reader.pos + rawH * 2 > entryEnd) return null
      val rowLengths = IntArray(rawH) { reader.readU16() }
      val decodedRow = ByteArray(rowBytes)
      for (y in 0 until rawH) {
        val packedLen = rowLengths[y]
        if (packedLen < 0 || reader.pos + packedLen > entryEnd) break
        val rowEnd = reader.pos + packedLen
        decodePackBitsRow(reader.data, reader.pos, rowEnd, decodedRow)
        reader.pos = rowEnd
        val dstOff = y * rawW
        for (x in 0 until rawW) {
          gray[dstOff + x] = decodedRow[x * bytesPerSample]
        }
      }
    } else {
      return null
    }

    // Quick visibility check & compute tight bounding box around non-transparent pixels
    var minX = rawW
    var minY = rawH
    var maxX = -1
    var maxY = -1
    var maxAlpha = 0
    for (y in 0 until rawH) {
      val off = y * rawW
      for (x in 0 until rawW) {
        val a = gray[off + x].toInt() and 0xFF
        if (a > maxAlpha) maxAlpha = a
        if (a > 4) {
          if (x < minX) minX = x
          if (y < minY) minY = y
          if (x > maxX) maxX = x
          if (y > maxY) maxY = y
        }
      }
    }
    if (maxAlpha < 4 || maxX < minX || maxY < minY) return null

    // Keep slight padding so ultra-soft smoke/glow edges aren't cut off harshly
    val pad = max(1, (max(maxX - minX, maxY - minY) * 0.02f).roundToInt())
    val cx = (minX - pad).coerceAtLeast(0)
    val cy = (minY - pad).coerceAtLeast(0)
    val cw = (maxX + pad - cx + 1).coerceAtMost(rawW - cx).coerceAtLeast(1)
    val ch = (maxY + pad - cy + 1).coerceAtMost(rawH - cy).coerceAtLeast(1)

    // Build high-resolution memory-safe ARGB_8888 bitmap (pure #000000 RGB + exact grayscale alpha)
    return downsampleAlphaMaskToBitmap(
      alphaMask = gray,
      srcW = rawW,
      srcH = rawH,
      cropX = cx,
      cropY = cy,
      cropW = cw,
      cropH = ch,
      maxDim = maxTipDim,
    )
  }

  /**
   * High-quality fractional area-weighted downsampler (for >1x shrink) with exact 1:1 passthrough
   * when already within [maxDim], eliminating jagged nearest-neighbor aliasing on brush edges.
   */
  private fun downsampleAlphaMaskToBitmap(
    alphaMask: ByteArray,
    srcW: Int,
    srcH: Int,
    cropX: Int,
    cropY: Int,
    cropW: Int,
    cropH: Int,
    maxDim: Int,
  ): Bitmap {
    val maxSide = max(cropW, cropH)
    val scale = if (maxSide > maxDim) maxDim.toFloat() / maxSide.toFloat() else 1f
    val outW = (cropW * scale).roundToInt().coerceAtLeast(1)
    val outH = (cropH * scale).roundToInt().coerceAtLeast(1)
    val pixels = IntArray(outW * outH)

    if (scale >= 1f) {
      for (y in 0 until cropH) {
        val srcRow = (cropY + y) * srcW + cropX
        val dstRow = y * cropW
        for (x in 0 until cropW) {
          val a = alphaMask[srcRow + x].toInt() and 0xFF
          pixels[dstRow + x] = a shl 24
        }
      }
      return Bitmap.createBitmap(pixels, cropW, cropH, Bitmap.Config.ARGB_8888)
    }

    val invScaleX = cropW.toFloat() / outW.toFloat()
    val invScaleY = cropH.toFloat() / outH.toFloat()
    for (oy in 0 until outH) {
      val fy0 = cropY + oy * invScaleY
      val fy1 = (cropY + (oy + 1) * invScaleY).coerceAtMost(srcH.toFloat())
      val iy0 = fy0.toInt().coerceIn(0, srcH - 1)
      val iy1 = (kotlin.math.ceil(fy1.toDouble()).toInt() - 1).coerceIn(iy0, srcH - 1)
      val dstRow = oy * outW
      for (ox in 0 until outW) {
        val fx0 = cropX + ox * invScaleX
        val fx1 = (cropX + (ox + 1) * invScaleX).coerceAtMost(srcW.toFloat())
        val ix0 = fx0.toInt().coerceIn(0, srcW - 1)
        val ix1 = (kotlin.math.ceil(fx1.toDouble()).toInt() - 1).coerceIn(ix0, srcW - 1)
        var sum = 0f
        var wtSum = 0f
        for (sy in iy0..iy1) {
          val wy = (min(fy1, (sy + 1).toFloat()) - max(fy0, sy.toFloat())).coerceAtLeast(0f)
          if (wy <= 0f) continue
          val srcRow = sy * srcW
          for (sx in ix0..ix1) {
            val wx = (min(fx1, (sx + 1).toFloat()) - max(fx0, sx.toFloat())).coerceAtLeast(0f)
            if (wx <= 0f) continue
            val wt = wx * wy
            sum += (alphaMask[srcRow + sx].toInt() and 0xFF) * wt
            wtSum += wt
          }
        }
        val avgA = if (wtSum > 0f) (sum / wtSum).roundToInt().coerceIn(0, 255) else 0
        pixels[dstRow + ox] = avgA shl 24
      }
    }
    return Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
  }

  /**
   * Returns `true` for genuinely soft/feathered brush tips (airbrush, smoke, cloud, watercolor)
   * where 8-bit grayscale alpha gradients must be preserved, and `false` for crisp/solid tips
   * (ink, calligraphy, silhouettes, stamps, leaves) that look sharpest as infinite-resolution vectors.
   */
  internal fun shouldDefaultToSoftTip(bmp: Bitmap): Boolean {
    val w = bmp.width
    val h = bmp.height
    if (w < 2 || h < 2) return true
    val total = w * h
    val step = max(1, total / 4096)
    val rowBuf = IntArray(w)
    var visible = 0
    var semi = 0
    var idx = 0
    var y = 0
    while (y < h) {
      bmp.getPixels(rowBuf, 0, w, 0, y, w, 1)
      var x = idx % w
      while (x < w) {
        val a = AndroidColor.alpha(rowBuf[x])
        if (a > 8) {
          visible++
          if (a in 24..216) semi++
        }
        x += step
      }
      idx += w
      y += max(1, (step / w).coerceAtLeast(1))
    }
    if (visible < 16) return true
    return (semi.toFloat() / visible.toFloat()) >= 0.30f
  }

  /**
   * Standard Macintosh PackBits RLE decoder used by Photoshop `.abr` and `.psd` scanlines.
   */
  private fun decodePackBitsRow(
    src: ByteArray,
    start: Int,
    end: Int,
    dst: ByteArray,
  ) {
    var si = start
    var di = 0
    val dLen = dst.size
    while (si < end && di < dLen) {
      val header = src[si++].toInt() // signed byte -128..127
      when {
        header >= 0 -> {
          val count = header + 1
          val copyN = min(count, min(end - si, dLen - di))
          if (copyN > 0) {
            System.arraycopy(src, si, dst, di, copyN)
            si += copyN
            di += copyN
          } else {
            break
          }
        }
        header != -128 -> {
          val count = 1 - header
          if (si >= end) break
          val value = src[si++]
          val fillN = min(count, dLen - di)
          for (k in 0 until fillN) {
            dst[di++] = value
          }
        }
        // header == -128 is a no-op
      }
    }
  }

  /**
   * Parses Photoshop's `8BIM desc` Action Descriptor section to recover real brush names and
   * authentic dynamics (Spacing, Angle, Roundness, Diameter, Scatter, Count, Size/Angle Jitter, Flow).
   */
  private fun parseDescSection(
    reader: BigEndianReader,
    sectionStart: Int,
    sectionEnd: Int,
    out: MutableList<PsDescriptorMeta>,
  ) {
    reader.pos = sectionStart
    if (sectionEnd - sectionStart < 24) return
    // Descriptor header: uint32 version (usually 16), then root Descriptor
    val version = reader.readU32Long()
    if (version != 16L) return
    val rootObj = readDescriptorObject(reader, sectionEnd) ?: return
    val brushesList = rootObj["Brsh"] as? List<*> ?: return
    for (item in brushesList) {
      val map = item as? Map<*, *> ?: continue
      val brsh = (map["Brsh"] as? Map<*, *>) ?: map
      val name = (map["Nm  "] as? String) ?: (brsh["Nm  "] as? String)
      val sampleKey = brsh["sampledData"] as? String
      val diameter = extractUnitDouble(brsh["Dmtr"])
      val spacing = extractUnitDouble(brsh["Spcn"])
      val angle = extractUnitDouble(brsh["Angl"])
      val roundness = extractUnitDouble(brsh["Rndn"])
      val flipX = (brsh["flipX"] as? Boolean) ?: false
      val flipY = (brsh["flipY"] as? Boolean) ?: false

      val useScatter = (map["useScatter"] as? Boolean) ?: false
      val scatter = if (useScatter) extractUnitDouble(map["scatter"]) ?: 0f else 0f
      val count = if (useScatter) extractUnitDouble(map["Cnt "])?.roundToInt() ?: 1 else 1

      val useTipDyn = (map["useTipDynamics"] as? Boolean) ?: false
      val szVr = if (useTipDyn) (map["szVr"] as? Map<*, *>) else null
      val sizeJitter = extractUnitDouble(szVr?.get("jitter")) ?: 0f
      val angleDyn = if (useTipDyn) (map["angleDynamics"] as? Map<*, *>) else null
      val angleJitter = extractUnitDouble(angleDyn?.get("jitter")) ?: 0f

      val flow = extractUnitDouble(map["flow"]) ?: 100f

      out.add(
        PsDescriptorMeta(
          sampleKey = sampleKey?.trim('\u0000', ' '),
          name = name?.trim('\u0000', ' ')?.ifBlank { null },
          diameterPx = diameter,
          spacingPct = spacing,
          angleDeg = angle,
          roundnessPct = roundness,
          scatterPct = scatter,
          scatterCount = count,
          sizeJitterPct = sizeJitter,
          angleJitterPct = angleJitter,
          flowPct = flow,
          flipX = flipX,
          flipY = flipY,
        )
      )
    }
  }

  private fun extractUnitDouble(value: Any?): Float? =
    when (value) {
      is Double -> value.toFloat()
      is Float -> value
      is Int -> value.toFloat()
      is Long -> value.toFloat()
      else -> null
    }

  private fun readDescriptorObject(r: BigEndianReader, limit: Int): Map<String, Any?>? {
    if (r.pos + 8 > limit) return null
    readPhotoshopUnicodeString(r, limit) // class name
    readKeyOrClassId(r, limit) // class ID
    if (r.pos + 4 > limit) return null
    val itemCount = r.readU32Long().toInt()
    if (itemCount < 0 || itemCount > 500) return null
    val map = LinkedHashMap<String, Any?>(itemCount)
    for (i in 0 until itemCount) {
      if (r.pos + 8 > limit) break
      val key = readKeyOrClassId(r, limit) ?: break
      val value = readDescriptorValue(r, limit) ?: break
      map[key] = value
    }
    return map
  }

  private fun readDescriptorValue(r: BigEndianReader, limit: Int): Any? {
    if (r.pos + 4 > limit) return null
    val type = r.readAscii(4)
    return when (type) {
      "Objc", "GlbO" -> readDescriptorObject(r, limit)
      "VlLs" -> {
        if (r.pos + 4 > limit) return null
        val cnt = r.readU32Long().toInt()
        if (cnt < 0 || cnt > 2000) return null
        val list = ArrayList<Any?>(min(cnt, 200))
        for (i in 0 until cnt) {
          list.add(readDescriptorValue(r, limit))
        }
        list
      }
      "UntF" -> {
        if (r.pos + 12 > limit) return null
        r.skip(4) // unit key (#Pxl, #Prc, #Ang, etc.)
        r.readF64()
      }
      "doub" -> {
        if (r.pos + 8 > limit) return null
        r.readF64()
      }
      "long" -> {
        if (r.pos + 4 > limit) return null
        r.readI32()
      }
      "comp" -> {
        if (r.pos + 8 > limit) return null
        r.readI64()
      }
      "bool" -> {
        if (r.pos + 1 > limit) return null
        r.readU8() != 0
      }
      "TEXT" -> readPhotoshopUnicodeString(r, limit)
      "enum" -> {
        readKeyOrClassId(r, limit) // type ID
        readKeyOrClassId(r, limit) // enum value ID
      }
      "tdta" -> {
        if (r.pos + 4 > limit) return null
        val len = r.readU32Long().toInt()
        if (len < 0 || r.pos + len > limit) return null
        r.pos += len
        ByteArray(0)
      }
      "type", "GlbC" -> {
        readPhotoshopUnicodeString(r, limit)
        readKeyOrClassId(r, limit)
      }
      "obj " -> {
        if (r.pos + 4 > limit) return null
        val cnt = r.readU32Long().toInt()
        if (cnt < 0 || cnt > 100) return null
        for (i in 0 until cnt) {
          if (r.pos + 4 > limit) return null
          val refType = r.readAscii(4)
          when (refType) {
            "prop" -> { readPhotoshopUnicodeString(r, limit); readKeyOrClassId(r, limit); readKeyOrClassId(r, limit) }
            "Clss" -> { readPhotoshopUnicodeString(r, limit); readKeyOrClassId(r, limit) }
            "Enmr" -> { readPhotoshopUnicodeString(r, limit); readKeyOrClassId(r, limit); readKeyOrClassId(r, limit); readKeyOrClassId(r, limit) }
            "rele" -> { readPhotoshopUnicodeString(r, limit); readKeyOrClassId(r, limit); r.skip(4) }
            "Idnt" -> r.skip(4)
            "indx" -> r.skip(4)
            "name" -> { readPhotoshopUnicodeString(r, limit); readKeyOrClassId(r, limit); readPhotoshopUnicodeString(r, limit) }
            else -> return null
          }
        }
        null
      }
      else -> null
    }
  }

  private fun readKeyOrClassId(r: BigEndianReader, limit: Int): String? {
    if (r.pos + 4 > limit) return null
    val len = r.readU32Long().toInt()
    val realLen = if (len == 0) 4 else len
    if (realLen < 0 || r.pos + realLen > limit) return null
    return r.readAscii(realLen)
  }

  private fun readPhotoshopUnicodeString(r: BigEndianReader, limit: Int = r.data.size): String? {
    if (r.pos + 4 > limit) return null
    val charLen = r.readU32Long().toInt()
    if (charLen < 0 || charLen > 4096) return null
    val byteLen = charLen * 2
    if (r.pos + byteLen > limit) return null
    val str = String(r.data, r.pos, byteLen, Charset.forName("UTF-16BE"))
    r.pos += byteLen
    return str.trimEnd('\u0000')
  }

  private fun recommendDiameter(rawW: Int, rawH: Int, metaDiameter: Float? = null): Float {
    val maxSide = max(rawW, rawH).toFloat()
    val chosen = metaDiameter ?: maxSide
    return chosen.coerceIn(72f, 260f)
  }

  private fun findNext8Bim(data: ByteArray, start: Int, end: Int): Int {
    var i = start.coerceAtLeast(0)
    while (i + 8 < end) {
      if (data[i] == '8'.code.toByte() &&
        data[i + 1] == 'B'.code.toByte() &&
        data[i + 2] == 'I'.code.toByte() &&
        data[i + 3] == 'M'.code.toByte()
      ) {
        return i
      }
      i++
    }
    return -1
  }

  private class BigEndianReader(val data: ByteArray, var pos: Int = 0) {
    val remaining: Int get() = (data.size - pos).coerceAtLeast(0)

    fun skip(n: Int) {
      pos = (pos + n).coerceIn(0, data.size)
    }

    fun readU8(): Int = data[pos++].toInt() and 0xFF

    fun readU16(): Int {
      val b0 = data[pos++].toInt() and 0xFF
      val b1 = data[pos++].toInt() and 0xFF
      return (b0 shl 8) or b1
    }

    fun readI32(): Int {
      val b0 = data[pos++].toInt() and 0xFF
      val b1 = data[pos++].toInt() and 0xFF
      val b2 = data[pos++].toInt() and 0xFF
      val b3 = data[pos++].toInt() and 0xFF
      return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    fun readU32Long(): Long = readI32().toLong() and 0xFFFFFFFFL

    fun readI64(): Long {
      var v = 0L
      repeat(8) {
        v = (v shl 8) or (data[pos++].toLong() and 0xFFL)
      }
      return v
    }

    fun readF64(): Double = Double.fromBits(readI64())

    fun readAscii(len: Int): String {
      val s = String(data, pos, len, Charsets.ISO_8859_1)
      pos += len
      return s
    }
  }
}
