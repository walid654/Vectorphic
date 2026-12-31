package com.example.model

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Axis-aligned bounding box in artboard pixel coordinates.
 */
data class WorldBounds(
  val left: Float,
  val top: Float,
  val right: Float,
  val bottom: Float,
) {
  val width: Float get() = right - left
  val height: Float get() = bottom - top
  val centerX: Float get() = (left + right) * 0.5f
  val centerY: Float get() = (top + bottom) * 0.5f
}

/**
 * Computes the visual centerline endpoints of a straight line element in artboard space,
 * taking [CanvasElement.rotationDeg] into account. Returns null for non-line elements.
 */
fun CanvasElement.rotatedLineEndpoints(): Pair<Offset, Offset>? {
  if (this !is ShapeElement || !this.shapeKind.isLine) return null
  val cx = x + width * 0.5f
  val cy = y + height * 0.5f
  val halfLen = width * 0.5f
  val rad = Math.toRadians(rotationDeg.toDouble())
  val cosR = cos(rad).toFloat()
  val sinR = sin(rad).toFloat()
  val p1 = Offset(cx - halfLen * cosR, cy - halfLen * sinR)
  val p2 = Offset(cx + halfLen * cosR, cy + halfLen * sinR)
  return p1 to p2
}

/**
 * Computes the true visual axis-aligned bounding box (AABB) of this element in artboard space.
 *
 * For straight lines ([ShapeKind.isLine]), the stored `height` includes generous touch padding
 * (typically 36px) while the visible stroke is drawn along the horizontal centerline with radius
 * `strokeWidthDp` (since `ArtboardRenderer` draws `strokeWidth = strokeWidthDp * 2f`).
 * Using the actual stroke radius makes alignment flush with artboard edges/corners and makes
 * multi-select bounding boxes tightly wrap rotated vertical/diagonal lines.
 */
fun CanvasElement.visualWorldBounds(): WorldBounds {
  val cx = x + width * 0.5f
  val cy = y + height * 0.5f
  val isStraightLine = this is ShapeElement && this.shapeKind.isLine
  val halfW = width * 0.5f
  val halfH =
    if (isStraightLine) {
      this.strokeWidthDp.coerceAtLeast(0.5f)
    } else {
      height * 0.5f
    }
  val rad = Math.toRadians(rotationDeg.toDouble())
  val absCos = abs(cos(rad)).toFloat()
  val absSin = abs(sin(rad)).toFloat()
  val rhw = halfW * absCos + halfH * absSin
  val rhh = halfW * absSin + halfH * absCos
  return WorldBounds(
    left = cx - rhw,
    top = cy - rhh,
    right = cx + rhw,
    bottom = cy + rhh,
  )
}

/**
 * Computes the tight union [WorldBounds] enclosing all supplied elements' visual rotated bounds.
 */
fun unionWorldBounds(elements: List<CanvasElement>): WorldBounds? {
  if (elements.isEmpty()) return null
  var minX = Float.POSITIVE_INFINITY
  var minY = Float.POSITIVE_INFINITY
  var maxX = Float.NEGATIVE_INFINITY
  var maxY = Float.NEGATIVE_INFINITY
  for (el in elements) {
    val b = el.visualWorldBounds()
    if (b.left < minX) minX = b.left
    if (b.top < minY) minY = b.top
    if (b.right > maxX) maxX = b.right
    if (b.bottom > maxY) maxY = b.bottom
  }
  return WorldBounds(left = minX, top = minY, right = maxX, bottom = maxY)
}

/**
 * Returns true if any visible part of this element touches or intersects the given axis-aligned
 * marquee rectangle in artboard coordinates.
 *
 * - Straight lines use exact Liang–Barsky segment-vs-rect intersection so dragging over either
 *   tip/endpoint immediately selects the line (even when rotated 90° or diagonally).
 * - Other rotated elements use exact Separating Axis Theorem (OBB-vs-AABB) intersection.
 */
fun CanvasElement.intersectsMarqueeRect(
  minX: Float,
  minY: Float,
  maxX: Float,
  maxY: Float,
  extraPad: Float = 0f,
): Boolean {
  val left = min(minX, maxX) - extraPad
  val right = max(minX, maxX) + extraPad
  val top = min(minY, maxY) - extraPad
  val bottom = max(minY, maxY) + extraPad

  // 1. Straight lines: test exact rotated segment intersection expanded by visual stroke radius
  val linePts = rotatedLineEndpoints()
  if (linePts != null && this is ShapeElement) {
    val strokeRadius = this.strokeWidthDp.coerceAtLeast(1.5f)
    return segmentIntersectsRect(
      x1 = linePts.first.x,
      y1 = linePts.first.y,
      x2 = linePts.second.x,
      y2 = linePts.second.y,
      left = left - strokeRadius,
      top = top - strokeRadius,
      right = right + strokeRadius,
      bottom = bottom + strokeRadius,
    )
  }

  // 2. Fast unrotated check
  if (abs(rotationDeg) < 0.05f) {
    return x + width >= left && x <= right && y + height >= top && y <= bottom
  }

  // 3. Exact SAT check for rotated element OBB vs marquee AABB
  val vb = visualWorldBounds()
  if (vb.right < left || vb.left > right || vb.bottom < top || vb.top > bottom) {
    return false
  }

  // Project marquee's 4 corners into the element's unrotated local frame
  val cx = x + width * 0.5f
  val cy = y + height * 0.5f
  val radNeg = Math.toRadians((-rotationDeg).toDouble())
  val cosN = cos(radNeg).toFloat()
  val sinN = sin(radNeg).toFloat()

  var lMinX = Float.POSITIVE_INFINITY
  var lMaxX = Float.NEGATIVE_INFINITY
  var lMinY = Float.POSITIVE_INFINITY
  var lMaxY = Float.NEGATIVE_INFINITY

  val cornersX = floatArrayOf(left, right, right, left)
  val cornersY = floatArrayOf(top, top, bottom, bottom)
  for (i in 0..3) {
    val dx = cornersX[i] - cx
    val dy = cornersY[i] - cy
    val lx = cx + dx * cosN - dy * sinN
    val ly = cy + dx * sinN + dy * cosN
    if (lx < lMinX) lMinX = lx
    if (lx > lMaxX) lMaxX = lx
    if (ly < lMinY) lMinY = ly
    if (ly > lMaxY) lMaxY = ly
  }

  return x + width >= lMinX && x <= lMaxX && y + height >= lMinY && y <= lMaxY
}

/**
 * Liang–Barsky clipping test for whether segment (x1,y1)-(x2,y2) intersects rectangle [left,top,right,bottom].
 */
fun segmentIntersectsRect(
  x1: Float,
  y1: Float,
  x2: Float,
  y2: Float,
  left: Float,
  top: Float,
  right: Float,
  bottom: Float,
): Boolean {
  val dx = x2 - x1
  val dy = y2 - y1
  var t0 = 0f
  var t1 = 1f

  fun clip(p: Float, q: Float): Boolean {
    if (abs(p) < 1e-6f) {
      return q >= 0f
    }
    val r = q / p
    if (p < 0f) {
      if (r > t1) return false
      if (r > t0) t0 = r
    } else {
      if (r < t0) return false
      if (r < t1) t1 = r
    }
    return true
  }

  return clip(-dx, x1 - left) &&
    clip(dx, right - x1) &&
    clip(-dy, y1 - top) &&
    clip(dy, bottom - y1) &&
    t0 <= t1
}
