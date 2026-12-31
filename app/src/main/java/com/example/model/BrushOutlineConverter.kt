package com.example.model

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.geometry.Offset
import com.example.ui.components.BrushStrokeRenderer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Converts any [DrawStrokeElement] (procedural nib, calligraphic, marker, highlighter, tapered ink,
 * bristle, charcoal, custom image brush, or Photoshop `.abr` soft tip) into a visually identical
 * [VectorPathElement] with a normalized `0..1000` `EVEN_ODD` [VectorPathElement.compoundSvgPath],
 * preserving exact tight bounds, rotation, flips, effective opacity, blend mode, solid color, and
 * remapped gradient fills.
 */
object BrushOutlineConverter {
  private const val MAX_RASTER_DIM = 1280f
  private const val MAX_TRACE_GRID = 960
  private const val MAX_TOTAL_VERTICES = 20_000
  private const val MIN_CONTOUR_AREA_GRID = 0.5f
  private const val RDP_EPSILON_GRID = 0.35f

  fun createOutlineFromStroke(stroke: DrawStrokeElement): VectorPathElement? {
    if (stroke.points.isEmpty()) return null

    val origW = stroke.width.coerceAtLeast(1f)
    val origH = stroke.height.coerceAtLeast(1f)
    val isCustom = !stroke.customBrushStampPath.isNullOrBlank()
    val widthMult = stroke.brushKind.widthMultiplier
    val strokeW = stroke.strokeWidthPx.coerceAtLeast(1.5f)
    val scatterExtra = if (isCustom) (stroke.customBrushScatterPct / 100f) * strokeW * 2.5f else 0f
    val pad = max(strokeW * widthMult * 2.5f + scatterExtra + 16f, 64f)

    val pts =
      stroke.points.map {
        Offset(it.xFraction * origW, it.yFraction * origH)
      }

    // Strategy A: Exact zero-rasterization vector contours for custom STRETCH art brushes.
    var rawContours: List<List<Offset>>? = null
    if (isCustom && stroke.customBrushMode.equals("STRETCH", ignoreCase = true) && !stroke.customBrushUseSoftTip) {
      val stretchContours =
        BrushStrokeRenderer.buildCustomStretchVectorContours(
          points = pts,
          strokeWidthPx = strokeW,
          customBrushStampPath = stroke.customBrushStampPath.orEmpty(),
          nibAngleDeg = stroke.nibAngleDeg,
          nibRoundnessPct = stroke.nibRoundnessPct,
          flipX = stroke.customBrushFlipX,
          flipY = stroke.customBrushFlipY,
        )
      if (!stretchContours.isNullOrEmpty()) {
        rawContours = simplifySelfOverlaps(contoursToAndroidPath(stretchContours)) ?: stretchContours
      }
    }

    // Strategy B: Exact procedural Android Path unioned to eliminate self-intersection holes.
    if (rawContours.isNullOrEmpty() && !isCustom) {
      val proceduralPath =
        BrushStrokeRenderer.buildProceduralOutlineAndroidPath(
          points = pts,
          brushKind = stroke.brushKind,
          strokeWidthPx = strokeW,
          nibAngleDeg = stroke.nibAngleDeg,
          nibRoundnessPct = stroke.nibRoundnessPct,
        )
      if (proceduralPath != null) {
        val extracted = simplifySelfOverlaps(proceduralPath)
        if (!extracted.isNullOrEmpty()) {
          rawContours = extracted
        }
      }
    }

    // Strategy C: High-resolution Marching Squares fallback for textured/bristle/stamp/soft-tip brushes.
    if (rawContours.isNullOrEmpty()) {
      rawContours = traceViaHighResRaster(stroke, pts, origW, origH, pad, isCustom, strokeW)
    }

    val contours = rawContours?.filter { it.size >= 3 }.orEmpty()
    if (contours.isEmpty()) return null

    // Compute exact tight bounds from the final contours without inflating thin strokes.
    var minX = Float.POSITIVE_INFINITY
    var minY = Float.POSITIVE_INFINITY
    var maxX = Float.NEGATIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY
    for (c in contours) {
      for (p in c) {
        if (!p.x.isFinite() || !p.y.isFinite()) continue
        if (p.x < minX) minX = p.x
        if (p.x > maxX) maxX = p.x
        if (p.y < minY) minY = p.y
        if (p.y > maxY) maxY = p.y
      }
    }
    if (!minX.isFinite() || !minY.isFinite() || !maxX.isFinite() || !maxY.isFinite()) return null

    val newW = (maxX - minX).coerceAtLeast(1f)
    val newH = (maxY - minY).coerceAtLeast(1f)
    val svgD = buildCompoundSvgPath(contours, minX, minY, newW, newH)
    if (svgD.isBlank()) return null

    // Map tight crop center back through flip + rotation around original stroke center.
    val cropCenterLocalX = minX + newW * 0.5f
    val cropCenterLocalY = minY + newH * 0.5f
    var dx = cropCenterLocalX - origW * 0.5f
    var dy = cropCenterLocalY - origH * 0.5f
    if (stroke.flipX) dx = -dx
    if (stroke.flipY) dy = -dy

    val rad = stroke.rotationDeg * (PI / 180.0)
    val cosR = cos(rad).toFloat()
    val sinR = sin(rad).toFloat()
    val worldCx = stroke.x + origW * 0.5f + dx * cosR - dy * sinR
    val worldCy = stroke.y + origH * 0.5f + dx * sinR + dy * cosR

    // Remap linear/radial gradient vector & freeform points into the cropped bounds so the
    // gradient stays pinned at the exact same canvas coordinates after outline conversion.
    val remappedVector =
      if (stroke.gradientVector.size >= 4) {
        val x1 = (stroke.gradientVector[0] * origW - minX) / newW
        val y1 = (stroke.gradientVector[1] * origH - minY) / newH
        val x2 = (stroke.gradientVector[2] * origW - minX) / newW
        val y2 = (stroke.gradientVector[3] * origH - minY) / newH
        listOf(x1, y1, x2, y2)
      } else {
        stroke.gradientVector
      }
    val remappedAngle =
      if (remappedVector.size >= 4) {
        GradientHelper.angleFromVector(remappedVector, newW, newH)
      } else {
        stroke.gradientAngleDeg
      }
    val remappedPoints =
      if (stroke.gradientPoints.isNotEmpty()) {
        stroke.gradientPoints.map { pt ->
          pt.copy(
            x = (pt.x * origW - minX) / newW,
            y = (pt.y * origH - minY) / newH,
          )
        }
      } else {
        stroke.gradientPoints
      }

    // Preserve effective rendered opacity (e.g. Highlighter defaultAlpha = 0.42f, custom flow).
    val effectiveAlphaFactor =
      if (isCustom) (stroke.customBrushFlowPct.coerceIn(5f, 100f) / 100f)
      else stroke.brushKind.defaultAlpha
    val preservedOpacity = (stroke.opacity * effectiveAlphaFactor).coerceIn(0.05f, 1f)

    return VectorPathElement(
      name = "${stroke.name} Outline",
      x = worldCx - newW * 0.5f,
      y = worldCy - newH * 0.5f,
      width = newW,
      height = newH,
      rotationDeg = stroke.rotationDeg,
      opacity = preservedOpacity,
      blendMode = stroke.blendMode,
      isLocked = stroke.isLocked,
      isVisible = stroke.isVisible,
      groupId = stroke.groupId,
      comment = stroke.comment,
      linkUrl = stroke.linkUrl,
      altText = stroke.altText,
      animationKind = stroke.animationKind,
      animationDurationMs = stroke.animationDurationMs,
      flipX = stroke.flipX,
      flipY = stroke.flipY,
      nodes = emptyList(),
      isClosed = true,
      fillColorHex = stroke.colorHex,
      gradientHexEnd = stroke.gradientHexEnd,
      gradientStopsHex = stroke.gradientStopsHex,
      gradientStops = stroke.gradientStops,
      gradientVector = remappedVector,
      gradientType = stroke.gradientType,
      gradientPoints = remappedPoints,
      gradientAngleDeg = remappedAngle,
      isRadialGradient = stroke.isRadialGradient,
      strokeColorHex = stroke.colorHex,
      strokeWidthDp = 0f,
      compoundSvgPath = svgD,
    )
  }

  private fun contoursToAndroidPath(contours: List<List<Offset>>): Path {
    val path = Path()
    path.fillType = Path.FillType.WINDING
    for (c in contours) {
      if (c.size < 3) continue
      path.moveTo(c[0].x, c[0].y)
      for (i in 1 until c.size) {
        path.lineTo(c[i].x, c[i].y)
      }
      path.close()
    }
    return path
  }

  private fun simplifySelfOverlaps(rawPath: Path): List<List<Offset>>? {
    return try {
      val windingPath = Path(rawPath).apply { fillType = Path.FillType.WINDING }
      val simplified = Path()
      val unionOk = simplified.op(windingPath, Path(), Path.Op.UNION)
      val source = if (unionOk && !simplified.isEmpty) simplified else windingPath
      val bounds = RectF()
      source.computeBounds(bounds, true)
      if (bounds.isEmpty || !bounds.left.isFinite() || !bounds.top.isFinite() ||
        !bounds.right.isFinite() || !bounds.bottom.isFinite()
      ) {
        return null
      }
      val maxDim = max(bounds.width(), bounds.height()).coerceAtLeast(1f)
      val step = (maxDim / 350f).coerceIn(0.25f, 1.5f)
      val simplifyEps = (maxDim / 1800f).coerceIn(0.08f, 0.35f)
      extractContoursFromPath(source, step, simplifyEps)
    } catch (_: Throwable) {
      null
    }
  }

  private fun extractContoursFromPath(
    path: Path,
    sampleStep: Float,
    simplifyEps: Float,
  ): List<List<Offset>>? {
    val measure = PathMeasure(path, false)
    val pos = FloatArray(2)
    val out = ArrayList<List<Offset>>()
    var totalVerts = 0
    do {
      val len = measure.length
      if (len >= 0.5f) {
        val sampleCount = (len / sampleStep).roundToInt().coerceIn(8, 2400)
        val raw = ArrayList<Offset>(sampleCount)
        for (i in 0 until sampleCount) {
          val dist = (i.toFloat() / sampleCount.toFloat()) * len
          if (measure.getPosTan(dist, pos, null)) {
            val x = pos[0]
            val y = pos[1]
            if (x.isFinite() && y.isFinite()) {
              if (raw.isEmpty() || hypot(x - raw.last().x, y - raw.last().y) > 0.05f) {
                raw.add(Offset(x, y))
              }
            }
          }
        }
        if (raw.size >= 3 && hypot(raw.first().x - raw.last().x, raw.first().y - raw.last().y) <= 0.05f) {
          raw.removeAt(raw.lastIndex)
        }
        val simplified =
          if (raw.size > 12) simplifyClosedPolygon(raw, simplifyEps)
          else raw
        if (simplified.size >= 3 && totalVerts + simplified.size <= MAX_TOTAL_VERTICES) {
          out.add(simplified)
          totalVerts += simplified.size
        }
      }
    } while (measure.nextContour())
    return out.takeIf { it.isNotEmpty() }
  }

  private fun traceViaHighResRaster(
    stroke: DrawStrokeElement,
    pts: List<Offset>,
    origW: Float,
    origH: Float,
    pad: Float,
    isCustom: Boolean,
    strokeW: Float,
  ): List<List<Offset>>? {
    val localW = origW + pad * 2f
    val localH = origH + pad * 2f
    val largest = max(localW, localH).coerceAtLeast(1f)
    val renderScale = (MAX_RASTER_DIM / largest).coerceIn(0.5f, 3.0f)

    val bmpW = (localW * renderScale).roundToInt().coerceIn(8, MAX_RASTER_DIM.toInt())
    val bmpH = (localH * renderScale).roundToInt().coerceIn(8, MAX_RASTER_DIM.toInt())

    val fullBmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
    return try {
      val canvas = Canvas(fullBmp)
      canvas.save()
      canvas.scale(renderScale, renderScale)
      canvas.translate(pad, pad)

      // Render pure solid-black alpha silhouette (no gradient) so tracing sees exact coverage.
      BrushStrokeRenderer.drawBrushStrokeAndroid(
        canvas = canvas,
        points = pts,
        brushKind = stroke.brushKind,
        colorInt = Color.BLACK,
        baseAlphaInt = 255,
        strokeWidthPx = strokeW,
        nibAngleDeg = stroke.nibAngleDeg,
        nibRoundnessPct = stroke.nibRoundnessPct,
        customBrushStampPath = stroke.customBrushStampPath,
        customBrushSpacingPct = stroke.customBrushSpacingPct,
        customBrushFollowPath = stroke.customBrushFollowPath,
        customBrushTintWithColor = if (isCustom) true else stroke.customBrushTintWithColor,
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
      )
      canvas.restore()

      val isTexturedOrSoft =
        stroke.customBrushUseSoftTip ||
          stroke.brushKind == BrushKind.CHARCOAL_DRY ||
          stroke.brushKind == BrushKind.CHALK_ROUGH ||
          stroke.brushKind == BrushKind.BRISTLE_FLAT ||
          stroke.brushKind == BrushKind.BRISTLE_FAN
      val bounds = findTightOpaqueBounds(fullBmp, alphaThreshold = 24) ?: return null
      val cropX = (bounds.left - 1).coerceAtLeast(0)
      val cropY = (bounds.top - 1).coerceAtLeast(0)
      val cropR = (bounds.right + 1).coerceAtMost(bmpW - 1)
      val cropB = (bounds.bottom + 1).coerceAtMost(bmpH - 1)
      val cropW = (cropR - cropX + 1).coerceAtLeast(2)
      val cropH = (cropB - cropY + 1).coerceAtLeast(2)

      val maxCropDim = max(cropW, cropH)
      val gridScale = if (maxCropDim > MAX_TRACE_GRID) MAX_TRACE_GRID.toFloat() / maxCropDim.toFloat() else 1f
      val innerW = (cropW * gridScale).roundToInt().coerceIn(2, MAX_TRACE_GRID)
      val innerH = (cropH * gridScale).roundToInt().coerceIn(2, MAX_TRACE_GRID)
      val stepX = cropW.toFloat() / innerW.toFloat()
      val stepY = cropH.toFloat() / innerH.toFloat()

      // Pad grid by 1 zero-alpha border cell so every edge contour closes cleanly with zero cuts.
      val gw = innerW + 2
      val gh = innerH + 2
      val alphaGrid = FloatArray(gw * gh)
      val pixelBuf = IntArray(cropW)
      for (gy in 0 until innerH) {
        val srcY = (cropY + (gy * stepY).toInt()).coerceIn(0, bmpH - 1)
        fullBmp.getPixels(pixelBuf, 0, cropW, cropX, srcY, cropW, 1)
        val rowOff = (gy + 1) * gw
        for (gx in 0 until innerW) {
          val sx = (gx * stepX).toInt().coerceIn(0, cropW - 1)
          alphaGrid[rowOff + gx + 1] = Color.alpha(pixelBuf[sx]).toFloat()
        }
      }

      val isoThreshold = if (isTexturedOrSoft) 42f else 96f
      val gridLoops = marchSquaresContours(alphaGrid, gw, gh, isoThreshold)
      if (gridLoops.isEmpty()) return null

      var totalVerts = 0
      val out = ArrayList<List<Offset>>(gridLoops.size)
      for (loop in gridLoops) {
        val area = abs(signedArea(loop))
        if (area < MIN_CONTOUR_AREA_GRID) continue
        var simplified = simplifyClosedPolygon(loop, RDP_EPSILON_GRID)
        if (simplified.size < 3) continue
        if (totalVerts + simplified.size > MAX_TOTAL_VERTICES) {
          // Gently relax epsilon only for this contour instead of silently dropping it.
          simplified = simplifyClosedPolygon(loop, RDP_EPSILON_GRID * 2.2f)
        }
        if (simplified.size < 3 || totalVerts + simplified.size > MAX_TOTAL_VERTICES) continue
        val localPoly =
          simplified.map { p ->
            // Subtract the 1-cell border pad and convert accurately back to local stroke space.
            val px = cropX + (p.x - 1f) * stepX
            val py = cropY + (p.y - 1f) * stepY
            Offset(px / renderScale - pad, py / renderScale - pad)
          }
        out.add(localPoly)
        totalVerts += localPoly.size
      }
      out.takeIf { it.isNotEmpty() }
    } finally {
      if (!fullBmp.isRecycled) {
        fullBmp.recycle()
      }
    }
  }

  private fun findTightOpaqueBounds(bmp: Bitmap, alphaThreshold: Int): Rect? {
    val w = bmp.width
    val h = bmp.height
    val row = IntArray(w)
    var minX = w
    var minY = h
    var maxX = -1
    var maxY = -1
    for (y in 0 until h) {
      bmp.getPixels(row, 0, w, 0, y, w, 1)
      for (x in 0 until w) {
        if (Color.alpha(row[x]) >= alphaThreshold) {
          if (x < minX) minX = x
          if (x > maxX) maxX = x
          if (y < minY) minY = y
          if (y > maxY) maxY = y
        }
      }
    }
    return if (maxX >= minX && maxY >= minY) Rect(minX, minY, maxX, maxY) else null
  }

  private fun buildCompoundSvgPath(
    contours: List<List<Offset>>,
    minX: Float,
    minY: Float,
    newW: Float,
    newH: Float,
  ): String {
    val sb = StringBuilder(contours.size * 64)
    for (c in contours) {
      val n = c.size
      if (n < 3) continue
      val x0 = (((c[0].x - minX) / newW) * 1000f).coerceIn(0f, 1000f)
      val y0 = (((c[0].y - minY) / newH) * 1000f).coerceIn(0f, 1000f)
      sb.append(String.format(Locale.US, "M %.2f %.2f", x0, y0))
      for (i in 1 until n) {
        val xi = (((c[i].x - minX) / newW) * 1000f).coerceIn(0f, 1000f)
        val yi = (((c[i].y - minY) / newH) * 1000f).coerceIn(0f, 1000f)
        sb.append(String.format(Locale.US, " L %.2f %.2f", xi, yi))
      }
      sb.append(" Z ")
    }
    return sb.toString().trim()
  }

  private fun signedArea(poly: List<Offset>): Float {
    var sum = 0f
    val n = poly.size
    for (i in 0 until n) {
      val a = poly[i]
      val b = poly[(i + 1) % n]
      sum += a.x * b.y - b.x * a.y
    }
    return sum * 0.5f
  }

  private fun simplifyClosedPolygon(points: List<Offset>, epsilon: Float): List<Offset> {
    if (points.size <= 4) return points
    val keep = BooleanArray(points.size)
    // Pick two farthest anchor points along the loop to run open RDP cleanly on both halves.
    var farIdx = points.size / 2
    var bestDist = -1f
    val p0 = points[0]
    for (i in 1 until points.size) {
      val d = (points[i].x - p0.x) * (points[i].x - p0.x) + (points[i].y - p0.y) * (points[i].y - p0.y)
      if (d > bestDist) {
        bestDist = d
        farIdx = i
      }
    }
    keep[0] = true
    keep[farIdx] = true
    rdpMark(points, 0, farIdx, epsilon, keep)
    rdpMarkWrap(points, farIdx, points.size, epsilon, keep)
    val result = ArrayList<Offset>()
    for (i in points.indices) {
      if (keep[i]) result.add(points[i])
    }
    return result
  }

  private fun rdpMark(pts: List<Offset>, start: Int, end: Int, eps: Float, keep: BooleanArray) {
    if (end <= start + 1) return
    val a = pts[start]
    val b = pts[end]
    var maxD = -1f
    var idx = -1
    for (i in start + 1 until end) {
      val d = perpendicularDistance(pts[i], a, b)
      if (d > maxD) {
        maxD = d
        idx = i
      }
    }
    if (maxD > eps && idx >= 0) {
      keep[idx] = true
      rdpMark(pts, start, idx, eps, keep)
      rdpMark(pts, idx, end, eps, keep)
    }
  }

  private fun rdpMarkWrap(pts: List<Offset>, start: Int, endExclusive: Int, eps: Float, keep: BooleanArray) {
    if (endExclusive <= start + 1) return
    val a = pts[start]
    val b = pts[0]
    var maxD = -1f
    var idx = -1
    for (i in start + 1 until endExclusive) {
      val d = perpendicularDistance(pts[i], a, b)
      if (d > maxD) {
        maxD = d
        idx = i
      }
    }
    if (maxD > eps && idx >= 0) {
      keep[idx] = true
      rdpMark(pts, start, idx, eps, keep)
      rdpMarkWrap(pts, idx, endExclusive, eps, keep)
    }
  }

  private fun perpendicularDistance(p: Offset, a: Offset, b: Offset): Float {
    val dx = b.x - a.x
    val dy = b.y - a.y
    val lenSq = dx * dx + dy * dy
    if (lenSq <= 1e-6f) return hypot(p.x - a.x, p.y - a.y)
    return abs(dy * p.x - dx * p.y + b.x * a.y - b.y * a.x) / kotlin.math.sqrt(lenSq)
  }

  /**
   * High-resolution Marching Squares with bilinear edge interpolation and hash-stitched closed
   * contour loops. Operates on a zero-padded alpha grid so no boundary strokes are ever clipped.
   */
  private fun marchSquaresContours(
    grid: FloatArray,
    gw: Int,
    gh: Int,
    iso: Float,
  ): List<List<Offset>> {
    fun interp(v1: Float, v2: Float): Float {
      val d = v2 - v1
      return if (abs(d) < 1e-5f) 0.5f else ((iso - v1) / d).coerceIn(0f, 1f)
    }

    // Edge IDs encoded as Long: horizontal edge (x,y)-(x+1,y) has dir=0; vertical edge (x,y)-(x,y+1) has dir=1.
    fun hEdgeKey(x: Int, y: Int): Long = (y.toLong() shl 20) or (x.toLong() shl 1)
    fun vEdgeKey(x: Int, y: Int): Long = (y.toLong() shl 20) or (x.toLong() shl 1) or 1L

    val edgePos = HashMap<Long, Offset>()
    val adj = HashMap<Long, MutableList<Long>>()

    fun addSegment(k1: Long, p1: Offset, k2: Long, p2: Offset) {
      edgePos.putIfAbsent(k1, p1)
      edgePos.putIfAbsent(k2, p2)
      adj.getOrPut(k1) { ArrayList(2) }.add(k2)
      adj.getOrPut(k2) { ArrayList(2) }.add(k1)
    }

    for (y in 0 until gh - 1) {
      val row0 = y * gw
      val row1 = (y + 1) * gw
      for (x in 0 until gw - 1) {
        val vTL = grid[row0 + x]
        val vTR = grid[row0 + x + 1]
        val vBR = grid[row1 + x + 1]
        val vBL = grid[row1 + x]
        var mask = 0
        if (vTL >= iso) mask = mask or 8
        if (vTR >= iso) mask = mask or 4
        if (vBR >= iso) mask = mask or 2
        if (vBL >= iso) mask = mask or 1
        if (mask == 0 || mask == 15) continue

        val topK = hEdgeKey(x, y)
        val rightK = vEdgeKey(x + 1, y)
        val botK = hEdgeKey(x, y + 1)
        val leftK = vEdgeKey(x, y)

        val topP by lazy(LazyThreadSafetyMode.NONE) { Offset(x + interp(vTL, vTR), y.toFloat()) }
        val rightP by lazy(LazyThreadSafetyMode.NONE) { Offset((x + 1).toFloat(), y + interp(vTR, vBR)) }
        val botP by lazy(LazyThreadSafetyMode.NONE) { Offset(x + interp(vBL, vBR), (y + 1).toFloat()) }
        val leftP by lazy(LazyThreadSafetyMode.NONE) { Offset(x.toFloat(), y + interp(vTL, vBL)) }

        when (mask) {
          1, 14 -> addSegment(leftK, leftP, botK, botP)
          2, 13 -> addSegment(botK, botP, rightK, rightP)
          3, 12 -> addSegment(leftK, leftP, rightK, rightP)
          4, 11 -> addSegment(topK, topP, rightK, rightP)
          6, 9 -> addSegment(topK, topP, botK, botP)
          7, 8 -> addSegment(leftK, leftP, topK, topP)
          5 -> {
            val avg = (vTL + vTR + vBR + vBL) * 0.25f
            if (avg >= iso) {
              addSegment(leftK, leftP, topK, topP)
              addSegment(botK, botP, rightK, rightP)
            } else {
              addSegment(leftK, leftP, botK, botP)
              addSegment(topK, topP, rightK, rightP)
            }
          }
          10 -> {
            val avg = (vTL + vTR + vBR + vBL) * 0.25f
            if (avg >= iso) {
              addSegment(leftK, leftP, botK, botP)
              addSegment(topK, topP, rightK, rightP)
            } else {
              addSegment(leftK, leftP, topK, topP)
              addSegment(botK, botP, rightK, rightP)
            }
          }
        }
      }
    }

    val visited = HashSet<Long>(edgePos.size)
    val loops = ArrayList<List<Offset>>()
    for (startKey in adj.keys) {
      if (startKey in visited) continue
      val poly = ArrayList<Offset>()
      var prev = -1L
      var curr = startKey
      var safety = 0
      val maxSteps = edgePos.size + 4
      while (safety++ < maxSteps) {
        visited.add(curr)
        val p = edgePos[curr] ?: break
        poly.add(p)
        val nbrs = adj[curr] ?: break
        val next =
          when {
            nbrs.size == 1 -> nbrs[0]
            nbrs[0] != prev -> nbrs[0]
            else -> nbrs[1]
          }
        if (next == startKey) break
        if (next in visited) break
        prev = curr
        curr = next
      }
      if (poly.size >= 3) {
        loops.add(poly)
      }
    }
    return loops
  }
}
