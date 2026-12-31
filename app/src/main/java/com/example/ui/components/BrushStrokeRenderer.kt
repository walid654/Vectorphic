package com.example.ui.components

import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.example.model.BrushKind
import com.example.model.CustomBrushBitmapCache
import com.example.model.CustomBrushRenderMode
import com.example.model.CustomBrushVectorArt
import com.example.model.CustomBrushVectorizer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object BrushStrokeRenderer {

  data class CubicSegment(
    val p0: Offset,
    val c1: Offset,
    val c2: Offset,
    val p3: Offset,
  )

  private data class SpineSample(
    val pos: Offset,
    val tangent: Offset,
  )

  private class BrushDrawScratch {
    val vecPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
      }
    val bmpPaint =
      Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    val strokePaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
      }
    val xferPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        xfermode = android.graphics.PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
      }
    val srcRect = Rect()
    val dstRect = RectF()
    val warpedPath = android.graphics.Path()
    val strandPath = android.graphics.Path()
    var lastFilterRgb: Int = -1
    var lastColorFilter: PorterDuffColorFilter? = null
    var nx = FloatArray(140)
    var ny = FloatArray(140)
    var tmpX = FloatArray(140)
    var tmpY = FloatArray(140)
    var meshVerts = FloatArray(0)

    fun ensureNormalCapacity(n: Int) {
      if (nx.size < n) {
        val cap = max(n, nx.size * 2)
        nx = FloatArray(cap)
        ny = FloatArray(cap)
        tmpX = FloatArray(cap)
        tmpY = FloatArray(cap)
      }
    }

    fun ensureMeshCapacity(needed: Int): FloatArray {
      if (meshVerts.size < needed) {
        meshVerts = FloatArray(needed)
      }
      return meshVerts
    }

    fun colorFilterFor(rgb: Int): PorterDuffColorFilter {
      val cached = lastColorFilter
      if (cached != null && lastFilterRgb == rgb) return cached
      val created = PorterDuffColorFilter((0xFF shl 24) or rgb, PorterDuff.Mode.SRC_IN)
      lastFilterRgb = rgb
      lastColorFilter = created
      return created
    }
  }

  private val drawScratch =
    object : ThreadLocal<BrushDrawScratch>() {
      override fun initialValue(): BrushDrawScratch = BrushDrawScratch()
    }

  private fun scratch(): BrushDrawScratch = drawScratch.get() ?: BrushDrawScratch()

  private fun hash01(seed: Int): Float {
    var x = seed * 374761393 + 668265263
    x = (x xor (x ushr 13)) * 1274126177
    x = x xor (x ushr 16)
    return ((x ushr 1) and 0x7FFFFFFF).toFloat() / Int.MAX_VALUE.toFloat()
  }

  /**
   * Adobe Illustrator-style automatic post-stroke smoothing applied the moment a freehand stroke
   * finishes. During active dragging the live stroke tracks the finger directly; on release this
   * removes hand tremor/jitter via corner-preserving Taubin curve fairing and Ramer-Douglas-Peucker
   * anchor reduction so committed strokes become silky smooth true cubic Bezier curves at any zoom.
   */
  fun smoothDrawnStroke(
    rawPoints: List<Offset>,
    effectiveStrokeWidth: Float,
  ): List<Offset> {
    if (rawPoints.size <= 2) return rawPoints

    val dedup = ArrayList<Offset>(rawPoints.size)
    dedup.add(rawPoints.first())
    for (i in 1 until rawPoints.lastIndex) {
      val prev = dedup.last()
      val curr = rawPoints[i]
      if (hypot(curr.x - prev.x, curr.y - prev.y) >= 0.4f) {
        dedup.add(curr)
      }
    }
    val lastRaw = rawPoints.last()
    if (hypot(lastRaw.x - dedup.last().x, lastRaw.y - dedup.last().y) >= 0.4f || dedup.size == 1) {
      dedup.add(lastRaw)
    } else {
      dedup[dedup.lastIndex] = lastRaw
    }
    if (dedup.size <= 2) return dedup

    var totalLen = 0f
    for (i in 1 until dedup.size) {
      totalLen += hypot(dedup[i].x - dedup[i - 1].x, dedup[i].y - dedup[i - 1].y)
    }
    if (totalLen < 2.0f) {
      return listOf(dedup.first(), dedup.last())
    }

    // Uniform arc-length resampling so fast/slow drawing segments receive balanced smoothing
    val resampleStep = (totalLen / 280f).coerceIn(1.5f, 4.0f)
    val resampled = samplePolyline(dedup, resampleStep)
    if (resampled.size <= 2) return resampled

    // Compute cumulative arc lengths on resampled curve
    val cumDist = FloatArray(resampled.size)
    for (i in 1 until resampled.size) {
      cumDist[i] = cumDist[i - 1] + hypot(
        resampled[i].x - resampled[i - 1].x,
        resampled[i].y - resampled[i - 1].y,
      )
    }

    // Detect intentional sharp corners over an 18px chord window (ignores hand tremor zig-zags)
    val cornerFlag = BooleanArray(resampled.size)
    val cornerCos = FloatArray(resampled.size) { 1f }
    val chordWindow = min(18f, totalLen * 0.18f).coerceAtLeast(6f)
    val endGuard = min(16f, totalLen * 0.12f)
    for (i in 1 until resampled.lastIndex) {
      val s = cumDist[i]
      if (s < endGuard || totalLen - s < endGuard) continue
      var bIdx = i
      while (bIdx > 0 && s - cumDist[bIdx] < chordWindow) bIdx--
      var fIdx = i
      while (fIdx < resampled.lastIndex && cumDist[fIdx] - s < chordWindow) fIdx++
      val v1x = resampled[i].x - resampled[bIdx].x
      val v1y = resampled[i].y - resampled[bIdx].y
      val v2x = resampled[fIdx].x - resampled[i].x
      val v2y = resampled[fIdx].y - resampled[i].y
      val l1 = hypot(v1x, v1y)
      val l2 = hypot(v2x, v2y)
      if (l1 > 1e-3f && l2 > 1e-3f) {
        val dot = (v1x * v2x + v1y * v2y) / (l1 * l2)
        cornerCos[i] = dot
      }
    }
    // Keep only local sharpest vertices with true directional reversal (turn > ~100 deg)
    for (i in 2 until resampled.lastIndex - 1) {
      val d = cornerCos[i]
      if (d < -0.17f && d <= cornerCos[i - 1] && d <= cornerCos[i + 1]) {
        cornerFlag[i] = true
      }
    }

    // Corner-preserving Taubin curve fairing (eliminates wobble without shrinking arcs)
    val pts = resampled.toMutableList()
    val tmp = MutableList(pts.size) { pts[it] }
    fun taubinPass(factor: Float) {
      tmp[0] = pts[0]
      tmp[pts.lastIndex] = pts.last()
      for (i in 1 until pts.lastIndex) {
        if (cornerFlag[i]) {
          tmp[i] = pts[i]
        } else {
          val avgX = (pts[i - 1].x + pts[i + 1].x) * 0.5f
          val avgY = (pts[i - 1].y + pts[i + 1].y) * 0.5f
          tmp[i] = Offset(
            pts[i].x + factor * (avgX - pts[i].x),
            pts[i].y + factor * (avgY - pts[i].y),
          )
        }
      }
      for (i in pts.indices) pts[i] = tmp[i]
    }

    repeat(14) {
      taubinPass(0.50f)
      taubinPass(-0.48f)
    }
    // 2 gentle Laplacian passes for guaranteed sub-pixel continuity
    repeat(2) {
      taubinPass(0.50f)
    }

    // Corner-preserving Ramer-Douglas-Peucker simplification into clean curve anchors
    val baseEps = (effectiveStrokeWidth * 0.22f).coerceIn(3.5f, 8.5f)
    val eps = min(baseEps, (totalLen * 0.04f).coerceAtLeast(1.2f))

    val pinnedIndices = ArrayList<Int>()
    pinnedIndices.add(0)
    for (i in 1 until pts.lastIndex) {
      if (cornerFlag[i]) pinnedIndices.add(i)
    }
    pinnedIndices.add(pts.lastIndex)

    val simplified = ArrayList<Offset>()
    val simplifiedCorner = ArrayList<Boolean>()
    simplified.add(pts[0])
    simplifiedCorner.add(false)

    for (seg in 0 until pinnedIndices.lastIndex) {
      val sIdx = pinnedIndices[seg]
      val eIdx = pinnedIndices[seg + 1]
      val keep = BooleanArray(pts.size)
      rdpMark(pts, sIdx, eIdx, eps, keep)
      for (i in (sIdx + 1)..eIdx) {
        if (keep[i] || i == eIdx) {
          simplified.add(pts[i])
          simplifiedCorner.add(cornerFlag[i] && i != pts.lastIndex)
        }
      }
    }

    if (simplified.size <= 2) return simplified

    // Remove tight adjacent non-corner clusters so Catmull-Rom tangents stay evenly conditioned
    val minSpacing = max(2.0f, eps * 0.6f)
    val cleaned = ArrayList<Offset>(simplified.size)
    cleaned.add(simplified.first())
    for (i in 1 until simplified.lastIndex) {
      val pt = simplified[i]
      val prev = cleaned.last()
      val nextDist = hypot(simplified.last().x - pt.x, simplified.last().y - pt.y)
      if (simplifiedCorner[i] || (hypot(pt.x - prev.x, pt.y - prev.y) >= minSpacing && nextDist >= minSpacing * 0.5f)) {
        cleaned.add(pt)
      }
    }
    cleaned.add(simplified.last())
    return cleaned
  }

  private fun rdpMark(
    pts: List<Offset>,
    start: Int,
    end: Int,
    eps: Float,
    keep: BooleanArray,
  ) {
    if (end - start <= 1) return
    val a = pts[start]
    val b = pts[end]
    val dx = b.x - a.x
    val dy = b.y - a.y
    val lenSq = dx * dx + dy * dy
    var maxDist = -1f
    var maxIdx = -1
    for (i in (start + 1) until end) {
      val p = pts[i]
      val dist =
        if (lenSq < 1e-6f) {
          hypot(p.x - a.x, p.y - a.y)
        } else {
          abs(dx * (a.y - p.y) - (a.x - p.x) * dy) / sqrt(lenSq)
        }
      if (dist > maxDist) {
        maxDist = dist
        maxIdx = i
      }
    }
    if (maxDist > eps && maxIdx != -1) {
      keep[maxIdx] = true
      rdpMark(pts, start, maxIdx, eps, keep)
      rdpMark(pts, maxIdx, end, eps, keep)
    }
  }

  /**
   * Converts curve anchor points into true Centripetal Catmull-Rom (alpha = 0.5) Cubic Bezier
   * segments, splitting cleanly only at deliberate sharp corners (> 100 deg reversals).
   */
  fun buildCatmullRomCubics(points: List<Offset>): List<CubicSegment> {
    if (points.size < 2) return emptyList()
    if (points.size == 2) {
      val a = points[0]
      val b = points[1]
      val c1 = Offset(a.x + (b.x - a.x) / 3f, a.y + (b.y - a.y) / 3f)
      val c2 = Offset(a.x + (b.x - a.x) * (2f / 3f), a.y + (b.y - a.y) * (2f / 3f))
      return listOf(CubicSegment(a, c1, c2, b))
    }

    // Identify deliberate sharp corners so smooth loops stay G1 while sharp 'V' vertices stay crisp
    val splitCorners = ArrayList<Int>()
    for (i in 1 until points.lastIndex) {
      val a = points[i - 1]
      val b = points[i]
      val c = points[i + 1]
      val dx1 = b.x - a.x
      val dy1 = b.y - a.y
      val dx2 = c.x - b.x
      val dy2 = c.y - b.y
      val l1 = hypot(dx1, dy1)
      val l2 = hypot(dx2, dy2)
      if (l1 >= 1.5f && l2 >= 1.5f) {
        val dot = (dx1 * dx2 + dy1 * dy2) / (l1 * l2)
        if (dot < -0.22f) {
          splitCorners.add(i)
        }
      }
    }

    val chains = ArrayList<List<Offset>>()
    var startIdx = 0
    for (cIdx in splitCorners) {
      if (cIdx > startIdx) {
        chains.add(points.subList(startIdx, cIdx + 1))
      }
      startIdx = cIdx
    }
    if (startIdx < points.lastIndex) {
      chains.add(points.subList(startIdx, points.size))
    }

    val segments = ArrayList<CubicSegment>(points.size)
    for (chain in chains) {
      if (chain.size < 2) continue
      if (chain.size == 2) {
        val a = chain[0]
        val b = chain[1]
        segments.add(
          CubicSegment(
            p0 = a,
            c1 = Offset(a.x + (b.x - a.x) / 3f, a.y + (b.y - a.y) / 3f),
            c2 = Offset(a.x + (b.x - a.x) * (2f / 3f), a.y + (b.y - a.y) * (2f / 3f)),
            p3 = b,
          )
        )
        continue
      }
      val phantomStart = Offset(chain[0].x * 2f - chain[1].x, chain[0].y * 2f - chain[1].y)
      val phantomEnd = Offset(
        chain.last().x * 2f - chain[chain.lastIndex - 1].x,
        chain.last().y * 2f - chain[chain.lastIndex - 1].y,
      )
      for (i in 0 until chain.lastIndex) {
        val p0 = if (i == 0) phantomStart else chain[i - 1]
        val p1 = chain[i]
        val p2 = chain[i + 1]
        val p3 = if (i + 1 == chain.lastIndex) phantomEnd else chain[i + 2]

        val d1 = hypot(p1.x - p0.x, p1.y - p0.y).coerceAtLeast(1e-3f)
        val d2 = hypot(p2.x - p1.x, p2.y - p1.y).coerceAtLeast(1e-3f)
        val d3 = hypot(p3.x - p2.x, p3.y - p2.y).coerceAtLeast(1e-3f)

        val u1 = sqrt(d1)
        val u2 = sqrt(d2)
        val u3 = sqrt(d3)

        var m1x = u2 * ((p1.x - p0.x) / u1 - (p2.x - p0.x) / (u1 + u2) + (p2.x - p1.x) / u2)
        var m1y = u2 * ((p1.y - p0.y) / u1 - (p2.y - p0.y) / (u1 + u2) + (p2.y - p1.y) / u2)
        var m2x = u2 * ((p2.x - p1.x) / u2 - (p3.x - p1.x) / (u2 + u3) + (p3.x - p2.x) / u3)
        var m2y = u2 * ((p2.y - p1.y) / u2 - (p3.y - p1.y) / (u2 + u3) + (p3.y - p2.y) / u3)

        val maxHandle = d2 * 0.65f * 3f
        val m1Len = hypot(m1x, m1y)
        if (m1Len > maxHandle && m1Len > 1e-4f) {
          val s = maxHandle / m1Len
          m1x *= s
          m1y *= s
        }
        val m2Len = hypot(m2x, m2y)
        if (m2Len > maxHandle && m2Len > 1e-4f) {
          val s = maxHandle / m2Len
          m2x *= s
          m2y *= s
        }

        val c1 = Offset(p1.x + m1x / 3f, p1.y + m1y / 3f)
        val c2 = Offset(p2.x - m2x / 3f, p2.y - m2y / 3f)
        segments.add(CubicSegment(p1, c1, c2, p2))
      }
    }
    return segments
  }

  private fun sampleCubicSpineWithTangents(points: List<Offset>, stepPx: Float): List<SpineSample> {
    val cubics = buildCatmullRomCubics(points)
    if (cubics.isEmpty()) return emptyList()

    val samples = ArrayList<SpineSample>(cubics.size * 16)
    val safeStep = stepPx.coerceIn(0.8f, 3.0f)
    val perSegCap = (2200 / cubics.size.coerceAtLeast(1)).coerceIn(6, 48)

    for (segIdx in cubics.indices) {
      val seg = cubics[segIdx]
      val chord = hypot(seg.p3.x - seg.p0.x, seg.p3.y - seg.p0.y)
      val ctrlLen =
        hypot(seg.c1.x - seg.p0.x, seg.c1.y - seg.p0.y) +
          hypot(seg.c2.x - seg.c1.x, seg.c2.y - seg.c1.y) +
          hypot(seg.p3.x - seg.c2.x, seg.p3.y - seg.c2.y)
      val approxLen = max(chord, ctrlLen * 0.85f)
      val steps = (approxLen / safeStep).toInt().coerceIn(6, perSegCap)
      val startStep = if (segIdx == 0) 0 else 1

      for (s in startStep..steps) {
        val t = s.toFloat() / steps.toFloat()
        val mt = 1f - t
        val mt2 = mt * mt
        val t2 = t * t

        val b0 = mt2 * mt
        val b1 = 3f * mt2 * t
        val b2 = 3f * mt * t2
        val b3 = t2 * t
        val pos = Offset(
          b0 * seg.p0.x + b1 * seg.c1.x + b2 * seg.c2.x + b3 * seg.p3.x,
          b0 * seg.p0.y + b1 * seg.c1.y + b2 * seg.c2.y + b3 * seg.p3.y,
        )

        val d1x = seg.c1.x - seg.p0.x
        val d1y = seg.c1.y - seg.p0.y
        val d2x = seg.c2.x - seg.c1.x
        val d2y = seg.c2.y - seg.c1.y
        val d3x = seg.p3.x - seg.c2.x
        val d3y = seg.p3.y - seg.c2.y

        var tx = 3f * mt2 * d1x + 6f * mt * t * d2x + 3f * t2 * d3x
        var ty = 3f * mt2 * d1y + 6f * mt * t * d2y + 3f * t2 * d3y
        var tLen = hypot(tx, ty)
        if (tLen < 1e-4f) {
          tx = seg.p3.x - seg.p0.x
          ty = seg.p3.y - seg.p0.y
          tLen = hypot(tx, ty).coerceAtLeast(1e-4f)
        }
        val tangent = Offset(tx / tLen, ty / tLen)
        if (samples.isEmpty() || hypot(pos.x - samples.last().pos.x, pos.y - samples.last().pos.y) >= 0.15f) {
          samples.add(SpineSample(pos, tangent))
        }
      }
    }
    return samples
  }

  /**
   * Renders a freehand brush stroke on a Compose [DrawScope].
   * When [isLivePreview] is true (while dragging), tracks raw touch points directly;
   * committed strokes render with true Centripetal Catmull-Rom cubic Bezier splines and
   * smooth Minkowski calligraphic elliptical nib envelopes so zoomed edges remain razor-sharp.
   */
  fun DrawScope.drawBrushStroke(
    points: List<Offset>,
    brushKind: BrushKind,
    baseColor: Color,
    strokeWidthPx: Float,
    nibAngleDeg: Float = brushKind.defaultNibAngleDeg,
    nibRoundnessPct: Float = brushKind.defaultNibRoundnessPct,
    isLivePreview: Boolean = false,
    customBrushStampPath: String? = null,
    customBrushSpacingPct: Float = 14f,
    customBrushFollowPath: Boolean = true,
    customBrushTintWithColor: Boolean = false,
    customBrushMode: String = "STAMP",
    customBrushUseSoftTip: Boolean = false,
    customBrushScatterPct: Float = 0f,
    customBrushScatterCount: Int = 1,
    customBrushSizeJitterPct: Float = 0f,
    customBrushAngleJitterPct: Float = 0f,
    customBrushFlowPct: Float = 100f,
    customBrushFlipX: Boolean = false,
    customBrushFlipY: Boolean = false,
    customBrushSeed: Int = 1337,
    gradientShader: android.graphics.Shader? = null,
    gradientBoundsW: Float = 0f,
    gradientBoundsH: Float = 0f,
  ) {
    if (points.isEmpty()) return
    if (gradientShader != null && gradientBoundsW > 0f && gradientBoundsH > 0f) {
      val nativeCanvas = drawContext.canvas.nativeCanvas
      val scatterPad =
        if (!customBrushStampPath.isNullOrBlank()) strokeWidthPx * (customBrushScatterPct.coerceIn(0f, 300f) / 100f) else 0f
      val pad = max(strokeWidthPx * brushKind.widthMultiplier * 2.5f + scatterPad + 16f, 48f)
      val save =
        nativeCanvas.saveLayer(-pad, -pad, gradientBoundsW + pad, gradientBoundsH + pad, null)
      try {
        drawBrushStrokeAndroid(
          canvas = nativeCanvas,
          points = points,
          brushKind = brushKind,
          colorInt = baseColor.copy(alpha = 1f).toArgb(),
          baseAlphaInt = (baseColor.alpha * 255f).roundToInt().coerceIn(0, 255),
          strokeWidthPx = strokeWidthPx,
          nibAngleDeg = nibAngleDeg,
          nibRoundnessPct = nibRoundnessPct,
          customBrushStampPath = customBrushStampPath,
          customBrushSpacingPct = customBrushSpacingPct,
          customBrushFollowPath = customBrushFollowPath,
          customBrushTintWithColor = if (!customBrushStampPath.isNullOrBlank()) true else customBrushTintWithColor,
          customBrushMode = customBrushMode,
          customBrushUseSoftTip = customBrushUseSoftTip,
          customBrushScatterPct = customBrushScatterPct,
          customBrushScatterCount = customBrushScatterCount,
          customBrushSizeJitterPct = customBrushSizeJitterPct,
          customBrushAngleJitterPct = customBrushAngleJitterPct,
          customBrushFlowPct = customBrushFlowPct,
          customBrushFlipX = customBrushFlipX,
          customBrushFlipY = customBrushFlipY,
          customBrushSeed = customBrushSeed,
        )
        val xp = scratch().xferPaint
        xp.shader = gradientShader
        xp.alpha = 255
        nativeCanvas.drawRect(-pad, -pad, gradientBoundsW + pad, gradientBoundsH + pad, xp)
        xp.shader = null
      } finally {
        nativeCanvas.restoreToCount(save)
      }
      return
    }
    if (!customBrushStampPath.isNullOrBlank()) {
      val vectorArt =
        if (customBrushUseSoftTip) null else CustomBrushVectorizer.getOrTrace(customBrushStampPath)
      val androidStamp =
        if (customBrushTintWithColor && !customBrushUseSoftTip) {
          CustomBrushBitmapCache.getVectorMaskBitmap(customBrushStampPath)
            ?: CustomBrushBitmapCache.getAndroidBitmap(customBrushStampPath)
        } else {
          CustomBrushBitmapCache.getAndroidBitmap(customBrushStampPath)
        }
      if (vectorArt != null || androidStamp != null) {
        drawCustomImageBrushAndroid(
          canvas = drawContext.canvas.nativeCanvas,
          points = points,
          stamp = androidStamp,
          vectorArt = vectorArt,
          colorInt = baseColor.copy(alpha = 1f).toArgb(),
          baseAlphaInt = (baseColor.alpha * 255f).roundToInt().coerceIn(0, 255),
          strokeWidthPx = strokeWidthPx,
          nibAngleDeg = nibAngleDeg,
          nibRoundnessPct = nibRoundnessPct,
          spacingPct = customBrushSpacingPct,
          followPath = customBrushFollowPath,
          tintWithColor = customBrushTintWithColor,
          mode = customBrushMode,
          useSoftTip = customBrushUseSoftTip,
          scatterPct = customBrushScatterPct,
          scatterCount = customBrushScatterCount,
          sizeJitterPct = customBrushSizeJitterPct,
          angleJitterPct = customBrushAngleJitterPct,
          flowPct = customBrushFlowPct,
          flipX = customBrushFlipX,
          flipY = customBrushFlipY,
          seed = customBrushSeed,
          isLivePreview = isLivePreview,
        )
        return
      }
    }
    val width = (strokeWidthPx * brushKind.widthMultiplier).coerceAtLeast(1.5f)
    val roundness = nibRoundnessPct.coerceIn(1f, 100f) / 100f
    val color = baseColor.copy(alpha = (baseColor.alpha * brushKind.defaultAlpha).coerceIn(0f, 1f))
    val angleRad = -nibAngleDeg * (PI.toFloat() / 180f)

    if (points.size == 1) {
      drawNibStamp(points.first(), width, roundness, nibAngleDeg, color)
      return
    }

    if (isLivePreview) {
      drawLivePreviewCompose(points, brushKind, color, width, roundness, angleRad, nibAngleDeg)
      return
    }

    when (brushKind) {
      BrushKind.CHARCOAL_DRY, BrushKind.CHALK_ROUGH -> {
        drawCharcoalCompose(
          points = points,
          width = width,
          roundness = roundness,
          angleRad = angleRad,
          angleDeg = nibAngleDeg,
          color = color,
          isChalk = brushKind == BrushKind.CHALK_ROUGH,
        )
      }
      BrushKind.BRISTLE_FLAT, BrushKind.BRISTLE_FAN -> {
        drawBristleCompose(points, width, angleRad, color, isFan = brushKind == BrushKind.BRISTLE_FAN)
      }
      BrushKind.INK_TAPER -> {
        val outline = buildTaperedInkEnvelope(points, width)
        if (outline != null) {
          drawPath(path = outline.toComposePath(), color = color)
        } else {
          drawCircle(color = color, radius = width * 0.2f, center = points.first())
        }
      }
      else -> {
        if (roundness >= 0.96f) {
          val path = buildCubicComposePath(points)
          val cap = if (brushKind == BrushKind.HIGHLIGHTER) StrokeCap.Square else StrokeCap.Round
          drawPath(path = path, color = color, style = Stroke(width = width, cap = cap, join = StrokeJoin.Round))
        } else {
          val outline = buildCalligraphicEnvelope(points, width, roundness, nibAngleDeg)
          if (outline != null) {
            drawPath(path = outline.toComposePath(), color = color)
          } else {
            drawNibStamp(points.first(), width, roundness, nibAngleDeg, color)
          }
        }
      }
    }
  }

  private fun DrawScope.drawLivePreviewCompose(
    points: List<Offset>,
    brushKind: BrushKind,
    color: Color,
    width: Float,
    roundness: Float,
    angleRad: Float,
    angleDeg: Float,
  ) {
    when (brushKind) {
      BrushKind.BRISTLE_FLAT, BrushKind.BRISTLE_FAN -> {
        val isFan = brushKind == BrushKind.BRISTLE_FAN
        val strands = if (isFan) 9 else 7
        val cosA = cos(angleRad)
        val sinA = sin(angleRad)
        val halfSpan = width * (if (isFan) 0.58f else 0.45f)
        val strandWidth = (width / strands * (if (isFan) 0.72f else 1.05f)).coerceAtLeast(1.1f)
        for (s in 0 until strands) {
          val frac = if (strands == 1) 0f else (s.toFloat() / (strands - 1).toFloat()) * 2f - 1f
          val offDist = frac * halfSpan
          val dx = offDist * cosA
          val dy = offDist * sinA
          val path = Path().apply {
            moveTo(points.first().x + dx, points.first().y + dy)
            for (i in 1 until points.size) {
              lineTo(points[i].x + dx, points[i].y + dy)
            }
          }
          drawPath(
            path = path,
            color = color.copy(alpha = color.alpha * 0.65f),
            style = Stroke(width = strandWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
          )
        }
      }
      BrushKind.INK_TAPER -> {
        val outline = buildTaperedInkEnvelope(points, width, useCubic = false)
        if (outline != null) {
          drawPath(path = outline.toComposePath(), color = color)
        } else {
          drawCircle(color = color, radius = width * 0.2f, center = points.first())
        }
      }
      else -> {
        if (roundness < 0.96f) {
          val outline = buildCalligraphicEnvelope(points, width, roundness, angleDeg, useCubic = false)
          if (outline != null) {
            drawPath(path = outline.toComposePath(), color = color)
          } else {
            drawNibStamp(points.last(), width, roundness, angleDeg, color)
          }
        } else {
          // Direct raw polyline preview while dragging (shows authentic hand wobble before auto-smoothing on release)
          val rawPath = Path().apply {
            moveTo(points.first().x, points.first().y)
            for (i in 1 until points.size) {
              lineTo(points[i].x, points[i].y)
            }
          }
          val cap = if (brushKind == BrushKind.HIGHLIGHTER) StrokeCap.Square else StrokeCap.Round
          drawPath(
            path = rawPath,
            color = color,
            style = Stroke(width = width, cap = cap, join = StrokeJoin.Round),
          )
        }
      }
    }
  }

  private fun DrawScope.drawNibStamp(
    center: Offset,
    width: Float,
    roundness: Float,
    angleDeg: Float,
    color: Color,
  ) {
    val h = (width * roundness).coerceAtLeast(1.2f)
    if (roundness >= 0.96f || (abs(angleDeg) < 0.5f && h >= width * 0.96f)) {
      drawCircle(color = color, radius = width / 2f, center = center)
    } else {
      rotate(degrees = -angleDeg, pivot = center) {
        drawOval(
          color = color,
          topLeft = Offset(center.x - width / 2f, center.y - h / 2f),
          size = Size(width, h),
        )
      }
    }
  }

  private fun DrawScope.drawCharcoalCompose(
    points: List<Offset>,
    width: Float,
    roundness: Float,
    angleRad: Float,
    angleDeg: Float,
    color: Color,
    isChalk: Boolean,
  ) {
    val step = max(1.8f, width * 0.16f)
    val samples = sampleCubicSpineWithTangents(points, stepPx = step)
    val cosA = cos(angleRad)
    val sinA = sin(angleRad)
    val halfW = width * 0.52f
    val grains = if (isChalk) 14 else 11

    val basePath = buildCubicComposePath(points)
    drawPath(
      path = basePath,
      color = color.copy(alpha = color.alpha * (if (isChalk) 0.42f else 0.55f)),
      style = Stroke(width = (width * (0.55f + roundness * 0.2f)).coerceAtLeast(1.5f), cap = StrokeCap.Round, join = StrokeJoin.Round),
    )

    for (i in samples.indices) {
      val p = samples[i].pos
      val coreAlpha = (0.22f + 0.30f * hash01(i * 19 + 3)) * color.alpha
      val coreR = width * (0.28f + 0.14f * hash01(i * 13 + 7))
      drawNibStamp(p, coreR * 2f, (roundness * 0.72f).coerceIn(0.2f, 0.9f), angleDeg, color.copy(alpha = coreAlpha))

      for (g in 0 until grains) {
        val r1 = hash01(i * 97 + g * 31 + 11) * 2f - 1f
        val r2 = hash01(i * 73 + g * 43 + 29) * 2f - 1f
        val densityMask = 1f - abs(r1) * 0.65f
        if (hash01(i * 53 + g * 17 + 5) > densityMask) continue
        val alongNib = r1 * halfW
        val perpNib = r2 * (width * if (isChalk) 0.30f else 0.16f)
        val ox = p.x + alongNib * cosA - perpNib * sinA
        val oy = p.y + alongNib * sinA + perpNib * cosA
        val grainR = (width * (0.04f + 0.08f * hash01(i * 61 + g * 19 + 2))).coerceAtLeast(0.8f)
        val gAlpha = color.alpha * (0.25f + 0.60f * hash01(i * 41 + g * 23 + 7))
        drawCircle(color = color.copy(alpha = gAlpha), radius = grainR, center = Offset(ox, oy))
      }
    }
  }

  private fun DrawScope.drawBristleCompose(
    points: List<Offset>,
    width: Float,
    angleRad: Float,
    color: Color,
    isFan: Boolean,
  ) {
    val cubics = buildCatmullRomCubics(points)
    if (cubics.isEmpty()) return
    val strands = if (isFan) 13 else 9
    val cosA = cos(angleRad)
    val sinA = sin(angleRad)
    val halfSpan = width * (if (isFan) 0.58f else 0.45f)
    val strandWidth = (width / strands * (if (isFan) 0.72f else 1.05f)).coerceAtLeast(1.1f)

    for (s in 0 until strands) {
      val frac = if (strands == 1) 0f else (s.toFloat() / (strands - 1).toFloat()) * 2f - 1f
      val jitter = (hash01(s * 37 + 13) - 0.5f) * (width * 0.08f)
      val offsetDist = frac * halfSpan + jitter
      val dx = offsetDist * cosA
      val dy = offsetDist * sinA
      val path = Path().apply {
        moveTo(cubics.first().p0.x + dx, cubics.first().p0.y + dy)
        for (seg in cubics) {
          cubicTo(
            seg.c1.x + dx,
            seg.c1.y + dy,
            seg.c2.x + dx,
            seg.c2.y + dy,
            seg.p3.x + dx,
            seg.p3.y + dy,
          )
        }
      }
      val sAlpha = color.alpha * (0.45f + 0.50f * hash01(s * 29 + 5))
      drawPath(
        path = path,
        color = color.copy(alpha = sAlpha),
        style = Stroke(width = strandWidth * (0.78f + 0.35f * hash01(s * 17 + 9)), cap = StrokeCap.Round, join = StrokeJoin.Round),
      )
    }
  }

  /**
   * Matching Android [android.graphics.Canvas] renderer used by PNG/PDF export engine.
   */
  fun drawBrushStrokeAndroid(
    canvas: android.graphics.Canvas,
    points: List<Offset>,
    brushKind: BrushKind,
    colorInt: Int,
    baseAlphaInt: Int,
    strokeWidthPx: Float,
    nibAngleDeg: Float = brushKind.defaultNibAngleDeg,
    nibRoundnessPct: Float = brushKind.defaultNibRoundnessPct,
    customBrushStampPath: String? = null,
    customBrushSpacingPct: Float = 14f,
    customBrushFollowPath: Boolean = true,
    customBrushTintWithColor: Boolean = false,
    customBrushMode: String = "STAMP",
    customBrushUseSoftTip: Boolean = false,
    customBrushScatterPct: Float = 0f,
    customBrushScatterCount: Int = 1,
    customBrushSizeJitterPct: Float = 0f,
    customBrushAngleJitterPct: Float = 0f,
    customBrushFlowPct: Float = 100f,
    customBrushFlipX: Boolean = false,
    customBrushFlipY: Boolean = false,
    customBrushSeed: Int = 1337,
    gradientShader: android.graphics.Shader? = null,
    gradientBoundsW: Float = 0f,
    gradientBoundsH: Float = 0f,
  ) {
    if (points.isEmpty()) return
    if (gradientShader != null && gradientBoundsW > 0f && gradientBoundsH > 0f) {
      val scatterPad =
        if (!customBrushStampPath.isNullOrBlank()) strokeWidthPx * (customBrushScatterPct.coerceIn(0f, 300f) / 100f) else 0f
      val pad = max(strokeWidthPx * brushKind.widthMultiplier * 2.5f + scatterPad + 16f, 48f)
      val save =
        canvas.saveLayer(-pad, -pad, gradientBoundsW + pad, gradientBoundsH + pad, null)
      try {
        drawBrushStrokeAndroid(
          canvas = canvas,
          points = points,
          brushKind = brushKind,
          colorInt = colorInt,
          baseAlphaInt = baseAlphaInt,
          strokeWidthPx = strokeWidthPx,
          nibAngleDeg = nibAngleDeg,
          nibRoundnessPct = nibRoundnessPct,
          customBrushStampPath = customBrushStampPath,
          customBrushSpacingPct = customBrushSpacingPct,
          customBrushFollowPath = customBrushFollowPath,
          customBrushTintWithColor = if (!customBrushStampPath.isNullOrBlank()) true else customBrushTintWithColor,
          customBrushMode = customBrushMode,
          customBrushUseSoftTip = customBrushUseSoftTip,
          customBrushScatterPct = customBrushScatterPct,
          customBrushScatterCount = customBrushScatterCount,
          customBrushSizeJitterPct = customBrushSizeJitterPct,
          customBrushAngleJitterPct = customBrushAngleJitterPct,
          customBrushFlowPct = customBrushFlowPct,
          customBrushFlipX = customBrushFlipX,
          customBrushFlipY = customBrushFlipY,
          customBrushSeed = customBrushSeed,
        )
        val xp = scratch().xferPaint
        xp.shader = gradientShader
        xp.alpha = 255
        canvas.drawRect(-pad, -pad, gradientBoundsW + pad, gradientBoundsH + pad, xp)
        xp.shader = null
      } finally {
        canvas.restoreToCount(save)
      }
      return
    }
    if (!customBrushStampPath.isNullOrBlank()) {
      val vectorArt =
        if (customBrushUseSoftTip) null else CustomBrushVectorizer.getOrTrace(customBrushStampPath)
      val stamp =
        if (customBrushTintWithColor && !customBrushUseSoftTip) {
          CustomBrushBitmapCache.getVectorMaskBitmap(customBrushStampPath)
            ?: CustomBrushBitmapCache.getAndroidBitmap(customBrushStampPath)
        } else {
          CustomBrushBitmapCache.getAndroidBitmap(customBrushStampPath)
        }
      if (vectorArt != null || stamp != null) {
        drawCustomImageBrushAndroid(
          canvas = canvas,
          points = points,
          stamp = stamp,
          vectorArt = vectorArt,
          colorInt = colorInt,
          baseAlphaInt = baseAlphaInt,
          strokeWidthPx = strokeWidthPx,
          nibAngleDeg = nibAngleDeg,
          nibRoundnessPct = nibRoundnessPct,
          spacingPct = customBrushSpacingPct,
          followPath = customBrushFollowPath,
          tintWithColor = customBrushTintWithColor,
          mode = customBrushMode,
          useSoftTip = customBrushUseSoftTip,
          scatterPct = customBrushScatterPct,
          scatterCount = customBrushScatterCount,
          sizeJitterPct = customBrushSizeJitterPct,
          angleJitterPct = customBrushAngleJitterPct,
          flowPct = customBrushFlowPct,
          flipX = customBrushFlipX,
          flipY = customBrushFlipY,
          seed = customBrushSeed,
          isLivePreview = false,
        )
        return
      }
    }
    val width = (strokeWidthPx * brushKind.widthMultiplier).coerceAtLeast(1.5f)
    val roundness = nibRoundnessPct.coerceIn(1f, 100f) / 100f
    val alphaInt = (baseAlphaInt * brushKind.defaultAlpha).toInt().coerceIn(0, 255)
    val angleRad = -nibAngleDeg * (PI.toFloat() / 180f)
    val paint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorInt
        alpha = alphaInt
        style = Paint.Style.FILL
      }

    if (points.size == 1) {
      drawNibStampAndroid(canvas, points.first(), width, roundness, nibAngleDeg, paint)
      return
    }

    when (brushKind) {
      BrushKind.CHARCOAL_DRY, BrushKind.CHALK_ROUGH -> {
        val isChalk = brushKind == BrushKind.CHALK_ROUGH
        val step = max(1.8f, width * 0.16f)
        val samples = sampleCubicSpineWithTangents(points, stepPx = step)
        val cosA = cos(angleRad)
        val sinA = sin(angleRad)
        val halfW = width * 0.52f
        val grains = if (isChalk) 14 else 11
        val linePaint = Paint(paint).apply {
          style = Paint.Style.STROKE
          strokeWidth = (width * (0.55f + roundness * 0.2f)).coerceAtLeast(1.5f)
          strokeCap = Paint.Cap.ROUND
          strokeJoin = Paint.Join.ROUND
          alpha = (alphaInt * (if (isChalk) 0.42f else 0.55f)).toInt().coerceIn(0, 255)
        }
        canvas.drawPath(buildCubicAndroidPath(points), linePaint)
        for (i in samples.indices) {
          val p = samples[i].pos
          paint.alpha = (alphaInt * (0.22f + 0.30f * hash01(i * 19 + 3))).toInt().coerceIn(0, 255)
          val coreR = width * (0.28f + 0.14f * hash01(i * 13 + 7))
          drawNibStampAndroid(canvas, p, coreR * 2f, (roundness * 0.72f).coerceIn(0.2f, 0.9f), nibAngleDeg, paint)
          for (g in 0 until grains) {
            val r1 = hash01(i * 97 + g * 31 + 11) * 2f - 1f
            val r2 = hash01(i * 73 + g * 43 + 29) * 2f - 1f
            val densityMask = 1f - abs(r1) * 0.65f
            if (hash01(i * 53 + g * 17 + 5) > densityMask) continue
            val alongNib = r1 * halfW
            val perpNib = r2 * (width * if (isChalk) 0.30f else 0.16f)
            val ox = p.x + alongNib * cosA - perpNib * sinA
            val oy = p.y + alongNib * sinA + perpNib * cosA
            val grainR = (width * (0.04f + 0.08f * hash01(i * 61 + g * 19 + 2))).coerceAtLeast(0.8f)
            paint.alpha = (alphaInt * (0.25f + 0.60f * hash01(i * 41 + g * 23 + 7))).toInt().coerceIn(0, 255)
            canvas.drawCircle(ox, oy, grainR, paint)
          }
        }
      }
      BrushKind.BRISTLE_FLAT, BrushKind.BRISTLE_FAN -> {
        val cubics = buildCatmullRomCubics(points)
        if (cubics.isEmpty()) return
        val isFan = brushKind == BrushKind.BRISTLE_FAN
        val strands = if (isFan) 13 else 9
        val cosA = cos(angleRad)
        val sinA = sin(angleRad)
        val halfSpan = width * (if (isFan) 0.58f else 0.45f)
        val strandWidth = (width / strands * (if (isFan) 0.72f else 1.05f)).coerceAtLeast(1.1f)
        val scratchBuf = scratch()
        val sPaint =
          scratchBuf.strokePaint.apply {
            set(paint)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
          }
        val path = scratchBuf.strandPath
        for (s in 0 until strands) {
          val frac = if (strands == 1) 0f else (s.toFloat() / (strands - 1).toFloat()) * 2f - 1f
          val jitter = (hash01(s * 37 + 13) - 0.5f) * (width * 0.08f)
          val offsetDist = frac * halfSpan + jitter
          val dx = offsetDist * cosA
          val dy = offsetDist * sinA
          path.reset()
          path.moveTo(cubics.first().p0.x + dx, cubics.first().p0.y + dy)
          for (seg in cubics) {
            path.cubicTo(
              seg.c1.x + dx,
              seg.c1.y + dy,
              seg.c2.x + dx,
              seg.c2.y + dy,
              seg.p3.x + dx,
              seg.p3.y + dy,
            )
          }
          sPaint.strokeWidth = strandWidth * (0.78f + 0.35f * hash01(s * 17 + 9))
          sPaint.alpha = (alphaInt * (0.45f + 0.50f * hash01(s * 29 + 5))).toInt().coerceIn(0, 255)
          canvas.drawPath(path, sPaint)
        }
      }
      BrushKind.INK_TAPER -> {
        val outline = buildTaperedInkEnvelope(points, width)
        if (outline != null) {
          canvas.drawPath(outline.toAndroidPath(), paint)
        } else {
          canvas.drawCircle(points.first().x, points.first().y, width * 0.2f, paint)
        }
      }
      else -> {
        if (roundness >= 0.96f) {
          val sPaint =
            scratch().strokePaint.apply {
              set(paint)
              style = Paint.Style.STROKE
              strokeWidth = width
              strokeCap = if (brushKind == BrushKind.HIGHLIGHTER) Paint.Cap.SQUARE else Paint.Cap.ROUND
              strokeJoin = Paint.Join.ROUND
            }
          canvas.drawPath(buildCubicAndroidPath(points), sPaint)
        } else {
          val outline = buildCalligraphicEnvelope(points, width, roundness, nibAngleDeg)
          if (outline != null) {
            canvas.drawPath(outline.toAndroidPath(), paint)
          } else {
            drawNibStampAndroid(canvas, points.first(), width, roundness, nibAngleDeg, paint)
          }
        }
      }
    }
  }

  /**
   * Renders a custom image brush with **Adobe Illustrator–grade infinite vector sharpness**
   * identically across live drag preview, Compose artboard, and PNG/PDF export.
   *
   * - In **BLACK / COLOR** mode (`tintWithColor = true`), fills the warped true vector compound
   *   `Path` (`FillType.EVEN_ODD`) directly with zero raster bitmap, zero blur, zero white halo,
   *   and zero cracks at ANY zoom level or bend angle!
   * - In **IMAGE** mode (`tintWithColor = false`), clips the seamless shared-vertex
   *   `drawBitmapMesh` to the exact razor-sharp warped vector compound `Path` so every outer edge
   *   and bristle tip is vector-sharp while keeping the original painted colors/gradients intact.
   */
  private fun drawCustomImageBrushAndroid(
    canvas: android.graphics.Canvas,
    points: List<Offset>,
    stamp: android.graphics.Bitmap?,
    vectorArt: CustomBrushVectorArt?,
    colorInt: Int,
    baseAlphaInt: Int,
    strokeWidthPx: Float,
    nibAngleDeg: Float,
    nibRoundnessPct: Float,
    spacingPct: Float,
    followPath: Boolean,
    tintWithColor: Boolean,
    mode: String,
    useSoftTip: Boolean = false,
    scatterPct: Float = 0f,
    scatterCount: Int = 1,
    sizeJitterPct: Float = 0f,
    angleJitterPct: Float = 0f,
    flowPct: Float = 100f,
    flipX: Boolean = false,
    flipY: Boolean = false,
    seed: Int = 1337,
    isLivePreview: Boolean = false,
  ) {
    val bmpW = (stamp?.width ?: 256).coerceAtLeast(1)
    val bmpH = (stamp?.height ?: 128).coerceAtLeast(1)
    val aspect = bmpW.toFloat() / bmpH.toFloat()
    val brushSize = strokeWidthPx.coerceAtLeast(4f)
    val isStretch = mode == CustomBrushRenderMode.STRETCH.name
    val flowScale = (flowPct.coerceIn(5f, 100f) / 100f)
    val alphaClamped = (baseAlphaInt * flowScale).roundToInt().coerceIn(0, 255)
    val pureRgb = colorInt and 0x00FFFFFF
    val roundScale = (nibRoundnessPct.coerceIn(10f, 100f) / 100f)
    val sxSign = if (flipX) -1f else 1f
    val sySign = if (flipY) -1f else 1f

    val buf = scratch()
    val vecPaint =
      buf.vecPaint.apply {
        color = (0xFF shl 24) or pureRgb
        alpha = alphaClamped
      }
    val bmpPaint =
      buf.bmpPaint.apply {
        alpha = alphaClamped
        colorFilter =
          if (tintWithColor && pureRgb != 0x000000) buf.colorFilterFor(pureRgb) else null
      }
    val src = buf.srcRect.apply { set(0, 0, bmpW, bmpH) }
    val dst = buf.dstRect

    // Single tap: draw crisp full brush mark
    if (points.size == 1 || (points.size == 2 && hypot(points[1].x - points[0].x, points[1].y - points[0].y) < 1f)) {
      val drawW = if (aspect >= 1f) brushSize * aspect.coerceAtMost(2.5f) else brushSize
      val drawH = if (aspect >= 1f) brushSize else brushSize / aspect.coerceAtLeast(0.4f)
      val pt = points.first()
      canvas.save()
      canvas.translate(pt.x, pt.y)
      canvas.rotate(-nibAngleDeg)
      if (flipX || flipY || roundScale < 0.995f) {
        canvas.scale(sxSign, sySign * roundScale)
      }
      if (!useSoftTip && vectorArt != null && !vectorArt.isEmpty) {
        val flatPath = vectorArt.buildFlatPath(drawW, drawH)
        if (tintWithColor || stamp == null) {
          canvas.drawPath(flatPath, vecPaint)
        } else {
          canvas.clipPath(flatPath)
          dst.set(-drawW / 2f, -drawH / 2f, drawW / 2f, drawH / 2f)
          canvas.drawBitmap(stamp, src, dst, bmpPaint)
        }
      } else if (stamp != null) {
        dst.set(-drawW / 2f, -drawH / 2f, drawW / 2f, drawH / 2f)
        canvas.drawBitmap(stamp, src, dst, bmpPaint)
      }
      canvas.restore()
      return
    }

    if (isStretch) {
      val frame = buildSmoothedSpineFrame(points, brushSize, isLivePreview, buf) ?: return
      val hasVec = !useSoftTip && vectorArt != null && !vectorArt.isEmpty
      if (hasVec) {
        val warpedPath = buildWarpedVectorPath(vectorArt!!, frame.spine, frame.nx, frame.ny, brushSize, buf.warpedPath)
        if (tintWithColor || stamp == null) {
          // Pure mathematical Illustrator Vector Art Brush fill!
          canvas.drawPath(warpedPath, vecPaint)
        } else {
          // Original multi-color painted texture clipped cleanly to infinite-resolution vector edges!
          canvas.save()
          canvas.clipPath(warpedPath)
          drawMeshFromSpineFrame(canvas, stamp, frame, brushSize, bmpPaint, buf)
          canvas.restore()
        }
      } else if (stamp != null) {
        drawMeshFromSpineFrame(canvas, stamp, frame, brushSize, bmpPaint, buf)
      }
      return
    }

    // STAMP mode: authentic Photoshop tip-stamping engine (soft grayscale alpha + full dynamics!)
    val drawW = if (aspect >= 1f) brushSize else brushSize * aspect
    val drawH = if (aspect >= 1f) brushSize / aspect else brushSize
    val stepPx = max(1.5f, brushSize * (spacingPct.coerceIn(5f, 250f) / 100f))
    val samples =
      if (isLivePreview || points.size < 3) samplePolylineWithTangents(points, stepPx = stepPx)
      else sampleCubicSpineWithTangents(points, stepPx = stepPx)
    val maxStamps = if (isLivePreview) 160 else 960
    val stride = max(1, (samples.size + maxStamps - 1) / maxStamps)
    dst.set(-drawW / 2f, -drawH / 2f, drawW / 2f, drawH / 2f)
    val flatPath =
      if (!useSoftTip && vectorArt != null && !vectorArt.isEmpty) {
        vectorArt.buildFlatPath(drawW, drawH)
      } else {
        null
      }
    val dabsPerSample = if (scatterPct > 0.5f) scatterCount.coerceIn(1, 8) else 1
    val scatterFrac = (scatterPct.coerceIn(0f, 300f) / 100f)
    val sizeJitFrac = (sizeJitterPct.coerceIn(0f, 100f) / 100f)
    val angleJitDeg = (angleJitterPct.coerceIn(0f, 100f) / 100f) * 360f

    var idx = 0
    while (idx < samples.size) {
      val s = samples[idx]
      val tLen = hypot(s.tangent.x, s.tangent.y).coerceAtLeast(1e-4f)
      val normX = -s.tangent.y / tLen
      val normY = s.tangent.x / tLen
      val baseAngle =
        if (followPath) {
          Math.toDegrees(atan2(s.tangent.y.toDouble(), s.tangent.x.toDouble())).toFloat() - nibAngleDeg
        } else {
          -nibAngleDeg
        }

      for (c in 0 until dabsPerSample) {
        val hBase = seed * 73856093 xor (idx * 19349663) xor (c * 83492791)
        val scatterOffset =
          if (scatterFrac > 0.005f) {
            (hash01(hBase + 11) * 2f - 1f) * brushSize * scatterFrac
          } else {
            0f
          }
        val sizeScale =
          if (sizeJitFrac > 0.005f) {
            1f - hash01(hBase + 29) * sizeJitFrac * 0.85f
          } else {
            1f
          }
        val angleDelta =
          if (angleJitDeg > 0.5f) {
            (hash01(hBase + 47) - 0.5f) * angleJitDeg
          } else {
            0f
          }
        val px = s.pos.x + normX * scatterOffset
        val py = s.pos.y + normY * scatterOffset

        canvas.save()
        canvas.translate(px, py)
        canvas.rotate(baseAngle + angleDelta)
        val scaleX = sxSign * sizeScale
        val scaleY = sySign * sizeScale * roundScale
        if (scaleX != 1f || scaleY != 1f) {
          canvas.scale(scaleX, scaleY)
        }
        if (flatPath != null && (tintWithColor || stamp == null)) {
          canvas.drawPath(flatPath, vecPaint)
        } else if (stamp != null) {
          if (flatPath != null) {
            canvas.clipPath(flatPath)
          }
          canvas.drawBitmap(stamp, src, dst, bmpPaint)
        }
        canvas.restore()
      }
      idx += stride
    }
  }

  private class SpineFrame(
    val spine: List<SpineSample>,
    val nx: FloatArray,
    val ny: FloatArray,
  )

  /**
   * Samples a dense, uniformly-spaced smooth spline spine and multi-pass smoothed unit normals.
   */
  private fun buildSmoothedSpineFrame(
    points: List<Offset>,
    brushWidthPx: Float,
    isLivePreview: Boolean,
    buf: BrushDrawScratch,
  ): SpineFrame? {
    val desiredStations = if (isLivePreview) 48 else 128
    val rawDense =
      if (points.size >= 3) {
        sampleCubicSpineWithTangents(points, stepPx = max(1.5f, brushWidthPx * 0.055f))
      } else {
        buildPolylineSpineSamples(points, targetSlices = desiredStations)
      }
    val stationCount = min(desiredStations, max(18, rawDense.size))
    val spine = resampleUniform(rawDense, targetCount = stationCount)
    if (spine.size < 2) return null

    val n = spine.size
    buf.ensureNormalCapacity(n)
    val nx = buf.nx
    val ny = buf.ny
    for (i in 0 until n) {
      val prev = spine[(i - 1).coerceAtLeast(0)].pos
      val next = spine[(i + 1).coerceAtMost(n - 1)].pos
      val tx = next.x - prev.x
      val ty = next.y - prev.y
      val len = hypot(tx, ty).coerceAtLeast(1e-4f)
      nx[i] = -ty / len
      ny[i] = tx / len
    }

    // Ensure consecutive normals never flip 180°
    for (i in 1 until n) {
      val dot = nx[i] * nx[i - 1] + ny[i] * ny[i - 1]
      if (dot < 0f) {
        nx[i] = -nx[i]
        ny[i] = -ny[i]
      }
    }

    val smoothPasses = if (isLivePreview) 3 else 6
    val tmpX = buf.tmpX
    val tmpY = buf.tmpY
    repeat(smoothPasses) {
      tmpX[0] = nx[0]; tmpY[0] = ny[0]
      tmpX[n - 1] = nx[n - 1]; tmpY[n - 1] = ny[n - 1]
      for (i in 1 until n - 1) {
        val sx = 0.25f * nx[i - 1] + 0.50f * nx[i] + 0.25f * nx[i + 1]
        val sy = 0.25f * ny[i - 1] + 0.50f * ny[i] + 0.25f * ny[i + 1]
        val len = hypot(sx, sy).coerceAtLeast(1e-4f)
        tmpX[i] = sx / len
        tmpY[i] = sy / len
      }
      System.arraycopy(tmpX, 0, nx, 0, n)
      System.arraycopy(tmpY, 0, ny, 0, n)
    }

    return SpineFrame(spine, nx, ny)
  }

  /**
   * Maps every normalized `(u, v)` contour vertex of a [CustomBrushVectorArt] smoothly onto
   * the curved spine normal frame, yielding a razor-sharp `EVEN_ODD` Android vector [android.graphics.Path].
   */
  private fun buildWarpedVectorPath(
    art: CustomBrushVectorArt,
    spine: List<SpineSample>,
    nx: FloatArray,
    ny: FloatArray,
    brushWidthPx: Float,
    outPath: android.graphics.Path,
  ): android.graphics.Path {
    outPath.reset()
    outPath.fillType = android.graphics.Path.FillType.EVEN_ODD
    val maxIdx = (spine.size - 1).coerceAtLeast(1)
    val maxIdxF = maxIdx.toFloat()

    for (contour in art.contours) {
      val uArr = contour.u
      val vArr = contour.v
      val count = uArr.size
      if (count < 3) continue
      for (i in 0 until count) {
        val fIdx = (uArr[i].coerceIn(0f, 1f)) * maxIdxF
        val i0 = fIdx.toInt().coerceIn(0, maxIdx)
        val i1 = (i0 + 1).coerceAtMost(maxIdx)
        val t = fIdx - i0

        val p0 = spine[i0].pos
        val p1 = spine[i1].pos
        val px = p0.x + (p1.x - p0.x) * t
        val py = p0.y + (p1.y - p0.y) * t

        val inx = nx[i0] + (nx[i1] - nx[i0]) * t
        val iny = ny[i0] + (ny[i1] - ny[i0]) * t
        val nLen = hypot(inx, iny).coerceAtLeast(1e-4f)
        val offset = vArr[i] * brushWidthPx
        val wx = px + (inx / nLen) * offset
        val wy = py + (iny / nLen) * offset

        if (i == 0) outPath.moveTo(wx, wy) else outPath.lineTo(wx, wy)
      }
      outPath.close()
    }
    return outPath
  }

  /**
   * Renders a mathematically crack-free, gap-free, continuous quad mesh along the precomputed
   * spine frame using `Canvas.drawBitmapMesh`.
   */
  private fun drawMeshFromSpineFrame(
    canvas: android.graphics.Canvas,
    stamp: android.graphics.Bitmap,
    frame: SpineFrame,
    brushWidthPx: Float,
    paint: Paint,
    buf: BrushDrawScratch,
  ) {
    val spine = frame.spine
    val nx = frame.nx
    val ny = frame.ny
    val meshW = spine.size - 1
    val meshH = 4
    val needed = (meshW + 1) * (meshH + 1) * 2
    val verts = buf.ensureMeshCapacity(needed)
    var vIdx = 0
    for (row in 0..meshH) {
      val vFrac = row.toFloat() / meshH.toFloat()
      val offsetDist = (vFrac - 0.5f) * brushWidthPx
      for (col in 0..meshW) {
        val p = spine[col].pos
        verts[vIdx++] = p.x + nx[col] * offsetDist
        verts[vIdx++] = p.y + ny[col] * offsetDist
      }
    }
    canvas.drawBitmapMesh(stamp, meshW, meshH, verts, 0, null, 0, paint)
  }

  private fun buildPolylineSpineSamples(points: List<Offset>, targetSlices: Int): List<SpineSample> {
    if (points.size < 2) return points.map { SpineSample(it, Offset(1f, 0f)) }
    val out = ArrayList<SpineSample>(points.size)
    for (i in points.indices) {
      val prev = points[(i - 1).coerceAtLeast(0)]
      val next = points[(i + 1).coerceAtMost(points.lastIndex)]
      val dx = next.x - prev.x
      val dy = next.y - prev.y
      val len = hypot(dx, dy).coerceAtLeast(0.001f)
      out.add(SpineSample(points[i], Offset(dx / len, dy / len)))
    }
    return resampleUniform(out, targetSlices)
  }

  private fun resampleUniform(samples: List<SpineSample>, targetCount: Int): List<SpineSample> {
    if (samples.size < 2 || targetCount < 2) return samples
    val cum = FloatArray(samples.size)
    for (i in 1 until samples.size) {
      cum[i] = cum[i - 1] + hypot(samples[i].pos.x - samples[i - 1].pos.x, samples[i].pos.y - samples[i - 1].pos.y)
    }
    val total = cum.last()
    if (total < 0.001f) return listOf(samples.first(), samples.last())
    val out = ArrayList<SpineSample>(targetCount + 1)
    var seg = 0
    for (k in 0..targetCount) {
      val target = (k.toFloat() / targetCount.toFloat()) * total
      while (seg < cum.lastIndex - 1 && cum[seg + 1] < target) seg++
      val segLen = (cum[seg + 1] - cum[seg]).coerceAtLeast(0.0001f)
      val t = ((target - cum[seg]) / segLen).coerceIn(0f, 1f)
      val a = samples[seg]
      val b = samples[seg + 1]
      out.add(
        SpineSample(
          pos = Offset(a.pos.x + (b.pos.x - a.pos.x) * t, a.pos.y + (b.pos.y - a.pos.y) * t),
          tangent = Offset(a.tangent.x + (b.tangent.x - a.tangent.x) * t, a.tangent.y + (b.tangent.y - a.tangent.y) * t),
        )
      )
    }
    return out
  }

  /**
   * Returns closed contour points when [brushKind] renders as a filled vector outline
   * (calligraphic nib or tapered ink), or `null` when it renders as a round cubic centerline.
   */
  fun buildOutlineContourPoints(
    points: List<Offset>,
    brushKind: BrushKind,
    strokeWidthPx: Float,
    nibAngleDeg: Float = brushKind.defaultNibAngleDeg,
    nibRoundnessPct: Float = brushKind.defaultNibRoundnessPct,
  ): List<Offset>? {
    if (points.size < 2) return null
    val width = (strokeWidthPx * brushKind.widthMultiplier).coerceAtLeast(1.5f)
    val roundness = nibRoundnessPct.coerceIn(1f, 100f) / 100f
    return when {
      brushKind == BrushKind.INK_TAPER -> buildTaperedInkEnvelope(points, width)?.points
      brushKind != BrushKind.CHARCOAL_DRY &&
        brushKind != BrushKind.CHALK_ROUGH &&
        brushKind != BrushKind.BRISTLE_FLAT &&
        brushKind != BrushKind.BRISTLE_FAN &&
        roundness < 0.96f -> buildCalligraphicEnvelope(points, width, roundness, nibAngleDeg)?.points
      else -> null
    }
  }

  /**
   * Builds a smooth freeform gradient [android.graphics.Shader] (scaled [android.graphics.BitmapShader])
   * so brush strokes can composite linear, radial, AND freeform gradients identically through `SRC_IN`.
   */
  fun buildFreeformGradientShader(
    points: List<com.example.model.GradientPoint>,
    w: Float,
    h: Float,
    fallbackColorInt: Int,
  ): android.graphics.Shader? {
    if (points.size < 2 || w <= 0f || h <= 0f) return null
    val maxTex = 128f
    val largest = max(w, h).coerceAtLeast(1f)
    val scale = (maxTex / largest).coerceAtMost(1f)
    val bw = (w * scale).roundToInt().coerceIn(8, 128)
    val bh = (h * scale).roundToInt().coerceIn(8, 128)
    val bmp = android.graphics.Bitmap.createBitmap(bw, bh, android.graphics.Bitmap.Config.ARGB_8888)
    val c = android.graphics.Canvas(bmp)
    val baseDim = max(bw.toFloat(), bh.toFloat())
    fun safeColor(hex: String): Int =
      runCatching { android.graphics.Color.parseColor(if (hex.startsWith("#")) hex else "#$hex") }.getOrDefault(fallbackColorInt)
    val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.FILL
      color = safeColor(points.first().colorHex)
    }
    c.drawRect(0f, 0f, bw.toFloat(), bh.toFloat(), basePaint)
    points.forEach { q ->
      val raw = safeColor(q.colorHex)
      val c0 = com.example.model.GradientHelper.applyAlphaToColorInt(raw, q.alpha)
      val c1 = com.example.model.GradientHelper.applyAlphaToColorInt(raw, 0f)
      val cx = q.x.coerceIn(0f, 1f) * bw
      val cy = q.y.coerceIn(0f, 1f) * bh
      val r = (q.radius.coerceIn(0.15f, 1.5f) * baseDim).coerceAtLeast(1f)
      val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = android.graphics.RadialGradient(cx, cy, r, c0, c1, android.graphics.Shader.TileMode.CLAMP)
      }
      c.drawRect(0f, 0f, bw.toFloat(), bh.toFloat(), p)
    }
    return android.graphics.BitmapShader(
      bmp,
      android.graphics.Shader.TileMode.CLAMP,
      android.graphics.Shader.TileMode.CLAMP,
    ).apply {
      val matrix = android.graphics.Matrix().apply { setScale(w / bw.toFloat(), h / bh.toFloat()) }
      setLocalMatrix(matrix)
    }
  }

  /**
   * Returns the exact mathematical Android filled [android.graphics.Path] matching what
   * [drawBrushStroke] renders for solid procedural brushes (round/square centerlines,
   * calligraphic envelopes, tapered ink, and single-tap nib stamps).
   * Returns `null` for textured multi-pass brushes (charcoal, chalk, bristle).
   */
  fun buildProceduralOutlineAndroidPath(
    points: List<Offset>,
    brushKind: BrushKind,
    strokeWidthPx: Float,
    nibAngleDeg: Float = brushKind.defaultNibAngleDeg,
    nibRoundnessPct: Float = brushKind.defaultNibRoundnessPct,
  ): android.graphics.Path? {
    if (points.isEmpty()) return null
    if (brushKind == BrushKind.CHARCOAL_DRY ||
      brushKind == BrushKind.CHALK_ROUGH ||
      brushKind == BrushKind.BRISTLE_FLAT ||
      brushKind == BrushKind.BRISTLE_FAN
    ) {
      return null
    }
    val width = (strokeWidthPx * brushKind.widthMultiplier).coerceAtLeast(1.5f)
    val roundness = nibRoundnessPct.coerceIn(1f, 100f) / 100f

    if (points.size == 1) {
      val center = points.first()
      val h = (width * roundness).coerceAtLeast(1.2f)
      return android.graphics.Path().apply {
        if (roundness >= 0.96f) {
          addCircle(center.x, center.y, width * 0.5f, android.graphics.Path.Direction.CW)
        } else {
          addOval(
            RectF(center.x - width * 0.5f, center.y - h * 0.5f, center.x + width * 0.5f, center.y + h * 0.5f),
            android.graphics.Path.Direction.CW,
          )
          val m = android.graphics.Matrix().apply { postRotate(-nibAngleDeg, center.x, center.y) }
          transform(m)
        }
      }
    }

    if (brushKind == BrushKind.INK_TAPER) {
      return buildTaperedInkEnvelope(points, width)?.toAndroidPath()
    }
    if (roundness < 0.96f) {
      return buildCalligraphicEnvelope(points, width, roundness, nibAngleDeg)?.toAndroidPath()
    }

    val centerline = buildCubicAndroidPath(points)
    val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeWidth = width
      strokeCap = if (brushKind == BrushKind.HIGHLIGHTER) Paint.Cap.SQUARE else Paint.Cap.ROUND
      strokeJoin = Paint.Join.ROUND
    }
    val outPath = android.graphics.Path()
    val ok = fillPaint.getFillPath(centerline, outPath)
    return if (ok && !outPath.isEmpty) outPath else null
  }

  /**
   * Returns exact warped polygon contours (zero rasterization, zero quantization) for a
   * custom vector art brush in `STRETCH` mode, matching [drawCustomImageBrushAndroid] verbatim.
   */
  fun buildCustomStretchVectorContours(
    points: List<Offset>,
    strokeWidthPx: Float,
    customBrushStampPath: String,
    nibAngleDeg: Float = 0f,
    nibRoundnessPct: Float = 100f,
    flipX: Boolean = false,
    flipY: Boolean = false,
  ): List<List<Offset>>? {
    if (points.isEmpty()) return null
    val vectorArt = CustomBrushVectorizer.getOrTrace(customBrushStampPath) ?: return null
    if (vectorArt.isEmpty) return null
    val brushSize = strokeWidthPx.coerceAtLeast(4f)

    // Single tap fallback matches drawCustomImageBrushAndroid single-tap transform
    if (points.size == 1 || (points.size == 2 && hypot(points[1].x - points[0].x, points[1].y - points[0].y) < 1f)) {
      val stamp = CustomBrushBitmapCache.getAndroidBitmap(customBrushStampPath)
      val bmpW = (stamp?.width ?: 256).coerceAtLeast(1)
      val bmpH = (stamp?.height ?: 128).coerceAtLeast(1)
      val aspect = bmpW.toFloat() / bmpH.toFloat()
      val drawW = if (aspect >= 1f) brushSize * aspect.coerceAtMost(2.5f) else brushSize
      val drawH = if (aspect >= 1f) brushSize else brushSize / aspect.coerceAtLeast(0.4f)
      val pt = points.first()
      val roundScale = (nibRoundnessPct.coerceIn(10f, 100f) / 100f)
      val sxSign = if (flipX) -1f else 1f
      val sySign = if (flipY) -1f else 1f
      val rad = -nibAngleDeg * (PI.toFloat() / 180f)
      val cosR = cos(rad)
      val sinR = sin(rad)
      val halfW = drawW * 0.5f
      return vectorArt.contours.mapNotNull { c ->
        if (c.size < 3) null
        else List(c.size) { i ->
          val lx = (c.u[i] * drawW - halfW) * sxSign
          val ly = (c.v[i] * drawH) * sySign * roundScale
          Offset(pt.x + lx * cosR - ly * sinR, pt.y + lx * sinR + ly * cosR)
        }
      }.takeIf { it.isNotEmpty() }
    }

    val buf = scratch()
    val frame = buildSmoothedSpineFrame(points, brushSize, isLivePreview = false, buf) ?: return null
    val spine = frame.spine
    val nx = frame.nx
    val ny = frame.ny
    val maxIdx = (spine.size - 1).coerceAtLeast(1)
    val maxIdxF = maxIdx.toFloat()
    val out = ArrayList<List<Offset>>(vectorArt.contours.size)
    for (contour in vectorArt.contours) {
      val uArr = contour.u
      val vArr = contour.v
      val count = uArr.size
      if (count < 3) continue
      val ptsOut = ArrayList<Offset>(count)
      for (i in 0 until count) {
        val fIdx = uArr[i].coerceIn(0f, 1f) * maxIdxF
        val i0 = fIdx.toInt().coerceIn(0, maxIdx)
        val i1 = (i0 + 1).coerceAtMost(maxIdx)
        val t = fIdx - i0
        val p0 = spine[i0].pos
        val p1 = spine[i1].pos
        val px = p0.x + (p1.x - p0.x) * t
        val py = p0.y + (p1.y - p0.y) * t
        val inx = nx[i0] + (nx[i1] - nx[i0]) * t
        val iny = ny[i0] + (ny[i1] - ny[i0]) * t
        val nLen = hypot(inx, iny).coerceAtLeast(1e-4f)
        val off = vArr[i] * brushSize
        ptsOut.add(Offset(px + (inx / nLen) * off, py + (iny / nLen) * off))
      }
      out.add(ptsOut)
    }
    return out.takeIf { it.isNotEmpty() }
  }

  private fun drawNibStampAndroid(
    canvas: android.graphics.Canvas,
    center: Offset,
    width: Float,
    roundness: Float,
    angleDeg: Float,
    paint: Paint,
  ) {
    val h = (width * roundness).coerceAtLeast(1.2f)
    if (roundness >= 0.96f) {
      canvas.drawCircle(center.x, center.y, width / 2f, paint)
    } else {
      canvas.save()
      canvas.rotate(-angleDeg, center.x, center.y)
      canvas.drawOval(RectF(center.x - width / 2f, center.y - h / 2f, center.x + width / 2f, center.y + h / 2f), paint)
      canvas.restore()
    }
  }

  private class EnvelopeContour(val points: List<Offset>) {
    fun toComposePath(): Path =
      Path().apply {
        fillType = PathFillType.NonZero
        if (points.size < 3) return@apply
        val mid0 = Offset((points.last().x + points.first().x) * 0.5f, (points.last().y + points.first().y) * 0.5f)
        moveTo(mid0.x, mid0.y)
        for (i in points.indices) {
          val curr = points[i]
          val next = points[(i + 1) % points.size]
          quadraticTo(curr.x, curr.y, (curr.x + next.x) * 0.5f, (curr.y + next.y) * 0.5f)
        }
        close()
      }

    fun toAndroidPath(): android.graphics.Path =
      android.graphics.Path().apply {
        fillType = android.graphics.Path.FillType.WINDING
        if (points.size < 3) return@apply
        val mid0x = (points.last().x + points.first().x) * 0.5f
        val mid0y = (points.last().y + points.first().y) * 0.5f
        moveTo(mid0x, mid0y)
        for (i in points.indices) {
          val curr = points[i]
          val next = points[(i + 1) % points.size]
          quadTo(curr.x, curr.y, (curr.x + next.x) * 0.5f, (curr.y + next.y) * 0.5f)
        }
        close()
      }
  }

  private fun appendNonFoldedSidePoint(
    sidePts: MutableList<Offset>,
    candidate: Offset,
    tangent: Offset,
  ) {
    val prev = sidePts.lastOrNull()
    if (prev != null) {
      val dx = candidate.x - prev.x
      val dy = candidate.y - prev.y
      // Avoid tiny inner-corner cusps when stroke curvature is tighter than half-width
      if (dx * tangent.x + dy * tangent.y < -0.5f && hypot(dx, dy) < 18f) {
        return
      }
    }
    sidePts.add(candidate)
  }

  private fun samplePolylineWithTangents(points: List<Offset>, stepPx: Float): List<SpineSample> {
    val sampled = samplePolyline(points, stepPx)
    if (sampled.size < 2) return emptyList()
    val clean = ArrayList<Offset>(sampled.size)
    clean.add(sampled.first())
    for (i in 1 until sampled.lastIndex) {
      val prev = clean.last()
      val pt = sampled[i]
      if (hypot(pt.x - prev.x, pt.y - prev.y) >= 0.25f) {
        clean.add(pt)
      }
    }
    if (hypot(sampled.last().x - clean.last().x, sampled.last().y - clean.last().y) >= 0.25f) {
      clean.add(sampled.last())
    } else if (clean.size >= 2) {
      clean[clean.lastIndex] = sampled.last()
    }
    val n = clean.size
    if (n < 2) return emptyList()
    val result = ArrayList<SpineSample>(n)
    for (i in 0 until n) {
      val prev = clean[(i - 1).coerceAtLeast(0)]
      val next = clean[(i + 1).coerceAtMost(n - 1)]
      val dx = next.x - prev.x
      val dy = next.y - prev.y
      val len = hypot(dx, dy).coerceAtLeast(1e-4f)
      result.add(SpineSample(clean[i], Offset(dx / len, dy / len)))
    }
    return result
  }

  /**
   * Builds a single seamless vector polygon via exact Minkowski ellipse support points along
   * analytical cubic Bezier spine tangents (or fast polyline tangents during live dragging),
   * preventing sawtooth scalloping and inner-bend cusps.
   */
  private fun buildCalligraphicEnvelope(
    points: List<Offset>,
    width: Float,
    roundness: Float,
    angleDeg: Float,
    useCubic: Boolean = true,
  ): EnvelopeContour? {
    val step = max(0.9f, (width * 0.06f).coerceAtMost(1.8f))
    val spine =
      if (useCubic) sampleCubicSpineWithTangents(points, stepPx = step)
      else samplePolylineWithTangents(points, stepPx = max(1.6f, step * 1.4f))
    if (spine.size < 2) return null

    val a = (width * 0.5f).coerceAtLeast(0.75f)
    val b = (width * roundness * 0.5f).coerceAtLeast(0.6f)
    val angleRad = -angleDeg * (PI.toFloat() / 180f)
    val e1x = cos(angleRad)
    val e1y = sin(angleRad)
    val e2x = -e1y
    val e2y = e1x

    fun support(nx: Float, ny: Float): Offset {
      val d1 = nx * e1x + ny * e1y
      val d2 = nx * e2x + ny * e2y
      val denom = sqrt(a * a * d1 * d1 + b * b * d2 * d2).coerceAtLeast(1e-4f)
      val sx = (a * a * d1 * e1x + b * b * d2 * e2x) / denom
      val sy = (a * a * d1 * e1y + b * b * d2 * e2y) / denom
      return Offset(sx, sy)
    }

    val leftPts = ArrayList<Offset>(spine.size + 16)
    val rightPts = ArrayList<Offset>(spine.size + 16)

    for (i in spine.indices) {
      val p = spine[i].pos
      val t = spine[i].tangent
      val nx = -t.y
      val ny = t.x

      if (i > 0) {
        val pt = spine[i - 1].tangent
        val pnx = -pt.y
        val pny = pt.x
        val dot = pnx * nx + pny * ny
        if (dot < 0.97f) {
          val cross = pt.x * t.y - pt.y * t.x
          val arcSteps = 6
          for (k in 1 until arcSteps) {
            val f = k.toFloat() / arcSteps.toFloat()
            val lnx = pnx + (nx - pnx) * f
            val lny = pny + (ny - pny) * f
            val lLen = hypot(lnx, lny).coerceAtLeast(1e-4f)
            val ux = lnx / lLen
            val uy = lny / lLen
            val off = support(ux, uy)
            if (cross < 0f) {
              appendNonFoldedSidePoint(leftPts, Offset(p.x + off.x, p.y + off.y), t)
            } else {
              appendNonFoldedSidePoint(rightPts, Offset(p.x - off.x, p.y - off.y), t)
            }
          }
        }
      }

      val sOff = support(nx, ny)
      appendNonFoldedSidePoint(leftPts, Offset(p.x + sOff.x, p.y + sOff.y), t)
      appendNonFoldedSidePoint(rightPts, Offset(p.x - sOff.x, p.y - sOff.y), t)
    }

    val capSteps = 16
    val contour = ArrayList<Offset>(leftPts.size + rightPts.size + capSteps * 2 + 2)
    contour.addAll(leftPts)

    val pEnd = spine.last().pos
    val tEnd = spine.last().tangent
    val nEnd = Offset(-tEnd.y, tEnd.x)
    for (k in 1 until capSteps) {
      val phi = (k.toFloat() / capSteps.toFloat()) * PI.toFloat()
      val c = cos(phi)
      val s = sin(phi)
      val ux = nEnd.x * c + tEnd.x * s
      val uy = nEnd.y * c + tEnd.y * s
      val off = support(ux, uy)
      contour.add(Offset(pEnd.x + off.x, pEnd.y + off.y))
    }

    for (i in rightPts.indices.reversed()) {
      contour.add(rightPts[i])
    }

    val pStart = spine.first().pos
    val tStart = spine.first().tangent
    val nStart = Offset(-tStart.y, tStart.x)
    for (k in 1 until capSteps) {
      val phi = (k.toFloat() / capSteps.toFloat()) * PI.toFloat()
      val c = cos(phi)
      val s = sin(phi)
      val ux = -nStart.x * c - tStart.x * s
      val uy = -nStart.y * c - tStart.y * s
      val off = support(ux, uy)
      contour.add(Offset(pStart.x + off.x, pStart.y + off.y))
    }

    return EnvelopeContour(contour)
  }

  private fun buildTaperedInkEnvelope(
    points: List<Offset>,
    maxWidth: Float,
    useCubic: Boolean = true,
  ): EnvelopeContour? {
    val step = max(0.9f, (maxWidth * 0.06f).coerceAtMost(1.8f))
    val spine =
      if (useCubic) sampleCubicSpineWithTangents(points, stepPx = step)
      else samplePolylineWithTangents(points, stepPx = max(1.6f, step * 1.4f))
    if (spine.size < 2) return null
    val count = spine.size

    val leftPts = ArrayList<Offset>(count)
    val rightPts = ArrayList<Offset>(count)
    var rStart = 1f
    var rEnd = 1f

    for (i in spine.indices) {
      val tFrac = i.toFloat() / (count - 1).toFloat()
      val taper = sin(tFrac * PI.toFloat()).coerceAtLeast(0.18f)
      val r = ((maxWidth * (0.24f + 0.86f * taper)) * 0.5f).coerceAtLeast(0.9f)
      if (i == 0) rStart = r
      if (i == count - 1) rEnd = r
      val t = spine[i].tangent
      val nx = -t.y
      val ny = t.x
      val p = spine[i].pos
      appendNonFoldedSidePoint(leftPts, Offset(p.x + nx * r, p.y + ny * r), t)
      appendNonFoldedSidePoint(rightPts, Offset(p.x - nx * r, p.y - ny * r), t)
    }

    val capSteps = 14
    val contour = ArrayList<Offset>(leftPts.size + rightPts.size + capSteps * 2 + 2)
    contour.addAll(leftPts)

    val pEnd = spine.last().pos
    val tEnd = spine.last().tangent
    val nEnd = Offset(-tEnd.y, tEnd.x)
    for (k in 1 until capSteps) {
      val phi = (k.toFloat() / capSteps.toFloat()) * PI.toFloat()
      val ux = nEnd.x * cos(phi) + tEnd.x * sin(phi)
      val uy = nEnd.y * cos(phi) + tEnd.y * sin(phi)
      contour.add(Offset(pEnd.x + ux * rEnd, pEnd.y + uy * rEnd))
    }

    for (i in rightPts.indices.reversed()) {
      contour.add(rightPts[i])
    }

    val pStart = spine.first().pos
    val tStart = spine.first().tangent
    val nStart = Offset(-tStart.y, tStart.x)
    for (k in 1 until capSteps) {
      val phi = (k.toFloat() / capSteps.toFloat()) * PI.toFloat()
      val ux = -nStart.x * cos(phi) - tStart.x * sin(phi)
      val uy = -nStart.y * cos(phi) - tStart.y * sin(phi)
      contour.add(Offset(pStart.x + ux * rStart, pStart.y + uy * rStart))
    }

    return EnvelopeContour(contour)
  }

  private fun buildCubicComposePath(points: List<Offset>): Path =
    Path().apply {
      val cubics = buildCatmullRomCubics(points)
      if (cubics.isEmpty()) {
        if (points.isNotEmpty()) moveTo(points.first().x, points.first().y)
        return@apply
      }
      moveTo(cubics.first().p0.x, cubics.first().p0.y)
      for (seg in cubics) {
        cubicTo(seg.c1.x, seg.c1.y, seg.c2.x, seg.c2.y, seg.p3.x, seg.p3.y)
      }
    }

  private fun buildCubicAndroidPath(points: List<Offset>): android.graphics.Path =
    android.graphics.Path().apply {
      val cubics = buildCatmullRomCubics(points)
      if (cubics.isEmpty()) {
        if (points.isNotEmpty()) moveTo(points.first().x, points.first().y)
        return@apply
      }
      moveTo(cubics.first().p0.x, cubics.first().p0.y)
      for (seg in cubics) {
        cubicTo(seg.c1.x, seg.c1.y, seg.c2.x, seg.c2.y, seg.p3.x, seg.p3.y)
      }
    }

  private fun samplePolyline(points: List<Offset>, stepPx: Float): List<Offset> {
    if (points.size <= 1) return points
    val step = stepPx.coerceAtLeast(0.8f)
    val result = ArrayList<Offset>(points.size * 3)
    result.add(points.first())
    for (i in 1 until points.size) {
      val a = points[i - 1]
      val b = points[i]
      val dist = hypot(b.x - a.x, b.y - a.y)
      val segs = (dist / step).toInt().coerceIn(1, 80)
      for (s in 1..segs) {
        val t = s.toFloat() / segs.toFloat()
        result.add(Offset(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
      }
    }
    return result
  }
}
