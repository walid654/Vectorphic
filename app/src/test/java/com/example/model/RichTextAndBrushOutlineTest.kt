package com.example.model

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RichTextAndBrushOutlineTest {

  @Test
  fun applyStyleToRange_multiLine_stylesOnlySelectedRange() {
    val base =
      TextElement(
        text = "Hello world\nSecond line\nThird line",
        fontFamilyKey = "plus_jakarta_sans",
        isBold = false,
        isItalic = false,
        isUnderline = false,
        isStrikethrough = false,
        colorHex = "#111111",
      )
    val start = base.text.indexOf("Second")
    val end = start + "Second".length

    val styled =
      TextSizeSpanHelper.applyStyleToRange(
        element = base,
        rawStart = start,
        rawEnd = end,
        fontFamilyKey = "playfair_display",
        isBold = true,
        isItalic = true,
        colorHex = "#FF5500",
      )
    val el = base.copy(styleSpans = styled)

    assertTrue(TextSizeSpanHelper.hasActiveStyleSpans(el))
    assertTrue(TextSizeSpanHelper.effectiveBoldForSelection(el, start, end))
    assertTrue(TextSizeSpanHelper.effectiveItalicForSelection(el, start, end))
    assertEquals("playfair_display", TextSizeSpanHelper.effectiveFontForSelection(el, start, end))
    assertEquals("#FF5500", TextSizeSpanHelper.effectiveColorForSelection(el, start, end))

    // Line 1 ("Hello") and line 3 ("Third") stay untouched
    assertFalse(TextSizeSpanHelper.effectiveBoldForSelection(el, 0, 5))
    assertFalse(TextSizeSpanHelper.effectiveItalicForSelection(el, 0, 5))
    assertEquals("plus_jakarta_sans", TextSizeSpanHelper.effectiveFontForSelection(el, 0, 5))
    assertEquals("#111111", TextSizeSpanHelper.effectiveColorForSelection(el, 0, 5))

    val thirdStart = el.text.indexOf("Third")
    assertFalse(TextSizeSpanHelper.effectiveBoldForSelection(el, thirdStart, thirdStart + 5))
  }

  @Test
  fun remapStyleSpansAfterTextEdit_keepsSecondLinePinned() {
    val base =
      TextElement(
        text = "One\nTwo\nThree",
        isBold = false,
      )
    val twoStart = base.text.indexOf("Two")
    val spans =
      TextSizeSpanHelper.applyStyleToRange(
        element = base,
        rawStart = twoStart,
        rawEnd = twoStart + 3,
        isBold = true,
      )
    val newText = "One!!\nTwo\nThree"
    val remapped = TextSizeSpanHelper.remapStyleSpansAfterTextEdit(spans, base.text, newText)
    assertEquals(1, remapped.size)
    assertEquals(newText.indexOf("Two"), remapped[0].start)
    assertEquals(newText.indexOf("Two") + 3, remapped[0].end)
    assertEquals(true, remapped[0].isBold)
  }

  @Test
  fun toSpannable_supportsClearingBaseBoldAndUnderlineOnRange() {
    val base =
      TextElement(
        text = "Alpha Beta",
        isBold = true,
        isUnderline = true,
      )
    val betaStart = base.text.indexOf("Beta")
    val spans =
      TextSizeSpanHelper.applyStyleToRange(
        element = base,
        rawStart = betaStart,
        rawEnd = betaStart + 4,
        isBold = false,
        isUnderline = false,
      )
    val el = base.copy(styleSpans = spans)
    val spannable = TextSizeSpanHelper.toSpannable(el.text, el, 1f, 1f, context = null)
    assertEquals("Alpha Beta", spannable.toString())
    val allSpans = spannable.getSpans(betaStart, betaStart + 4, Any::class.java)
    assertTrue("Expected style & decoration override spans", allSpans.size >= 2)
  }

  @Test
  fun brushOutlineConverter_preservesGradientAndProducesCompoundSvg() {
    val stops =
      listOf(
        GradientStop(0f, "#FF6600", 100f),
        GradientStop(1f, "#0088FF", 100f),
      )
    val stroke =
      DrawStrokeElement(
        name = "Test Calligraphic",
        x = 100f,
        y = 120f,
        width = 240f,
        height = 120f,
        rotationDeg = 15f,
        opacity = 0.85f,
        blendMode = ElementBlendMode.MULTIPLY,
        flipX = true,
        brushKind = BrushKind.CALLIGRAPHIC_FLAT,
        strokeWidthPx = 22f,
        colorHex = "#FF6600",
        gradientHexEnd = "#0088FF",
        gradientStopsHex = listOf("#FF6600", "#0088FF"),
        gradientStops = stops,
        gradientVector = listOf(0f, 0.5f, 1f, 0.5f),
        gradientType = "linear",
        gradientAngleDeg = 0f,
        points =
          listOf(
            DrawPoint(0.1f, 0.5f),
            DrawPoint(0.35f, 0.25f),
            DrawPoint(0.65f, 0.75f),
            DrawPoint(0.9f, 0.45f),
          ),
      )

    val outlined = BrushOutlineConverter.createOutlineFromStroke(stroke)
    assertNotNull("Expected BrushOutlineConverter to produce VectorPathElement", outlined)
    outlined!!
    assertTrue(outlined.isClosed)
    assertFalse(outlined.compoundSvgPath.isNullOrBlank())
    assertTrue(outlined.compoundSvgPath!!.startsWith("M "))
    assertEquals("#0088FF", outlined.gradientHexEnd)
    assertEquals(2, outlined.gradientStops.size)
    assertEquals(0.85f, outlined.opacity, 0.001f)
    assertEquals(ElementBlendMode.MULTIPLY, outlined.blendMode)
    assertEquals(15f, outlined.rotationDeg, 0.001f)
    assertTrue(outlined.flipX)
    assertEquals(0f, outlined.strokeWidthDp, 0.001f)
  }

  @Test
  fun brushOutlineConverter_returnsNullForEmptyPoints() {
    val empty = DrawStrokeElement(points = emptyList())
    assertNull(BrushOutlineConverter.createOutlineFromStroke(empty))
  }

  @Test
  fun brushOutlineConverter_thinHorizontalPenStroke_doesNotStretchTo24() {
    val stroke =
      DrawStrokeElement(
        name = "Thin Pen",
        x = 50f,
        y = 50f,
        width = 200f,
        height = 10f,
        brushKind = BrushKind.PEN,
        strokeWidthPx = 4f,
        colorHex = "#111111",
        points =
          listOf(
            DrawPoint(0.05f, 0.5f),
            DrawPoint(0.5f, 0.5f),
            DrawPoint(0.95f, 0.5f),
          ),
      )
    val outlined = BrushOutlineConverter.createOutlineFromStroke(stroke)
    assertNotNull(outlined)
    outlined!!
    assertTrue("Expected thin stroke height < 12f, got ${outlined.height}", outlined.height < 12f)
    assertTrue("Expected stroke width close to 184f, got ${outlined.width}", outlined.width > 170f)
  }

  @Test
  fun brushOutlineConverter_selfCrossingLoop_producesValidClosedContours() {
    val stroke =
      DrawStrokeElement(
        name = "Loop Stroke",
        x = 20f,
        y = 20f,
        width = 180f,
        height = 180f,
        brushKind = BrushKind.PEN,
        strokeWidthPx = 14f,
        colorHex = "#FF0055",
        points =
          listOf(
            DrawPoint(0.1f, 0.5f),
            DrawPoint(0.6f, 0.1f),
            DrawPoint(0.85f, 0.5f),
            DrawPoint(0.5f, 0.85f),
            DrawPoint(0.25f, 0.35f),
            DrawPoint(0.9f, 0.7f),
          ),
      )
    val outlined = BrushOutlineConverter.createOutlineFromStroke(stroke)
    assertNotNull(outlined)
    outlined!!
    assertTrue(outlined.isClosed)
    assertFalse(outlined.compoundSvgPath.isNullOrBlank())
    assertTrue(outlined.compoundSvgPath!!.contains("Z"))
  }

  @Test
  fun brushOutlineConverter_highlighter_preservesEffectiveAlpha() {
    val stroke =
      DrawStrokeElement(
        name = "Highlighter",
        x = 10f,
        y = 10f,
        width = 200f,
        height = 60f,
        opacity = 0.8f,
        brushKind = BrushKind.HIGHLIGHTER,
        strokeWidthPx = 12f,
        colorHex = "#FFE600",
        points =
          listOf(
            DrawPoint(0.1f, 0.5f),
            DrawPoint(0.9f, 0.5f),
          ),
      )
    val outlined = BrushOutlineConverter.createOutlineFromStroke(stroke)
    assertNotNull(outlined)
    assertEquals(0.8f * BrushKind.HIGHLIGHTER.defaultAlpha, outlined!!.opacity, 0.005f)
  }

  @Test
  fun brushOutlineConverter_remapsGradientVectorAndFreeformPointsToTightCrop() {
    val stroke =
      DrawStrokeElement(
        name = "Grad Brush",
        x = 0f,
        y = 0f,
        width = 200f,
        height = 200f,
        brushKind = BrushKind.PEN,
        strokeWidthPx = 10f,
        colorHex = "#4F46E5",
        gradientHexEnd = "#FB7185",
        gradientStopsHex = listOf("#4F46E5", "#FB7185"),
        gradientStops = listOf(GradientStop(0f, "#4F46E5"), GradientStop(1f, "#FB7185")),
        gradientVector = listOf(0.25f, 0.5f, 0.75f, 0.5f),
        gradientType = "free",
        gradientPoints =
          listOf(
            GradientPoint(0.25f, 0.5f, "#4F46E5"),
            GradientPoint(0.75f, 0.5f, "#FB7185"),
          ),
        points =
          listOf(
            DrawPoint(0.25f, 0.5f),
            DrawPoint(0.75f, 0.5f),
          ),
      )
    val outlined = BrushOutlineConverter.createOutlineFromStroke(stroke)
    assertNotNull(outlined)
    outlined!!
    // After cropping to [x: ~45..155], the endpoints at x=50 and x=150 should sit near 0 and 1.
    assertTrue("Expected remapped x1 near 0, got ${outlined.gradientVector[0]}", outlined.gradientVector[0] in 0f..0.15f)
    assertTrue("Expected remapped x2 near 1, got ${outlined.gradientVector[2]}", outlined.gradientVector[2] in 0.85f..1f)
    assertEquals(2, outlined.gradientPoints.size)
    assertTrue(outlined.gradientPoints[0].x in 0f..0.15f)
    assertTrue(outlined.gradientPoints[1].x in 0.85f..1f)
    assertEquals(0.5f, outlined.gradientPoints[0].y, 0.08f)
  }

  @Test
  fun freeformGradientShader_returnsNonNullForMultiplePoints() {
    val shader =
      com.example.ui.components.BrushStrokeRenderer.buildFreeformGradientShader(
        points =
          listOf(
            GradientPoint(0.1f, 0.2f, "#FF0000"),
            GradientPoint(0.9f, 0.8f, "#0000FF"),
          ),
        w = 120f,
        h = 60f,
        fallbackColorInt = android.graphics.Color.BLACK,
      )
    assertNotNull(shader)
  }

  @Test
  fun applyStyleToRange_switchesFontFreelyAndRevertsToOriginalBaseFont() {
    val baseFont = "plus_jakarta_sans"
    val secondFont = "playfair_display"
    val thirdFont = "bebas_neue"
    var el =
      TextElement(
        text = "First line\nSecond line",
        fontFamilyKey = baseFont,
        isBold = false,
        colorHex = "#0F172A",
      )
    val start = el.text.indexOf("Second")
    val end = el.text.length

    // Switch line 2 from F1 -> F2
    el =
      el.copy(
        styleSpans =
          TextSizeSpanHelper.applyStyleToRange(
            element = el,
            rawStart = start,
            rawEnd = end,
            fontFamilyKey = secondFont,
          )
      )
    assertEquals(secondFont, TextSizeSpanHelper.effectiveFontForSelection(el, start, end))
    assertEquals(baseFont, TextSizeSpanHelper.effectiveFontForSelection(el, 0, 5))

    // Switch line 2 from F2 -> F3
    el =
      el.copy(
        styleSpans =
          TextSizeSpanHelper.applyStyleToRange(
            element = el,
            rawStart = start,
            rawEnd = end,
            fontFamilyKey = thirdFont,
          )
      )
    assertEquals(thirdFont, TextSizeSpanHelper.effectiveFontForSelection(el, start, end))

    // Revert line 2 back to F1 (the original/base font)
    el =
      el.copy(
        styleSpans =
          TextSizeSpanHelper.applyStyleToRange(
            element = el,
            rawStart = start,
            rawEnd = end,
            fontFamilyKey = baseFont,
          )
      )
    assertEquals(baseFont, TextSizeSpanHelper.effectiveFontForSelection(el, start, end))
    assertTrue("Reverting to base font should clean up redundant style spans", el.styleSpans.isEmpty())

    // Also verify switching F1 -> F2 -> F1 while preserving bold on the same range
    el =
      el.copy(
        styleSpans =
          TextSizeSpanHelper.applyStyleToRange(
            element = el,
            rawStart = start,
            rawEnd = end,
            fontFamilyKey = secondFont,
            isBold = true,
          )
      )
    el =
      el.copy(
        styleSpans =
          TextSizeSpanHelper.applyStyleToRange(
            element = el,
            rawStart = start,
            rawEnd = end,
            fontFamilyKey = baseFont,
          )
      )
    assertEquals(baseFont, TextSizeSpanHelper.effectiveFontForSelection(el, start, end))
    assertTrue(TextSizeSpanHelper.effectiveBoldForSelection(el, start, end))
  }

  @Test
  fun fitTextBoxInitialBounds_hugsTextInsteadOfOversizedBox() {
    val ctx = org.robolectric.RuntimeEnvironment.getApplication()
    val wideInitial =
      TextElement(
        x = 100f,
        y = 100f,
        width = 800f,
        height = 180f,
        text = "Hi",
        fontSizeSp = 48f,
        isTextBox = true,
      )
    val fitted = TextMetricsHelper.fitTextBoxInitialBounds(ctx, wideInitial)
    assertTrue(fitted.isTextBox)
    assertTrue("Expected tight width < 200f for 'Hi', got ${fitted.width}", fitted.width < 200f)
    assertTrue("Expected positive fitted height, got ${fitted.height}", fitted.height > 10f && fitted.height < 120f)
  }

  @Test
  fun computeMultilinePointLineHeights_handlesMixedFontsAndSizesWithoutOverlap() {
    val ctx = org.robolectric.RuntimeEnvironment.getApplication()
    val text = "Top line\nBottom line"
    val line2Start = text.indexOf("Bottom")
    val el =
      TextElement(
        text = text,
        width = 400f,
        height = 200f,
        fontSizeSp = 36f,
        lineHeightMultiplier = 0.72f,
        fontSizeSpans = listOf(TextSizeSpan(line2Start, text.length, 64f)),
        styleSpans = listOf(TextStyleSpan(line2Start, text.length, fontFamilyKey = "playfair_display")),
      )
    val heights = TextSizeSpanHelper.computeMultilinePointLineHeights(text, el, 1f, 1f, ctx)
    assertEquals(2, heights.size)
    assertTrue(heights[0].start < heights[0].end)
    assertTrue(heights[0].end <= heights[1].start)
    assertTrue(heights[1].start < heights[1].end)
    assertTrue("Larger line 2 font should yield taller line height", heights[1].heightPx > heights[0].heightPx)

    val annotated =
      TextSizeSpanHelper.toAnnotatedString(
        displayText = text,
        element = el,
        density = androidx.compose.ui.unit.Density(1f),
        scale = 1f,
        posScale = 1f,
        context = ctx,
      )
    assertEquals(text, annotated.text)
    assertTrue(annotated.paragraphStyles.isNotEmpty())
  }
}
