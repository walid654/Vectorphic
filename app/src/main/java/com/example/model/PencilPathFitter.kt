package com.example.model

import androidx.compose.ui.geometry.Offset
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure Kotlin result produced by [PencilPathFitter.fit].
 * Coordinates are in artboard pixels; [nodes] use normalized `0f..1f` fractions
 * matching [VectorPathElement].
 */
data class PencilFitResult(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val nodes: List<VectorAnchorNode>,
    val isClosed: Boolean
)

/**
 * Converts raw freehand Pencil pointer samples into a smooth Adobe Illustrator–style
 * cubic Bezier [VectorPathElement] description.
 *
 * Pipeline:
 * 1. Sanitize & deduplicate jittery micro-segments.
 * 2. Detect closed-loop snap when [autoClose] is enabled and endpoint approaches start.
 * 3. Multi-pass Gaussian fairing controlled by [smoothness] (`0f..1f`).
 * 4. Open/closed Ramer–Douglas–Peucker simplification.
 * 5. Corner vs smooth anchor classification with chord-proportional Bezier handles.
 * 6. Normalize anchors and handles into the tight bounding box.
 */
object PencilPathFitter {

    const val DEFAULT_SMOOTHNESS = 0.65f
    const val DEFAULT_CLOSE_THRESHOLD_PX = 28f
    private const val MIN_POINT_SPACING_PX = 2.0f
    private const val MIN_BOX_SIZE_PX = 8.0f
    private const val MAX_HANDLE_SEG_RATIO = 0.40f
    private const val CORNER_ANGLE_DEG = 68f

    /**
     * Fits raw freehand artboard points into a smooth [PencilFitResult].
     * Returns `null` if fewer than 2 valid distinct points are supplied.
     */
    fun fit(
        rawPoints: List<Offset>,
        smoothness: Float = DEFAULT_SMOOTHNESS,
        autoClose: Boolean = true,
        closeThresholdPx: Float = DEFAULT_CLOSE_THRESHOLD_PX
    ): PencilFitResult? {
        val clampedSmooth = smoothness.coerceIn(0f, 1f)
        val cleaned = sanitizeAndDeduplicate(rawPoints, MIN_POINT_SPACING_PX)
        if (cleaned.size < 2) return null

        val isClosed = isLoopCloseCandidate(cleaned, closeThresholdPx, autoClose)
        val working = if (isClosed && cleaned.size > 3 && distance(cleaned.first(), cleaned.last()) <= closeThresholdPx) {
            cleaned.dropLast(1)
        } else {
            cleaned
        }

        if (isClosed && working.size < 3) {
            return fitOpenFallback(cleaned, clampedSmooth)
        }

        val fairPasses = 2 + (clampedSmooth * 6f).roundToInt()
        val faired = fairPoints(working, passes = fairPasses, isClosed = isClosed)

        val epsilon = 1.8f + clampedSmooth * 7.8f
        val simplified = if (isClosed) {
            simplifyClosed(faired, epsilon)
        } else {
            simplifyOpen(faired, epsilon)
        }

        if (!isClosed && simplified.size < 2) return null
        if (isClosed && simplified.size < 3) {
            return fitOpenFallback(faired, clampedSmooth)
        }

        return buildFitResult(simplified, isClosed = isClosed, smoothness = clampedSmooth)
    }

    /**
     * Fast live-preview smoothing applied while the user is still dragging.
     */
    fun smoothPreviewPoints(
        rawPoints: List<Offset>,
        smoothness: Float = DEFAULT_SMOOTHNESS
    ): List<Offset> {
        val cleaned = sanitizeAndDeduplicate(rawPoints, 1.5f)
        if (cleaned.size < 3) return cleaned
        val clamped = smoothness.coerceIn(0f, 1f)
        val passes = 1 + (clamped * 3f).roundToInt()
        return fairPoints(cleaned, passes = passes, isClosed = false)
    }

    /**
     * Returns true when the raw stroke looks like a closed loop whose tail approaches its head.
     */
    fun isLoopCloseCandidate(
        points: List<Offset>,
        closeThresholdPx: Float = DEFAULT_CLOSE_THRESHOLD_PX,
        autoClose: Boolean = true
    ): Boolean {
        if (!autoClose || points.size < 5) return false
        val totalLen = arcLength(points)
        if (totalLen <= closeThresholdPx * 2.4f) return false
        return distance(points.first(), points.last()) <= closeThresholdPx
    }

    private fun fitOpenFallback(points: List<Offset>, smoothness: Float): PencilFitResult? {
        if (points.size < 2) return null
        val simplified = simplifyOpen(points, 1.5f + smoothness * 5f)
        if (simplified.size < 2) return null
        return buildFitResult(simplified, isClosed = false, smoothness = smoothness)
    }

    private fun buildFitResult(
        pts: List<Offset>,
        isClosed: Boolean,
        smoothness: Float
    ): PencilFitResult {
        val n = pts.size
        val rawNodes = ArrayList<RawNode>(n)

        for (i in 0 until n) {
            val curr = pts[i]
            val prev = when {
                isClosed -> pts[(i - 1 + n) % n]
                i > 0 -> pts[i - 1]
                else -> null
            }
            val next = when {
                isClosed -> pts[(i + 1) % n]
                i < n - 1 -> pts[i + 1]
                else -> null
            }

            if (prev == null && next == null) {
                rawNodes.add(RawNode(curr, Offset.Zero, Offset.Zero, isSmooth = false))
                continue
            }

            if (prev == null && next != null) {
                // Open start endpoint: gentle handle toward next point
                val seg = next - curr
                val len = hypot(seg.x, seg.y)
                val factor = (0.28f + smoothness * 0.08f).coerceIn(0f, MAX_HANDLE_SEG_RATIO)
                val outH = if (len > 1e-3f) Offset(seg.x * factor, seg.y * factor) else Offset.Zero
                rawNodes.add(RawNode(curr, Offset.Zero, outH, isSmooth = true))
                continue
            }

            if (prev != null && next == null) {
                // Open end endpoint: gentle handle toward previous point
                val seg = prev - curr
                val len = hypot(seg.x, seg.y)
                val factor = (0.28f + smoothness * 0.08f).coerceIn(0f, MAX_HANDLE_SEG_RATIO)
                val inH = if (len > 1e-3f) Offset(seg.x * factor, seg.y * factor) else Offset.Zero
                rawNodes.add(RawNode(curr, inH, Offset.Zero, isSmooth = true))
                continue
            }

            // Interior or closed vertex
            val p = prev!!
            val nx = next!!
            val vIn = Offset(curr.x - p.x, curr.y - p.y)
            val vOut = Offset(nx.x - curr.x, nx.y - curr.y)
            val lenIn = hypot(vIn.x, vIn.y)
            val lenOut = hypot(vOut.x, vOut.y)

            if (lenIn < 1e-3f || lenOut < 1e-3f) {
                rawNodes.add(RawNode(curr, Offset.Zero, Offset.Zero, isSmooth = false))
                continue
            }

            val turnDeg = turnAngleDegrees(vIn, vOut, lenIn, lenOut)
            val isCorner = turnDeg > CORNER_ANGLE_DEG && smoothness < 0.85f
            if (isCorner) {
                rawNodes.add(RawNode(curr, Offset.Zero, Offset.Zero, isSmooth = false))
                continue
            }

            // Chord-proportional unit tangent (Catmull-Rom / Hobby-inspired smoothness)
            val tx = (nx.x - p.x)
            val ty = (nx.y - p.y)
            val tLen = hypot(tx, ty)
            if (tLen < 1e-3f) {
                rawNodes.add(RawNode(curr, Offset.Zero, Offset.Zero, isSmooth = false))
                continue
            }

            val ux = tx / tLen
            val uy = ty / tLen
            val tension = (0.28f + smoothness * 0.11f).coerceIn(0.20f, MAX_HANDLE_SEG_RATIO)
            val hInLen = min(lenIn * tension, lenIn * MAX_HANDLE_SEG_RATIO)
            val hOutLen = min(lenOut * tension, lenOut * MAX_HANDLE_SEG_RATIO)

            rawNodes.add(
                RawNode(
                    pos = curr,
                    handleIn = Offset(-ux * hInLen, -uy * hInLen),
                    handleOut = Offset(ux * hOutLen, uy * hOutLen),
                    isSmooth = true
                )
            )
        }

        // Compute tight bounding box across anchors (plus minimal safety extent for flat lines)
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (node in rawNodes) {
            minX = min(minX, node.pos.x)
            maxX = max(maxX, node.pos.x)
            minY = min(minY, node.pos.y)
            maxY = max(maxY, node.pos.y)
        }

        var boxW = maxX - minX
        var boxH = maxY - minY
        if (boxW < MIN_BOX_SIZE_PX) {
            val pad = (MIN_BOX_SIZE_PX - boxW) * 0.5f
            minX -= pad
            maxX += pad
            boxW = MIN_BOX_SIZE_PX
        }
        if (boxH < MIN_BOX_SIZE_PX) {
            val pad = (MIN_BOX_SIZE_PX - boxH) * 0.5f
            minY -= pad
            maxY += pad
            boxH = MIN_BOX_SIZE_PX
        }

        val normalized = rawNodes.map { node ->
            VectorAnchorNode(
                xFraction = ((node.pos.x - minX) / boxW).coerceIn(0f, 1f),
                yFraction = ((node.pos.y - minY) / boxH).coerceIn(0f, 1f),
                handleInDx = node.handleIn.x / boxW,
                handleInDy = node.handleIn.y / boxH,
                handleOutDx = node.handleOut.x / boxW,
                handleOutDy = node.handleOut.y / boxH,
                isSmooth = node.isSmooth
            )
        }

        return PencilFitResult(
            x = minX,
            y = minY,
            width = boxW,
            height = boxH,
            nodes = normalized,
            isClosed = isClosed
        )
    }

    private fun sanitizeAndDeduplicate(raw: List<Offset>, minSpacing: Float): List<Offset> {
        val out = ArrayList<Offset>(raw.size)
        for (pt in raw) {
            if (!pt.x.isFinite() || !pt.y.isFinite()) continue
            if (out.isEmpty() || distance(out.last(), pt) >= minSpacing) {
                out.add(pt)
            }
        }
        // Always include the exact final valid sample so open endings land where lifted
        val lastValid = raw.lastOrNull { it.x.isFinite() && it.y.isFinite() }
        if (lastValid != null && out.isNotEmpty() && distance(out.last(), lastValid) > 0.25f) {
            out[out.lastIndex] = lastValid
        }
        return out
    }

    private fun fairPoints(points: List<Offset>, passes: Int, isClosed: Boolean): List<Offset> {
        if (points.size < 3 || passes <= 0) return points
        var curr = points.toMutableList()
        val next = ArrayList<Offset>(points.size)
        val n = curr.size

        repeat(passes) {
            next.clear()
            for (i in 0 until n) {
                if (!isClosed && (i == 0 || i == n - 1)) {
                    next.add(curr[i])
                } else {
                    val prev = curr[(i - 1 + n) % n]
                    val p = curr[i]
                    val nxt = curr[(i + 1) % n]
                    // 1-2-1 Gaussian fairing kernel
                    next.add(
                        Offset(
                            x = prev.x * 0.25f + p.x * 0.5f + nxt.x * 0.25f,
                            y = prev.y * 0.25f + p.y * 0.5f + nxt.y * 0.25f
                        )
                    )
                }
            }
            val tmp = curr
            curr = next.toMutableList()
            next.clear()
            // Keep reference flow clean without extra allocations on small lists
            if (tmp.isEmpty()) return curr
        }
        return curr
    }

    private fun simplifyOpen(points: List<Offset>, epsilon: Float): List<Offset> {
        if (points.size <= 2) return points
        val keep = BooleanArray(points.size)
        keep[0] = true
        keep[points.lastIndex] = true
        rdpMark(points, 0, points.lastIndex, epsilon, keep)
        return points.filterIndexed { idx, _ -> keep[idx] }
    }

    private fun simplifyClosed(points: List<Offset>, epsilon: Float): List<Offset> {
        val n = points.size
        if (n <= 3) return points
        // Split loop at point farthest from index 0 for symmetric simplification
        var farIdx = 1
        var maxDist = -1f
        val p0 = points[0]
        for (i in 1 until n) {
            val d = distance(p0, points[i])
            if (d > maxDist) {
                maxDist = d
                farIdx = i
            }
        }
        val firstHalf = points.subList(0, farIdx + 1)
        val secondHalf = points.subList(farIdx, n) + listOf(p0)

        var s1 = simplifyOpen(firstHalf, epsilon)
        var s2 = simplifyOpen(secondHalf, epsilon)

        // Ensure we never collapse a closed shape below 3 vertices
        if (s1.size + s2.size - 2 < 3 && epsilon > 1.2f) {
            val softer = max(1.0f, epsilon * 0.5f)
            s1 = simplifyOpen(firstHalf, softer)
            s2 = simplifyOpen(secondHalf, softer)
        }

        val merged = ArrayList<Offset>(s1.size + s2.size)
        merged.addAll(s1.dropLast(1))
        merged.addAll(s2.dropLast(1))
        return if (merged.size >= 3) merged else points.take(3)
    }

    private fun rdpMark(
        points: List<Offset>,
        start: Int,
        end: Int,
        epsilon: Float,
        keep: BooleanArray
    ) {
        if (end <= start + 1) return
        val a = points[start]
        val b = points[end]
        var maxD = -1f
        var maxIdx = start

        for (i in (start + 1) until end) {
            val d = perpendicularDistance(points[i], a, b)
            if (d > maxD) {
                maxD = d
                maxIdx = i
            }
        }

        if (maxD > epsilon) {
            keep[maxIdx] = true
            rdpMark(points, start, maxIdx, epsilon, keep)
            rdpMark(points, maxIdx, end, epsilon, keep)
        }
    }

    private fun perpendicularDistance(p: Offset, a: Offset, b: Offset): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-6f) return distance(p, a)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lenSq).coerceIn(0f, 1f)
        val projX = a.x + t * dx
        val projY = a.y + t * dy
        return hypot(p.x - projX, p.y - projY)
    }

    private fun turnAngleDegrees(vIn: Offset, vOut: Offset, lenIn: Float, lenOut: Float): Float {
        val dot = (vIn.x * vOut.x + vIn.y * vOut.y) / (lenIn * lenOut)
        val clamped = dot.coerceIn(-1f, 1f)
        return (acos(clamped.toDouble()) * (180.0 / PI)).toFloat()
    }

    private fun arcLength(pts: List<Offset>): Float {
        var total = 0f
        for (i in 1 until pts.size) {
            total += distance(pts[i - 1], pts[i])
        }
        return total
    }

    private fun distance(a: Offset, b: Offset): Float = hypot(b.x - a.x, b.y - a.y)

    private data class RawNode(
        val pos: Offset,
        val handleIn: Offset,
        val handleOut: Offset,
        val isSmooth: Boolean
    )
}
