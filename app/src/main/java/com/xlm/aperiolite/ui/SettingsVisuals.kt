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

/** Shared visual contract for clean, airy minimalist cards and controls. */
internal object SettingsVisuals {
    val cardShape = RoundedCornerShape(16.dp)
    val dialogShape = RoundedCornerShape(24.dp)
    val controlShape = RoundedCornerShape(12.dp)
    val surfaceColor = Color.White
    val softFillColor = Color(0xFFF1F4F9)
    val borderColor = Color(0xFFE6ECF4)
    val dividerColor = Color(0xFFEEF1F6)
    val accentSoftColor = Color(0xFFEEF4FF)
    val successBgColor = Color(0xFFE6F7EE)
    val successInkColor = Color(0xFF16A34A)
    val neutralBgColor = Color(0xFFF1F3F7)
    val darkCtaColor = Color(0xFF181A20)
    val dangerBgColor = Color(0xFFFEF2F2)
    val dangerBorderColor = Color(0xFFFECACA)
    val contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
    val dialogPadding = PaddingValues(22.dp)
    const val actionHeightDp = 48
}

internal fun Modifier.settingsSurface(
    shape: Shape = SettingsVisuals.cardShape,
    surfaceColor: Color = SettingsVisuals.surfaceColor
): Modifier = this
    .clip(shape)
    .background(surfaceColor)
    .border(1.dp, SettingsVisuals.borderColor, shape)
