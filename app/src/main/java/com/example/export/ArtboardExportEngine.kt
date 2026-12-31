package com.example.export

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.max
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Base64
import androidx.core.content.FileProvider
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.toColorInt
import androidx.core.graphics.withSave
import com.example.model.BrushKind
import com.example.model.CanvasTextAlign
import com.example.model.ClipGroupElement
import com.example.model.ClipGroupHelper
import com.example.model.DesignDocument
import com.example.model.CanvasElement
import com.example.model.DesignPage
import com.example.model.DrawStrokeElement
import com.example.model.ElementBlendMode
import com.example.model.ElementEffect
import com.example.model.ExportFormat
import com.example.model.ExportQualityOption
import com.example.model.GradientHelper
import com.example.model.GradientPoint
import com.example.model.GradientStop
import com.example.model.ImageElement
import com.example.model.ShapeElement
import com.example.model.ShapeGeometry
import com.example.model.ShapeKind
import com.example.model.StrokeStyle
import com.example.model.StudioFonts
import com.example.model.TableElement
import com.example.model.TextElement
import com.example.model.TextPositionMode
import com.example.model.TightShapeGeometry
import com.example.model.TextVerticalAnchor
import com.example.model.VectorAnchorNode
import com.example.model.VectorIconElement
import com.example.model.VectorPathElement
import com.example.model.VariableWidthHelper
import com.example.ui.components.PhotoshopBlendEngine
import com.example.ui.components.VectorIconPathCache
import com.example.ui.components.buildVectorIconSvgInner
import com.example.ui.components.drawVectorIconToAndroidCanvas
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class ExportResult(
  val savedUri: Uri,
  val shareUri: Uri,
  val fileName: String,
  val format: ExportFormat,
  val widthPx: Int,
  val heightPx: Int,
  val fileSizeBytes: Long = 0L,
)

object ArtboardExportEngine {

  /**
   * Parses a 1-based Adobe Illustrator-style artboard range string (e.g. "1-7", "7", "1-3, 5, 8")
   * into sorted, distinct 0-based page indices within [0, totalArtboards).
   * Returns an empty list if any token is malformed or out of bounds.
   */
  fun parseArtboardRange(rangeSpec: String, totalArtboards: Int): List<Int> {
    if (totalArtboards <= 0) return emptyList()
    val cleaned = rangeSpec.trim()
    if (cleaned.isEmpty()) return emptyList()
    val result = sortedSetOf<Int>()
    val tokens = cleaned.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return emptyList()
    for (token in tokens) {
      if ('-' in token) {
        val parts = token.split('-')
        if (parts.size != 2) return emptyList()
        val start = parts[0].trim().toIntOrNull() ?: return emptyList()
        val end = parts[1].trim().toIntOrNull() ?: return emptyList()
        if (start < 1 || end < 1 || start > totalArtboards || end > totalArtboards) return emptyList()
        val lo = minOf(start, end)
        val hi = maxOf(start, end)
        for (n in lo..hi) {
          result.add(n - 1)
        }
      } else {
        val num = token.toIntOrNull() ?: return emptyList()
        if (num < 1 || num > totalArtboards) return emptyList()
        result.add(num - 1)
      }
    }
    return result.toList()
  }

  /**
   * Exports multiple artboards one-by-one as separate files into the Gallery / Downloads folder.
   */
  suspend fun exportArtboards(
    context: Context,
    design: DesignDocument,
    pageIndices: List<Int>,
    format: ExportFormat = ExportFormat.PNG,
    scaleMultiplier: Float = 1f,
    qualityOption: ExportQualityOption = ExportQualityOption.HIGH,
    transparentBackground: Boolean = false,
    customFileName: String? = null,
    dpi: Int = 300,
    onProgress: ((completed: Int, total: Int, artboardNumber: Int) -> Unit)? = null,
  ): Result<List<ExportResult>> {
    val safeDpi = dpi.coerceIn(1, 300)
    if (pageIndices.isEmpty()) {
      return Result.failure(IllegalArgumentException("No valid artboards selected for export."))
    }
    val validIndices = pageIndices.filter { it in design.pages.indices }.distinct()
    if (validIndices.isEmpty()) {
      return Result.failure(IllegalArgumentException("No valid artboards found for the selected range."))
    }
    val results = mutableListOf<ExportResult>()
    val padWidth = maxOf(2, design.pages.size.toString().length)
    for ((pos, pageIdx) in validIndices.withIndex()) {
      currentCoroutineContext().ensureActive()
      val artboardNumber = pageIdx + 1
      onProgress?.invoke(pos, validIndices.size, artboardNumber)
      val page = design.pages[pageIdx]
      val suffix = "_${artboardNumber.toString().padStart(padWidth, '0')}"
      val res =
        exportDesign(
          context = context,
          design = design,
          format = format,
          scaleMultiplier = scaleMultiplier,
          qualityOption = qualityOption,
          transparentBackground = transparentBackground,
          customFileName = customFileName,
          pageOverride = page,
          pagesOverride = listOf(page),
          fileNameSuffix = suffix,
          dpi = safeDpi,
        )
      res.onSuccess { results.add(it) }
        .onFailure { err ->
          if (err is CancellationException) throw err
          return Result.failure(err)
        }
    }
    onProgress?.invoke(validIndices.size, validIndices.size, validIndices.last() + 1)
    return Result.success(results)
  }

  suspend fun exportDesign(
    context: Context,
    design: DesignDocument,
    format: ExportFormat = ExportFormat.PNG,
    scaleMultiplier: Float = 1f,
    qualityOption: ExportQualityOption = ExportQualityOption.HIGH,
    transparentBackground: Boolean = false,
    customFileName: String? = null,
    pageOverride: DesignPage? = null,
    pagesOverride: List<DesignPage>? = null,
    fileNameSuffix: String = "",
    dpi: Int = 300,
  ): Result<ExportResult> =
    withContext(Dispatchers.IO) {
      try {
        val safeDpi = dpi.coerceIn(1, 300)
        val targetPage = pageOverride ?: design.activePage
        val targetPages = pagesOverride ?: if (pageOverride != null) listOf(pageOverride) else design.pages
        val rawW = (design.widthPx * scaleMultiplier).coerceAtLeast(64f)
        val rawH = (design.heightPx * scaleMultiplier).coerceAtLeast(64f)
        val maxEdge = max(rawW, rawH)
        val edgeScale = if (maxEdge > 6000f) 6000f / maxEdge else 1f
        var targetW = (rawW * edgeScale).roundToInt().coerceIn(64, 6000)
        var targetH = (rawH * edgeScale).roundToInt().coerceIn(64, 6000)
        if (format == ExportFormat.PNG || format == ExportFormat.JPG) {
          val runtime = Runtime.getRuntime()
          val availBytes = (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())).coerceAtLeast(32L * 1024L * 1024L)
          val maxPixels = (availBytes / 8L).coerceIn(1_000_000L, 36_000_000L)
          val reqPixels = targetW.toLong() * targetH.toLong()
          if (reqPixels > maxPixels) {
            val fit = kotlin.math.sqrt(maxPixels.toDouble() / reqPixels.toDouble()).toFloat()
            targetW = (targetW * fit).roundToInt().coerceAtLeast(64)
            targetH = (targetH * fit).roundToInt().coerceAtLeast(64)
          }
        }

        val rawCustom = customFileName?.trim().orEmpty()
        val fileName =
          if (rawCustom.isNotEmpty()) {
            val baseNoExt =
              rawCustom.replace(Regex("\\.(png|jpg|jpeg|pdf|svg|eps)$", RegexOption.IGNORE_CASE), "")
            val sanitized =
              baseNoExt
                .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), "_")
                .replace(Regex("\\s+"), " ")
                .trim(' ', '.', '_')
                .ifEmpty {
                  design.title
                    .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), "_")
                    .replace(Regex("\\s+"), " ")
                    .trim(' ', '.', '_')
                    .ifEmpty { "vectorphics_design" }
                }
            "$sanitized$fileNameSuffix.${format.extension}"
          } else {
            val safeTitle =
              design.title
                .replace(Regex("[^a-zA-Z0-9_\\-]+"), "_")
                .trim('_')
                .ifEmpty { "vector_phics_design" }
            if (fileNameSuffix.isNotEmpty()) {
              "${safeTitle}$fileNameSuffix.${format.extension}"
            } else {
              "${safeTitle}_${System.currentTimeMillis()}.${format.extension}"
            }
          }

        val cacheDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val shareFile = File(cacheDir, fileName)
        try {
          currentCoroutineContext().ensureActive()
          when (format) {
            ExportFormat.PNG -> {
              val bitmap =
                renderExportBitmapWithQuality(
                  context = context,
                  page = targetPage,
                  artboardWidth = design.widthPx,
                  artboardHeight = design.heightPx,
                  outputWidth = targetW,
                  outputHeight = targetH,
                  transparentBackground = transparentBackground,
                  supersample = qualityOption == ExportQualityOption.HIGH,
                )
              currentCoroutineContext().ensureActive()
              val withDpi =
                try {
                  withContext(Dispatchers.Default) {
                    val bos = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, bos)
                    ensureActive()
                    EpsAndSvgExporter.injectPngDpiChunk(bos.toByteArray(), dpi = safeDpi)
                  }
                } finally {
                  if (!bitmap.isRecycled) bitmap.recycle()
                }
              currentCoroutineContext().ensureActive()
              FileOutputStream(shareFile).use { out -> out.write(withDpi) }
            }
            ExportFormat.JPG -> {
              val bitmap =
                renderExportBitmapWithQuality(
                  context = context,
                  page = targetPage,
                  artboardWidth = design.widthPx,
                  artboardHeight = design.heightPx,
                  outputWidth = targetW,
                  outputHeight = targetH,
                  transparentBackground = false,
                  supersample = qualityOption == ExportQualityOption.HIGH,
                )
              currentCoroutineContext().ensureActive()
              val withDpi =
                try {
                  withContext(Dispatchers.Default) {
                    val bos = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, qualityOption.qualityPercent.coerceIn(75, 100), bos)
                    ensureActive()
                    EpsAndSvgExporter.injectJpegDpiHeader(bos.toByteArray(), dpi = safeDpi)
                  }
                } finally {
                  if (!bitmap.isRecycled) bitmap.recycle()
                }
              currentCoroutineContext().ensureActive()
              FileOutputStream(shareFile).use { out -> out.write(withDpi) }
            }
            ExportFormat.PDF -> {
              writePdfFile(context, design, targetPages, targetW, targetH, shareFile, transparentBackground)
            }
            ExportFormat.SVG -> {
              val svgText =
                withContext(Dispatchers.Default) {
                  ensureActive()
                  EpsAndSvgExporter.buildIllustratorSvg(
                    context = context,
                    design = design,
                    page = targetPage,
                    width = targetW,
                    height = targetH,
                    transparentBackground = transparentBackground,
                  )
                }
              currentCoroutineContext().ensureActive()
              shareFile.writeText(svgText, Charsets.UTF_8)
            }
            ExportFormat.EPS -> {
              val epsText =
                withContext(Dispatchers.Default) {
                  ensureActive()
                  EpsAndSvgExporter.buildIllustratorEps(
                    context = context,
                    design = design,
                    page = targetPage,
                    width = targetW,
                    height = targetH,
                    transparentBackground = transparentBackground,
                  )
                }
              currentCoroutineContext().ensureActive()
              shareFile.writeText(epsText, Charsets.UTF_8)
            }
          }

          currentCoroutineContext().ensureActive()
          val shareUri =
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", shareFile)

          val mediaUri = saveExportedFileToPublicStore(context, shareFile, fileName, format) ?: shareUri

          Result.success(
            ExportResult(
              savedUri = mediaUri,
              shareUri = shareUri,
              fileName = fileName,
              format = format,
              widthPx = targetW,
              heightPx = targetH,
              fileSizeBytes = shareFile.length(),
            )
          )
        } catch (ce: CancellationException) {
          shareFile.delete()
          throw ce
        } catch (e: Exception) {
          shareFile.delete()
          Result.failure(e)
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        Result.failure(e)
      }
    }

  suspend fun exportActivePageAsPng(
    context: Context,
    design: DesignDocument,
    scaleMultiplier: Float = 1f,
  ): Result<ExportResult> =
    exportDesign(
      context = context,
      design = design,
      format = ExportFormat.PNG,
      scaleMultiplier = scaleMultiplier,
      qualityOption = ExportQualityOption.HIGH,
      transparentBackground = false,
    )

  fun createShareIntent(shareUri: Uri, title: String, mimeType: String = "image/png"): Intent {
    return Intent(Intent.ACTION_SEND).apply {
      type = mimeType
      putExtra(Intent.EXTRA_STREAM, shareUri)
      putExtra(Intent.EXTRA_SUBJECT, title)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
  }

  private fun saveExportedFileToPublicStore(
    context: Context,
    sourceFile: File,
    fileName: String,
    format: ExportFormat,
  ): Uri? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
    return try {
      val resolver = context.contentResolver
      val (collection, relPath) =
        when (format) {
          ExportFormat.PNG,
          ExportFormat.JPG ->
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_PICTURES}/VectorPhics"
          ExportFormat.PDF,
          ExportFormat.SVG,
          ExportFormat.EPS ->
            MediaStore.Downloads.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_DOWNLOADS}/VectorPhics"
        }

      fun tryInsert(mime: String): Uri? {
        return try {
          val values =
            ContentValues().apply {
              put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
              put(MediaStore.MediaColumns.MIME_TYPE, mime)
              put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
              put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
          val inserted = resolver.insert(collection, values)
          if (inserted != null) {
            resolver.openOutputStream(inserted)?.use { out ->
              FileInputStream(sourceFile).use { input -> input.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(inserted, values, null, null)
          }
          inserted
        } catch (_: Exception) {
          null
        }
      }

      tryInsert(format.mimeType) ?: if (format == ExportFormat.EPS) tryInsert("application/octet-stream") else null
    } catch (_: Exception) {
      null
    }
  }

  private suspend fun writePdfFile(
    context: Context,
    design: DesignDocument,
    pages: List<DesignPage>,
    pageW: Int,
    pageH: Int,
    outFile: File,
    transparentBackground: Boolean = false,
  ) {
    val pdf = PdfDocument()
    try {
      pages.forEachIndexed { idx, page ->
        currentCoroutineContext().ensureActive()
        val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, idx + 1).create()
        val pdfPage = pdf.startPage(pageInfo)
        // Draw directly onto PdfDocument vector canvas so text, shapes, and paths stay razor sharp
        renderPageToCanvas(
          context = context,
          page = page,
          canvas = pdfPage.canvas,
          artboardWidth = design.widthPx,
          artboardHeight = design.heightPx,
          outputWidth = pageW,
          outputHeight = pageH,
          transparentBackground = transparentBackground,
        )
        pdf.finishPage(pdfPage)
      }
      currentCoroutineContext().ensureActive()
      FileOutputStream(outFile).use { pdf.writeTo(it) }
    } finally {
      pdf.close()
    }
  }

  fun buildSvgDocument(
    page: DesignPage,
    width: Int,
    height: Int,
    transparentBackground: Boolean = false,
  ): String {
    val sb = StringBuilder()
    sb.append("""<svg xmlns="http://www.w3.org/2000/svg" width="$width" height="$height" viewBox="0 0 $width $height">""")
    if (!transparentBackground) {
      sb.append("""<rect width="100%" height="100%" fill="${escapeXml(page.backgroundColorHex)}"/>""")
    }

    page.elements.filter { it.isVisible }.forEach { el ->
      appendSvgElement(sb, el)
    }
    sb.append("</svg>")
    return sb.toString()
  }

  private fun appendSvgElement(sb: StringBuilder, el: CanvasElement) {
    val cx = el.x + el.width / 2f
    val cy = el.y + el.height / 2f
    val blendStyle =
      if (el.blendMode != ElementBlendMode.NORMAL) {
        """ style="mix-blend-mode:${el.blendMode.toCssMixBlendMode()}""""
      } else ""
    val flipTransform =
      if (el.flipX || el.flipY) {
        val sx = if (el.flipX) -1 else 1
        val sy = if (el.flipY) -1 else 1
        " translate($cx $cy) scale($sx $sy) translate(${-cx} ${-cy})"
      } else ""
    sb.append("""<g opacity="${el.opacity}"$blendStyle transform="rotate(${el.rotationDeg} $cx $cy)$flipTransform translate(${el.x} ${el.y})">""")
    when (el) {
        is ShapeElement -> {
          when (el.shapeKind) {
            ShapeKind.LINE,
            ShapeKind.DASHED_LINE,
            ShapeKind.DOTTED_LINE -> {
              val dash =
                when (el.shapeKind) {
                  ShapeKind.DASHED_LINE -> """ stroke-dasharray="18 12""""
                  ShapeKind.DOTTED_LINE -> """ stroke-dasharray="4 10" stroke-linecap="round""""
                  else -> """ stroke-linecap="round""""
                }
              sb.append("""<line x1="0" y1="${el.height / 2f}" x2="${el.width}" y2="${el.height / 2f}" stroke="${escapeXml(el.fillColorHex)}" stroke-width="${el.strokeWidthDp.coerceAtLeast(4f) * 2}"$dash/>""")
            }
            else -> {
              val aPath = buildAndroidShapePath(el, el.width, el.height)
              val d = if (aPath != null) androidPathToSvgPath(aPath) else ""
              val strokeAttr =
                if (el.strokeWidthDp > 0f) {
                  val dash =
                    when (el.strokeStyle) {
                      StrokeStyle.SOLID -> ""
                      StrokeStyle.DASHED -> """ stroke-dasharray="22 14""""
                      StrokeStyle.SHORT_DASHED -> """ stroke-dasharray="10 8""""
                      StrokeStyle.DOTTED -> """ stroke-dasharray="4 10" stroke-linecap="round""""
                    }
                  """ stroke="${escapeXml(el.strokeColorHex)}" stroke-width="${el.strokeWidthDp * 2}"$dash"""
                } else ""
              if (d.isNotEmpty()) {
                sb.append("""<path d="$d" fill="${escapeXml(el.fillColorHex)}" fill-rule="evenodd"$strokeAttr/>""")
              } else {
                sb.append("""<rect width="${el.width}" height="${el.height}" rx="${el.cornerRadiusDp}" fill="${escapeXml(el.fillColorHex)}"$strokeAttr/>""")
              }
            }
          }
          if (el.labelText.isNotBlank()) {
            sb.append("""<text x="${el.width / 2f}" y="${el.height / 2f}" text-anchor="middle" dominant-baseline="middle" fill="${escapeXml(el.labelColorHex)}" font-size="${el.labelFontSizeSp}">${escapeXml(el.labelText)}</text>""")
          }
        }
        is TextElement -> {
          val sx = kotlin.math.abs(el.stretchX).coerceIn(0.15f, 8f)
          val sy = kotlin.math.abs(el.stretchY).coerceIn(0.15f, 8f)
          val hasStretch = kotlin.math.abs(sx - 1f) > 0.001f || kotlin.math.abs(sy - 1f) > 0.001f
          val renderEl = if (hasStretch) el.copy(width = el.width / sx, height = el.height / sy, stretchX = 1f, stretchY = 1f) else el
          if (hasStretch) {
            sb.append("""<g transform="translate(${el.width / 2f} ${el.height / 2f}) scale($sx $sy) translate(${-renderEl.width / 2f} ${-renderEl.height / 2f})">""")
          }
          if (!renderEl.backgroundColorHex.isNullOrBlank()) {
            sb.append("""<rect width="${renderEl.width}" height="${renderEl.height}" rx="${renderEl.backgroundCornerRadiusDp}" fill="${escapeXml(renderEl.backgroundColorHex)}"/>""")
          }
          val tx =
            when (renderEl.textAlign) {
              CanvasTextAlign.LEFT, CanvasTextAlign.JUSTIFY -> if (!renderEl.backgroundColorHex.isNullOrBlank()) 12f else 0f
              CanvasTextAlign.CENTER -> renderEl.width / 2f
              CanvasTextAlign.RIGHT -> if (!renderEl.backgroundColorHex.isNullOrBlank()) renderEl.width - 12f else renderEl.width
            }
          val anchor =
            when (renderEl.textAlign) {
              CanvasTextAlign.LEFT, CanvasTextAlign.JUSTIFY -> "start"
              CanvasTextAlign.CENTER -> "middle"
              CanvasTextAlign.RIGHT -> "end"
            }
          val strokeAttr =
            if (!renderEl.strokeColorHex.isNullOrBlank() && renderEl.strokeWidthDp > 0f) {
              """ stroke="${escapeXml(renderEl.strokeColorHex)}" stroke-width="${renderEl.strokeWidthDp * 2f}" paint-order="stroke fill""""
            } else ""
          sb.append(
            """<text x="$tx" y="${renderEl.fontSizeSp}" text-anchor="$anchor" fill="${escapeXml(renderEl.colorHex)}"$strokeAttr font-size="${renderEl.fontSizeSp}" font-weight="${if (renderEl.isBold) "bold" else "normal"}">${escapeXml(renderEl.formattedDisplayText())}</text>"""
          )
          if (hasStretch) {
            sb.append("</g>")
          }
        }
        is ImageElement -> {
          val bytes =
            try {
              File(el.localFilePath).takeIf { it.exists() }?.readBytes()
            } catch (_: Exception) {
              null
            }
          if (bytes != null) {
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            val cm = el.clipMask
            if (cm != null) {
              val clipId = "clip_${el.id.replace(Regex("[^A-Za-z0-9_]"), "")}"
              val sx = el.width / 1000f
              val sy = el.height / 1000f
              val cx = (cm.contentOffsetXFrac + cm.contentWidthFrac / 2f) * el.width
              val cy = (cm.contentOffsetYFrac + cm.contentHeightFrac / 2f) * el.height
              val cw = el.width * cm.contentWidthFrac
              val ch = el.height * cm.contentHeightFrac
              val fx = if (cm.contentFlipX) -1f else 1f
              val fy = if (cm.contentFlipY) -1f else 1f
              sb.append("""<defs><clipPath id="$clipId"><path d="${escapeXml(cm.svgPathNormalized)}" clip-rule="evenodd" transform="scale($sx $sy)"/></clipPath></defs>""")
              sb.append("""<g clip-path="url(#$clipId)">""")
              sb.append("""<g transform="translate($cx $cy) rotate(${cm.contentRotationDeg}) scale($fx $fy) translate(${-cw / 2f} ${-ch / 2f})">""")
              sb.append("""<image href="data:image/png;base64,$b64" width="$cw" height="$ch" preserveAspectRatio="xMidYMid slice"/>""")
              sb.append("</g></g>")
            } else {
              sb.append("""<image href="data:image/png;base64,$b64" width="${el.width}" height="${el.height}" preserveAspectRatio="xMidYMid slice"/>""")
            }
          }
        }
        is DrawStrokeElement -> {
          if (el.points.isNotEmpty()) {
            val d =
              el.points.mapIndexed { idx, p ->
                val cmd = if (idx == 0) "M" else "L"
                "$cmd${p.xFraction * el.width} ${p.yFraction * el.height}"
              }.joinToString(" ")
            sb.append("""<path d="$d" fill="none" stroke="${escapeXml(el.colorHex)}" stroke-width="${el.strokeWidthPx}" stroke-linecap="round" stroke-linejoin="round"/>""")
          }
        }
        is TableElement -> {
          sb.append("""<rect width="${el.width}" height="${el.height}" fill="${escapeXml(el.fillColorHex)}" stroke="${escapeXml(el.borderColorHex)}" stroke-width="${el.borderWidthDp * 2}"/>""")
        }
        is VectorPathElement -> {
          val compoundD = el.compoundSvgPath
          if (!compoundD.isNullOrBlank()) {
            val fillAttr = if (el.isClosed && !el.fillColorHex.isNullOrBlank()) escapeXml(el.fillColorHex) else "none"
            val sx = el.width / 1000f
            val sy = el.height / 1000f
            sb.append("""<g transform="scale($sx $sy)"><path d="${escapeXml(compoundD)}" fill="$fillAttr" fill-rule="evenodd" stroke="${escapeXml(el.strokeColorHex)}" stroke-width="${el.strokeWidthDp * 2}" stroke-linecap="round" stroke-linejoin="round"/></g>""")
          } else if (el.nodes.isNotEmpty()) {
            val fillAttr = if (el.isClosed && !el.fillColorHex.isNullOrBlank()) escapeXml(el.fillColorHex) else "none"
            val d = buildSvgVectorPath(el.nodes, el.isClosed, el.width, el.height)
            val ribbon =
              if (el.widthProfile.isNotEmpty() && el.strokeWidthDp > 0f) {
                VariableWidthHelper.buildRibbonAndroidPath(
                  nodes = el.nodes,
                  isClosed = el.isClosed,
                  width = el.width,
                  height = el.height,
                  baseStrokeWidthPx = el.strokeWidthDp * 2f,
                  profile = el.widthProfile,
                )
              } else null
            if (ribbon != null) {
              if (el.isClosed && !el.fillColorHex.isNullOrBlank()) {
                sb.append("""<path d="$d" fill="$fillAttr" stroke="none"/>""")
              }
              val ribbonD = androidPathToSvgPath(ribbon)
              sb.append("""<path d="$ribbonD" fill="${escapeXml(el.strokeColorHex)}" fill-rule="evenodd" stroke="none"/>""")
            } else {
              sb.append("""<path d="$d" fill="$fillAttr" stroke="${escapeXml(el.strokeColorHex)}" stroke-width="${el.strokeWidthDp * 2}" stroke-linecap="round" stroke-linejoin="round"/>""")
            }
          }
        }
        is VectorIconElement -> {
          sb.append(buildVectorIconSvgInner(el, ::escapeXml))
        }
        is ClipGroupElement -> {
          val clipId = "clip_${el.id.replace(Regex("[^A-Za-z0-9_]"), "")}"
          val sx = el.width / 1000f
          val sy = el.height / 1000f
          sb.append("""<defs><clipPath id="$clipId"><path d="${escapeXml(el.svgPathNormalized)}" clip-rule="evenodd" transform="scale($sx $sy)"/></clipPath></defs>""")
          sb.append("""<g clip-path="url(#$clipId)">""")
          ClipGroupHelper.scaledChildren(el).filter { it.isVisible }.forEach { child ->
            appendSvgElement(sb, child)
          }
          sb.append("</g>")
          if (el.maskStrokeWidthDp > 0f && !el.maskStrokeColorHex.isNullOrBlank()) {
            sb.append("""<g transform="scale($sx $sy)"><path d="${escapeXml(el.svgPathNormalized)}" fill="none" stroke="${escapeXml(el.maskStrokeColorHex)}" stroke-width="${el.maskStrokeWidthDp * 2f}" stroke-linejoin="round"/></g>""")
          }
        }
      }
      sb.append("</g>")
  }

  private fun escapeXml(s: String): String =
    s.replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")

  fun renderPageToBitmap(
    context: Context,
    page: DesignPage,
    artboardWidth: Int,
    artboardHeight: Int,
    outputWidth: Int = artboardWidth,
    outputHeight: Int = artboardHeight,
    transparentBackground: Boolean = false,
  ): Bitmap {
    val bitmap = Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888)
    val hasCustomPsModes =
      page.elements.any { it.isVisible && PhotoshopBlendEngine.isCustomPhotoshopMode(it.blendMode) }
    if (!hasCustomPsModes) {
      val canvas = Canvas(bitmap)
      renderPageToCanvas(
        context = context,
        page = page,
        canvas = canvas,
        artboardWidth = artboardWidth,
        artboardHeight = artboardHeight,
        outputWidth = outputWidth,
        outputHeight = outputHeight,
        transparentBackground = transparentBackground,
      )
      return bitmap
    }

    val scaleX = outputWidth.toFloat() / artboardWidth.coerceAtLeast(1).toFloat()
    val scaleY = outputHeight.toFloat() / artboardHeight.coerceAtLeast(1).toFloat()
    val dstCanvas = Canvas(bitmap)
    if (!transparentBackground) {
      val bgPaint = Paint().apply {
        style = Paint.Style.FILL
        color = safeParseColorInt(page.backgroundColorHex, android.graphics.Color.WHITE)
      }
      dstCanvas.drawRect(0f, 0f, outputWidth.toFloat(), outputHeight.toFloat(), bgPaint)
    }

    var tempSrc: Bitmap? = null
    try {
      page.elements.filter { it.isVisible }.forEach { element ->
        val useCustom = PhotoshopBlendEngine.isCustomPhotoshopMode(element.blendMode)
        if (useCustom) {
          val src =
            tempSrc?.takeIf { it.width == outputWidth && it.height == outputHeight }
              ?: Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888).also { tempSrc = it }
          src.eraseColor(android.graphics.Color.TRANSPARENT)
          val srcCanvas = Canvas(src)
          srcCanvas.withSave {
            scale(scaleX, scaleY)
            drawSingleElementTransformed(context, this, element, skipBlendSaveLayer = true)
          }
          PhotoshopBlendEngine.compositeInPlace(
            dst = bitmap,
            src = src,
            mode = element.blendMode,
            layerOpacity = 1f,
          )
        } else {
          dstCanvas.withSave {
            scale(scaleX, scaleY)
            drawSingleElementTransformed(context, this, element, skipBlendSaveLayer = false)
          }
        }
      }
    } finally {
      tempSrc?.recycle()
    }
    return bitmap
  }

  /**
   * Renders the full pasteboard union (artboard + elements extending outside the artboard)
   * without clipping to artboard bounds so the Eyedropper can accurately sample pixels from
   * images, shapes, text, strokes, and gradients placed outside the artboard.
   */
  fun renderPagePasteboardToBitmap(
    context: Context,
    page: DesignPage,
    artboardWidth: Int,
    artboardHeight: Int,
    worldMinX: Float,
    worldMinY: Float,
    worldWidth: Float,
    worldHeight: Float,
    outputWidth: Int,
    outputHeight: Int,
    pasteboardBackgroundColorInt: Int,
  ): Bitmap {
    val safeOutW = outputWidth.coerceAtLeast(1)
    val safeOutH = outputHeight.coerceAtLeast(1)
    val safeWorldW = worldWidth.coerceAtLeast(1f)
    val safeWorldH = worldHeight.coerceAtLeast(1f)
    val bitmap = Bitmap.createBitmap(safeOutW, safeOutH, Bitmap.Config.ARGB_8888)
    val scaleX = safeOutW.toFloat() / safeWorldW
    val scaleY = safeOutH.toFloat() / safeWorldH
    val dstCanvas = Canvas(bitmap)
    dstCanvas.drawColor(pasteboardBackgroundColorInt)

    val artBgPaint = Paint().apply {
      style = Paint.Style.FILL
      color = safeParseColorInt(page.backgroundColorHex, android.graphics.Color.WHITE)
    }
    dstCanvas.withSave {
      scale(scaleX, scaleY)
      translate(-worldMinX, -worldMinY)
      drawRect(0f, 0f, artboardWidth.toFloat(), artboardHeight.toFloat(), artBgPaint)
    }

    val hasCustomPsModes =
      page.elements.any { it.isVisible && PhotoshopBlendEngine.isCustomPhotoshopMode(it.blendMode) }
    var tempSrc: Bitmap? = null
    try {
      page.elements.filter { it.isVisible }.forEach { element ->
        val useCustom = hasCustomPsModes && PhotoshopBlendEngine.isCustomPhotoshopMode(element.blendMode)
        if (useCustom) {
          val src =
            tempSrc?.takeIf { it.width == safeOutW && it.height == safeOutH }
              ?: Bitmap.createBitmap(safeOutW, safeOutH, Bitmap.Config.ARGB_8888).also { tempSrc = it }
          src.eraseColor(android.graphics.Color.TRANSPARENT)
          val srcCanvas = Canvas(src)
          srcCanvas.withSave {
            scale(scaleX, scaleY)
            translate(-worldMinX, -worldMinY)
            drawSingleElementTransformed(context, this, element, skipBlendSaveLayer = true)
          }
          PhotoshopBlendEngine.compositeInPlace(
            dst = bitmap,
            src = src,
            mode = element.blendMode,
            layerOpacity = 1f,
          )
        } else {
          dstCanvas.withSave {
            scale(scaleX, scaleY)
            translate(-worldMinX, -worldMinY)
            drawSingleElementTransformed(context, this, element, skipBlendSaveLayer = false)
          }
        }
      }
    } finally {
      tempSrc?.recycle()
    }
    return bitmap
  }

  private fun drawSingleElementTransformed(
    context: Context,
    canvas: Canvas,
    element: CanvasElement,
    skipBlendSaveLayer: Boolean,
  ) {
    canvas.withSave {
      val cx = element.x + element.width / 2f
      val cy = element.y + element.height / 2f
      rotate(element.rotationDeg, cx, cy)
      if (element.flipX || element.flipY) {
        scale(if (element.flipX) -1f else 1f, if (element.flipY) -1f else 1f, cx, cy)
      }
      translate(element.x, element.y)

      val blendLayerId =
        if (!skipBlendSaveLayer && element.blendMode != ElementBlendMode.NORMAL) {
          val layerPaint = Paint().applyBlendMode(element.blendMode)
          saveLayer(0f, 0f, element.width, element.height, layerPaint)
        } else {
          -1
        }

      when (element) {
        is ShapeElement -> drawShape(context, this, element)
        is ImageElement -> drawImage(this, element)
        is TextElement -> drawText(context, this, element)
        is DrawStrokeElement -> drawStroke(this, element)
        is TableElement -> drawTable(this, element)
        is VectorPathElement -> drawVectorPath(this, element)
        is VectorIconElement -> drawVectorIconToAndroidCanvas(this, element)
        is ClipGroupElement -> drawClipGroup(context, this, element)
      }

      if (blendLayerId != -1) {
        restoreToCount(blendLayerId)
      }
    }
  }

  private fun drawClipGroup(context: Context, canvas: Canvas, el: ClipGroupElement) {
    val raw = VectorIconPathCache.androidPathFor(el.svgPathNormalized)
    val matrix = android.graphics.Matrix().apply {
      setScale(el.width.coerceAtLeast(1f) / 1000f, el.height.coerceAtLeast(1f) / 1000f)
    }
    val maskPath = Path(raw).apply {
      transform(matrix)
      fillType = Path.FillType.EVEN_ODD
    }
    val alphaInt = (el.opacity * 255).toInt().coerceIn(0, 255)
    val groupLayerId =
      if (alphaInt < 255) {
        val alphaPaint = Paint().apply { alpha = alphaInt }
        canvas.saveLayer(0f, 0f, el.width, el.height, alphaPaint)
      } else -1
    canvas.withSave {
      clipPath(maskPath)
      val children = ClipGroupHelper.scaledChildren(el)
      for (child in children) {
        if (child.isVisible) {
          drawSingleElementTransformed(context, this, child, skipBlendSaveLayer = false)
        }
      }
    }
    if (el.maskStrokeWidthDp > 0f && !el.maskStrokeColorHex.isNullOrBlank()) {
      val sp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = el.maskStrokeWidthDp * 2f
        strokeJoin = Paint.Join.ROUND
        color = safeParseColorInt(el.maskStrokeColorHex, android.graphics.Color.BLACK)
      }
      canvas.drawPath(maskPath, sp)
    }
    if (groupLayerId != -1) {
      canvas.restoreToCount(groupLayerId)
    }
  }

  fun renderPageToCanvas(
    context: Context,
    page: DesignPage,
    canvas: Canvas,
    artboardWidth: Int,
    artboardHeight: Int,
    outputWidth: Int = artboardWidth,
    outputHeight: Int = artboardHeight,
    transparentBackground: Boolean = false,
  ) {
    val scaleX = outputWidth.toFloat() / artboardWidth.coerceAtLeast(1).toFloat()
    val scaleY = outputHeight.toFloat() / artboardHeight.coerceAtLeast(1).toFloat()
    canvas.withSave {
      scale(scaleX, scaleY)
      if (!transparentBackground) {
        val bgPaint = Paint().apply {
          style = Paint.Style.FILL
          color = safeParseColorInt(page.backgroundColorHex, android.graphics.Color.WHITE)
        }
        drawRect(0f, 0f, artboardWidth.toFloat(), artboardHeight.toFloat(), bgPaint)
      }
      page.elements.filter { it.isVisible }.forEach { element ->
        drawSingleElementTransformed(context, this, element, skipBlendSaveLayer = false)
      }
    }
  }

  private fun decodeBoundedBitmap(path: String, maxDim: Int = 4096): Bitmap? {
    val file = File(path)
    if (!file.exists()) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while ((bounds.outWidth / sample) > maxDim || (bounds.outHeight / sample) > maxDim) {
      sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeFile(file.absolutePath, opts)
  }

  private fun renderExportBitmapWithQuality(
    context: Context,
    page: DesignPage,
    artboardWidth: Int,
    artboardHeight: Int,
    outputWidth: Int,
    outputHeight: Int,
    transparentBackground: Boolean,
    supersample: Boolean,
  ): Bitmap {
    val outPixels = outputWidth.toLong() * outputHeight.toLong()
    val canSupersample =
      supersample && outPixels <= 2_500_000L && outputWidth * 2 <= 4096 && outputHeight * 2 <= 4096
    if (canSupersample) {
      try {
        val hiRes =
          renderPageToBitmap(
            context = context,
            page = page,
            artboardWidth = artboardWidth,
            artboardHeight = artboardHeight,
            outputWidth = outputWidth * 2,
            outputHeight = outputHeight * 2,
            transparentBackground = transparentBackground,
          )
        return try {
          Bitmap.createScaledBitmap(hiRes, outputWidth, outputHeight, true)
        } finally {
          if (!hiRes.isRecycled) hiRes.recycle()
        }
      } catch (_: OutOfMemoryError) {
        // Fall through to direct resolution render
      }
    }
    return renderPageToBitmap(
      context = context,
      page = page,
      artboardWidth = artboardWidth,
      artboardHeight = artboardHeight,
      outputWidth = outputWidth,
      outputHeight = outputHeight,
      transparentBackground = transparentBackground,
    )
  }

  private fun drawImage(canvas: Canvas, imgEl: ImageElement) {
    val bmp = decodeBoundedBitmap(imgEl.localFilePath)
    val cm = imgEl.clipMask
    val alphaInt = (imgEl.opacity * 255).toInt().coerceIn(0, 255)
    val fallbackFill = safeParseColorInt(imgEl.borderColorHex, android.graphics.Color.BLACK)
    val hasEffect = imgEl.effect != ElementEffect.NONE
    val effectAdapter =
      if (hasEffect) {
        ShapeElement(
          id = imgEl.id,
          shapeKind = ShapeKind.RECTANGLE,
          fillColorHex = imgEl.borderColorHex.ifBlank { "#0F172A" },
          effect = imgEl.effect,
          effectDirectionDeg = imgEl.effectDirectionDeg,
          effectOffset = imgEl.effectOffset,
          effectBlur = imgEl.effectBlur,
          effectTransparency = imgEl.effectTransparency,
          effectIntensity = imgEl.effectIntensity,
          effectColorHex = imgEl.effectColorHex,
          effectSecondaryColorHex = imgEl.effectSecondaryColorHex,
        )
      } else {
        null
      }

    if (cm != null) {
      val maskPath =
        Path(com.example.ai.SvgPathParser.parse(cm.svgPathNormalized)).apply {
          transform(android.graphics.Matrix().apply { setScale(imgEl.width / 1000f, imgEl.height / 1000f) })
          fillType = Path.FillType.EVEN_ODD
        }
      if (effectAdapter != null) {
        drawExportShapeEffectsBehind(
          canvas = canvas,
          shape = effectAdapter,
          path = maskPath,
          baseFill = fallbackFill,
          w = imgEl.width,
          h = imgEl.height,
          alphaInt = alphaInt,
        )
      }
      canvas.withSave {
        clipPath(maskPath)
        val cw = (imgEl.width * cm.contentWidthFrac).coerceAtLeast(1f)
        val ch = (imgEl.height * cm.contentHeightFrac).coerceAtLeast(1f)
        val cx = (cm.contentOffsetXFrac + cm.contentWidthFrac / 2f) * imgEl.width
        val cy = (cm.contentOffsetYFrac + cm.contentHeightFrac / 2f) * imgEl.height
        translate(cx, cy)
        if (cm.contentRotationDeg != 0f) rotate(cm.contentRotationDeg)
        if (cm.contentFlipX || cm.contentFlipY) scale(if (cm.contentFlipX) -1f else 1f, if (cm.contentFlipY) -1f else 1f)
        translate(-cw / 2f, -ch / 2f)
        val dst = RectF(0f, 0f, cw, ch)
        if (bmp != null) {
          val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).apply {
            alpha = alphaInt
          }
          val srcRect =
            if (bmp.width > 0 && bmp.height > 0 && cw > 0f && ch > 0f) {
              val bmpAspect = bmp.width.toFloat() / bmp.height.toFloat()
              val dstAspect = cw / ch
              if (bmpAspect > dstAspect) {
                val cropW = (bmp.height * dstAspect).toInt().coerceIn(1, bmp.width)
                val left = (bmp.width - cropW) / 2
                Rect(left, 0, left + cropW, bmp.height)
              } else {
                val cropH = (bmp.width / dstAspect).toInt().coerceIn(1, bmp.height)
                val top = (bmp.height - cropH) / 2
                Rect(0, top, bmp.width, top + cropH)
              }
            } else null
          drawBitmap(bmp, srcRect, dst, paint)
          bmp.recycle()
        } else {
          drawColor(0xFFE2E8F0.toInt())
        }
      }
      if (effectAdapter != null) {
        drawExportShapeEffectsOverlay(canvas, effectAdapter, maskPath, imgEl.width, imgEl.height, alphaInt)
      }
      if (cm.maskStrokeWidthDp > 0f && !cm.maskStrokeColorHex.isNullOrBlank()) {
        val bp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
          style = Paint.Style.STROKE
          strokeWidth = cm.maskStrokeWidthDp * 2f
          color = safeParseColorInt(cm.maskStrokeColorHex, android.graphics.Color.BLACK)
          alpha = alphaInt
        }
        canvas.drawPath(maskPath, bp)
      }
      return
    }

    val rect = RectF(0f, 0f, imgEl.width, imgEl.height)
    val r = imgEl.cornerRadiusDp.coerceIn(0f, min(imgEl.width, imgEl.height) / 2f)
    val hasRounding = r > 0.25f
    val outlinePath =
      Path().apply {
        if (hasRounding) addRoundRect(rect, r, r, Path.Direction.CW)
        else addRect(rect, Path.Direction.CW)
      }
    val srcRect =
      if (bmp != null && bmp.width > 0 && bmp.height > 0 && imgEl.width > 0f && imgEl.height > 0f) {
        val bmpAspect = bmp.width.toFloat() / bmp.height.toFloat()
        val dstAspect = imgEl.width / imgEl.height
        if (bmpAspect > dstAspect) {
          val cropW = (bmp.height * dstAspect).toInt().coerceIn(1, bmp.width)
          val left = (bmp.width - cropW) / 2
          Rect(left, 0, left + cropW, bmp.height)
        } else {
          val cropH = (bmp.width / dstAspect).toInt().coerceIn(1, bmp.height)
          val top = (bmp.height - cropH) / 2
          Rect(0, top, bmp.width, top + cropH)
        }
      } else null

    if (effectAdapter != null) {
      val alphaMask =
        if (bmp != null && bmp.hasAlpha()) {
          var foundTransparent = false
          val stepX = (bmp.width / 24).coerceAtLeast(1)
          val stepY = (bmp.height / 24).coerceAtLeast(1)
          outer@ for (y in 0 until bmp.height step stepY) {
            for (x in 0 until bmp.width step stepX) {
              if (android.graphics.Color.alpha(bmp.getPixel(x, y)) < 245) {
                foundTransparent = true
                break@outer
              }
            }
          }
          if (foundTransparent) bmp.extractAlpha() else null
        } else {
          null
        }
      if (alphaMask != null) {
        drawExportImageAlphaEffectsBehind(canvas, effectAdapter, alphaMask, srcRect, rect, fallbackFill, alphaInt)
        alphaMask.recycle()
      } else {
        drawExportShapeEffectsBehind(
          canvas = canvas,
          shape = effectAdapter,
          path = outlinePath,
          baseFill = fallbackFill,
          w = imgEl.width,
          h = imgEl.height,
          alphaInt = alphaInt,
        )
      }
    }

    canvas.withSave {
      if (hasRounding) {
        clipPath(outlinePath)
      }
      if (bmp != null) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).apply {
          alpha = alphaInt
        }
        drawBitmap(bmp, srcRect, rect, paint)
        bmp.recycle()
      } else {
        drawColor(0xFFE2E8F0.toInt())
      }
    }
    if (effectAdapter != null) {
      drawExportShapeEffectsOverlay(canvas, effectAdapter, outlinePath, imgEl.width, imgEl.height, alphaInt)
    }
    if (imgEl.borderWidthDp > 0f) {
      val bp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = imgEl.borderWidthDp
        color = safeParseColorInt(imgEl.borderColorHex, android.graphics.Color.BLACK)
        alpha = alphaInt
      }
      if (hasRounding) {
        canvas.drawRoundRect(rect, r, r, bp)
      } else {
        canvas.drawRect(rect, bp)
      }
    }
  }

  private fun drawExportImageAlphaEffectsBehind(
    canvas: Canvas,
    shape: ShapeElement,
    alphaMask: Bitmap,
    srcRect: Rect?,
    dstRect: RectF,
    baseFill: Int,
    alphaInt: Int,
  ) {
    val minDim = min(dstRect.width(), dstRect.height()).coerceAtLeast(1f)
    val rad = Math.toRadians((-shape.effectDirectionDeg).toDouble())
    fun drawAlpha(colorInt: Int, blurPx: Float, dx: Float = 0f, dy: Float = 0f, expandPx: Float = 0f) {
      val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = colorInt
        alpha = ((android.graphics.Color.alpha(colorInt) / 255f) * alphaInt).toInt().coerceIn(0, 255)
        if (blurPx >= 0.8f) maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL)
      }
      canvas.withSave {
        translate(dx, dy)
        val pad = expandPx * 0.5f
        val target =
          if (pad > 0.5f) RectF(dstRect.left - pad, dstRect.top - pad, dstRect.right + pad, dstRect.bottom + pad)
          else dstRect
        drawBitmap(alphaMask, srcRect, target, p)
      }
    }
    fun colorWithAlpha(c: Int, a: Float): Int {
      val ai = (a.coerceIn(0f, 1f) * 255).toInt()
      return android.graphics.Color.argb(ai, android.graphics.Color.red(c), android.graphics.Color.green(c), android.graphics.Color.blue(c))
    }

    when (shape.effect) {
      ElementEffect.NONE -> Unit
      ElementEffect.DROP_SHADOW -> {
        val dist = (shape.effectOffset / 100f) * minDim * 0.28f
        drawAlpha(
          colorWithAlpha(safeParseColorInt(shape.effectColorHex, android.graphics.Color.BLACK), shape.effectTransparency / 100f),
          (shape.effectBlur / 100f) * minDim * 0.20f,
          (cos(rad) * dist).toFloat(),
          (sin(rad) * dist).toFloat(),
        )
      }
      ElementEffect.GLOW -> {
        val intensity = (shape.effectIntensity / 100f).coerceIn(0.05f, 1f)
        drawAlpha(
          colorWithAlpha(safeParseColorInt(shape.effectColorHex, android.graphics.Color.BLACK), 0.35f + intensity * 0.45f),
          (intensity * minDim * 0.24f).coerceAtLeast(2f),
          expandPx = intensity * minDim * 0.08f,
        )
      }
      ElementEffect.ECHO -> {
        val dist = (shape.effectOffset / 100f) * minDim * 0.30f
        val dx = (cos(rad) * dist).toFloat()
        val dy = (sin(rad) * dist).toFloat()
        val baseC = safeParseColorInt(shape.effectColorHex, baseFill)
        drawAlpha(colorWithAlpha(baseC, 0.25f), 0f, dx * 2f, dy * 2f)
        drawAlpha(colorWithAlpha(baseC, 0.55f), 0f, dx, dy)
      }
      ElementEffect.GLITCH -> {
        val dist = (shape.effectOffset / 100f) * minDim * 0.26f
        val dx = (cos(rad) * dist).toFloat()
        val dy = (sin(rad) * dist).toFloat()
        drawAlpha(colorWithAlpha(safeParseColorInt(shape.effectSecondaryColorHex, 0xFF00FFFF.toInt()), 0.88f), 0f, -dx, -dy)
        drawAlpha(colorWithAlpha(safeParseColorInt(shape.effectColorHex, 0xFFFF00FF.toInt()), 0.88f), 0f, dx, dy)
      }
      ElementEffect.NEON ->
        drawAlpha(colorWithAlpha(safeParseColorInt(shape.effectColorHex, 0xFFEC4899.toInt()), 0.72f), minDim * 0.16f, expandPx = minDim * 0.06f)
      ElementEffect.RADIOACTIVE -> {
        val c = if (shape.effectColorHex != "#000000") safeParseColorInt(shape.effectColorHex, 0xFFA3E635.toInt()) else 0xFFA3E635.toInt()
        drawAlpha(colorWithAlpha(c, 0.85f), minDim * 0.18f, expandPx = minDim * 0.08f)
      }
      ElementEffect.RETRO -> {
        drawAlpha(colorWithAlpha(0xFFEF4444.toInt(), 0.85f), 0f, minDim * 0.13f, minDim * 0.13f)
        drawAlpha(colorWithAlpha(0xFFF59E0B.toInt(), 0.90f), 0f, minDim * 0.065f, minDim * 0.065f)
      }
      ElementEffect.MIDNIGHT -> {
        val c = if (shape.effectColorHex != "#000000") safeParseColorInt(shape.effectColorHex, 0xFF312E81.toInt()) else 0xFF312E81.toInt()
        drawAlpha(colorWithAlpha(c, 0.82f), minDim * 0.16f, minDim * 0.03f, minDim * 0.05f, expandPx = minDim * 0.04f)
      }
      ElementEffect.MALIBU -> {
        val s = minDim * 0.055f
        drawAlpha(colorWithAlpha(0xFF2DD4BF.toInt(), 0.72f), minDim * 0.08f, -s, -s)
        drawAlpha(colorWithAlpha(0xFFFB7185.toInt(), 0.72f), minDim * 0.08f, s, s)
      }
      ElementEffect.CHROMA -> {
        val s = minDim * 0.055f
        drawAlpha(colorWithAlpha(0xFF06B6D4.toInt(), 0.82f), 0f, -s, -s * 0.4f)
        drawAlpha(colorWithAlpha(0xFFFACC15.toInt(), 0.78f), 0f, 0f, s * 0.7f)
        drawAlpha(colorWithAlpha(0xFFEC4899.toInt(), 0.82f), 0f, s, -s * 0.4f)
      }
      ElementEffect.DIGITAL -> {
        val s = minDim * 0.06f
        drawAlpha(colorWithAlpha(0xFF22D3EE.toInt(), 0.88f), 0f, -s, 0f)
        drawAlpha(colorWithAlpha(0xFF8B5CF6.toInt(), 0.88f), 0f, s, s * 0.6f)
      }
      ElementEffect.AURA -> {
        drawAlpha(colorWithAlpha(0xFFA855F7.toInt(), 0.55f), minDim * 0.22f, -minDim * 0.03f, -minDim * 0.03f, expandPx = minDim * 0.07f)
        drawAlpha(colorWithAlpha(0xFF38BDF8.toInt(), 0.52f), minDim * 0.18f, minDim * 0.03f, minDim * 0.03f, expandPx = minDim * 0.05f)
      }
      ElementEffect.VHS -> {
        val sx = minDim * 0.075f
        val sy = minDim * 0.025f
        drawAlpha(colorWithAlpha(0xFFF43F5E.toInt(), 0.86f), 0f, -sx, sy)
        drawAlpha(colorWithAlpha(0xFF22D3EE.toInt(), 0.86f), 0f, sx, -sy)
      }
      ElementEffect.SUNSET -> {
        drawAlpha(colorWithAlpha(0xFF9333EA.toInt(), 0.55f), minDim * 0.18f, minDim * 0.04f, minDim * 0.07f)
        drawAlpha(colorWithAlpha(0xFFF43F5E.toInt(), 0.65f), minDim * 0.12f, minDim * 0.02f, minDim * 0.03f)
        drawAlpha(colorWithAlpha(0xFFF59E0B.toInt(), 0.72f), minDim * 0.08f, -minDim * 0.02f, -minDim * 0.02f)
      }
      ElementEffect.METALLIC ->
        drawAlpha(colorWithAlpha(android.graphics.Color.BLACK, 0.32f), minDim * 0.10f, minDim * 0.03f, minDim * 0.05f)
      ElementEffect.LASER -> {
        val c = if (shape.effectColorHex != "#000000") safeParseColorInt(shape.effectColorHex, 0xFFEC4899.toInt()) else 0xFFEC4899.toInt()
        drawAlpha(colorWithAlpha(c, 0.90f), minDim * 0.20f, expandPx = minDim * 0.08f)
      }
      else ->
        drawAlpha(colorWithAlpha(android.graphics.Color.BLACK, 0.22f), minDim * 0.08f, minDim * 0.03f, minDim * 0.04f)
    }
  }

  private fun drawShape(context: Context, canvas: Canvas, shape: ShapeElement) {
    val alphaInt = (shape.opacity * 255).toInt().coerceIn(0, 255)
    val w = shape.width
    val h = shape.height
    val baseFill =
      if (shape.isFrame) 0xFFDBEAFE.toInt()
      else safeParseColorInt(shape.fillColorHex, 0xFFCBD5E1.toInt())
    val fillPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = baseFill
        alpha = alphaInt
        shader =
          buildExportGradientShader(
            baseHex = shape.fillColorHex,
            endHex = shape.gradientHexEnd,
            stopsHex = shape.gradientStopsHex,
            angleDeg = shape.gradientAngleDeg,
            isRadial = GradientHelper.isRadialType(shape.gradientType, shape.isRadialGradient),
            w = w,
            h = h,
            fallback = baseFill,
            stops = shape.gradientStops,
            vector = shape.gradientVector,
          )
      }
    val effectiveStrokeStyle =
      when (shape.shapeKind) {
        ShapeKind.DASHED_LINE -> StrokeStyle.DASHED
        ShapeKind.DOTTED_LINE -> StrokeStyle.DOTTED
        else -> shape.strokeStyle
      }
    val dashEffect =
      when (effectiveStrokeStyle) {
        StrokeStyle.SOLID -> null
        StrokeStyle.DASHED -> DashPathEffect(floatArrayOf(22f, 14f), 0f)
        StrokeStyle.SHORT_DASHED -> DashPathEffect(floatArrayOf(10f, 8f), 0f)
        StrokeStyle.DOTTED -> DashPathEffect(floatArrayOf(6f, 12f), 0f)
      }
    val strokePaint =
      if (shape.strokeWidthDp > 0f) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
          style = Paint.Style.STROKE
          strokeWidth = shape.strokeWidthDp * 2f
          strokeCap = if (effectiveStrokeStyle == StrokeStyle.DOTTED) Paint.Cap.ROUND else Paint.Cap.BUTT
          strokeJoin = Paint.Join.ROUND
          color = safeParseColorInt(shape.strokeColorHex, android.graphics.Color.BLACK)
          alpha = alphaInt
          pathEffect = dashEffect
        }
      } else null

    val rect = RectF(0f, 0f, w, h)
    val shapePath: Path? = buildAndroidShapePath(shape, w, h)

    val frameBmp = shape.frameImagePath?.let { p -> decodeBoundedBitmap(p) }
    if (shape.isFrame && frameBmp != null && shapePath != null) {
      drawExportShapeEffectsBehind(canvas, shape, shapePath, baseFill, w, h, alphaInt)
      canvas.withSave {
        clipPath(shapePath)
        drawBitmap(frameBmp, null, rect, Paint(Paint.ANTI_ALIAS_FLAG).apply { alpha = alphaInt })
        frameBmp.recycle()
      }
      strokePaint?.let { canvas.drawPath(shapePath, it) }
    } else if (shapePath != null && shape.shapeKind.isStrokeOnlyLineTool) {
      if (shape.strokeWidthDp > 0.01f) {
        val linePaint =
          Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = shape.strokeWidthDp * 2f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color =
              if (!shape.fillColorHex.equals("#00000000", true)) baseFill
              else safeParseColorInt(shape.strokeColorHex, android.graphics.Color.BLACK)
            alpha = alphaInt
            pathEffect = dashEffect
          }
        canvas.drawPath(shapePath, linePaint)
      }
    } else if (shapePath != null) {
      drawExportShapeEffectsBehind(canvas, shape, shapePath, baseFill, w, h, alphaInt)
      if (!shape.isFrame && GradientHelper.isFreeType(shape.gradientType) && shape.gradientPoints.isNotEmpty()) {
        drawExportFreeformGradientPath(canvas, shapePath, GradientHelper.resolvePoints(shape.gradientPoints), w, h, baseFill, alphaInt)
      } else {
        canvas.drawPath(shapePath, fillPaint)
      }
      drawExportShapeEffectsOverlay(canvas, shape, shapePath, w, h, alphaInt)
      strokePaint?.let { canvas.drawPath(shapePath, it) }
    } else {
      if (shape.strokeWidthDp > 0.01f) {
        val linePaint =
          Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = shape.strokeWidthDp * 2f
            strokeCap = Paint.Cap.ROUND
            color = baseFill
            alpha = alphaInt
            pathEffect = dashEffect
          }
        canvas.drawLine(0f, h / 2f, w, h / 2f, linePaint)
      }
    }

    if (shape.labelText.isNotBlank()) {
      val baseTf = StudioFonts.resolveAndroidTypeface(context, shape.labelFontFamilyKey)
      val tfStyle =
        when {
          shape.labelIsBold && shape.labelIsItalic -> Typeface.BOLD_ITALIC
          shape.labelIsBold -> Typeface.BOLD
          shape.labelIsItalic -> Typeface.ITALIC
          else -> Typeface.NORMAL
        }
      val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = safeParseColorInt(shape.labelColorHex, android.graphics.Color.BLACK)
        alpha = alphaInt
        textSize = shape.labelFontSizeSp
        typeface = Typeface.create(baseTf, tfStyle)
        isUnderlineText = shape.labelIsUnderline
        isStrikeThruText = shape.labelIsStrikethrough
      }
      val layout =
        StaticLayout.Builder.obtain(shape.labelText, 0, shape.labelText.length, tp, w.toInt().coerceAtLeast(24))
          .setAlignment(Layout.Alignment.ALIGN_CENTER)
          .build()
      canvas.withSave {
        translate(0f, ((h - layout.height) / 2f).coerceAtLeast(0f))
        layout.draw(this)
      }
    }
  }

  private fun drawExportShapeEffectsBehind(
    canvas: Canvas,
    shape: ShapeElement,
    path: Path,
    baseFill: Int,
    w: Float,
    h: Float,
    alphaInt: Int,
  ) {
    if (shape.effect == ElementEffect.NONE) return
    val minDim = min(w, h).coerceAtLeast(1f)
    val rad = Math.toRadians((-shape.effectDirectionDeg).toDouble())
    fun drawBlurred(colorInt: Int, blurPx: Float, dx: Float = 0f, dy: Float = 0f, expandStroke: Float = 0f) {
      val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorInt
        alpha = ((android.graphics.Color.alpha(colorInt) / 255f) * alphaInt).toInt().coerceIn(0, 255)
        if (expandStroke > 0.5f) {
          style = Paint.Style.FILL_AND_STROKE
          strokeWidth = expandStroke
          strokeJoin = Paint.Join.ROUND
        } else {
          style = Paint.Style.FILL
        }
        if (blurPx >= 0.8f) {
          maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL)
        }
      }
      canvas.withSave {
        translate(dx, dy)
        drawPath(path, p)
      }
    }
    fun colorWithAlpha(c: Int, a: Float): Int {
      val ai = (a.coerceIn(0f, 1f) * 255).toInt()
      return android.graphics.Color.argb(ai, android.graphics.Color.red(c), android.graphics.Color.green(c), android.graphics.Color.blue(c))
    }

    when (shape.effect) {
      ElementEffect.DROP_SHADOW -> {
        val dist = (shape.effectOffset / 100f) * minDim * 0.28f
        val dx = (cos(rad) * dist).toFloat()
        val dy = (sin(rad) * dist).toFloat()
        val blurPx = (shape.effectBlur / 100f) * minDim * 0.20f
        val c = colorWithAlpha(safeParseColorInt(shape.effectColorHex, android.graphics.Color.BLACK), shape.effectTransparency / 100f)
        drawBlurred(c, blurPx, dx, dy)
      }
      ElementEffect.GLOW -> {
        val intensity = (shape.effectIntensity / 100f).coerceIn(0.05f, 1f)
        val c = colorWithAlpha(safeParseColorInt(shape.effectColorHex, android.graphics.Color.BLACK), 0.35f + intensity * 0.45f)
        drawBlurred(c, (intensity * minDim * 0.24f).coerceAtLeast(2f), expandStroke = intensity * minDim * 0.08f)
      }
      ElementEffect.ECHO -> {
        val dist = (shape.effectOffset / 100f) * minDim * 0.30f
        val dx = (cos(rad) * dist).toFloat()
        val dy = (sin(rad) * dist).toFloat()
        val baseC = safeParseColorInt(shape.effectColorHex, baseFill)
        drawBlurred(colorWithAlpha(baseC, 0.25f), 0f, dx * 2f, dy * 2f)
        drawBlurred(colorWithAlpha(baseC, 0.55f), 0f, dx, dy)
      }
      ElementEffect.GLITCH -> {
        val dist = (shape.effectOffset / 100f) * minDim * 0.26f
        val dx = (cos(rad) * dist).toFloat()
        val dy = (sin(rad) * dist).toFloat()
        val cA = safeParseColorInt(shape.effectColorHex, 0xFFFF00FF.toInt())
        val cB = safeParseColorInt(shape.effectSecondaryColorHex, 0xFF00FFFF.toInt())
        drawBlurred(colorWithAlpha(cB, 0.88f), 0f, -dx, -dy)
        drawBlurred(colorWithAlpha(cA, 0.88f), 0f, dx, dy)
      }
      ElementEffect.NEON -> {
        val c = safeParseColorInt(shape.effectColorHex, 0xFFEC4899.toInt())
        drawBlurred(colorWithAlpha(c, 0.72f), minDim * 0.16f, expandStroke = minDim * 0.06f)
      }
      ElementEffect.RADIOACTIVE -> {
        val c = if (shape.effectColorHex != "#000000") safeParseColorInt(shape.effectColorHex, 0xFFA3E635.toInt()) else 0xFFA3E635.toInt()
        drawBlurred(colorWithAlpha(c, 0.85f), minDim * 0.18f, expandStroke = minDim * 0.08f)
      }
      ElementEffect.RETRO -> {
        drawBlurred(colorWithAlpha(0xFFEF4444.toInt(), 0.85f), 0f, minDim * 0.13f, minDim * 0.13f)
        drawBlurred(colorWithAlpha(0xFFF59E0B.toInt(), 0.90f), 0f, minDim * 0.065f, minDim * 0.065f)
      }
      ElementEffect.MIDNIGHT -> {
        val c = if (shape.effectColorHex != "#000000") safeParseColorInt(shape.effectColorHex, 0xFF312E81.toInt()) else 0xFF312E81.toInt()
        drawBlurred(colorWithAlpha(c, 0.82f), minDim * 0.16f, minDim * 0.03f, minDim * 0.05f, expandStroke = minDim * 0.04f)
      }
      ElementEffect.MALIBU -> {
        val s = minDim * 0.055f
        drawBlurred(colorWithAlpha(0xFF2DD4BF.toInt(), 0.72f), minDim * 0.08f, -s, -s)
        drawBlurred(colorWithAlpha(0xFFFB7185.toInt(), 0.72f), minDim * 0.08f, s, s)
      }
      ElementEffect.CHROMA -> {
        val s = minDim * 0.055f
        drawBlurred(colorWithAlpha(0xFF06B6D4.toInt(), 0.82f), 0f, -s, -s * 0.4f)
        drawBlurred(colorWithAlpha(0xFFFACC15.toInt(), 0.78f), 0f, 0f, s * 0.7f)
        drawBlurred(colorWithAlpha(0xFFEC4899.toInt(), 0.82f), 0f, s, -s * 0.4f)
      }
      ElementEffect.DIGITAL -> {
        val s = minDim * 0.06f
        drawBlurred(colorWithAlpha(0xFF22D3EE.toInt(), 0.88f), 0f, -s, 0f)
        drawBlurred(colorWithAlpha(0xFF8B5CF6.toInt(), 0.88f), 0f, s, s * 0.6f)
      }
      ElementEffect.AURA -> {
        drawBlurred(colorWithAlpha(0xFFA855F7.toInt(), 0.55f), minDim * 0.22f, -minDim * 0.03f, -minDim * 0.03f, expandStroke = minDim * 0.07f)
        drawBlurred(colorWithAlpha(0xFF38BDF8.toInt(), 0.52f), minDim * 0.18f, minDim * 0.03f, minDim * 0.03f, expandStroke = minDim * 0.05f)
      }
      ElementEffect.VHS -> {
        val sx = minDim * 0.075f
        val sy = minDim * 0.025f
        drawBlurred(colorWithAlpha(0xFFF43F5E.toInt(), 0.86f), 0f, -sx, sy)
        drawBlurred(colorWithAlpha(0xFF22D3EE.toInt(), 0.86f), 0f, sx, -sy)
      }
      ElementEffect.SUNSET -> {
        drawBlurred(colorWithAlpha(0xFF9333EA.toInt(), 0.55f), minDim * 0.18f, minDim * 0.04f, minDim * 0.07f)
        drawBlurred(colorWithAlpha(0xFFF43F5E.toInt(), 0.65f), minDim * 0.12f, minDim * 0.02f, minDim * 0.03f)
        drawBlurred(colorWithAlpha(0xFFF59E0B.toInt(), 0.72f), minDim * 0.08f, -minDim * 0.02f, -minDim * 0.02f)
      }
      ElementEffect.METALLIC -> {
        drawBlurred(colorWithAlpha(android.graphics.Color.BLACK, 0.32f), minDim * 0.10f, minDim * 0.03f, minDim * 0.05f)
      }
      ElementEffect.LASER -> {
        val c = if (shape.effectColorHex != "#000000") safeParseColorInt(shape.effectColorHex, 0xFFEC4899.toInt()) else 0xFFEC4899.toInt()
        drawBlurred(colorWithAlpha(c, 0.90f), minDim * 0.20f, expandStroke = minDim * 0.08f)
      }
      else -> {
        drawBlurred(colorWithAlpha(android.graphics.Color.BLACK, 0.22f), minDim * 0.08f, minDim * 0.03f, minDim * 0.04f)
      }
    }
  }

  private fun drawExportShapeEffectsOverlay(
    canvas: Canvas,
    shape: ShapeElement,
    path: Path,
    w: Float,
    h: Float,
    alphaInt: Int,
  ) {
    val minDim = min(w, h).coerceAtLeast(1f)
    when (shape.effect) {
      ElementEffect.METALLIC -> {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
          alpha = alphaInt
          shader = LinearGradient(
            0f,
            0f,
            w,
            h,
            intArrayOf(0x84FFFFFF.toInt(), 0x00FFFFFF, 0x4D94A3B8, 0x61FFFFFF),
            null,
            Shader.TileMode.CLAMP,
          )
        }
        canvas.drawPath(path, p)
      }
      ElementEffect.LASER -> {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
          style = Paint.Style.STROKE
          strokeWidth = (minDim * 0.032f).coerceAtLeast(1.5f)
          color = 0xEBFFFFFF.toInt()
          alpha = alphaInt
        }
        canvas.drawPath(path, p)
      }
      else -> Unit
    }
  }

  private fun drawStroke(canvas: Canvas, stroke: DrawStrokeElement) {
    if (stroke.points.isEmpty()) return
    val w = stroke.width
    val h = stroke.height
    val baseColor = safeParseColorInt(stroke.colorHex, android.graphics.Color.BLACK)
    val baseAlpha = (stroke.opacity * 255).toInt().coerceIn(0, 255)
    val pts = stroke.points.map { androidx.compose.ui.geometry.Offset(it.xFraction * w, it.yFraction * h) }
    val gradShader =
      if (GradientHelper.isFreeType(stroke.gradientType) && stroke.gradientPoints.size >= 2) {
        com.example.ui.components.BrushStrokeRenderer.buildFreeformGradientShader(
          points = GradientHelper.resolvePoints(stroke.gradientPoints),
          w = w,
          h = h,
          fallbackColorInt = baseColor,
        )
      } else {
        buildExportGradientShader(
          baseHex = stroke.colorHex,
          endHex = stroke.gradientHexEnd,
          stopsHex = stroke.gradientStopsHex,
          angleDeg = stroke.gradientAngleDeg,
          isRadial = GradientHelper.isRadialType(stroke.gradientType, stroke.isRadialGradient),
          w = w,
          h = h,
          fallback = baseColor,
          stops = stroke.gradientStops,
          vector = stroke.gradientVector,
        )
      }
    com.example.ui.components.BrushStrokeRenderer.drawBrushStrokeAndroid(
      canvas = canvas,
      points = pts,
      brushKind = stroke.brushKind,
      colorInt = baseColor,
      baseAlphaInt = baseAlpha,
      strokeWidthPx = stroke.strokeWidthPx,
      nibAngleDeg = stroke.nibAngleDeg,
      nibRoundnessPct = stroke.nibRoundnessPct,
      customBrushStampPath = stroke.customBrushStampPath,
      customBrushSpacingPct = stroke.customBrushSpacingPct,
      customBrushFollowPath = stroke.customBrushFollowPath,
      customBrushTintWithColor = if (gradShader != null && !stroke.customBrushStampPath.isNullOrBlank()) true else stroke.customBrushTintWithColor,
      customBrushMode = stroke.customBrushMode,
      customBrushUseSoftTip = stroke.customBrushUseSoftTip,
      customBrushScatterPct = stroke.customBrushScatterPct,
      customBrushScatterCount = stroke.customBrushScatterCount,
      customBrushSizeJitterPct = stroke.customBrushSizeJitterPct,
      customBrushAngleJitterPct = stroke.customBrushAngleJitterPct,
      customBrushFlowPct = stroke.customBrushFlowPct,
      customBrushFlipX = stroke.customBrushFlipX,
      customBrushFlipY = stroke.customBrushFlipY,
      customBrushSeed = stroke.customBrushSeed,
      gradientShader = gradShader,
      gradientBoundsW = w,
      gradientBoundsH = h,
    )
  }

  private fun drawTable(canvas: Canvas, table: TableElement) {
    val alphaInt = (table.opacity * 255).toInt().coerceIn(0, 255)
    val fillPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = safeParseColorInt(table.fillColorHex, android.graphics.Color.WHITE)
        alpha = alphaInt
      }
    val borderPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = table.borderWidthDp * 2f
        color = safeParseColorInt(table.borderColorHex, android.graphics.Color.BLACK)
        alpha = alphaInt
      }
    val w = table.width
    val h = table.height
    canvas.drawRect(0f, 0f, w, h, fillPaint)
    canvas.drawRect(0f, 0f, w, h, borderPaint)
    for (r in 1 until table.rows) {
      val y = h * r / table.rows.toFloat()
      canvas.drawLine(0f, y, w, y, borderPaint)
    }
    for (c in 1 until table.columns) {
      val x = w * c / table.columns.toFloat()
      canvas.drawLine(x, 0f, x, h, borderPaint)
    }

    val cellW = w / table.columns.toFloat()
    val cellH = h / table.rows.toFloat()
    val textPaint =
      TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = safeParseColorInt(table.textColorHex, android.graphics.Color.BLACK)
        alpha = alphaInt
        textSize = min(cellH * 0.35f, 28f)
      }
    for (r in 0 until table.rows) {
      for (c in 0 until table.columns) {
        val text = table.cellAt(r, c)
        if (text.isNotEmpty()) {
          canvas.withSave {
            translate(c * cellW + 8f, r * cellH + cellH * 0.3f)
            val layout =
              StaticLayout.Builder.obtain(text, 0, text.length, textPaint, (cellW - 16f).toInt().coerceAtLeast(16))
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .build()
            layout.draw(this)
          }
        }
      }
    }
  }

  private fun drawText(context: Context, canvas: Canvas, textEl: TextElement) {
    val sx = kotlin.math.abs(textEl.stretchX.takeIf { it.isFinite() } ?: 1f).coerceIn(0.15f, 8f)
    val sy = kotlin.math.abs(textEl.stretchY.takeIf { it.isFinite() } ?: 1f).coerceIn(0.15f, 8f)
    if (kotlin.math.abs(sx - 1f) > 0.001f || kotlin.math.abs(sy - 1f) > 0.001f) {
      val natEl = textEl.copy(width = textEl.width / sx, height = textEl.height / sy, stretchX = 1f, stretchY = 1f)
      canvas.save()
      canvas.translate(textEl.width / 2f, textEl.height / 2f)
      canvas.scale(sx, sy)
      canvas.translate(-natEl.width / 2f, -natEl.height / 2f)
      drawText(context, canvas, natEl)
      canvas.restore()
      return
    }
    val baseTypeface = StudioFonts.resolveAndroidTypeface(context, textEl.fontFamilyKey)
    val typefaceStyle =
      when {
        textEl.isBold && textEl.isItalic -> Typeface.BOLD_ITALIC
        textEl.isBold -> Typeface.BOLD
        textEl.isItalic -> Typeface.ITALIC
        else -> Typeface.NORMAL
      }

    val alphaInt = (textEl.opacity * 255).toInt().coerceIn(0, 255)
    val bgMetrics = com.example.model.TextEffectHelper.backgroundPillMetrics(textEl, 1f)
    val hasBg = bgMetrics != null
    if (bgMetrics != null) {
      val bgPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
          style = Paint.Style.FILL
          color = safeParseColorInt(bgMetrics.colorHex, android.graphics.Color.BLACK)
          alpha = (alphaInt * bgMetrics.alpha).toInt().coerceIn(0, 255)
        }
      val r = bgMetrics.cornerRadiusPx
      canvas.drawRoundRect(RectF(0f, 0f, textEl.width, textEl.height), r, r, bgPaint)
    }

    val rawBaseColor = safeParseColorInt(textEl.colorHex, android.graphics.Color.BLACK)
    val presetFgHex = com.example.model.TextEffectHelper.presetForegroundHex(textEl)
    val baseColor =
      if (presetFgHex != null && textEl.gradientStops.isEmpty() && textEl.gradientHexEnd.isNullOrBlank()) {
        safeParseColorInt(presetFgHex, rawBaseColor)
      } else rawBaseColor
    val posScale = if (textEl.textPosition == TextPositionMode.NORMAL) 1f else 0.70f
    val effTextSize = textEl.fontSizeSp * posScale
    val padX = bgMetrics?.padXPx ?: 0f
    val padY = bgMetrics?.padYPx ?: 0f
    val layoutWidth = (textEl.width - padX * 2f).toInt().coerceAtLeast(24)

    val alignment =
      when (textEl.textAlign) {
        CanvasTextAlign.LEFT, CanvasTextAlign.JUSTIFY -> Layout.Alignment.ALIGN_NORMAL
        CanvasTextAlign.CENTER -> Layout.Alignment.ALIGN_CENTER
        CanvasTextAlign.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
      }
    val displayStr = textEl.formattedDisplayText()
    val safeLetterSpacingEm = com.example.model.TextEffectHelper.safeLetterSpacingEm(displayStr, textEl.letterSpacingEm)
    val openTypeFeatures = com.example.model.TextEffectHelper.fontFeatureSettings(textEl.kerningEnabled, textEl.ligaturesEnabled)

    if (textEl.hasCustomPath && !textEl.isTextBox) {
      val pathD = textEl.pathSvgD ?: return
      val scaledPath =
        com.example.model.TextPathAndTouchHelper.buildScaledAndroidPath(pathD, textEl.width, textEl.height)
          ?: return
      val paint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
          color = baseColor
          alpha = alphaInt
          textSize = effTextSize
          textAlign = Paint.Align.LEFT
          typeface = Typeface.create(baseTypeface, typefaceStyle)
          letterSpacing = safeLetterSpacingEm
          fontFeatureSettings = openTypeFeatures
          isUnderlineText = textEl.isUnderline
          isStrikeThruText = textEl.isStrikethrough
          isLinearText = true
          isSubpixelText = true
          if (textEl.effect == ElementEffect.HOLLOW || textEl.effect == ElementEffect.SPLICE || textEl.effect == ElementEffect.NEON_LIGHTS) {
            style = Paint.Style.STROKE
            strokeWidth = com.example.model.TextEffectHelper.hollowStrokeWidthPx(textEl, 1f)
            if (textEl.effect == ElementEffect.NEON_LIGHTS) color = android.graphics.Color.WHITE
          }
        }
      val rawPathText = if (textEl.isUppercase) textEl.text.uppercase() else textEl.text
      com.example.model.TextPathAndTouchHelper.drawTextAlongPath(
        canvas = canvas,
        displayStr = rawPathText,
        scaledPath = scaledPath,
        textEl = textEl,
        fillPaint = paint,
        scale = 1f,
      )
      return
    }

    if (textEl.charTransforms.isNotEmpty() && kotlin.math.abs(textEl.curveDegrees) < 1f) {
      val paint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
          color = baseColor
          alpha = alphaInt
          textSize = effTextSize
          typeface = Typeface.create(baseTypeface, typefaceStyle)
          letterSpacing = safeLetterSpacingEm
          fontFeatureSettings = openTypeFeatures
          isUnderlineText = textEl.isUnderline
          isStrikeThruText = textEl.isStrikethrough
          isLinearText = true
          isSubpixelText = true
        }
      val layouts =
        com.example.model.TextPathAndTouchHelper.computeTouchGlyphLayoutsWithPaint(
          paint = paint,
          textEl = textEl,
          displayStr = displayStr,
          boxW = textEl.width,
          boxH = textEl.height,
        )
      com.example.model.TextPathAndTouchHelper.drawTouchTypeText(
        canvas = canvas,
        layouts = layouts,
        fillPaint = paint,
        scale = 1f,
      )
      return
    }

    if (kotlin.math.abs(textEl.curveDegrees) >= 1f) {
      val singleLine = displayStr.replace("\n", " ")
      val curvePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = baseColor
        alpha = alphaInt
        textSize = effTextSize
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(baseTypeface, typefaceStyle)
        letterSpacing = safeLetterSpacingEm
        fontFeatureSettings = openTypeFeatures
        isLinearText = true
        isSubpixelText = true
        if (textEl.effect == ElementEffect.HOLLOW || textEl.effect == ElementEffect.SPLICE || textEl.effect == ElementEffect.NEON_LIGHTS) {
          style = Paint.Style.STROKE
          strokeWidth = com.example.model.TextEffectHelper.hollowStrokeWidthPx(textEl, 1f)
          if (textEl.effect == ElementEffect.NEON_LIGHTS) color = android.graphics.Color.WHITE
        }
      }
      com.example.model.TextEffectHelper.shadowSpec(textEl, effTextSize, 1f)?.let { sp ->
        val sc = safeParseColorInt(sp.colorHex, android.graphics.Color.BLACK)
        curvePaint.setShadowLayer(
          sp.blurRadiusPx.coerceAtLeast(0.5f),
          sp.dx,
          sp.dy,
          android.graphics.Color.argb(
            (alphaInt * sp.alpha).toInt().coerceIn(0, 255),
            android.graphics.Color.red(sc),
            android.graphics.Color.green(sc),
            android.graphics.Color.blue(sc),
          ),
        )
      }
      val fm = curvePaint.fontMetrics
      val textWidth = curvePaint.measureText(singleLine)
      val arcSpec =
        com.example.model.TextMetricsHelper.computeCurvedTextArc(
          textWidth = textWidth,
          textPx = effTextSize,
          ascentAbs = -fm.ascent,
          descentAbs = fm.descent.coerceAtLeast(0f),
          curveDegrees = textEl.curveDegrees,
          isVertical = textEl.isVertical,
          textAlign = textEl.textAlign,
        )
      val cx = arcSpec.centerXForBox(textEl.width)
      val cy = arcSpec.centerYForBox(textEl.height)
      val r = arcSpec.radius
      val arcRect = RectF(cx - r, cy - r, cx + r, cy + r)
      val arcPath = Path().apply {
        addArc(arcRect, arcSpec.startAngleDeg, arcSpec.sweepAngleDeg)
      }
      val backLayers = com.example.model.TextEffectHelper.backLayers(textEl, effTextSize, 1f)
      for (layer in backLayers) {
        val lc = safeParseColorInt(layer.colorHex, android.graphics.Color.BLACK)
        val lp = Paint(curvePaint).apply {
          clearShadowLayer()
          style = Paint.Style.FILL
          color = lc
          alpha = (alphaInt * layer.alpha).toInt().coerceIn(0, 255)
        }
        canvas.withSave {
          translate(layer.dx, layer.dy)
          drawTextOnPath(singleLine, arcPath, arcSpec.hOffset, 0f, lp)
        }
      }
      com.example.model.TextEffectHelper.outlineSpec(textEl, 1f)?.let { os ->
        val oc = safeParseColorInt(os.colorHex, android.graphics.Color.BLACK)
        val op = Paint(curvePaint).apply {
          clearShadowLayer()
          style = Paint.Style.STROKE
          strokeWidth = os.widthPx
          strokeJoin = Paint.Join.ROUND
          color = oc
          alpha = alphaInt
        }
        canvas.drawTextOnPath(singleLine, arcPath, arcSpec.hOffset, 0f, op)
      }
      canvas.drawTextOnPath(singleLine, arcPath, arcSpec.hOffset, 0f, curvePaint)
      return
    }

    val outlineSpec = com.example.model.TextEffectHelper.outlineSpec(textEl, 1f)
    val backLayers = com.example.model.TextEffectHelper.backLayers(textEl, effTextSize, 1f)

    val textPaint =
      TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = baseColor
        alpha = alphaInt
        textSize = effTextSize
        typeface = Typeface.create(baseTypeface, typefaceStyle)
        isUnderlineText = textEl.isUnderline
        isStrikeThruText = textEl.isStrikethrough
        letterSpacing = safeLetterSpacingEm
        fontFeatureSettings = openTypeFeatures
        isLinearText = true
        isSubpixelText = true
        if (textEl.effect == ElementEffect.HOLLOW || textEl.effect == ElementEffect.SPLICE || textEl.effect == ElementEffect.NEON_LIGHTS) {
          this.style = Paint.Style.STROKE
          strokeWidth = com.example.model.TextEffectHelper.hollowStrokeWidthPx(textEl, 1f)
          if (textEl.effect == ElementEffect.NEON_LIGHTS) color = android.graphics.Color.WHITE
        }
        com.example.model.TextEffectHelper.shadowSpec(textEl, effTextSize, 1f)?.let { sp ->
          val sc = safeParseColorInt(sp.colorHex, android.graphics.Color.BLACK)
          setShadowLayer(
            sp.blurRadiusPx.coerceAtLeast(0.5f),
            sp.dx,
            sp.dy,
            android.graphics.Color.argb(
              (alphaInt * sp.alpha).toInt().coerceIn(0, 255),
              android.graphics.Color.red(sc),
              android.graphics.Color.green(sc),
              android.graphics.Color.blue(sc),
            ),
          )
        }
        shader =
          buildExportGradientShader(
            baseHex = textEl.colorHex,
            endHex = textEl.gradientHexEnd,
            stopsHex = textEl.gradientStopsHex,
            angleDeg = textEl.gradientAngleDeg,
            isRadial = GradientHelper.isRadialType(textEl.gradientType, textEl.isRadialGradient),
            w = textEl.width,
            h = textEl.height,
            fallback = baseColor,
            stops = textEl.gradientStops,
            vector = textEl.gradientVector,
          )
      }

    val boxInnerW = (textEl.width - padX * 2f).coerceAtLeast(24f)
    val effectiveLayoutWidth =
      if (textEl.isTextBox) {
        boxInnerW.toInt().coerceAtLeast(24)
      } else {
        val rawLines = if (displayStr.isEmpty()) listOf("") else displayStr.split('\n')
        val maxLineW =
          rawLines.maxOfOrNull { line ->
            if (line.isEmpty()) 0f
            else kotlin.math.max(textPaint.measureText(line), StaticLayout.getDesiredWidth(line, textPaint))
          } ?: 0f
        kotlin.math.max(boxInnerW, kotlin.math.ceil(maxLineW) + 16f).toInt().coerceAtLeast(24)
      }
    val extraW = (effectiveLayoutWidth - boxInnerW).coerceAtLeast(0f)
    val pointTextShiftX =
      if (textEl.isTextBox || extraW <= 0f) 0f
      else
        when (textEl.textAlign) {
          CanvasTextAlign.CENTER -> -extraW / 2f
          CanvasTextAlign.RIGHT -> -extraW
          else -> 0f
        }

    val isPointText = !textEl.isTextBox
    val posShiftY =
      when (textEl.textPosition) {
        TextPositionMode.SUPERSCRIPT -> -effTextSize * 0.22f
        TextPositionMode.SUBSCRIPT -> effTextSize * 0.22f
        TextPositionMode.NORMAL -> 0f
      }
    val hasFontSizeSpans = com.example.model.TextSizeSpanHelper.hasActiveSpans(textEl)
    if (hasFontSizeSpans) {
      val effLineMult =
        if (!textEl.isTextBox && !hasBg && !displayStr.contains('\n')) 1.0f
        else textEl.lineHeightMultiplier
      val spannable = com.example.model.TextSizeSpanHelper.toSpannable(displayStr, textEl, 1f, posScale, context)
      val layoutW =
        if (textEl.isTextBox) boxInnerW.toInt().coerceAtLeast(24)
        else kotlin.math.max(boxInnerW, StaticLayout.getDesiredWidth(spannable, textPaint) + 8f).toInt().coerceAtLeast(24)
      val spBuilder =
        StaticLayout.Builder.obtain(spannable, 0, spannable.length, textPaint, layoutW)
          .setAlignment(alignment)
          .setLineSpacing(0f, effLineMult)
          .setIncludePad(false)
      if (textEl.textAlign == CanvasTextAlign.JUSTIFY && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        spBuilder.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
      }
      val spLayout = spBuilder.build()
      val availW = (textEl.width - padX * 2f).coerceAtLeast(1f)
      val availH = (textEl.height - padY * 2f).coerceAtLeast(1f)
      val originX = if (textEl.isTextBox) padX else padX + (availW - layoutW) / 2f
      val originY =
        if (textEl.isTextBox) {
          padY + when (textEl.verticalAnchor) {
            TextVerticalAnchor.TOP -> 0f
            TextVerticalAnchor.MIDDLE -> (availH - spLayout.height) / 2f
            TextVerticalAnchor.BOTTOM -> availH - spLayout.height
          } + posShiftY
        } else {
          padY + (availH - spLayout.height) / 2f + posShiftY
        }
      for (layer in backLayers) {
        val lc = safeParseColorInt(layer.colorHex, android.graphics.Color.BLACK)
        val backPaint =
          TextPaint(textPaint).apply {
            shader = null
            clearShadowLayer()
            style = Paint.Style.FILL
            color = lc
            alpha = (alphaInt * layer.alpha).toInt().coerceIn(0, 255)
            isLinearText = true
            isSubpixelText = true
          }
        val bsl = StaticLayout.Builder.obtain(spannable, 0, spannable.length, backPaint, layoutW)
          .setAlignment(alignment)
          .setLineSpacing(0f, effLineMult)
          .setIncludePad(false)
          .build()
        canvas.withSave {
          translate(originX + layer.dx, originY + layer.dy)
          bsl.draw(this)
        }
      }
      if (outlineSpec != null) {
        val outlinePaint =
          TextPaint(textPaint).apply {
            shader = null
            clearShadowLayer()
            style = Paint.Style.STROKE
            strokeWidth = outlineSpec.widthPx
            strokeJoin = Paint.Join.ROUND
            color = safeParseColorInt(outlineSpec.colorHex, android.graphics.Color.BLACK)
            alpha = alphaInt
            isLinearText = true
            isSubpixelText = true
          }
        val osl = StaticLayout.Builder.obtain(spannable, 0, spannable.length, outlinePaint, layoutW)
          .setAlignment(alignment)
          .setLineSpacing(0f, effLineMult)
          .setIncludePad(false)
          .build()
        canvas.withSave {
          translate(originX, originY)
          osl.draw(this)
        }
      }
      canvas.withSave {
        translate(originX, originY)
        spLayout.draw(this)
      }
      return
    }
    if (isPointText) {
      val effLineMult =
        if (!hasBg && !displayStr.contains('\n')) 1.0f
        else textEl.lineHeightMultiplier
      val ink =
        com.example.model.TextMetricsHelper.measurePointTextInkBounds(
          textPaint = textPaint,
          displayStr = displayStr,
          lineHeightMultiplier = effLineMult,
          isUnderline = textEl.isUnderline,
          textAlign = textEl.textAlign,
        )
      val availW = (textEl.width - padX * 2f).coerceAtLeast(1f)
      val availH = (textEl.height - padY * 2f).coerceAtLeast(1f)
      val originX = padX + (availW - ink.width) / 2f - ink.inkLeft
      val originY = padY + (availH - ink.height) / 2f - ink.inkTop + posShiftY
      for (layer in backLayers) {
        val lc = safeParseColorInt(layer.colorHex, android.graphics.Color.BLACK)
        val backPaint =
          TextPaint(textPaint).apply {
            shader = null
            clearShadowLayer()
            style = Paint.Style.FILL
            color = lc
            alpha = (alphaInt * layer.alpha).toInt().coerceIn(0, 255)
            isLinearText = true
            isSubpixelText = true
          }
        for (lineSpec in ink.lines) {
          if (lineSpec.text.isNotEmpty()) {
            canvas.drawText(lineSpec.text, originX + lineSpec.lineShiftX + layer.dx, originY + lineSpec.baselineY + layer.dy, backPaint)
          }
        }
      }
      if (outlineSpec != null) {
        val outlinePaint =
          TextPaint(textPaint).apply {
            shader = null
            clearShadowLayer()
            style = Paint.Style.STROKE
            strokeWidth = outlineSpec.widthPx
            strokeJoin = Paint.Join.ROUND
            color = safeParseColorInt(outlineSpec.colorHex, android.graphics.Color.BLACK)
            alpha = alphaInt
            isLinearText = true
            isSubpixelText = true
          }
        for (lineSpec in ink.lines) {
          if (lineSpec.text.isNotEmpty()) {
            canvas.drawText(lineSpec.text, originX + lineSpec.lineShiftX, originY + lineSpec.baselineY, outlinePaint)
          }
        }
      }
      for (lineSpec in ink.lines) {
        if (lineSpec.text.isNotEmpty()) {
          canvas.drawText(lineSpec.text, originX + lineSpec.lineShiftX, originY + lineSpec.baselineY, textPaint)
        }
      }
      return
    }

    val effLineMult =
      if (!textEl.isTextBox && !hasBg && !displayStr.contains('\n')) 1.0f
      else textEl.lineHeightMultiplier
    val staticLayoutBuilder =
      StaticLayout.Builder.obtain(displayStr, 0, displayStr.length, textPaint, effectiveLayoutWidth)
        .setAlignment(alignment)
        .setLineSpacing(0f, effLineMult)
        .setIncludePad(false)
    if (textEl.textAlign == CanvasTextAlign.JUSTIFY && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      staticLayoutBuilder.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
    }
    val staticLayout = staticLayoutBuilder.build()
    val availH = (textEl.height - padY * 2f).coerceAtLeast(0f)
    val inkBounds =
      if (!textEl.isTextBox) {
        com.example.model.TextMetricsHelper.measurePointTextInkBounds(
          textPaint = textPaint,
          displayStr = displayStr,
          lineHeightMultiplier = effLineMult,
          isUnderline = textEl.isUnderline,
          textAlign = textEl.textAlign,
        )
      } else null
    val anchorOffsetY =
      when (textEl.verticalAnchor) {
        TextVerticalAnchor.TOP -> 0f
        TextVerticalAnchor.MIDDLE -> ((availH - staticLayout.height) / 2f) + (inkBounds?.inkOffsetY ?: 0f)
        TextVerticalAnchor.BOTTOM -> (availH - staticLayout.height)
      }
    val inkShiftX = inkBounds?.inkOffsetX ?: 0f

    for (layer in backLayers) {
      val lc = safeParseColorInt(layer.colorHex, android.graphics.Color.BLACK)
      val backPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
          this.style = Paint.Style.FILL
          color = lc
          alpha = (alphaInt * layer.alpha).toInt().coerceIn(0, 255)
          textSize = effTextSize
          typeface = Typeface.create(baseTypeface, typefaceStyle)
          isUnderlineText = textEl.isUnderline
          isStrikeThruText = textEl.isStrikethrough
          letterSpacing = safeLetterSpacingEm
          fontFeatureSettings = openTypeFeatures
        }
      val backBuilder =
        StaticLayout.Builder.obtain(displayStr, 0, displayStr.length, backPaint, effectiveLayoutWidth)
          .setAlignment(alignment)
          .setLineSpacing(0f, effLineMult)
          .setIncludePad(false)
      if (textEl.textAlign == CanvasTextAlign.JUSTIFY && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        backBuilder.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
      }
      canvas.withSave {
        translate(padX + pointTextShiftX + inkShiftX + layer.dx, padY + anchorOffsetY + posShiftY + layer.dy)
        backBuilder.build().draw(this)
      }
    }

    if (outlineSpec != null) {
      val outlinePaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
          this.style = Paint.Style.STROKE
          strokeWidth = outlineSpec.widthPx
          strokeJoin = Paint.Join.ROUND
          color = safeParseColorInt(outlineSpec.colorHex, android.graphics.Color.BLACK)
          alpha = alphaInt
          textSize = effTextSize
          typeface = Typeface.create(baseTypeface, typefaceStyle)
          isUnderlineText = textEl.isUnderline
          isStrikeThruText = textEl.isStrikethrough
          letterSpacing = safeLetterSpacingEm
          fontFeatureSettings = openTypeFeatures
        }
      val outlineBuilder =
        StaticLayout.Builder.obtain(displayStr, 0, displayStr.length, outlinePaint, effectiveLayoutWidth)
          .setAlignment(alignment)
          .setLineSpacing(0f, effLineMult)
          .setIncludePad(false)
      if (textEl.textAlign == CanvasTextAlign.JUSTIFY && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        outlineBuilder.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
      }
      canvas.withSave {
        translate(padX + pointTextShiftX + inkShiftX, padY + anchorOffsetY + posShiftY)
        outlineBuilder.build().draw(this)
      }
    }

    canvas.withSave {
      translate(padX + pointTextShiftX + inkShiftX, padY + anchorOffsetY + posShiftY)
      staticLayout.draw(this)
    }
  }

  private fun buildAndroidShapePath(shape: ShapeElement, w: Float, h: Float): Path? =
    ShapeGeometry.buildAndroidPath(
      kind = shape.shapeKind,
      w = w,
      h = h,
      cornerRadiusDp = shape.cornerRadiusDp,
      sides = shape.sides,
      scale = 1f,
    )

  private fun androidPathToSvgPath(path: Path): String {
    val sb = StringBuilder()
    val pm = PathMeasure(path, false)
    val pos = FloatArray(2)
    do {
      val len = pm.length
      if (len > 0.1f) {
        val steps = (len / 4f).toInt().coerceIn(24, 160)
        for (i in 0..steps) {
          val d = len * i / steps
          if (pm.getPosTan(d, pos, null)) {
            sb.append(if (i == 0) "M${pos[0]} ${pos[1]}" else " L${pos[0]} ${pos[1]}")
          }
        }
        sb.append(" Z ")
      }
    } while (pm.nextContour())
    return sb.toString().trim()
  }

  private fun Paint.applyBlendMode(mode: ElementBlendMode): Paint = apply {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      blendMode =
        when (mode) {
          ElementBlendMode.NORMAL -> android.graphics.BlendMode.SRC_OVER
          ElementBlendMode.DARKEN -> android.graphics.BlendMode.DARKEN
          ElementBlendMode.MULTIPLY -> android.graphics.BlendMode.MULTIPLY
          ElementBlendMode.COLOR_BURN -> android.graphics.BlendMode.COLOR_BURN
          ElementBlendMode.LINEAR_BURN -> android.graphics.BlendMode.COLOR_BURN
          ElementBlendMode.DARKER_COLOR -> android.graphics.BlendMode.DARKEN
          ElementBlendMode.LIGHTEN -> android.graphics.BlendMode.LIGHTEN
          ElementBlendMode.SCREEN -> android.graphics.BlendMode.SCREEN
          ElementBlendMode.COLOR_DODGE -> android.graphics.BlendMode.COLOR_DODGE
          ElementBlendMode.LINEAR_DODGE -> android.graphics.BlendMode.PLUS
          ElementBlendMode.LIGHTER_COLOR -> android.graphics.BlendMode.LIGHTEN
          ElementBlendMode.OVERLAY -> android.graphics.BlendMode.OVERLAY
          ElementBlendMode.SOFT_LIGHT -> android.graphics.BlendMode.SOFT_LIGHT
          ElementBlendMode.HARD_LIGHT -> android.graphics.BlendMode.HARD_LIGHT
          ElementBlendMode.VIVID_LIGHT -> android.graphics.BlendMode.HARD_LIGHT
          ElementBlendMode.LINEAR_LIGHT -> android.graphics.BlendMode.HARD_LIGHT
          ElementBlendMode.PIN_LIGHT -> android.graphics.BlendMode.HARD_LIGHT
          ElementBlendMode.HARD_MIX -> android.graphics.BlendMode.HARD_LIGHT
          ElementBlendMode.DIFFERENCE -> android.graphics.BlendMode.DIFFERENCE
          ElementBlendMode.EXCLUSION -> android.graphics.BlendMode.EXCLUSION
          ElementBlendMode.SUBTRACT -> android.graphics.BlendMode.DIFFERENCE
          ElementBlendMode.DIVIDE -> android.graphics.BlendMode.COLOR_DODGE
          ElementBlendMode.HUE -> android.graphics.BlendMode.HUE
          ElementBlendMode.SATURATION -> android.graphics.BlendMode.SATURATION
          ElementBlendMode.COLOR -> android.graphics.BlendMode.COLOR
          ElementBlendMode.LUMINOSITY -> android.graphics.BlendMode.LUMINOSITY
        }
    } else {
      val pd =
        when (mode) {
          ElementBlendMode.DARKEN, ElementBlendMode.DARKER_COLOR -> PorterDuff.Mode.DARKEN
          ElementBlendMode.MULTIPLY, ElementBlendMode.LINEAR_BURN, ElementBlendMode.COLOR_BURN -> PorterDuff.Mode.MULTIPLY
          ElementBlendMode.LIGHTEN, ElementBlendMode.LIGHTER_COLOR -> PorterDuff.Mode.LIGHTEN
          ElementBlendMode.SCREEN -> PorterDuff.Mode.SCREEN
          ElementBlendMode.LINEAR_DODGE -> PorterDuff.Mode.ADD
          ElementBlendMode.OVERLAY, ElementBlendMode.SOFT_LIGHT, ElementBlendMode.HARD_LIGHT -> PorterDuff.Mode.OVERLAY
          else -> PorterDuff.Mode.SRC_OVER
        }
      xfermode = PorterDuffXfermode(pd)
    }
  }



  private fun buildNodesPath(nodes: List<VectorAnchorNode>, w: Float, h: Float): Path =
    Path().apply {
      val first = nodes.first()
      moveTo(first.xFraction * w, first.yFraction * h)
      for (i in nodes.indices) {
        val p0 = nodes[i]
        val p1 = nodes[(i + 1) % nodes.size]
        val hasHandles = p0.handleOutDx != 0f || p0.handleOutDy != 0f || p1.handleInDx != 0f || p1.handleInDy != 0f
        if (hasHandles) {
          cubicTo(
            (p0.xFraction + p0.handleOutDx) * w, (p0.yFraction + p0.handleOutDy) * h,
            (p1.xFraction + p1.handleInDx) * w, (p1.yFraction + p1.handleInDy) * h,
            p1.xFraction * w, p1.yFraction * h,
          )
        } else {
          lineTo(p1.xFraction * w, p1.yFraction * h)
        }
      }
      close()
    }

  private fun buildStarPath(w: Float, h: Float, points: Int, innerRatio: Float = 0.42f): Path {
    val path = Path()
    TightShapeGeometry.starFractions(points, innerRatio).forEachIndexed { i, (fx, fy) ->
      val px = fx * w
      val py = fy * h
      if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
    }
    path.close()
    return path
  }

  private fun buildPolygonPath(w: Float, h: Float, sides: Int): Path {
    val path = Path()
    TightShapeGeometry.polygonFractions(sides).forEachIndexed { i, (fx, fy) ->
      val px = fx * w
      val py = fy * h
      if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
    }
    path.close()
    return path
  }

  private fun buildSvgVectorPath(
    nodes: List<VectorAnchorNode>,
    isClosed: Boolean,
    w: Float,
    h: Float,
  ): String {
    if (nodes.isEmpty()) return ""
    val sb = StringBuilder()
    val first = nodes.first()
    sb.append("M${first.xFraction * w} ${first.yFraction * h}")
    val segCount = if (isClosed && nodes.size >= 2) nodes.size else nodes.size - 1
    for (i in 0 until segCount) {
      val p0 = nodes[i]
      val p1 = nodes[(i + 1) % nodes.size]
      val x1 = p1.xFraction * w
      val y1 = p1.yFraction * h
      val hasHandles =
        p0.handleOutDx != 0f || p0.handleOutDy != 0f || p1.handleInDx != 0f || p1.handleInDy != 0f
      if (hasHandles) {
        sb.append(
          " C${(p0.xFraction + p0.handleOutDx) * w} ${(p0.yFraction + p0.handleOutDy) * h}, " +
            "${(p1.xFraction + p1.handleInDx) * w} ${(p1.yFraction + p1.handleInDy) * h}, $x1 $y1"
        )
      } else {
        sb.append(" L$x1 $y1")
      }
    }
    if (isClosed && nodes.size >= 3) sb.append(" Z")
    return sb.toString()
  }

  private fun drawVectorPath(canvas: Canvas, pathEl: VectorPathElement) {
    val compoundD = pathEl.compoundSvgPath
    if (pathEl.nodes.isEmpty() && compoundD.isNullOrBlank()) return
    val w = pathEl.width
    val h = pathEl.height
    val path =
      if (!compoundD.isNullOrBlank()) {
        val raw = VectorIconPathCache.androidPathFor(compoundD)
        val matrix = android.graphics.Matrix().apply { setScale(w / 1000f, h / 1000f) }
        Path(raw).apply {
          transform(matrix)
          fillType = Path.FillType.EVEN_ODD
        }
      } else {
        Path().apply {
          val first = pathEl.nodes.first()
          moveTo(first.xFraction * w, first.yFraction * h)
          val segCount = if (pathEl.isClosed && pathEl.nodes.size >= 2) pathEl.nodes.size else pathEl.nodes.size - 1
          for (i in 0 until segCount) {
            val p0 = pathEl.nodes[i]
            val p1 = pathEl.nodes[(i + 1) % pathEl.nodes.size]
            val x1 = p1.xFraction * w
            val y1 = p1.yFraction * h
            val hasHandles =
              p0.handleOutDx != 0f || p0.handleOutDy != 0f || p1.handleInDx != 0f || p1.handleInDy != 0f
            if (hasHandles) {
              cubicTo(
                (p0.xFraction + p0.handleOutDx) * w,
                (p0.yFraction + p0.handleOutDy) * h,
                (p1.xFraction + p1.handleInDx) * w,
                (p1.yFraction + p1.handleInDy) * h,
                x1,
                y1,
              )
            } else {
              lineTo(x1, y1)
            }
          }
          if (pathEl.isClosed && pathEl.nodes.size >= 3) close()
        }
      }

    val alphaInt = (pathEl.opacity * 255).toInt().coerceIn(0, 255)
    val fillHex = pathEl.fillColorHex
    val isFilledClosed = pathEl.isClosed && !fillHex.isNullOrBlank()
    val baseFill = safeParseColorInt(fillHex ?: pathEl.strokeColorHex, 0xFF4F46E5.toInt())
    val baseStrokePx = (pathEl.strokeWidthDp * 2f).coerceAtLeast(2f)

    if (pathEl.effect != ElementEffect.NONE) {
      val effDim = max(min(w, h), baseStrokePx * 4f).coerceAtLeast(24f)
      if (isFilledClosed) {
        val adapterShape =
          ShapeElement(
            shapeKind = ShapeKind.RECTANGLE,
            fillColorHex = fillHex ?: pathEl.strokeColorHex,
            effect = pathEl.effect,
            effectDirectionDeg = pathEl.effectDirectionDeg,
            effectOffset = pathEl.effectOffset,
            effectBlur = pathEl.effectBlur,
            effectTransparency = pathEl.effectTransparency,
            effectIntensity = pathEl.effectIntensity,
            effectColorHex = pathEl.effectColorHex,
            effectSecondaryColorHex = pathEl.effectSecondaryColorHex,
          )
        drawExportShapeEffectsBehind(canvas, adapterShape, path, baseFill, effDim, effDim, alphaInt)
      } else {
        drawExportStrokeEffectsUnderlay(
          canvas = canvas,
          effect = pathEl.effect,
          directionDeg = pathEl.effectDirectionDeg,
          offsetPct = pathEl.effectOffset,
          blurPct = pathEl.effectBlur,
          transparencyPct = pathEl.effectTransparency,
          intensityPct = pathEl.effectIntensity,
          colorHex = pathEl.effectColorHex,
          secondaryColorHex = pathEl.effectSecondaryColorHex,
          path = path,
          baseStrokeColor = safeParseColorInt(pathEl.strokeColorHex, android.graphics.Color.BLACK),
          baseStrokePx = baseStrokePx,
          effDim = effDim,
          alphaInt = alphaInt,
        )
      }
    }

    if (isFilledClosed) {
      val fillPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
          style = Paint.Style.FILL
          color = baseFill
          alpha = alphaInt
          shader =
            buildExportGradientShader(
              baseHex = fillHex ?: pathEl.strokeColorHex,
              endHex = pathEl.gradientHexEnd,
              stopsHex = pathEl.gradientStopsHex,
              angleDeg = pathEl.gradientAngleDeg,
              isRadial = GradientHelper.isRadialType(pathEl.gradientType, pathEl.isRadialGradient),
              w = w,
              h = h,
              fallback = baseFill,
              stops = pathEl.gradientStops,
              vector = pathEl.gradientVector,
            )
        }
      if (GradientHelper.isFreeType(pathEl.gradientType) && pathEl.gradientPoints.isNotEmpty()) {
        drawExportFreeformGradientPath(canvas, path, GradientHelper.resolvePoints(pathEl.gradientPoints), w, h, baseFill, alphaInt)
      } else {
        canvas.drawPath(path, fillPaint)
      }
    }

    if (pathEl.strokeWidthDp > 0f || !pathEl.isClosed || fillHex.isNullOrBlank()) {
      val ribbonPath =
        if (compoundD.isNullOrBlank() && pathEl.widthProfile.isNotEmpty()) {
          VariableWidthHelper.buildRibbonAndroidPath(
            nodes = pathEl.nodes,
            isClosed = pathEl.isClosed,
            width = w,
            height = h,
            baseStrokeWidthPx = baseStrokePx,
            profile = pathEl.widthProfile,
          )
        } else null
      if (ribbonPath != null) {
        val ribbonPaint =
          Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = safeParseColorInt(pathEl.strokeColorHex, android.graphics.Color.BLACK)
            alpha = alphaInt
          }
        canvas.drawPath(ribbonPath, ribbonPaint)
      } else {
        val dashEffect =
          when (pathEl.strokeStyle) {
            StrokeStyle.SOLID -> null
            StrokeStyle.DASHED -> DashPathEffect(floatArrayOf(22f, 14f), 0f)
            StrokeStyle.SHORT_DASHED -> DashPathEffect(floatArrayOf(10f, 8f), 0f)
            StrokeStyle.DOTTED -> DashPathEffect(floatArrayOf(6f, 12f), 0f)
          }
        val strokePaint =
          Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = baseStrokePx
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = safeParseColorInt(pathEl.strokeColorHex, android.graphics.Color.BLACK)
            alpha = alphaInt
            pathEffect = dashEffect
          }
        canvas.drawPath(path, strokePaint)
      }
    }
  }

  private fun drawExportStrokeEffectsUnderlay(
    canvas: Canvas,
    effect: ElementEffect,
    directionDeg: Float,
    offsetPct: Float,
    blurPct: Float,
    transparencyPct: Float,
    intensityPct: Float,
    colorHex: String,
    secondaryColorHex: String,
    path: Path,
    baseStrokeColor: Int,
    baseStrokePx: Float,
    effDim: Float,
    alphaInt: Int,
  ) {
    val rad = Math.toRadians((-directionDeg).toDouble())
    fun drawBlurredStroke(
      colorInt: Int,
      blurPx: Float,
      dx: Float = 0f,
      dy: Float = 0f,
      extraWidthPx: Float = 0f,
    ) {
      val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorInt
        alpha = ((android.graphics.Color.alpha(colorInt) / 255f) * alphaInt).toInt().coerceIn(0, 255)
        style = Paint.Style.STROKE
        strokeWidth = (baseStrokePx + extraWidthPx).coerceAtLeast(1.5f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        if (blurPx >= 0.8f) {
          maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL)
        }
      }
      canvas.withSave {
        translate(dx, dy)
        drawPath(path, p)
      }
    }
    fun colorWithAlpha(c: Int, a: Float): Int {
      val ai = (a.coerceIn(0f, 1f) * 255).toInt()
      return android.graphics.Color.argb(ai, android.graphics.Color.red(c), android.graphics.Color.green(c), android.graphics.Color.blue(c))
    }

    when (effect) {
      ElementEffect.NONE -> Unit
      ElementEffect.DROP_SHADOW -> {
        val dist = (offsetPct / 100f) * effDim * 0.28f
        val dx = (cos(rad) * dist).toFloat()
        val dy = (sin(rad) * dist).toFloat()
        val blurPx = (blurPct / 100f) * effDim * 0.16f
        val c = colorWithAlpha(safeParseColorInt(colorHex, android.graphics.Color.BLACK), transparencyPct / 100f)
        drawBlurredStroke(c, blurPx, dx, dy)
      }
      ElementEffect.GLOW -> {
        val intensity = (intensityPct / 100f).coerceIn(0.05f, 1f)
        val c = colorWithAlpha(safeParseColorInt(colorHex, baseStrokeColor), 0.35f + intensity * 0.48f)
        drawBlurredStroke(c, (intensity * effDim * 0.22f).coerceAtLeast(2f), extraWidthPx = intensity * effDim * 0.08f)
      }
      ElementEffect.ECHO -> {
        val dist = (offsetPct / 100f) * effDim * 0.30f
        val dx = (cos(rad) * dist).toFloat()
        val dy = (sin(rad) * dist).toFloat()
        val baseC = safeParseColorInt(colorHex, baseStrokeColor)
        drawBlurredStroke(colorWithAlpha(baseC, 0.25f), 0f, dx * 2f, dy * 2f)
        drawBlurredStroke(colorWithAlpha(baseC, 0.55f), 0f, dx, dy)
      }
      ElementEffect.GLITCH -> {
        val dist = (offsetPct / 100f) * effDim * 0.26f
        val dx = (cos(rad) * dist).toFloat()
        val dy = (sin(rad) * dist).toFloat()
        val cA = safeParseColorInt(colorHex, 0xFFFF00FF.toInt())
        val cB = safeParseColorInt(secondaryColorHex, 0xFF00FFFF.toInt())
        drawBlurredStroke(colorWithAlpha(cB, 0.88f), 0f, -dx, -dy)
        drawBlurredStroke(colorWithAlpha(cA, 0.88f), 0f, dx, dy)
      }
      ElementEffect.NEON -> {
        val c = safeParseColorInt(colorHex, 0xFFEC4899.toInt())
        drawBlurredStroke(colorWithAlpha(c, 0.78f), effDim * 0.14f, extraWidthPx = effDim * 0.06f)
      }
      ElementEffect.RADIOACTIVE -> {
        val c = if (colorHex != "#000000") safeParseColorInt(colorHex, 0xFFA3E635.toInt()) else 0xFFA3E635.toInt()
        drawBlurredStroke(colorWithAlpha(c, 0.86f), effDim * 0.16f, extraWidthPx = effDim * 0.08f)
        drawBlurredStroke(0xFFBEF264.toInt(), 0f, extraWidthPx = (effDim * 0.03f).coerceAtLeast(1.5f))
      }
      ElementEffect.RETRO -> {
        drawBlurredStroke(colorWithAlpha(0xFFEF4444.toInt(), 0.85f), 0f, effDim * 0.13f, effDim * 0.13f)
        drawBlurredStroke(colorWithAlpha(0xFFF59E0B.toInt(), 0.90f), 0f, effDim * 0.065f, effDim * 0.065f)
      }
      ElementEffect.MIDNIGHT -> {
        val c = if (colorHex != "#000000") safeParseColorInt(colorHex, 0xFF312E81.toInt()) else 0xFF312E81.toInt()
        drawBlurredStroke(colorWithAlpha(c, 0.82f), effDim * 0.14f, effDim * 0.03f, effDim * 0.05f, extraWidthPx = effDim * 0.04f)
        drawBlurredStroke(colorWithAlpha(0xFF6366F1.toInt(), 0.65f), 0f, extraWidthPx = (effDim * 0.025f).coerceAtLeast(1.5f))
      }
      ElementEffect.MALIBU -> {
        val s = effDim * 0.055f
        drawBlurredStroke(colorWithAlpha(0xFF2DD4BF.toInt(), 0.72f), effDim * 0.08f, -s, -s)
        drawBlurredStroke(colorWithAlpha(0xFFFB7185.toInt(), 0.72f), effDim * 0.08f, s, s)
      }
      ElementEffect.CHROMA -> {
        val s = effDim * 0.055f
        drawBlurredStroke(colorWithAlpha(0xFF06B6D4.toInt(), 0.82f), 0f, -s, -s * 0.4f)
        drawBlurredStroke(colorWithAlpha(0xFFFACC15.toInt(), 0.78f), 0f, 0f, s * 0.7f)
        drawBlurredStroke(colorWithAlpha(0xFFEC4899.toInt(), 0.82f), 0f, s, -s * 0.4f)
      }
      ElementEffect.DIGITAL -> {
        val s = effDim * 0.06f
        drawBlurredStroke(colorWithAlpha(0xFF22D3EE.toInt(), 0.88f), 0f, -s, 0f)
        drawBlurredStroke(colorWithAlpha(0xFF8B5CF6.toInt(), 0.88f), 0f, s, s * 0.6f)
      }
      ElementEffect.AURA -> {
        drawBlurredStroke(colorWithAlpha(0xFFA855F7.toInt(), 0.58f), effDim * 0.20f, -effDim * 0.03f, -effDim * 0.03f, extraWidthPx = effDim * 0.07f)
        drawBlurredStroke(colorWithAlpha(0xFF38BDF8.toInt(), 0.55f), effDim * 0.16f, effDim * 0.03f, effDim * 0.03f, extraWidthPx = effDim * 0.05f)
      }
      ElementEffect.VHS -> {
        val sx = effDim * 0.075f
        val sy = effDim * 0.025f
        drawBlurredStroke(colorWithAlpha(0xFFF43F5E.toInt(), 0.86f), 0f, -sx, sy)
        drawBlurredStroke(colorWithAlpha(0xFF22D3EE.toInt(), 0.86f), 0f, sx, -sy)
      }
      ElementEffect.SUNSET -> {
        drawBlurredStroke(colorWithAlpha(0xFF9333EA.toInt(), 0.55f), effDim * 0.16f, effDim * 0.04f, effDim * 0.07f)
        drawBlurredStroke(colorWithAlpha(0xFFF43F5E.toInt(), 0.65f), effDim * 0.12f, effDim * 0.02f, effDim * 0.03f)
        drawBlurredStroke(colorWithAlpha(0xFFF59E0B.toInt(), 0.72f), effDim * 0.08f, -effDim * 0.02f, -effDim * 0.02f)
      }
      ElementEffect.METALLIC -> {
        drawBlurredStroke(colorWithAlpha(android.graphics.Color.BLACK, 0.35f), effDim * 0.10f, effDim * 0.03f, effDim * 0.05f)
      }
      ElementEffect.LASER -> {
        val c = if (colorHex != "#000000") safeParseColorInt(colorHex, 0xFFEC4899.toInt()) else 0xFFEC4899.toInt()
        drawBlurredStroke(colorWithAlpha(c, 0.90f), effDim * 0.18f, extraWidthPx = effDim * 0.08f)
      }
      else -> {
        drawBlurredStroke(colorWithAlpha(android.graphics.Color.BLACK, 0.25f), effDim * 0.08f, effDim * 0.03f, effDim * 0.04f)
      }
    }
  }

  private fun drawExportFreeformGradientPath(
    canvas: Canvas,
    path: Path,
    points: List<GradientPoint>,
    w: Float,
    h: Float,
    fallback: Int,
    alphaInt: Int,
  ) {
    if (points.isEmpty()) {
      canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = fallback; alpha = alphaInt })
      return
    }
    val safeW = w.coerceAtLeast(1f)
    val safeH = h.coerceAtLeast(1f)
    val baseDim = max(safeW, safeH)
    canvas.withSave {
      clipPath(path)
      val baseColor = safeParseColorInt(points.first().colorHex, fallback)
      drawRect(0f, 0f, safeW, safeH, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = baseColor; alpha = alphaInt })
      points.forEach { q ->
        val raw = safeParseColorInt(q.colorHex, fallback)
        val c0 = GradientHelper.applyAlphaToColorInt(raw, q.alpha)
        val c1 = GradientHelper.applyAlphaToColorInt(raw, 0f)
        val cx = q.x.coerceIn(0f, 1f) * safeW
        val cy = q.y.coerceIn(0f, 1f) * safeH
        val r = (q.radius.coerceIn(0.15f, 1.5f) * baseDim).coerceAtLeast(1f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
          style = Paint.Style.FILL
          alpha = alphaInt
          shader = RadialGradient(cx, cy, r, c0, c1, Shader.TileMode.CLAMP)
        }
        drawRect(0f, 0f, safeW, safeH, p)
      }
    }
  }

  private fun buildExportGradientShader(
    baseHex: String,
    endHex: String?,
    stopsHex: List<String>,
    angleDeg: Float,
    isRadial: Boolean,
    w: Float,
    h: Float,
    fallback: Int,
    stops: List<GradientStop> = emptyList(),
    vector: List<Float> = emptyList(),
  ): Shader? {
    val resolved = GradientHelper.resolveStops(baseHex, endHex, stopsHex, stops) ?: return null
    val expanded = GradientHelper.expandStops(resolved)
    val colorInts = expanded.map { GradientHelper.applyAlphaToColorInt(safeParseColorInt(it.colorHex, fallback), it.alpha) }.toIntArray()
    val positions = expanded.map { it.offset.coerceIn(0f, 1f) }.toFloatArray()
    val safeW = w.coerceAtLeast(1f)
    val safeH = h.coerceAtLeast(1f)
    val v = GradientHelper.resolveVector(vector, angleDeg)
    val ax = v[0] * safeW
    val ay = v[1] * safeH
    val bx = v[2] * safeW
    val by = v[3] * safeH
    if (isRadial) {
      val radius = kotlin.math.hypot(bx - ax, by - ay).coerceAtLeast(1f)
      return RadialGradient(
        ax,
        ay,
        radius,
        colorInts,
        positions,
        Shader.TileMode.CLAMP,
      )
    }
    return LinearGradient(
      ax,
      ay,
      bx,
      by,
      colorInts,
      positions,
      Shader.TileMode.CLAMP,
    )
  }

  private fun safeParseColorInt(hex: String, fallback: Int): Int {
    return try {
      val normalized = if (hex.startsWith("#")) hex else "#$hex"
      normalized.toColorInt()
    } catch (_: Exception) {
      fallback
    }
  }
}
