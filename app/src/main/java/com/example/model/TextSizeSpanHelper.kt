package com.example.model

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.MetricAffectingSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Density
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shared helper for per-line / per-selection font sizes and rich character styles
 * (font family, bold, italic, underline, strikethrough, color) inside a single [TextElement].
 * Keeps spans normalized, sorted, non-overlapping, and synchronized through live typing,
 * undo/redo, Compose rendering, Android StaticLayout export, and Create Outlines.
 */
object TextSizeSpanHelper {
  private class CustomTypefaceSpan(
    private val customTypeface: Typeface,
    private val overrideStyle: Int? = null,
  ) : MetricAffectingSpan() {
    override fun updateDrawState(tp: TextPaint) {
      apply(tp)
    }

    override fun updateMeasureState(tp: TextPaint) {
      apply(tp)
    }

    private fun apply(tp: TextPaint) {
      val style = overrideStyle ?: (tp.typeface?.style ?: 0)
      tp.typeface = Typeface.create(customTypeface, style)
    }
  }

  private class OverrideStyleSpan(
    private val styleInt: Int,
  ) : MetricAffectingSpan() {
    override fun updateDrawState(tp: TextPaint) {
      apply(tp)
    }

    override fun updateMeasureState(tp: TextPaint) {
      apply(tp)
    }

    private fun apply(tp: TextPaint) {
      val base = tp.typeface ?: Typeface.DEFAULT
      tp.typeface = Typeface.create(base, styleInt)
    }
  }

  private class OverrideDecorationSpan(
    private val underline: Boolean?,
    private val strikethrough: Boolean?,
  ) : android.text.style.CharacterStyle() {
    override fun updateDrawState(tp: TextPaint) {
      if (underline != null) tp.isUnderlineText = underline
      if (strikethrough != null) tp.isStrikeThruText = strikethrough
    }
  }

  private const val SIZE_EPSILON = 0.25f

  fun normalize(
    spans: List<TextSizeSpan>,
    textLength: Int,
    baseFontSizeSp: Float,
  ): List<TextSizeSpan> {
    if (textLength <= 0 || spans.isEmpty()) return emptyList()
    val filtered =
      spans.mapNotNull { sp ->
        val s = sp.start.coerceIn(0, textLength)
        val e = sp.end.coerceIn(0, textLength)
        if (e <= s || abs(sp.fontSizeSp - baseFontSizeSp) <= SIZE_EPSILON) null
        else TextSizeSpan(start = s, end = e, fontSizeSp = sp.fontSizeSp.coerceAtLeast(TextMetricsHelper.MIN_FONT_SIZE_SP))
      }.sortedWith(compareBy<TextSizeSpan> { it.start }.thenBy { it.end })

    if (filtered.isEmpty()) return emptyList()
    val merged = mutableListOf<TextSizeSpan>()
    for (sp in filtered) {
      val prev = merged.lastOrNull()
      if (prev != null && sp.start <= prev.end && abs(sp.fontSizeSp - prev.fontSizeSp) <= SIZE_EPSILON) {
        merged[merged.lastIndex] = prev.copy(end = max(prev.end, sp.end))
      } else if (prev != null && sp.start < prev.end) {
        // Resolve overlap by letting the later span win cleanly on the intersection
        merged[merged.lastIndex] = prev.copy(end = sp.start)
        if (merged.last().end <= merged.last().start) {
          merged.removeAt(merged.lastIndex)
        }
        merged.add(sp)
        if (prev.end > sp.end) {
          merged.add(prev.copy(start = sp.end))
        }
      } else {
        merged.add(sp)
      }
    }
    return merged.filter { it.end > it.start }
  }

  /**
   * Replaces or inserts [newSizeSp] over `[rawStart, rawEnd)` while leaving all characters outside
   * that range at their existing font sizes.
   */
  fun applySizeToRange(
    existing: List<TextSizeSpan>,
    textLength: Int,
    baseFontSizeSp: Float,
    rawStart: Int,
    rawEnd: Int,
    newSizeSp: Float,
  ): List<TextSizeSpan> {
    if (textLength <= 0) return emptyList()
    val start = min(rawStart, rawEnd).coerceIn(0, textLength)
    val end = max(rawStart, rawEnd).coerceIn(0, textLength)
    if (end <= start) return normalize(existing, textLength, baseFontSizeSp)

    val out = mutableListOf<TextSizeSpan>()
    for (sp in existing) {
      val s = sp.start.coerceIn(0, textLength)
      val e = sp.end.coerceIn(0, textLength)
      if (e <= s) continue
      if (e <= start || s >= end) {
        out.add(TextSizeSpan(s, e, sp.fontSizeSp))
      } else {
        if (s < start) out.add(TextSizeSpan(s, start, sp.fontSizeSp))
        if (e > end) out.add(TextSizeSpan(end, e, sp.fontSizeSp))
      }
    }
    if (abs(newSizeSp - baseFontSizeSp) > SIZE_EPSILON) {
      out.add(TextSizeSpan(start, end, newSizeSp))
    }
    return normalize(out, textLength, baseFontSizeSp)
  }

  /**
   * Remaps spans after a text edit by finding the minimal common prefix and suffix diff.
   * Characters inserted inside a styled line inherit that line's size; lines before/after stay pinned.
   */
  fun remapAfterTextEdit(
    spans: List<TextSizeSpan>,
    oldText: String,
    newText: String,
    baseFontSizeSp: Float,
  ): List<TextSizeSpan> {
    if (spans.isEmpty() || oldText == newText) return spans
    val oldLen = oldText.length
    val newLen = newText.length
    if (newLen == 0) return emptyList()

    var prefix = 0
    val minLen = min(oldLen, newLen)
    while (prefix < minLen && oldText[prefix] == newText[prefix]) {
      prefix++
    }
    var suffix = 0
    while (suffix < minLen - prefix &&
      oldText[oldLen - 1 - suffix] == newText[newLen - 1 - suffix]
    ) {
      suffix++
    }
    val oldChangeEnd = oldLen - suffix
    val newChangeEnd = newLen - suffix
    val delta = newLen - oldLen

    val remapped =
      spans.mapNotNull { sp ->
        val s = sp.start.coerceIn(0, oldLen)
        val e = sp.end.coerceIn(0, oldLen)
        if (e <= s) return@mapNotNull null
        val ns =
          when {
            s <= prefix -> s
            s >= oldChangeEnd -> (s + delta).coerceIn(0, newLen)
            else -> prefix.coerceIn(0, newLen)
          }
        val ne =
          when {
            e <= prefix -> e
            e >= oldChangeEnd -> (e + delta).coerceIn(0, newLen)
            else -> newChangeEnd.coerceIn(0, newLen)
          }
        if (ne > ns) TextSizeSpan(ns, ne, sp.fontSizeSp) else null
      }
    return normalize(remapped, newLen, baseFontSizeSp)
  }

  /** Returns the effective font size for the active range (or element base size when collapsed). */
  fun effectiveSizeForSelection(
    element: TextElement,
    start: Int,
    end: Int,
  ): Float {
    val minIdx = min(start, end).coerceIn(0, element.text.length)
    val maxIdx = max(start, end).coerceIn(0, element.text.length)
    if (maxIdx <= minIdx || element.fontSizeSpans.isEmpty()) return element.fontSizeSp
    val overlapping =
      element.fontSizeSpans.firstOrNull { sp ->
        sp.end > minIdx && sp.start < maxIdx
      }
    return overlapping?.fontSizeSp ?: element.fontSizeSp
  }

  fun hasActiveStyleSpans(element: TextElement): Boolean =
    element.styleSpans.any { sp ->
      val s = sp.start.coerceIn(0, element.text.length)
      val e = sp.end.coerceIn(0, element.text.length)
      e > s && !sp.isEmptyStyle()
    }

  private fun TextStyleSpan.isEmptyStyle(): Boolean =
    fontFamilyKey == null &&
      isBold == null &&
      isItalic == null &&
      isUnderline == null &&
      isStrikethrough == null &&
      colorHex == null

  private fun TextStyleSpan.sameStyle(other: TextStyleSpan): Boolean =
    fontFamilyKey == other.fontFamilyKey &&
      isBold == other.isBold &&
      isItalic == other.isItalic &&
      isUnderline == other.isUnderline &&
      isStrikethrough == other.isStrikethrough &&
      colorHex.equals(other.colorHex, ignoreCase = true)

  private fun TextStyleSpan.clearedAgainst(base: TextElement): TextStyleSpan =
    copy(
      fontFamilyKey = fontFamilyKey?.takeIf { it != base.fontFamilyKey },
      isBold = isBold?.takeIf { it != base.isBold },
      isItalic = isItalic?.takeIf { it != base.isItalic },
      isUnderline = isUnderline?.takeIf { it != base.isUnderline },
      isStrikethrough = isStrikethrough?.takeIf { it != base.isStrikethrough },
      colorHex = colorHex?.takeIf { !it.equals(base.colorHex, ignoreCase = true) },
    )

  /**
   * Normalizes [spans] into sorted, non-overlapping, merged segments with attributes equal to
   * [base] removed so redundant spans never bloat documents.
   */
  fun normalizeStyleSpans(
    spans: List<TextStyleSpan>,
    textLength: Int,
    base: TextElement? = null,
  ): List<TextStyleSpan> {
    if (textLength <= 0 || spans.isEmpty()) return emptyList()
    val boundaries = java.util.TreeSet<Int>()
    val valid =
      spans.mapNotNull { sp ->
        val s = sp.start.coerceIn(0, textLength)
        val e = sp.end.coerceIn(0, textLength)
        if (e <= s) return@mapNotNull null
        val bounded = sp.copy(start = s, end = e)
        if (bounded.isEmptyStyle()) null
        else {
          boundaries.add(s)
          boundaries.add(e)
          bounded
        }
      }
    if (valid.isEmpty()) return emptyList()

    val pts = boundaries.toList()
    val out = ArrayList<TextStyleSpan>()
    for (i in 0 until pts.lastIndex) {
      val segS = pts[i]
      val segE = pts[i + 1]
      if (segE <= segS) continue
      var font: String? = null
      var bold: Boolean? = null
      var italic: Boolean? = null
      var underline: Boolean? = null
      var strike: Boolean? = null
      var color: String? = null
      for (sp in valid) {
        if (sp.start <= segS && sp.end >= segE) {
          if (sp.fontFamilyKey != null) font = sp.fontFamilyKey
          if (sp.isBold != null) bold = sp.isBold
          if (sp.isItalic != null) italic = sp.isItalic
          if (sp.isUnderline != null) underline = sp.isUnderline
          if (sp.isStrikethrough != null) strike = sp.isStrikethrough
          if (sp.colorHex != null) color = sp.colorHex
        }
      }
      var mergedSpan = TextStyleSpan(segS, segE, font, bold, italic, underline, strike, color)
      if (base != null) mergedSpan = mergedSpan.clearedAgainst(base)
      if (mergedSpan.isEmptyStyle()) continue
      val prev = out.lastOrNull()
      if (prev != null && prev.end == segS && prev.sameStyle(mergedSpan)) {
        out[out.lastIndex] = prev.copy(end = segE)
      } else {
        out.add(mergedSpan)
      }
    }
    return out
  }

  /**
   * Applies one or more style overrides strictly over `[rawStart, rawEnd)`, preserving all
   * other attributes already set inside and outside that range.
   */
  fun applyStyleToRange(
    element: TextElement,
    rawStart: Int,
    rawEnd: Int,
    fontFamilyKey: String? = null,
    isBold: Boolean? = null,
    isItalic: Boolean? = null,
    isUnderline: Boolean? = null,
    isStrikethrough: Boolean? = null,
    colorHex: String? = null,
  ): List<TextStyleSpan> {
    val len = element.text.length
    if (len <= 0) return emptyList()
    val start = min(rawStart, rawEnd).coerceIn(0, len)
    val end = max(rawStart, rawEnd).coerceIn(0, len)
    if (end <= start) return normalizeStyleSpans(element.styleSpans, len, element)
    val nextList = ArrayList<TextStyleSpan>(element.styleSpans.size + 1)
    nextList.addAll(element.styleSpans)
    nextList.add(
      TextStyleSpan(
        start = start,
        end = end,
        fontFamilyKey = fontFamilyKey,
        isBold = isBold,
        isItalic = isItalic,
        isUnderline = isUnderline,
        isStrikethrough = isStrikethrough,
        colorHex = colorHex,
      )
    )
    return normalizeStyleSpans(nextList, len, element)
  }

  fun remapStyleSpansAfterTextEdit(
    spans: List<TextStyleSpan>,
    oldText: String,
    newText: String,
  ): List<TextStyleSpan> {
    if (spans.isEmpty() || oldText == newText) return spans
    val oldLen = oldText.length
    val newLen = newText.length
    if (newLen == 0) return emptyList()

    var prefix = 0
    val minLen = min(oldLen, newLen)
    while (prefix < minLen && oldText[prefix] == newText[prefix]) prefix++
    var suffix = 0
    while (suffix < minLen - prefix &&
      oldText[oldLen - 1 - suffix] == newText[newLen - 1 - suffix]
    ) {
      suffix++
    }
    val oldChangeEnd = oldLen - suffix
    val newChangeEnd = newLen - suffix
    val delta = newLen - oldLen

    val remapped =
      spans.mapNotNull { sp ->
        val s = sp.start.coerceIn(0, oldLen)
        val e = sp.end.coerceIn(0, oldLen)
        if (e <= s) return@mapNotNull null
        val ns =
          when {
            s <= prefix -> s
            s >= oldChangeEnd -> (s + delta).coerceIn(0, newLen)
            else -> prefix.coerceIn(0, newLen)
          }
        val ne =
          when {
            e <= prefix -> e
            e >= oldChangeEnd -> (e + delta).coerceIn(0, newLen)
            else -> newChangeEnd.coerceIn(0, newLen)
          }
        if (ne > ns) sp.copy(start = ns, end = ne) else null
      }
    return normalizeStyleSpans(remapped, newLen)
  }

  fun effectiveFontForSelection(element: TextElement, start: Int, end: Int): String {
    val lo = min(start, end).coerceIn(0, element.text.length)
    val hi = max(start, end).coerceIn(0, element.text.length)
    if (hi <= lo) return element.fontFamilyKey
    return element.styleSpans.lastOrNull { it.end > lo && it.start < hi && it.fontFamilyKey != null }?.fontFamilyKey
      ?: element.fontFamilyKey
  }

  fun effectiveBoldForSelection(element: TextElement, start: Int, end: Int): Boolean {
    val lo = min(start, end).coerceIn(0, element.text.length)
    val hi = max(start, end).coerceIn(0, element.text.length)
    if (hi <= lo) return element.isBold
    return element.styleSpans.lastOrNull { it.end > lo && it.start < hi && it.isBold != null }?.isBold
      ?: element.isBold
  }

  fun effectiveItalicForSelection(element: TextElement, start: Int, end: Int): Boolean {
    val lo = min(start, end).coerceIn(0, element.text.length)
    val hi = max(start, end).coerceIn(0, element.text.length)
    if (hi <= lo) return element.isItalic
    return element.styleSpans.lastOrNull { it.end > lo && it.start < hi && it.isItalic != null }?.isItalic
      ?: element.isItalic
  }

  fun effectiveUnderlineForSelection(element: TextElement, start: Int, end: Int): Boolean {
    val lo = min(start, end).coerceIn(0, element.text.length)
    val hi = max(start, end).coerceIn(0, element.text.length)
    if (hi <= lo) return element.isUnderline
    return element.styleSpans.lastOrNull { it.end > lo && it.start < hi && it.isUnderline != null }?.isUnderline
      ?: element.isUnderline
  }

  fun effectiveStrikethroughForSelection(element: TextElement, start: Int, end: Int): Boolean {
    val lo = min(start, end).coerceIn(0, element.text.length)
    val hi = max(start, end).coerceIn(0, element.text.length)
    if (hi <= lo) return element.isStrikethrough
    return element.styleSpans.lastOrNull { it.end > lo && it.start < hi && it.isStrikethrough != null }?.isStrikethrough
      ?: element.isStrikethrough
  }

  fun effectiveColorForSelection(element: TextElement, start: Int, end: Int): String {
    val lo = min(start, end).coerceIn(0, element.text.length)
    val hi = max(start, end).coerceIn(0, element.text.length)
    if (hi <= lo) return element.colorHex
    return element.styleSpans.lastOrNull { it.end > lo && it.start < hi && it.colorHex != null }?.colorHex
      ?: element.colorHex
  }

  fun hasActiveSpans(element: TextElement): Boolean =
    element.fontSizeSpans.any { sp ->
      val s = sp.start.coerceIn(0, element.text.length)
      val e = sp.end.coerceIn(0, element.text.length)
      e > s && abs(sp.fontSizeSp - element.fontSizeSp) > SIZE_EPSILON
    } || hasActiveStyleSpans(element)

  private fun mapStyleSpansToFormattedText(element: TextElement, formatted: String): List<TextStyleSpan> {
    if (!hasActiveStyleSpans(element) || element.isVertical) return emptyList()
    val raw = element.text
    if (formatted == raw || !(element.isBulletList || element.isNumberedList)) {
      return normalizeStyleSpans(element.styleSpans, formatted.length, element)
    }
    val marker = element.bulletGlyph.ifBlank { "•" }
    val rawLines = raw.split('\n')
    val fmtLines = formatted.split('\n')
    if (rawLines.size != fmtLines.size) {
      return normalizeStyleSpans(element.styleSpans, formatted.length, element)
    }
    var rawOff = 0
    var fmtOff = 0
    val out = mutableListOf<TextStyleSpan>()
    for (i in rawLines.indices) {
      val rLine = rawLines[i]
      val fLine = fmtLines[i]
      val prefixLen =
        if (rLine.isBlank()) 0
        else if (element.isBulletList) (marker.length + 1)
        else ("${i + 1}. ".length)
      val lineStart = rawOff
      val lineEnd = rawOff + rLine.length
      for (sp in element.styleSpans) {
        val os = max(sp.start, lineStart)
        val oe = min(sp.end, lineEnd)
        if (oe > os) {
          val fs = fmtOff + prefixLen + (os - lineStart)
          val fe = fmtOff + prefixLen + (oe - lineStart)
          if (fe > fs) {
            out.add(sp.copy(start = fs.coerceIn(0, formatted.length), end = fe.coerceIn(0, formatted.length)))
          }
        }
      }
      rawOff += rLine.length + 1
      fmtOff += fLine.length + 1
    }
    return normalizeStyleSpans(out, formatted.length, element)
  }

  /**
   * Maps spans from raw `element.text` indices into `element.formattedDisplayText()` indices.
   * Handles uppercase (preserving length for ASCII; guarded for Bangla/Unicode), bullet/numbered lists.
   */
  fun mapSpansToFormattedText(element: TextElement, formatted: String): List<TextSizeSpan> {
    if (element.fontSizeSpans.isEmpty() || element.isVertical) return emptyList()
    val raw = element.text
    if (formatted == raw) {
      return normalize(element.fontSizeSpans, formatted.length, element.fontSizeSp)
    }
    val hasListPrefix = element.isBulletList || element.isNumberedList
    if (!hasListPrefix) {
      return normalize(element.fontSizeSpans, formatted.length, element.fontSizeSp)
    }
    val marker = element.bulletGlyph.ifBlank { "•" }
    val rawLines = raw.split('\n')
    val fmtLines = formatted.split('\n')
    if (rawLines.size != fmtLines.size) {
      return normalize(element.fontSizeSpans, formatted.length, element.fontSizeSp)
    }
    var rawOff = 0
    var fmtOff = 0
    val out = mutableListOf<TextSizeSpan>()
    for (i in rawLines.indices) {
      val rLine = rawLines[i]
      val fLine = fmtLines[i]
      val prefixLen =
        if (rLine.isBlank()) 0
        else if (element.isBulletList) (marker.length + 1)
        else ("${i + 1}. ".length)
      val lineStart = rawOff
      val lineEnd = rawOff + rLine.length
      for (sp in element.fontSizeSpans) {
        val os = max(sp.start, lineStart)
        val oe = min(sp.end, lineEnd)
        if (oe > os) {
          val fs = fmtOff + prefixLen + (os - lineStart)
          val fe = fmtOff + prefixLen + (oe - lineStart)
          if (fe > fs) out.add(TextSizeSpan(fs.coerceIn(0, formatted.length), fe.coerceIn(0, formatted.length), sp.fontSizeSp))
        }
      }
      rawOff += rLine.length + 1
      fmtOff += fLine.length + 1
    }
    return normalize(out, formatted.length, element.fontSizeSp)
  }

  /**
   * Computes non-overlapping per-line pixel heights for multiline Point Text using Android
   * [android.text.StaticLayout] so inline canvas editing matches canvas rendering and export.
   */
  data class ParagraphLineHeight(
    val start: Int,
    val end: Int,
    val heightPx: Float,
  )

  fun computeMultilinePointLineHeights(
    rawText: String,
    element: TextElement,
    scale: Float,
    posScale: Float,
    context: Context,
  ): List<ParagraphLineHeight> {
    if (rawText.isEmpty()) return emptyList()
    val elForText = if (element.text == rawText) element else element.copy(text = rawText)
    val spannable = toSpannable(rawText, elForText, scale, posScale, context)
    val baseTf = StudioFonts.resolveAndroidTypeface(context, element.fontFamilyKey)
    val tfStyle =
      when {
        element.isBold && element.isItalic -> Typeface.BOLD_ITALIC
        element.isBold -> Typeface.BOLD
        element.isItalic -> Typeface.ITALIC
        else -> Typeface.NORMAL
      }
    val textPx = (element.fontSizeSp * scale * posScale).coerceAtLeast(3f)
    val safeLetterSpacingEm = TextEffectHelper.safeLetterSpacingEm(rawText, element.letterSpacingEm)
    val openTypeFeatures = TextEffectHelper.fontFeatureSettings(element.kerningEnabled, element.ligaturesEnabled)
    val measurePaint =
      TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textSize = textPx
        typeface = Typeface.create(baseTf, tfStyle)
        letterSpacing = safeLetterSpacingEm
        fontFeatureSettings = openTypeFeatures
        isLinearText = true
        isSubpixelText = true
      }
    val layoutW =
      max(
        element.width * scale,
        android.text.StaticLayout.getDesiredWidth(spannable, measurePaint) + 8f,
      ).toInt().coerceAtLeast(16)
    val sl =
      android.text.StaticLayout.Builder.obtain(spannable, 0, spannable.length, measurePaint, layoutW)
        .setAlignment(android.text.Layout.Alignment.ALIGN_NORMAL)
        .setLineSpacing(0f, element.lineHeightMultiplier)
        .setIncludePad(false)
        .build()

    val out = ArrayList<ParagraphLineHeight>(sl.lineCount)
    var prevEnd = 0
    for (i in 0 until sl.lineCount) {
      val s = sl.getLineStart(i).coerceIn(prevEnd, rawText.length)
      val e = sl.getLineEnd(i).coerceIn(s, rawText.length)
      if (e > s) {
        val h = (sl.getLineBottom(i) - sl.getLineTop(i)).toFloat().coerceAtLeast(3f)
        out.add(ParagraphLineHeight(s, e, h))
        prevEnd = e
      }
    }
    return out
  }

  /**
   * Computes non-overlapping per-paragraph effective line heights (in px) when `fontSizeSpans`
   * change the size of specific lines inside Compose `Text` / `BasicTextField`.
   */
  fun computeMixedSizeParagraphLineHeights(
    displayText: String,
    mappedSizes: List<TextSizeSpan>,
    baseFontSizeSp: Float,
    lineHeightMultiplier: Float,
    scale: Float,
  ): List<ParagraphLineHeight> {
    if (mappedSizes.isEmpty() || !displayText.contains('\n')) return emptyList()
    val len = displayText.length
    val out = mutableListOf<ParagraphLineHeight>()
    var pStart = 0
    while (pStart < len) {
      val nl = displayText.indexOf('\n', pStart)
      val contentEnd = if (nl >= 0) nl else len
      val pEnd = if (nl >= 0) nl + 1 else len
      if (pEnd > pStart && contentEnd > pStart) {
        var hasLargerOrDifferent = false
        var maxLineSize = 0f
        var coveredChars = 0
        for (sp in mappedSizes) {
          val os = max(sp.start, pStart)
          val oe = min(sp.end, contentEnd)
          if (oe > os) {
            hasLargerOrDifferent = true
            if (sp.fontSizeSp > maxLineSize) maxLineSize = sp.fontSizeSp
            coveredChars += (oe - os)
          }
        }
        if (hasLargerOrDifferent) {
          if (coveredChars < (contentEnd - pStart) && baseFontSizeSp > maxLineSize) {
            maxLineSize = baseFontSizeSp
          }
          if (maxLineSize > 0f && abs(maxLineSize - baseFontSizeSp) > SIZE_EPSILON) {
            val hPx = (maxLineSize * lineHeightMultiplier * scale).coerceAtLeast(3f)
            out.add(ParagraphLineHeight(pStart, pEnd, hPx))
          }
        }
      }
      pStart = pEnd
    }
    return out
  }

  /** Builds a Compose [AnnotatedString] with per-range font sizes and rich character styles. */
  fun toAnnotatedString(
    displayText: String,
    element: TextElement,
    density: Density,
    scale: Float,
    posScale: Float,
    context: Context? = null,
  ): AnnotatedString {
    val mappedSizes = mapSpansToFormattedText(element, displayText)
    val mappedStyles = mapStyleSpansToFormattedText(element, displayText)
    if (mappedSizes.isEmpty() && mappedStyles.isEmpty()) return AnnotatedString(displayText)
    val mixedParagraphHeights =
      computeMixedSizeParagraphLineHeights(
        displayText = displayText,
        mappedSizes = mappedSizes,
        baseFontSizeSp = element.fontSizeSp,
        lineHeightMultiplier = element.lineHeightMultiplier,
        scale = scale,
      )
    return buildAnnotatedString {
      append(displayText)
      for (p in mixedParagraphHeights) {
        addStyle(
          style =
            androidx.compose.ui.text.ParagraphStyle(
              lineHeight = with(density) { p.heightPx.toSp() },
              lineHeightStyle =
                androidx.compose.ui.text.style.LineHeightStyle(
                  alignment = androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center,
                  trim = androidx.compose.ui.text.style.LineHeightStyle.Trim.Both,
                ),
            ),
          start = p.start,
          end = p.end,
        )
      }
      for (sp in mappedSizes) {
        val px = (sp.fontSizeSp * scale * posScale).coerceAtLeast(3f)
        val unitSp = with(density) { px.toSp() }
        addStyle(
          style = SpanStyle(fontSize = unitSp),
          start = sp.start.coerceIn(0, displayText.length),
          end = sp.end.coerceIn(0, displayText.length),
        )
      }
      for (sp in mappedStyles) {
        val s = sp.start.coerceIn(0, displayText.length)
        val e = sp.end.coerceIn(0, displayText.length)
        if (e <= s) continue
        val resolvedFont =
          if (sp.fontFamilyKey != null && context != null) {
            StudioFonts.resolveComposeFontFamily(context, sp.fontFamilyKey)
          } else null
        val effU = sp.isUnderline ?: element.isUnderline
        val effSt = sp.isStrikethrough ?: element.isStrikethrough
        val decoration =
          when {
            sp.isUnderline == null && sp.isStrikethrough == null -> null
            effU && effSt -> TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))
            effU -> TextDecoration.Underline
            effSt -> TextDecoration.LineThrough
            else -> TextDecoration.None
          }
        val fgColor =
          sp.colorHex?.let { parseHexColor(it, parseHexColor(element.colorHex, androidx.compose.ui.graphics.Color(0xFF0F172A))) }
            ?: androidx.compose.ui.graphics.Color.Unspecified
        addStyle(
          style =
            SpanStyle(
              fontFamily = resolvedFont,
              fontWeight = sp.isBold?.let { if (it) FontWeight.Bold else FontWeight.Normal },
              fontStyle = sp.isItalic?.let { if (it) FontStyle.Italic else FontStyle.Normal },
              textDecoration = decoration,
              color = fgColor,
            ),
          start = s,
          end = e,
        )
      }
    }
  }

  /** Builds an Android [SpannableString] with per-range size and rich style spans for StaticLayout & export. */
  fun toSpannable(
    displayText: String,
    element: TextElement,
    scale: Float,
    posScale: Float,
    context: Context? = null,
  ): SpannableString {
    val spannable = SpannableString(displayText)
    val mappedSizes = mapSpansToFormattedText(element, displayText)
    for (sp in mappedSizes) {
      val s = sp.start.coerceIn(0, displayText.length)
      val e = sp.end.coerceIn(0, displayText.length)
      if (e > s) {
        val px = (sp.fontSizeSp * scale * posScale).roundToInt().coerceAtLeast(3)
        spannable.setSpan(AbsoluteSizeSpan(px, false), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }
    }
    val mappedStyles = mapStyleSpansToFormattedText(element, displayText)
    for (sp in mappedStyles) {
      val s = sp.start.coerceIn(0, displayText.length)
      val e = sp.end.coerceIn(0, displayText.length)
      if (e <= s) continue
      val styleIntOverride =
        if (sp.isBold != null || sp.isItalic != null) {
          val b = sp.isBold ?: element.isBold
          val it = sp.isItalic ?: element.isItalic
          when {
            b && it -> Typeface.BOLD_ITALIC
            b -> Typeface.BOLD
            it -> Typeface.ITALIC
            else -> Typeface.NORMAL
          }
        } else null
      if (sp.fontFamilyKey != null && context != null) {
        val tf = StudioFonts.resolveAndroidTypeface(context, sp.fontFamilyKey)
        spannable.setSpan(CustomTypefaceSpan(tf, styleIntOverride), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      } else if (styleIntOverride != null) {
        spannable.setSpan(OverrideStyleSpan(styleIntOverride), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }
      if (sp.isUnderline != null || sp.isStrikethrough != null) {
        spannable.setSpan(
          OverrideDecorationSpan(sp.isUnderline, sp.isStrikethrough),
          s,
          e,
          Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
      }
      sp.colorHex?.let { hex ->
        val c =
          runCatching { android.graphics.Color.parseColor(hex) }
            .getOrDefault(android.graphics.Color.BLACK)
        spannable.setSpan(ForegroundColorSpan(c), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }
    }
    return spannable
  }

  /** Extracts the largest effective font size on the text (useful for fallback metrics). */
  fun maxFontSizeSp(element: TextElement): Float {
    var maxSz = element.fontSizeSp
    for (sp in element.fontSizeSpans) {
      if (sp.fontSizeSp > maxSz) maxSz = sp.fontSizeSp
    }
    return maxSz
  }
}
