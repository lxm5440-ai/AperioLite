package com.xlm.aperiolite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/** Shared visual contract for compact settings surfaces and option groups. */
internal object SettingsVisuals {
    val cardShape = RoundedCornerShape(14.dp)
    val dialogShape = RoundedCornerShape(22.dp)
    val controlShape = RoundedCornerShape(12.dp)
    val surfaceColor = Color.White.copy(alpha = 0.72f)
    val borderColor = Color(0xFFE3EAF0)
    val dividerColor = Color(0xFFE3EAF2)
    val contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp)
    val dialogPadding = PaddingValues(20.dp)
    const val actionHeightDp = 44
}

internal fun Modifier.settingsSurface(
    shape: Shape = SettingsVisuals.cardShape,
    surfaceColor: Color = SettingsVisuals.surfaceColor
): Modifier = this
    .clip(shape)
    .background(surfaceColor)
    .border(1.dp, SettingsVisuals.borderColor, shape)
