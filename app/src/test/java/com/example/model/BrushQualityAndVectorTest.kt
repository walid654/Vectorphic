package com.example.model

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BrushQualityAndVectorTest {

  @Test
  fun shouldDefaultToSoftTip_crispSolidBrushReturnsFalse() {
    val bmp = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val p = Paint().apply {
      color = Color.BLACK
      isAntiAlias = true
      style = Paint.Style.FILL
    }
    c.drawCircle(100f, 100f, 70f, p)
    assertFalse("Crisp solid tip should auto-enable vector mode", AbrBrushParser.shouldDefaultToSoftTip(bmp))
    bmp.recycle()
  }

  @Test
  fun shouldDefaultToSoftTip_softFeatheredBrushReturnsTrue() {
    val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
    val pixels = IntArray(128 * 128)
    for (y in 0 until 128) {
      for (x in 0 until 128) {
        val dx = x - 64f
        val dy = y - 64f
        val dist = kotlin.math.hypot(dx, dy)
        val t = (1f - dist / 60f).coerceIn(0f, 1f)
        val a = (t * 255f).toInt()
        pixels[y * 128 + x] = a shl 24
      }
    }
    bmp.setPixels(pixels, 0, 128, 0, 0, 128, 128)
    assertTrue("Soft feathered gradient tip should preserve soft tip mode", AbrBrushParser.shouldDefaultToSoftTip(bmp))
    bmp.recycle()
  }

  @Test
  fun parseBytes_standaloneHighResPng_preservesAbove512Resolution() {
    val src = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(src)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.BLACK
      style = Paint.Style.FILL
    }
    canvas.drawRect(100f, 100f, 1500f, 1100f, paint)
    val pngBytes =
      ByteArrayOutputStream().use { out ->
        src.compress(Bitmap.CompressFormat.PNG, 100, out)
        out.toByteArray()
      }
    src.recycle()

    val res = AbrBrushParser.parseBytes(pngBytes, "HD Ink Brush")
    assertTrue("Expected standalone PNG brush import to succeed", res.isSuccess)
    val entry = res.getOrThrow().brushes.single()
    assertTrue(
      "Expected high-res brush tip > 900px, got ${entry.widthPx}x${entry.heightPx}",
      maxOf(entry.widthPx, entry.heightPx) > 900,
    )
    assertEquals(1280, maxOf(entry.widthPx, entry.heightPx))
    assertFalse("Crisp PNG ink tip should default to vector mode", AbrBrushParser.shouldDefaultToSoftTip(entry.previewBitmap))
    entry.previewBitmap.recycle()
  }

  @Test
  fun vectorizer_upgradesLegacyV1SidecarToHdV2Automatically() {
    val tmpDir = kotlin.io.path.createTempDirectory("brush_vec_test").toFile()
    try {
      val stampFile = File(tmpDir, "stamp_legacy.png")
      val bmp = Bitmap.createBitmap(600, 200, Bitmap.Config.ARGB_8888)
      val c = Canvas(bmp)
      val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
      c.drawRoundRect(20f, 20f, 580f, 180f, 24f, 24f, p)
      stampFile.outputStream().use { out ->
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
      }

      // Write an intentionally outdated v1 sidecar with a coarse triangle
      val sidecar = CustomBrushVectorizer.sidecarFile(stampFile.absolutePath)
      sidecar.writeText("""{"v":1,"c":[[0,0,1,0,0.5,0.5]]}""")
      CustomBrushVectorizer.evict(stampFile.absolutePath)

      val upgraded = CustomBrushVectorizer.getOrTrace(stampFile.absolutePath)
      assertNotNull(upgraded)
      assertTrue(
        "Expected re-traced HD contour to have far more detail than the v1 3-point triangle",
        upgraded!!.contours.first().size > 6,
      )
      assertTrue("Expected updated sidecar to store version 2", sidecar.readText().contains("\"v\":2"))
      bmp.recycle()
      CustomBrushBitmapCache.evict(stampFile.absolutePath)
    } finally {
      tmpDir.deleteRecursively()
    }
  }
}
