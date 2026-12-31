package com.example.ui.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.BrushCategory
import com.example.model.BrushKind
import com.example.model.CustomBrushBitmapCache
import com.example.model.CustomBrushRenderMode
import com.example.model.CustomBrushVectorizer
import com.example.model.CustomImageBrush
import com.example.model.parseHexColor
import com.example.ui.components.BrushStrokeRenderer
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private val BRUSH_SWATCH_COLORS =
  listOf(
    "#0B1220",
    "#FFFFFF",
    "#EF4444",
    "#F97316",
    "#F5B400",
    "#22C55E",
    "#06B6D4",
  )

private val NeoInk = RetroBtnInk
private val NeoYellow = RetroActiveBottom

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NeoBrushStudioPanel(
  activeBrush: BrushKind?,
  isEraserActive: Boolean,
  showCustomizeOptions: Boolean,
  brushColorHex: String,
  brushStrokeWidthPx: Float,
  brushNibAngleDeg: Float,
  brushNibRoundnessPct: Float,
  customBrushes: List<CustomImageBrush> = emptyList(),
  selectedCustomBrushCategory: String? = null,
  activeCustomBrushId: String? = null,
  isExtractingCustomBrush: Boolean = false,
  customBrushStatusMessage: String? = null,
  artboardWidthPx: Int = 1080,
  onSelectBrush: (BrushKind) -> Unit,
  onSelectCustomBrush: (String) -> Unit = {},
  onSelectCustomBrushCategory: (String?) -> Unit = {},
  onImportBrushFromImage: () -> Unit = {},
  onImportAbrBrush: () -> Unit = {},
  onUpdateCustomBrush: (String, CustomBrushRenderMode?, Float?, Boolean?, Boolean?) -> Unit = { _, _, _, _, _ -> },
  onUpdateCustomBrushDynamics: (
    brushId: String,
    useSoftTip: Boolean?,
    spacingPct: Float?,
    scatterPct: Float?,
    scatterCount: Int?,
    sizeJitterPct: Float?,
    angleJitterPct: Float?,
    flowPct: Float?,
    flipX: Boolean?,
    flipY: Boolean?,
  ) -> Unit = { _, _, _, _, _, _, _, _, _, _ -> },
  onDeleteCustomBrush: (String) -> Unit = {},
  onDeleteCustomBrushCategory: (String) -> Unit = {},
  onSelectEraser: (Boolean) -> Unit,
  onSelectPencil: () -> Unit = {},
  onToggleCustomizeOptions: () -> Unit,
  onCloseCustomizeOptions: () -> Unit,
  onResetBrush: () -> Unit,
  onSetColor: (String) -> Unit,
  onSetWidth: (Float) -> Unit,
  onSetNibAngle: (Float) -> Unit,
  onSetNibRoundness: (Float) -> Unit,
  onOpenColorPanel: () -> Unit = {},
  onDone: () -> Unit,
  modifier: Modifier = Modifier,
) {
  var selectedCategory by remember(activeBrush) {
    mutableStateOf(activeBrush?.category ?: BrushCategory.ARTISTIC)
  }
  var pendingDeleteBrush by remember { mutableStateOf<CustomImageBrush?>(null) }
  var pendingDeleteCategory by remember { mutableStateOf<Pair<String, Int>?>(null) }

  val activeColor = parseHexColor(brushColorHex, NeoInk)
  val presets = remember(selectedCategory) {
    BrushKind.entries.filter { it.category == selectedCategory }
  }
  val displayBrush = activeBrush ?: presets.firstOrNull() ?: BrushKind.PEN
  val activeCustomBrush = remember(customBrushes, activeCustomBrushId) {
    if (activeCustomBrushId == null) null else customBrushes.firstOrNull { it.id == activeCustomBrushId }
  }
  val folderEntries = remember(customBrushes) {
    val map = LinkedHashMap<String, Pair<String, Int>>()
    for (b in customBrushes) {
      val label = b.category.trim().ifEmpty { "Custom" }
      val key = label.lowercase()
      val prev = map[key]
      if (prev == null) map[key] = label to 1
      else map[key] = prev.first to (prev.second + 1)
    }
    map.values.toList()
  }
  val effectiveFolder = remember(folderEntries, selectedCustomBrushCategory) {
    if (selectedCustomBrushCategory.isNullOrBlank()) null
    else folderEntries.firstOrNull { it.first.equals(selectedCustomBrushCategory, ignoreCase = true) }?.first
  }
  val visibleCustomBrushes = remember(customBrushes, effectiveFolder) {
    if (effectiveFolder == null) customBrushes
    else customBrushes.filter { it.category.trim().ifEmpty { "Custom" }.equals(effectiveFolder, ignoreCase = true) }
  }

  Column(
    modifier = modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 10.dp, vertical = 14.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    // Optional floating brush options card (dial + nib angle/roundness + From Image brush generator)
    AnimatedVisibility(visible = showCustomizeOptions && !isEraserActive) {
      Column(
        modifier =
          Modifier.fillMaxWidth()
            .heightIn(max = 360.dp)
            .softRaisedCard(cornerRadius = 20.dp, shadowOffsetY = 8.dp)
            .verticalScroll(rememberScrollState())
            .padding(12.dp)
            .testTag("brush_customize_panel"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text =
              if (activeCustomBrush != null) "${activeCustomBrush.name} OPTIONS".uppercase()
              else "${displayBrush.category.label} BRUSH OPTIONS".uppercase(),
            fontFamily = NeoEdSpaceMono,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            letterSpacing = 0.8.sp,
            color = RetroLabel,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
          )
          Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            if (activeCustomBrush != null) {
              NeoEdButton(
                onClick = { pendingDeleteBrush = activeCustomBrush },
                cornerRadius = 10.dp,
                shadowHeight = 2.dp,
                modifier = Modifier.height(32.dp).testTag("brush_custom_delete"),
              ) {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(3.dp),
                  modifier = Modifier.padding(horizontal = 7.dp),
                ) {
                  Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "Delete custom brush",
                    tint = Color(0xFFDC2626),
                    modifier = Modifier.size(14.dp),
                  )
                  Text(
                    text = "DEL",
                    fontFamily = NeoEdSpaceMono,
                    fontWeight = FontWeight.Bold,
                    fontSize = 9.sp,
                    color = Color(0xFFDC2626),
                  )
                }
              }
            } else {
              NeoEdButton(
                onClick = onResetBrush,
                cornerRadius = 10.dp,
                shadowHeight = 2.dp,
                modifier = Modifier.height(32.dp).testTag("brush_options_reset"),
              ) {
                Text(
                  text = "RESET",
                  fontFamily = NeoEdSpaceMono,
                  fontWeight = FontWeight.Bold,
                  fontSize = 9.5.sp,
                  letterSpacing = 0.4.sp,
                  color = RetroBtnInk,
                  modifier = Modifier.padding(horizontal = 8.dp),
                )
              }
            }
            NeoEdButton(
              onClick = onCloseCustomizeOptions,
              backgroundColor = RetroPuBottom,
              cornerRadius = 10.dp,
              shadowHeight = 2.dp,
              modifier = Modifier.height(32.dp).testTag("brush_options_close"),
            ) {
              Text(
                text = "OK",
                fontFamily = NeoEdSpaceMono,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
                letterSpacing = 0.4.sp,
                color = RetroPuInk,
                modifier = Modifier.padding(horizontal = 10.dp),
              )
            }
          }
        }

        // Dual import row: Image-to-Vector Brush & Photoshop .ABR Brush Pack (both zero-permission)
        if (isExtractingCustomBrush) {
          NeoEdButton(
            onClick = {},
            backgroundColor = RetroWell,
            cornerRadius = 12.dp,
            shadowHeight = 0.dp,
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("brush_import_loading"),
          ) {
            Row(
              modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.Center,
            ) {
              CircularProgressIndicator(
                strokeWidth = 2.dp,
                color = RetroBtnInk,
                modifier = Modifier.size(16.dp),
              )
              Spacer(Modifier.width(8.dp))
              Text(
                text = (customBrushStatusMessage ?: "PROCESSING BRUSH…").uppercase(),
                fontFamily = NeoEdSpaceMono,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
                letterSpacing = 0.5.sp,
                color = RetroBtnInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        } else {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            NeoEdButton(
              onClick = onImportBrushFromImage,
              backgroundColor = RetroActiveBottom,
              cornerRadius = 12.dp,
              shadowHeight = 2.dp,
              modifier = Modifier.weight(1f).height(48.dp).testTag("brush_create_from_image"),
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier.padding(horizontal = 6.dp),
              ) {
                Icon(
                  imageVector = Icons.Rounded.AddPhotoAlternate,
                  contentDescription = "Create brush from image",
                  tint = RetroActiveInk,
                  modifier = Modifier.size(17.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                  text = "FROM IMAGE",
                  fontFamily = NeoEdSpaceMono,
                  fontWeight = FontWeight.Bold,
                  fontSize = 9.5.sp,
                  letterSpacing = 0.3.sp,
                  color = RetroActiveInk,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
            }
            NeoEdButton(
              onClick = onImportAbrBrush,
              backgroundColor = Color(0xFF0F172A),
              cornerRadius = 12.dp,
              shadowHeight = 2.dp,
              modifier = Modifier.weight(1f).height(48.dp).testTag("brush_import_abr"),
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier.padding(horizontal = 6.dp),
              ) {
                Icon(
                  imageVector = Icons.Rounded.FileOpen,
                  contentDescription = "Import Photoshop ABR brush",
                  tint = Color.White,
                  modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                  text = "IMPORT .ABR",
                  fontFamily = NeoEdSpaceMono,
                  fontWeight = FontWeight.Bold,
                  fontSize = 9.5.sp,
                  letterSpacing = 0.3.sp,
                  color = Color.White,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
            }
          }
        }

        if (activeCustomBrush != null) {
          // Live custom brush stamp + stroke preview
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            CustomBrushStampThumb(
              brush = activeCustomBrush,
              tintColor = activeColor,
              modifier =
                Modifier.size(64.dp)
                  .softWellSurface(cornerRadius = 10.dp)
                  .padding(6.dp)
                  .testTag("brush_custom_stamp_preview"),
            )
            CustomBrushStrokePreview(
              brush = activeCustomBrush,
              color = activeColor,
              strokeWidthPx = brushStrokeWidthPx.coerceIn(10f, 34f),
              angleDeg = brushNibAngleDeg,
              modifier =
                Modifier.weight(1f)
                  .height(64.dp)
                  .softWellSurface(cornerRadius = 10.dp)
                  .padding(horizontal = 8.dp, vertical = 6.dp)
                  .testTag("brush_custom_stroke_preview"),
            )
          }

          // Mode / Rotation toggle row
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            val isStretch = activeCustomBrush.renderMode == CustomBrushRenderMode.STRETCH
            NeoEdButton(
              onClick = {
                onUpdateCustomBrush(
                  activeCustomBrush.id,
                  if (isStretch) CustomBrushRenderMode.STAMP else CustomBrushRenderMode.STRETCH,
                  null,
                  null,
                  null,
                )
              },
              backgroundColor = if (isStretch) RetroActiveBottom else RetroBtnTop,
              cornerRadius = 9.dp,
              shadowHeight = if (isStretch) 0.dp else 2.dp,
              modifier = Modifier.weight(1f).height(40.dp).testTag("brush_custom_mode_toggle"),
            ) {
              Text(
                text = if (isStretch) "MODE: STRETCH" else "MODE: STAMP",
                fontFamily = NeoEdSpaceMono,
                fontWeight = FontWeight.Bold,
                fontSize = 8.5.sp,
                color = if (isStretch) RetroActiveInk else RetroBtnInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp),
              )
            }
            if (!isStretch) {
              NeoEdButton(
                onClick = {
                  onUpdateCustomBrush(
                    activeCustomBrush.id,
                    null,
                    null,
                    !activeCustomBrush.followPath,
                    null,
                  )
                },
                backgroundColor = if (activeCustomBrush.followPath) RetroActiveBottom else RetroBtnTop,
                cornerRadius = 9.dp,
                shadowHeight = if (activeCustomBrush.followPath) 0.dp else 2.dp,
                modifier = Modifier.weight(1f).height(40.dp).testTag("brush_custom_follow_toggle"),
              ) {
                Text(
                  text = if (activeCustomBrush.followPath) "FOLLOW PATH" else "FIXED ANGLE",
                  fontFamily = NeoEdSpaceMono,
                  fontWeight = FontWeight.Bold,
                  fontSize = 8.5.sp,
                  color = if (activeCustomBrush.followPath) RetroActiveInk else RetroBtnInk,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                  modifier = Modifier.padding(horizontal = 4.dp),
                )
              }
            }
          }

          // Color mode chips: Original image colors, Pure crisp vector black, or custom tint swatch
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            val isImageMode = !activeCustomBrush.tintWithColor
            val isPureBlackHex = brushColorHex.equals("#000000", ignoreCase = true)
            val isBlackMode = activeCustomBrush.tintWithColor && isPureBlackHex
            val isTintMode = activeCustomBrush.tintWithColor && !isPureBlackHex

            NeoEdButton(
              onClick = {
                onUpdateCustomBrush(activeCustomBrush.id, null, null, null, false)
              },
              backgroundColor = if (isImageMode) RetroActiveBottom else RetroBtnTop,
              cornerRadius = 9.dp,
              shadowHeight = if (isImageMode) 0.dp else 2.dp,
              modifier = Modifier.weight(1f).height(40.dp).testTag("brush_custom_color_image"),
            ) {
              Text(
                text = "IMAGE",
                fontFamily = NeoEdSpaceMono,
                fontWeight = FontWeight.Bold,
                fontSize = 8.5.sp,
                color = if (isImageMode) RetroActiveInk else RetroBtnInk,
                maxLines = 1,
              )
            }
            NeoEdButton(
              onClick = {
                onUpdateCustomBrush(activeCustomBrush.id, null, null, null, true)
                onSetColor("#000000")
              },
              backgroundColor = if (isBlackMode) Color(0xFF0F172A) else RetroBtnTop,
              cornerRadius = 9.dp,
              shadowHeight = if (isBlackMode) 0.dp else 2.dp,
              modifier = Modifier.weight(1f).height(40.dp).testTag("brush_custom_color_black"),
            ) {
              Text(
                text = "BLACK",
                fontFamily = NeoEdSpaceMono,
                fontWeight = FontWeight.Bold,
                fontSize = 8.5.sp,
                color = if (isBlackMode) Color.White else RetroBtnInk,
                maxLines = 1,
              )
            }
            NeoEdButton(
              onClick = {
                onUpdateCustomBrush(activeCustomBrush.id, null, null, null, true)
                if (isPureBlackHex || isTintMode) {
                  onOpenColorPanel()
                }
              },
              backgroundColor = if (isTintMode) RetroActiveBottom else RetroBtnTop,
              cornerRadius = 9.dp,
              shadowHeight = if (isTintMode) 0.dp else 2.dp,
              modifier = Modifier.weight(1f).height(40.dp).testTag("brush_custom_color_tint"),
            ) {
              Text(
                text = "COLOR",
                fontFamily = NeoEdSpaceMono,
                fontWeight = FontWeight.Bold,
                fontSize = 8.5.sp,
                color = if (isTintMode) RetroActiveInk else RetroBtnInk,
                maxLines = 1,
              )
            }
          }

          if (activeCustomBrush.renderMode == CustomBrushRenderMode.STAMP) {
            if (activeCustomBrush.isPhotoshopBrush) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
              ) {
                NeoEdButton(
                  onClick = {
                    onUpdateCustomBrushDynamics(
                      activeCustomBrush.id,
                      !activeCustomBrush.useSoftTip,
                      null, null, null, null, null, null, null, null,
                    )
                  },
                  backgroundColor = if (activeCustomBrush.useSoftTip) Color(0xFF0F172A) else RetroActiveBottom,
                  cornerRadius = 9.dp,
                  shadowHeight = 0.dp,
                  modifier = Modifier.weight(1f).height(36.dp).testTag("brush_ps_tip_toggle"),
                ) {
                  Text(
                    text = if (activeCustomBrush.useSoftTip) "PS TIP: SOFT" else "PS TIP: VECTOR",
                    fontFamily = NeoEdSpaceMono,
                    fontWeight = FontWeight.Bold,
                    fontSize = 8.sp,
                    color = if (activeCustomBrush.useSoftTip) Color.White else RetroActiveInk,
                    maxLines = 1,
                  )
                }
                NeoEdButton(
                  onClick = {
                    onUpdateCustomBrushDynamics(
                      activeCustomBrush.id,
                      null, null, null, null, null, null, null,
                      !activeCustomBrush.flipX, null,
                    )
                  },
                  backgroundColor = if (activeCustomBrush.flipX) RetroActiveBottom else RetroBtnTop,
                  cornerRadius = 9.dp,
                  shadowHeight = if (activeCustomBrush.flipX) 0.dp else 2.dp,
                  modifier = Modifier.width(64.dp).height(36.dp).testTag("brush_ps_flip_x"),
                ) {
                  Text(
                    text = "FLIP X",
                    fontFamily = NeoEdSpaceMono,
                    fontWeight = FontWeight.Bold,
                    fontSize = 8.sp,
                    color = if (activeCustomBrush.flipX) RetroActiveInk else RetroBtnInk,
                    maxLines = 1,
                  )
                }
              }
            }
            BrushOptionSliderRow(
              label = "SPACING",
              valueText = "${activeCustomBrush.spacingPct.roundToInt()}%",
              value = activeCustomBrush.spacingPct,
              range = 5f..200f,
              onValueChange = { onUpdateCustomBrushDynamics(activeCustomBrush.id, null, it, null, null, null, null, null, null, null) },
              testTag = "brush_custom_spacing_slider",
            )
            BrushOptionSliderRow(
              label = "ANGLE",
              valueText = "${brushNibAngleDeg.roundToInt()}°",
              value = brushNibAngleDeg,
              range = -180f..180f,
              onValueChange = onSetNibAngle,
              testTag = "brush_angle_slider",
            )
            if (activeCustomBrush.isPhotoshopBrush) {
              BrushOptionSliderRow(
                label = "ROUND",
                valueText = "${brushNibRoundnessPct.roundToInt()}%",
                value = brushNibRoundnessPct,
                range = 10f..100f,
                onValueChange = onSetNibRoundness,
                testTag = "brush_ps_roundness_slider",
              )
              BrushOptionSliderRow(
                label = "SCATTER",
                valueText = "${activeCustomBrush.scatterPct.roundToInt()}%",
                value = activeCustomBrush.scatterPct,
                range = 0f..250f,
                onValueChange = {
                  onUpdateCustomBrushDynamics(activeCustomBrush.id, null, null, it, if (it > 1f && activeCustomBrush.scatterCount < 2) 2 else null, null, null, null, null, null)
                },
                testTag = "brush_ps_scatter_slider",
              )
              BrushOptionSliderRow(
                label = "SZ JIT",
                valueText = "${activeCustomBrush.sizeJitterPct.roundToInt()}%",
                value = activeCustomBrush.sizeJitterPct,
                range = 0f..100f,
                onValueChange = {
                  onUpdateCustomBrushDynamics(activeCustomBrush.id, null, null, null, null, it, null, null, null, null)
                },
                testTag = "brush_ps_size_jitter_slider",
              )
              BrushOptionSliderRow(
                label = "AN JIT",
                valueText = "${activeCustomBrush.angleJitterPct.roundToInt()}%",
                value = activeCustomBrush.angleJitterPct,
                range = 0f..100f,
                onValueChange = {
                  onUpdateCustomBrushDynamics(activeCustomBrush.id, null, null, null, null, null, it, null, null, null)
                },
                testTag = "brush_ps_angle_jitter_slider",
              )
              BrushOptionSliderRow(
                label = "FLOW",
                valueText = "${activeCustomBrush.flowPct.roundToInt()}%",
                value = activeCustomBrush.flowPct,
                range = 10f..100f,
                onValueChange = {
                  onUpdateCustomBrushDynamics(activeCustomBrush.id, null, null, null, null, null, null, it, null, null)
                },
                testTag = "brush_ps_flow_slider",
              )
            }
          }
          val maxBrushWidth = artboardWidthPx.toFloat().coerceAtLeast(1080f)
          val halfBrushWidth = (maxBrushWidth * 0.5f).roundToInt().toFloat()
          BrushOptionSliderRow(
            label = "SIZE",
            valueText = "${brushStrokeWidthPx.roundToInt()} pt",
            value = brushStrokeWidthPx.coerceIn(8f, maxBrushWidth),
            range = 8f..maxBrushWidth,
            onValueChange = onSetWidth,
            testTag = "brush_size_slider",
          )
          // Quick size presets up to half / full artboard width
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            listOf(
              "64" to 64f,
              "240" to 240f,
              "HALF" to halfBrushWidth,
              "FULL" to maxBrushWidth,
            ).forEach { (presetLabel, presetValue) ->
              val isPresetActive = kotlin.math.abs(brushStrokeWidthPx - presetValue) < 12f
              NeoEdButton(
                onClick = { onSetWidth(presetValue) },
                backgroundColor = if (isPresetActive) RetroActiveBottom else RetroBtnTop,
                cornerRadius = 9.dp,
                shadowHeight = if (isPresetActive) 0.dp else 2.dp,
                modifier =
                  Modifier.weight(1f)
                    .height(36.dp)
                    .testTag("brush_size_preset_${presetLabel.lowercase()}"),
              ) {
                Text(
                  text = presetLabel,
                  fontFamily = NeoEdSpaceMono,
                  fontWeight = FontWeight.Bold,
                  fontSize = 8.5.sp,
                  color = if (isPresetActive) RetroActiveInk else RetroBtnInk,
                  maxLines = 1,
                )
              }
            }
          }
        } else {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            NibAngleRoundnessDial(
              angleDeg = brushNibAngleDeg,
              roundnessPct = brushNibRoundnessPct,
              color = activeColor,
              onAngleChange = onSetNibAngle,
              onRoundnessChange = onSetNibRoundness,
              modifier = Modifier.size(76.dp).testTag("brush_nib_dial"),
            )

            ThreeNibOptionsPreview(
              angleDeg = brushNibAngleDeg,
              roundnessPct = brushNibRoundnessPct,
              sizePt = brushStrokeWidthPx,
              widthMultiplier = displayBrush.widthMultiplier,
              color = activeColor,
              modifier =
                Modifier.weight(1f)
                  .height(76.dp)
                  .softWellSurface(cornerRadius = 10.dp)
                  .padding(horizontal = 10.dp, vertical = 8.dp)
                  .testTag("brush_three_nib_preview"),
            )
          }

          BrushOptionSliderRow(
            label = "ANGLE",
            valueText = "${brushNibAngleDeg.roundToInt()}°",
            value = brushNibAngleDeg,
            range = -180f..180f,
            onValueChange = onSetNibAngle,
            testTag = "brush_angle_slider",
          )
          BrushOptionSliderRow(
            label = "ROUNDNESS",
            valueText = "${brushNibRoundnessPct.roundToInt()}%",
            value = brushNibRoundnessPct,
            range = 1f..100f,
            onValueChange = onSetNibRoundness,
            testTag = "brush_roundness_slider",
          )
          BrushOptionSliderRow(
            label = "SIZE",
            valueText = "${brushStrokeWidthPx.roundToInt()} pt",
            value = brushStrokeWidthPx,
            range = 1f..100f,
            onValueChange = onSetWidth,
            testTag = "brush_size_slider",
          )
        }
      }
    }

    // Main Retro Brush Panel (.bp)
    Column(
      modifier =
        Modifier.fillMaxWidth()
          .softRaisedCard(cornerRadius = 20.dp, shadowOffsetY = 10.dp)
          .padding(10.dp)
          .testTag("neo_brush_studio_panel"),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      // Row 1: 4 category tabs + orange Done button (.dn)
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
      ) {
        BrushCategory.entries.forEach { cat ->
          val isSelected = !isEraserActive && activeCustomBrush == null && selectedCategory == cat
          NeoEdButton(
            onClick = {
              selectedCategory = cat
              val target = BrushKind.entries.firstOrNull { it.category == cat } ?: BrushKind.PEN
              if (activeBrush?.category != cat || isEraserActive || activeCustomBrush != null) {
                onSelectBrush(target)
              }
            },
            backgroundColor = if (isSelected) RetroActiveBottom else RetroBtnTop,
            cornerRadius = 10.dp,
            shadowHeight = if (isSelected) 0.dp else 2.dp,
            modifier =
              Modifier.weight(1f)
                .height(38.dp)
                .testTag("brush_cat_${cat.name.lowercase()}"),
          ) {
            Text(
              text = cat.label.uppercase(),
              fontFamily = NeoEdSpaceMono,
              fontWeight = FontWeight.Bold,
              fontSize = 8.5.sp,
              letterSpacing = (-0.2).sp,
              color = if (isSelected) RetroActiveInk else RetroBtnInk,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.padding(horizontal = 2.dp),
            )
          }
        }

        NeoEdButton(
          onClick = onDone,
          backgroundColor = RetroPuBottom,
          cornerRadius = 10.dp,
          shadowHeight = 2.dp,
          modifier = Modifier.width(74.dp).height(38.dp).testTag("brush_done_button"),
        ) {
          Text(
            text = "✓ DONE",
            fontFamily = NeoEdSpaceMono,
            fontWeight = FontWeight.Bold,
            fontSize = 9.5.sp,
            letterSpacing = 0.2.sp,
            color = RetroPuInk,
            maxLines = 1,
          )
        }
      }

      // Row 2: 3 wave preview presets + Options + Eraser
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        presets.take(3).forEach { preset ->
          val selected = !isEraserActive && activeCustomBrush == null && activeBrush == preset
          NeoEdButton(
            onClick = { onSelectBrush(preset) },
            backgroundColor = if (selected) RetroActiveBottom else RetroBtnTop,
            cornerRadius = 10.dp,
            shadowHeight = if (selected) 0.dp else 2.dp,
            modifier = Modifier.weight(1f).height(50.dp).testTag("brush_preset_${preset.name.lowercase()}"),
          ) {
            Column(
              modifier = Modifier.fillMaxSize().padding(horizontal = 3.dp, vertical = 6.dp),
              verticalArrangement = Arrangement.SpaceBetween,
              horizontalAlignment = Alignment.CenterHorizontally,
            ) {
              Canvas(modifier = Modifier.fillMaxWidth().height(16.dp)) {
                val previewPts =
                  (0..28).map { idx ->
                    val t = idx / 28f
                    Offset(size.width * (0.06f + 0.88f * t), size.height * (0.55f - 0.30f * sin(t * 2f * PI.toFloat())))
                  }
                with(BrushStrokeRenderer) {
                  drawBrushStroke(
                    points = previewPts,
                    brushKind = preset,
                    baseColor = if (preset == BrushKind.HIGHLIGHTER) Color(0xFFEAB308) else Color.Black,
                    strokeWidthPx = 6f,
                    nibAngleDeg = if (selected) brushNibAngleDeg else preset.defaultNibAngleDeg,
                    nibRoundnessPct = if (selected) brushNibRoundnessPct else preset.defaultNibRoundnessPct,
                  )
                }
              }
              Text(
                text = preset.label.uppercase(),
                fontFamily = NeoEdSpaceMono,
                fontWeight = FontWeight.Bold,
                fontSize = 8.5.sp,
                letterSpacing = (-0.1).sp,
                color = if (selected) RetroActiveInk else RetroBtnInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }

        NeoEdButton(
          onClick = onToggleCustomizeOptions,
          backgroundColor = if (showCustomizeOptions && !isEraserActive) RetroActiveBottom else RetroBtnTop,
          cornerRadius = 10.dp,
          shadowHeight = if (showCustomizeOptions && !isEraserActive) 0.dp else 2.dp,
          modifier = Modifier.weight(0.75f).height(50.dp).testTag("brush_customize_button"),
        ) {
          Column(
            modifier = Modifier.padding(horizontal = 2.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
          ) {
            Text(
              text = "⚙",
              fontSize = 13.sp,
              color = if (showCustomizeOptions && !isEraserActive) RetroActiveInk else RetroBtnInk,
            )
            Text(
              text = "OPTIONS",
              fontFamily = NeoEdSpaceMono,
              fontWeight = FontWeight.Bold,
              fontSize = 7.5.sp,
              letterSpacing = (-0.2).sp,
              color = if (showCustomizeOptions && !isEraserActive) RetroActiveInk else RetroBtnInk,
              maxLines = 1,
            )
          }
        }

        NeoEdButton(
          onClick = onSelectPencil,
          backgroundColor = RetroBtnTop,
          cornerRadius = 10.dp,
          shadowHeight = 2.dp,
          modifier = Modifier.weight(0.75f).height(50.dp).testTag("brush_pencil_button"),
        ) {
          Column(
            modifier = Modifier.padding(horizontal = 2.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
          ) {
            Text(
              text = "✎",
              fontSize = 13.sp,
              color = RetroBtnInk,
            )
            Text(
              text = "PENCIL",
              fontFamily = NeoEdSpaceMono,
              fontWeight = FontWeight.Bold,
              fontSize = 7.5.sp,
              letterSpacing = (-0.2).sp,
              color = RetroBtnInk,
              maxLines = 1,
            )
          }
        }

        NeoEdButton(
          onClick = { onSelectEraser(!isEraserActive) },
          backgroundColor = if (isEraserActive) RetroActiveBottom else RetroBtnTop,
          cornerRadius = 10.dp,
          shadowHeight = if (isEraserActive) 0.dp else 2.dp,
          modifier = Modifier.weight(0.75f).height(50.dp).testTag("brush_eraser_button"),
        ) {
          Column(
            modifier = Modifier.padding(horizontal = 2.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
          ) {
            Text(
              text = "⌫",
              fontSize = 13.sp,
              color = if (isEraserActive) RetroActiveInk else RetroBtnInk,
            )
            Text(
              text = "ERASER",
              fontFamily = NeoEdSpaceMono,
              fontWeight = FontWeight.Bold,
              fontSize = 7.5.sp,
              letterSpacing = (-0.2).sp,
              color = if (isEraserActive) RetroActiveInk else RetroBtnInk,
              maxLines = 1,
            )
          }
        }
      }

      // Saved Image & Photoshop (.abr) Brush Folders + Filtered Tiles Strip
      if (!isEraserActive && customBrushes.isNotEmpty()) {
        // Folder / Category Chips Row
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          LazyRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            item(key = "__all_folders__") {
              val isAllSelected = effectiveFolder == null
              NeoEdButton(
                onClick = { onSelectCustomBrushCategory(null) },
                backgroundColor = if (isAllSelected) RetroActiveBottom else RetroWell,
                cornerRadius = 8.dp,
                shadowHeight = if (isAllSelected) 0.dp else 1.dp,
                modifier = Modifier.height(34.dp).testTag("brush_folder_all"),
              ) {
                Text(
                  text = "ALL (${customBrushes.size})",
                  fontFamily = NeoEdSpaceMono,
                  fontWeight = FontWeight.Bold,
                  fontSize = 8.5.sp,
                  color = if (isAllSelected) RetroActiveInk else RetroBtnInk,
                  maxLines = 1,
                  modifier = Modifier.padding(horizontal = 9.dp),
                )
              }
            }

            items(items = folderEntries, key = { it.first }) { (folderName, count) ->
              val isFolderSel = effectiveFolder?.equals(folderName, ignoreCase = true) == true
              NeoEdButton(
                onClick = { onSelectCustomBrushCategory(folderName) },
                backgroundColor = if (isFolderSel) Color(0xFF0F172A) else RetroBtnTop,
                cornerRadius = 8.dp,
                shadowHeight = if (isFolderSel) 0.dp else 1.dp,
                modifier =
                  Modifier.height(34.dp)
                    .testTag("brush_folder_${folderName.lowercase().replace(Regex("[^a-z0-9]+"), "_")}"),
              ) {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(4.dp),
                  modifier = Modifier.padding(horizontal = 8.dp),
                ) {
                  Icon(
                    imageVector = if (isFolderSel) Icons.Rounded.FolderOpen else Icons.Rounded.Folder,
                    contentDescription = null,
                    tint = if (isFolderSel) RetroActiveBottom else Color(0xFF475569),
                    modifier = Modifier.size(13.dp),
                  )
                  Text(
                    text = folderName.uppercase(),
                    fontFamily = NeoEdSpaceMono,
                    fontWeight = FontWeight.Bold,
                    fontSize = 8.5.sp,
                    color = if (isFolderSel) Color.White else RetroBtnInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 112.dp),
                  )
                  Text(
                    text = "($count)",
                    fontFamily = NeoEdSpaceMono,
                    fontWeight = FontWeight.Bold,
                    fontSize = 8.sp,
                    color = if (isFolderSel) Color(0xFFCBD5E1) else RetroLabel,
                    maxLines = 1,
                  )
                }
              }
            }
          }

          if (effectiveFolder != null) {
            val selectedCount =
              folderEntries.firstOrNull { it.first.equals(effectiveFolder, ignoreCase = true) }?.second
                ?: visibleCustomBrushes.size
            IconButton(
              onClick = { pendingDeleteCategory = effectiveFolder to selectedCount },
              modifier = Modifier.testTag("brush_folder_delete_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.DeleteOutline,
                contentDescription = "Delete brush folder $effectiveFolder",
                tint = Color(0xFFDC2626),
                modifier = Modifier.size(20.dp),
              )
            }
          }
        }

        // Brush Tiles Strip (virtualized LazyRow filtered by selected folder)
        LazyRow(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          item(key = "__add_image__") {
            NeoEdButton(
              onClick = { if (!isExtractingCustomBrush) onImportBrushFromImage() },
              backgroundColor = RetroBtnTop,
              cornerRadius = 10.dp,
              shadowHeight = 2.dp,
              modifier = Modifier.width(52.dp).height(48.dp).testTag("brush_strip_add_image"),
            ) {
              Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
              ) {
                Icon(
                  imageVector = Icons.Rounded.AddPhotoAlternate,
                  contentDescription = "Add brush from image",
                  tint = RetroBtnInk,
                  modifier = Modifier.size(16.dp),
                )
                Text(
                  text = "+IMG",
                  fontFamily = NeoEdSpaceMono,
                  fontWeight = FontWeight.Bold,
                  fontSize = 7.5.sp,
                  color = RetroBtnInk,
                  maxLines = 1,
                )
              }
            }
          }

          item(key = "__add_abr__") {
            NeoEdButton(
              onClick = { if (!isExtractingCustomBrush) onImportAbrBrush() },
              backgroundColor = Color(0xFF0F172A),
              cornerRadius = 10.dp,
              shadowHeight = 2.dp,
              modifier = Modifier.width(52.dp).height(48.dp).testTag("brush_strip_add_abr"),
            ) {
              Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
              ) {
                Icon(
                  imageVector = Icons.Rounded.FileOpen,
                  contentDescription = "Import Photoshop ABR brush",
                  tint = Color.White,
                  modifier = Modifier.size(15.dp),
                )
                Text(
                  text = "+ABR",
                  fontFamily = NeoEdSpaceMono,
                  fontWeight = FontWeight.Bold,
                  fontSize = 7.5.sp,
                  color = Color.White,
                  maxLines = 1,
                )
              }
            }
          }

          if (activeCustomBrush != null) {
            item(key = "__delete_selected__") {
              NeoEdButton(
                onClick = { pendingDeleteBrush = activeCustomBrush },
                backgroundColor = Color(0xFFFEE2E2),
                borderColor = Color(0xFFFCA5A5),
                cornerRadius = 10.dp,
                shadowHeight = 2.dp,
                modifier = Modifier.width(48.dp).height(48.dp).testTag("brush_strip_delete_selected"),
              ) {
                Column(
                  horizontalAlignment = Alignment.CenterHorizontally,
                  verticalArrangement = Arrangement.Center,
                ) {
                  Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "Delete selected brush ${activeCustomBrush.name}",
                    tint = Color(0xFFDC2626),
                    modifier = Modifier.size(16.dp),
                  )
                  Text(
                    text = "DEL",
                    fontFamily = NeoEdSpaceMono,
                    fontWeight = FontWeight.Bold,
                    fontSize = 7.sp,
                    color = Color(0xFFDC2626),
                    maxLines = 1,
                  )
                }
              }
            }
          }

          items(items = visibleCustomBrushes, key = { it.id }) { custom ->
            val isSel = activeCustomBrushId == custom.id
            Surface(
              shape = RoundedCornerShape(10.dp),
              color = if (isSel) RetroActiveBottom else RetroBtnTop,
              border =
                BorderStroke(
                  width = if (isSel) 1.5.dp else 1.dp,
                  color = if (isSel) Color(0xFF141413) else Color(0xFFCBD5E1),
                ),
              shadowElevation = if (isSel) 0.dp else 2.dp,
              modifier =
                Modifier.width(88.dp)
                  .height(48.dp)
                  .clip(RoundedCornerShape(10.dp))
                  .combinedClickable(
                    onClick = { onSelectCustomBrush(custom.id) },
                    onLongClick = { pendingDeleteBrush = custom },
                  )
                  .testTag("brush_custom_${custom.id}"),
            ) {
              Box(modifier = Modifier.fillMaxSize()) {
                Column(
                  modifier = Modifier.fillMaxSize().padding(horizontal = 5.dp, vertical = 4.dp),
                  verticalArrangement = Arrangement.SpaceBetween,
                  horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                  val previewColor =
                    remember(isSel, activeColor, custom.dominantColorHex) {
                      if (isSel) activeColor else parseHexColor(custom.dominantColorHex, NeoInk)
                    }
                  CustomBrushStrokePreview(
                    brush = custom,
                    color = previewColor,
                    strokeWidthPx = 11f,
                    angleDeg = 0f,
                    modifier = Modifier.fillMaxWidth().height(20.dp),
                  )
                  Text(
                    text = custom.name.uppercase(),
                    fontFamily = NeoEdSpaceMono,
                    fontWeight = FontWeight.Bold,
                    fontSize = 7.5.sp,
                    color = if (isSel) RetroActiveInk else RetroBtnInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                  )
                }
                if (custom.isPhotoshopBrush) {
                  Box(
                    modifier =
                      Modifier.align(Alignment.TopEnd)
                        .padding(2.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0xFF0F172A))
                        .padding(horizontal = 3.dp, vertical = 1.dp),
                  ) {
                    Text(
                      text = "PS",
                      fontFamily = NeoEdSpaceMono,
                      fontWeight = FontWeight.Bold,
                      fontSize = 6.sp,
                      color = Color.White,
                      maxLines = 1,
                    )
                  }
                }
              }
            }
          }
        }
      }

      // Row 3: 7 circular 30dp color dots + conic-gradient custom dot (.dots)
      if (!isEraserActive) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          BRUSH_SWATCH_COLORS.forEach { hex ->
            val isSelected = brushColorHex.equals(hex, ignoreCase = true)
            Box(
              modifier =
                Modifier.weight(1f)
                  .height(40.dp)
                  .clickable { onSetColor(hex) }
                  .testTag("brush_color_${hex.removePrefix("#")}"),
              contentAlignment = Alignment.Center,
            ) {
              Box(
                modifier =
                  Modifier.size(30.dp)
                    .then(
                      if (isSelected) {
                        Modifier.border(3.dp, RetroFocusAmber, CircleShape).padding(3.dp)
                      } else {
                        Modifier
                      }
                    )
                    .clip(CircleShape)
                    .background(parseHexColor(hex, NeoInk))
                    .border(2.dp, RetroSwatchBorder, CircleShape),
              )
            }
          }

          val isCustomColor = BRUSH_SWATCH_COLORS.none { it.equals(brushColorHex, ignoreCase = true) }
          Box(
            modifier =
              Modifier.weight(1f)
                .height(40.dp)
                .clickable { onOpenColorPanel() }
                .testTag("brush_color_custom_toggle"),
            contentAlignment = Alignment.Center,
          ) {
            Box(
              modifier =
                Modifier.size(30.dp)
                  .then(
                    if (isCustomColor) {
                      Modifier.border(3.dp, RetroFocusAmber, CircleShape).padding(3.dp)
                    } else {
                      Modifier
                    }
                  )
                  .clip(CircleShape)
                  .background(
                    androidx.compose.ui.graphics.Brush.sweepGradient(
                      listOf(
                        Color(0xFFFF0000),
                        Color(0xFFFFFF00),
                        Color(0xFF00FF00),
                        Color(0xFF00FFFF),
                        Color(0xFF0000FF),
                        Color(0xFFFF00FF),
                        Color(0xFFFF0000),
                      )
                    )
                  )
                  .border(2.dp, RetroSwatchBorder, CircleShape),
            )
          }
        }
      }
    }
  }

  pendingDeleteBrush?.let { brushToDelete ->
    AlertDialog(
      onDismissRequest = { pendingDeleteBrush = null },
      containerColor = Color(0xFFF4F1EA),
      title = {
        Text(
          text = "DELETE BRUSH?",
          fontFamily = NeoEdSpaceMono,
          fontWeight = FontWeight.Bold,
          fontSize = 14.sp,
          color = RetroBtnInk,
        )
      },
      text = {
        Text(
          text = "Remove \"${brushToDelete.name}\" from your library permanently?",
          fontFamily = NeoEdSpaceMono,
          fontSize = 11.5.sp,
          color = Color(0xFF475569),
        )
      },
      confirmButton = {
        TextButton(
          onClick = {
            pendingDeleteBrush = null
            onDeleteCustomBrush(brushToDelete.id)
          },
          modifier = Modifier.testTag("confirm_delete_brush_button"),
        ) {
          Text(
            text = "DELETE",
            fontFamily = NeoEdSpaceMono,
            fontWeight = FontWeight.Bold,
            color = Color(0xFFDC2626),
          )
        }
      },
      dismissButton = {
        TextButton(
          onClick = { pendingDeleteBrush = null },
          modifier = Modifier.testTag("cancel_delete_brush_button"),
        ) {
          Text(
            text = "CANCEL",
            fontFamily = NeoEdSpaceMono,
            fontWeight = FontWeight.Bold,
            color = RetroBtnInk,
          )
        }
      },
    )
  }

  pendingDeleteCategory?.let { (folderName, count) ->
    AlertDialog(
      onDismissRequest = { pendingDeleteCategory = null },
      containerColor = Color(0xFFF4F1EA),
      title = {
        Text(
          text = "DELETE FOLDER?",
          fontFamily = NeoEdSpaceMono,
          fontWeight = FontWeight.Bold,
          fontSize = 14.sp,
          color = RetroBtnInk,
        )
      },
      text = {
        Text(
          text =
            "Delete folder \"$folderName\" and all $count brush${if (count == 1) "" else "es"} inside it?",
          fontFamily = NeoEdSpaceMono,
          fontSize = 11.5.sp,
          color = Color(0xFF475569),
        )
      },
      confirmButton = {
        TextButton(
          onClick = {
            pendingDeleteCategory = null
            onDeleteCustomBrushCategory(folderName)
          },
          modifier = Modifier.testTag("confirm_delete_folder_button"),
        ) {
          Text(
            text = "DELETE ALL",
            fontFamily = NeoEdSpaceMono,
            fontWeight = FontWeight.Bold,
            color = Color(0xFFDC2626),
          )
        }
      },
      dismissButton = {
        TextButton(
          onClick = { pendingDeleteCategory = null },
          modifier = Modifier.testTag("cancel_delete_folder_button"),
        ) {
          Text(
            text = "CANCEL",
            fontFamily = NeoEdSpaceMono,
            fontWeight = FontWeight.Bold,
            color = RetroBtnInk,
          )
        }
      },
    )
  }
}

@Composable
private fun CustomBrushStampThumb(
  brush: CustomImageBrush,
  tintColor: Color,
  modifier: Modifier = Modifier,
) {
  val vecPaint =
    remember {
      android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.FILL
      }
    }
  val bmpPaint =
    remember {
      android.graphics.Paint(
        android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG
      )
    }
  val srcRect = remember { android.graphics.Rect() }
  val dstRect = remember { android.graphics.RectF() }
  val pureRgb = remember(tintColor) { tintColor.copy(alpha = 1f).toArgb() and 0x00FFFFFF }
  val tintFilter =
    remember(brush.tintWithColor, pureRgb) {
      if (brush.tintWithColor && pureRgb != 0x000000) {
        android.graphics.PorterDuffColorFilter(
          (0xFF shl 24) or pureRgb,
          android.graphics.PorterDuff.Mode.SRC_IN,
        )
      } else {
        null
      }
    }
  val vectorArt =
    remember(brush.stampFilePath, brush.useSoftTip) {
      if (brush.useSoftTip) null else CustomBrushVectorizer.getOrTrace(brush.stampFilePath)
    }
  val bmp =
    remember(brush.stampFilePath, brush.tintWithColor, brush.useSoftTip) {
      if (brush.tintWithColor && !brush.useSoftTip) {
        CustomBrushBitmapCache.getVectorMaskBitmap(brush.stampFilePath)
          ?: CustomBrushBitmapCache.getAndroidBitmap(brush.stampFilePath)
      } else {
        CustomBrushBitmapCache.getAndroidBitmap(brush.stampFilePath)
      }
    }

  Spacer(
    modifier =
      modifier.drawWithCache {
        val refW = (bmp?.width ?: brush.widthPx).toFloat().coerceAtLeast(1f)
        val refH = (bmp?.height ?: brush.heightPx).toFloat().coerceAtLeast(1f)
        val aspect = refW / refH
        val maxW = size.width
        val maxH = size.height
        val drawW: Float
        val drawH: Float
        if (aspect >= maxW / maxH.coerceAtLeast(1f)) {
          drawW = maxW
          drawH = (maxW / aspect).coerceAtLeast(1f)
        } else {
          drawH = maxH
          drawW = (maxH * aspect).coerceAtLeast(1f)
        }
        val flatPath =
          if (!brush.useSoftTip && vectorArt != null && !vectorArt.isEmpty) {
            vectorArt.buildFlatPath(drawW, drawH)
          } else {
            null
          }
        if (bmp != null) {
          srcRect.set(0, 0, bmp.width, bmp.height)
        }
        dstRect.set(-drawW / 2f, -drawH / 2f, drawW / 2f, drawH / 2f)

        onDrawBehind {
          val nc = drawContext.canvas.nativeCanvas
          nc.save()
          nc.translate(maxW / 2f, maxH / 2f)
          if (flatPath != null) {
            if (brush.tintWithColor || bmp == null) {
              vecPaint.color = (0xFF shl 24) or pureRgb
              nc.drawPath(flatPath, vecPaint)
            } else {
              nc.clipPath(flatPath)
              bmpPaint.colorFilter = null
              nc.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
            }
          } else if (bmp != null) {
            bmpPaint.colorFilter = tintFilter
            nc.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
          }
          nc.restore()
        }
      }
  )
}

@Composable
private fun CustomBrushStrokePreview(
  brush: CustomImageBrush,
  color: Color,
  strokeWidthPx: Float,
  angleDeg: Float,
  modifier: Modifier = Modifier,
) {
  Spacer(
    modifier =
      modifier.drawWithCache {
        val pts =
          List(23) { idx ->
            val t = idx / 22f
            Offset(
              size.width * (0.08f + 0.84f * t),
              size.height * (0.50f - 0.24f * sin(t * 2f * PI.toFloat())),
            )
          }
        val maxPreviewWidth = strokeWidthPx.coerceAtMost(size.height * 0.72f)
        onDrawBehind {
          with(BrushStrokeRenderer) {
            drawBrushStroke(
              points = pts,
              brushKind = BrushKind.MARKER,
              baseColor = color,
              strokeWidthPx = maxPreviewWidth,
              nibAngleDeg = angleDeg,
              nibRoundnessPct = brush.defaultRoundnessPct,
              customBrushStampPath = brush.stampFilePath,
              customBrushSpacingPct = brush.spacingPct,
              customBrushFollowPath = brush.followPath,
              customBrushTintWithColor = brush.tintWithColor,
              customBrushMode = brush.renderMode.name,
              customBrushUseSoftTip = brush.useSoftTip,
              customBrushScatterPct = brush.scatterPct,
              customBrushScatterCount = brush.scatterCount,
              customBrushSizeJitterPct = brush.sizeJitterPct,
              customBrushAngleJitterPct = brush.angleJitterPct,
              customBrushFlowPct = brush.flowPct,
              customBrushFlipX = brush.flipX,
              customBrushFlipY = brush.flipY,
              customBrushSeed = brush.id.hashCode(),
              isLivePreview = true,
            )
          }
        }
      }
  )
}

@Composable
private fun ThreeNibOptionsPreview(
  angleDeg: Float,
  roundnessPct: Float,
  sizePt: Float,
  widthMultiplier: Float,
  color: Color,
  modifier: Modifier = Modifier,
) {
  Canvas(modifier = modifier) {
    val roundFrac = (roundnessPct.coerceIn(1f, 100f) / 100f)
    val baseScaled =
      ((sizePt * widthMultiplier).coerceIn(1f, 100f) / 100f * size.minDimension * 0.96f)
        .coerceIn(6f, size.minDimension * 0.96f)
    val scales = floatArrayOf(0.55f, 1.0f, 0.55f)
    val alphas = floatArrayOf(0.42f, 1.0f, 0.42f)
    val centers = floatArrayOf(size.width * 0.20f, size.width * 0.50f, size.width * 0.80f)
    val cy = size.height * 0.5f

    for (i in 0..2) {
      val cx = centers[i]
      val w = (baseScaled * scales[i]).coerceAtLeast(4f)
      val h = (w * roundFrac).coerceAtLeast(1.8f)
      rotate(degrees = -angleDeg, pivot = Offset(cx, cy)) {
        drawOval(
          color = color.copy(alpha = alphas[i]),
          topLeft = Offset(cx - w / 2f, cy - h / 2f),
          size = Size(w, h),
        )
      }
    }
  }
}

@Composable
private fun BrushOptionSliderRow(
  label: String,
  valueText: String,
  value: Float,
  range: ClosedFloatingPointRange<Float>,
  onValueChange: (Float) -> Unit,
  testTag: String,
) {
  Row(
    modifier = Modifier.fillMaxWidth().height(36.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Text(
      text = label,
      fontFamily = NeoEdSpaceMono,
      fontWeight = FontWeight.Bold,
      fontSize = 9.5.sp,
      letterSpacing = 0.4.sp,
      color = RetroLabel,
      maxLines = 1,
      modifier = Modifier.width(66.dp),
    )
    Slider(
      value = value.coerceIn(range.start, range.endInclusive),
      onValueChange = onValueChange,
      valueRange = range,
      colors =
        SliderDefaults.colors(
          thumbColor = RetroPuBottom,
          activeTrackColor = RetroPuBottom,
          inactiveTrackColor = RetroWell,
        ),
      modifier = Modifier.weight(1f).testTag(testTag),
    )
    Box(
      modifier = Modifier.width(56.dp).softWellSurface(cornerRadius = 8.dp).padding(vertical = 4.dp),
      contentAlignment = Alignment.Center,
    ) {
      Text(
        text = valueText,
        fontFamily = NeoEdSpaceMono,
        fontWeight = FontWeight.Bold,
        fontSize = 10.sp,
        color = RetroBtnInk,
        maxLines = 1,
      )
    }
  }
}

@Composable
private fun NibAngleRoundnessDial(
  angleDeg: Float,
  roundnessPct: Float,
  color: Color,
  onAngleChange: (Float) -> Unit,
  onRoundnessChange: (Float) -> Unit,
  modifier: Modifier = Modifier,
) {
  Surface(
    shape = RoundedCornerShape(14.dp),
    color = SoftWell,
    border = BorderStroke(1.dp, SoftHairline),
    modifier =
      modifier.pointerInput(Unit) {
        detectDragGestures { change, _ ->
          change.consume()
          val cx = size.width / 2f
          val cy = size.height / 2f
          val dx = change.position.x - cx
          val dy = change.position.y - cy
          val dist = hypot(dx, dy)
          if (dist > 4f) {
            val newAngle = Math.toDegrees(atan2(-dy.toDouble(), dx.toDouble())).toFloat().coerceIn(-180f, 180f)
            onAngleChange(newAngle)
          }
          val maxR = (size.width.coerceAtMost(size.height) / 2f).coerceAtLeast(1f)
          val pct = ((dist / maxR) * 100f).coerceIn(1f, 100f)
          onRoundnessChange(pct)
        }
      },
  ) {
    Canvas(modifier = Modifier.fillMaxSize().padding(8.dp)) {
      val cx = size.width / 2f
      val cy = size.height / 2f
      val r = size.minDimension / 2f
      val dash = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))
      drawLine(Color(0xFFCBD5E1), Offset(0f, cy), Offset(size.width, cy), strokeWidth = 1f, pathEffect = dash)
      drawLine(Color(0xFFCBD5E1), Offset(cx, 0f), Offset(cx, size.height), strokeWidth = 1f, pathEffect = dash)
      drawCircle(Color(0xFFE2E8F0), radius = r * 0.92f, center = Offset(cx, cy), style = Stroke(1.2f))

      val ovalW = r * 1.65f
      val ovalH = (ovalW * (roundnessPct.coerceIn(1f, 100f) / 100f)).coerceAtLeast(2.5f)
      rotate(degrees = -angleDeg, pivot = Offset(cx, cy)) {
        drawOval(
          color = color.copy(alpha = 0.22f),
          topLeft = Offset(cx - ovalW / 2f, cy - ovalH / 2f),
          size = Size(ovalW, ovalH),
        )
        drawOval(
          color = NeoInk,
          topLeft = Offset(cx - ovalW / 2f, cy - ovalH / 2f),
          size = Size(ovalW, ovalH),
          style = Stroke(width = 2f),
        )
        drawLine(Color(0xFF4F46E5), Offset(cx - ovalW / 2f, cy), Offset(cx + ovalW / 2f, cy), strokeWidth = 2f)
      }
      val rad = -angleDeg * (PI.toFloat() / 180f)
      val handleX = cx + cos(rad) * (ovalW / 2f)
      val handleY = cy + sin(rad) * (ovalW / 2f)
      drawCircle(NeoYellow, radius = 5f, center = Offset(handleX, handleY))
      drawCircle(NeoInk, radius = 5f, center = Offset(handleX, handleY), style = Stroke(1.5f))
    }
  }
}
