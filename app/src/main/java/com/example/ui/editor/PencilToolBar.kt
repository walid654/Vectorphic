package com.example.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Gesture
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.VectorPathElement
import com.example.model.parseHexColor
import kotlin.math.roundToInt

/**
 * Compact Illustrator-style Pencil Tool bottom dock.
 * Every freehand stroke produces a smooth cubic Bezier [VectorPathElement] that supports
 * Stroke, Fill, Swap, full Linear/Radial/Freeform Gradients, and Direct Node editing.
 */
@Composable
fun PencilToolBar(
  uiState: EditorUiState,
  onSetStrokeWidth: (Float) -> Unit,
  onSetSmoothness: (Float) -> Unit,
  onToggleAutoClose: () -> Unit,
  onSetUseStroke: (Boolean) -> Unit,
  onSetFillHex: (String?) -> Unit,
  onOpenStrokeColor: () -> Unit,
  onOpenFillColor: () -> Unit,
  onSwapFillStroke: () -> Unit,
  onOpenGradient: () -> Unit,
  onEditNodes: () -> Unit,
  onDone: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val selectedPath = uiState.primarySelected as? VectorPathElement
  val hasSelectedPath = selectedPath != null
  val activeStrokeHex = selectedPath?.strokeColorHex ?: uiState.brushColorHex
  val activeStrokeOn = if (selectedPath != null) selectedPath.strokeWidthDp > 0f else uiState.pencilUseStroke
  val activeFillHex = if (selectedPath != null) selectedPath.fillColorHex else uiState.pencilFillHex
  val activeFillOn = activeFillHex != null
  val strokeWidthDisplay = (selectedPath?.strokeWidthDp ?: uiState.brushStrokeWidthPx).coerceIn(1f, 40f)
  val smoothPct = (uiState.pencilSmoothness * 100f).roundToInt()

  val dragState =
    rememberSheetSlideDismissState(
      resetKey = Unit,
      onDismiss = onDone,
    )

  Column(
    modifier =
      modifier
        .fillMaxWidth()
        .navigationBarsPadding()
        .graphicsLayer {
          translationY = dragState.offsetY
          alpha = dragState.dismissAlpha
        }
        .neoEdHardShadow(offsetY = (-2).dp, cornerRadius = 26.dp, color = SoftShadowDark)
        .clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
        .background(SoftSurface, RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
        .border(1.dp, SoftHighlight, RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
        .padding(bottom = 8.dp)
        .testTag("pencil_tool_bar"),
  ) {
    SheetDragHandleBar(
      dragState = dragState,
      onTapDismiss = onDone,
      pillWidth = 42.dp,
      pillHeight = 4.dp,
    )

    // Row 1: Title + Quick vector actions (Swap, Gradient, Nodes, Done)
    Row(
      modifier =
        Modifier.fillMaxWidth()
          .sheetDragToDismiss(dragState)
          .padding(horizontal = 12.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Icon(
        imageVector = Icons.Rounded.Edit,
        contentDescription = null,
        tint = NeoEdBlack,
        modifier = Modifier.size(18.dp),
      )
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = "Pencil Tool",
          fontFamily = NeoEdSpaceGrotesk,
          fontWeight = FontWeight.Bold,
          fontSize = 14.sp,
          color = NeoEdBlack,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = if (hasSelectedPath) "Smooth shape selected" else "Draw freehand smooth path",
          fontFamily = NeoEdSpaceMono,
          fontSize = 9.5.sp,
          color = Color(0xFF52525B),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }

      NeoEdButton(
        onClick = onSwapFillStroke,
        backgroundColor = RetroBtnTop,
        cornerRadius = 10.dp,
        shadowHeight = 2.dp,
        modifier = Modifier.minimumInteractiveComponentSize().size(36.dp).testTag("pencil_swap_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.SwapHoriz,
          contentDescription = "Swap Fill and Stroke",
          tint = RetroBtnInk,
          modifier = Modifier.size(18.dp),
        )
      }

      NeoEdButton(
        onClick = onOpenGradient,
        backgroundColor = if (selectedPath?.gradientHexEnd != null || selectedPath?.gradientStops?.isNotEmpty() == true) RetroActiveBottom else RetroBtnTop,
        cornerRadius = 10.dp,
        shadowHeight = 2.dp,
        modifier = Modifier.minimumInteractiveComponentSize().height(36.dp).testTag("pencil_gradient_button"),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Icon(
            imageVector = Icons.Rounded.AutoAwesome,
            contentDescription = "Open Gradient Tool",
            tint = if (selectedPath?.gradientHexEnd != null || selectedPath?.gradientStops?.isNotEmpty() == true) RetroActiveInk else RetroBtnInk,
            modifier = Modifier.size(14.dp),
          )
          Text(
            text = "Grad",
            fontFamily = NeoEdSpaceGrotesk,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
            color = if (selectedPath?.gradientHexEnd != null || selectedPath?.gradientStops?.isNotEmpty() == true) RetroActiveInk else RetroBtnInk,
          )
        }
      }

      if (hasSelectedPath) {
        NeoEdButton(
          onClick = onEditNodes,
          backgroundColor = RetroBtnTop,
          cornerRadius = 10.dp,
          shadowHeight = 2.dp,
          modifier = Modifier.minimumInteractiveComponentSize().height(36.dp).testTag("pencil_edit_nodes_button"),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            Icon(
              imageVector = Icons.Rounded.Gesture,
              contentDescription = "Edit vector nodes",
              tint = RetroBtnInk,
              modifier = Modifier.size(14.dp),
            )
            Text(
              text = "Nodes",
              fontFamily = NeoEdSpaceGrotesk,
              fontWeight = FontWeight.Bold,
              fontSize = 11.sp,
              color = RetroBtnInk,
            )
          }
        }
      }

      NeoEdButton(
        onClick = onDone,
        backgroundColor = SoftAmber,
        cornerRadius = 10.dp,
        shadowHeight = 2.dp,
        modifier = Modifier.minimumInteractiveComponentSize().size(36.dp).testTag("pencil_done_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.Check,
          contentDescription = "Done drawing with Pencil",
          tint = NeoEdBlack,
          modifier = Modifier.size(18.dp),
        )
      }
    }

    // Row 2: Stroke (swatch + toggle), Fill (swatch + toggle), Auto-Close toggle
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      // Stroke chip: tap swatch to pick color, tap label to toggle on/off
      Row(
        modifier =
          Modifier.weight(1f)
            .height(48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (activeStrokeOn) RetroActiveBottom else RetroBtnTop)
            .border(1.5.dp, NeoEdBlack, RoundedCornerShape(10.dp))
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Box(
          modifier =
            Modifier.minimumInteractiveComponentSize()
              .size(24.dp)
              .clip(CircleShape)
              .border(2.dp, if (activeStrokeOn) parseHexColor(activeStrokeHex, NeoEdBlack) else Color(0xFF9CA3AF), CircleShape)
              .background(Color.White)
              .clickable(onClick = onOpenStrokeColor)
              .testTag("pencil_stroke_color_swatch"),
          contentAlignment = Alignment.Center,
        ) {
          Box(
            modifier =
              Modifier.size(10.dp)
                .clip(CircleShape)
                .background(if (activeStrokeOn) SoftSurface else Color(0xFFD4D4D8))
                .border(1.dp, NeoEdBlack.copy(alpha = 0.25f), CircleShape),
          )
        }
        Box(
          modifier =
            Modifier.weight(1f)
              .height(40.dp)
              .clickable { onSetUseStroke(!activeStrokeOn) }
              .testTag("pencil_stroke_toggle"),
          contentAlignment = Alignment.CenterStart,
        ) {
          Text(
            text = if (activeStrokeOn) "Stroke: On" else "Stroke: Off",
            fontFamily = NeoEdSpaceMono,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            color = if (activeStrokeOn) RetroActiveInk else RetroBtnInk,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }

      // Fill chip: tap swatch to pick color / gradient, tap label to toggle Fill on/off
      Row(
        modifier =
          Modifier.weight(1f)
            .height(48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (activeFillOn) RetroActiveBottom else RetroBtnTop)
            .border(1.5.dp, NeoEdBlack, RoundedCornerShape(10.dp))
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Box(
          modifier =
            Modifier.minimumInteractiveComponentSize()
              .size(24.dp)
              .clip(CircleShape)
              .then(
                if (activeFillOn && selectedPath?.gradientHexEnd != null) {
                  Modifier.background(
                    Brush.linearGradient(
                      listOf(
                        parseHexColor(activeFillHex ?: "#0F172A"),
                        parseHexColor(selectedPath.gradientHexEnd ?: "#6366F1"),
                      )
                    )
                  )
                } else if (activeFillOn) {
                  Modifier.background(parseHexColor(activeFillHex ?: "#CBD5E1"))
                } else {
                  Modifier.background(Color.White)
                }
              )
              .border(2.dp, NeoEdBlack, CircleShape)
              .clickable(onClick = onOpenFillColor)
              .testTag("pencil_fill_color_swatch"),
          contentAlignment = Alignment.Center,
        ) {
          if (!activeFillOn) {
            Text("×", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFFDC2626))
          }
        }
        Box(
          modifier =
            Modifier.weight(1f)
              .height(40.dp)
              .clickable {
                onSetFillHex(if (activeFillOn) null else (uiState.pencilFillHex ?: activeStrokeHex))
              }
              .testTag("pencil_fill_toggle"),
          contentAlignment = Alignment.CenterStart,
        ) {
          Text(
            text = if (activeFillOn) "Fill: On" else "Fill: Off",
            fontFamily = NeoEdSpaceMono,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            color = if (activeFillOn) RetroActiveInk else RetroBtnInk,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }

      NeoEdButton(
        onClick = onToggleAutoClose,
        backgroundColor = if (uiState.pencilAutoClose) NeoEdYellow else RetroBtnTop,
        cornerRadius = 10.dp,
        shadowHeight = 2.dp,
        modifier = Modifier.height(48.dp).testTag("pencil_autoclose_toggle"),
      ) {
        Text(
          text = if (uiState.pencilAutoClose) "Close\nON" else "Close\nOFF",
          fontFamily = NeoEdSpaceMono,
          fontWeight = FontWeight.Bold,
          fontSize = 9.sp,
          lineHeight = 11.sp,
          color = NeoEdBlack,
          modifier = Modifier.padding(horizontal = 10.dp),
        )
      }
    }

    // Row 3: Width & Smoothness sliders
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text("WIDTH", fontFamily = NeoEdSpaceMono, fontWeight = FontWeight.Bold, fontSize = 9.sp, color = Color(0xFF52525B))
          Text("${strokeWidthDisplay.roundToInt()} px", fontFamily = NeoEdSpaceMono, fontWeight = FontWeight.Bold, fontSize = 9.sp, color = NeoEdBlack)
        }
        Slider(
          value = strokeWidthDisplay,
          onValueChange = onSetStrokeWidth,
          valueRange = 1f..40f,
          colors =
            SliderDefaults.colors(
              thumbColor = NeoEdYellow,
              activeTrackColor = NeoEdPurple,
              inactiveTrackColor = Color(0xFFE5E5E5),
            ),
          modifier = Modifier.height(30.dp).testTag("pencil_width_slider"),
        )
      }

      Column(modifier = Modifier.weight(1f)) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text("SMOOTH", fontFamily = NeoEdSpaceMono, fontWeight = FontWeight.Bold, fontSize = 9.sp, color = Color(0xFF52525B))
          Text("$smoothPct%", fontFamily = NeoEdSpaceMono, fontWeight = FontWeight.Bold, fontSize = 9.sp, color = NeoEdBlack)
        }
        Slider(
          value = uiState.pencilSmoothness,
          onValueChange = onSetSmoothness,
          valueRange = 0f..1f,
          colors =
            SliderDefaults.colors(
              thumbColor = NeoEdYellow,
              activeTrackColor = NeoEdPurple,
              inactiveTrackColor = Color(0xFFE5E5E5),
            ),
          modifier = Modifier.height(30.dp).testTag("pencil_smooth_slider"),
        )
      }
    }
  }
}
