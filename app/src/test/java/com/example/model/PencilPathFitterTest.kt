package com.example.model

import androidx.compose.ui.geometry.Offset
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PencilPathFitterTest {

  @Test
  fun tinyOrInvalidInputsReturnNullSafely() {
    assertNull(PencilPathFitter.fit(emptyList()))
    assertNull(PencilPathFitter.fit(listOf(Offset(10f, 10f))))
    assertNull(PencilPathFitter.fit(listOf(Offset(Float.NaN, 5f), Offset(Float.POSITIVE_INFINITY, 8f))))
    assertNull(PencilPathFitter.fit(listOf(Offset(10f, 10f), Offset(10.4f, 10.2f))))
  }

  @Test
  fun jitteryOpenCurveIsSmoothedSimplifiedAndNormalized() {
    val jittery = (0..40).map { i ->
      val t = i / 40f
      val x = 50f + t * 300f
      val jitter = if (i % 2 == 0) 3.5f else -3.5f
      val y = 200f + sin(t * PI).toFloat() * -80f + jitter
      Offset(x, y)
    }

    val result = PencilPathFitter.fit(jittery, smoothness = 0.65f, autoClose = true)
    assertNotNull(result)
    result!!

    assertFalse("Open arc should remain open", result.isClosed)
    assertTrue("Should simplify noisy points down", result.nodes.size in 2..14)
    assertTrue("Width should span drawn arc", result.width > 250f)
    result.nodes.forEach { node ->
      assertTrue(node.xFraction in 0f..1f)
      assertTrue(node.yFraction in 0f..1f)
      assertTrue(node.handleInDx.isFinite())
      assertTrue(node.handleInDy.isFinite())
      assertTrue(node.handleOutDx.isFinite())
      assertTrue(node.handleOutDy.isFinite())
    }
    assertTrue("Interior curve nodes should be smooth", result.nodes.any { it.isSmooth })
  }

  @Test
  fun closedLoopAutoClosesIntoSmoothVectorShape() {
    val circlePts = (0..36).map { i ->
      val angle = (i.toDouble() / 36.0) * 2.0 * PI
      Offset(
        x = 250f + cos(angle).toFloat() * 100f,
        y = 250f + sin(angle).toFloat() * 100f,
      )
    }

    val result = PencilPathFitter.fit(circlePts, smoothness = 0.7f, autoClose = true)
    assertNotNull(result)
    result!!

    assertTrue("Loop ending near start should auto-close", result.isClosed)
    assertTrue("Closed shape needs at least 3 nodes", result.nodes.size >= 3)
    assertTrue("Circle nodes should be smooth", result.nodes.all { it.isSmooth })
    assertTrue("Bounding width should approximate diameter", result.width in 160f..220f)
    assertTrue("Bounding height should approximate diameter", result.height in 160f..220f)
  }

  @Test
  fun sharpCornerIsPreservedAtModerateSmoothness() {
    val lShape = buildList {
      for (i in 0..15) add(Offset(50f + i * 10f, 100f))
      for (i in 1..15) add(Offset(200f, 100f + i * 10f))
    }

    val result = PencilPathFitter.fit(lShape, smoothness = 0.45f, autoClose = false)
    assertNotNull(result)
    result!!

    assertFalse(result.isClosed)
    assertTrue("L-shape should contain at least 3 nodes", result.nodes.size >= 3)
    assertTrue("90-degree corner should remain sharp", result.nodes.any { !it.isSmooth })
  }

  @Test
  fun previewSmoothingKeepsEndpoints() {
    val raw = listOf(Offset(10f, 20f), Offset(40f, 55f), Offset(70f, 15f), Offset(100f, 40f), Offset(130f, 25f))
    val preview = PencilPathFitter.smoothPreviewPoints(raw, smoothness = 0.7f)
    assertEquals(raw.size, preview.size)
    assertEquals(raw.first(), preview.first())
    assertEquals(raw.last(), preview.last())
  }
}
