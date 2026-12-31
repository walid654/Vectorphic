package com.example.model

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.Path
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Single closed vector polygon contour stored in normalized Art-Brush coordinates:
 * - `u` in `[0f, 1f]` along the brush length (left -> right)
 * - `v` in `[-0.5f, +0.5f]` across the brush thickness (top -> bottom)
 */
class VectorContour(
  val u: FloatArray,
  val v: FloatArray,
) {
  val size: Int get() = u.size
}

/**
 * Complete Adobe Illustrator–style Vector Art Brush compound path silhouette.
 * Rendered with `EVEN_ODD` fill rule so internal dry-brush bristle gaps remain razor-sharp holes.
 */
class CustomBrushVectorArt(
  val contours: List<VectorContour>,
) {
  val isEmpty: Boolean get() = contours.isEmpty()

  /**
   * Builds an unwarped Android [Path] centered at `(0, 0)` with size `drawW × drawH`
   * (for single taps, STAMP mode, and thumbnail previews).
   */
  fun buildFlatPath(drawW: Float, drawH: Float): Path {
    val path = Path()
    path.fillType = Path.FillType.EVEN_ODD
    val halfW = drawW * 0.5f
    for (c in contours) {
      val n = c.size
      if (n < 3) continue
      path.moveTo(c.u[0] * drawW - halfW, c.v[0] * drawH)
      for (i in 1 until n) {
        path.lineTo(c.u[i] * drawW - halfW, c.v[i] * drawH)
      }
      path.close()
    }
    return path
  }
}

/**
 * Traces true infinite-resolution vector compound paths from any transparent brush stamp bitmap
 * using sub-pixel interpolated Marching Squares + closed-polygon Ramer-Douglas-Peucker simplification.
 *
 * Results are cached in memory and persisted as a compact JSON sidecar (`<stampFile>.vec`) so
 * existing brushes automatically upgrade to razor-sharp Illustrator-quality vector strokes on first use.
 */
object CustomBrushVectorizer {
  private const val SIDECAR_VERSION = 2
  private const val MAX_GRID_DIM = 768
  private const val ISO_THRESHOLD = 108f
  private const val RDP_EPSILON_GRID = 0.30f
  private const val MAX_TOTAL_VERTICES = 10_000
  private const val MIN_CONTOUR_AREA_GRID = 0.7f
  private const val MAX_CACHE_ENTRIES = 24
  private const val KEY_SCALE = 16 // Sub-pixel endpoint stitch quantization (1/16 grid cell)

  private val cache = object : LruCache<String, CustomBrushVectorArt>(MAX_CACHE_ENTRIES) {}

  fun sidecarFile(stampPath: String): File = File("$stampPath.vec")

  fun evict(stampPath: String?) {
    if (stampPath.isNullOrBlank()) return
    cache.remove(stampPath)
  }

  fun deleteSidecar(stampPath: String?) {
    if (stampPath.isNullOrBlank()) return
    cache.remove(stampPath)
    runCatching { sidecarFile(stampPath).delete() }
  }

  /**
   * Traces and persists a vector compound path sidecar for a newly extracted stamp bitmap.
   */
  fun traceAndSave(stampPath: String, bitmap: Bitmap): CustomBrushVectorArt {
    val art = traceFromBitmap(bitmap)
    if (!art.isEmpty) {
      cache.put(stampPath, art)
      saveSidecar(stampPath, art)
    }
    return art
  }

  /**
   * Returns cached vector art for [stampPath], reading the `.vec` sidecar if present, or lazily
   * tracing the existing PNG stamp so previously saved brushes become razor-sharp vectors too.
   */
  fun getOrTrace(stampPath: String?): CustomBrushVectorArt? {
    if (stampPath.isNullOrBlank()) return null
    cache.get(stampPath)?.let { return it }

    val loaded = loadSidecar(stampPath)
    if (loaded != null && !loaded.isEmpty) {
      cache.put(stampPath, loaded)
      return loaded
    }

    val bmp = CustomBrushBitmapCache.getAndroidBitmap(stampPath) ?: return null
    val traced = traceFromBitmap(bmp)
    if (traced.isEmpty) return null
    cache.put(stampPath, traced)
    runCatching { saveSidecar(stampPath, traced) }
    return traced
  }

  /**
   * Sub-pixel interpolated Marching Squares tracer with saddle disambiguation and RDP simplification.
   */
  fun traceFromBitmap(src: Bitmap): CustomBrushVectorArt {
    val srcW = src.width
    val srcH = src.height
    if (srcW < 2 || srcH < 2) return CustomBrushVectorArt(emptyList())

    val largest = max(srcW, srcH)
    val scale = if (largest > MAX_GRID_DIM) MAX_GRID_DIM.toFloat() / largest.toFloat() else 1f
    val innerW = (srcW * scale).roundToInt().coerceAtLeast(2)
    val innerH = (srcH * scale).roundToInt().coerceAtLeast(2)

    val working =
      if (innerW == srcW && innerH == srcH) src
      else Bitmap.createScaledBitmap(src, innerW, innerH, true)

    try {
      // Pad with 1 transparent pixel on all 4 sides so every contour is guaranteed 100% closed.
      val gw = innerW + 2
      val gh = innerH + 2
      val alpha = FloatArray(gw * gh)
      val pixels = IntArray(innerW * innerH)
      working.getPixels(pixels, 0, innerW, 0, 0, innerW, innerH)

      var anyOpaque = false
      for (y in 0 until innerH) {
        val dstRow = (y + 1) * gw + 1
        val srcRow = y * innerW
        for (x in 0 until innerW) {
          val a = AndroidColor.alpha(pixels[srcRow + x]).toFloat()
          alpha[dstRow + x] = a
          if (a >= ISO_THRESHOLD) anyOpaque = true
        }
      }
      if (!anyOpaque) return CustomBrushVectorArt(emptyList())

      // Collect oriented iso-contour segments using sub-pixel linear interpolation.
      val adj = HashMap<Long, MutableList<Seg>>(innerW * 4)

      fun addSeg(x1: Float, y1: Float, x2: Float, y2: Float) {
        val k1 = packKey(x1, y1)
        val k2 = packKey(x2, y2)
        if (k1 == k2) return
        val seg = Seg(x1, y1, x2, y2, k1, k2)
        adj.getOrPut(k1) { ArrayList(2) }.add(seg)
        adj.getOrPut(k2) { ArrayList(2) }.add(seg)
      }

      fun interp(a0: Float, a1: Float): Float {
        val d = a1 - a0
        return if (abs(d) < 1e-3f) 0.5f else ((ISO_THRESHOLD - a0) / d).coerceIn(0.02f, 0.98f)
      }

      for (y in 0 until gh - 1) {
        val row0 = y * gw
        val row1 = (y + 1) * gw
        val fy = y.toFloat()
        for (x in 0 until gw - 1) {
          val aTL = alpha[row0 + x]
          val aTR = alpha[row0 + x + 1]
          val aBR = alpha[row1 + x + 1]
          val aBL = alpha[row1 + x]

          var mask = 0
          if (aTL >= ISO_THRESHOLD) mask = mask or 8
          if (aTR >= ISO_THRESHOLD) mask = mask or 4
          if (aBR >= ISO_THRESHOLD) mask = mask or 2
          if (aBL >= ISO_THRESHOLD) mask = mask or 1
          if (mask == 0 || mask == 15) continue

          val fx = x.toFloat()
          // Edge midpoints interpolated to exact iso crossing
          val tx = fx + interp(aTL, aTR); val ty = fy                  // top (TL -> TR)
          val rx = fx + 1f;                 val ry = fy + interp(aTR, aBR) // right (TR -> BR)
          val bx = fx + interp(aBL, aBR); val by = fy + 1f             // bottom (BL -> BR)
          val lx = fx;                      val ly = fy + interp(aTL, aBL) // left (TL -> BL)

          when (mask) {
            1, 14 -> addSeg(lx, ly, bx, by)
            2, 13 -> addSeg(bx, by, rx, ry)
            3, 12 -> addSeg(lx, ly, rx, ry)
            4, 11 -> addSeg(tx, ty, rx, ry)
            5 -> {
              // Saddle case disambiguation via cell center average
              if ((aTL + aTR + aBR + aBL) * 0.25f >= ISO_THRESHOLD) {
                addSeg(lx, ly, tx, ty)
                addSeg(bx, by, rx, ry)
              } else {
                addSeg(lx, ly, bx, by)
                addSeg(tx, ty, rx, ry)
              }
            }
            6, 9 -> addSeg(tx, ty, bx, by)
            7, 8 -> addSeg(lx, ly, tx, ty)
            10 -> {
              if ((aTL + aTR + aBR + aBL) * 0.25f >= ISO_THRESHOLD) {
                addSeg(lx, ly, bx, by)
                addSeg(tx, ty, rx, ry)
              } else {
                addSeg(lx, ly, tx, ty)
                addSeg(bx, by, rx, ry)
              }
            }
          }
        }
      }

      if (adj.isEmpty()) return CustomBrushVectorArt(emptyList())

      // Stitch undirected edge segments into closed loops
      val rawLoops = ArrayList<Pair<Float, Pair<FloatArray, FloatArray>>>()
      val xsBuf = ArrayList<Float>(128)
      val ysBuf = ArrayList<Float>(128)

      val allSegs = LinkedHashSet<Seg>()
      for (list in adj.values) {
        allSegs.addAll(list)
      }

      for (startSeg in allSegs) {
        if (startSeg.used) continue
        xsBuf.clear()
        ysBuf.clear()

        startSeg.used = true
        xsBuf.add(startSeg.x1)
        ysBuf.add(startSeg.y1)
        var curKey = startSeg.k2
        var curX = startSeg.x2
        var curY = startSeg.y2
        val startKey = startSeg.k1

        var guard = 0
        while (curKey != startKey && guard < 80_000) {
          guard++
          xsBuf.add(curX)
          ysBuf.add(curY)
          val candidates = adj[curKey] ?: break
          var nextSeg: Seg? = null
          for (cand in candidates) {
            if (!cand.used) {
              nextSeg = cand
              break
            }
          }
          if (nextSeg == null) break
          nextSeg.used = true
          if (nextSeg.k1 == curKey) {
            curKey = nextSeg.k2
            curX = nextSeg.x2
            curY = nextSeg.y2
          } else {
            curKey = nextSeg.k1
            curX = nextSeg.x1
            curY = nextSeg.y1
          }
        }

        if (xsBuf.size >= 4) {
          val n = xsBuf.size
          val xs = FloatArray(n) { xsBuf[it] }
          val ys = FloatArray(n) { ysBuf[it] }
          val area = abs(signedPolygonArea(xs, ys))
          if (area >= MIN_CONTOUR_AREA_GRID) {
            rawLoops.add(area to (xs to ys))
          }
        }
      }

      if (rawLoops.isEmpty()) return CustomBrushVectorArt(emptyList())

      // Keep largest contours first so fine bristles stay intact under the vertex budget
      rawLoops.sortByDescending { it.first }

      var epsilon = RDP_EPSILON_GRID
      var simplified = simplifyAll(rawLoops, epsilon)
      var totalVerts = simplified.sumOf { it.first.size }

      // Adaptively relax tolerance only if a super-noisy photo produces too many vertices
      var relaxPass = 0
      while (totalVerts > MAX_TOTAL_VERTICES && relaxPass < 5) {
        epsilon *= 1.35f
        simplified = simplifyAll(rawLoops, epsilon)
        totalVerts = simplified.sumOf { it.first.size }
        relaxPass++
      }

      val normW = (innerW - 1).coerceAtLeast(1).toFloat()
      val normH = (innerH - 1).coerceAtLeast(1).toFloat()
      val contours = ArrayList<VectorContour>(simplified.size)
      var budgetLeft = MAX_TOTAL_VERTICES
      for ((xs, ys) in simplified) {
        if (xs.size < 3 || xs.size > budgetLeft) continue
        val uArr = FloatArray(xs.size) { ((xs[it] - 1f) / normW).coerceIn(0f, 1f) }
        val vArr = FloatArray(ys.size) { (((ys[it] - 1f) / normH) - 0.5f).coerceIn(-0.52f, 0.52f) }
        contours.add(VectorContour(uArr, vArr))
        budgetLeft -= xs.size
      }

      return CustomBrushVectorArt(contours)
    } finally {
      if (working !== src && !working.isRecycled) working.recycle()
    }
  }

  private fun simplifyAll(
    rawLoops: List<Pair<Float, Pair<FloatArray, FloatArray>>>,
    epsilon: Float,
  ): List<Pair<FloatArray, FloatArray>> {
    val out = ArrayList<Pair<FloatArray, FloatArray>>(rawLoops.size)
    for ((_, poly) in rawLoops) {
      val (sx, sy) = simplifyClosedRdp(poly.first, poly.second, epsilon)
      if (sx.size >= 3) {
        out.add(sx to sy)
      }
    }
    return out
  }

  private fun simplifyClosedRdp(
    xs: FloatArray,
    ys: FloatArray,
    epsilon: Float,
  ): Pair<FloatArray, FloatArray> {
    val n = xs.size
    if (n <= 4) return xs to ys

    // Find point farthest from index 0 to split the closed ring cleanly into two open chains
    var farIdx = 1
    var maxDistSq = -1f
    val x0 = xs[0]
    val y0 = ys[0]
    for (i in 1 until n) {
      val dx = xs[i] - x0
      val dy = ys[i] - y0
      val dSq = dx * dx + dy * dy
      if (dSq > maxDistSq) {
        maxDistSq = dSq
        farIdx = i
      }
    }

    val keep = BooleanArray(n)
    keep[0] = true
    keep[farIdx] = true

    val stack = IntArray(n * 2 + 8)
    var sp = 0
    // First half: 0 .. farIdx
    stack[sp++] = 0
    stack[sp++] = farIdx
    // Second half: farIdx .. n (where n wraps back to 0)
    stack[sp++] = farIdx
    stack[sp++] = n

    while (sp > 0) {
      val end = stack[--sp]
      val start = stack[--sp]
      if (end - start <= 1) continue

      val ax = xs[start % n]
      val ay = ys[start % n]
      val bx = xs[end % n]
      val by = ys[end % n]
      val dx = bx - ax
      val dy = by - ay
      val segLen = hypot(dx, dy)

      var bestIdx = -1
      var bestDist = 0f
      for (i in start + 1 until end) {
        val px = xs[i % n]
        val py = ys[i % n]
        val dist =
          if (segLen < 1e-4f) {
            hypot(px - ax, py - ay)
          } else {
            abs(dx * (ay - py) - (ax - px) * dy) / segLen
          }
        if (dist > bestDist) {
          bestDist = dist
          bestIdx = i
        }
      }

      if (bestDist > epsilon && bestIdx != -1) {
        keep[bestIdx % n] = true
        if (sp + 4 < stack.size) {
          stack[sp++] = start
          stack[sp++] = bestIdx
          stack[sp++] = bestIdx
          stack[sp++] = end
        }
      }
    }

    var keptCount = 0
    for (b in keep) if (b) keptCount++
    if (keptCount < 3) return xs to ys
    val outX = FloatArray(keptCount)
    val outY = FloatArray(keptCount)
    var k = 0
    for (i in 0 until n) {
      if (keep[i]) {
        outX[k] = xs[i]
        outY[k] = ys[i]
        k++
      }
    }
    return outX to outY
  }

  private fun signedPolygonArea(xs: FloatArray, ys: FloatArray): Float {
    var sum = 0f
    val n = xs.size
    var j = n - 1
    for (i in 0 until n) {
      sum += (xs[j] + xs[i]) * (ys[j] - ys[i])
      j = i
    }
    return sum * 0.5f
  }

  private fun packKey(x: Float, y: Float): Long {
    val qx = (x * KEY_SCALE).roundToInt().toLong() and 0xFFFFFFFFL
    val qy = (y * KEY_SCALE).roundToInt().toLong() and 0xFFFFFFFFL
    return (qx shl 32) or qy
  }

  private class Seg(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val k1: Long,
    val k2: Long,
    var used: Boolean = false,
  )

  private fun saveSidecar(stampPath: String, art: CustomBrushVectorArt) {
    runCatching {
      val root = JSONObject()
      val arr = JSONArray()
      for (c in art.contours) {
        val pts = JSONArray()
        for (i in 0 until c.size) {
          // 5 decimal places gives razor-sharp sub-pixel precision at 1536px+ artboard scale
          pts.put(Math.round(c.u[i] * 100_000f) / 100_000.0)
          pts.put(Math.round(c.v[i] * 100_000f) / 100_000.0)
        }
        arr.put(pts)
      }
      root.put("v", SIDECAR_VERSION)
      root.put("c", arr)
      sidecarFile(stampPath).writeText(root.toString())
    }
  }

  private fun loadSidecar(stampPath: String): CustomBrushVectorArt? {
    val f = sidecarFile(stampPath)
    if (!f.exists() || !f.isFile) return null
    return runCatching {
      val root = JSONObject(f.readText())
      // Automatically upgrade older low-res v1 caches to HD v2 vectors on next load
      if (root.optInt("v", 1) < SIDECAR_VERSION) return@runCatching null
      val arr = root.optJSONArray("c") ?: return@runCatching null
      val list = ArrayList<VectorContour>(arr.length())
      for (i in 0 until arr.length()) {
        val pts = arr.optJSONArray(i) ?: continue
        val n = pts.length() / 2
        if (n < 3) continue
        val uArr = FloatArray(n)
        val vArr = FloatArray(n)
        for (k in 0 until n) {
          uArr[k] = pts.getDouble(k * 2).toFloat()
          vArr[k] = pts.getDouble(k * 2 + 1).toFloat()
        }
        list.add(VectorContour(uArr, vArr))
      }
      if (list.isEmpty()) null else CustomBrushVectorArt(list)
    }.getOrNull()
  }
}
