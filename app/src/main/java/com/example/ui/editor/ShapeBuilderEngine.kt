package com.example.ui.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Region
import com.example.ai.SvgPathParser
import com.example.model.CanvasElement
import com.example.model.ShapeElement
import com.example.model.ShapeGeometry
import com.example.model.StrokeStyle
import com.example.model.TextMetricsHelper
import com.example.model.VectorAnchorNode
import com.example.model.VectorIconElement
import com.example.model.VectorPathElement
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class ShapeBuilderMode(val label: String) {
  ADD("Add"),
  REMOVE("Remove"),
}

data class ShapeBuilderRegion(
  val id: Int,
  val artboardPath: Path,
  val bounds: RectF,
  val sourceElementIds: Set<String>,
  val primarySourceId: String,
  val fillColorHex: String?,
  val strokeColorHex: String,
  val strokeWidthDp: Float,
  val strokeStyle: StrokeStyle,
  val gradientHexEnd: String?,
  val gradientStopsHex: List<String>,
  val gradientAngleDeg: Float,
  val isRadialGradient: Boolean,
  val opacity: Float,
  val isEmptyGap: Boolean = false,
  val faceMaskLabel: Int = 0,
)

class PlanarFaceMask(
  val width: Int,
  val height: Int,
  val labels: IntArray,
  val paddedLeft: Float,
  val paddedTop: Float,
  val scale: Float,
  val exactGrid: ExactGridData? = null,
) {
  fun labelAtArtboard(artX: Float, artY: Float): Int {
    if (width <= 0 || height <= 0 || labels.isEmpty()) return 0
    val bx = ((artX - paddedLeft) * scale).toInt()
    val by = ((artY - paddedTop) * scale).toInt()
    if (bx < 0 || by < 0 || bx >= width || by >= height) return 0
    val lbl = labels[by * width + bx]
    return if (lbl > 0) lbl else 0
  }
}

data class GridLineSeg(
  val el: ShapeElement,
  val isHorizontal: Boolean,
  val coord: Float,
  val start: Float,
  val end: Float,
  val origCx: Float,
  val origCy: Float,
)

class ExactGridData(
  val xs: FloatArray,
  val ys: FloatArray,
  val hLines: List<GridLineSeg>,
  val vLines: List<GridLineSeg>,
  val cellsByRegionId: Map<Int, Pair<Int, Int>>,
  val passthroughElements: List<CanvasElement>,
)

/**
 * Illustrator-style Shape Builder decomposition engine.
 *
 * Supports TWO complementary modes transparently:
 * 1. Exact [Path.Op] boolean Venn partitioning for small sets of closed filled shapes (<= 6).
 * 2. Planar Face Flood-Fill Rasterizer + Grid-Crack Vector Contour Tracer whenever ANY open
 *    line/curve (`LINE`, `DASHED_LINE`, `DOTTED_LINE`, `ARC_LINE`, `SPIRAL_LINE`, grids, or
 *    unclosed `VectorPathElement`), stroke-only empty pocket, or > 6 overlapping elements are
 *    selected — replicating Adobe Illustrator's ability to detect and merge/remove empty gaps
 *    enclosed between overlapping circles and open straight lines.
 */
object ShapeBuilderEngine {

  private const val MIN_REGION_DIM = 2.0f
  private const val MAX_EXACT_PATH_OP_SHAPES = 16
  private const val MAX_EXACT_PATH_OP_PIECES = 120
  private const val MIN_EXACT_AREA_PX = 8f
  private const val PLANAR_MAX_DIM = 520
  private const val PLANAR_LARGE_MAX_DIM = 440
  private const val MIN_FACE_PIXELS = 18

  private const val LABEL_WALL = -2
  private const val LABEL_EXTERIOR = -1
  private const val LABEL_UNVISITED = 0

  private fun isClosedVectorElement(el: CanvasElement): Boolean =
    when (el) {
      is ShapeElement -> !el.shapeKind.isStrokeOnlyLineTool
      is VectorPathElement -> el.isClosed
      is VectorIconElement -> true
      else -> false
    }

  private fun isPartitionedPiece(el: CanvasElement): Boolean =
    el is VectorPathElement && el.isClosed &&
      (el.name == "Shape Gap" || el.name == "Shape Part" || el.name == "Built Shape")

  fun decompose(elements: List<CanvasElement>): List<ShapeBuilderRegion> {
    val supported = elements.filter { !it.isLocked && VectorPathfinderEngine.supportsElement(it) }
    if (supported.isEmpty()) return emptyList()

    tryDecomposeExactGrid(supported)?.let { return it.first }

    val allClosed = supported.all { isClosedVectorElement(it) }
    val allPartitioned = allClosed && supported.all { isPartitionedPiece(it) }
    if (allClosed && (supported.size <= MAX_EXACT_PATH_OP_SHAPES || allPartitioned)) {
      val exact = decomposeExactPathOps(supported)
      if (exact.isNotEmpty()) return exact
    }

    val planar = decomposePlanarFaces(supported)
    if (planar.isNotEmpty()) return planar

    return decomposeExactPathOps(supported.takeLast(MAX_EXACT_PATH_OP_SHAPES))
  }

  /**
   * Builds a fast lookup mask alongside [ShapeBuilderRegion]s for O(1) hit-testing and
   * seam-free pixel-union tracing when merging planar faces in Add mode.
   */
  fun decomposeWithMask(elements: List<CanvasElement>): Pair<List<ShapeBuilderRegion>, PlanarFaceMask?> {
    val supported = elements.filter { !it.isLocked && VectorPathfinderEngine.supportsElement(it) }
    if (supported.isEmpty()) return emptyList<ShapeBuilderRegion>() to null

    // 1) Exact analytical path for orthogonal straight-line grids (zero raster seams/bevels)
    tryDecomposeExactGrid(supported)?.let { return it }

    // 2) Exact pure-vector Bezier Path.Op partitioning for ANY set of closed shapes/paths
    //    (INCLUDING stroke-only circles/ovals/polygons and repeated Shape Gap / Built Shape builds!)
    val allClosed = supported.all { isClosedVectorElement(it) }
    val allPartitioned = allClosed && supported.all { isPartitionedPiece(it) }
    if (allClosed && (supported.size <= MAX_EXACT_PATH_OP_SHAPES || allPartitioned)) {
      val exact = decomposeExactPathOps(supported)
      if (exact.isNotEmpty()) return exact to null
    }

    // 3) Planar face fallback for open lines/arcs/curves or huge non-partitioned selections
    val result = decomposePlanarFacesInternal(supported)
    if (result.first.isNotEmpty()) return result

    return decomposeExactPathOps(supported.takeLast(MAX_EXACT_PATH_OP_SHAPES)) to null
  }

  /**
   * Hit-tests a single artboard-space point against decomposed regions.
   * Uses exact analytical [RectF] lookup for orthogonal grids, O(1) [PlanarFaceMask] lookup for
   * raster planar faces, or exact [Region] tests for Path.Op partitions.
   */
  fun hitTestRegion(
    regions: List<ShapeBuilderRegion>,
    artX: Float,
    artY: Float,
    faceMask: PlanarFaceMask? = null,
  ): ShapeBuilderRegion? {
    if (faceMask?.exactGrid != null) {
      return regions.firstOrNull { it.bounds.contains(artX, artY) }
    }

    if (faceMask != null && faceMask.width > 0 && faceMask.height > 0) {
      val label = faceMask.labelAtArtboard(artX, artY)
      if (label > 0) {
        regions.firstOrNull { it.faceMaskLabel == label }?.let { return it }
      }
      // Small 1-pixel neighborhood tolerance for hairline taps on mobile touchscreens
      for (dy in -1..1) {
        for (dx in -1..1) {
          if (dx == 0 && dy == 0) continue
          val near = faceMask.labelAtArtboard(artX + dx / faceMask.scale, artY + dy / faceMask.scale)
          if (near > 0) {
            regions.firstOrNull { it.faceMaskLabel == near }?.let { return it }
          }
        }
      }
    }

    val ix = artX.roundToInt()
    val iy = artY.roundToInt()
    val candidates =
      regions
        .filter { r -> r.bounds.contains(artX, artY) }
        .sortedBy { it.bounds.width() * it.bounds.height() }

    for (region in candidates) {
      val clip =
        Region(
          region.bounds.left.toInt() - 2,
          region.bounds.top.toInt() - 2,
          region.bounds.right.toInt() + 2,
          region.bounds.bottom.toInt() + 2,
        )
      val reg = Region()
      if (reg.setPath(region.artboardPath, clip) && reg.contains(ix, iy)) {
        return region
      }
    }
    return null
  }

  /**
   * Applies an Illustrator-style Add (merge) or Remove (erase) gesture across [touchedIds].
   *
   * In Planar Face mode (when [faceMask] and [sourceElements] are supplied), this behaves
   * **non-destructively just like Adobe Illustrator**:
   * - Original grid lines and overlapping curves remain right where they are, with only the
   *   segments touching the merged/removed region cleanly sliced out (leaving an exact blank
   *   shaped gap when you drag the built shape out of the grid!).
   * - The newly built standalone shape is placed on top and **inherits the grid's stroke color
   *   and width** so you can turn the stroke off or adjust it anytime.
   */
  fun applyGesture(
    regions: List<ShapeBuilderRegion>,
    touchedIds: Set<Int>,
    mode: ShapeBuilderMode,
    applyToStroke: Boolean,
    activeColorHex: String?,
    faceMask: PlanarFaceMask? = null,
    sourceElements: List<CanvasElement> = emptyList(),
  ): Pair<List<CanvasElement>, List<String>> {
    if (touchedIds.isEmpty() || regions.isEmpty()) return emptyList<CanvasElement>() to emptyList()
    val touched = regions.filter { it.id in touchedIds }
    if (touched.isEmpty()) return emptyList<CanvasElement>() to emptyList()
    val untouched = regions.filter { it.id !in touchedIds }

    val resultElements = mutableListOf<CanvasElement>()
    val createdIds = mutableListOf<String>()

    val exactGrid = faceMask?.exactGrid
    if (exactGrid != null) {
      return applyExactGridGesture(
        grid = exactGrid,
        touched = touched,
        mode = mode,
        applyToStroke = applyToStroke,
        activeColorHex = activeColorHex,
        sourceElements = sourceElements,
      )
    }

    val useNonDestructiveSplit =
      faceMask != null &&
        faceMask.width > 0 &&
        faceMask.height > 0 &&
        sourceElements.isNotEmpty() &&
        touched.all { it.faceMaskLabel > 0 }

    if (useNonDestructiveSplit && faceMask != null) {
      val touchedLabels = touched.map { it.faceMaskLabel }.toHashSet()
      val mergedPath = traceLabelsToPath(faceMask, touchedLabels, closeGapsForMerge = touched.size >= 2)

      // 1) Preserve & slice every source construction line, curve, and closed shape outside touchedLabels
      sourceElements.forEach { el ->
        resultElements.addAll(sliceSourceElementOutsideMask(el, faceMask, touchedLabels, mergedPath))
      }

      // 2) In ADD mode, place the standalone merged shape ON TOP of the grid, carrying the grid's stroke!
      if (mode == ShapeBuilderMode.ADD) {
        val seed = touched.firstOrNull { !it.isEmptyGap && !isTransparentHex(it.fillColorHex) } ?: touched.first()
        val cleanActiveHex = activeColorHex?.takeIf { !isTransparentHex(it) }
        val seedFillHex = seed.fillColorHex?.takeIf { !isTransparentHex(it) }

        val gridStroke = resolveGridStrokeStyle(sourceElements, seed)
        val effectiveFill: String?
        val effectiveStrokeHex: String
        val effectiveStrokeWidth: Float
        if (applyToStroke) {
          effectiveFill = if (seed.isEmptyGap) null else seedFillHex
          effectiveStrokeHex = cleanActiveHex ?: gridStroke.first
          effectiveStrokeWidth = max(gridStroke.second, 2f)
        } else {
          effectiveFill = seedFillHex ?: cleanActiveHex ?: "#0F172A"
          effectiveStrokeHex = gridStroke.first
          effectiveStrokeWidth = gridStroke.second
        }

        pathToVectorElement(
          path = mergedPath,
          name = "Built Shape",
          fillHex = effectiveFill,
          strokeHex = effectiveStrokeHex,
          strokeWidthDp = effectiveStrokeWidth,
          strokeStyle = seed.strokeStyle,
          gradientHexEnd = if (!applyToStroke && seed.isEmptyGap) null else seed.gradientHexEnd,
          gradientStopsHex = if (!applyToStroke && seed.isEmptyGap) emptyList() else seed.gradientStopsHex,
          gradientAngleDeg = seed.gradientAngleDeg,
          isRadialGradient = seed.isRadialGradient,
          opacity = seed.opacity,
        )?.let {
          resultElements.add(it)
          createdIds.add(it.id)
        }
      }

      return resultElements to createdIds
    }

    // Fallback: exact Path.Op boolean partitioning (<= 6 closed filled shapes)
    untouched.forEach { reg ->
      val keepFill = if (reg.isEmptyGap) null else reg.fillColorHex
      val keepStrokeW =
        if (reg.isEmptyGap) max(reg.strokeWidthDp, 1.5f)
        else reg.strokeWidthDp
      val keepStrokeHex =
        if (reg.isEmptyGap && isTransparentHex(reg.strokeColorHex)) "#0F172A"
        else reg.strokeColorHex
      pathToVectorElement(
        path = reg.artboardPath,
        name = if (reg.isEmptyGap) "Shape Gap" else "Shape Part",
        fillHex = keepFill,
        strokeHex = keepStrokeHex,
        strokeWidthDp = keepStrokeW,
        strokeStyle = reg.strokeStyle,
        gradientHexEnd = if (reg.isEmptyGap) null else reg.gradientHexEnd,
        gradientStopsHex = if (reg.isEmptyGap) emptyList() else reg.gradientStopsHex,
        gradientAngleDeg = reg.gradientAngleDeg,
        isRadialGradient = reg.isRadialGradient,
        opacity = reg.opacity,
      )?.let { resultElements.add(it) }
    }

    if (mode == ShapeBuilderMode.ADD) {
      val mergedPath =
        Path(touched.first().artboardPath).apply {
          for (i in 1 until touched.size) {
            op(touched[i].artboardPath, Path.Op.UNION)
          }
        }

      val seed = touched.firstOrNull { !it.isEmptyGap && !isTransparentHex(it.fillColorHex) } ?: touched.first()
      val cleanActiveHex = activeColorHex?.takeIf { !isTransparentHex(it) }
      val seedFillHex = seed.fillColorHex?.takeIf { !isTransparentHex(it) }

      val effectiveFill: String?
      val effectiveStrokeHex: String
      val effectiveStrokeWidth: Float
      if (applyToStroke) {
        effectiveFill = if (seed.isEmptyGap) null else seedFillHex
        effectiveStrokeHex = cleanActiveHex ?: seed.strokeColorHex.takeIf { !isTransparentHex(it) } ?: "#0F172A"
        effectiveStrokeWidth = max(seed.strokeWidthDp, 4f)
      } else {
        effectiveFill = seedFillHex ?: cleanActiveHex ?: "#0F172A"
        effectiveStrokeHex = seed.strokeColorHex
        effectiveStrokeWidth = seed.strokeWidthDp
      }

      pathToVectorElement(
        path = mergedPath,
        name = "Built Shape",
        fillHex = effectiveFill,
        strokeHex = effectiveStrokeHex,
        strokeWidthDp = effectiveStrokeWidth,
        strokeStyle = seed.strokeStyle,
        gradientHexEnd = if (!applyToStroke && seed.isEmptyGap) null else seed.gradientHexEnd,
        gradientStopsHex = if (!applyToStroke && seed.isEmptyGap) emptyList() else seed.gradientStopsHex,
        gradientAngleDeg = seed.gradientAngleDeg,
        isRadialGradient = seed.isRadialGradient,
        opacity = seed.opacity,
      )?.let {
        resultElements.add(it)
        createdIds.add(it.id)
      }
    }

    return resultElements to createdIds
  }

  // ==================== Exact Analytical Orthogonal Grid Engine ====================

  private const val GRID_ANGLE_TOL_DEG = 1.5f
  private const val GRID_COORD_TOL = 2.5f
  private const val GRID_COVER_TOL = 2.0f
  private const val GRID_MIN_STUB = 2.0f

  private fun tryDecomposeExactGrid(
    supported: List<CanvasElement>,
  ): Pair<List<ShapeBuilderRegion>, PlanarFaceMask>? {
    val hLines = mutableListOf<GridLineSeg>()
    val vLines = mutableListOf<GridLineSeg>()
    val passthrough = mutableListOf<CanvasElement>()

    for (el in supported) {
      when {
        el is ShapeElement && el.shapeKind.isLine -> {
          if (el.strokeWidthDp <= 0.01f || el.width < 1f) {
            passthrough.add(el)
            continue
          }
          val normAngle = ((el.rotationDeg % 180f) + 180f) % 180f
          val cx = el.x + el.width * 0.5f
          val cy = el.y + el.height * 0.5f
          val hw = el.width * 0.5f
          when {
            normAngle <= GRID_ANGLE_TOL_DEG || normAngle >= 180f - GRID_ANGLE_TOL_DEG -> {
              hLines.add(
                GridLineSeg(
                  el = el,
                  isHorizontal = true,
                  coord = cy,
                  start = cx - hw,
                  end = cx + hw,
                  origCx = cx,
                  origCy = cy,
                ),
              )
            }
            abs(normAngle - 90f) <= GRID_ANGLE_TOL_DEG -> {
              vLines.add(
                GridLineSeg(
                  el = el,
                  isHorizontal = false,
                  coord = cx,
                  start = cy - hw,
                  end = cy + hw,
                  origCx = cx,
                  origCy = cy,
                ),
              )
            }
            else -> return null
          }
        }
        el is VectorPathElement && el.isClosed && !isTransparentHex(el.fillColorHex) && el.name == "Built Shape" -> {
          passthrough.add(el)
        }
        else -> return null
      }
    }

    if (hLines.size < 2 || vLines.size < 2) return null

    val xs = clusterCoords(vLines.map { it.coord }, GRID_COORD_TOL)
    val ys = clusterCoords(hLines.map { it.coord }, GRID_COORD_TOL)
    if (xs.size < 2 || ys.size < 2) return null

    // Build merged coverage intervals along each clustered horizontal row and vertical column
    val hCovByRow = Array(ys.size) { mutableListOf<Pair<Float, Float>>() }
    for (seg in hLines) {
      val r = nearestCoordIndex(ys, seg.coord)
      hCovByRow[r].add(seg.start to seg.end)
    }
    val mergedH = Array(ys.size) { r -> mergeIntervals(hCovByRow[r], GRID_COVER_TOL) }

    val vCovByCol = Array(xs.size) { mutableListOf<Pair<Float, Float>>() }
    for (seg in vLines) {
      val c = nearestCoordIndex(xs, seg.coord)
      vCovByCol[c].add(seg.start to seg.end)
    }
    val mergedV = Array(xs.size) { c -> mergeIntervals(vCovByCol[c], GRID_COVER_TOL) }

    // Precompute regions for any already-built shapes so cells hidden underneath them are skipped
    val existingRegs =
      passthrough.mapNotNull { el ->
        if (el is VectorPathElement && el.isClosed && !isTransparentHex(el.fillColorHex)) {
          val p = VectorPathfinderEngine.elementToArtboardPath(el) ?: return@mapNotNull null
          val b = RectF()
          p.computeBounds(b, true)
          if (b.isEmpty) return@mapNotNull null
          val clip = Region(b.left.toInt() - 2, b.top.toInt() - 2, b.right.toInt() + 2, b.bottom.toInt() + 2)
          val reg = Region()
          if (reg.setPath(p, clip)) b to reg else null
        } else {
          null
        }
      }

    val allSourceIds = supported.map { it.id }.toSet()
    val seedStyle =
      hLines.firstOrNull()?.el ?: vLines.firstOrNull()?.el ?: return null
    val strokeHex =
      if (seedStyle.shapeKind.isStrokeOnlyLineTool && !isTransparentHex(seedStyle.fillColorHex)) {
        seedStyle.fillColorHex
      } else {
        seedStyle.strokeColorHex.takeIf { !isTransparentHex(it) } ?: "#0F172A"
      }

    val regions = mutableListOf<ShapeBuilderRegion>()
    val cellsByRegionId = HashMap<Int, Pair<Int, Int>>()
    var nextId = 1

    for (r in 0 until ys.size - 1) {
      val y0 = ys[r]
      val y1 = ys[r + 1]
      if (y1 - y0 < MIN_REGION_DIM) continue
      val topCov = mergedH[r]
      val botCov = mergedH[r + 1]

      for (c in 0 until xs.size - 1) {
        val x0 = xs[c]
        val x1 = xs[c + 1]
        if (x1 - x0 < MIN_REGION_DIM) continue

        if (!isCoveredByIntervals(topCov, x0, x1, GRID_COVER_TOL)) continue
        if (!isCoveredByIntervals(botCov, x0, x1, GRID_COVER_TOL)) continue
        if (!isCoveredByIntervals(mergedV[c], y0, y1, GRID_COVER_TOL)) continue
        if (!isCoveredByIntervals(mergedV[c + 1], y0, y1, GRID_COVER_TOL)) continue

        if (existingRegs.isNotEmpty()) {
          val cx = ((x0 + x1) * 0.5f)
          val cy = ((y0 + y1) * 0.5f)
          val ix = cx.roundToInt()
          val iy = cy.roundToInt()
          if (existingRegs.any { (b, reg) -> b.contains(cx, cy) && reg.contains(ix, iy) }) {
            continue
          }
        }

        val id = nextId++
        val cellPath =
          Path().apply {
            fillType = Path.FillType.EVEN_ODD
            moveTo(x0, y0)
            lineTo(x1, y0)
            lineTo(x1, y1)
            lineTo(x0, y1)
            close()
          }
        regions.add(
          ShapeBuilderRegion(
            id = id,
            artboardPath = cellPath,
            bounds = RectF(x0, y0, x1, y1),
            sourceElementIds = allSourceIds,
            primarySourceId = seedStyle.id,
            fillColorHex = null,
            strokeColorHex = strokeHex,
            strokeWidthDp = seedStyle.strokeWidthDp,
            strokeStyle = seedStyle.strokeStyle,
            gradientHexEnd = null,
            gradientStopsHex = emptyList(),
            gradientAngleDeg = 0f,
            isRadialGradient = false,
            opacity = seedStyle.opacity,
            isEmptyGap = true,
            faceMaskLabel = id,
          ),
        )
        cellsByRegionId[id] = r to c
      }
    }

    if (regions.isEmpty()) return null

    val gridData =
      ExactGridData(
        xs = xs,
        ys = ys,
        hLines = hLines,
        vLines = vLines,
        cellsByRegionId = cellsByRegionId,
        passthroughElements = passthrough,
      )
    val mask =
      PlanarFaceMask(
        width = 0,
        height = 0,
        labels = IntArray(0),
        paddedLeft = xs.first(),
        paddedTop = ys.first(),
        scale = 1f,
        exactGrid = gridData,
      )
    return regions to mask
  }

  private fun applyExactGridGesture(
    grid: ExactGridData,
    touched: List<ShapeBuilderRegion>,
    mode: ShapeBuilderMode,
    applyToStroke: Boolean,
    activeColorHex: String?,
    sourceElements: List<CanvasElement>,
  ): Pair<List<CanvasElement>, List<String>> {
    val touchedCells = touched.mapNotNull { grid.cellsByRegionId[it.id] }.toHashSet()
    if (touchedCells.isEmpty()) return emptyList<CanvasElement>() to emptyList()

    val resultElements = mutableListOf<CanvasElement>()
    val createdIds = mutableListOf<String>()

    val xs = grid.xs
    val ys = grid.ys

    // Precompute exact cut intervals along each clustered horizontal row and vertical column
    val hCutsByRow = Array(ys.size) { mutableListOf<Pair<Float, Float>>() }
    val vCutsByCol = Array(xs.size) { mutableListOf<Pair<Float, Float>>() }
    for ((r, c) in touchedCells) {
      if (r < 0 || r >= ys.size - 1 || c < 0 || c >= xs.size - 1) continue
      val xSeg = xs[c] to xs[c + 1]
      val ySeg = ys[r] to ys[r + 1]
      hCutsByRow[r].add(xSeg)
      hCutsByRow[r + 1].add(xSeg)
      vCutsByCol[c].add(ySeg)
      vCutsByCol[c + 1].add(ySeg)
    }
    val mergedHCuts = Array(ys.size) { r -> mergeIntervals(hCutsByRow[r], 0.5f) }
    val mergedVCuts = Array(xs.size) { c -> mergeIntervals(vCutsByCol[c], 0.5f) }

    // 1) Subtract touched cell borders cleanly from original grid lines (zero corner dots/slivers)
    val lineLookup = HashMap<String, GridLineSeg>(grid.hLines.size + grid.vLines.size)
    for (s in grid.hLines) lineLookup[s.el.id] = s
    for (s in grid.vLines) lineLookup[s.el.id] = s

    val orderedElements = sourceElements.ifEmpty {
      buildList {
        grid.hLines.forEach { add(it.el) }
        grid.vLines.forEach { add(it.el) }
        addAll(grid.passthroughElements)
      }
    }

    for (el in orderedElements) {
      val seg = lineLookup[el.id]
      if (seg == null) {
        if (el in grid.passthroughElements) resultElements.add(el)
        continue
      }
      val cuts =
        if (seg.isHorizontal) {
          mergedHCuts[nearestCoordIndex(ys, seg.coord)]
        } else {
          mergedVCuts[nearestCoordIndex(xs, seg.coord)]
        }
      if (cuts.isEmpty()) {
        resultElements.add(seg.el)
        continue
      }
      val kept = subtractIntervals(seg.start, seg.end, cuts)
      if (kept.size == 1 && abs(kept[0].first - seg.start) < 0.01f && abs(kept[0].second - seg.end) < 0.01f) {
        resultElements.add(seg.el)
        continue
      }
      for ((s0, s1) in kept) {
        val len = s1 - s0
        if (len < GRID_MIN_STUB) continue
        val mid = (s0 + s1) * 0.5f
        val newX: Float
        val newY: Float
        if (seg.isHorizontal) {
          newX = mid - len * 0.5f
          newY = seg.origCy - seg.el.height * 0.5f
        } else {
          newX = seg.origCx - len * 0.5f
          newY = mid - seg.el.height * 0.5f
        }
        resultElements.add(
          seg.el.copy(
            id = java.util.UUID.randomUUID().toString(),
            x = newX,
            y = newY,
            width = len,
          ),
        )
      }
    }

    // 2) In ADD mode, trace exact 90° orthogonal cell union (CW outer + CCW inner holes)
    if (mode == ShapeBuilderMode.ADD) {
      val mergedPath = traceExactGridCellsToPath(xs, ys, touchedCells)
      val seed = touched.first()
      val cleanActiveHex = activeColorHex?.takeIf { !isTransparentHex(it) }
      val gridStroke = resolveGridStrokeStyle(orderedElements, seed)

      val effectiveFill: String?
      val effectiveStrokeHex: String
      val effectiveStrokeWidth: Float
      if (applyToStroke) {
        effectiveFill = null
        effectiveStrokeHex = cleanActiveHex ?: gridStroke.first
        effectiveStrokeWidth = max(gridStroke.second, 2f)
      } else {
        effectiveFill = cleanActiveHex ?: "#0F172A"
        effectiveStrokeHex = gridStroke.first
        effectiveStrokeWidth = gridStroke.second
      }

      pathToVectorElement(
        path = mergedPath,
        name = "Built Shape",
        fillHex = effectiveFill,
        strokeHex = effectiveStrokeHex,
        strokeWidthDp = effectiveStrokeWidth,
        strokeStyle = seed.strokeStyle,
        gradientHexEnd = null,
        gradientStopsHex = emptyList(),
        gradientAngleDeg = seed.gradientAngleDeg,
        isRadialGradient = seed.isRadialGradient,
        opacity = seed.opacity,
      )?.let {
        resultElements.add(it)
        createdIds.add(it.id)
      }
    }

    return resultElements to createdIds
  }

  /**
   * Traces an exact mathematical orthogonal polygon (with exact 90° outer & inner corners,
   * CW outer contours, CCW inner holes, zero seams, zero bevels, zero bumps) from grid cells.
   */
  private fun traceExactGridCellsToPath(
    xs: FloatArray,
    ys: FloatArray,
    cells: Set<Pair<Int, Int>>,
  ): Path {
    // Directed edges keep filled cells on the RIGHT in screen coordinates (Y down):
    // dir: 0=Right(+1,0), 1=Down(0,+1), 2=Left(-1,0), 3=Up(0,-1)
    val outEdges = HashMap<Long, Int>(cells.size * 4)
    fun vKey(c: Int, r: Int): Long = (r.toLong() shl 32) or (c.toLong() and 0xFFFFFFFFL)
    fun addEdge(c: Int, r: Int, dir: Int) {
      val k = vKey(c, r)
      outEdges[k] = (outEdges[k] ?: 0) or (1 shl dir)
    }

    for ((r, c) in cells) {
      if ((r - 1 to c) !in cells) addEdge(c, r, 0) // Top edge -> Right
      if ((r to c + 1) !in cells) addEdge(c + 1, r, 1) // Right edge -> Down
      if ((r + 1 to c) !in cells) addEdge(c + 1, r + 1, 2) // Bottom edge -> Left
      if ((r to c - 1) !in cells) addEdge(c, r + 1, 3) // Left edge -> Up
    }

    val dc = intArrayOf(1, 0, -1, 0)
    val dr = intArrayOf(0, 1, 0, -1)
    val path = Path().apply { fillType = Path.FillType.EVEN_ODD }

    while (outEdges.isNotEmpty()) {
      val firstEntry = outEdges.entries.iterator().next()
      val startKey = firstEntry.key
      val startMask = firstEntry.value
      var startDir = 0
      while (startDir < 4 && (startMask and (1 shl startDir)) == 0) startDir++
      if (startDir >= 4) {
        outEdges.remove(startKey)
        continue
      }

      val gridPts = ArrayList<Pair<Int, Int>>(16)
      var c = (startKey and 0xFFFFFFFFL).toInt()
      var r = (startKey ushr 32).toInt()
      var dir = startDir
      var safety = outEdges.size * 4 + 16

      while (safety-- > 0) {
        val k = vKey(c, r)
        val avail = outEdges[k] ?: break
        val rem = avail and (1 shl dir).inv()
        if (rem == 0) outEdges.remove(k) else outEdges[k] = rem

        gridPts.add(c to r)
        c += dc[dir]
        r += dr[dir]

        val nk = vKey(c, r)
        if (nk == startKey) break
        val nextAvail = outEdges[nk] ?: break

        val right = (dir + 1) and 3
        val straight = dir
        val left = (dir + 3) and 3
        val back = (dir + 2) and 3
        dir =
          when {
            (nextAvail and (1 shl right)) != 0 -> right
            (nextAvail and (1 shl straight)) != 0 -> straight
            (nextAvail and (1 shl left)) != 0 -> left
            else -> back
          }
      }

      if (gridPts.size < 4) continue
      // Drop collinear intermediate grid vertices so every straight run is ONE exact segment
      val simplified = ArrayList<Pair<Int, Int>>(gridPts.size)
      val n = gridPts.size
      for (i in 0 until n) {
        val prev = gridPts[(i - 1 + n) % n]
        val cur = gridPts[i]
        val next = gridPts[(i + 1) % n]
        val sameX = prev.first == cur.first && cur.first == next.first
        val sameY = prev.second == cur.second && cur.second == next.second
        if (!sameX && !sameY) simplified.add(cur)
      }
      if (simplified.size < 3) continue

      val p0 = simplified[0]
      path.moveTo(xs[p0.first], ys[p0.second])
      for (i in 1 until simplified.size) {
        val pt = simplified[i]
        path.lineTo(xs[pt.first], ys[pt.second])
      }
      path.close()
    }

    return path
  }

  private fun clusterCoords(raw: List<Float>, tol: Float): FloatArray {
    if (raw.isEmpty()) return FloatArray(0)
    val sorted = raw.sorted()
    val clusters = mutableListOf<Float>()
    var sum = sorted[0]
    var count = 1
    var anchor = sorted[0]
    for (i in 1 until sorted.size) {
      val v = sorted[i]
      if (v - anchor <= tol) {
        sum += v
        count++
      } else {
        clusters.add(sum / count)
        anchor = v
        sum = v
        count = 1
      }
    }
    clusters.add(sum / count)
    return clusters.toFloatArray()
  }

  private fun nearestCoordIndex(coords: FloatArray, value: Float): Int {
    var bestIdx = 0
    var bestDist = abs(coords[0] - value)
    for (i in 1 until coords.size) {
      val d = abs(coords[i] - value)
      if (d < bestDist) {
        bestDist = d
        bestIdx = i
      }
    }
    return bestIdx
  }

  private fun mergeIntervals(
    raw: List<Pair<Float, Float>>,
    touchTol: Float,
  ): List<Pair<Float, Float>> {
    if (raw.isEmpty()) return emptyList()
    val sorted = raw.map { min(it.first, it.second) to max(it.first, it.second) }.sortedBy { it.first }
    val out = ArrayList<Pair<Float, Float>>(sorted.size)
    var curStart = sorted[0].first
    var curEnd = sorted[0].second
    for (i in 1 until sorted.size) {
      val (s, e) = sorted[i]
      if (s <= curEnd + touchTol) {
        if (e > curEnd) curEnd = e
      } else {
        out.add(curStart to curEnd)
        curStart = s
        curEnd = e
      }
    }
    out.add(curStart to curEnd)
    return out
  }

  private fun isCoveredByIntervals(
    merged: List<Pair<Float, Float>>,
    start: Float,
    end: Float,
    tol: Float,
  ): Boolean {
    for ((s, e) in merged) {
      if (s <= start + tol && e >= end - tol) return true
    }
    return false
  }

  private fun subtractIntervals(
    start: Float,
    end: Float,
    cuts: List<Pair<Float, Float>>,
  ): List<Pair<Float, Float>> {
    val result = mutableListOf<Pair<Float, Float>>()
    var cursor = start
    for ((cs, ce) in cuts) {
      if (ce <= cursor) continue
      if (cs >= end) break
      if (cs > cursor) {
        result.add(cursor to min(cs, end))
      }
      cursor = max(cursor, ce)
      if (cursor >= end) break
    }
    if (cursor < end) {
      result.add(cursor to end)
    }
    return result
  }

  private fun resolveGridStrokeStyle(
    sourceElements: List<CanvasElement>,
    seed: ShapeBuilderRegion,
  ): Pair<String, Float> {
    // Prefer an actual line/stroke source element so the built shape matches the grid's stroke exactly
    val strokeSrc =
      sourceElements.firstOrNull { el ->
        when (el) {
          is ShapeElement -> el.shapeKind.isStrokeOnlyLineTool && el.strokeWidthDp > 0.01f
          is VectorPathElement -> el.strokeWidthDp > 0.01f
          else -> false
        }
      } ?: sourceElements.firstOrNull { el ->
        when (el) {
          is ShapeElement -> el.strokeWidthDp > 0.01f
          else -> false
        }
      }

    return when (strokeSrc) {
      is ShapeElement -> {
        val hex =
          if (strokeSrc.shapeKind.isStrokeOnlyLineTool && !isTransparentHex(strokeSrc.fillColorHex)) {
            strokeSrc.fillColorHex
          } else {
            strokeSrc.strokeColorHex.takeIf { !isTransparentHex(it) } ?: "#0F172A"
          }
        hex to strokeSrc.strokeWidthDp
      }
      is VectorPathElement -> {
        val hex = strokeSrc.strokeColorHex.takeIf { !isTransparentHex(it) } ?: "#0F172A"
        hex to strokeSrc.strokeWidthDp
      }
      else -> {
        val hex = seed.strokeColorHex.takeIf { !isTransparentHex(it) } ?: "#0F172A"
        hex to seed.strokeWidthDp
      }
    }
  }

  /**
   * Slices a source element along the boundary of [touchedLabels], preserving every portion
   * outside the merged/removed region untouched.
   */
  private fun sliceSourceElementOutsideMask(
    element: CanvasElement,
    mask: PlanarFaceMask,
    touchedLabels: Set<Int>,
    mergedPath: Path,
  ): List<CanvasElement> {
    // 1) Open straight lines: exact sub-segment splitting with perpendicular left/right probe
    if (element is ShapeElement && element.shapeKind.isLine) {
      return sliceStraightLineOutsideMask(element, mask, touchedLabels)
    }

    // 2) Stroke-only curved shapes / open vector paths: slice contours into surviving open arcs
    val isStrokeOnly =
      when (element) {
        is ShapeElement -> element.shapeKind.isStrokeOnlyLineTool || isTransparentHex(element.fillColorHex)
        is VectorPathElement -> !element.isClosed || isTransparentHex(element.fillColorHex)
        else -> false
      }
    if (isStrokeOnly) {
      return sliceStrokeContoursOutsideMask(element, mask, touchedLabels)
    }

    // 3) Closed filled shapes / paths / icons: intersect against a symmetric Voronoi KEEP mask
    //    so removed regions lose BOTH fill AND stroke completely (no outer-wall sliver loops!),
    //    while kept outer curves preserve exact original Bezier geometry.
    val elPath = VectorPathfinderEngine.elementToArtboardPath(element) ?: return listOf(element)
    val mergedBounds = RectF()
    mergedPath.computeBounds(mergedBounds, true)
    val boundPad = 4f / mask.scale
    mergedBounds.inset(-boundPad, -boundPad)
    val elBounds = RectF()
    elPath.computeBounds(elBounds, true)
    if (!RectF.intersects(elBounds, mergedBounds)) return listOf(element)

    val keepResult = buildVoronoiKeepPath(mask, touchedLabels, elBounds)
    val kept =
      when (keepResult) {
        VoronoiKeepResult.UNTOUCHED -> return listOf(element)
        VoronoiKeepResult.EMPTY -> return emptyList()
        is VoronoiKeepResult.KeepPath -> {
          val inter = Path(elPath)
          if (!inter.op(keepResult.path, Path.Op.INTERSECT)) return listOf(element)
          inter
        }
      }

    // Strip any accidental tiny orphan slivers while keeping legitimate holes inside outer contours
    val survivingIslands =
      splitDisconnectedIslands(kept).filter { hasSignificantPathArea(it, MIN_EXACT_AREA_PX) }
    if (survivingIslands.isEmpty()) return emptyList()

    val fillHex: String?
    val strokeHex: String
    val strokeW: Float
    val strokeStyle: StrokeStyle
    val gradEnd: String?
    val gradStops: List<String>
    val gradAngle: Float
    val isRadial: Boolean
    when (element) {
      is ShapeElement -> {
        fillHex = element.fillColorHex
        strokeHex = element.strokeColorHex
        strokeW = element.strokeWidthDp
        strokeStyle = element.strokeStyle
        gradEnd = element.gradientHexEnd
        gradStops = element.gradientStopsHex
        gradAngle = element.gradientAngleDeg
        isRadial = element.isRadialGradient
      }
      is VectorPathElement -> {
        fillHex = element.fillColorHex
        strokeHex = element.strokeColorHex
        strokeW = element.strokeWidthDp
        strokeStyle = element.strokeStyle
        gradEnd = element.gradientHexEnd
        gradStops = element.gradientStopsHex
        gradAngle = element.gradientAngleDeg
        isRadial = element.isRadialGradient
      }
      is VectorIconElement -> {
        fillHex = element.fillColorHex
        strokeHex = "#0F172A"
        strokeW = 0f
        strokeStyle = StrokeStyle.SOLID
        gradEnd = element.gradientHexEnd
        gradStops = element.gradientStopsHex
        gradAngle = element.gradientAngleDeg
        isRadial = element.isRadialGradient
      }
      else -> return listOf(element)
    }

    return survivingIslands.mapNotNull { islandPath ->
      pathToVectorElement(
        path = islandPath,
        name = element.name,
        fillHex = fillHex,
        strokeHex = strokeHex,
        strokeWidthDp = strokeW,
        strokeStyle = strokeStyle,
        gradientHexEnd = gradEnd,
        gradientStopsHex = gradStops,
        gradientAngleDeg = gradAngle,
        isRadialGradient = isRadial,
        opacity = element.opacity,
      )
    }
  }

  private sealed interface VoronoiKeepResult {
    data object UNTOUCHED : VoronoiKeepResult
    data object EMPTY : VoronoiKeepResult
    class KeepPath(val path: Path) : VoronoiKeepResult
  }

  /**
   * Builds a conservative KEEP region around [elBounds] by running a symmetric multi-source BFS
   * simultaneously from removed faces (`touchedLabels` -> CUT) and surviving faces (`!touchedLabels` -> KEEP)
   * into surrounding wall/exterior pixels.
   *
   * - Along exterior edges of kept faces, KEEP expands outward past the raster wall so
   *   `elPath INTERSECT keepPath` retains 100% exact original Bezier curves.
   * - Along exterior edges of removed faces, CUT expands outward past the raster wall so
   *   BOTH fill AND stroke of the removed region are completely eliminated (zero hollow slivers).
   * - Along interior dividing lines between removed and kept faces, CUT and KEEP collide symmetrically
   *   (ties go to CUT) so no stray stroke/whisker leaks across the cut boundary.
   */
  private fun buildVoronoiKeepPath(
    mask: PlanarFaceMask,
    touchedLabels: Set<Int>,
    elBounds: RectF,
  ): VoronoiKeepResult {
    val w = mask.width
    val h = mask.height
    val labels = mask.labels
    val expandPx = 8
    val padPx = expandPx + 4

    val x0 = (floor((elBounds.left - mask.paddedLeft) * mask.scale).toInt() - padPx).coerceIn(0, w - 1)
    val y0 = (floor((elBounds.top - mask.paddedTop) * mask.scale).toInt() - padPx).coerceIn(0, h - 1)
    val x1 = (ceil((elBounds.right - mask.paddedLeft) * mask.scale).toInt() + padPx).coerceIn(0, w - 1)
    val y1 = (ceil((elBounds.bottom - mask.paddedTop) * mask.scale).toInt() + padPx).coerceIn(0, h - 1)
    val lw = (x1 - x0 + 1).coerceAtLeast(1)
    val lh = (y1 - y0 + 1).coerceAtLeast(1)
    val size = lw * lh

    // state: 0 = unclaimed (wall/exterior), 1 = CUT (touchedLabels), 2 = KEEP (untouched faces)
    val state = ByteArray(size)
    val dist = IntArray(size) { Int.MAX_VALUE }
    val queue = IntArray(size)
    var qHead = 0
    var qTail = 0
    var hasCut = false
    var hasKeep = false

    // Enqueue CUT before KEEP so equidistant pixels right on a diagonal cut go to CUT.
    for (pass in 1..2) {
      val targetState = pass.toByte()
      for (ly in 0 until lh) {
        val srcRow = (y0 + ly) * w
        val dstRow = ly * lw
        for (lx in 0 until lw) {
          val lbl = labels[srcRow + (x0 + lx)]
          if (lbl <= 0) continue
          val isCut = lbl in touchedLabels
          if ((pass == 1 && isCut) || (pass == 2 && !isCut)) {
            val idx = dstRow + lx
            state[idx] = targetState
            dist[idx] = 0
            queue[qTail++] = idx
            if (isCut) hasCut = true else hasKeep = true
          }
        }
      }
    }

    if (!hasCut) return VoronoiKeepResult.UNTOUCHED
    if (!hasKeep) return VoronoiKeepResult.EMPTY

    while (qHead < qTail) {
      val cur = queue[qHead++]
      val nextDist = dist[cur] + 1
      if (nextDist > expandPx) continue
      val lx = cur % lw
      val ly = cur / lw
      val st = state[cur]
      if (lx > 0) {
        val nb = cur - 1
        if (state[nb].toInt() == 0) {
          state[nb] = st
          dist[nb] = nextDist
          queue[qTail++] = nb
        }
      }
      if (lx < lw - 1) {
        val nb = cur + 1
        if (state[nb].toInt() == 0) {
          state[nb] = st
          dist[nb] = nextDist
          queue[qTail++] = nb
        }
      }
      if (ly > 0) {
        val nb = cur - lw
        if (state[nb].toInt() == 0) {
          state[nb] = st
          dist[nb] = nextDist
          queue[qTail++] = nb
        }
      }
      if (ly < lh - 1) {
        val nb = cur + lw
        if (state[nb].toInt() == 0) {
          state[nb] = st
          dist[nb] = nextDist
          queue[qTail++] = nb
        }
      }
    }

    val keepMask = BooleanArray(size) { state[it].toInt() == 2 }
    val keepPath =
      traceLabelsToPath(
        mask = mask,
        targetLabels = emptySet(),
        scanMinX = x0,
        scanMinY = y0,
        scanMaxX = x1,
        scanMaxY = y1,
        closeGapsForMerge = false,
        overrideTargetMask = keepMask,
        overrideMaskOffsetX = x0,
        overrideMaskOffsetY = y0,
        overrideMaskWidth = lw,
      )
    val kb = RectF()
    keepPath.computeBounds(kb, true)
    if (kb.isEmpty) return VoronoiKeepResult.EMPTY
    return VoronoiKeepResult.KeepPath(keepPath)
  }

  private fun isPointTouchingMask(
    mask: PlanarFaceMask,
    touchedLabels: Set<Int>,
    artX: Float,
    artY: Float,
    nx: Float,
    ny: Float,
  ): Boolean {
    val probeArt = 3.0f / mask.scale
    val lLbl = mask.labelAtArtboard(artX + nx * probeArt, artY + ny * probeArt)
    if (lLbl > 0 && lLbl in touchedLabels) return true
    val rLbl = mask.labelAtArtboard(artX - nx * probeArt, artY - ny * probeArt)
    if (rLbl > 0 && rLbl in touchedLabels) return true
    val midProbe = 1.4f / mask.scale
    val lm = mask.labelAtArtboard(artX + nx * midProbe, artY + ny * midProbe)
    if (lm > 0 && lm in touchedLabels) return true
    val rm = mask.labelAtArtboard(artX - nx * midProbe, artY - ny * midProbe)
    if (rm > 0 && rm in touchedLabels) return true
    val cLbl = mask.labelAtArtboard(artX, artY)
    return cLbl > 0 && cLbl in touchedLabels
  }

  private fun sliceStraightLineOutsideMask(
    line: ShapeElement,
    mask: PlanarFaceMask,
    touchedLabels: Set<Int>,
  ): List<CanvasElement> {
    val cx = line.x + line.width / 2f
    val cy = line.y + line.height / 2f
    val hw = line.width / 2f
    val rad = Math.toRadians(line.rotationDeg.toDouble())
    val cosA = kotlin.math.cos(rad).toFloat()
    val sinA = kotlin.math.sin(rad).toFloat()
    val p0x = cx - hw * cosA
    val p0y = cy - hw * sinA
    val p1x = cx + hw * cosA
    val p1y = cy + hw * sinA
    val lenArt = max(line.width, 0.1f)
    val nx = -sinA
    val ny = cosA

    // Step every ~0.5 bitmap pixel for razor-clean T-junction cuts
    val numSamples = (lenArt * mask.scale * 2f).roundToInt().coerceIn(8, 2400)
    val runs = mutableListOf<Pair<Float, Float>>()
    var anyCut = false
    var runStart = -1f

    for (i in 0..numSamples) {
      val t = i.toFloat() / numSamples.toFloat()
      val sx = p0x + (p1x - p0x) * t
      val sy = p0y + (p1y - p0y) * t
      val cut = isPointTouchingMask(mask, touchedLabels, sx, sy, nx, ny)
      if (cut) {
        anyCut = true
        if (runStart >= 0f) {
          runs.add(runStart to t)
          runStart = -1f
        }
      } else if (runStart < 0f) {
        runStart = t
      }
    }
    if (runStart >= 0f) {
      runs.add(runStart to 1f)
    }

    if (!anyCut) return listOf(line)
    if (runs.isEmpty()) return emptyList()

    val out = ArrayList<CanvasElement>(runs.size)
    val minSegLen = max(1.5f, 1.5f / mask.scale)
    for ((t0, t1) in runs) {
      val segLen = (t1 - t0) * lenArt
      if (segLen < minSegLen) continue
      val midT = (t0 + t1) * 0.5f
      val mx = p0x + (p1x - p0x) * midT
      val my = p0y + (p1y - p0y) * midT
      out.add(
        line.copy(
          id = java.util.UUID.randomUUID().toString(),
          x = mx - segLen / 2f,
          y = my - line.height / 2f,
          width = segLen,
        ),
      )
    }
    return out
  }

  private fun sliceStrokeContoursOutsideMask(
    element: CanvasElement,
    mask: PlanarFaceMask,
    touchedLabels: Set<Int>,
  ): List<CanvasElement> {
    val bp = elementToBoundaryPath(element) ?: return listOf(element)
    val strokeHex: String
    val strokeW: Float
    val strokeStyle: StrokeStyle
    val closedSource: Boolean
    when (element) {
      is ShapeElement -> {
        strokeHex =
          if (element.shapeKind.isStrokeOnlyLineTool && !isTransparentHex(element.fillColorHex)) {
            element.fillColorHex
          } else {
            element.strokeColorHex.takeIf { !isTransparentHex(it) } ?: "#0F172A"
          }
        strokeW = element.strokeWidthDp
        strokeStyle = element.strokeStyle
        closedSource = !element.shapeKind.isStrokeOnlyLineTool
      }
      is VectorPathElement -> {
        strokeHex = element.strokeColorHex.takeIf { !isTransparentHex(it) } ?: "#0F172A"
        strokeW = element.strokeWidthDp
        strokeStyle = element.strokeStyle
        closedSource = element.isClosed
      }
      else -> return listOf(element)
    }

    val pm = PathMeasure(bp, false)
    var anyCut = false
    val survivingRuns = mutableListOf<List<PointF>>()
    val pos = FloatArray(2)
    val tan = FloatArray(2)
    val stepArt = (1.0f / mask.scale).coerceAtLeast(0.75f)

    do {
      val len = pm.length
      if (len < 1f) continue
      val steps = (len / stepArt).roundToInt().coerceIn(8, 1200)
      val contourRuns = mutableListOf<MutableList<PointF>>()
      var curRun: MutableList<PointF>? = null
      var contourCut = false

      for (i in 0..steps) {
        val d = len * (i.toFloat() / steps.toFloat())
        if (!pm.getPosTan(d, pos, tan)) continue
        val tLen = hypot(tan[0].toDouble(), tan[1].toDouble()).toFloat().coerceAtLeast(1e-4f)
        val nx = -tan[1] / tLen
        val ny = tan[0] / tLen
        val cut = isPointTouchingMask(mask, touchedLabels, pos[0], pos[1], nx, ny)
        if (cut) {
          contourCut = true
          anyCut = true
          curRun = null
        } else {
          if (curRun == null) {
            curRun = mutableListOf()
            contourRuns.add(curRun)
          }
          curRun.add(PointF(pos[0], pos[1]))
        }
      }

      // Wrap-merge surviving start/end runs of a closed circle/loop so it stays one smooth arc
      if (closedSource && contourCut && contourRuns.size >= 2) {
        val firstPt = contourRuns.first().first()
        val lastPt = contourRuns.last().last()
        val gap = hypot((firstPt.x - lastPt.x).toDouble(), (firstPt.y - lastPt.y).toDouble())
        if (gap <= stepArt * 3f) {
          val tail = contourRuns.removeAt(contourRuns.lastIndex)
          tail.addAll(contourRuns.removeAt(0))
          contourRuns.add(0, tail)
        }
      }

      survivingRuns.addAll(contourRuns.filter { it.size >= 2 })
    } while (pm.nextContour())

    if (!anyCut) return listOf(element)
    if (survivingRuns.isEmpty()) return emptyList()

    val out = ArrayList<CanvasElement>(survivingRuns.size)
    for (run in survivingRuns) {
      val simplified = rdpOpen(run, epsilon = max(0.55f / mask.scale, 0.25f))
      if (simplified.size < 2) continue
      val path =
        Path().apply {
          moveTo(simplified.first().x, simplified.first().y)
          for (i in 1 until simplified.size) lineTo(simplified[i].x, simplified[i].y)
        }
      val bounds = RectF()
      path.computeBounds(bounds, true)
      val bw = max(bounds.width(), 1f)
      val bh = max(bounds.height(), 1f)
      val svg =
        buildString {
          simplified.forEachIndexed { idx, pt ->
            val nx = ((pt.x - bounds.left) / bw) * 1000f
            val ny = ((pt.y - bounds.top) / bh) * 1000f
            append(
              if (idx == 0) "M%.2f %.2f".format(java.util.Locale.US, nx, ny)
              else "L%.2f %.2f".format(java.util.Locale.US, nx, ny),
            )
          }
        }
      out.add(
        VectorPathElement(
          name = element.name,
          x = bounds.left,
          y = bounds.top,
          width = bw,
          height = bh,
          rotationDeg = 0f,
          opacity = element.opacity,
          nodes =
            listOf(
              VectorAnchorNode(0f, 0f),
              VectorAnchorNode(1f, 0f),
              VectorAnchorNode(1f, 1f),
              VectorAnchorNode(0f, 1f),
            ),
          isClosed = false,
          fillColorHex = null,
          strokeColorHex = strokeHex,
          strokeWidthDp = strokeW,
          strokeStyle = strokeStyle,
          compoundSvgPath = svg,
        ),
      )
    }
    return out
  }

  // ---------------------------------------------------------------------------
  // 1) Planar Face Flood-Fill Rasterizer + Vector Contour Tracer
  // ---------------------------------------------------------------------------

  private fun decomposePlanarFaces(supported: List<CanvasElement>): List<ShapeBuilderRegion> =
    decomposePlanarFacesInternal(supported).first

  private fun decomposePlanarFacesInternal(
    supported: List<CanvasElement>,
  ): Pair<List<ShapeBuilderRegion>, PlanarFaceMask?> {
    val boundaryPaths = ArrayList<Pair<CanvasElement, Path>>(supported.size)
    val unionBounds =
      RectF(
        Float.POSITIVE_INFINITY,
        Float.POSITIVE_INFINITY,
        Float.NEGATIVE_INFINITY,
        Float.NEGATIVE_INFINITY,
      )

    for (el in supported) {
      val bp = elementToBoundaryPath(el) ?: continue
      val b = RectF()
      bp.computeBounds(b, true)
      if (b.isEmpty && b.width() < 0.5f && b.height() < 0.5f) continue
      boundaryPaths.add(el to bp)
      if (b.left < unionBounds.left) unionBounds.left = b.left
      if (b.top < unionBounds.top) unionBounds.top = b.top
      if (b.right > unionBounds.right) unionBounds.right = b.right
      if (b.bottom > unionBounds.bottom) unionBounds.bottom = b.bottom
    }

    if (boundaryPaths.isEmpty() || unionBounds.left.isInfinite()) {
      return emptyList<ShapeBuilderRegion>() to null
    }

    val rawW = max(unionBounds.width(), 1f)
    val rawH = max(unionBounds.height(), 1f)
    val maxDimRaw = max(rawW, rawH)
    val padArt = max(maxDimRaw * 0.04f, 10f)

    val paddedLeft = unionBounds.left - padArt
    val paddedTop = unionBounds.top - padArt
    val paddedW = rawW + padArt * 2f
    val paddedH = rawH + padArt * 2f

    val targetMax = if (supported.size > 12) PLANAR_LARGE_MAX_DIM else PLANAR_MAX_DIM
    val scale = targetMax.toFloat() / max(paddedW, paddedH)
    val bw = (paddedW * scale).roundToInt().coerceIn(24, targetMax)
    val bh = (paddedH * scale).roundToInt().coerceIn(24, targetMax)

    // Render crisp non-antialiased wall boundaries onto a white bitmap
    val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    canvas.drawColor(Color.WHITE)
    val wallPaint =
      Paint().apply {
        isAntiAlias = false
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.MITER
        color = Color.BLACK
      }
    val transformMat =
      Matrix().apply {
        setTranslate(-paddedLeft, -paddedTop)
        postScale(scale, scale)
      }
    val drawPath = Path()
    for ((_, bp) in boundaryPaths) {
      drawPath.set(bp)
      drawPath.transform(transformMat)
      canvas.drawPath(drawPath, wallPaint)
    }

    val totalPx = bw * bh
    val pixels = IntArray(totalPx)
    bmp.getPixels(pixels, 0, bw, 0, 0, bw, bh)
    bmp.recycle()

    val labels = IntArray(totalPx)
    for (i in 0 until totalPx) {
      // Any darkened pixel is treated as a boundary wall
      val r = (pixels[i] ushr 16) and 0xFF
      labels[i] = if (r < 128) LABEL_WALL else LABEL_UNVISITED
    }

    val queue = IntArray(totalPx)

    // Flood-fill exterior starting from all 4 border edges
    var qHead = 0
    var qTail = 0
    fun enqueueExterior(idx: Int) {
      if (labels[idx] == LABEL_UNVISITED) {
        labels[idx] = LABEL_EXTERIOR
        queue[qTail++] = idx
      }
    }
    for (x in 0 until bw) {
      enqueueExterior(x)
      enqueueExterior((bh - 1) * bw + x)
    }
    for (y in 1 until bh - 1) {
      enqueueExterior(y * bw)
      enqueueExterior(y * bw + (bw - 1))
    }
    while (qHead < qTail) {
      val cur = queue[qHead++]
      val cx = cur % bw
      val cy = cur / bw
      if (cx > 0) enqueueExterior(cur - 1)
      if (cx < bw - 1) enqueueExterior(cur + 1)
      if (cy > 0) enqueueExterior(cur - bw)
      if (cy < bh - 1) enqueueExterior(cur + bw)
    }

    // Flood-fill every enclosed interior pocket / face
    data class FaceInfo(
      val label: Int,
      var count: Int,
      var minX: Int,
      var minY: Int,
      var maxX: Int,
      var maxY: Int,
      var sumX: Long,
      var sumY: Long,
      val fallbackX: Int,
      val fallbackY: Int,
    )

    val faces = mutableListOf<FaceInfo>()
    val smallScratch = ArrayList<Int>(64)
    var nextLabel = 1

    for (i in 0 until totalPx) {
      if (labels[i] != LABEL_UNVISITED) continue
      val lbl = nextLabel++
      qHead = 0
      qTail = 0
      labels[i] = lbl
      queue[qTail++] = i
      val ix0 = i % bw
      val iy0 = i / bw
      var minX = ix0
      var maxX = ix0
      var minY = iy0
      var maxY = iy0
      var sumX = ix0.toLong()
      var sumY = iy0.toLong()
      smallScratch.clear()
      smallScratch.add(i)

      while (qHead < qTail) {
        val cur = queue[qHead++]
        val cx = cur % bw
        val cy = cur / bw
        if (cx < minX) minX = cx
        if (cx > maxX) maxX = cx
        if (cy < minY) minY = cy
        if (cy > maxY) maxY = cy
        sumX += cx
        sumY += cy

        if (cx > 0 && labels[cur - 1] == LABEL_UNVISITED) {
          labels[cur - 1] = lbl
          queue[qTail++] = cur - 1
          if (smallScratch.size < MIN_FACE_PIXELS) smallScratch.add(cur - 1)
        }
        if (cx < bw - 1 && labels[cur + 1] == LABEL_UNVISITED) {
          labels[cur + 1] = lbl
          queue[qTail++] = cur + 1
          if (smallScratch.size < MIN_FACE_PIXELS) smallScratch.add(cur + 1)
        }
        if (cy > 0 && labels[cur - bw] == LABEL_UNVISITED) {
          labels[cur - bw] = lbl
          queue[qTail++] = cur - bw
          if (smallScratch.size < MIN_FACE_PIXELS) smallScratch.add(cur - bw)
        }
        if (cy < bh - 1 && labels[cur + bw] == LABEL_UNVISITED) {
          labels[cur + bw] = lbl
          queue[qTail++] = cur + bw
          if (smallScratch.size < MIN_FACE_PIXELS) smallScratch.add(cur + bw)
        }
      }

      if (qTail < MIN_FACE_PIXELS) {
        for (k in 0 until qTail) {
          labels[queue[k]] = LABEL_WALL
        }
        nextLabel--
      } else {
        faces.add(
          FaceInfo(
            label = lbl,
            count = qTail,
            minX = minX,
            minY = minY,
            maxX = maxX,
            maxY = maxY,
            sumX = sumX,
            sumY = sumY,
            fallbackX = ix0,
            fallbackY = iy0,
          ),
        )
      }
    }

    if (faces.isEmpty()) return emptyList<ShapeBuilderRegion>() to null

    // Unbiased bridge-first Voronoi fill into wall pixels:
    // Absorbs straight interior dividing walls cleanly without protruding round knobs at T-junctions
    // or line crossings, while keeping open outer line tails untouched.
    val snapshot = IntArray(totalPx)
    for (pass in 0 until 12) {
      System.arraycopy(labels, 0, snapshot, 0, totalPx)
      var changed = false
      for (y in 1 until bh - 1) {
        val row = y * bw
        for (x in 1 until bw - 1) {
          val idx = row + x
          if (snapshot[idx] != LABEL_WALL) continue
          val up = snapshot[idx - bw]
          val down = snapshot[idx + bw]
          val left = snapshot[idx - 1]
          val right = snapshot[idx + 1]
          val touchesExt = up == LABEL_EXTERIOR || down == LABEL_EXTERIOR || left == LABEL_EXTERIOR || right == LABEL_EXTERIOR
          val pick: Int =
            when {
              // Strictly between two interior faces on same axis -> assign cleanly without corner knobs
              up > 0 && down > 0 && up == down -> up
              left > 0 && right > 0 && left == right -> left
              !touchesExt && pass >= 1 -> {
                // Majority vote among positive 4-neighbors so junctions never bias toward top/right
                val candidates = intArrayOf(up, down, left, right)
                var bestLbl = 0
                var bestCount = 0
                for (c in candidates) {
                  if (c <= 0) continue
                  var cnt = 0
                  for (o in candidates) if (o == c) cnt++
                  if (cnt > bestCount) {
                    bestCount = cnt
                    bestLbl = c
                  }
                }
                if (bestCount >= 2) bestLbl
                else if (up > 0 && down > 0) up
                else if (left > 0 && right > 0) left
                else 0
              }
              else -> 0
            }
          if (pick > 0) {
            labels[idx] = pick
            changed = true
          }
        }
      }
      if (!changed) break
    }

    val mask = PlanarFaceMask(bw, bh, labels, paddedLeft, paddedTop, scale)
    val allSourceIds = supported.map { it.id }.toSet()
    val strokeFallbackColor =
      supported
        .firstNotNullOfOrNull { el ->
          when (el) {
            is ShapeElement ->
              if (el.shapeKind.isStrokeOnlyLineTool && !isTransparentHex(el.fillColorHex)) el.fillColorHex
              else el.strokeColorHex.takeIf { !isTransparentHex(it) }
            is VectorPathElement -> el.strokeColorHex.takeIf { !isTransparentHex(it) }
            else -> null
          }
        } ?: "#0F172A"

    // Precompute filled element artboard regions for accurate per-face color sampling
    data class FilledSource(val element: CanvasElement, val region: Region, val bounds: RectF)

    val filledSources =
      supported.asReversed().mapNotNull { el ->
        val isFilled =
          when (el) {
            is ShapeElement -> !el.shapeKind.isStrokeOnlyLineTool && !isTransparentHex(el.fillColorHex)
            is VectorPathElement -> el.isClosed && !isTransparentHex(el.fillColorHex)
            is VectorIconElement -> !isTransparentHex(el.fillColorHex)
            else -> false
          }
        if (!isFilled) return@mapNotNull null
        val p = VectorPathfinderEngine.elementToArtboardPath(el) ?: return@mapNotNull null
        val b = RectF()
        p.computeBounds(b, true)
        if (b.isEmpty) return@mapNotNull null
        val reg = Region()
        val clip = Region(b.left.toInt() - 2, b.top.toInt() - 2, b.right.toInt() + 2, b.bottom.toInt() + 2)
        if (reg.setPath(p, clip)) FilledSource(el, reg, b) else null
      }

    val regions = mutableListOf<ShapeBuilderRegion>()
    var regionIdCounter = 1

    for (face in faces) {
      val path = traceLabelsToPath(mask, setOf(face.label), face.minX - 2, face.minY - 2, face.maxX + 2, face.maxY + 2)
      val bounds = RectF()
      path.computeBounds(bounds, true)
      if (bounds.isEmpty || bounds.width() < MIN_REGION_DIM || bounds.height() < MIN_REGION_DIM) continue

      // Pick a guaranteed interior pixel for color sampling
      val cx = (face.sumX / face.count).toInt().coerceIn(0, bw - 1)
      val cy = (face.sumY / face.count).toInt().coerceIn(0, bh - 1)
      val sampleBx: Int
      val sampleBy: Int
      if (labels[cy * bw + cx] == face.label) {
        sampleBx = cx
        sampleBy = cy
      } else {
        sampleBx = face.fallbackX
        sampleBy = face.fallbackY
      }
      val sampleArtX = paddedLeft + (sampleBx + 0.5f) / scale
      val sampleArtY = paddedTop + (sampleBy + 0.5f) / scale
      val six = sampleArtX.roundToInt()
      val siy = sampleArtY.roundToInt()

      val covering =
        filledSources.firstOrNull { fs ->
          fs.bounds.contains(sampleArtX, sampleArtY) && fs.region.contains(six, siy)
        }?.element

      if (covering != null) {
        val fillHex: String?
        val strokeHex: String
        val strokeW: Float
        val strokeStyle: StrokeStyle
        val gradEnd: String?
        val gradStops: List<String>
        val gradAngle: Float
        val isRadial: Boolean
        when (covering) {
          is ShapeElement -> {
            fillHex = covering.fillColorHex
            strokeHex = covering.strokeColorHex
            strokeW = covering.strokeWidthDp
            strokeStyle = covering.strokeStyle
            gradEnd = covering.gradientHexEnd
            gradStops = covering.gradientStopsHex
            gradAngle = covering.gradientAngleDeg
            isRadial = covering.isRadialGradient
          }
          is VectorPathElement -> {
            fillHex = covering.fillColorHex
            strokeHex = covering.strokeColorHex
            strokeW = covering.strokeWidthDp
            strokeStyle = covering.strokeStyle
            gradEnd = covering.gradientHexEnd
            gradStops = covering.gradientStopsHex
            gradAngle = covering.gradientAngleDeg
            isRadial = covering.isRadialGradient
          }
          is VectorIconElement -> {
            fillHex = covering.fillColorHex
            strokeHex = strokeFallbackColor
            strokeW = 0f
            strokeStyle = StrokeStyle.SOLID
            gradEnd = covering.gradientHexEnd
            gradStops = covering.gradientStopsHex
            gradAngle = covering.gradientAngleDeg
            isRadial = covering.isRadialGradient
          }
          else -> continue
        }

        regions.add(
          ShapeBuilderRegion(
            id = regionIdCounter++,
            artboardPath = path,
            bounds = bounds,
            sourceElementIds = allSourceIds,
            primarySourceId = covering.id,
            fillColorHex = fillHex,
            strokeColorHex = strokeHex,
            strokeWidthDp = strokeW,
            strokeStyle = strokeStyle,
            gradientHexEnd = gradEnd,
            gradientStopsHex = gradStops,
            gradientAngleDeg = gradAngle,
            isRadialGradient = isRadial,
            opacity = covering.opacity,
            isEmptyGap = false,
            faceMaskLabel = face.label,
          ),
        )
      } else {
        // Enclosed empty gap between circles / open lines — selectable & mergeable like Illustrator!
        regions.add(
          ShapeBuilderRegion(
            id = regionIdCounter++,
            artboardPath = path,
            bounds = bounds,
            sourceElementIds = allSourceIds,
            primarySourceId = supported.first().id,
            fillColorHex = null,
            strokeColorHex = strokeFallbackColor,
            strokeWidthDp = 0f,
            strokeStyle = StrokeStyle.SOLID,
            gradientHexEnd = null,
            gradientStopsHex = emptyList(),
            gradientAngleDeg = 0f,
            isRadialGradient = false,
            opacity = 1f,
            isEmptyGap = true,
            faceMaskLabel = face.label,
          ),
        )
      }
    }

    return regions to mask
  }

  /**
   * Builds exact boundary path for an element WITHOUT converting open lines into thick filled rects.
   */
  private fun elementToBoundaryPath(element: CanvasElement): Path? {
    val localPath =
      when (element) {
        is ShapeElement -> {
          if (element.shapeKind.isLine) {
            Path().apply {
              moveTo(0f, element.height / 2f)
              lineTo(element.width, element.height / 2f)
            }
          } else {
            ShapeGeometry.buildAndroidPath(
              kind = element.shapeKind,
              w = element.width,
              h = element.height,
              cornerRadiusDp = element.cornerRadiusDp,
              sides = element.sides,
              scale = 1f,
            )
          }
        }
        is VectorPathElement -> {
          val w = element.width
          val h = element.height
          if (!element.compoundSvgPath.isNullOrBlank()) {
            val parsed = SvgPathParser.parse(element.compoundSvgPath)
            val m = Matrix().apply { setScale(w / 1000f, h / 1000f) }
            Path(parsed).apply { transform(m) }
          } else if (element.nodes.size >= 2) {
            Path().apply {
              val first = element.nodes.first()
              moveTo(first.xFraction * w, first.yFraction * h)
              val segCount = if (element.isClosed) element.nodes.size else element.nodes.size - 1
              for (i in 0 until segCount) {
                val p0 = element.nodes[i]
                val p1 = element.nodes[(i + 1) % element.nodes.size]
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
              if (element.isClosed) close()
            }
          } else {
            null
          }
        }
        is VectorIconElement -> VectorPathfinderEngine.elementToLocalPath(element)
        else -> null
      } ?: return null

    val matrix =
      Matrix().apply {
        if (element.flipX || element.flipY) {
          postScale(
            if (element.flipX) -1f else 1f,
            if (element.flipY) -1f else 1f,
            element.width / 2f,
            element.height / 2f,
          )
        }
        if (element.rotationDeg != 0f) {
          postRotate(element.rotationDeg, element.width / 2f, element.height / 2f)
        }
        postTranslate(element.x, element.y)
      }
    return Path(localPath).apply { transform(matrix) }
  }

  /**
   * Grid-crack edge tracer with right-hand turn disambiguation, collinear collapsing,
   * Douglas-Peucker simplification, and corner-preserving quadratic curve smoothing.
   * Properly preserves both outer contours (CW) and inner holes (CCW) with EVEN_ODD fill.
   */
  private fun traceLabelsToPath(
    mask: PlanarFaceMask,
    targetLabels: Set<Int>,
    scanMinX: Int = 0,
    scanMinY: Int = 0,
    scanMaxX: Int = mask.width - 1,
    scanMaxY: Int = mask.height - 1,
    closeGapsForMerge: Boolean = false,
    overrideTargetMask: BooleanArray? = null,
    overrideMaskOffsetX: Int = 0,
    overrideMaskOffsetY: Int = 0,
    overrideMaskWidth: Int = 0,
  ): Path {
    val w = mask.width
    val h = mask.height
    val labels = mask.labels
    val pad = if (closeGapsForMerge) 3 else 0
    val x0 = (scanMinX - pad).coerceIn(0, w - 1)
    val y0 = (scanMinY - pad).coerceIn(0, h - 1)
    val x1 = (scanMaxX + pad).coerceIn(0, w - 1)
    val y1 = (scanMaxY + pad).coerceIn(0, h - 1)
    val lw = (x1 - x0 + 1).coerceAtLeast(1)
    val lh = (y1 - y0 + 1).coerceAtLeast(1)

    val localMask: BooleanArray? =
      if (closeGapsForMerge) {
        val src = BooleanArray(lw * lh)
        for (y in y0..y1) {
          val srcRow = y * w
          val dstRow = (y - y0) * lw
          for (x in x0..x1) {
            if (labels[srcRow + x] in targetLabels) {
              src[dstRow + (x - x0)] = true
            }
          }
        }
        // Strictly orthogonal scanline gap-sealing (up to 3px gap bounded on BOTH sides of
        // the same row or column). Seals 1–3px horizontal/vertical divider walls AND their
        // 4-way intersections completely solid while making 45° diagonal inner-corner bevels
        // mathematically impossible!
        val passH = BooleanArray(lw * lh)
        System.arraycopy(src, 0, passH, 0, lw * lh)
        val maxGap = 3
        for (ly in 0 until lh) {
          val row = ly * lw
          var lx = 1
          while (lx < lw - 1) {
            if (!src[row + lx] && src[row + lx - 1]) {
              var end = lx
              while (end < lw && !src[row + end] && (end - lx) < maxGap) end++
              if (end < lw && src[row + end]) {
                for (k in lx until end) passH[row + k] = true
              }
              lx = end + 1
            } else {
              lx++
            }
          }
        }
        val passV = BooleanArray(lw * lh)
        System.arraycopy(passH, 0, passV, 0, lw * lh)
        for (lx in 0 until lw) {
          var ly = 1
          while (ly < lh - 1) {
            if (!passH[ly * lw + lx] && passH[(ly - 1) * lw + lx]) {
              var end = ly
              while (end < lh && !passH[end * lw + lx] && (end - ly) < maxGap) end++
              if (end < lh && passH[end * lw + lx]) {
                for (k in ly until end) passV[k * lw + lx] = true
              }
              ly = end + 1
            } else {
              ly++
            }
          }
        }
        // Strip isolated 1px pimples sticking strictly outside a flat straight line
        val cleaned = BooleanArray(lw * lh)
        System.arraycopy(passV, 0, cleaned, 0, lw * lh)
        for (ly in 1 until lh - 1) {
          val row = ly * lw
          for (lx in 1 until lw - 1) {
            val idx = row + lx
            if (!passV[idx]) continue
            val count4 =
              (if (passV[idx - 1]) 1 else 0) +
                (if (passV[idx + 1]) 1 else 0) +
                (if (passV[idx - lw]) 1 else 0) +
                (if (passV[idx + lw]) 1 else 0)
            if (count4 <= 1) {
              cleaned[idx] = false
            }
          }
        }
        cleaned
      } else {
        null
      }

    fun inTarget(x: Int, y: Int): Boolean {
      if (x < x0 || y < y0 || x > x1 || y > y1) return false
      return when {
        overrideTargetMask != null && overrideMaskWidth > 0 -> {
          val lx = x - overrideMaskOffsetX
          val ly = y - overrideMaskOffsetY
          val idx = ly * overrideMaskWidth + lx
          lx >= 0 && ly >= 0 && lx < overrideMaskWidth && idx < overrideTargetMask.size && overrideTargetMask[idx]
        }
        localMask != null -> localMask[(y - y0) * lw + (x - x0)]
        else -> labels[y * w + x] in targetLabels
      }
    }

    // Store directed edges per vertex: key = (vy << 32) | vx, value = 4-bit mask of outgoing dirs
    // dir: 0=Right(+1,0), 1=Down(0,+1), 2=Left(-1,0), 3=Up(0,-1)
    val outEdges = HashMap<Long, Int>()
    fun vKey(vx: Int, vy: Int): Long = (vy.toLong() shl 32) or (vx.toLong() and 0xFFFFFFFFL)
    fun addEdge(vx: Int, vy: Int, dir: Int) {
      val k = vKey(vx, vy)
      val cur = outEdges[k] ?: 0
      outEdges[k] = cur or (1 shl dir)
    }

    for (y in y0..y1) {
      for (x in x0..x1) {
        if (!inTarget(x, y)) continue
        if (!inTarget(x, y - 1)) addEdge(x, y, 0) // Top edge -> Right
        if (!inTarget(x + 1, y)) addEdge(x + 1, y, 1) // Right edge -> Down
        if (!inTarget(x, y + 1)) addEdge(x + 1, y + 1, 2) // Bottom edge -> Left
        if (!inTarget(x - 1, y)) addEdge(x, y + 1, 3) // Left edge -> Up
      }
    }

    val dx = intArrayOf(1, 0, -1, 0)
    val dy = intArrayOf(0, 1, 0, -1)
    val resultPath = Path().apply { fillType = Path.FillType.EVEN_ODD }

    while (outEdges.isNotEmpty()) {
      val firstEntry = outEdges.entries.iterator().next()
      val startKey = firstEntry.key
      val startMask = firstEntry.value
      var startDir = 0
      while (startDir < 4 && (startMask and (1 shl startDir)) == 0) startDir++
      if (startDir >= 4) {
        outEdges.remove(startKey)
        continue
      }

      val rawPts = ArrayList<PointF>(64)
      var vx = (startKey and 0xFFFFFFFFL).toInt()
      var vy = (startKey ushr 32).toInt()
      var dir = startDir
      var safety = outEdges.size * 4 + 16

      while (safety-- > 0) {
        val k = vKey(vx, vy)
        val avail = outEdges[k] ?: break
        // Remove chosen edge
        val rem = avail and (1 shl dir).inv()
        if (rem == 0) outEdges.remove(k) else outEdges[k] = rem

        rawPts.add(PointF(vx.toFloat(), vy.toFloat()))
        vx += dx[dir]
        vy += dy[dir]

        val nk = vKey(vx, vy)
        if (nk == startKey) break
        val nextAvail = outEdges[nk] ?: break

        // Right-hand-turn priority guarantees clean non-crossing contours & holes
        val right = (dir + 1) and 3
        val straight = dir
        val left = (dir + 3) and 3
        val back = (dir + 2) and 3
        dir =
          when {
            (nextAvail and (1 shl right)) != 0 -> right
            (nextAvail and (1 shl straight)) != 0 -> straight
            (nextAvail and (1 shl left)) != 0 -> left
            else -> back
          }
      }

      if (rawPts.size < 4) continue
      // Drop tiny accidental pinhole loops (< 32 px²) so solid merged shapes stay spotless
      val signedArea2 = computeSignedArea2(rawPts)
      if (abs(signedArea2) < 64f) continue

      val collinear = removeCollinear(rawPts)
      if (collinear.size < 3) continue
      val despiked = stripProtrusionSpikes(collinear, maxDepth = 4.0f, maxWidth = 8.0f)
      val cleanRing = removeCollinear(despiked)
      if (cleanRing.size < 3) continue
      val simplified = simplifyClosedRing(cleanRing, epsilon = 0.85f)
      if (simplified.size < 3) continue

      appendSmoothContourToPath(
        dest = resultPath,
        pts = simplified,
        paddedLeft = mask.paddedLeft,
        paddedTop = mask.paddedTop,
        invScale = 1f / mask.scale,
      )
    }

    return resultPath
  }

  private fun computeSignedArea2(pts: List<PointF>): Float {
    var sum = 0f
    val n = pts.size
    for (i in 0 until n) {
      val a = pts[i]
      val b = pts[(i + 1) % n]
      sum += a.x * b.y - b.x * a.y
    }
    return sum
  }

  private fun stripProtrusionSpikes(
    pts: List<PointF>,
    maxDepth: Float,
    maxWidth: Float,
  ): List<PointF> {
    var list = pts.toMutableList()
    var changed = true
    var passes = 0
    while (changed && list.size >= 6 && passes < 4) {
      changed = false
      passes++
      val n = list.size
      val toDrop = BooleanArray(n)
      for (i in 0 until n) {
        if (toDrop[i]) continue
        val p0 = list[i]
        val p1 = list[(i + 1) % n]
        val p2 = list[(i + 2) % n]
        val p3 = list[(i + 3) % n]
        // Horizontal flat run with a narrow vertical bump p1->p2
        val sameY = abs(p0.y - p3.y) <= 1.2f
        val bumpH = abs(p1.y - p0.y)
        val bumpH2 = abs(p2.y - p0.y)
        val bumpW = abs(p2.x - p1.x)
        if (sameY && bumpH in 0.5f..maxDepth && bumpH2 in 0.5f..maxDepth && bumpW <= maxWidth && abs(p1.x - p0.x) <= 1.2f && abs(p3.x - p2.x) <= 1.2f) {
          toDrop[(i + 1) % n] = true
          toDrop[(i + 2) % n] = true
          changed = true
          continue
        }
        // Vertical flat run with a narrow horizontal bump p1->p2
        val sameX = abs(p0.x - p3.x) <= 1.2f
        val bumpV = abs(p1.x - p0.x)
        val bumpV2 = abs(p2.x - p0.x)
        val bumpLen = abs(p2.y - p1.y)
        if (sameX && bumpV in 0.5f..maxDepth && bumpV2 in 0.5f..maxDepth && bumpLen <= maxWidth && abs(p1.y - p0.y) <= 1.2f && abs(p3.y - p2.y) <= 1.2f) {
          toDrop[(i + 1) % n] = true
          toDrop[(i + 2) % n] = true
          changed = true
          continue
        }
      }
      if (changed) {
        val next = ArrayList<PointF>(n)
        for (i in 0 until n) if (!toDrop[i]) next.add(list[i])
        list = next
      }
    }
    return list
  }

  private fun removeCollinear(pts: List<PointF>): List<PointF> {
    val n = pts.size
    if (n <= 3) return pts
    val out = ArrayList<PointF>(n)
    for (i in 0 until n) {
      val prev = pts[(i - 1 + n) % n]
      val cur = pts[i]
      val next = pts[(i + 1) % n]
      val sameX = abs(prev.x - cur.x) < 0.01f && abs(cur.x - next.x) < 0.01f
      val sameY = abs(prev.y - cur.y) < 0.01f && abs(cur.y - next.y) < 0.01f
      if (!sameX && !sameY) out.add(cur)
    }
    return out
  }

  private fun simplifyClosedRing(pts: List<PointF>, epsilon: Float): List<PointF> {
    if (pts.size <= 4) return pts
    // Split ring at the two farthest vertices so DP is invariant to start position
    val first = pts.first()
    var farIdx = 0
    var maxD = -1.0
    for (i in 1 until pts.size) {
      val d = hypot((pts[i].x - first.x).toDouble(), (pts[i].y - first.y).toDouble())
      if (d > maxD) {
        maxD = d
        farIdx = i
      }
    }
    if (farIdx <= 0 || farIdx >= pts.lastIndex) return pts
    val half1 = rdpOpen(pts.subList(0, farIdx + 1), epsilon)
    val half2 = rdpOpen(pts.subList(farIdx, pts.size) + first, epsilon)
    val merged = ArrayList<PointF>(half1.size + half2.size)
    merged.addAll(half1.dropLast(1))
    merged.addAll(half2.dropLast(1))
    return merged
  }

  private fun rdpOpen(pts: List<PointF>, epsilon: Float): List<PointF> {
    if (pts.size < 3) return pts
    val a = pts.first()
    val b = pts.last()
    val dx = b.x - a.x
    val dy = b.y - a.y
    val lenSq = dx * dx + dy * dy
    var maxDist = 0f
    var splitIdx = 0
    for (i in 1 until pts.lastIndex) {
      val p = pts[i]
      val dist =
        if (lenSq < 1e-4f) {
          hypot((p.x - a.x).toDouble(), (p.y - a.y).toDouble()).toFloat()
        } else {
          val area2 = abs(dx * (a.y - p.y) - (a.x - p.x) * dy)
          (area2 / kotlin.math.sqrt(lenSq.toDouble())).toFloat()
        }
      if (dist > maxDist) {
        maxDist = dist
        splitIdx = i
      }
    }
    return if (maxDist > epsilon) {
      val left = rdpOpen(pts.subList(0, splitIdx + 1), epsilon)
      val right = rdpOpen(pts.subList(splitIdx, pts.size), epsilon)
      left.dropLast(1) + right
    } else {
      listOf(a, b)
    }
  }

  /**
   * Preserves sharp corners (turn angle > 36°) while smoothly rounding gentle curve segments
   * using quadratic Bezier midpoints so circles stay silky-smooth and straight corners stay crisp.
   */
  private fun appendSmoothContourToPath(
    dest: Path,
    pts: List<PointF>,
    paddedLeft: Float,
    paddedTop: Float,
    invScale: Float,
  ) {
    val n = pts.size
    if (n < 3) return

    fun ax(p: PointF) = paddedLeft + p.x * invScale
    fun ay(p: PointF) = paddedTop + p.y * invScale

    fun isSharpCorner(i: Int): Boolean {
      val prev = pts[(i - 1 + n) % n]
      val cur = pts[i]
      val next = pts[(i + 1) % n]
      val v1x = cur.x - prev.x
      val v1y = cur.y - prev.y
      val v2x = next.x - cur.x
      val v2y = next.y - cur.y
      val l1 = hypot(v1x.toDouble(), v1y.toDouble())
      val l2 = hypot(v2x.toDouble(), v2y.toDouble())
      if (l1 < 1e-3 || l2 < 1e-3) return true
      // Keep axis-aligned grid/rect edges and their 90° outer & inner corners razor-sharp!
      val seg1AxisAligned = l1 >= 4.0 && (abs(v1x) <= 1.2f || abs(v1y) <= 1.2f)
      val seg2AxisAligned = l2 >= 4.0 && (abs(v2x) <= 1.2f || abs(v2y) <= 1.2f)
      if (seg1AxisAligned || seg2AxisAligned) return true
      if (l1 > 18.0 || l2 > 18.0) {
        val dot = ((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1.0, 1.0)
        val angleDeg = Math.toDegrees(acos(dot))
        return angleDeg > 14.0
      }
      val dot = ((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1.0, 1.0)
      val angleDeg = Math.toDegrees(acos(dot))
      return angleDeg > 36.0
    }

    val sharp = BooleanArray(n) { isSharpCorner(it) }
    val p0 = pts[0]
    val pLast = pts[n - 1]
    if (sharp[0]) {
      dest.moveTo(ax(p0), ay(p0))
    } else {
      dest.moveTo((ax(pLast) + ax(p0)) * 0.5f, (ay(pLast) + ay(p0)) * 0.5f)
    }

    for (i in 0 until n) {
      val cur = pts[i]
      val next = pts[(i + 1) % n]
      if (sharp[i]) {
        if (i > 0) dest.lineTo(ax(cur), ay(cur))
        if (!sharp[(i + 1) % n]) {
          dest.lineTo((ax(cur) + ax(next)) * 0.5f, (ay(cur) + ay(next)) * 0.5f)
        }
      } else {
        dest.quadTo(ax(cur), ay(cur), (ax(cur) + ax(next)) * 0.5f, (ay(cur) + ay(next)) * 0.5f)
      }
    }
    dest.close()
  }

  // ---------------------------------------------------------------------------
  // 2) Exact Path.Op Venn Partitioning (for <= 6 closed filled shapes)
  // ---------------------------------------------------------------------------

  private fun decomposeExactPathOps(working: List<CanvasElement>): List<ShapeBuilderRegion> {
    data class RawPiece(
      val path: Path,
      val sourceIds: Set<String>,
      val primarySource: CanvasElement,
    )

    var pieces = mutableListOf<RawPiece>()
    var unionSoFar: Path? = null

    for (el in working) {
      val elPath = VectorPathfinderEngine.elementToArtboardPath(el) ?: continue
      val elBounds = RectF()
      elPath.computeBounds(elBounds, true)
      if (elBounds.isEmpty || elBounds.width() < MIN_REGION_DIM || elBounds.height() < MIN_REGION_DIM) {
        continue
      }

      if (pieces.isEmpty()) {
        pieces.add(RawPiece(Path(elPath), setOf(el.id), el))
        unionSoFar = Path(elPath)
        continue
      }

      val nextPieces = mutableListOf<RawPiece>()
      for (existing in pieces) {
        val eb = RectF()
        existing.path.computeBounds(eb, true)
        if (!RectF.intersects(eb, elBounds)) {
          nextPieces.add(existing)
          continue
        }

        val overlap = Path(existing.path)
        val okOverlap = overlap.op(elPath, Path.Op.INTERSECT)
        val hasOverlap = okOverlap && hasSignificantPathArea(overlap, MIN_EXACT_AREA_PX)

        if (!hasOverlap) {
          nextPieces.add(existing)
          continue
        }

        val outside = Path(existing.path)
        val okOutside = outside.op(elPath, Path.Op.DIFFERENCE)
        if (okOutside && hasSignificantPathArea(outside, MIN_EXACT_AREA_PX)) {
          nextPieces.add(RawPiece(outside, existing.sourceIds, existing.primarySource))
        }

        nextPieces.add(RawPiece(overlap, existing.sourceIds + el.id, el))
        if (nextPieces.size > MAX_EXACT_PATH_OP_PIECES) return emptyList()
      }

      val prevUnion = unionSoFar
      val uniqueNew = Path(elPath)
      val okUnique = if (prevUnion != null) uniqueNew.op(prevUnion, Path.Op.DIFFERENCE) else true
      if (okUnique && hasSignificantPathArea(uniqueNew, MIN_EXACT_AREA_PX)) {
        nextPieces.add(RawPiece(uniqueNew, setOf(el.id), el))
      }
      if (nextPieces.size > MAX_EXACT_PATH_OP_PIECES) return emptyList()

      if (prevUnion != null) {
        val nextUnion = Path(prevUnion)
        nextUnion.op(elPath, Path.Op.UNION)
        unionSoFar = nextUnion
      } else {
        unionSoFar = Path(elPath)
      }

      pieces = nextPieces
    }

    val finalRegions = mutableListOf<ShapeBuilderRegion>()
    var nextId = 1
    for (piece in pieces) {
      val components = splitDisconnectedIslands(piece.path)
      val src = piece.primarySource
      val fillHex: String?
      val strokeHex: String
      val strokeW: Float
      val strokeStyle: StrokeStyle
      val gradEnd: String?
      val gradStops: List<String>
      val gradAngle: Float
      val isRadial: Boolean
      when (src) {
        is ShapeElement -> {
          fillHex = src.fillColorHex
          strokeHex = src.strokeColorHex
          strokeW = src.strokeWidthDp
          strokeStyle = src.strokeStyle
          gradEnd = src.gradientHexEnd
          gradStops = src.gradientStopsHex
          gradAngle = src.gradientAngleDeg
          isRadial = src.isRadialGradient
        }
        is VectorPathElement -> {
          fillHex = src.fillColorHex
          strokeHex = src.strokeColorHex
          strokeW = src.strokeWidthDp
          strokeStyle = src.strokeStyle
          gradEnd = src.gradientHexEnd
          gradStops = src.gradientStopsHex
          gradAngle = src.gradientAngleDeg
          isRadial = src.isRadialGradient
        }
        is VectorIconElement -> {
          fillHex = src.fillColorHex
          strokeHex = "#0F172A"
          strokeW = 0f
          strokeStyle = StrokeStyle.SOLID
          gradEnd = src.gradientHexEnd
          gradStops = src.gradientStopsHex
          gradAngle = src.gradientAngleDeg
          isRadial = src.isRadialGradient
        }
        else -> continue
      }

      for (compPath in components) {
        val b = RectF()
        compPath.computeBounds(b, true)
        if (!b.isEmpty && b.width() >= MIN_REGION_DIM && b.height() >= MIN_REGION_DIM) {
          finalRegions.add(
            ShapeBuilderRegion(
              id = nextId++,
              artboardPath = compPath,
              bounds = b,
              sourceElementIds = piece.sourceIds,
              primarySourceId = src.id,
              fillColorHex = fillHex,
              strokeColorHex = strokeHex,
              strokeWidthDp = strokeW,
              strokeStyle = strokeStyle,
              gradientHexEnd = gradEnd,
              gradientStopsHex = gradStops,
              gradientAngleDeg = gradAngle,
              isRadialGradient = isRadial,
              opacity = src.opacity,
              isEmptyGap = isTransparentHex(fillHex),
              faceMaskLabel = 0,
            ),
          )
        }
      }
    }
    return finalRegions
  }

  private fun hasSignificantPathArea(path: Path, minArea: Float): Boolean {
    val b = RectF()
    path.computeBounds(b, true)
    if (b.isEmpty || b.width() < MIN_REGION_DIM || b.height() < MIN_REGION_DIM) return false
    if (b.width() * b.height() < minArea) return false
    val clip = Region(b.left.toInt() - 1, b.top.toInt() - 1, b.right.toInt() + 2, b.bottom.toInt() + 2)
    val reg = Region()
    if (!reg.setPath(path, clip) || reg.isEmpty) return false
    var area = 0
    val iter = android.graphics.RegionIterator(reg)
    val r = android.graphics.Rect()
    while (iter.next(r)) {
      area += r.width() * r.height()
      if (area >= minArea) return true
    }
    return false
  }

  private fun isTransparentHex(hex: String?): Boolean =
    hex.isNullOrBlank() || hex.equals("#00000000", ignoreCase = true) || hex.equals("transparent", ignoreCase = true)

  private fun pathToVectorElement(
    path: Path,
    name: String,
    fillHex: String?,
    strokeHex: String,
    strokeWidthDp: Float,
    strokeStyle: StrokeStyle,
    gradientHexEnd: String?,
    gradientStopsHex: List<String>,
    gradientAngleDeg: Float,
    isRadialGradient: Boolean,
    opacity: Float,
  ): VectorPathElement? {
    val bounds = RectF()
    path.computeBounds(bounds, true)
    if (bounds.isEmpty || bounds.width() < MIN_REGION_DIM || bounds.height() < MIN_REGION_DIM) return null
    val bw = bounds.width().coerceAtLeast(1f)
    val bh = bounds.height().coerceAtLeast(1f)
    val svg = TextMetricsHelper.androidPathToNormalizedSvg(path, bounds)
    if (svg.isNullOrBlank()) return null

    val nodes =
      listOf(
        VectorAnchorNode(0f, 0f),
        VectorAnchorNode(1f, 0f),
        VectorAnchorNode(1f, 1f),
        VectorAnchorNode(0f, 1f),
      )

    return VectorPathElement(
      name = name,
      x = bounds.left,
      y = bounds.top,
      width = bw,
      height = bh,
      rotationDeg = 0f,
      opacity = opacity,
      nodes = nodes,
      isClosed = true,
      fillColorHex = fillHex,
      gradientHexEnd = gradientHexEnd,
      gradientStopsHex = gradientStopsHex,
      gradientAngleDeg = gradientAngleDeg,
      isRadialGradient = isRadialGradient,
      strokeColorHex = strokeHex,
      strokeWidthDp = strokeWidthDp,
      strokeStyle = strokeStyle,
      compoundSvgPath = svg,
    )
  }

  /**
   * Separates disconnected outer contours into individual [Path] objects while keeping inner
   * holes grouped with their enclosing outer contour.
   */
  private fun splitDisconnectedIslands(source: Path): List<Path> {
    data class ContourInfo(val path: Path, val bounds: RectF, val area: Float)

    val contours = mutableListOf<ContourInfo>()
    val pm = PathMeasure(source, true)
    do {
      if (pm.length > 4f) {
        val seg = Path()
        if (pm.getSegment(0f, pm.length, seg, true)) {
          seg.close()
          val b = RectF()
          seg.computeBounds(b, true)
          if (!b.isEmpty && b.width() >= MIN_REGION_DIM && b.height() >= MIN_REGION_DIM) {
            contours.add(ContourInfo(seg, b, b.width() * b.height()))
          }
        }
      }
    } while (pm.nextContour())

    if (contours.size <= 1) return listOf(Path(source))

    val sorted = contours.sortedByDescending { it.area }
    val groups = mutableListOf<Pair<RectF, Path>>()

    for (c in sorted) {
      val parentIdx =
        groups.indexOfFirst { (gb, _) ->
          gb.left <= c.bounds.left + 1f &&
            gb.top <= c.bounds.top + 1f &&
            gb.right >= c.bounds.right - 1f &&
            gb.bottom >= c.bounds.bottom - 1f
        }
      if (parentIdx >= 0) {
        val (pb, pPath) = groups[parentIdx]
        val updated = Path(pPath)
        updated.fillType = Path.FillType.EVEN_ODD
        updated.addPath(c.path)
        groups[parentIdx] = pb to updated
      } else {
        val single = Path(c.path)
        single.fillType = Path.FillType.EVEN_ODD
        groups.add(RectF(c.bounds) to single)
      }
    }

    return groups
      .mapNotNull { (_, p) ->
        val check = RectF()
        p.computeBounds(check, true)
        if (!check.isEmpty && max(check.width(), check.height()) >= MIN_REGION_DIM) {
          val absCheck = abs(min(check.width(), check.height()))
          if (absCheck >= 1f) p else null
        } else null
      }
      .ifEmpty { listOf(Path(source)) }
  }
}
