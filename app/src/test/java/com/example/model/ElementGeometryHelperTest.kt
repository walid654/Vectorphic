package com.example.model

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ElementGeometryHelperTest {

  private fun makeLine(
    id: String,
    x: Float,
    y: Float,
    width: Float,
    height: Float = 36f,
    rotationDeg: Float = 0f,
    strokeWidthDp: Float = 3f,
  ) = ShapeElement(
    id = id,
    name = "Line $id",
    x = x,
    y = y,
    width = width,
    height = height,
    rotationDeg = rotationDeg,
    shapeKind = ShapeKind.LINE,
    strokeWidthDp = strokeWidthDp,
    fillColorHex = "#0F172A",
    strokeColorHex = "#0F172A",
  )

  @Test
  fun verticalRotatedLineVisualBoundsMatchTightEndpointsNotPaddingBox() {
    // Horizontal line 400x36 rotated 90° around center (300, 300)
    // Visual line runs vertically from y=100 to y=500, x=297 to x=303 (strokeWidthDp=3)
    val line = makeLine(id = "l1", x = 100f, y = 282f, width = 400f, height = 36f, rotationDeg = 90f, strokeWidthDp = 3f)
    val b = line.visualWorldBounds()

    assertEquals(297f, b.left, 0.5f)
    assertEquals(303f, b.right, 0.5f)
    assertEquals(100f, b.top, 0.5f)
    assertEquals(500f, b.bottom, 0.5f)
  }

  @Test
  fun unionBoundsOfFourVerticalLinesWrapsFullHeightLikeIllustrator() {
    val lines = (0..3).map { i ->
      makeLine(
        id = "l$i",
        x = 100f + i * 30f,
        y = 282f,
        width = 400f,
        height = 36f,
        rotationDeg = 90f,
        strokeWidthDp = 2f,
      )
    }
    val u = unionWorldBounds(lines)!!
    // Centers are at x = 300, 330, 360, 390; y = 300 (height span 100..500)
    assertEquals(298f, u.left, 0.5f)
    assertEquals(392f, u.right, 0.5f)
    assertEquals(100f, u.top, 0.5f)
    assertEquals(500f, u.bottom, 0.5f)
    assertEquals(400f, u.height, 1.0f)
  }

  @Test
  fun marqueeTouchingOnlyTopTipOfVerticalLineSelectsIt() {
    val line = makeLine(id = "v1", x = 100f, y = 282f, width = 400f, height = 36f, rotationDeg = 90f, strokeWidthDp = 2f)
    // Top tip is at (300, 100). Marquee touches only (290..310, 90..115) — far from middle (300, 300)!
    assertTrue(line.intersectsMarqueeRect(290f, 90f, 310f, 115f))
    // Bottom tip is at (300, 500)
    assertTrue(line.intersectsMarqueeRect(290f, 490f, 310f, 515f))
    // Empty space beside the line should NOT select it
    assertFalse(line.intersectsMarqueeRect(340f, 200f, 380f, 260f))
  }

  @Test
  fun marqueeTouchingDiagonalLineDoesNotFalseHitEmptyCorner() {
    val diag = makeLine(id = "d1", x = 100f, y = 182f, width = 300f, height = 36f, rotationDeg = 45f, strokeWidthDp = 2f)
    val pts = diag.rotatedLineEndpoints()!!
    // Touching start tip hits
    assertTrue(diag.intersectsMarqueeRect(pts.first.x - 5f, pts.first.y - 5f, pts.first.x + 5f, pts.first.y + 5f))
    // Far empty corner of diagonal AABB misses
    assertFalse(diag.intersectsMarqueeRect(pts.second.x - 10f, pts.first.y - 10f, pts.second.x, pts.first.y))
  }

  @Test
  fun largeFreehandPencilStrokeProducesSparseCleanAnchors() {
    // Simulate a ~900px wide hand-drawn organic contour with 120 dense jittery points
    val pts = (0..120).map { i ->
      val t = i / 120f
      val x = 80f + t * 880f
      val wave = kotlin.math.sin(t * Math.PI * 2.5).toFloat() * 110f
      val jitter = if (i % 2 == 0) 4.5f else -4.5f
      Offset(x, 420f + wave + jitter)
    }
    val fit = PencilPathFitter.fit(pts, smoothness = 0.65f, autoClose = false)!!
    assertTrue("Expected sparse Illustrator-like anchors (<= 16), got ${fit.nodes.size}", fit.nodes.size in 2..16)
  }
}
