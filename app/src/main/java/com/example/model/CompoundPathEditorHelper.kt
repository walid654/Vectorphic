package com.example.model

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Editable contour representation in normalized 0..1 element fraction space.
 * Supports both single-contour native [VectorPathElement.nodes] and multi-contour
 * [VectorPathElement.compoundSvgPath] (such as Create Outlines letters with inner holes:
 * A, B, D, O, P, R, e, a, etc.) without changing saved file formats.
 */
data class EditableContour(
  val nodes: List<VectorAnchorNode>,
  val isClosed: Boolean,
)

object CompoundPathEditorHelper {

  private const val CACHE_MAX_ENTRIES = 128
  private val contourCache = object : LinkedHashMap<String, List<EditableContour>>(CACHE_MAX_ENTRIES, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<EditableContour>>?): Boolean =
      size > CACHE_MAX_ENTRIES
  }

  /** Returns editable contours in normalized 0..1 element fraction space. */
  fun getEditableContours(pathEl: VectorPathElement): List<EditableContour> {
    val compoundD = pathEl.compoundSvgPath
    if (compoundD.isNullOrBlank()) {
      return if (pathEl.nodes.isEmpty()) emptyList()
      else listOf(EditableContour(pathEl.nodes, pathEl.isClosed))
    }
    synchronized(contourCache) {
      contourCache[compoundD]?.let { return it }
    }
    val parsed = parseSvgToContours(compoundD)
    synchronized(contourCache) {
      contourCache[compoundD] = parsed
    }
    return parsed
  }

  /** Flattened list of all anchor nodes across all contours (for drawing, hit-testing, marquee). */
  fun getFlatNodes(pathEl: VectorPathElement): List<VectorAnchorNode> {
    val compoundD = pathEl.compoundSvgPath
    if (compoundD.isNullOrBlank()) return pathEl.nodes
    val contours = getEditableContours(pathEl)
    if (contours.isEmpty()) return emptyList()
    if (contours.size == 1) return contours[0].nodes
    val total = contours.sumOf { it.nodes.size }
    val out = ArrayList<VectorAnchorNode>(total)
    for (c in contours) out.addAll(c.nodes)
    return out
  }

  /** Maps a flattened global node index back to (contourIndex, localNodeIndex). */
  fun locateGlobalIndex(contours: List<EditableContour>, globalIndex: Int): Pair<Int, Int>? {
    if (globalIndex < 0) return null
    var offset = 0
    for (ci in contours.indices) {
      val sz = contours[ci].nodes.size
      if (globalIndex < offset + sz) {
        return ci to (globalIndex - offset)
      }
      offset += sz
    }
    return null
  }

  /** Maps a (contourIndex, localNodeIndex) pair to its flattened global index. */
  fun toGlobalIndex(contours: List<EditableContour>, contourIndex: Int, localIndex: Int): Int {
    var offset = 0
    for (ci in 0 until contourIndex.coerceIn(0, contours.size)) {
      offset += contours[ci].nodes.size
    }
    return offset + localIndex
  }

  /**
   * Parses a normalized (0..1000) SVG path string into exact cubic-Bezier [EditableContour]s
   * in 0..1 fraction space. Supports M/m, L/l, H/h, V/v, C/c, S/s, Q/q, T/t, Z/z.
   */
  fun parseSvgToContours(svgD: String): List<EditableContour> {
    val contours = mutableListOf<EditableContour>()
    val scanner = SvgScanner(svgD)
    var curNodes = mutableListOf<VectorAnchorNode>()
    var curX = 0f
    var curY = 0f
    var startX = 0f
    var startY = 0f
    var lastCtrlX = 0f
    var lastCtrlY = 0f
    var lastCmd = ' '

    fun flushContour(closed: Boolean) {
      if (curNodes.isEmpty()) return
      var isClosed = closed
      // Merge duplicate closing node back into first node while preserving its incoming handle
      if (curNodes.size >= 2) {
        val first = curNodes.first()
        val last = curNodes.last()
        val dist = hypot(last.xFraction - first.xFraction, last.yFraction - first.yFraction)
        if (dist <= 0.002f) {
          val hasLastIn = abs(last.handleInDx) > 0.0005f || abs(last.handleInDy) > 0.0005f
          if (hasLastIn) {
            curNodes[0] = first.copy(
              handleInDx = last.handleInDx,
              handleInDy = last.handleInDy,
              isSmooth = isSmoothHandles(last.handleInDx, last.handleInDy, first.handleOutDx, first.handleOutDy),
            )
          }
          curNodes.removeAt(curNodes.lastIndex)
          isClosed = true
        }
      }
      if (curNodes.size >= 2) {
        contours.add(EditableContour(curNodes.toList(), isClosed))
      }
      curNodes = mutableListOf()
    }

    fun pushCubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x: Float, y: Float) {
      val nx = x / 1000f
      val ny = y / 1000f
      if (curNodes.isNotEmpty()) {
        val prevIdx = curNodes.lastIndex
        val prev = curNodes[prevIdx]
        val outDx = x1 / 1000f - prev.xFraction
        val outDy = y1 / 1000f - prev.yFraction
        curNodes[prevIdx] = prev.copy(
          handleOutDx = outDx,
          handleOutDy = outDy,
          isSmooth = isSmoothHandles(prev.handleInDx, prev.handleInDy, outDx, outDy),
        )
      }
      val inDx = x2 / 1000f - nx
      val inDy = y2 / 1000f - ny
      curNodes.add(
        VectorAnchorNode(
          xFraction = nx,
          yFraction = ny,
          handleInDx = inDx,
          handleInDy = inDy,
          isSmooth = false,
        )
      )
      lastCtrlX = x2
      lastCtrlY = y2
      curX = x
      curY = y
    }

    fun pushLineTo(x: Float, y: Float) {
      val nx = x / 1000f
      val ny = y / 1000f
      if (curNodes.isNotEmpty()) {
        val prev = curNodes.last()
        if (hypot(nx - prev.xFraction, ny - prev.yFraction) < 0.0002f) {
          curX = x
          curY = y
          return
        }
      }
      curNodes.add(VectorAnchorNode(xFraction = nx, yFraction = ny, isSmooth = false))
      curX = x
      curY = y
    }

    while (scanner.hasMore()) {
      scanner.skipSeparators()
      if (!scanner.hasMore()) break
      val cmd: Char =
        if (scanner.peekIsLetter()) {
          scanner.nextChar()
        } else if (lastCmd != ' ' && scanner.peekIsNumberStart()) {
          when (lastCmd) {
            'M' -> 'L'
            'm' -> 'l'
            else -> lastCmd
          }
        } else {
          scanner.nextChar()
          continue
        }

      when (cmd) {
        'M', 'm' -> {
          flushContour(false)
          var first = true
          while (scanner.hasNextNumber()) {
            val x = scanner.nextFloat() + if (cmd == 'm') curX else 0f
            val y = scanner.nextFloat() + if (cmd == 'm') curY else 0f
            if (first) {
              curNodes.add(VectorAnchorNode(xFraction = x / 1000f, yFraction = y / 1000f, isSmooth = false))
              startX = x
              startY = y
              curX = x
              curY = y
              first = false
            } else {
              pushLineTo(x, y)
            }
          }
          lastCmd = cmd
        }
        'L', 'l' -> {
          while (scanner.hasNextNumber()) {
            val x = scanner.nextFloat() + if (cmd == 'l') curX else 0f
            val y = scanner.nextFloat() + if (cmd == 'l') curY else 0f
            pushLineTo(x, y)
          }
          lastCmd = cmd
        }
        'H', 'h' -> {
          while (scanner.hasNextNumber()) {
            val x = scanner.nextFloat() + if (cmd == 'h') curX else 0f
            pushLineTo(x, curY)
          }
          lastCmd = cmd
        }
        'V', 'v' -> {
          while (scanner.hasNextNumber()) {
            val y = scanner.nextFloat() + if (cmd == 'v') curY else 0f
            pushLineTo(curX, y)
          }
          lastCmd = cmd
        }
        'C', 'c' -> {
          while (scanner.hasNextNumber()) {
            val rel = cmd == 'c'
            val x1 = scanner.nextFloat() + if (rel) curX else 0f
            val y1 = scanner.nextFloat() + if (rel) curY else 0f
            val x2 = scanner.nextFloat() + if (rel) curX else 0f
            val y2 = scanner.nextFloat() + if (rel) curY else 0f
            val x = scanner.nextFloat() + if (rel) curX else 0f
            val y = scanner.nextFloat() + if (rel) curY else 0f
            pushCubicTo(x1, y1, x2, y2, x, y)
          }
          lastCmd = cmd
        }
        'S', 's' -> {
          while (scanner.hasNextNumber()) {
            val rel = cmd == 's'
            val x1 = if (lastCmd in "CcSs") 2f * curX - lastCtrlX else curX
            val y1 = if (lastCmd in "CcSs") 2f * curY - lastCtrlY else curY
            val x2 = scanner.nextFloat() + if (rel) curX else 0f
            val y2 = scanner.nextFloat() + if (rel) curY else 0f
            val x = scanner.nextFloat() + if (rel) curX else 0f
            val y = scanner.nextFloat() + if (rel) curY else 0f
            pushCubicTo(x1, y1, x2, y2, x, y)
            lastCmd = cmd
          }
        }
        'Q', 'q' -> {
          while (scanner.hasNextNumber()) {
            val rel = cmd == 'q'
            val qx = scanner.nextFloat() + if (rel) curX else 0f
            val qy = scanner.nextFloat() + if (rel) curY else 0f
            val x = scanner.nextFloat() + if (rel) curX else 0f
            val y = scanner.nextFloat() + if (rel) curY else 0f
            // Exact degree elevation from quadratic to cubic Bezier
            val c1x = curX + (2f / 3f) * (qx - curX)
            val c1y = curY + (2f / 3f) * (qy - curY)
            val c2x = x + (2f / 3f) * (qx - x)
            val c2y = y + (2f / 3f) * (qy - y)
            pushCubicTo(c1x, c1y, c2x, c2y, x, y)
            lastCtrlX = qx
            lastCtrlY = qy
            lastCmd = cmd
          }
        }
        'T', 't' -> {
          while (scanner.hasNextNumber()) {
            val rel = cmd == 't'
            val qx = if (lastCmd in "QqTt") 2f * curX - lastCtrlX else curX
            val qy = if (lastCmd in "QqTt") 2f * curY - lastCtrlY else curY
            val x = scanner.nextFloat() + if (rel) curX else 0f
            val y = scanner.nextFloat() + if (rel) curY else 0f
            val c1x = curX + (2f / 3f) * (qx - curX)
            val c1y = curY + (2f / 3f) * (qy - curY)
            val c2x = x + (2f / 3f) * (qx - x)
            val c2y = y + (2f / 3f) * (qy - y)
            pushCubicTo(c1x, c1y, c2x, c2y, x, y)
            lastCtrlX = qx
            lastCtrlY = qy
            lastCmd = cmd
          }
        }
        'Z', 'z' -> {
          flushContour(true)
          curX = startX
          curY = startY
          lastCmd = cmd
        }
        else -> {
          while (scanner.hasNextNumber()) scanner.nextFloat()
          lastCmd = cmd
        }
      }
    }
    flushContour(false)
    return contours
  }

  /** Serializes [EditableContour]s back to crisp normalized 0..1000 SVG path `d` syntax. */
  fun serializeContoursToSvg(contours: List<EditableContour>): String {
    val sb = StringBuilder(256)
    for (contour in contours) {
      val nodes = contour.nodes
      if (nodes.isEmpty()) continue
      val first = nodes.first()
      if (sb.isNotEmpty()) sb.append(' ')
      sb.append('M')
        .append(fmt(first.xFraction * 1000f)).append(' ')
        .append(fmt(first.yFraction * 1000f))
      val segCount = if (contour.isClosed && nodes.size >= 2) nodes.size else nodes.size - 1
      for (i in 0 until segCount) {
        val p0 = nodes[i]
        val p1 = nodes[(i + 1) % nodes.size]
        val x1 = p1.xFraction * 1000f
        val y1 = p1.yFraction * 1000f
        val hasHandles =
          abs(p0.handleOutDx) > 0.0002f || abs(p0.handleOutDy) > 0.0002f ||
            abs(p1.handleInDx) > 0.0002f || abs(p1.handleInDy) > 0.0002f
        if (hasHandles) {
          sb.append('C')
            .append(fmt((p0.xFraction + p0.handleOutDx) * 1000f)).append(' ')
            .append(fmt((p0.yFraction + p0.handleOutDy) * 1000f)).append(' ')
            .append(fmt((p1.xFraction + p1.handleInDx) * 1000f)).append(' ')
            .append(fmt((p1.yFraction + p1.handleInDy) * 1000f)).append(' ')
            .append(fmt(x1)).append(' ')
            .append(fmt(y1))
        } else if (i < nodes.size - 1) {
          sb.append('L').append(fmt(x1)).append(' ').append(fmt(y1))
        }
      }
      if (contour.isClosed && nodes.size >= 2) {
        sb.append('Z')
      }
    }
    return sb.toString()
  }

  /**
   * Writes updated [contours] back into [pathEl].
   * Single-contour elements are kept as native `VectorPathElement.nodes` (with `compoundSvgPath = null`).
   * Multi-contour elements (outlined letters with holes like A, D, O, B) stay in `compoundSvgPath`
   * so EVEN_ODD holes are never lost.
   */
  fun applyContoursToPath(
    pathEl: VectorPathElement,
    contours: List<EditableContour>,
    normalizeBounds: Boolean,
  ): VectorPathElement {
    if (contours.isEmpty()) return pathEl
    val baseW = pathEl.width.coerceAtLeast(1f)
    val baseH = pathEl.height.coerceAtLeast(1f)

    if (!normalizeBounds) {
      return if (contours.size == 1 && pathEl.compoundSvgPath.isNullOrBlank()) {
        pathEl.copy(nodes = contours[0].nodes, isClosed = contours[0].isClosed)
      } else if (contours.size == 1) {
        pathEl.copy(
          nodes = contours[0].nodes,
          isClosed = contours[0].isClosed,
          compoundSvgPath = null,
        )
      } else {
        pathEl.copy(
          nodes = emptyList(),
          isClosed = true,
          compoundSvgPath = serializeContoursToSvg(contours),
        )
      }
    }

    // Compute union tight bounds across ALL contours in element local coordinates
    var minX = Float.POSITIVE_INFINITY
    var minY = Float.POSITIVE_INFINITY
    var maxX = Float.NEGATIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY
    val absContours = contours.map { c ->
      val absNodes = c.nodes.map { n ->
        n.copy(
          xFraction = pathEl.x + n.xFraction * baseW,
          yFraction = pathEl.y + n.yFraction * baseH,
          handleInDx = n.handleInDx * baseW,
          handleInDy = n.handleInDy * baseH,
          handleOutDx = n.handleOutDx * baseW,
          handleOutDy = n.handleOutDy * baseH,
        )
      }
      val tb = TightShapeGeometry.computeTightAnchorBounds(absNodes, c.isClosed)
      minX = min(minX, tb[0])
      minY = min(minY, tb[1])
      maxX = max(maxX, tb[2])
      maxY = max(maxY, tb[3])
      EditableContour(absNodes, c.isClosed)
    }

    if (!minX.isFinite() || !minY.isFinite()) return pathEl
    val spanX = maxX - minX
    val spanY = maxY - minY
    val newW = spanX.coerceAtLeast(12f)
    val newH = spanY.coerceAtLeast(12f)
    val effMinX = if (spanX < 12f) (minX + maxX) / 2f - newW / 2f else minX
    val effMinY = if (spanY < 12f) (minY + maxY) / 2f - newH / 2f else minY

    val newLocalCx = effMinX + newW / 2f
    val newLocalCy = effMinY + newH / 2f
    val oldCx = pathEl.x + pathEl.width / 2f
    val oldCy = pathEl.y + pathEl.height / 2f
    val finalX: Float
    val finalY: Float
    if (abs(pathEl.rotationDeg) > 0.01f) {
      val dcx = newLocalCx - oldCx
      val dcy = newLocalCy - oldCy
      val rad = Math.toRadians(pathEl.rotationDeg.toDouble())
      val worldCx = oldCx + (dcx * cos(rad) - dcy * sin(rad)).toFloat()
      val worldCy = oldCy + (dcx * sin(rad) + dcy * cos(rad)).toFloat()
      finalX = worldCx - newW / 2f
      finalY = worldCy - newH / 2f
    } else {
      finalX = effMinX
      finalY = effMinY
    }

    val renormContours = absContours.map { c ->
      EditableContour(
        nodes = c.nodes.map { d ->
          d.copy(
            xFraction = (d.xFraction - effMinX) / newW,
            yFraction = (d.yFraction - effMinY) / newH,
            handleInDx = d.handleInDx / newW,
            handleInDy = d.handleInDy / newH,
            handleOutDx = d.handleOutDx / newW,
            handleOutDy = d.handleOutDy / newH,
          )
        },
        isClosed = c.isClosed,
      )
    }

    return if (renormContours.size == 1) {
      pathEl.copy(
        x = finalX,
        y = finalY,
        width = newW,
        height = newH,
        nodes = renormContours[0].nodes,
        isClosed = renormContours[0].isClosed,
        compoundSvgPath = null,
      )
    } else {
      pathEl.copy(
        x = finalX,
        y = finalY,
        width = newW,
        height = newH,
        nodes = emptyList(),
        isClosed = true,
        compoundSvgPath = serializeContoursToSvg(renormContours),
      )
    }
  }

  /**
   * Finds the closest segment (linear or cubic Bezier) across ALL contours and inserts a new
   * anchor point using exact De Casteljau subdivision so curves remain unchanged until dragged.
   */
  fun insertNodeOnClosestSegment(
    contours: List<EditableContour>,
    fx: Float,
    fy: Float,
    width: Float,
    height: Float,
  ): Pair<List<EditableContour>, Int>? {
    if (contours.isEmpty()) return null
    val w = width.coerceAtLeast(1f)
    val h = height.coerceAtLeast(1f)
    var bestContourIdx = -1
    var bestSegIdx = 0
    var bestT = 0.5f
    var bestDistSq = Float.POSITIVE_INFINITY
    val samples = 16

    for (ci in contours.indices) {
      val c = contours[ci]
      if (c.nodes.size < 2) continue
      val segCount = if (c.isClosed) c.nodes.size else c.nodes.lastIndex
      for (i in 0 until segCount) {
        val a = c.nodes[i]
        val b = c.nodes[(i + 1) % c.nodes.size]
        val hasCurve =
          abs(a.handleOutDx) > 0.0005f || abs(a.handleOutDy) > 0.0005f ||
            abs(b.handleInDx) > 0.0005f || abs(b.handleInDy) > 0.0005f
        if (hasCurve) {
          val x0 = a.xFraction
          val y0 = a.yFraction
          val x1 = x0 + a.handleOutDx
          val y1 = y0 + a.handleOutDy
          val x3 = b.xFraction
          val y3 = b.yFraction
          val x2 = x3 + b.handleInDx
          val y2 = y3 + b.handleInDy
          for (s in 1 until samples) {
            val t = s.toFloat() / samples.toFloat()
            val mt = 1f - t
            val px = mt * mt * mt * x0 + 3f * mt * mt * t * x1 + 3f * mt * t * t * x2 + t * t * t * x3
            val py = mt * mt * mt * y0 + 3f * mt * mt * t * y1 + 3f * mt * t * t * y2 + t * t * t * y3
            val ddx = (fx - px) * w
            val ddy = (fy - py) * h
            val dSq = ddx * ddx + ddy * ddy
            if (dSq < bestDistSq) {
              bestDistSq = dSq
              bestContourIdx = ci
              bestSegIdx = i
              bestT = t
            }
          }
        } else {
          val vx = (b.xFraction - a.xFraction) * w
          val vy = (b.yFraction - a.yFraction) * h
          val lenSq = vx * vx + vy * vy
          val t =
            if (lenSq > 1e-4f) {
              ((((fx - a.xFraction) * w) * vx + ((fy - a.yFraction) * h) * vy) / lenSq).coerceIn(0.05f, 0.95f)
            } else 0.5f
          val px = a.xFraction + (b.xFraction - a.xFraction) * t
          val py = a.yFraction + (b.yFraction - a.yFraction) * t
          val ddx = (fx - px) * w
          val ddy = (fy - py) * h
          val dSq = ddx * ddx + ddy * ddy
          if (dSq < bestDistSq) {
            bestDistSq = dSq
            bestContourIdx = ci
            bestSegIdx = i
            bestT = t
          }
        }
      }
    }

    if (bestContourIdx < 0) return null
    val targetContour = contours[bestContourIdx]
    val list = targetContour.nodes.toMutableList()
    val a = list[bestSegIdx]
    val b = list[(bestSegIdx + 1) % list.size]
    val hasCurve =
      abs(a.handleOutDx) > 0.0005f || abs(a.handleOutDy) > 0.0005f ||
        abs(b.handleInDx) > 0.0005f || abs(b.handleInDy) > 0.0005f
    val newNode =
      if (hasCurve) {
        val x0 = a.xFraction
        val y0 = a.yFraction
        val x1 = x0 + a.handleOutDx
        val y1 = y0 + a.handleOutDy
        val x3 = b.xFraction
        val y3 = b.yFraction
        val x2 = x3 + b.handleInDx
        val y2 = y3 + b.handleInDy
        val mt = 1f - bestT
        val p01x = x0 * mt + x1 * bestT
        val p01y = y0 * mt + y1 * bestT
        val p12x = x1 * mt + x2 * bestT
        val p12y = y1 * mt + y2 * bestT
        val p23x = x2 * mt + x3 * bestT
        val p23y = y2 * mt + y3 * bestT
        val p012x = p01x * mt + p12x * bestT
        val p012y = p01y * mt + p12y * bestT
        val p123x = p12x * mt + p23x * bestT
        val p123y = p12y * mt + p23y * bestT
        val qx = p012x * mt + p123x * bestT
        val qy = p012y * mt + p123y * bestT
        list[bestSegIdx] = a.copy(handleOutDx = p01x - x0, handleOutDy = p01y - y0)
        list[(bestSegIdx + 1) % list.size] = b.copy(handleInDx = p23x - x3, handleInDy = p23y - y3)
        VectorAnchorNode(
          xFraction = qx,
          yFraction = qy,
          handleInDx = p012x - qx,
          handleInDy = p012y - qy,
          handleOutDx = p123x - qx,
          handleOutDy = p123y - qy,
          isSmooth = true,
        )
      } else {
        VectorAnchorNode(
          xFraction = a.xFraction + (b.xFraction - a.xFraction) * bestT,
          yFraction = a.yFraction + (b.yFraction - a.yFraction) * bestT,
          isSmooth = false,
        )
      }
    val insertLocalIdx = bestSegIdx + 1
    list.add(insertLocalIdx, newNode)
    val updatedContours = contours.toMutableList()
    updatedContours[bestContourIdx] = targetContour.copy(nodes = list)
    val globalInsertIdx = toGlobalIndex(updatedContours, bestContourIdx, insertLocalIdx)
    return updatedContours to globalInsertIdx
  }

  /** Deletes all nodes in [globalIndices] while respecting minimum contour vertex counts. */
  fun deleteNodes(contours: List<EditableContour>, globalIndices: Set<Int>): List<EditableContour>? {
    if (contours.isEmpty() || globalIndices.isEmpty()) return null
    var offset = 0
    var deletedAny = false
    val result = contours.map { contour ->
      val minKeep = if (contour.isClosed) 3 else 2
      val nextNodes = contour.nodes.toMutableList()
      val localDeletes = mutableListOf<Int>()
      for (li in contour.nodes.indices) {
        if ((offset + li) in globalIndices) localDeletes.add(li)
      }
      offset += contour.nodes.size
      // Remove from highest index downward so indices stay valid
      localDeletes.sortDescending()
      for (li in localDeletes) {
        if (nextNodes.size > minKeep) {
          nextNodes.removeAt(li)
          deletedAny = true
        }
      }
      contour.copy(nodes = nextNodes)
    }
    return if (deletedAny) result else null
  }

  /** Toggles smooth/corner state on a flattened global anchor index. */
  fun toggleNodeSmooth(contours: List<EditableContour>, globalIndex: Int): Pair<List<EditableContour>, Boolean>? {
    val loc = locateGlobalIndex(contours, globalIndex) ?: return null
    val (ci, li) = loc
    val contour = contours[ci]
    val list = contour.nodes.toMutableList()
    val cur = list[li]
    val nextSmooth = !cur.isSmooth
    if (!nextSmooth) {
      list[li] = cur.copy(isSmooth = false, handleInDx = 0f, handleInDy = 0f, handleOutDx = 0f, handleOutDy = 0f)
    } else {
      val n = list.size
      val prev = list[(li - 1 + n) % n]
      val next = list[(li + 1) % n]
      val tx = next.xFraction - prev.xFraction
      val ty = next.yFraction - prev.yFraction
      val len = hypot(tx, ty)
      val dPrev = hypot(cur.xFraction - prev.xFraction, cur.yFraction - prev.yFraction)
      val dNext = hypot(next.xFraction - cur.xFraction, next.yFraction - cur.yFraction)
      val hLen = (min(dPrev, dNext) * 0.28f).coerceAtLeast(0.02f)
      if (len > 1e-4f) {
        val ux = tx / len
        val uy = ty / len
        list[li] = cur.copy(
          isSmooth = true,
          handleInDx = -ux * hLen,
          handleInDy = -uy * hLen,
          handleOutDx = ux * hLen,
          handleOutDy = uy * hLen,
        )
      } else {
        list[li] = cur.copy(isSmooth = true)
      }
    }
    val nextContours = contours.toMutableList()
    nextContours[ci] = contour.copy(nodes = list)
    return nextContours to nextSmooth
  }

  private fun isSmoothHandles(inDx: Float, inDy: Float, outDx: Float, outDy: Float): Boolean {
    val l1 = hypot(inDx, inDy)
    val l2 = hypot(outDx, outDy)
    if (l1 < 0.002f || l2 < 0.002f) return false
    val dot = (inDx * outDx + inDy * outDy) / (l1 * l2)
    return dot < -0.94f
  }

  private fun fmt(v: Float): String {
    val clean = if (abs(v) < 0.0005f) 0f else v
    return String.format(java.util.Locale.US, "%.3f", clean)
  }

  private class SvgScanner(private val src: String) {
    private var idx = 0
    private val len = src.length

    fun hasMore(): Boolean {
      skipSeparators()
      return idx < len
    }

    fun skipSeparators() {
      while (idx < len && (src[idx] <= ' ' || src[idx] == ',')) idx++
    }

    fun peekIsLetter(): Boolean {
      skipSeparators()
      return idx < len && src[idx].isLetter()
    }

    fun peekIsNumberStart(): Boolean {
      skipSeparators()
      if (idx >= len) return false
      val c = src[idx]
      return c.isDigit() || c == '-' || c == '+' || c == '.'
    }

    fun hasNextNumber(): Boolean = peekIsNumberStart()

    fun nextChar(): Char {
      skipSeparators()
      return src[idx++]
    }

    fun nextFloat(): Float {
      skipSeparators()
      val start = idx
      if (idx < len && (src[idx] == '-' || src[idx] == '+')) idx++
      while (idx < len && src[idx].isDigit()) idx++
      if (idx < len && src[idx] == '.') {
        idx++
        while (idx < len && src[idx].isDigit()) idx++
      }
      if (idx < len && (src[idx] == 'e' || src[idx] == 'E')) {
        idx++
        if (idx < len && (src[idx] == '-' || src[idx] == '+')) idx++
        while (idx < len && src[idx].isDigit()) idx++
      }
      return src.substring(start, idx).toFloatOrNull() ?: 0f
    }
  }
}
