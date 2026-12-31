package com.example.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Minimal Illustrator-style Shape Builder floating bar.
 * Strictly contains ONLY the two requested actions: Add (merge) and Remove (erase).
 */
@Composable
fun ShapeBuilderBar(
  mode: ShapeBuilderMode,
  onSelectMode: (ShapeBuilderMode) -> Unit,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier = modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp),
    contentAlignment = Alignment.Center,
  ) {
    Row(
      modifier =
        Modifier
          .neoEdHardShadow(offsetY = 3.dp, cornerRadius = 20.dp, color = SoftShadowDark)
          .clip(RoundedCornerShape(20.dp))
          .background(SoftSurface)
          .border(1.5.dp, SoftHairline, RoundedCornerShape(20.dp))
          .padding(6.dp)
          .testTag("shape_builder_bar"),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      val isAdd = mode == ShapeBuilderMode.ADD
      val isRemove = mode == ShapeBuilderMode.REMOVE

      Row(
        modifier =
          Modifier
            .minimumInteractiveComponentSize()
            .height(44.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (isAdd) SoftAmber else SoftSurfaceBright)
            .border(
              width = if (isAdd) 1.5.dp else 1.dp,
              color = if (isAdd) Color(0xFFD99A18) else SoftHairline,
              shape = RoundedCornerShape(14.dp),
            )
            .clickable { onSelectMode(ShapeBuilderMode.ADD) }
            .padding(horizontal = 20.dp)
            .testTag("shape_builder_add_button"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
      ) {
        Icon(
          imageVector = Icons.Rounded.Add,
          contentDescription = "Add",
          tint = SoftInk,
          modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
          text = "Add",
          fontFamily = NeoEdSpaceGrotesk,
          fontWeight = FontWeight.Bold,
          fontSize = 14.sp,
          color = SoftInk,
        )
      }

      Row(
        modifier =
          Modifier
            .minimumInteractiveComponentSize()
            .height(44.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (isRemove) Color(0xFFFDE4E1) else SoftSurfaceBright)
            .border(
              width = if (isRemove) 1.5.dp else 1.dp,
              color = if (isRemove) Color(0xFFD94A38) else SoftHairline,
              shape = RoundedCornerShape(14.dp),
            )
            .clickable { onSelectMode(ShapeBuilderMode.REMOVE) }
            .padding(horizontal = 20.dp)
            .testTag("shape_builder_remove_button"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
      ) {
        Icon(
          imageVector = Icons.Rounded.Remove,
          contentDescription = "Remove",
          tint = if (isRemove) Color(0xFFB52B1E) else SoftInk,
          modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
          text = "Remove",
          fontFamily = NeoEdSpaceGrotesk,
          fontWeight = FontWeight.Bold,
          fontSize = 14.sp,
          color = if (isRemove) Color(0xFFB52B1E) else SoftInk,
        )
      }
    }
  }
}
