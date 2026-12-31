package com.example.model

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AbrBrushParserTest {

  private fun buildMinimalV62AbrBytes(width: Int = 16, height: Int = 16): ByteArray {
    // Build one 8-bit uncompressed sample inside a v6.2 `8BIMsamp` section
    val idBytes = "12345678-1234-1234-1234-1234567890ab".toByteArray(Charsets.ISO_8859_1)
    val sampleBody = ByteArrayOutputStream()
    val sd = DataOutputStream(sampleBody)
    sd.writeByte(idBytes.size)
    sd.write(idBytes)
    // v6.2 preamble of 264 zero bytes before bounds/depth/compression
    sd.write(ByteArray(264))
    sd.writeInt(0) // top
    sd.writeInt(0) // left
    sd.writeInt(height) // bottom
    sd.writeInt(width) // right
    sd.writeShort(8) // 8-bit depth
    sd.writeByte(0) // uncompressed
    // Fill grayscale alpha pixels with visible solid brush tip
    val pixels = ByteArray(width * height) { 220.toByte() }
    sd.write(pixels)
    sd.flush()
    val sampleBytes = sampleBody.toByteArray()

    val sampSection = ByteArrayOutputStream()
    val ssd = DataOutputStream(sampSection)
    ssd.writeInt(sampleBytes.size)
    ssd.write(sampleBytes)
    val pad = (4 - (sampleBytes.size % 4)) % 4
    repeat(pad) { ssd.writeByte(0) }
    ssd.flush()
    val sampBytes = sampSection.toByteArray()

    val out = ByteArrayOutputStream()
    val d = DataOutputStream(out)
    d.writeShort(6) // majorVersion
    d.writeShort(2) // subVersion
    d.write("8BIM".toByteArray(Charsets.ISO_8859_1))
    d.write("samp".toByteArray(Charsets.ISO_8859_1))
    d.writeInt(sampBytes.size)
    d.write(sampBytes)
    d.flush()
    return out.toByteArray()
  }

  @Test
  fun parsesStandardV62Abr() {
    val abr = buildMinimalV62AbrBytes(16, 16)
    val res = AbrBrushParser.parseBytes(abr, "Smoke Pack")
    assertTrue("Expected success, got ${res.exceptionOrNull()}", res.isSuccess)
    val pack = res.getOrThrow()
    assertEquals(6, pack.abrVersion)
    assertEquals(1, pack.brushes.size)
    assertEquals(16, pack.brushes.first().widthPx)
  }

  @Test
  fun parsesAbrWrappedWithJpegFfd8Header() {
    val abr = buildMinimalV62AbrBytes(12, 12)
    // Simulate a file starting with 0xFF 0xD8 (65496) before the embedded 8BIM ABR payload
    val wrapped = ByteArrayOutputStream().apply {
      write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10))
      write(ByteArray(16))
      write(abr)
    }.toByteArray()

    val res = AbrBrushParser.parseBytes(wrapped, "Wrapped Pack")
    assertTrue("Expected wrapped ABR to parse, got ${res.exceptionOrNull()}", res.isSuccess)
    assertEquals(1, res.getOrThrow().brushes.size)
  }

  @Test
  fun extractsAndParsesAbrFromZipArchive() {
    val abr = buildMinimalV62AbrBytes(10, 10)
    val zipBytes = ByteArrayOutputStream().apply {
      ZipOutputStream(this).use { zos ->
        zos.putNextEntry(ZipEntry("__MACOSX/._ignore.abr"))
        zos.write(byteArrayOf(0, 1, 2, 3))
        zos.closeEntry()
        zos.putNextEntry(ZipEntry("MyBrushes/clouds.abr"))
        zos.write(abr)
        zos.closeEntry()
      }
    }.toByteArray()

    val res = AbrBrushParser.parseBytes(zipBytes, "Downloaded Pack")
    assertTrue("Expected ZIP ABR pack to parse, got ${res.exceptionOrNull()}", res.isSuccess)
    val pack = res.getOrThrow()
    assertEquals("clouds", pack.packName)
    assertEquals(1, pack.brushes.size)
  }

  @Test
  fun importsStandaloneJpegBrushInsteadOfThrowing65496Error() {
    val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    canvas.drawColor(Color.WHITE)
    val paint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
    canvas.drawCircle(32f, 32f, 16f, paint)
    val jpegBytes = ByteArrayOutputStream().apply {
      bmp.compress(Bitmap.CompressFormat.JPEG, 92, this)
    }.toByteArray()
    bmp.recycle()

    // Confirm this truly starts with 0xFFD8 (65496)
    assertEquals(0xFF, jpegBytes[0].toInt() and 0xFF)
    assertEquals(0xD8, jpegBytes[1].toInt() and 0xFF)

    val res = AbrBrushParser.parseBytes(jpegBytes, "My Brush")
    assertTrue("Expected JPEG brush to import cleanly, got ${res.exceptionOrNull()}", res.isSuccess)
    val pack = res.getOrThrow()
    assertEquals(1, pack.brushes.size)
    assertTrue(pack.brushes.first().widthPx in 24..64)
  }

  @Test
  fun rejectsUnknownBinaryWithClearHexMessage() {
    val garbage = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x00, 0x00, 0x00, 0x00, 0x01, 0x02)
    val res = AbrBrushParser.parseBytes(garbage, "Bad")
    assertTrue(res.isFailure)
    val msg = res.exceptionOrNull()?.message.orEmpty()
    assertTrue("Expected hex diagnostic in '$msg'", msg.contains("0x1234"))
  }
}
