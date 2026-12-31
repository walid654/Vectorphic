package com.example.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.model.ShapeElement
import com.example.model.ShapeKind
import com.example.ui.components.ArtboardUnit
import com.example.ui.components.drawVectorShape
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

data class ParsedArtboardMeasurement(
  val unit: ArtboardUnit,
  val ppi: Float,
) {
  fun toPixels(value: Float): Float =
    when (unit) {
      ArtboardUnit.PX -> value
      ArtboardUnit.IN -> value * ppi
      ArtboardUnit.CM -> value * (ppi / 2.54f)
      ArtboardUnit.MM -> value * (ppi / 25.4f)
    }

  fun fromPixels(px: Float): Float =
    when (unit) {
      ArtboardUnit.PX -> px
      ArtboardUnit.IN -> px / ppi.coerceAtLeast(1f)
      ArtboardUnit.CM -> px / (ppi / 2.54f).coerceAtLeast(1f)
      ArtboardUnit.MM -> px / (ppi / 25.4f).coerceAtLeast(1f)
    }

  fun formatValue(value: Float): String =
    if (unit == ArtboardUnit.PX) value.roundToInt().toString()
    else String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
}

internal fun parseArtboardUnitAndPpi(presetName: String): ParsedArtboardMeasurement {
  val lower = presetName.lowercase(Locale.US)
  val ppiMatch = Regex("""(\d{2,4})\s*ppi""").find(lower)
  val parsedPpi = ppiMatch?.groupValues?.getOrNull(1)?.toFloatOrNull()?.coerceIn(72f, 600f)

  val unit =
    when {
      Regex("""\bmm\b""").containsMatchIn(lower) -> ArtboardUnit.MM
      Regex("""\bcm\b""").containsMatchIn(lower) -> ArtboardUnit.CM
      Regex("""\b(in|inch|inches)\b""").containsMatchIn(lower) -> ArtboardUnit.IN
      else -> ArtboardUnit.PX
    }

  val ppi =
    parsedPpi
      ?: when (unit) {
        ArtboardUnit.PX -> 72f
        else -> 300f
      }
  return ParsedArtboardMeasurement(unit = unit, ppi = ppi)
}

private val CUSTOM_SHAPE_KINDS =
  listOf(
    ShapeKind.RECTANGLE,
    ShapeKind.ROUNDED_RECT,
    ShapeKind.CIRCLE,
    ShapeKind.TRIANGLE,
    ShapeKind.POLYGON,
    ShapeKind.STAR,
    ShapeKind.LINE,
  )

@Composable
fun CustomShapeDialog(
  artboardPresetName: String,
  artboardWidthPx: Int,
  artboardHeightPx: Int,
  onDismiss: () -> Unit,
  onCreateShape: (ShapeKind, Float, Float) -> Unit,
) {
  val parsedMeasurement = remember(artboardPresetName) { parseArtboardUnitAndPpi(artboardPresetName) }
  var selectedUnit by remember(parsedMeasurement) { mutableStateOf(parsedMeasurement.unit) }
  val activeMeasurement = remember(selectedUnit, parsedMeasurement.ppi) {
    ParsedArtboardMeasurement(
      unit = selectedUnit,
      ppi = if (selectedUnit == ArtboardUnit.PX) parsedMeasurement.ppi else parsedMeasurement.ppi.coerceAtLeast(300f).let {
        if (parsedMeasurement.unit == ArtboardUnit.PX) 300f else parsedMeasurement.ppi
      },
    )
  }

  val defaultPx = (kotlin.math.min(artboardWidthPx, artboardHeightPx) * 0.30f).coerceIn(100f, 500f)
  var selectedKind by remember { mutableStateOf(ShapeKind.RECTANGLE) }
  var widthText by remember(selectedUnit) {
    mutableStateOf(activeMeasurement.formatValue(activeMeasurement.fromPixels(defaultPx)))
  }
  var heightText by remember(selectedUnit) {
    val hPx = if (selectedKind.isStrokeOnlyLineTool) 36f else defaultPx
    mutableStateOf(activeMeasurement.formatValue(activeMeasurement.fromPixels(hPx)))
  }

  val widthValue = widthText.toFloatOrNull()
  val heightValue = heightText.toFloatOrNull()
  val widthPx = widthValue?.takeIf { it > 0f }?.let { activeMeasurement.toPixels(it) }
  val heightPx = heightValue?.takeIf { it > 0f }?.let { activeMeasurement.toPixels(it) }
  val isValid =
    widthPx != null && heightPx != null &&
      widthPx in 4f..8000f && heightPx in 4f..8000f

  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 20.dp)
          .neoEdHardShadow(offsetY = 6.dp, cornerRadius = 24.dp, color = SoftShadowDark)
          .clip(RoundedCornerShape(24.dp))
          .background(SoftSurface)
          .border(1.5.dp, SoftHairline, RoundedCornerShape(24.dp))
          .padding(18.dp)
          .testTag("custom_shape_dialog"),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      // Header
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column {
          Text(
            text = "Custom Shape",
            fontFamily = NeoEdSpaceGrotesk,
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp,
            color = SoftInk,
          )
          Text(
            text =
              if (activeMeasurement.unit == ArtboardUnit.PX) "Artboard unit: px"
              else "Artboard unit: ${activeMeasurement.unit.label} (${activeMeasurement.ppi.roundToInt()} ppi)",
            fontFamily = NeoEdSpaceMono,
            fontSize = 10.sp,
            color = RetroLabel,
          )
        }
        IconButton(onClick = onDismiss) {
          Icon(Icons.Rounded.Close, contentDescription = "Close", tint = SoftInk)
        }
      }

      // Shape picker row
      Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        CUSTOM_SHAPE_KINDS.forEach { kind ->
          val isSel = kind == selectedKind
          Box(
            modifier =
              Modifier
                .minimumInteractiveComponentSize()
                .size(48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (isSel) SoftAmber else SoftSurfaceBright)
                .border(
                  width = if (isSel) 2.dp else 1.dp,
                  color = if (isSel) Color(0xFFD99A18) else SoftHairline,
                  shape = RoundedCornerShape(12.dp),
                )
                .clickable { selectedKind = kind }
                .padding(10.dp)
                .testTag("custom_shape_kind_${kind.name.lowercase()}"),
            contentAlignment = Alignment.Center,
          ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
              drawVectorShape(
                shape =
                  ShapeElement(
                    shapeKind = kind,
                    width = size.width,
                    height = size.height,
                    fillColorHex = if (kind.isStrokeOnlyLineTool) "#00000000" else "#1A1815",
                    strokeColorHex = "#1A1815",
                    strokeWidthDp = if (kind.isStrokeOnlyLineTool) 2.5f else 0f,
                    cornerRadiusDp = 4f,
                  ),
                scale = 1f,
              )
            }
          }
        }
      }

      // Live proportional preview box
      val ratioW = (widthPx ?: defaultPx).coerceAtLeast(1f)
      val ratioH = (heightPx ?: defaultPx).coerceAtLeast(1f)
      val maxRatio = max(ratioW, ratioH)
      Box(
        modifier =
          Modifier
            .fillMaxWidth()
            .height(92.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(SoftSurfaceBright)
            .border(1.dp, SoftHairline, RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center,
      ) {
        val boxW = (70f * (ratioW / maxRatio)).coerceIn(14f, 180f)
        val boxH = (64f * (ratioH / maxRatio)).coerceIn(10f, 68f)
        Canvas(modifier = Modifier.size(width = boxW.dp, height = boxH.dp)) {
          drawVectorShape(
            shape =
              ShapeElement(
                shapeKind = selectedKind,
                width = size.width,
                height = size.height,
                fillColorHex = if (selectedKind.isStrokeOnlyLineTool) "#00000000" else "#B4B4B4",
                strokeColorHex = "#0F172A",
                strokeWidthDp = if (selectedKind.isStrokeOnlyLineTool) 3f else 1.5f,
                cornerRadiusDp = if (selectedKind == ShapeKind.ROUNDED_RECT) 6f else 0f,
              ),
            scale = 1f,
          )
        }
      }

      // Unit pill selector (initialized to current artboard unit)
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        ArtboardUnit.entries.forEach { u ->
          val active = u == selectedUnit
          Box(
            modifier =
              Modifier
                .weight(1f)
                .minimumInteractiveComponentSize()
                .height(38.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (active) SoftInk else SoftSurfaceBright)
                .border(1.dp, if (active) SoftInk else SoftHairline, RoundedCornerShape(10.dp))
                .clickable { selectedUnit = u }
                .testTag("custom_shape_unit_${u.label}"),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              text = u.label.uppercase(Locale.US),
              fontFamily = NeoEdSpaceMono,
              fontWeight = FontWeight.Bold,
              fontSize = 11.sp,
              color = if (active) Color.White else SoftInk,
            )
          }
        }
      }

      // Width & Height inputs
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        OutlinedTextField(
          value = widthText,
          onValueChange = { raw ->
            widthText = raw.filter { it.isDigit() || (it == '.' && selectedUnit != ArtboardUnit.PX) }.take(8)
          },
          label = { Text("Width (${selectedUnit.label})") },
          singleLine = true,
          keyboardOptions = KeyboardOptions(
            keyboardType = if (selectedUnit == ArtboardUnit.PX) KeyboardType.Number else KeyboardType.Decimal,
          ),
          colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Color(0xFFD99A18),
            unfocusedBorderColor = SoftHairline,
            focusedContainerColor = SoftSurfaceBright,
            unfocusedContainerColor = SoftSurfaceBright,
          ),
          modifier = Modifier.weight(1f).testTag("custom_shape_width_input"),
        )
        Text("×", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = RetroLabel)
        OutlinedTextField(
          value = heightText,
          onValueChange = { raw ->
            heightText = raw.filter { it.isDigit() || (it == '.' && selectedUnit != ArtboardUnit.PX) }.take(8)
          },
          label = { Text("Height (${selectedUnit.label})") },
          singleLine = true,
          keyboardOptions = KeyboardOptions(
            keyboardType = if (selectedUnit == ArtboardUnit.PX) KeyboardType.Number else KeyboardType.Decimal,
          ),
          colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Color(0xFFD99A18),
            unfocusedBorderColor = SoftHairline,
            focusedContainerColor = SoftSurfaceBright,
            unfocusedContainerColor = SoftSurfaceBright,
          ),
          modifier = Modifier.weight(1f).testTag("custom_shape_height_input"),
        )
      }

      if (widthPx != null && heightPx != null && selectedUnit != ArtboardUnit.PX) {
        Text(
          text = "Creates ${widthPx.roundToInt()} × ${heightPx.roundToInt()} px on canvas",
          fontFamily = NeoEdSpaceMono,
          fontSize = 10.sp,
          color = RetroLabel,
        )
      }

      Button(
        onClick = {
          if (widthPx != null && heightPx != null && isValid) {
            onCreateShape(selectedKind, widthPx, heightPx)
          }
        },
        enabled = isValid,
        colors = ButtonDefaults.buttonColors(
          containerColor = SoftAmber,
          contentColor = SoftInk,
          disabledContainerColor = Color(0xFFE0DDD4),
          disabledContentColor = Color(0xFF9C978B),
        ),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().height(48.dp).testTag("custom_shape_create_button"),
      ) {
        Text(
          text = "Create Shape",
          fontFamily = NeoEdSpaceGrotesk,
          fontWeight = FontWeight.Bold,
          fontSize = 14.sp,
        )
      }
    }
  }
}
