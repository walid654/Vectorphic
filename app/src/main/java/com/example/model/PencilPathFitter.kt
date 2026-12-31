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
 * Converts raw freehand Pencil pointer samples into a clean, minimal-anchor
 * Adobe Illustrator–style cubic Bezier [VectorPathElement] description.
 *
 * Pipeline:
 * 1. Sanitize & deduplicate jittery micro-segments.
 * 2. Detect closed-loop snap when [autoClose] is enabled and endpoint approaches start.
 * 3. Multi-pass Gaussian fairing controlled by [smoothness] (`0f..1f`).
 * 4. Scale-aware density thinning & chord-window corner detection.
 * 5. Philip J. Schneider least-squares cubic Bezier curve fitting per smooth span
 *    (drastically fewer anchors than polyline RDP while preserving smooth curves & crisp corners).
 * 6. Normalize anchors and handles into the tight bounding box.
 */
object PencilPathFitter {

    const val DEFAULT_SMOOTHNESS = 0.65f
    const val DEFAULT_CLOSE_THRESHOLD_PX = 28f
    private const val MIN_POINT_SPACING_PX = 2.0f
    private const val MIN_BOX_SIZE_PX = 8.0f
    private const val CORNER_ANGLE_DEG = 64f
    private const val MAX_HANDLE_CHORD_RATIO = 0.85f
    private const val MAX_REPARAM_ITERATIONS = 4
    private const val MAX_FIT_DEPTH = 7

    private data class BezierSeg(
        val p0: Offset,
        val c1: Offset,
        val c2: Offset,
        val p3: Offset
    )

    private data class RawNode(
        val pos: Offset,
        var handleIn: Offset,
        var handleOut: Offset,
        var isSmooth: Boolean
    )

    /**
     * Fits raw freehand artboard points into a smooth, low-anchor [PencilFitResult].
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
        val working =
            if (isClosed && cleaned.size > 3 && distance(cleaned.first(), cleaned.last()) <= closeThresholdPx) {
                cleaned.dropLast(1)
            } else {
                cleaned
            }

        if (isClosed && working.size < 3) {
            return fitOpenFallback(cleaned, clampedSmooth)
        }

        val span = computeSpan(working)
        val fairPasses = 2 + (clampedSmooth * 6f).roundToInt()
        // Detect true corners on a lightly-smoothed copy so heavy fairing never melts sharp corners
        val cornerDetectPts = fairPoints(working, passes = 1, isClosed = isClosed)
        val rawCorners =
            detectCornerIndices(
                pts = cornerDetectPts,
                isClosed = isClosed,
                span = span,
                smoothness = clampedSmooth,
            )

        // Error tolerance scales gently with stroke size so large artboard strokes get
        // Illustrator-like sparse anchors while small test curves remain accurate.
        val baseError = 2.4f + clampedSmooth * 11.5f
        val spanFactor = (max(span, 200f) / 280f).coerceIn(1f, 3.0f)
        val fitError = baseError * spanFactor
        val thinSpacing = max(MIN_POINT_SPACING_PX, span * (0.008f + clampedSmooth * 0.012f))

        val rawNodes =
            if (isClosed) {
                fitClosedToNodes(working, rawCorners, fairPasses, thinSpacing, fitError)
            } else {
                fitOpenToNodes(working, rawCorners, fairPasses, thinSpacing, fitError)
            }

        if (!isClosed && rawNodes.size < 2) {
            return fitOpenFallback(working, clampedSmooth)
        }
        if (isClosed && rawNodes.size < 3) {
            return fitOpenFallback(working, clampedSmooth)
        }

        val prunedNodes = pruneTinySmoothNodes(rawNodes, isClosed, minSegLen = max(6f, span * 0.032f))
        val finalNodes =
            if ((isClosed && prunedNodes.size >= 3) || (!isClosed && prunedNodes.size >= 2)) {
                prunedNodes
            } else {
                rawNodes
            }

        return normalizeNodesToResult(finalNodes, isClosed = isClosed)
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
        val p0 = points.first()
        val p1 = points.last()
        val seg = p1 - p0
        val len = hypot(seg.x, seg.y)
        val factor = (0.28f + smoothness * 0.06f).coerceIn(0f, 0.35f)
        val h = if (len > 1e-3f) Offset(seg.x * factor, seg.y * factor) else Offset.Zero
        val nodes =
            listOf(
                RawNode(p0, Offset.Zero, h, isSmooth = true),
                RawNode(p1, Offset(-h.x, -h.y), Offset.Zero, isSmooth = true),
            )
        return normalizeNodesToResult(nodes, isClosed = false)
    }

    private fun fitOpenToNodes(
        pts: List<Offset>,
        corners: List<Int>,
        fairPasses: Int,
        thinSpacing: Float,
        fitError: Float,
    ): List<RawNode> {
        val splitIndices = buildList {
            add(0)
            addAll(corners.filter { it in 1 until pts.lastIndex })
            add(pts.lastIndex)
        }.distinct().sorted()

        val allSegments = ArrayList<BezierSeg>()
        val cornerFlags = ArrayList<Boolean>() // true at junction after segment i if junction is a corner

        for (k in 0 until splitIndices.lastIndex) {
            val startIdx = splitIndices[k]
            val endIdx = splitIndices[k + 1]
            val rawSub = pts.subList(startIdx, endIdx + 1)
            val fairedSub = fairPoints(rawSub, passes = fairPasses, isClosed = false)
            val subPts = thinPoints(fairedSub, minSpacing = thinSpacing, isClosed = false)
            if (subPts.size < 2) continue
            val tStart = unitVec(subPts[1] - subPts[0])
            val tEnd = unitVec(subPts[subPts.lastIndex - 1] - subPts[subPts.lastIndex])
            val fitted = fitCubicSpan(subPts, tStart, tEnd, fitError * fitError, depth = 0)
            allSegments.addAll(fitted)
            for (s in fitted.indices) {
                val isLastInSub = s == fitted.lastIndex
                val isCornerAfter = isLastInSub && endIdx != pts.lastIndex
                cornerFlags.add(isCornerAfter)
            }
        }

        if (allSegments.isEmpty()) return emptyList()
        val nodes = ArrayList<RawNode>(allSegments.size + 1)
        nodes.add(
            RawNode(
                pos = allSegments.first().p0,
                handleIn = Offset.Zero,
                handleOut = clampHandle(allSegments.first().c1 - allSegments.first().p0, distance(allSegments.first().p0, allSegments.first().p3)),
                isSmooth = true,
            )
        )
        for (i in allSegments.indices) {
            val seg = allSegments[i]
            val chord = distance(seg.p0, seg.p3)
            val inH = clampHandle(seg.c2 - seg.p3, chord)
            val isLast = i == allSegments.lastIndex
            if (isLast) {
                nodes.add(
                    RawNode(
                        pos = seg.p3,
                        handleIn = inH,
                        handleOut = Offset.Zero,
                        isSmooth = true,
                    )
                )
            } else {
                val nextSeg = allSegments[i + 1]
                val nextChord = distance(nextSeg.p0, nextSeg.p3)
                val outH = clampHandle(nextSeg.c1 - nextSeg.p0, nextChord)
                val isCorner = cornerFlags[i]
                nodes.add(
                    RawNode(
                        pos = seg.p3,
                        handleIn = if (isCorner) Offset.Zero else inH,
                        handleOut = if (isCorner) Offset.Zero else outH,
                        isSmooth = !isCorner,
                    )
                )
            }
        }
        return nodes
    }

    private fun fitClosedToNodes(
        pts: List<Offset>,
        corners: List<Int>,
        fairPasses: Int,
        thinSpacing: Float,
        fitError: Float,
    ): List<RawNode> {
        val allSegments = ArrayList<BezierSeg>()
        val cornerBeforeSeg = ArrayList<Boolean>()

        if (corners.isNotEmpty()) {
            val splitIndices = corners.sorted()
            for (k in splitIndices.indices) {
                val startIdx = splitIndices[k]
                val endIdx = splitIndices[(k + 1) % splitIndices.size]
                val rawSub = extractClosedSubList(pts, startIdx, endIdx)
                val fairedSub = fairPoints(rawSub, passes = fairPasses, isClosed = false)
                val subPts = thinPoints(fairedSub, minSpacing = thinSpacing, isClosed = false)
                if (subPts.size < 2) continue
                val tStart = unitVec(subPts[1] - subPts[0])
                val tEnd = unitVec(subPts[subPts.lastIndex - 1] - subPts[subPts.lastIndex])
                val fitted = fitCubicSpan(subPts, tStart, tEnd, fitError * fitError, depth = 0)
                for (s in fitted.indices) {
                    allSegments.add(fitted[s])
                    cornerBeforeSeg.add(s == 0)
                }
            }
        } else {
            val faired = fairPoints(pts, passes = fairPasses, isClosed = true)
            val thinned = thinPoints(faired, minSpacing = thinSpacing, isClosed = true)
            val n = thinned.size
            if (n < 3) return emptyList()
            var farIdx = 1
            var maxD = -1f
            for (i in 1 until n) {
                val d = distance(thinned[0], thinned[i])
                if (d > maxD) {
                    maxD = d
                    farIdx = i
                }
            }
            val splitIndices =
                if (n >= 12) {
                    val q1 = findFarthestFromSegment(thinned, 0, farIdx)
                    val q2 = findFarthestFromSegment(thinned, farIdx, n)
                    listOf(0, q1, farIdx, q2).filter { it in 0 until n }.distinct().sorted()
                } else {
                    listOf(0, farIdx).distinct().sorted()
                }

            for (k in splitIndices.indices) {
                val startIdx = splitIndices[k]
                val endIdx = splitIndices[(k + 1) % splitIndices.size]
                val subPts = extractClosedSubList(thinned, startIdx, endIdx)
                if (subPts.size < 2) continue
                val tStart = unitVec(thinned[(startIdx + 1) % n] - thinned[(startIdx - 1 + n) % n])
                val tEnd = unitVec(thinned[(endIdx - 1 + n) % n] - thinned[(endIdx + 1) % n])
                val fitted = fitCubicSpan(subPts, tStart, tEnd, fitError * fitError, depth = 0)
                for (s in fitted.indices) {
                    allSegments.add(fitted[s])
                    cornerBeforeSeg.add(false)
                }
            }
        }

        if (allSegments.size < 2) return emptyList()
        val nodes = ArrayList<RawNode>(allSegments.size)
        for (i in allSegments.indices) {
            val prevSeg = allSegments[(i - 1 + allSegments.size) % allSegments.size]
            val nextSeg = allSegments[i]
            val isCorner = cornerBeforeSeg[i]
            val prevChord = distance(prevSeg.p0, prevSeg.p3)
            val nextChord = distance(nextSeg.p0, nextSeg.p3)
            nodes.add(
                RawNode(
                    pos = nextSeg.p0,
                    handleIn = if (isCorner) Offset.Zero else clampHandle(prevSeg.c2 - prevSeg.p3, prevChord),
                    handleOut = if (isCorner) Offset.Zero else clampHandle(nextSeg.c1 - nextSeg.p0, nextChord),
                    isSmooth = !isCorner,
                )
            )
        }
        return nodes
    }

    private fun extractClosedSubList(pts: List<Offset>, startIdx: Int, endIdx: Int): List<Offset> {
        val n = pts.size
        val out = ArrayList<Offset>()
        var i = startIdx
        out.add(pts[i])
        var guard = 0
        while (i != endIdx && guard <= n) {
            i = (i + 1) % n
            out.add(pts[i])
            guard++
        }
        return out
    }

    private fun findFarthestFromSegment(pts: List<Offset>, startIdx: Int, endIdxExclusive: Int): Int {
        val n = pts.size
        val a = pts[startIdx % n]
        val b = pts[endIdxExclusive % n]
        var bestIdx = (startIdx + 1) % n
        var bestDist = -1f
        val end = if (endIdxExclusive <= startIdx) endIdxExclusive + n else endIdxExclusive
        for (rawI in (startIdx + 1) until end) {
            val idx = rawI % n
            val d = perpendicularDistance(pts[idx], a, b)
            if (d > bestDist) {
                bestDist = d
                bestIdx = idx
            }
        }
        return bestIdx
    }

    /**
     * Detects genuine sharp corners using a chord window so minor hand tremor doesn't create
     * spurious corner nodes along a curved stroke.
     */
    private fun detectCornerIndices(
        pts: List<Offset>,
        isClosed: Boolean,
        span: Float,
        smoothness: Float,
    ): List<Int> {
        if (smoothness >= 0.85f || pts.size < 5) return emptyList()
        val n = pts.size
        val windowDist = max(12f, span * 0.065f)
        val thresholdDeg = CORNER_ANGLE_DEG + smoothness * 14f
        val candidates = ArrayList<Pair<Int, Float>>()

        val startI = if (isClosed) 0 else 2
        val endI = if (isClosed) n - 1 else n - 3
        if (endI < startI) return emptyList()

        for (i in startI..endI) {
            val curr = pts[i]
            val backPt = stepAlong(pts, i, -1, windowDist, isClosed) ?: continue
            val fwdPt = stepAlong(pts, i, 1, windowDist, isClosed) ?: continue
            val vIn = curr - backPt
            val vOut = fwdPt - curr
            val lenIn = hypot(vIn.x, vIn.y)
            val lenOut = hypot(vOut.x, vOut.y)
            if (lenIn < 6f || lenOut < 6f) continue
            val turn = turnAngleDegrees(vIn, vOut, lenIn, lenOut)
            if (turn >= thresholdDeg) {
                candidates.add(i to turn)
            }
        }

        if (candidates.isEmpty()) return emptyList()

        // Non-maximum suppression: keep the sharpest peak within each local cluster
        val minIndexGap = max(2, (n * 0.05f).roundToInt())
        val selected = ArrayList<Int>()
        for ((idx, angle) in candidates.sortedByDescending { it.second }) {
            val tooClose =
                selected.any { existing ->
                    val diff = abs(idx - existing)
                    val wrapped = if (isClosed) min(diff, n - diff) else diff
                    wrapped < minIndexGap
                }
            if (!tooClose) {
                selected.add(idx)
            }
        }
        return selected.sorted()
    }

    private fun stepAlong(
        pts: List<Offset>,
        fromIdx: Int,
        dir: Int,
        targetDist: Float,
        isClosed: Boolean,
    ): Offset? {
        val n = pts.size
        var acc = 0f
        var curr = fromIdx
        var prev = pts[curr]
        repeat(min(n - 1, 10)) {
            val next =
                if (isClosed) (curr + dir + n) % n
                else curr + dir
            if (!isClosed && (next < 0 || next >= n)) {
                return if (acc > 1e-3f) prev else null
            }
            val p = pts[next]
            acc += distance(prev, p)
            prev = p
            curr = next
            if (acc >= targetDist) return p
        }
        return if (acc > 1e-3f) prev else null
    }

    /**
     * Philip J. Schneider's recursive least-squares cubic Bezier fitter.
     */
    private fun fitCubicSpan(
        pts: List<Offset>,
        tHat1: Offset,
        tHat2: Offset,
        errorSq: Float,
        depth: Int,
    ): List<BezierSeg> {
        val n = pts.size
        if (n <= 1) return emptyList()
        if (n == 2) {
            val dist = distance(pts[0], pts[1]) / 3f
            return listOf(
                BezierSeg(
                    p0 = pts[0],
                    c1 = pts[0] + tHat1 * dist,
                    c2 = pts[1] + tHat2 * dist,
                    p3 = pts[1],
                )
            )
        }

        var u = chordLengthParameterize(pts)
        var seg = generateBezier(pts, u, tHat1, tHat2)
        var (maxErrSq, splitIdx) = computeMaxError(pts, seg, u)
        if (maxErrSq <= errorSq) {
            return listOf(seg)
        }

        // Only iterate Newton-Raphson reparameterization when moderately close to target error
        if (maxErrSq < errorSq * 9f) {
            repeat(MAX_REPARAM_ITERATIONS) {
                val uPrime = reparameterize(pts, u, seg)
                val cand = generateBezier(pts, uPrime, tHat1, tHat2)
                val (err, idx) = computeMaxError(pts, cand, uPrime)
                u = uPrime
                seg = cand
                maxErrSq = err
                splitIdx = idx
                if (maxErrSq <= errorSq) {
                    return listOf(seg)
                }
            }
        }

        if (depth >= MAX_FIT_DEPTH || splitIdx <= 0 || splitIdx >= n - 1) {
            return listOf(seg)
        }

        val tCenter = computeCenterTangent(pts, splitIdx)
        val left = fitCubicSpan(pts.subList(0, splitIdx + 1), tHat1, tCenter, errorSq, depth + 1)
        val right = fitCubicSpan(pts.subList(splitIdx, n), Offset(-tCenter.x, -tCenter.y), tHat2, errorSq, depth + 1)
        return left + right
    }

    private fun generateBezier(
        pts: List<Offset>,
        u: FloatArray,
        tHat1: Offset,
        tHat2: Offset,
    ): BezierSeg {
        val last = pts.lastIndex
        val p0 = pts[0]
        val p3 = pts[last]

        var c00 = 0.0
        var c01 = 0.0
        var c11 = 0.0
        var x0 = 0.0
        var x1 = 0.0

        for (i in 0..last) {
            val t = u[i].toDouble()
            val mt = 1.0 - t
            val b0 = mt * mt * mt
            val b1 = 3.0 * mt * mt * t
            val b2 = 3.0 * mt * t * t
            val b3 = t * t * t

            val a1x = tHat1.x * b1
            val a1y = tHat1.y * b1
            val a2x = tHat2.x * b2
            val a2y = tHat2.y * b2

            c00 += a1x * a1x + a1y * a1y
            c01 += a1x * a2x + a1y * a2y
            c11 += a2x * a2x + a2y * a2y

            val tmpX = pts[i].x - (p0.x * (b0 + b1) + p3.x * (b2 + b3))
            val tmpY = pts[i].y - (p0.y * (b0 + b1) + p3.y * (b2 + b3))
            x0 += a1x * tmpX + a1y * tmpY
            x1 += a2x * tmpX + a2y * tmpY
        }

        val detC0C1 = c00 * c11 - c01 * c01
        val detC0X = c00 * x1 - c01 * x0
        val detXC1 = x0 * c11 - x1 * c01

        val alphaL: Double
        val alphaR: Double
        if (abs(detC0C1) > 1e-6) {
            alphaL = detXC1 / detC0C1
            alphaR = detC0X / detC0C1
        } else {
            val c0 = c00 + c01
            val fallback = if (abs(c0) > 1e-6) x0 / c0 else 0.0
            alphaL = fallback
            alphaR = fallback
        }

        val segLen = distance(p0, p3).toDouble()
        val epsilon = 1.0e-6 * max(segLen, 1.0)
        val safeL: Float
        val safeR: Float
        if (alphaL < epsilon || alphaR < epsilon || alphaL > segLen * 1.1 || alphaR > segLen * 1.1) {
            val dist = (segLen / 3.0).toFloat()
            safeL = dist
            safeR = dist
        } else {
            safeL = alphaL.toFloat()
            safeR = alphaR.toFloat()
        }

        return BezierSeg(
            p0 = p0,
            c1 = p0 + tHat1 * safeL,
            c2 = p3 + tHat2 * safeR,
            p3 = p3,
        )
    }

    private fun chordLengthParameterize(pts: List<Offset>): FloatArray {
        val u = FloatArray(pts.size)
        for (i in 1 until pts.size) {
            u[i] = u[i - 1] + distance(pts[i - 1], pts[i])
        }
        val total = u.last()
        if (total > 1e-5f) {
            for (i in 1 until u.size) {
                u[i] = u[i] / total
            }
        }
        return u
    }

    private fun reparameterize(pts: List<Offset>, u: FloatArray, seg: BezierSeg): FloatArray {
        val out = FloatArray(pts.size)
        for (i in pts.indices) {
            out[i] = newtonRaphsonRootFind(seg, pts[i], u[i])
        }
        return out
    }

    private fun newtonRaphsonRootFind(seg: BezierSeg, p: Offset, u: Float): Float {
        val q = evalBezier(seg, u)
        val d1 = evalBezierDeriv1(seg, u)
        val d2 = evalBezierDeriv2(seg, u)
        val diffX = q.x - p.x
        val diffY = q.y - p.y
        val num = diffX * d1.x + diffY * d1.y
        val den = d1.x * d1.x + d1.y * d1.y + diffX * d2.x + diffY * d2.y
        if (abs(den) < 1e-6f) return u
        return (u - num / den).coerceIn(0f, 1f)
    }

    private fun computeMaxError(pts: List<Offset>, seg: BezierSeg, u: FloatArray): Pair<Float, Int> {
        var maxDistSq = 0f
        var splitIdx = pts.size / 2
        for (i in 1 until pts.lastIndex) {
            val q = evalBezier(seg, u[i])
            val dx = q.x - pts[i].x
            val dy = q.y - pts[i].y
            val dSq = dx * dx + dy * dy
            if (dSq > maxDistSq) {
                maxDistSq = dSq
                splitIdx = i
            }
        }
        return maxDistSq to splitIdx
    }

    private fun evalBezier(seg: BezierSeg, t: Float): Offset {
        val mt = 1f - t
        val b0 = mt * mt * mt
        val b1 = 3f * mt * mt * t
        val b2 = 3f * mt * t * t
        val b3 = t * t * t
        return Offset(
            seg.p0.x * b0 + seg.c1.x * b1 + seg.c2.x * b2 + seg.p3.x * b3,
            seg.p0.y * b0 + seg.c1.y * b1 + seg.c2.y * b2 + seg.p3.y * b3,
        )
    }

    private fun evalBezierDeriv1(seg: BezierSeg, t: Float): Offset {
        val mt = 1f - t
        val c0 = 3f * mt * mt
        val c1 = 6f * mt * t
        val c2 = 3f * t * t
        return Offset(
            (seg.c1.x - seg.p0.x) * c0 + (seg.c2.x - seg.c1.x) * c1 + (seg.p3.x - seg.c2.x) * c2,
            (seg.c1.y - seg.p0.y) * c0 + (seg.c2.y - seg.c1.y) * c1 + (seg.p3.y - seg.c2.y) * c2,
        )
    }

    private fun evalBezierDeriv2(seg: BezierSeg, t: Float): Offset {
        val mt = 1f - t
        val c0 = 6f * mt
        val c1 = 6f * t
        return Offset(
            (seg.c2.x - 2f * seg.c1.x + seg.p0.x) * c0 + (seg.p3.x - 2f * seg.c2.x + seg.c1.x) * c1,
            (seg.c2.y - 2f * seg.c1.y + seg.p0.y) * c0 + (seg.p3.y - 2f * seg.c2.y + seg.c1.y) * c1,
        )
    }

    private fun computeCenterTangent(pts: List<Offset>, splitIdx: Int): Offset {
        val v1 = pts[splitIdx - 1] - pts[splitIdx]
        val v2 = pts[splitIdx] - pts[splitIdx + 1]
        val avg = Offset((v1.x + v2.x) * 0.5f, (v1.y + v2.y) * 0.5f)
        val u = unitVec(avg)
        return if (u == Offset.Zero) unitVec(v1) else u
    }

    private fun pruneTinySmoothNodes(
        nodes: List<RawNode>,
        isClosed: Boolean,
        minSegLen: Float,
    ): List<RawNode> {
        if (nodes.size <= if (isClosed) 3 else 2) return nodes
        val out = ArrayList<RawNode>(nodes.size)
        for (i in nodes.indices) {
            val node = nodes[i]
            val isEndpoint = !isClosed && (i == 0 || i == nodes.lastIndex)
            if (isEndpoint || !node.isSmooth || out.isEmpty()) {
                out.add(node)
                continue
            }
            if (distance(out.last().pos, node.pos) >= minSegLen) {
                out.add(node)
            } else {
                // Keep the outgoing handle of the dropped node transferred only if useful
                if (out.last().isSmooth) {
                    out.last().handleOut = node.handleOut
                }
            }
        }
        return out
    }

    private fun normalizeNodesToResult(rawNodes: List<RawNode>, isClosed: Boolean): PencilFitResult {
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
                isSmooth = node.isSmooth,
            )
        }

        return PencilFitResult(
            x = minX,
            y = minY,
            width = boxW,
            height = boxH,
            nodes = normalized,
            isClosed = isClosed,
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
        val lastValid = raw.lastOrNull { it.x.isFinite() && it.y.isFinite() }
        if (lastValid != null && out.isNotEmpty() && distance(out.last(), lastValid) > 0.25f) {
            out[out.lastIndex] = lastValid
        }
        return out
    }

    private fun thinPoints(pts: List<Offset>, minSpacing: Float, isClosed: Boolean): List<Offset> {
        if (pts.size <= if (isClosed) 4 else 2) return pts
        val out = ArrayList<Offset>(pts.size)
        out.add(pts.first())
        for (i in 1 until pts.lastIndex) {
            if (distance(out.last(), pts[i]) >= minSpacing) {
                out.add(pts[i])
            }
        }
        if (isClosed) {
            if (distance(out.last(), pts.last()) >= minSpacing * 0.5f) {
                out.add(pts.last())
            }
        } else {
            out.add(pts.last())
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
                    next.add(
                        Offset(
                            x = prev.x * 0.25f + p.x * 0.5f + nxt.x * 0.25f,
                            y = prev.y * 0.25f + p.y * 0.5f + nxt.y * 0.25f,
                        )
                    )
                }
            }
            val tmp = curr
            curr = next.toMutableList()
            next.clear()
            if (tmp.isEmpty()) return curr
        }
        return curr
    }

    private fun computeSpan(pts: List<Offset>): Float {
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (p in pts) {
            if (p.x < minX) minX = p.x
            if (p.x > maxX) maxX = p.x
            if (p.y < minY) minY = p.y
            if (p.y > maxY) maxY = p.y
        }
        return max(maxX - minX, maxY - minY).coerceAtLeast(1f)
    }

    private fun clampHandle(h: Offset, chordLen: Float): Offset {
        val len = hypot(h.x, h.y)
        val maxLen = chordLen * MAX_HANDLE_CHORD_RATIO
        if (len <= maxLen || len < 1e-4f) return h
        val s = maxLen / len
        return Offset(h.x * s, h.y * s)
    }

    private fun unitVec(v: Offset): Offset {
        val len = hypot(v.x, v.y)
        return if (len > 1e-5f) Offset(v.x / len, v.y / len) else Offset.Zero
    }

    private fun perpendicularDistance(p: Offset, a: Offset, b: Offset): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-6f) return distance(p, a)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lenSq).coerceIn(0f, 1f)
        return hypot(p.x - (a.x + t * dx), p.y - (a.y + t * dy))
    }

    private fun turnAngleDegrees(vIn: Offset, vOut: Offset, lenIn: Float, lenOut: Float): Float {
        val dot = (vIn.x * vOut.x + vIn.y * vOut.y) / (lenIn * lenOut)
        return (acos(dot.coerceIn(-1f, 1f).toDouble()) * (180.0 / PI)).toFloat()
    }

    private fun arcLength(pts: List<Offset>): Float {
        var total = 0f
        for (i in 1 until pts.size) {
            total += distance(pts[i - 1], pts[i])
        }
        return total
    }

    private fun distance(a: Offset, b: Offset): Float = hypot(b.x - a.x, b.y - a.y)
}
