package com.xlm.aperiolite.ui

import android.graphics.Color as AndroidColor
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 可视化色谱选择器：
 * - 横向彩虹色相条（手指拖动或点击直接选色相）
 * - 2D 饱和度 / 明度色盘（拖动调深浅鲜艳度）
 * - 精选常用快捷色卡
 * 彻底告别手动猜 #RRGGBB 编号。
 */
@Composable
fun ColorSpectrumPicker(
    title: String,
    hexColor: String,
    accentColor: Color = Accent,
    inkColor: Color = Ink,
    subInkColor: Color = SubInk,
    onColorSelected: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    val parsedInt = remember(hexColor) {
        runCatching { AndroidColor.parseColor(hexColor) }.getOrDefault(AndroidColor.rgb(64, 160, 255))
    }
    var hue by remember { mutableFloatStateOf(210f) }
    var sat by remember { mutableFloatStateOf(0.75f) }
    var value by remember { mutableFloatStateOf(1f) }

    // 外部 hexColor 变化时同步 HSV（例如点预设/重置）
    LaunchedEffect(parsedInt) {
        val hsv = FloatArray(3)
        AndroidColor.colorToHSV(parsedInt, hsv)
        hue = hsv[0]
        sat = hsv[1]
        value = hsv[2]
    }

    fun emitCurrent(h: Float = hue, s: Float = sat, v: Float = value) {
        val c = AndroidColor.HSVToColor(floatArrayOf(h.coerceIn(0f, 360f), s.coerceIn(0f, 1f), v.coerceIn(0f, 1f)))
        onColorSelected(String.format("#%06X", 0xFFFFFF and c))
    }

    val quickSwatches = remember {
        listOf(
            "#40A0FF", "#7C5CFF", "#FF6B9D", "#FF7D69",
            "#FFB547", "#36B891", "#65C9E8", "#E6F1FF",
            "#FFF0F5", "#F2F5FA", "#FFFFFF", "#2B3245"
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFFF5F7FB))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Box(
                Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Color(parsedInt))
                    .border(1.dp, Color.Black.copy(alpha = 0.14f), CircleShape)
            )
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    title,
                    color = inkColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
                Text(
                    hexColor.uppercase(),
                    color = subInkColor.copy(alpha = 0.72f),
                    fontSize = 10.sp,
                    maxLines = 1
                )
            }
            Text(
                if (expanded) "收起" else "挑色",
                color = accentColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(accentColor.copy(alpha = 0.10f))
                    .padding(horizontal = 9.dp, vertical = 3.dp)
            )
        }

        if (expanded) {
            // 2D 饱和度/明度色盘
            val hueColor = remember(hue) {
                Color(AndroidColor.HSVToColor(floatArrayOf(hue.coerceIn(0f, 360f), 1f, 1f)))
            }
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(126.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .border(0.8.dp, Color.Black.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
                    .pointerInput(hue) {
                        detectTapGestures { pos ->
                            sat = (pos.x / size.width.toFloat()).coerceIn(0f, 1f)
                            value = (1f - pos.y / size.height.toFloat()).coerceIn(0f, 1f)
                            emitCurrent(hue, sat, value)
                        }
                    }
                    .pointerInput(hue) {
                        detectDragGestures { change, _ ->
                            change.consume()
                            sat = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                            value = (1f - change.position.y / size.height.toFloat()).coerceIn(0f, 1f)
                            emitCurrent(hue, sat, value)
                        }
                    }
            ) {
                // 白 -> 纯色相 横向渐变
                drawRect(brush = Brush.horizontalGradient(listOf(Color.White, hueColor)))
                // 透明 -> 纯黑 纵向渐变
                drawRect(brush = Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
                val tx = sat * size.width
                val ty = (1f - value) * size.height
                drawCircle(
                    color = Color.White,
                    radius = 9.dp.toPx(),
                    center = Offset(tx, ty),
                    style = Stroke(width = 2.4.dp.toPx())
                )
                drawCircle(
                    color = Color.Black.copy(alpha = 0.35f),
                    radius = 10.2.dp.toPx(),
                    center = Offset(tx, ty),
                    style = Stroke(width = 1.dp.toPx())
                )
            }

            // 横向彩虹色相条
            val rainbow = remember {
                listOf(
                    Color(0xFFFF0000),
                    Color(0xFFFFFF00),
                    Color(0xFF00FF00),
                    Color(0xFF00FFFF),
                    Color(0xFF0000FF),
                    Color(0xFFFF00FF),
                    Color(0xFFFF0000)
                )
            }
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(22.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .border(0.8.dp, Color.Black.copy(alpha = 0.08f), RoundedCornerShape(999.dp))
                    .pointerInput(Unit) {
                        detectTapGestures { pos ->
                            hue = (pos.x / size.width.toFloat()).coerceIn(0f, 1f) * 360f
                            emitCurrent(hue, sat, value)
                        }
                    }
                    .pointerInput(Unit) {
                        detectDragGestures { change, _ ->
                            change.consume()
                            hue = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f) * 360f
                            emitCurrent(hue, sat, value)
                        }
                    }
            ) {
                drawRect(brush = Brush.horizontalGradient(rainbow))
                val hx = (hue / 360f).coerceIn(0f, 1f) * size.width
                drawCircle(
                    color = Color.White,
                    radius = 9.dp.toPx(),
                    center = Offset(hx, size.height / 2f),
                    style = Stroke(width = 2.5.dp.toPx())
                )
                drawCircle(
                    color = Color.Black.copy(alpha = 0.35f),
                    radius = 10.2.dp.toPx(),
                    center = Offset(hx, size.height / 2f),
                    style = Stroke(width = 1.dp.toPx())
                )
            }

            // 快捷常用色卡
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                quickSwatches.forEach { swatch ->
                    val swInt = remember(swatch) {
                        runCatching { AndroidColor.parseColor(swatch) }.getOrDefault(AndroidColor.WHITE)
                    }
                    val selected = hexColor.equals(swatch, ignoreCase = true)
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(Color(swInt))
                            .border(
                                width = if (selected) 2.2.dp else 0.9.dp,
                                color = if (selected) accentColor else Color.Black.copy(alpha = 0.14f),
                                shape = CircleShape
                            )
                            .clickable { onColorSelected(swatch) }
                    )
                }
            }
        }
    }
}
