package com.example.ui.editor

import android.graphics.Color as AndroidColor
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Colorize
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.example.model.CanvasElement
import com.example.model.ClipGroupElement
import com.example.model.DrawStrokeElement
import com.example.model.ImageElement
import com.example.model.ShapeElement
import com.example.model.TableElement
import com.example.model.TextElement
import com.example.model.VectorIconElement
import com.example.model.VectorPathElement
import androidx.compose.runtime.LaunchedEffect
import com.example.model.GradientHelper
import com.example.model.parseHexColor
import com.example.ui.theme.GradientCategory
import com.example.ui.theme.StudioGradientLibrary
import com.example.ui.theme.StudioSwatchHexes
import com.example.ui.theme.TealAccent
import com.example.ui.theme.TealContainerLight
import com.example.ui.theme.TealOnContainerLight
import com.example.ui.theme.TealPrimary
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

private enum class ColorPickerViewMode {
  QUICK_STRIP,
  FULL_PALETTE,
  CUSTOM_PICKER,
}

private data class GradientStyleOption(
  val id: String,
  val label: String,
  val angleDeg: Float,
  val isRadial: Boolean,
)

private val GradientStyleOptions =
  listOf(
    GradientStyleOption("horiz", "Linear 0°", 0f, false),
    GradientStyleOption("vert", "Linear 90°", 90f, false),
    GradientStyleOption("diag1", "Diag 135°", 135f, false),
    GradientStyleOption("diag2", "Diag 225°", 225f, false),
    GradientStyleOption("radial", "Radial", 0f, true),
  )

@Composable
fun ColorAndGradientSheet(
  primary: CanvasElement,
  onSelectSolidHex: (String) -> Unit,
  onSelectGradient: (startHex: String?, endHex: String?, angleDeg: Float?, stopsHex: List<String>, isRadial: Boolean) -> Unit,
  onPickEyedropper: (() -> Unit)? = null,
  isEyedropperActive: Boolean = false,
) {
  val supportsGradient =
    primary is TextElement ||
      primary is ShapeElement ||
      primary is VectorPathElement ||
      primary is VectorIconElement ||
      primary is DrawStrokeElement

  val currentHex =
    when (primary) {
      is TextElement -> primary.colorHex
      is ShapeElement -> primary.fillColorHex
      is VectorPathElement -> primary.fillColorHex ?: primary.strokeColorHex
      is VectorIconElement -> primary.fillColorHex
      is ImageElement -> primary.borderColorHex
      is DrawStrokeElement -> primary.colorHex
      is TableElement -> primary.fillColorHex
      is ClipGroupElement -> primary.maskStrokeColorHex ?: "#0F172A"
    }

  val currentStops: List<String> =
    when (primary) {
      is ShapeElement ->
        GradientHelper.resolveStops(primary.fillColorHex, primary.gradientHexEnd, primary.gradientStopsHex, primary.gradientStops)
          ?.map { it.colorHex }
          ?: if (GradientHelper.isFreeType(primary.gradientType) && primary.gradientPoints.isNotEmpty()) {
            primary.gradientPoints.map { it.colorHex }
          } else emptyList()
      is VectorPathElement ->
        GradientHelper.resolveStops(primary.fillColorHex, primary.gradientHexEnd, primary.gradientStopsHex, primary.gradientStops)
          ?.map { it.colorHex }
          ?: if (GradientHelper.isFreeType(primary.gradientType) && primary.gradientPoints.isNotEmpty()) {
            primary.gradientPoints.map { it.colorHex }
          } else emptyList()
      is VectorIconElement ->
        GradientHelper.resolveStops(primary.fillColorHex, primary.gradientHexEnd, primary.gradientStopsHex, primary.gradientStops)
          ?.map { it.colorHex }
          ?: if (GradientHelper.isFreeType(primary.gradientType) && primary.gradientPoints.isNotEmpty()) {
            primary.gradientPoints.map { it.colorHex }
          } else emptyList()
      is TextElement ->
        GradientHelper.resolveStops(primary.colorHex, primary.gradientHexEnd, primary.gradientStopsHex, primary.gradientStops)
          ?.map { it.colorHex }
          ?: if (GradientHelper.isFreeType(primary.gradientType) && primary.gradientPoints.isNotEmpty()) {
            primary.gradientPoints.map { it.colorHex }
          } else emptyList()
      is DrawStrokeElement ->
        GradientHelper.resolveStops(primary.colorHex, primary.gradientHexEnd, primary.gradientStopsHex, primary.gradientStops)
          ?.map { it.colorHex }
          ?: if (GradientHelper.isFreeType(primary.gradientType) && primary.gradientPoints.isNotEmpty()) {
            primary.gradientPoints.map { it.colorHex }
          } else emptyList()
      else -> emptyList()
    }

  val currentAngle =
    when (primary) {
      is ShapeElement -> primary.gradientAngleDeg
      is VectorPathElement -> primary.gradientAngleDeg
      is VectorIconElement -> primary.gradientAngleDeg
      is TextElement -> primary.gradientAngleDeg
      is DrawStrokeElement -> primary.gradientAngleDeg
      else -> 135f
    }

  val currentRadial =
    when (primary) {
      is ShapeElement -> primary.isRadialGradient
      is VectorPathElement -> primary.isRadialGradient
      is VectorIconElement -> primary.isRadialGradient
      is TextElement -> primary.isRadialGradient
      is DrawStrokeElement -> primary.isRadialGradient
      else -> false
    }

  var viewMode by remember(primary.id) { mutableStateOf(ColorPickerViewMode.QUICK_STRIP) }
  var customTab by remember(primary.id) {
    mutableIntStateOf(if (supportsGradient && currentStops.size >= 2) 1 else 0)
  }
  var selectedCategory by remember { mutableStateOf(GradientCategory.ALL) }

  when (viewMode) {
    ColorPickerViewMode.QUICK_STRIP -> {
      QuickColorStripView(
        pickerKey = primary.id,
        currentHex = currentHex,
        currentStops = currentStops,
        supportsGradient = supportsGradient,
        onSelectSolidHex = onSelectSolidHex,
        onSelectGradient = onSelectGradient,
        onOpenCustomColor = {
          customTab = 0
          viewMode = ColorPickerViewMode.CUSTOM_PICKER
        },
        onOpenCustomGradient = {
          customTab = 1
          viewMode = ColorPickerViewMode.CUSTOM_PICKER
        },
        onExpandPalette = { viewMode = ColorPickerViewMode.FULL_PALETTE },
        onPickEyedropper = onPickEyedropper,
        isEyedropperActive = isEyedropperActive,
      )
    }

    ColorPickerViewMode.FULL_PALETTE -> {
      FullColorAndGradientPaletteView(
        currentHex = currentHex,
        currentStops = currentStops,
        supportsGradient = supportsGradient,
        selectedCategory = selectedCategory,
        onCategoryChange = { selectedCategory = it },
        onSelectSolidHex = onSelectSolidHex,
        onSelectGradient = onSelectGradient,
        onOpenCustomPicker = { tab ->
          customTab = tab
          viewMode = ColorPickerViewMode.CUSTOM_PICKER
        },
        onBack = { viewMode = ColorPickerViewMode.QUICK_STRIP },
      )
    }

    ColorPickerViewMode.CUSTOM_PICKER -> {
      CustomColorAndGradientPickerView(
        initialSolidHex = if (currentHex == "#00000000") "#4F46E5" else currentHex,
        initialStopsHex =
          if (currentStops.size >= 2) currentStops
          else listOf(if (currentHex == "#00000000") "#4F46E5" else currentHex, "#FB7185"),
        initialAngleDeg = currentAngle,
        initialIsRadial = currentRadial,
        supportsGradient = supportsGradient,
        activeTab = customTab,
        onTabChange = { customTab = it },
        onApplySolid = onSelectSolidHex,
        onApplyGradient = { stops, angle, isRadial ->
          onSelectGradient(
            stops.firstOrNull(),
            stops.lastOrNull(),
            angle,
            stops,
            isRadial,
          )
        },
        onBack = { viewMode = ColorPickerViewMode.QUICK_STRIP },
        onPickEyedropper = onPickEyedropper,
        isEyedropperActive = isEyedropperActive,
      )
    }
  }
}

@Composable
fun SolidColorPickerSheet(
  key: String,
  currentHex: String,
  onSelectSolidHex: (String) -> Unit,
  onPickEyedropper: (() -> Unit)? = null,
  isEyedropperActive: Boolean = false,
) {
  var viewMode by remember(key) { mutableStateOf(ColorPickerViewMode.QUICK_STRIP) }
  var selectedCategory by remember { mutableStateOf(GradientCategory.ALL) }

  when (viewMode) {
    ColorPickerViewMode.QUICK_STRIP -> {
      QuickColorStripView(
        pickerKey = key,
        currentHex = currentHex,
        currentStops = emptyList(),
        supportsGradient = false,
        onSelectSolidHex = onSelectSolidHex,
        onSelectGradient = { _, _, _, _, _ -> },
        onOpenCustomColor = { viewMode = ColorPickerViewMode.CUSTOM_PICKER },
        onOpenCustomGradient = { viewMode = ColorPickerViewMode.CUSTOM_PICKER },
        onExpandPalette = { viewMode = ColorPickerViewMode.FULL_PALETTE },
        onPickEyedropper = onPickEyedropper,
        isEyedropperActive = isEyedropperActive,
      )
    }

    ColorPickerViewMode.FULL_PALETTE -> {
      FullColorAndGradientPaletteView(
        currentHex = currentHex,
        currentStops = emptyList(),
        supportsGradient = false,
        selectedCategory = selectedCategory,
        onCategoryChange = { selectedCategory = it },
        onSelectSolidHex = onSelectSolidHex,
        onSelectGradient = { _, _, _, _, _ -> },
        onOpenCustomPicker = { viewMode = ColorPickerViewMode.CUSTOM_PICKER },
        onBack = { viewMode = ColorPickerViewMode.QUICK_STRIP },
      )
    }

    ColorPickerViewMode.CUSTOM_PICKER -> {
      CustomColorAndGradientPickerView(
        initialSolidHex = if (currentHex == "#00000000") "#000000" else currentHex,
        initialStopsHex = listOf("#000000", "#4F46E5"),
        initialAngleDeg = 0f,
        initialIsRadial = false,
        supportsGradient = false,
        activeTab = 0,
        onTabChange = {},
        onApplySolid = onSelectSolidHex,
        onApplyGradient = { _, _, _ -> },
        onBack = { viewMode = ColorPickerViewMode.QUICK_STRIP },
        onPickEyedropper = onPickEyedropper,
        isEyedropperActive = isEyedropperActive,
      )
    }
  }
}

// Folder-style color panel design tokens matching the approved HTML reference
private val FolderPaneBg = Color(0xFFFFFFFF)
private val FolderInactiveTabBg = Color(0xFFE9EAE2)
private val FolderInactiveTabText = Color(0xFF88887C)
private val FolderActiveTabText = Color(0xFF3B3B32)
private val FolderBorder = Color(0xFFD5D6CA)
private val FolderActiveAmber = Color(0xFFE8B50E)
private val FolderThumbBorder = Color(0xFF555555)
private val FolderHexBorder = Color(0xFFDDDDDD)
private val FolderPreviewBorder = Color(0xFF999999)
private val FolderHexRegex = Regex("^#?([0-9A-Fa-f]{6})([0-9A-Fa-f]{2})?$")

// Illustrator default solid swatches (excluding registration mark, 3 gradients, pattern row, and folder icons)
private val FolderSolidSwatches =
  listOf(
    // Row 1 (after No Color & Registration mark)
    "#FFFFFF", "#000000", "#ED1D24", "#FFF100", "#00A552", "#00ADEE", "#2F3191", "#EC038A",
    "#BE1E2D", "#EF3F36", "#F0592B", "#F69322", "#FBAF43",
    // Row 2
    "#F5ED3A", "#D5DE2C", "#8BC543", "#36B34C", "#0A9345", "#046739", "#28B574", "#13A79D",
    "#25AAE0", "#1075BA", "#29388F", "#262260", "#662D8F", "#91288E", "#9E1F61",
    // Row 3 (solid colors only; 3 gradients removed)
    "#D91C5B", "#ED247A", "#C1B49B", "#9B8579", "#716558", "#594941", "#C3996C", "#A87B50",
    "#8A5D3C", "#754B29", "#5F3814", "#3B2213",
  )

// Grayscale ramp (black to white)
private val FolderGrayscaleSwatches =
  listOf(
    "#000000", "#39393B", "#6C6E70", "#808284", "#929597",
    "#A6A9AB", "#BCBEBF", "#D0D2D3", "#E6E7E7", "#F2F3F3",
  )

// Bottom accent row
private val FolderAccentSwatches =
  listOf("#ED1D24", "#F16423", "#FFDC24", "#0BA04C", "#214098", "#7E3F97")

private const val NO_COLOR_TOKEN = "__NO_COLOR__"

@Composable
private fun QuickColorStripView(
  pickerKey: String = "",
  currentHex: String,
  currentStops: List<String>,
  @Suppress("UNUSED_PARAMETER") supportsGradient: Boolean,
  onSelectSolidHex: (String) -> Unit,
  @Suppress("UNUSED_PARAMETER") onSelectGradient: (String?, String?, Float?, List<String>, Boolean) -> Unit,
  @Suppress("UNUSED_PARAMETER") onOpenCustomColor: () -> Unit,
  @Suppress("UNUSED_PARAMETER") onOpenCustomGradient: () -> Unit,
  @Suppress("UNUSED_PARAMETER") onExpandPalette: () -> Unit,
  onPickEyedropper: (() -> Unit)? = null,
  isEyedropperActive: Boolean = false,
) {
  var selectedTab by remember(pickerKey) { mutableIntStateOf(0) } // 0 = All Swatches, 1 = HEX / Alpha

  val initialHsv = remember(pickerKey) {
    val safeHex = if (currentHex.equals("#00000000", ignoreCase = true)) "#FFFFFF" else currentHex
    hexToHsvAlpha(safeHex)
  }
  var hue by remember(pickerKey) { mutableFloatStateOf(initialHsv.hue) }
  var sat by remember(pickerKey) { mutableFloatStateOf(initialHsv.sat) }
  var value by remember(pickerKey) { mutableFloatStateOf(initialHsv.value) }
  var alpha by remember(pickerKey) { mutableFloatStateOf(if (currentHex.equals("#00000000", ignoreCase = true)) 0f else initialHsv.alpha) }
  var hexField by remember(pickerKey) {
    mutableStateOf(hsvAlphaToHex(initialHsv.hue, initialHsv.sat, initialHsv.value, alpha).uppercase())
  }
  var lastEmittedHex by remember(pickerKey) { mutableStateOf("") }
  var isPickerDragging by remember(pickerKey) { mutableStateOf(false) }
  val recentEmittedHexes = remember(pickerKey) { ArrayDeque<String>(24) }

  LaunchedEffect(currentHex, isPickerDragging) {
    if (isPickerDragging) return@LaunchedEffect
    val normalizedCurrent = currentHex.uppercase()
    if (normalizedCurrent != lastEmittedHex && !recentEmittedHexes.contains(normalizedCurrent)) {
      recentEmittedHexes.clear()
      if (normalizedCurrent == "#00000000") {
        alpha = 0f
        hexField = hsvAlphaToHex(hue, sat, value, 0f).uppercase()
      } else {
        val parsed = hexToHsvAlpha(currentHex)
        if (parsed.sat > 0.02f && parsed.value > 0.02f) {
          hue = parsed.hue
        }
        sat = parsed.sat
        value = parsed.value
        alpha = parsed.alpha
        hexField = hsvAlphaToHex(hue, parsed.sat, parsed.value, parsed.alpha).uppercase()
      }
    }
  }

  fun emitColor(newH: Float, newS: Float, newV: Float, newA: Float, updateHexText: Boolean = true) {
    val clampedH = newH.coerceIn(0f, 360f)
    val clampedS = newS.coerceIn(0f, 1f)
    val clampedV = newV.coerceIn(0f, 1f)
    val clampedA = newA.coerceIn(0f, 1f)
    hue = clampedH
    sat = clampedS
    value = clampedV
    alpha = clampedA
    val hex = hsvAlphaToHex(clampedH, clampedS, clampedV, clampedA).uppercase()
    if (updateHexText) {
      hexField = hex
    }
    if (recentEmittedHexes.size >= 24) recentEmittedHexes.removeFirst()
    recentEmittedHexes.addLast(hex)
    lastEmittedHex = hex
    onSelectSolidHex(hex)
  }

  val isTransparent = currentHex.equals("#00000000", ignoreCase = true) && currentStops.isEmpty()

  Column(
    modifier =
      Modifier.fillMaxWidth()
        .padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 12.dp),
  ) {
    // Top folder-style tab bar: selected tab rises in front and joins seamlessly into the pane below
    Row(
      modifier = Modifier.fillMaxWidth().zIndex(2f),
      verticalAlignment = Alignment.Bottom,
    ) {
      FolderColorTab(
        label = "All Swatches",
        icon = Icons.Rounded.ExpandMore,
        isSelected = selectedTab == 0,
        testTag = "color_folder_tab_swatches",
        onClick = { selectedTab = 0 },
        modifier = Modifier.weight(1f).zIndex(if (selectedTab == 0) 2f else 0f),
      )
      FolderColorTab(
        label = "HEX / Alpha",
        icon = Icons.Rounded.Palette,
        isSelected = selectedTab == 1,
        testTag = "color_folder_tab_hex",
        onClick = { selectedTab = 1 },
        modifier = Modifier.weight(1f).zIndex(if (selectedTab == 1) 2f else 0f),
      )
    }

    // Folder pane connected below the selected tab (tabs stay pinned while swatches scroll)
    val paneShape = RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp)
    Box(
      modifier =
        Modifier.fillMaxWidth()
          .zIndex(1f)
          .heightIn(min = 212.dp, max = 250.dp)
          .background(FolderPaneBg, paneShape)
          .border(1.dp, FolderBorder, paneShape)
          .padding(10.dp),
    ) {
      if (selectedTab == 0) {
        val solidGridItems = remember { listOf(NO_COLOR_TOKEN) + FolderSolidSwatches }
        val solidGridRows = remember(solidGridItems) { solidGridItems.chunked(7) }
        val selectSwatch: (String) -> Unit = { hex ->
          val parsed = hexToHsvAlpha(hex)
          if (parsed.sat > 0.02f && parsed.value > 0.02f) {
            hue = parsed.hue
          }
          sat = parsed.sat
          value = parsed.value
          alpha = 1f
          hexField = hex.uppercase()
          lastEmittedHex = hex.uppercase()
          onSelectSolidHex(hex)
        }

        // Tab 1: All Swatches — Eyedropper alone on top row, followed by No Color + solid swatches + grayscale + bottom row
        Column(
          modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          // Top row: Eyedropper button only in top-left corner
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Box(
              modifier =
                Modifier.weight(1f)
                  .aspectRatio(4f / 3f)
                  .clip(RoundedCornerShape(8.dp))
                  .background(
                    when {
                      isEyedropperActive -> FolderActiveAmber
                      onPickEyedropper != null -> Color(0xFFFFF8E1)
                      else -> Color(0xFFF3F2EE)
                    }
                  )
                  .border(
                    width = if (isEyedropperActive) 2.dp else 1.dp,
                    color =
                      when {
                        isEyedropperActive -> FolderActiveTabText
                        onPickEyedropper != null -> FolderActiveAmber
                        else -> Color(0xFFE6E6DA)
                      },
                    shape = RoundedCornerShape(8.dp),
                  )
                  .clickable(enabled = onPickEyedropper != null) { onPickEyedropper?.invoke() }
                  .semantics {
                    contentDescription = if (isEyedropperActive) "Eyedropper active" else "Eyedropper"
                  }
                  .testTag("color_panel_eyedropper_swatch_btn"),
              contentAlignment = Alignment.Center,
            ) {
              Icon(
                imageVector = Icons.Rounded.Colorize,
                contentDescription = null,
                tint = if (isEyedropperActive) Color.White else FolderActiveTabText,
                modifier = Modifier.size(16.dp),
              )
            }
            repeat(6) {
              Spacer(Modifier.weight(1f))
            }
          }

          Spacer(Modifier.height(2.dp))

          // Solid swatches starting with No Color (no eyedropper, no gradients, no patterns)
          solidGridRows.forEach { rowItems ->
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(6.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              rowItems.forEach { token ->
                if (token == NO_COLOR_TOKEN) {
                  FolderNoColorSwatchCell(
                    selected = isTransparent,
                    onClick = {
                      alpha = 0f
                      hexField = hsvAlphaToHex(hue, sat, value, 0f).uppercase()
                      lastEmittedHex = "#00000000"
                      onSelectSolidHex("#00000000")
                    },
                    modifier = Modifier.weight(1f),
                  )
                } else {
                  val isSel = currentStops.isEmpty() && token.equals(currentHex, ignoreCase = true)
                  FolderSwatchCell(
                    color = parseHexColor(token),
                    hexLabel = token,
                    selected = isSel,
                    onClick = { selectSwatch(token) },
                    modifier = Modifier.weight(1f),
                  )
                }
              }
              repeat(7 - rowItems.size) {
                Spacer(Modifier.weight(1f))
              }
            }
          }

          Spacer(Modifier.height(4.dp))

          // Black-to-white grayscale ramp
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            FolderGrayscaleSwatches.forEach { hex ->
              val isSel = currentStops.isEmpty() && hex.equals(currentHex, ignoreCase = true)
              Box(
                modifier =
                  Modifier.weight(1f)
                    .height(26.dp)
                    .then(
                      if (isSel) {
                        Modifier.border(2.5.dp, FolderActiveAmber, RoundedCornerShape(6.dp))
                          .padding(2.5.dp)
                      } else {
                        Modifier
                      }
                    )
                    .clip(RoundedCornerShape(if (isSel) 4.dp else 5.dp))
                    .background(parseHexColor(hex))
                    .border(1.dp, Color(0xFFE6E6DA), RoundedCornerShape(if (isSel) 4.dp else 5.dp))
                    .clickable { selectSwatch(hex) }
                    .semantics { contentDescription = hex },
              )
            }
          }

          Spacer(Modifier.height(4.dp))

          // Bottom accent row (6 colors)
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            FolderAccentSwatches.forEach { hex ->
              val isSel = currentStops.isEmpty() && hex.equals(currentHex, ignoreCase = true)
              FolderSwatchCell(
                color = parseHexColor(hex),
                hexLabel = hex,
                selected = isSel,
                onClick = { selectSwatch(hex) },
                modifier = Modifier.weight(1f),
              )
            }
            Spacer(Modifier.weight(1f))
          }
        }
      } else {
        // Tab 2: HEX / Alpha (SV color box, Hue slider, Alpha slider, HEX code input + preview)
        val liveColor = Color.hsv(hue.coerceIn(0f, 360f), sat.coerceIn(0f, 1f), value.coerceIn(0f, 1f), alpha.coerceIn(0f, 1f))
        Column(
          modifier = Modifier.fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
          SatValGradientBox(
            hue = hue,
            saturation = sat,
            value = value,
            onChange = { s, v -> emitColor(hue, s, v, alpha) },
            onDragStateChange = { dragging -> isPickerDragging = dragging },
            folderStyle = true,
            modifier = Modifier.fillMaxWidth().height(84.dp),
          )

          HueRainbowBar(
            hue = hue,
            onChange = { h -> emitColor(h, sat, value, alpha) },
            onDragStateChange = { dragging -> isPickerDragging = dragging },
            folderStyle = true,
            modifier = Modifier.fillMaxWidth().height(28.dp),
          )

          AlphaSliderBar(
            hue = hue,
            sat = sat,
            value = value,
            alpha = alpha,
            onChange = { a -> emitColor(hue, sat, value, a) },
            onDragStateChange = { dragging -> isPickerDragging = dragging },
            folderStyle = true,
            modifier = Modifier.fillMaxWidth().height(28.dp),
          )

          Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Box(
              modifier =
                Modifier.weight(1f)
                  .clip(RoundedCornerShape(8.dp))
                  .border(1.dp, FolderHexBorder, RoundedCornerShape(8.dp))
                  .background(FolderPaneBg)
                  .padding(horizontal = 10.dp, vertical = 9.dp),
            ) {
              BasicTextField(
                value = hexField,
                onValueChange = { raw ->
                  val filtered =
                    raw.uppercase().filter { ch ->
                      ch == '#' || ch in '0'..'9' || ch in 'A'..'F'
                    }.take(9)
                  hexField = filtered
                  val normalized = if (filtered.startsWith("#")) filtered else "#$filtered"
                  if (FolderHexRegex.matches(normalized)) {
                    val parsed = hexToHsvAlpha(normalized)
                    emitColor(parsed.hue, parsed.sat, parsed.value, parsed.alpha, updateHexText = false)
                  }
                },
                singleLine = true,
                textStyle =
                  TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    color = FolderActiveTabText,
                  ),
                cursorBrush = SolidColor(FolderActiveTabText),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                modifier =
                  Modifier.fillMaxWidth()
                    .semantics { contentDescription = "Hex code" }
                    .testTag("color_hex_input"),
              )
            }

            Text(
              text = "${(alpha.coerceIn(0f, 1f) * 100f).roundToInt()}%",
              style =
                TextStyle(
                  fontFamily = FontFamily.Monospace,
                  fontSize = 13.sp,
                  fontWeight = FontWeight.Medium,
                  color = FolderActiveTabText,
                ),
            )

            // Live color preview swatch with checkerboard behind transparent colors
            Box(
              modifier =
                Modifier.size(36.dp)
                  .clip(RoundedCornerShape(8.dp))
                  .drawBehind {
                    val cell = 6.dp.toPx()
                    var y = 0f
                    var row = 0
                    while (y < size.height) {
                      var x = 0f
                      var col = 0
                      while (x < size.width) {
                        drawRect(
                          color = if ((row + col) % 2 == 0) Color(0xFFCCCCCC) else Color.White,
                          topLeft = Offset(x, y),
                          size = Size(cell, cell),
                        )
                        x += cell
                        col++
                      }
                      y += cell
                      row++
                    }
                    drawRect(color = liveColor)
                  }
                  .border(1.dp, FolderPreviewBorder, RoundedCornerShape(8.dp))
                  .semantics { contentDescription = "Selected color preview" },
            )
          }
        }
      }
    }
  }
}

@Composable
private fun FolderColorTab(
  label: String,
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  isSelected: Boolean,
  testTag: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val tabShape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)
  val tabHeight = if (isSelected) 44.dp else 36.dp
  Box(
    modifier =
      modifier
        .height(tabHeight)
        .then(
          if (isSelected) {
            Modifier.offset(y = 1.dp)
              .drawBehind {
                val r = 12.dp.toPx()
                val strokeW = 1.dp.toPx()
                val topAccentW = 3.dp.toPx()
                val overlapBottom = 2.dp.toPx()

                // Soft upward/side halo matching CSS box-shadow: 0 -3px 7px #0002 (never casts down into pane)
                val haloPath =
                  Path().apply {
                    moveTo(0f, size.height)
                    lineTo(0f, r)
                    quadraticTo(0f, 0f, r, 0f)
                    lineTo(size.width - r, 0f)
                    quadraticTo(size.width, 0f, size.width, r)
                    lineTo(size.width, size.height)
                  }
                drawPath(
                  path = haloPath,
                  color = Color(0x14000000),
                  style = Stroke(width = 6.dp.toPx()),
                )
                drawPath(
                  path = haloPath,
                  color = Color(0x1A000000),
                  style = Stroke(width = 3.dp.toPx()),
                )

                // White body extending slightly below bottom to erase the pane's top border cleanly
                val bodyPath =
                  Path().apply {
                    moveTo(0f, size.height + overlapBottom)
                    lineTo(0f, r)
                    quadraticTo(0f, 0f, r, 0f)
                    lineTo(size.width - r, 0f)
                    quadraticTo(size.width, 0f, size.width, r)
                    lineTo(size.width, size.height + overlapBottom)
                    close()
                  }
                drawPath(path = bodyPath, color = FolderPaneBg)

                // Left & right hairline borders descending seamlessly into the pane border
                drawLine(
                  color = FolderBorder,
                  start = Offset(strokeW / 2f, r),
                  end = Offset(strokeW / 2f, size.height + overlapBottom),
                  strokeWidth = strokeW,
                )
                drawLine(
                  color = FolderBorder,
                  start = Offset(size.width - strokeW / 2f, r),
                  end = Offset(size.width - strokeW / 2f, size.height + overlapBottom),
                  strokeWidth = strokeW,
                )

                // Active amber top border (3.dp) following top rounded corners
                val topPath =
                  Path().apply {
                    moveTo(strokeW / 2f, r)
                    quadraticTo(strokeW / 2f, topAccentW / 2f, r, topAccentW / 2f)
                    lineTo(size.width - r, topAccentW / 2f)
                    quadraticTo(size.width - strokeW / 2f, topAccentW / 2f, size.width - strokeW / 2f, r)
                  }
                drawPath(
                  path = topPath,
                  color = FolderActiveAmber,
                  style = Stroke(width = topAccentW),
                )
              }
          } else {
            Modifier.clip(tabShape)
              .background(FolderInactiveTabBg)
              .drawBehind {
                val r = 12.dp.toPx()
                val strokeW = 1.dp.toPx()
                // Inset bottom shadow so inactive tab visually sits behind the panel
                drawRect(
                  brush =
                    Brush.verticalGradient(
                      colors = listOf(Color.Transparent, Color(0x36000000)),
                      startY = (size.height - 7.dp.toPx()).coerceAtLeast(0f),
                      endY = size.height,
                    ),
                  topLeft = Offset(0f, (size.height - 7.dp.toPx()).coerceAtLeast(0f)),
                  size = Size(size.width, 7.dp.toPx()),
                )
                val borderPath =
                  Path().apply {
                    moveTo(strokeW / 2f, size.height)
                    lineTo(strokeW / 2f, r)
                    quadraticTo(strokeW / 2f, strokeW / 2f, r, strokeW / 2f)
                    lineTo(size.width - r, strokeW / 2f)
                    quadraticTo(size.width - strokeW / 2f, strokeW / 2f, size.width - strokeW / 2f, r)
                    lineTo(size.width - strokeW / 2f, size.height)
                  }
                drawPath(path = borderPath, color = FolderBorder, style = Stroke(width = strokeW))
              }
          }
        )
        .clickable(role = Role.Tab, onClick = onClick)
        .semantics { selected = isSelected }
        .testTag(testTag),
    contentAlignment = Alignment.Center,
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(5.dp),
      modifier = Modifier.padding(horizontal = 8.dp),
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = if (isSelected) FolderActiveTabText else FolderInactiveTabText,
        modifier = Modifier.size(16.dp),
      )
      Text(
        text = label,
        color = if (isSelected) FolderActiveTabText else FolderInactiveTabText,
        fontSize = 13.sp,
        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun FolderSwatchCell(
  color: Color,
  hexLabel: String,
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier =
      modifier
        .aspectRatio(4f / 3f)
        .then(
          if (selected) {
            Modifier.border(3.dp, FolderActiveAmber, RoundedCornerShape(9.dp))
              .padding(3.dp)
          } else {
            Modifier
          }
        )
        .clip(RoundedCornerShape(if (selected) 6.dp else 8.dp))
        .background(color)
        .border(1.dp, Color(0xFFE6E6DA), RoundedCornerShape(if (selected) 6.dp else 8.dp))
        .clickable(onClick = onClick)
        .semantics { contentDescription = hexLabel },
  )
}

@Composable
private fun FolderNoColorSwatchCell(
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier =
      modifier
        .aspectRatio(4f / 3f)
        .then(
          if (selected) {
            Modifier.border(3.dp, FolderActiveAmber, RoundedCornerShape(9.dp))
              .padding(3.dp)
          } else {
            Modifier
          }
        )
        .clip(RoundedCornerShape(if (selected) 6.dp else 8.dp))
        .background(Color.White)
        .border(1.dp, Color(0xFFCCCCCC), RoundedCornerShape(if (selected) 6.dp else 8.dp))
        .clickable(onClick = onClick)
        .drawBehind {
          drawLine(
            color = Color(0xFFFF0000),
            start = Offset(0f, size.height),
            end = Offset(size.width, 0f),
            strokeWidth = 2.5.dp.toPx(),
          )
        }
        .semantics { contentDescription = "No color" }
        .testTag("color_no_fill_btn"),
  )
}

@Composable
private fun FullColorAndGradientPaletteView(
  currentHex: String,
  currentStops: List<String>,
  supportsGradient: Boolean,
  selectedCategory: GradientCategory,
  onCategoryChange: (GradientCategory) -> Unit,
  onSelectSolidHex: (String) -> Unit,
  onSelectGradient: (String?, String?, Float?, List<String>, Boolean) -> Unit,
  onOpenCustomPicker: (Int) -> Unit,
  onBack: () -> Unit,
) {
  Column(
    modifier =
      Modifier.fillMaxWidth()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 12.dp, vertical = 8.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        IconButton(onClick = onBack, modifier = Modifier.size(34.dp)) {
          Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", modifier = Modifier.size(18.dp))
        }
        Text(
          "Default solid colors",
          style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
        )
      }
      TextButton(
        onClick = { onOpenCustomPicker(0) },
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
        modifier = Modifier.height(32.dp),
      ) {
        Icon(Icons.Rounded.Palette, null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text("Custom", style = MaterialTheme.typography.labelMedium)
      }
    }

    // Solid color grid (8 per row)
    val solidChunks = StudioSwatchHexes.chunked(8)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
      solidChunks.forEachIndexed { rowIndex, rowHexes ->
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          if (rowIndex == 0) {
            RainbowPlusButton(
              contentDescription = "Add custom color",
              onClick = { onOpenCustomPicker(0) },
              modifier = Modifier.size(36.dp),
            )
            if (supportsGradient) {
              NoFillCircleButton(
                selected = currentHex.equals("#00000000", ignoreCase = true) && currentStops.isEmpty(),
                onClick = { onSelectSolidHex("#00000000") },
                modifier = Modifier.size(36.dp),
              )
            }
          }
          rowHexes.forEach { hex ->
            val isSel = currentStops.isEmpty() && hex.equals(currentHex, ignoreCase = true)
            Box(
              modifier =
                Modifier.size(36.dp)
                  .clip(RoundedCornerShape(10.dp))
                  .background(parseHexColor(hex))
                  .border(
                    width = if (isSel) 2.5.dp else 1.dp,
                    color = if (isSel) TealPrimary else MaterialTheme.colorScheme.outlineVariant,
                    shape = RoundedCornerShape(10.dp),
                  )
                  .clickable { onSelectSolidHex(hex) }
            )
          }
        }
      }
    }

    if (supportsGradient) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          "Default gradient colors",
          style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
        )
        TextButton(
          onClick = { onOpenCustomPicker(1) },
          contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
          modifier = Modifier.height(30.dp),
        ) {
          Text("+ Custom gradient", style = MaterialTheme.typography.labelMedium)
        }
      }

      LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(GradientCategory.entries, key = { it.name }) { cat ->
          FilterChip(
            selected = selectedCategory == cat,
            onClick = { onCategoryChange(cat) },
            label = { Text(cat.label, style = MaterialTheme.typography.labelMedium) },
          )
        }
      }

      val gradients =
        remember(selectedCategory) {
          if (selectedCategory == GradientCategory.ALL) StudioGradientLibrary
          else StudioGradientLibrary.filter { it.category == selectedCategory }
        }

      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        gradients.chunked(6).forEach { rowGrads ->
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            rowGrads.forEach { grad ->
              val isSel = currentStops == grad.stopsHex
              GradientRoundedTile(
                stopsHex = grad.stopsHex,
                angleDeg = grad.defaultAngleDeg,
                isRadial = grad.isRadial,
                selected = isSel,
                onClick = {
                  onSelectGradient(
                    grad.stopsHex.first(),
                    grad.stopsHex.last(),
                    grad.defaultAngleDeg,
                    grad.stopsHex,
                    grad.isRadial,
                  )
                },
                modifier = Modifier.weight(1f).height(44.dp),
              )
            }
            repeat((6 - rowGrads.size).coerceAtLeast(0)) {
              Spacer(Modifier.weight(1f))
            }
          }
        }
      }
    }
  }
}

@Composable
private fun CustomColorAndGradientPickerView(
  initialSolidHex: String,
  initialStopsHex: List<String>,
  initialAngleDeg: Float,
  initialIsRadial: Boolean,
  supportsGradient: Boolean,
  activeTab: Int,
  onTabChange: (Int) -> Unit,
  onApplySolid: (String) -> Unit,
  onApplyGradient: (List<String>, Float, Boolean) -> Unit,
  onBack: () -> Unit,
  onPickEyedropper: (() -> Unit)? = null,
  isEyedropperActive: Boolean = false,
) {
  val gradStops = remember(initialStopsHex) {
    mutableStateListOf<String>().apply {
      if (initialStopsHex.size >= 2) addAll(initialStopsHex.take(4))
      else addAll(listOf("#4F46E5", "#FB7185"))
    }
  }
  var activeStopIdx by remember { mutableIntStateOf(0) }
  var angleDeg by remember { mutableFloatStateOf(initialAngleDeg) }
  var isRadial by remember { mutableStateOf(initialIsRadial) }

  val targetHex =
    if (activeTab == 1 && supportsGradient) {
      gradStops.getOrElse(activeStopIdx.coerceIn(0, gradStops.lastIndex)) { "#4F46E5" }
    } else {
      initialSolidHex
    }

  val initialHsv = remember(activeTab, activeStopIdx) { hexToHsvAlpha(targetHex) }
  var hue by remember(activeTab, activeStopIdx) { mutableFloatStateOf(initialHsv.hue) }
  var sat by remember(activeTab, activeStopIdx) { mutableFloatStateOf(initialHsv.sat) }
  var value by remember(activeTab, activeStopIdx) { mutableFloatStateOf(initialHsv.value) }
  var alpha by remember(activeTab, activeStopIdx) { mutableFloatStateOf(initialHsv.alpha) }
  var hexField by remember(activeTab, activeStopIdx) { mutableStateOf(hsvAlphaToHex(hue, sat, value, alpha)) }

  fun pushLiveUpdate(newH: Float, newS: Float, newV: Float, newA: Float) {
    hue = newH.coerceIn(0f, 360f)
    sat = newS.coerceIn(0f, 1f)
    value = newV.coerceIn(0f, 1f)
    alpha = newA.coerceIn(0f, 1f)
    val hex = hsvAlphaToHex(hue, sat, value, alpha)
    hexField = hex
    if (activeTab == 1 && supportsGradient) {
      val safeIdx = activeStopIdx.coerceIn(0, gradStops.lastIndex)
      gradStops[safeIdx] = hex
      onApplyGradient(gradStops.toList(), angleDeg, isRadial)
    } else {
      onApplySolid(hex)
    }
  }

  Column(
    modifier =
      Modifier.fillMaxWidth()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 12.dp, vertical = 6.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      IconButton(onClick = onBack, modifier = Modifier.size(34.dp)) {
        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back to swatches", modifier = Modifier.size(18.dp))
      }
      if (supportsGradient) {
        TabRow(
          selectedTabIndex = activeTab,
          modifier = Modifier.weight(1f),
        ) {
          Tab(
            selected = activeTab == 0,
            onClick = { onTabChange(0) },
            text = { Text("Solid color") },
          )
          Tab(
            selected = activeTab == 1,
            onClick = {
              onTabChange(1)
              onApplyGradient(gradStops.toList(), angleDeg, isRadial)
            },
            text = { Text("Gradient") },
          )
        }
      } else {
        Text(
          "Custom color",
          style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
          modifier = Modifier.padding(start = 4.dp),
        )
      }
    }

    if (activeTab == 1 && supportsGradient) {
      // Gradient Stops Editor (2 to 4 stops, tap to select, + to add, x to remove)
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
          "Gradient colors",
          style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          gradStops.forEachIndexed { idx, stopHex ->
            val isSel = idx == activeStopIdx
            Box(contentAlignment = Alignment.TopEnd) {
              Box(
                modifier =
                  Modifier.size(38.dp)
                    .clip(CircleShape)
                    .background(parseHexColor(stopHex))
                    .border(
                      width = if (isSel) 3.dp else 1.dp,
                      color = if (isSel) TealPrimary else MaterialTheme.colorScheme.outline,
                      shape = CircleShape,
                    )
                    .clickable { activeStopIdx = idx }
              )
              if (gradStops.size > 2) {
                Box(
                  modifier =
                    Modifier.size(16.dp)
                      .clip(CircleShape)
                      .background(MaterialTheme.colorScheme.surface)
                      .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                      .clickable {
                        gradStops.removeAt(idx)
                        activeStopIdx = activeStopIdx.coerceIn(0, gradStops.lastIndex)
                        onApplyGradient(gradStops.toList(), angleDeg, isRadial)
                      },
                  contentAlignment = Alignment.Center,
                ) {
                  Icon(Icons.Rounded.Close, contentDescription = "Remove stop", modifier = Modifier.size(10.dp))
                }
              }
            }
          }

          if (gradStops.size < 4) {
            Surface(
              onClick = {
                val nextStop = listOf("#06B6D4", "#F59E0B", "#EC4899", "#10B981")[gradStops.size % 4]
                gradStops.add(nextStop)
                activeStopIdx = gradStops.lastIndex
                onApplyGradient(gradStops.toList(), angleDeg, isRadial)
              },
              shape = CircleShape,
              color = MaterialTheme.colorScheme.surfaceVariant,
              modifier = Modifier.size(38.dp),
            ) {
              Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Add, contentDescription = "Add gradient color stop", modifier = Modifier.size(20.dp))
              }
            }
          }
        }
      }

      // 5 Gradient Style thumbnails matching Canva (0°, 90°, 135°, 225°, Radial)
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
          "Style",
          style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          GradientStyleOptions.forEach { opt ->
            val isSel =
              if (opt.isRadial) isRadial
              else !isRadial && kotlin.math.abs(angleDeg - opt.angleDeg) < 12f
            GradientRoundedTile(
              stopsHex = gradStops.toList(),
              angleDeg = opt.angleDeg,
              isRadial = opt.isRadial,
              selected = isSel,
              onClick = {
                angleDeg = opt.angleDeg
                isRadial = opt.isRadial
                onApplyGradient(gradStops.toList(), opt.angleDeg, opt.isRadial)
              },
              modifier = Modifier.weight(1f).height(44.dp),
            )
          }
        }
      }
    }

    // 2D Saturation-Value Color Box
    SatValGradientBox(
      hue = hue,
      saturation = sat,
      value = value,
      onChange = { s, v -> pushLiveUpdate(hue, s, v, alpha) },
      modifier = Modifier.fillMaxWidth().height(126.dp),
    )

    // Hue Rainbow Slider
    HueRainbowBar(
      hue = hue,
      onChange = { h -> pushLiveUpdate(h, sat, value, alpha) },
      modifier = Modifier.fillMaxWidth().height(26.dp),
    )

    // Alpha Opacity Slider
    AlphaSliderBar(
      hue = hue,
      sat = sat,
      value = value,
      alpha = alpha,
      onChange = { a -> pushLiveUpdate(hue, sat, value, a) },
      modifier = Modifier.fillMaxWidth().height(24.dp),
    )

    // HEX Editor Row
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Box(
        modifier =
          Modifier.size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color.hsv(hue, sat, value, alpha))
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp))
      )
      OutlinedTextField(
        value = hexField,
        onValueChange = { raw ->
          val cleaned = raw.uppercase().take(9)
          hexField = cleaned
        },
        label = { Text("HEX") },
        singleLine = true,
        modifier = Modifier.weight(1f),
      )
      Button(
        onClick = {
          val normalized = if (hexField.startsWith("#")) hexField else "#$hexField"
          val parsed = hexToHsvAlpha(normalized)
          pushLiveUpdate(parsed.hue, parsed.sat, parsed.value, parsed.alpha)
        },
        modifier = Modifier.height(48.dp),
      ) {
        Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text("Apply")
      }
      if (onPickEyedropper != null) {
        Surface(
          onClick = onPickEyedropper,
          shape = RoundedCornerShape(10.dp),
          color = if (isEyedropperActive) RetroFocusAmber else Color(0xFFFFF4D6),
          modifier =
            Modifier.size(48.dp)
              .border(
                width = if (isEyedropperActive) 2.dp else 1.5.dp,
                color = if (isEyedropperActive) RetroBtnInk else RetroFocusAmber,
                shape = RoundedCornerShape(10.dp),
              )
              .testTag("custom_color_eyedropper_btn"),
        ) {
          Box(contentAlignment = Alignment.Center) {
            Icon(
              Icons.Rounded.Colorize,
              contentDescription = "Pick color with eyedropper",
              tint = if (isEyedropperActive) Color.White else RetroBtnInk,
              modifier = Modifier.size(20.dp),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun SatValGradientBox(
  hue: Float,
  saturation: Float,
  value: Float,
  onChange: (Float, Float) -> Unit,
  modifier: Modifier = Modifier,
  folderStyle: Boolean = false,
  onDragStateChange: (Boolean) -> Unit = {},
) {
  val pureHue = Color.hsv(hue.coerceIn(0f, 360f), 1f, 1f)
  val boxShape = RoundedCornerShape(if (folderStyle) 10.dp else 12.dp)
  val latestOnChange by rememberUpdatedState(onChange)
  val latestOnDragStateChange by rememberUpdatedState(onDragStateChange)
  Box(
    modifier =
      modifier
        .clip(boxShape)
        .then(
          if (folderStyle) Modifier
          else Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, boxShape)
        )
        .pointerInput(Unit) {
          awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            down.consume()
            latestOnDragStateChange(true)
            fun updateAt(pos: Offset) {
              val w = size.width.toFloat().coerceAtLeast(1f)
              val h = size.height.toFloat().coerceAtLeast(1f)
              val s = (pos.x / w).coerceIn(0f, 1f)
              val v = (1f - pos.y / h).coerceIn(0f, 1f)
              latestOnChange(s, v)
            }
            updateAt(down.position)
            try {
              while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                  change.consume()
                  break
                }
                change.consume()
                updateAt(change.position)
              }
            } finally {
              latestOnDragStateChange(false)
            }
          }
        }
  ) {
    Canvas(modifier = Modifier.fillMaxSize()) {
      drawRect(
        brush = Brush.horizontalGradient(listOf(Color.White, pureHue))
      )
      drawRect(
        brush = Brush.verticalGradient(listOf(Color.Transparent, Color.Black))
      )
      val thumbX = saturation.coerceIn(0f, 1f) * size.width
      val thumbY = (1f - value.coerceIn(0f, 1f)) * size.height
      if (folderStyle) {
        val r = 7.dp.toPx()
        drawCircle(
          color = Color.Black.copy(alpha = 0.5f),
          radius = r + 1.5.dp.toPx(),
          center = Offset(thumbX, thumbY),
        )
        drawCircle(
          color = Color.White,
          radius = r,
          center = Offset(thumbX, thumbY),
          style = Stroke(width = 2.dp.toPx()),
        )
      } else {
        drawCircle(
          color = Color.White,
          radius = 10.dp.toPx(),
          center = Offset(thumbX, thumbY),
          style = Stroke(width = 3.dp.toPx()),
        )
        drawCircle(
          color = Color.Black.copy(alpha = 0.45f),
          radius = 11.5.dp.toPx(),
          center = Offset(thumbX, thumbY),
          style = Stroke(width = 1.dp.toPx()),
        )
      }
    }
  }
}

@Composable
private fun HueRainbowBar(
  hue: Float,
  onChange: (Float) -> Unit,
  modifier: Modifier = Modifier,
  folderStyle: Boolean = false,
  onDragStateChange: (Boolean) -> Unit = {},
) {
  val rainbow =
    remember {
      listOf(
        Color(0xFFFF0000),
        Color(0xFFFFFF00),
        Color(0xFF00FF00),
        Color(0xFF00FFFF),
        Color(0xFF0000FF),
        Color(0xFFFF00FF),
        Color(0xFFFF0000),
      )
    }
  val latestOnChange by rememberUpdatedState(onChange)
  val latestOnDragStateChange by rememberUpdatedState(onDragStateChange)
  Box(
    modifier =
      modifier
        .then(if (folderStyle) Modifier else Modifier.clip(RoundedCornerShape(99.dp)))
        .pointerInput(folderStyle) {
          awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            down.consume()
            latestOnDragStateChange(true)
            fun updateAt(pos: Offset) {
              val thumbR = if (folderStyle) 10.dp.toPx() else size.height * 0.46f
              val usableW = (size.width.toFloat() - thumbR * 2f).coerceAtLeast(1f)
              val frac = ((pos.x - thumbR) / usableW).coerceIn(0f, 1f)
              latestOnChange(frac * 360f)
            }
            updateAt(down.position)
            try {
              while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                  change.consume()
                  break
                }
                change.consume()
                updateAt(change.position)
              }
            } finally {
              latestOnDragStateChange(false)
            }
          }
        }
  ) {
    Spacer(
      modifier =
        Modifier.fillMaxSize().drawWithCache {
          val brush = Brush.horizontalGradient(rainbow)
          val halfH = size.height / 2f
          val trackH = if (folderStyle) 14.dp.toPx().coerceAtMost(size.height) else size.height
          val trackTop = (size.height - trackH) / 2f
          val corner = CornerRadius(trackH / 2f, trackH / 2f)
          val thumbR = if (folderStyle) 10.dp.toPx() else size.height * 0.46f
          val indicatorStroke = Stroke(width = if (folderStyle) 2.dp.toPx() else 3.dp.toPx())
          onDrawBehind {
            drawRoundRect(
              brush = brush,
              topLeft = Offset(0f, trackTop),
              size = Size(size.width, trackH),
              cornerRadius = corner,
            )
            val usableW = (size.width - thumbR * 2f).coerceAtLeast(0f)
            val cx = thumbR + (hue.coerceIn(0f, 360f) / 360f) * usableW
            if (folderStyle) {
              drawCircle(color = Color.White, radius = thumbR, center = Offset(cx, halfH))
              drawCircle(color = FolderThumbBorder, radius = thumbR, center = Offset(cx, halfH), style = indicatorStroke)
            } else {
              drawCircle(
                color = Color.White,
                radius = thumbR,
                center = Offset(cx, halfH),
                style = indicatorStroke,
              )
            }
          }
        }
    )
  }
}

@Composable
private fun AlphaSliderBar(
  hue: Float,
  sat: Float,
  value: Float,
  alpha: Float,
  onChange: (Float) -> Unit,
  modifier: Modifier = Modifier,
  folderStyle: Boolean = false,
  onDragStateChange: (Boolean) -> Unit = {},
) {
  val opaque =
    remember(hue, sat, value) {
      Color.hsv(hue.coerceIn(0f, 360f), sat.coerceIn(0f, 1f), value.coerceIn(0f, 1f))
    }
  val latestOnChange by rememberUpdatedState(onChange)
  val latestOnDragStateChange by rememberUpdatedState(onDragStateChange)
  Box(
    modifier =
      modifier
        .then(
          if (folderStyle) Modifier
          else Modifier.clip(RoundedCornerShape(99.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(99.dp))
        )
        .pointerInput(folderStyle) {
          awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            down.consume()
            latestOnDragStateChange(true)
            fun updateAt(pos: Offset) {
              val thumbR = if (folderStyle) 10.dp.toPx() else size.height * 0.44f
              val usableW = (size.width.toFloat() - thumbR * 2f).coerceAtLeast(1f)
              val frac = ((pos.x - thumbR) / usableW).coerceIn(0f, 1f)
              latestOnChange(frac)
            }
            updateAt(down.position)
            try {
              while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                  change.consume()
                  break
                }
                change.consume()
                updateAt(change.position)
              }
            } finally {
              latestOnDragStateChange(false)
            }
          }
        }
  ) {
    Spacer(
      modifier =
        Modifier.fillMaxSize().drawWithCache {
          val halfH = size.height / 2f
          val trackH = if (folderStyle) 14.dp.toPx().coerceAtMost(size.height) else size.height
          val trackTop = (size.height - trackH) / 2f
          val corner = CornerRadius(trackH / 2f, trackH / 2f)
          val cell = (trackH / 2f).coerceAtLeast(2f)
          val alphaBrush = Brush.horizontalGradient(listOf(opaque.copy(alpha = 0f), opaque))
          val thumbR = if (folderStyle) 10.dp.toPx() else size.height * 0.44f
          val indicatorStroke = Stroke(width = if (folderStyle) 2.dp.toPx() else 3.dp.toPx())
          val trackClipPath =
            Path().apply {
              addRoundRect(
                androidx.compose.ui.geometry.RoundRect(
                  left = 0f,
                  top = trackTop,
                  right = size.width,
                  bottom = trackTop + trackH,
                  cornerRadius = corner,
                )
              )
            }
          onDrawBehind {
            clipPath(trackClipPath) {
              var colIdx = 0
              var xPos = 0f
              val cLight = Color.White
              val cDark = if (folderStyle) Color(0xFFCCCCCC) else Color(0xFFE2E8F0)
              while (xPos < size.width) {
                val c1 = if (colIdx % 2 == 0) cDark else cLight
                val c2 = if (colIdx % 2 == 0) cLight else cDark
                drawRect(c1, Offset(xPos, trackTop), Size(cell, cell))
                drawRect(c2, Offset(xPos, trackTop + cell), Size(cell, cell))
                xPos += cell
                colIdx++
              }
              drawRect(
                brush = alphaBrush,
                topLeft = Offset(0f, trackTop),
                size = Size(size.width, trackH),
              )
            }
            val usableW = (size.width - thumbR * 2f).coerceAtLeast(0f)
            val cx = thumbR + alpha.coerceIn(0f, 1f) * usableW
            if (folderStyle) {
              drawCircle(color = Color.White, radius = thumbR, center = Offset(cx, halfH))
              drawCircle(color = FolderThumbBorder, radius = thumbR, center = Offset(cx, halfH), style = indicatorStroke)
            } else {
              drawCircle(
                color = Color.White,
                radius = thumbR,
                center = Offset(cx, halfH),
                style = indicatorStroke,
              )
            }
          }
        }
    )
  }
}

@Composable
private fun RainbowPlusButton(
  contentDescription: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier =
      modifier
        .size(34.dp)
        .clip(CircleShape)
        .background(
          Brush.sweepGradient(
            listOf(
              Color(0xFFEF4444),
              Color(0xFFF59E0B),
              Color(0xFF10B981),
              Color(0xFF06B6D4),
              Color(0xFF4F46E5),
              Color(0xFFEC4899),
              Color(0xFFEF4444),
            )
          )
        )
        .clickable(onClick = onClick)
        .padding(3.dp),
    contentAlignment = Alignment.Center,
  ) {
    Box(
      modifier = Modifier.fillMaxSize().clip(CircleShape).background(MaterialTheme.colorScheme.surface),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        Icons.Rounded.Add,
        contentDescription = contentDescription,
        tint = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.size(18.dp),
      )
    }
  }
}

@Composable
private fun NoFillCircleButton(
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier =
      modifier
        .size(34.dp)
        .clip(CircleShape)
        .background(Color.White)
        .border(
          width = if (selected) 3.dp else 1.5.dp,
          color = if (selected) TealPrimary else Color(0xFFCBD5E1),
          shape = CircleShape,
        )
        .clickable(onClick = onClick)
  ) {
    Canvas(modifier = Modifier.fillMaxSize()) {
      drawLine(
        color = Color(0xFFEF4444),
        start = Offset(size.width * 0.2f, size.height * 0.8f),
        end = Offset(size.width * 0.8f, size.height * 0.2f),
        strokeWidth = 2.5.dp.toPx(),
      )
    }
  }
}

@Composable
private fun GradientCircleTile(
  stopsHex: List<String>,
  angleDeg: Float,
  isRadial: Boolean,
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors =
    remember(stopsHex) {
      stopsHex.map { parseHexColor(it) }.ifEmpty { listOf(TealPrimary, Color(0xFFFB7185)) }
    }
  Spacer(
    modifier =
      modifier
        .clip(CircleShape)
        .border(
          width = if (selected) 3.dp else 1.dp,
          color = if (selected) TealPrimary else MaterialTheme.colorScheme.outlineVariant,
          shape = CircleShape,
        )
        .clickable(onClick = onClick)
        .drawWithCache {
          val brush = previewGradientBrush(colors, angleDeg, isRadial, size.width, size.height)
          onDrawBehind { drawCircle(brush = brush) }
        }
  )
}

@Composable
private fun GradientRoundedTile(
  stopsHex: List<String>,
  angleDeg: Float,
  isRadial: Boolean,
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors =
    remember(stopsHex) {
      stopsHex.map { parseHexColor(it) }.ifEmpty { listOf(TealPrimary, Color(0xFFFB7185)) }
    }
  Spacer(
    modifier =
      modifier
        .clip(RoundedCornerShape(10.dp))
        .border(
          width = if (selected) 2.5.dp else 1.dp,
          color = if (selected) TealPrimary else MaterialTheme.colorScheme.outlineVariant,
          shape = RoundedCornerShape(10.dp),
        )
        .clickable(onClick = onClick)
        .drawWithCache {
          val brush = previewGradientBrush(colors, angleDeg, isRadial, size.width, size.height)
          onDrawBehind { drawRect(brush = brush) }
        }
  )
}

private fun previewGradientBrush(
  colors: List<Color>,
  angleDeg: Float,
  isRadial: Boolean,
  w: Float,
  h: Float,
): Brush {
  val safe = if (colors.size >= 2) colors else listOf(colors.first(), colors.first())
  if (isRadial) {
    return Brush.radialGradient(
      colors = safe,
      center = Offset(w / 2f, h / 2f),
      radius = max(w, h).coerceAtLeast(1f) * 0.6f,
    )
  }
  val rad = angleDeg * (PI / 180.0)
  val dx = cos(rad).toFloat()
  val dy = sin(rad).toFloat()
  val cx = w / 2f
  val cy = h / 2f
  return Brush.linearGradient(
    colors = safe,
    start = Offset(cx - dx * cx, cy - dy * cy),
    end = Offset(cx + dx * cx, cy + dy * cy),
  )
}

private data class HsvAlpha(
  val hue: Float,
  val sat: Float,
  val value: Float,
  val alpha: Float,
)

private fun hexToHsvAlpha(hex: String): HsvAlpha {
  val c = parseHexColor(hex, TealPrimary)
  val hsv = FloatArray(3)
  AndroidColor.colorToHSV(c.toArgb(), hsv)
  return HsvAlpha(hsv[0], hsv[1], hsv[2], c.alpha)
}

private fun hsvAlphaToHex(hue: Float, sat: Float, value: Float, alpha: Float): String {
  val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
  val rgb = AndroidColor.HSVToColor(floatArrayOf(hue.coerceIn(0f, 360f), sat.coerceIn(0f, 1f), value.coerceIn(0f, 1f)))
  return if (a >= 254) {
    String.format("#%06X", rgb and 0xFFFFFF)
  } else {
    String.format("#%02X%06X", a, rgb and 0xFFFFFF)
  }
}

/**
 * Dedicated neo-brutalist Custom Gradient editor opened directly from the Gradient tool.
 * Supports 2–5 editable color stops, reverse/clear actions, Linear/Radial presets,
 * custom angle slider, quick gradient presets, and live 2D HSV + HEX editing per stop.
 */
@Composable
fun CustomGradientPickerSheet(
  primary: CanvasElement,
  onSelectGradient: (startHex: String?, endHex: String?, angleDeg: Float?, stopsHex: List<String>, isRadial: Boolean) -> Unit,
) {
  val baseFillHex =
    when (primary) {
      is ShapeElement -> primary.fillColorHex
      is VectorPathElement -> primary.fillColorHex ?: "#4F46E5"
      is VectorIconElement -> primary.fillColorHex
      is TextElement -> primary.colorHex
      else -> "#4F46E5"
    }.let { if (it.equals("#00000000", ignoreCase = true)) "#4F46E5" else it }

  val initialStops: List<String> =
    when (primary) {
      is ShapeElement ->
        when {
          primary.gradientStopsHex.size >= 2 -> primary.gradientStopsHex
          !primary.gradientHexEnd.isNullOrBlank() -> listOf(baseFillHex, primary.gradientHexEnd)
          else -> listOf(baseFillHex, "#FB7185")
        }
      is VectorPathElement ->
        when {
          primary.gradientStopsHex.size >= 2 -> primary.gradientStopsHex
          !primary.gradientHexEnd.isNullOrBlank() -> listOf(baseFillHex, primary.gradientHexEnd)
          else -> listOf(baseFillHex, "#FB7185")
        }
      is VectorIconElement ->
        when {
          primary.gradientStopsHex.size >= 2 -> primary.gradientStopsHex
          !primary.gradientHexEnd.isNullOrBlank() -> listOf(baseFillHex, primary.gradientHexEnd)
          else -> listOf(baseFillHex, "#FB7185")
        }
      is TextElement ->
        when {
          primary.gradientStopsHex.size >= 2 -> primary.gradientStopsHex
          !primary.gradientHexEnd.isNullOrBlank() -> listOf(baseFillHex, primary.gradientHexEnd)
          else -> listOf(baseFillHex, "#FB7185")
        }
      else -> listOf("#4F46E5", "#FB7185")
    }

  val initialAngle =
    when (primary) {
      is ShapeElement -> primary.gradientAngleDeg
      is VectorPathElement -> primary.gradientAngleDeg
      is VectorIconElement -> primary.gradientAngleDeg
      is TextElement -> primary.gradientAngleDeg
      else -> 45f
    }

  val initialRadial =
    when (primary) {
      is ShapeElement -> primary.isRadialGradient
      is VectorPathElement -> primary.isRadialGradient
      is VectorIconElement -> primary.isRadialGradient
      is TextElement -> primary.isRadialGradient
      else -> false
    }

  val gradStops =
    remember(primary.id) {
      mutableStateListOf<String>().apply {
        addAll(initialStops.take(5))
      }
    }
  var activeStopIdx by remember(primary.id) { mutableIntStateOf(0) }
  var angleDeg by remember(primary.id) { mutableFloatStateOf(initialAngle) }
  var isRadial by remember(primary.id) { mutableStateOf(initialRadial) }

  val targetHex = gradStops.getOrElse(activeStopIdx.coerceIn(0, gradStops.lastIndex)) { "#4F46E5" }
  val initialHsv = remember(primary.id, activeStopIdx) { hexToHsvAlpha(targetHex) }
  var hue by remember(primary.id, activeStopIdx) { mutableFloatStateOf(initialHsv.hue) }
  var sat by remember(primary.id, activeStopIdx) { mutableFloatStateOf(initialHsv.sat) }
  var value by remember(primary.id, activeStopIdx) { mutableFloatStateOf(initialHsv.value) }
  var alpha by remember(primary.id, activeStopIdx) { mutableFloatStateOf(initialHsv.alpha) }
  var hexField by remember(primary.id, activeStopIdx) { mutableStateOf(hsvAlphaToHex(hue, sat, value, alpha)) }

  fun syncPickerToStop(hex: String) {
    val parsed = hexToHsvAlpha(hex)
    hue = parsed.hue
    sat = parsed.sat
    value = parsed.value
    alpha = parsed.alpha
    hexField = hex
  }

  fun pushLiveUpdate(newH: Float, newS: Float, newV: Float, newA: Float) {
    hue = newH.coerceIn(0f, 360f)
    sat = newS.coerceIn(0f, 1f)
    value = newV.coerceIn(0f, 1f)
    alpha = newA.coerceIn(0f, 1f)
    val hex = hsvAlphaToHex(hue, sat, value, alpha)
    hexField = hex
    val safeIdx = activeStopIdx.coerceIn(0, gradStops.lastIndex)
    gradStops[safeIdx] = hex
    val stopsList = gradStops.toList()
    onSelectGradient(stopsList.firstOrNull(), stopsList.lastOrNull(), angleDeg, stopsList, isRadial)
  }

  fun applyAll(stops: List<String>, angle: Float, radial: Boolean) {
    onSelectGradient(stops.firstOrNull(), stops.lastOrNull(), angle, stops, radial)
  }

  Column(
    modifier =
      Modifier.fillMaxWidth()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 12.dp, vertical = 8.dp)
        .testTag("custom_gradient_sheet"),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    // Live gradient preview bar + Reverse & Clear actions
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      val previewStops = gradStops.map { parseHexColor(it) }
      Box(
        modifier =
          Modifier.weight(1f)
            .height(38.dp)
            .clip(RoundedCornerShape(12.dp))
            .drawWithCache {
              val brush = previewGradientBrush(previewStops, angleDeg, isRadial, size.width, size.height)
              onDrawBehind {
                drawRect(brush = brush)
              }
            }
            .border(2.dp, NeoEdBlack, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.CenterStart,
      ) {
        Text(
          text = if (isRadial) "Radial" else "Linear ${angleDeg.roundToInt()}°",
          fontFamily = NeoEdSpaceGrotesk,
          fontWeight = FontWeight.Bold,
          fontSize = 12.sp,
          color = Color.White,
          modifier =
            Modifier.background(Color.Black.copy(alpha = 0.48f), RoundedCornerShape(99.dp))
              .padding(horizontal = 8.dp, vertical = 2.dp),
        )
      }

      NeoEdButton(
        onClick = {
          val reversed = gradStops.reversed()
          gradStops.clear()
          gradStops.addAll(reversed)
          val selectedHex = gradStops.getOrElse(activeStopIdx.coerceIn(0, gradStops.lastIndex)) { "#4F46E5" }
          syncPickerToStop(selectedHex)
          applyAll(gradStops.toList(), angleDeg, isRadial)
        },
        backgroundColor = NeoEdWhite,
        cornerRadius = 10.dp,
        shadowHeight = 2.dp,
        modifier = Modifier.height(38.dp).testTag("custom_gradient_reverse_btn"),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Icon(Icons.Rounded.SwapHoriz, contentDescription = "Reverse gradient", tint = NeoEdBlack, modifier = Modifier.size(16.dp))
          Text(
            text = "Flip",
            fontFamily = NeoEdSpaceGrotesk,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp,
            color = NeoEdBlack,
          )
        }
      }

      NeoEdButton(
        onClick = {
          val keepSolid = gradStops.firstOrNull() ?: "#4F46E5"
          onSelectGradient(keepSolid, null, angleDeg, emptyList(), false)
        },
        backgroundColor = NeoEdWhite,
        cornerRadius = 10.dp,
        shadowHeight = 2.dp,
        modifier = Modifier.height(38.dp).testTag("custom_gradient_clear_btn"),
      ) {
        Text(
          text = "Solid",
          fontFamily = NeoEdSpaceGrotesk,
          fontWeight = FontWeight.Bold,
          fontSize = 12.sp,
          color = NeoEdBlack,
          modifier = Modifier.padding(horizontal = 10.dp),
        )
      }
    }

    // Color Stops Editor (2 to 5 stops)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(
        text = "Color Stops (tap a stop to customize)",
        fontFamily = NeoEdSpaceGrotesk,
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        color = NeoEdBlack,
      )
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        gradStops.forEachIndexed { idx, stopHex ->
          val isSel = idx == activeStopIdx
          Box(contentAlignment = Alignment.TopEnd) {
            Box(
              modifier =
                Modifier.minimumInteractiveComponentSize()
                  .size(38.dp)
                  .clip(CircleShape)
                  .background(parseHexColor(stopHex))
                  .border(
                    width = if (isSel) 3.dp else 2.dp,
                    color = if (isSel) NeoEdPurple else NeoEdBlack,
                    shape = CircleShape,
                  )
                  .clickable {
                    activeStopIdx = idx
                    syncPickerToStop(stopHex)
                  }
                  .testTag("custom_gradient_stop_$idx"),
            )
            if (gradStops.size > 2) {
              Box(
                modifier =
                  Modifier.size(18.dp)
                    .clip(CircleShape)
                    .background(NeoEdWhite)
                    .border(1.5.dp, NeoEdBlack, CircleShape)
                    .clickable {
                      gradStops.removeAt(idx)
                      activeStopIdx = activeStopIdx.coerceIn(0, gradStops.lastIndex)
                      syncPickerToStop(gradStops[activeStopIdx])
                      applyAll(gradStops.toList(), angleDeg, isRadial)
                    },
                contentAlignment = Alignment.Center,
              ) {
                Icon(Icons.Rounded.Close, contentDescription = "Remove stop", tint = NeoEdBlack, modifier = Modifier.size(11.dp))
              }
            }
          }
        }

        if (gradStops.size < 5) {
          Surface(
            onClick = {
              val nextStop = listOf("#06B6D4", "#F59E0B", "#EC4899", "#10B981", "#8B5CF6")[gradStops.size % 5]
              gradStops.add(nextStop)
              activeStopIdx = gradStops.lastIndex
              syncPickerToStop(nextStop)
              applyAll(gradStops.toList(), angleDeg, isRadial)
            },
            shape = CircleShape,
            color = NeoEdYellow,
            border = androidx.compose.foundation.BorderStroke(2.dp, NeoEdBlack),
            modifier = Modifier.minimumInteractiveComponentSize().size(38.dp).testTag("custom_gradient_add_stop"),
          ) {
            Box(contentAlignment = Alignment.Center) {
              Icon(Icons.Rounded.Add, contentDescription = "Add gradient color stop", tint = NeoEdBlack, modifier = Modifier.size(20.dp))
            }
          }
        }
      }
    }

    // Style & Angle controls
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(
        text = "Direction & Style",
        fontFamily = NeoEdSpaceGrotesk,
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        color = NeoEdBlack,
      )
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        GradientStyleOptions.forEach { opt ->
          val isSel =
            if (opt.isRadial) isRadial
            else !isRadial && kotlin.math.abs(angleDeg - opt.angleDeg) < 12f
          GradientRoundedTile(
            stopsHex = gradStops.toList(),
            angleDeg = opt.angleDeg,
            isRadial = opt.isRadial,
            selected = isSel,
            onClick = {
              angleDeg = opt.angleDeg
              isRadial = opt.isRadial
              applyAll(gradStops.toList(), opt.angleDeg, opt.isRadial)
            },
            modifier = Modifier.weight(1f).height(42.dp),
          )
        }
      }

      if (!isRadial) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text(
            text = "Angle ${angleDeg.roundToInt()}°",
            fontFamily = NeoEdSpaceGrotesk,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp,
            color = NeoEdBlack,
            modifier = Modifier.width(74.dp),
          )
          Slider(
            value = angleDeg.coerceIn(0f, 360f),
            onValueChange = { deg ->
              angleDeg = deg
              applyAll(gradStops.toList(), deg, false)
            },
            valueRange = 0f..360f,
            colors = SliderDefaults.colors(
              thumbColor = NeoEdYellow,
              activeTrackColor = NeoEdPurple,
              inactiveTrackColor = Color(0xFFE5E5E5),
            ),
            modifier = Modifier.weight(1f).height(28.dp),
          )
        }
      }
    }

    // 2D Saturation-Value Box + Hue + Alpha for the selected stop
    SatValGradientBox(
      hue = hue,
      saturation = sat,
      value = value,
      onChange = { s, v -> pushLiveUpdate(hue, s, v, alpha) },
      modifier = Modifier.fillMaxWidth().height(120.dp),
    )

    HueRainbowBar(
      hue = hue,
      onChange = { h -> pushLiveUpdate(h, sat, value, alpha) },
      modifier = Modifier.fillMaxWidth().height(26.dp),
    )

    AlphaSliderBar(
      hue = hue,
      sat = sat,
      value = value,
      alpha = alpha,
      onChange = { a -> pushLiveUpdate(hue, sat, value, a) },
      modifier = Modifier.fillMaxWidth().height(24.dp),
    )

    // HEX Editor Row for active stop
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Box(
        modifier =
          Modifier.size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color.hsv(hue, sat, value, alpha))
            .border(2.dp, NeoEdBlack, RoundedCornerShape(10.dp))
      )
      OutlinedTextField(
        value = hexField,
        onValueChange = { raw -> hexField = raw.uppercase().take(9) },
        label = { Text("Stop ${activeStopIdx + 1} HEX") },
        singleLine = true,
        modifier = Modifier.weight(1f),
      )
      Button(
        onClick = {
          val normalized = if (hexField.startsWith("#")) hexField else "#$hexField"
          val parsed = hexToHsvAlpha(normalized)
          pushLiveUpdate(parsed.hue, parsed.sat, parsed.value, parsed.alpha)
        },
        modifier = Modifier.height(48.dp),
      ) {
        Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text("Apply")
      }
    }

    // Quick gradient presets row
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(
        text = "Quick Presets",
        fontFamily = NeoEdSpaceGrotesk,
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        color = NeoEdBlack,
      )
      LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(StudioGradientLibrary, key = { "${it.name}_${it.stopsHex.joinToString()}" }) { grad ->
          val stops = grad.stopsHex
          val isSel = gradStops.toList() == stops
          GradientRoundedTile(
            stopsHex = stops,
            angleDeg = grad.defaultAngleDeg,
            isRadial = grad.isRadial,
            selected = isSel,
            onClick = {
              gradStops.clear()
              gradStops.addAll(stops.take(5))
              activeStopIdx = 0
              angleDeg = grad.defaultAngleDeg
              isRadial = grad.isRadial
              syncPickerToStop(stops.first())
              applyAll(stops.take(5), grad.defaultAngleDeg, grad.isRadial)
            },
            modifier = Modifier.minimumInteractiveComponentSize().size(36.dp),
          )
        }
      }
    }
  }
}
