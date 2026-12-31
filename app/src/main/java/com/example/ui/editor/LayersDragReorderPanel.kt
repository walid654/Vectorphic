package com.example.ui.editor

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.example.model.CanvasElement
import com.example.model.ClipGroupElement
import com.example.model.DrawStrokeElement
import com.example.model.ImageElement
import com.example.model.ShapeElement
import com.example.model.StudioFonts
import com.example.model.TableElement
import com.example.model.TextElement
import com.example.model.VectorIconElement
import com.example.model.VectorPathElement
import com.example.model.parseHexColor
import com.example.ui.components.BrushStrokeRenderer
import com.example.ui.components.drawVectorIconElement
import com.example.ui.components.drawVectorPath
import com.example.ui.components.drawVectorShape
import com.example.ui.components.rememberDecodedImageBitmap
import com.example.ui.theme.LocalStudioPalette
import kotlin.math.min

/**
 * Canva-style animated drag-and-drop Layers panel:
 * - No Up/Down arrow buttons; only Drag Grip, Live Visual Preview, Eye (Visibility), and Lock.
 * - Live miniature rendering of Text, Shapes, Pen/Pencil vector paths, Icons, Brush strokes, and Images.
 * - Smooth spring-animated drag lifting and live sibling card swapping.
 */
@Composable
fun LayersDragReorderPanel(
  pageElements: List<CanvasElement>,
  backgroundColorHex: String,
  selectedIds: Set<String>,
  primary: CanvasElement,
  onSelectElement: (String) -> Unit,
  onMoveLayer: (String, Int) -> Unit,
  onToggleElementVisibility: (String) -> Unit,
  onToggleElementLock: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val palette = LocalStudioPalette.current
  val density = LocalDensity.current
  val haptic = LocalHapticFeedback.current
  val listState = rememberLazyListState()

  var layerTab by remember { mutableIntStateOf(0) }

  // Top of panel = frontmost element (last index in pageElements)
  val sourceElements =
    remember(pageElements, layerTab, primary) {
      val reversed = pageElements.asReversed()
      if (layerTab == 0) {
        reversed
      } else {
        reversed.filter { el ->
          el.id == primary.id ||
            (el.x < primary.x + primary.width &&
              el.x + el.width > primary.x &&
              el.y < primary.y + primary.height &&
              el.y + el.height > primary.y)
        }
      }
    }

  var localOrder by remember { mutableStateOf(sourceElements) }
  var draggingId by remember { mutableStateOf<String?>(null) }
  var dragOffsetY by remember { mutableFloatStateOf(0f) }
  var dragStartSlotId by remember { mutableStateOf<String?>(null) }
  var dragStartOrder by remember { mutableStateOf<List<CanvasElement>>(emptyList()) }

  val latestPageElements by rememberUpdatedState(pageElements)
  val latestOnMoveLayer by rememberUpdatedState(onMoveLayer)

  LaunchedEffect(sourceElements, draggingId) {
    if (draggingId == null) {
      localOrder = sourceElements
    }
  }

  val cardHeightDp = 58.dp
  val spacingDp = 8.dp
  val stepPx = with(density) { (cardHeightDp + spacingDp).toPx() }

  fun beginDrag(el: CanvasElement) {
    draggingId = el.id
    dragOffsetY = 0f
    dragStartSlotId = el.id
    dragStartOrder = localOrder
    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
  }

  fun onDragDelta(deltaY: Float) {
    val activeId = draggingId ?: return
    val currentIdx = localOrder.indexOfFirst { it.id == activeId }
    if (currentIdx == -1) return

    dragOffsetY += deltaY
    val threshold = stepPx * 0.52f

    var idx = currentIdx
    val mutable = localOrder.toMutableList()
    var swapped = false

    while (dragOffsetY > threshold && idx < mutable.lastIndex) {
      val next = mutable[idx + 1]
      mutable[idx + 1] = mutable[idx]
      mutable[idx] = next
      idx++
      dragOffsetY -= stepPx
      swapped = true
    }
    while (dragOffsetY < -threshold && idx > 0) {
      val prev = mutable[idx - 1]
      mutable[idx - 1] = mutable[idx]
      mutable[idx] = prev
      idx--
      dragOffsetY += stepPx
      swapped = true
    }

    if (swapped) {
      localOrder = mutable
      haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }
  }

  fun finishDrag() {
    val activeId = draggingId
    if (activeId != null) {
      val finalDisplayIdx = localOrder.indexOfFirst { it.id == activeId }
      val originalDisplayIdx = dragStartOrder.indexOfFirst { it.id == activeId }
      if (finalDisplayIdx != -1 && originalDisplayIdx != -1 && finalDisplayIdx != originalDisplayIdx) {
        // Element whose slot we took in the original display list
        val slotOccupantId = dragStartOrder.getOrNull(finalDisplayIdx)?.id
        val currentPage = latestPageElements
        val oldPageIdx = currentPage.indexOfFirst { it.id == activeId }
        val targetPageIdx = slotOccupantId?.let { id -> currentPage.indexOfFirst { it.id == id } } ?: -1
        if (oldPageIdx != -1 && targetPageIdx != -1 && targetPageIdx != oldPageIdx) {
          latestOnMoveLayer(activeId, targetPageIdx - oldPageIdx)
        }
      }
    }
    draggingId = null
    dragOffsetY = 0f
    dragStartSlotId = null
    dragStartOrder = emptyList()
  }

  Column(modifier = modifier.fillMaxWidth().testTag("layers_drag_panel")) {
    TabRow(selectedTabIndex = layerTab) {
      Tab(
        selected = layerTab == 0,
        onClick = { layerTab = 0 },
        text = { Text("All") },
        modifier = Modifier.testTag("layers_tab_all"),
      )
      Tab(
        selected = layerTab == 1,
        onClick = { layerTab = 1 },
        text = { Text("Overlapping") },
        modifier = Modifier.testTag("layers_tab_overlapping"),
      )
    }

    LazyColumn(
      state = listState,
      modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
      contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
      verticalArrangement = Arrangement.spacedBy(spacingDp),
      userScrollEnabled = draggingId == null,
    ) {
      itemsIndexed(items = localOrder, key = { _, el -> el.id }) { _, el ->
        val isSel = el.id in selectedIds
        val isDragging = draggingId == el.id
        val scale by animateFloatAsState(
          targetValue = if (isDragging) 1.03f else 1f,
          animationSpec = spring(dampingRatio = 0.72f, stiffness = 500f),
          label = "layer_drag_scale",
        )
        val elevation by animateDpAsState(
          targetValue = if (isDragging) 10.dp else 0.dp,
          animationSpec = spring(stiffness = Spring.StiffnessMedium),
          label = "layer_drag_elevation",
        )

        val borderColor =
          when {
            isDragging -> RetroFocusAmber
            isSel -> RetroFocusAmber
            else -> palette.homeCardBorder
          }
        val cardBg =
          when {
            isDragging -> Color.White
            isSel -> Color(0xFFFFFBEB)
            else -> Color(0xFFF3F4F6)
          }

        Box(
          modifier =
            Modifier.fillMaxWidth()
              .height(cardHeightDp)
              .zIndex(if (isDragging) 10f else 0f)
              .then(
                if (isDragging) Modifier else Modifier.animateItem(
                  fadeInSpec = null,
                  fadeOutSpec = null,
                  placementSpec = spring(dampingRatio = 0.78f, stiffness = 420f),
                )
              )
              .graphicsLayer {
                translationY = if (isDragging) dragOffsetY else 0f
                scaleX = scale
                scaleY = scale
              }
              .shadow(elevation, RoundedCornerShape(12.dp), clip = false)
              .clip(RoundedCornerShape(12.dp))
              .background(cardBg, RoundedCornerShape(12.dp))
              .border(
                width = if (isSel || isDragging) 2.dp else 1.dp,
                color = borderColor,
                shape = RoundedCornerShape(12.dp),
              )
              .pointerInput(el.id) {
                detectDragGesturesAfterLongPress(
                  onDragStart = { beginDrag(el) },
                  onDrag = { change, dragAmount ->
                    change.consume()
                    onDragDelta(dragAmount.y)
                  },
                  onDragEnd = { finishDrag() },
                  onDragCancel = { finishDrag() },
                )
              }
              .clickable { onSelectElement(el.id) }
              .testTag("layer_item_${el.id}"),
        ) {
          Row(
            modifier =
              Modifier.fillMaxSize()
                .alpha(if (el.isVisible) 1f else 0.45f),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            // Left: 6-dot Drag Handle (instant drag without needing long-press)
            Box(
              modifier =
                Modifier.width(44.dp)
                  .fillMaxHeight()
                  .pointerInput(el.id) {
                    detectDragGestures(
                      onDragStart = { beginDrag(el) },
                      onDrag = { change, dragAmount ->
                        change.consume()
                        onDragDelta(dragAmount.y)
                      },
                      onDragEnd = { finishDrag() },
                      onDragCancel = { finishDrag() },
                    )
                  }
                  .testTag("layer_drag_handle_${el.id}"),
              contentAlignment = Alignment.Center,
            ) {
              Icon(
                imageVector = Icons.Rounded.DragIndicator,
                contentDescription = "Drag to reorder layer",
                tint = if (isDragging || isSel) NeoEdBlack else Color(0xFF6B7280),
                modifier = Modifier.size(20.dp),
              )
            }

            // Center: Actual Live Miniature Preview (Text / Shape / Vector / Brush / Image)
            Box(
              modifier =
                Modifier.weight(1f)
                  .fillMaxHeight()
                  .padding(horizontal = 4.dp, vertical = 6.dp),
              contentAlignment = Alignment.Center,
            ) {
              LayerLiveThumbnail(element = el)
            }

            // Right: ONLY Visibility (Eye) and Lock icons — no Up/Down arrows
            Row(
              verticalAlignment = Alignment.CenterVertically,
              modifier = Modifier.padding(end = 2.dp),
            ) {
              IconButton(
                onClick = { onToggleElementVisibility(el.id) },
                modifier = Modifier.minimumInteractiveComponentSize().size(40.dp).testTag("layer_visibility_${el.id}"),
              ) {
                Icon(
                  imageVector = if (el.isVisible) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                  contentDescription = if (el.isVisible) "Hide layer" else "Show layer",
                  tint = if (el.isVisible) NeoEdBlack else Color(0xFF9CA3AF),
                  modifier = Modifier.size(18.dp),
                )
              }
              IconButton(
                onClick = { onToggleElementLock(el.id) },
                modifier = Modifier.minimumInteractiveComponentSize().size(40.dp).testTag("layer_lock_${el.id}"),
              ) {
                Icon(
                  imageVector = if (el.isLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                  contentDescription = if (el.isLocked) "Unlock layer" else "Lock layer",
                  tint = if (el.isLocked) RetroFocusAmber else Color(0xFF6B7280),
                  modifier = Modifier.size(17.dp),
                )
              }
            }
          }
        }
      }

      // Subtle non-draggable Artboard Background bar at bottom (matching reference video)
      item(key = "__artboard_bg_preview__") {
        val bgColor = parseHexColor(backgroundColorHex, Color.White)
        Row(
          modifier =
            Modifier.fillMaxWidth()
              .height(44.dp)
              .clip(RoundedCornerShape(10.dp))
              .background(Color(0xFFE5E7EB))
              .padding(horizontal = 14.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.Center,
        ) {
          Box(
            modifier =
              Modifier.width(74.dp)
                .height(26.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(bgColor)
                .border(1.dp, Color(0xFFD1D5DB), RoundedCornerShape(5.dp)),
          )
        }
      }
    }
  }
}

/**
 * Renders an authentic miniature visual preview of any [CanvasElement] directly inside its Layer card
 * so the user can recognize every Text, Shape, Pen/Pencil path, Icon, Brush stroke, or Image at a glance.
 */
@Composable
private fun LayerLiveThumbnail(element: CanvasElement) {
  val context = LocalContext.current
  when (element) {
    is TextElement -> {
      val resolvedFamily = remember(context, element.fontFamilyKey) {
        StudioFonts.resolveComposeFontFamily(context, element.fontFamilyKey)
      }
      val textColor = parseHexColor(element.colorHex, Color(0xFF111827))
      val needsDarkPill = textColor.luminance() > 0.78f
      Box(
        modifier =
          Modifier.then(
            if (needsDarkPill) {
              Modifier.clip(RoundedCornerShape(6.dp))
                .background(Color(0xFF1F2937))
                .padding(horizontal = 10.dp, vertical = 4.dp)
            } else {
              Modifier.padding(horizontal = 4.dp)
            }
          ),
        contentAlignment = Alignment.Center,
      ) {
        Text(
          text = element.text.ifBlank { element.name }.replace('\n', ' '),
          fontFamily = resolvedFamily,
          fontWeight = if (element.isBold) FontWeight.Bold else FontWeight.Medium,
          fontStyle = if (element.isItalic) FontStyle.Italic else FontStyle.Normal,
          fontSize = 15.sp,
          color = textColor,
          textAlign = TextAlign.Center,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }

    is ShapeElement -> {
      val elW = element.width.coerceAtLeast(1f)
      val elH = element.height.coerceAtLeast(1f)
      val aspect = (elW / elH).coerceIn(0.35f, 3.2f)
      val fillIsLight = parseHexColor(element.fillColorHex, Color(0xFFCBD5E1)).luminance() > 0.85f &&
        element.strokeWidthDp <= 0.1f
      Box(
        modifier =
          Modifier.fillMaxHeight()
            .then(
              if (fillIsLight) Modifier.background(Color(0xFFD1D5DB), RoundedCornerShape(6.dp)).padding(4.dp)
              else Modifier
            ),
        contentAlignment = Alignment.Center,
      ) {
        Canvas(
          modifier =
            Modifier.size(
              width = (38.dp * aspect).coerceIn(22.dp, 120.dp),
              height = 38.dp,
            ).graphicsLayer { rotationZ = element.rotationDeg }
        ) {
          val scale = min(size.width / elW, size.height / elH)
          drawVectorShape(element, scale)
        }
      }
    }

    is VectorPathElement -> {
      val elW = element.width.coerceAtLeast(1f)
      val elH = element.height.coerceAtLeast(1f)
      val aspect = (elW / elH).coerceIn(0.4f, 3.4f)
      Canvas(
        modifier =
          Modifier.size(
            width = (38.dp * aspect).coerceIn(28.dp, 128.dp),
            height = 38.dp,
          ).graphicsLayer { rotationZ = element.rotationDeg }
      ) {
        val scale = min(size.width / elW, size.height / elH)
        drawVectorPath(element, scale.coerceAtLeast(0.05f))
      }
    }

    is VectorIconElement -> {
      val elW = element.width.coerceAtLeast(1f)
      val elH = element.height.coerceAtLeast(1f)
      Canvas(
        modifier = Modifier.size(38.dp).graphicsLayer { rotationZ = element.rotationDeg }
      ) {
        val scale = min(size.width / elW, size.height / elH)
        drawVectorIconElement(element, scale)
      }
    }

    is DrawStrokeElement -> {
      val elW = element.width.coerceAtLeast(1f)
      val elH = element.height.coerceAtLeast(1f)
      val aspect = (elW / elH).coerceIn(0.4f, 3.4f)
      Canvas(
        modifier =
          Modifier.size(
            width = (38.dp * aspect).coerceIn(32.dp, 128.dp),
            height = 38.dp,
          )
      ) {
        val pts = element.points.map { Offset(it.xFraction * size.width, it.yFraction * size.height) }
        if (pts.isNotEmpty()) {
          val scale = min(size.width / elW, size.height / elH)
          with(BrushStrokeRenderer) {
            drawBrushStroke(
              points = pts,
              brushKind = element.brushKind,
              baseColor = parseHexColor(element.colorHex, Color(0xFF111827)),
              strokeWidthPx = (element.strokeWidthPx * scale).coerceAtLeast(2.5f),
              nibAngleDeg = element.nibAngleDeg,
              nibRoundnessPct = element.nibRoundnessPct,
              customBrushStampPath = element.customBrushStampPath,
              customBrushSpacingPct = element.customBrushSpacingPct,
              customBrushFollowPath = element.customBrushFollowPath,
              customBrushTintWithColor = element.customBrushTintWithColor,
              customBrushMode = element.customBrushMode,
              customBrushUseSoftTip = element.customBrushUseSoftTip,
              customBrushScatterPct = element.customBrushScatterPct,
              customBrushScatterCount = element.customBrushScatterCount,
              customBrushSizeJitterPct = element.customBrushSizeJitterPct,
              customBrushAngleJitterPct = element.customBrushAngleJitterPct,
              customBrushFlowPct = element.customBrushFlowPct,
              customBrushFlipX = element.customBrushFlipX,
              customBrushFlipY = element.customBrushFlipY,
              customBrushSeed = element.customBrushSeed,
            )
          }
        }
      }
    }

    is ImageElement -> {
      val img = rememberDecodedImageBitmap(element.localFilePath, maxDim = 256)
      if (img != null) {
        Image(
          bitmap = img,
          contentDescription = element.altText.ifBlank { element.name },
          contentScale = ContentScale.Fit,
          modifier =
            Modifier.height(42.dp)
              .clip(RoundedCornerShape(6.dp))
              .border(1.dp, Color(0xFFD1D5DB), RoundedCornerShape(6.dp)),
        )
      } else {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Icon(Icons.Rounded.PhotoLibrary, contentDescription = null, modifier = Modifier.size(18.dp), tint = NeoEdBlack)
          Text(
            text = element.name,
            style = MaterialTheme.typography.labelMedium,
            color = NeoEdBlack,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }

    is TableElement -> {
      val rows = element.rows.coerceIn(1, 5)
      val cols = element.columns.coerceIn(1, 5)
      val borderC = parseHexColor(element.borderColorHex, Color(0xFF475569))
      val fillC = parseHexColor(element.fillColorHex, Color.White)
      Canvas(modifier = Modifier.size(width = 64.dp, height = 36.dp)) {
        drawRect(color = fillC, size = size)
        val cw = size.width / cols
        val ch = size.height / rows
        for (r in 0..rows) {
          drawLine(borderC, Offset(0f, r * ch), Offset(size.width, r * ch), strokeWidth = 1.5f)
        }
        for (c in 0..cols) {
          drawLine(borderC, Offset(c * cw, 0f), Offset(c * cw, size.height), strokeWidth = 1.5f)
        }
      }
    }

    is ClipGroupElement -> {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Icon(Icons.Rounded.Layers, contentDescription = null, modifier = Modifier.size(18.dp), tint = NeoEdBlack)
        Text(
          text = element.name.ifBlank { "Mask Group" },
          style = MaterialTheme.typography.labelMedium,
          color = NeoEdBlack,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}
