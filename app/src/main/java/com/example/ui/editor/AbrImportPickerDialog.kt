package com.example.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.model.AbrBrushEntry
import com.example.model.AbrPackParseResult
import kotlin.math.roundToInt

/**
 * Interactive picker shown when the user imports a Photoshop `.abr` brush pack containing
 * multiple brush tips so they can preview and add selected brushes (or all at once).
 */
@Composable
fun AbrImportPickerDialog(
  pack: AbrPackParseResult,
  onConfirm: (Set<String>) -> Unit,
  onDismiss: () -> Unit,
) {
  var selectedIds by remember(pack) {
    mutableStateOf(pack.brushes.map { it.tempId }.toSet())
  }

  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    Column(
      modifier =
        Modifier.fillMaxWidth(0.92f)
          .heightIn(max = 620.dp)
          .softRaisedCard(cornerRadius = 22.dp, shadowOffsetY = 12.dp)
          .padding(14.dp)
          .testTag("abr_import_picker_dialog"),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      // Header
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "PHOTOSHOP .ABR PACK",
            fontFamily = NeoEdSpaceMono,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
            letterSpacing = 0.8.sp,
            color = RetroBtnInk,
            maxLines = 1,
          )
          Text(
            text = "${pack.packName} · ${pack.brushes.size} brushes (v${pack.abrVersion})",
            fontFamily = NeoEdSpaceMono,
            fontSize = 9.sp,
            color = RetroLabel,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        IconButton(
          onClick = onDismiss,
          modifier = Modifier.testTag("abr_import_close_btn"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Close,
            contentDescription = "Close ABR picker",
            tint = RetroBtnInk,
          )
        }
      }

      // Quick select row
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        NeoEdButton(
          onClick = { selectedIds = pack.brushes.map { it.tempId }.toSet() },
          cornerRadius = 9.dp,
          shadowHeight = 2.dp,
          modifier = Modifier.height(36.dp).testTag("abr_select_all_btn"),
        ) {
          Text(
            text = "ALL",
            fontFamily = NeoEdSpaceMono,
            fontWeight = FontWeight.Bold,
            fontSize = 9.sp,
            color = RetroBtnInk,
            modifier = Modifier.padding(horizontal = 12.dp),
          )
        }
        NeoEdButton(
          onClick = { selectedIds = emptySet() },
          cornerRadius = 9.dp,
          shadowHeight = 2.dp,
          modifier = Modifier.height(36.dp).testTag("abr_select_clear_btn"),
        ) {
          Text(
            text = "CLEAR",
            fontFamily = NeoEdSpaceMono,
            fontWeight = FontWeight.Bold,
            fontSize = 9.sp,
            color = RetroBtnInk,
            modifier = Modifier.padding(horizontal = 12.dp),
          )
        }
        Spacer(Modifier.weight(1f))
        Text(
          text = "${selectedIds.size}/${pack.brushes.size} selected",
          fontFamily = NeoEdSpaceMono,
          fontSize = 9.sp,
          color = RetroLabel,
        )
      }

      // Brush tips grid
      LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 96.dp),
        contentPadding = PaddingValues(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.weight(1f, fill = false).fillMaxWidth(),
      ) {
        items(pack.brushes, key = { it.tempId }) { entry ->
          val isSelected = entry.tempId in selectedIds
          AbrBrushGridTile(
            entry = entry,
            selected = isSelected,
            onToggle = {
              selectedIds =
                if (isSelected) selectedIds - entry.tempId
                else selectedIds + entry.tempId
            },
          )
        }
      }

      // Confirm action button
      NeoEdButton(
        onClick = { if (selectedIds.isNotEmpty()) onConfirm(selectedIds) },
        backgroundColor = if (selectedIds.isNotEmpty()) RetroPuBottom else RetroWell,
        cornerRadius = 12.dp,
        shadowHeight = if (selectedIds.isNotEmpty()) 2.dp else 0.dp,
        modifier = Modifier.fillMaxWidth().height(48.dp).testTag("abr_confirm_import_btn"),
      ) {
        Text(
          text =
            if (selectedIds.isEmpty()) "SELECT AT LEAST 1 BRUSH"
            else "ADD ${selectedIds.size} PHOTOSHOP BRUSH${if (selectedIds.size == 1) "" else "ES"}",
          fontFamily = NeoEdSpaceMono,
          fontWeight = FontWeight.Bold,
          fontSize = 10.sp,
          letterSpacing = 0.5.sp,
          color = if (selectedIds.isNotEmpty()) RetroPuInk else RetroLabel,
          maxLines = 1,
        )
      }
    }
  }
}

@Composable
private fun AbrBrushGridTile(
  entry: AbrBrushEntry,
  selected: Boolean,
  onToggle: () -> Unit,
) {
  val previewImg = remember(entry.tempId) { entry.previewBitmap.asImageBitmap() }
  val borderColor = if (selected) RetroFocusAmber else SoftHairline
  val bgColor = if (selected) Color(0xFFFFFBEB) else Color.White

  Column(
    modifier =
      Modifier.fillMaxWidth()
        .clip(RoundedCornerShape(12.dp))
        .background(bgColor)
        .border(if (selected) 2.dp else 1.dp, borderColor, RoundedCornerShape(12.dp))
        .clickable(onClick = onToggle)
        .padding(6.dp)
        .testTag("abr_brush_tile_${entry.tempId}"),
    verticalArrangement = Arrangement.spacedBy(4.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Box(
      modifier =
        Modifier.fillMaxWidth()
          .aspectRatio(1f)
          .clip(RoundedCornerShape(8.dp))
          .background(Color(0xFFF3F4F6))
          .padding(6.dp),
    ) {
      Canvas(modifier = Modifier.fillMaxSize()) {
        val aspect = previewImg.width.toFloat() / previewImg.height.toFloat().coerceAtLeast(1f)
        val drawW: Float
        val drawH: Float
        if (aspect >= size.width / size.height.coerceAtLeast(1f)) {
          drawW = size.width
          drawH = (size.width / aspect).coerceAtLeast(1f)
        } else {
          drawH = size.height
          drawW = (size.height * aspect).coerceAtLeast(1f)
        }
        val ox = ((size.width - drawW) / 2f).roundToInt()
        val oy = ((size.height - drawH) / 2f).roundToInt()
        drawImage(
          image = previewImg,
          srcOffset = IntOffset.Zero,
          srcSize = IntSize(previewImg.width, previewImg.height),
          dstOffset = IntOffset(ox, oy),
          dstSize = IntSize(drawW.roundToInt().coerceAtLeast(1), drawH.roundToInt().coerceAtLeast(1)),
        )
      }
      if (selected) {
        Box(
          modifier =
            Modifier.align(Alignment.TopEnd)
              .size(18.dp)
              .clip(CircleShape)
              .background(RetroFocusAmber),
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            imageVector = Icons.Rounded.Check,
            contentDescription = "Selected",
            tint = Color.White,
            modifier = Modifier.size(12.dp),
          )
        }
      }
    }
    Text(
      text = entry.name,
      fontFamily = NeoEdSpaceMono,
      fontWeight = FontWeight.Bold,
      fontSize = 8.sp,
      color = RetroBtnInk,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(
        text = "${entry.spacingPct.roundToInt()}% sp",
        fontFamily = NeoEdSpaceMono,
        fontSize = 7.sp,
        color = RetroLabel,
        maxLines = 1,
      )
      if (entry.scatterPct > 1f) {
        Text(
          text = "· SCAT",
          fontFamily = NeoEdSpaceMono,
          fontSize = 7.sp,
          color = Color(0xFFB45309),
          maxLines = 1,
        )
      }
    }
  }
}
