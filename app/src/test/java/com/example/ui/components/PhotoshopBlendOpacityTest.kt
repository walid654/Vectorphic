package com.example.ui.components

import android.graphics.Bitmap
import android.graphics.Color
import com.example.model.ElementBlendMode
import com.example.model.ShapeElement
import com.example.model.TextElement
import com.example.model.VectorPathElement
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PhotoshopBlendOpacityTest {

  @Test
  fun customBlendModesScaleSmoothlyFrom1To100PercentWithoutDisappearing() {
    val customModes = ElementBlendMode.entries.filter { PhotoshopBlendEngine.isCustomPhotoshopMode(it) }
    assertTrue(customModes.isNotEmpty())

    for (mode in customModes) {
      val dst95 = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.rgb(200, 140, 90))
      }
      val dst100 = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.rgb(200, 140, 90))
      }
      val dst01 = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.rgb(200, 140, 90))
      }
      val src = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.rgb(40, 120, 220))
      }

      PhotoshopBlendEngine.compositeInPlace(dst100, src, mode, layerOpacity = 1.0f)
      PhotoshopBlendEngine.compositeInPlace(dst95, src, mode, layerOpacity = 0.95f)
      PhotoshopBlendEngine.compositeInPlace(dst01, src, mode, layerOpacity = 0.01f)

      val p100 = dst100.getPixel(0, 0)
      val p95 = dst95.getPixel(0, 0)
      val p01 = dst01.getPixel(0, 0)

      // Opaque destination must stay fully opaque at all blend opacities
      assertEquals("Alpha lost for $mode at 100%", 255, Color.alpha(p100))
      assertEquals("Alpha lost for $mode at 95%", 255, Color.alpha(p95))
      assertEquals("Alpha lost for $mode at 1%", 255, Color.alpha(p01))

      // 95% opacity must be very close to 100% (no sudden jump/vanish)
      assertTrue(
        "95% jumped too far from 100% for $mode",
        abs(Color.red(p95) - Color.red(p100)) <= 16 &&
          abs(Color.green(p95) - Color.green(p100)) <= 16 &&
          abs(Color.blue(p95) - Color.blue(p100)) <= 16,
      )

      // 1% opacity must be very close to the original background color (200, 140, 90)
      assertTrue(
        "1% differed too far from base image for $mode",
        abs(Color.red(p01) - 200) <= 4 &&
          abs(Color.green(p01) - 140) <= 4 &&
          abs(Color.blue(p01) - 90) <= 4,
      )

      dst95.recycle()
      dst100.recycle()
      dst01.recycle()
      src.recycle()
    }
  }

  @Test
  fun withOpacityAllowsFullOneToHundredPercentRange() {
    val shape = ShapeElement().withOpacity(0.01f)
    val text = TextElement().withOpacity(0.01f)
    val path = VectorPathElement().withOpacity(0.01f)

    assertEquals(0.01f, shape.opacity, 0.0001f)
    assertEquals(0.01f, text.opacity, 0.0001f)
    assertEquals(0.01f, path.opacity, 0.0001f)

    assertEquals(0.95f, shape.withOpacity(0.95f).opacity, 0.0001f)
    assertEquals(1.0f, shape.withOpacity(1.5f).opacity, 0.0001f)
    assertEquals(0.01f, shape.withOpacity(0.0f).opacity, 0.0001f)
  }
}
