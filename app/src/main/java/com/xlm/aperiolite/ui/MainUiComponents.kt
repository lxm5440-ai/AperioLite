package com.xlm.aperiolite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xlm.aperiolite.data.ModelCapabilities

// 从 MainActivity.kt 尾部拆出（2026-12-17 大文件拆分）：不引用
// Activity 成员/状态的纯 UI 组件，改 internal 顶层函数，调用处不改名。
// DeviceCard/SectionCard 用 getSharedPreferences 记展开状态，仍留在
// MainActivity 里。

/**
 * 设备空间图标：浅蓝玻璃圆里一台显示器 + 手机小窗 + 光轨弧线，
 * 与光轨台面同色系，手绘几何不用 emoji。
 */
@Composable
internal fun DeviceSpaceIcon(size: Dp = 52.dp) {
    Box(
        Modifier.size(size)
            .shadow(4.dp, CircleShape)
            .clip(CircleShape)
            .background(Brush.linearGradient(
                listOf(Color(0xFFD6EBFF), AccentLight, Accent)))
            .border(1.5.dp, Color.White.copy(alpha = 0.95f), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(size * 0.72f)) {
            val w = this.size.width; val h = this.size.height
            // 光轨弧线
            drawArc(
                color = Color.White.copy(alpha = 0.75f),
                startAngle = 200f, sweepAngle = 150f, useCenter = false,
                topLeft = Offset(w * 0.04f, h * 0.04f),
                size = Size(w * 0.92f, h * 0.92f),
                style = Stroke(width = w * 0.045f)
            )
            // 显示器
            drawRoundRect(
                color = Color.White,
                topLeft = Offset(w * 0.14f, h * 0.22f),
                size = Size(w * 0.58f, h * 0.42f),
                cornerRadius = CornerRadius(w * 0.07f, w * 0.07f)
            )
            drawRoundRect(
                color = Accent,
                topLeft = Offset(w * 0.20f, h * 0.28f),
                size = Size(w * 0.46f, h * 0.30f),
                cornerRadius = CornerRadius(w * 0.045f, w * 0.045f)
            )
            // 显示器支架
            drawLine(Color.White, Offset(w * 0.43f, h * 0.64f),
                Offset(w * 0.43f, h * 0.76f), strokeWidth = w * 0.06f)
            drawLine(Color.White, Offset(w * 0.28f, h * 0.79f),
                Offset(w * 0.58f, h * 0.79f), strokeWidth = w * 0.06f)
            // 手机小窗（右下，压在显示器前）
            drawRoundRect(
                color = Color.White,
                topLeft = Offset(w * 0.62f, h * 0.48f),
                size = Size(w * 0.26f, h * 0.40f),
                cornerRadius = CornerRadius(w * 0.07f, w * 0.07f)
            )
            drawRoundRect(
                color = Color(0xFF9ADBB8),
                topLeft = Offset(w * 0.67f, h * 0.55f),
                size = Size(w * 0.16f, h * 0.24f),
                cornerRadius = CornerRadius(w * 0.04f, w * 0.04f)
            )
            drawCircle(Color.White, radius = w * 0.045f,
                center = Offset(w * 0.75f, h * 0.83f))
        }
    }
}

/** 侧边栏入口小徽标：同风格几何符号 + 浅蓝玻璃底，不用廉价 emoji。 */
@Composable
internal fun NavBadge(id: String) {
    val (symbol, colors) = when (id) {
        "model" -> "◎" to listOf(Color(0xFFD6EBFF), AccentLight)
        "permissions" -> "⬡" to listOf(Color(0xFFFFE3EC), Color(0xFFF49AC1))
        "terminal" -> "⌘" to listOf(Color(0xFFD6EBFF), AccentLight)
        "scripts" -> "▦" to listOf(Color(0xFFCDEEDD), Color(0xFF9ADBB8))
        "widget" -> "☁" to listOf(Color(0xFFD6EBFF), Color(0xFFFFD3E6))
        "appaccess" -> "▣" to listOf(Color(0xFFD6EBFF), AccentLight)
        "appearance" -> "◐" to listOf(Color(0xFFFFF0C9), Color(0xFFFFD98A))
        "general" -> "☰" to listOf(Color(0xFFD6EBFF), AccentLight)
        "memory" -> "✦" to listOf(Color(0xFFCDEEDD), Color(0xFF9ADBB8))
        "account" -> "◉" to listOf(Color(0xFFFFE3EC), Color(0xFFF49AC1))
        "backup" -> "⇪" to listOf(Color(0xFFD6EBFF), AccentLight)
        "log" -> "≡" to listOf(Color(0xFFFFF0C9), Color(0xFFFFD98A))
        "about" -> "i" to listOf(Color(0xFFCDEEDD), Color(0xFF9ADBB8))
        else -> "⚙" to listOf(Color(0xFFFFF0C9), Color(0xFFFFD98A))
    }
    Box(
        Modifier.size(34.dp).clip(CircleShape)
            .background(Brush.linearGradient(colors))
            .border(1.dp, Color.White.copy(alpha = 0.95f), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(symbol, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    }
}

/** 设备状态行：彩色状态点 + 白色半透明胶囊底，文字不截断可换行。 */
@Composable
internal fun DeviceStatusLine(text: String, ok: Boolean) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(999.dp))
            .background(Color.White.copy(alpha = 0.66f))
            .border(1.dp, Color.White.copy(alpha = 0.9f),
                RoundedCornerShape(999.dp))
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(9.dp).clip(CircleShape)
                .background(if (ok) Color(0xFF58C98B) else BusyAmber)
                .border(1.5.dp, Color.White, CircleShape)
        )
        Spacer(Modifier.width(8.dp))
        Text(text, color = Ink, fontSize = 13.sp)
    }
}

/** 电脑快捷键一行：等宽胶囊，禁用时如实变灰。 */
@Composable
internal fun PcShortcutRow(items: List<PcShortcut>, enabled: Boolean,
    onClick: (PcShortcut) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth()) {
        items.forEach { b ->
            OutlinedButton(onClick = { onClick(b) },
                enabled = enabled,
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                contentPadding = PaddingValues(horizontal = 2.dp,
                    vertical = 4.dp)) {
                Text(b.label, color = Accent, fontSize = 13.sp,
                    maxLines = 1)
            }
        }
    }
}

/**
 * 上下文占用环：底环浅灰，弧长按已用估算/实测上限，
 * 绿→黄→红随占用变色；上限未知（ratio=null）只画灰环，
 * 不编百分比。详情文字走无障碍描述，点胶囊弹窗里看全。
 */
@Composable
internal fun ContextRing(ratio: Float?, description: String,
                        size: Dp = 20.dp) {
    val arcColor = when {
        ratio == null -> SubInk.copy(alpha = 0.45f)
        ratio >= 0.9f -> Coral
        ratio >= 0.7f -> Color(0xFFD9822B)
        else -> Color(0xFF58C98B)
    }
    Canvas(Modifier.size(size).semantics {
        contentDescription = description
    }) {
        val stroke = 3.dp.toPx()
        val inset = stroke / 2f
        val arcSize = Size(this.size.width - stroke,
            this.size.height - stroke)
        drawArc(color = Color.White.copy(alpha = 0.75f),
            startAngle = 0f, sweepAngle = 360f, useCenter = false,
            topLeft = Offset(inset, inset), size = arcSize,
            style = Stroke(width = stroke))
        if (ratio != null && ratio > 0f) {
            drawArc(color = arcColor,
                startAngle = -90f,
                sweepAngle = 360f * ratio.coerceIn(0f, 1f),
                useCenter = false,
                topLeft = Offset(inset, inset), size = arcSize,
                style = Stroke(width = stroke,
                    cap = androidx.compose.ui.graphics
                        .StrokeCap.Round))
        }
    }
}

/** 紧凑开关：视觉缩小，保留可点面积。 */
@Composable
internal fun CompactSwitch(checked: Boolean,
    onCheckedChange: (Boolean) -> Unit) {
    Box(Modifier.size(width = 46.dp, height = 38.dp),
        contentAlignment = Alignment.Center) {
        Switch(checked = checked, onCheckedChange = onCheckedChange,
            modifier = Modifier.graphicsLayer {
                scaleX = 0.82f; scaleY = 0.82f })
    }
}

/** 紧凑输入框：小标签在上、矮框在下，比大号 OutlinedTextField 省一半高。 */
@Composable
internal fun CompactModelField(
    label: String, value: String, onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier, password: Boolean = false,
    placeholder: String = ""
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = SubInk, fontSize = 11.sp)
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .background(Color.White.copy(alpha = 0.85f))
                .border(1.dp, AccentLight, RoundedCornerShape(12.dp))
                .padding(horizontal = 10.dp, vertical = 9.dp)
        ) {
            if (value.isEmpty() && placeholder.isNotEmpty()) {
                Text(placeholder, color = SubInk, fontSize = 13.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            BasicTextField(
                value = value, onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(color = Ink, fontSize = 14.sp),
                cursorBrush = SolidColor(Accent),
                visualTransformation = if (password)
                    PasswordVisualTransformation()
                    else VisualTransformation.None,
                modifier = Modifier.fillMaxWidth())
        }
    }
}

/** 能力胶囊一排：绿✓支持 红✕不支持 橙△部分 灰?未证实，一眼看清。 */
@Composable
internal fun CapabilityChips(
    badges: List<Pair<String, String>>, prefix: String = ""
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        if (prefix.isNotEmpty()) {
            Text(prefix, color = SubInk, fontSize = 10.sp)
        }
        badges.forEach { (label, state) ->
            val c = when (state) {
                ModelCapabilities.YES -> Color(0xFF1E9E57)
                ModelCapabilities.NO -> Color(0xFFD93A2B)
                ModelCapabilities.PARTIAL -> Color(0xFFD9822B)
                else -> SubInk
            }
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(999.dp))
                    .background(c.copy(alpha = 0.12f))
                    .border(1.dp, c.copy(alpha = 0.55f),
                        RoundedCornerShape(999.dp))
                    .padding(vertical = 1.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(label + ModelCapabilities.mark(state),
                    color = c, fontSize = 9.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
    }
}

/** 壁纸层：图片铺满 + 模糊 + 暗度 + 一层浅色，保证文字能看清。 */
@Composable
internal fun WallpaperLayer(
    bitmap: androidx.compose.ui.graphics.ImageBitmap?,
    blur: Float, dim: Float, modifier: Modifier = Modifier) {
    if (bitmap == null) return
    Box(modifier) {
        Image(bitmap, contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
                .graphicsLayer {
                    // 模糊会透边，略放大盖住边缘
                    val edgeScale = if (blur > 0.1f) 1.06f else 1f
                    scaleX = edgeScale; scaleY = edgeScale
                }
                .then(if (blur > 0.1f) Modifier.blur(blur.dp) else Modifier))
        Box(Modifier.fillMaxSize()
            .background(Color.White.copy(alpha = 0.16f)))
        if (dim > 0.01f) {
            Box(Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = dim)))
        }
    }
}

/** 设置列表一行：缩略图/＋、名称、状态、恢复默认，点行或＋选图。 */
@Composable
internal fun AppearanceImageRow(label: String,
    bitmap: android.graphics.Bitmap?, avatar: Boolean,
    onPick: () -> Unit, onClear: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(Color.White.copy(alpha = 0.72f))
            .border(1.dp, Color.White.copy(alpha = 0.95f),
                RoundedCornerShape(16.dp))
            .clickable { onPick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(if (avatar) 52.dp else 58.dp)
                .clip(if (avatar) CircleShape else RoundedCornerShape(14.dp))
                .background(Brush.linearGradient(
                    listOf(Color(0xFFD6EBFF), Color(0xFFFFE3EC))))
                .border(1.dp, Color.White, if (avatar) CircleShape
                    else RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center
        ) {
            if (bitmap != null) {
                Image(bitmap.asImageBitmap(), contentDescription = label,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize())
            } else {
                Text("＋", color = Accent, fontSize = 26.sp,
                    fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(label, color = Ink, fontSize = 15.sp,
                fontWeight = FontWeight.Bold)
            Text(if (bitmap != null) "已选图片" else "点 ＋ 选择图片",
                color = SubInk, fontSize = 12.sp)
        }
        if (bitmap != null) {
            Text("恢复", color = Coral, fontSize = 13.sp,
                modifier = Modifier.clickable { onClear() }.padding(8.dp))
            Text("更换", color = Accent, fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.clickable { onPick() }.padding(8.dp))
        } else {
            Text("＋", color = Accent, fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 8.dp))
        }
    }
}

@Composable
internal fun Orb(busy: Boolean, size: Dp = 84.dp,
    avatarBitmap: androidx.compose.ui.graphics.ImageBitmap? = null) {
    Box(contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(size).clip(CircleShape)
                .border(3.dp, Color.White.copy(alpha = 0.7f), CircleShape)
        )
        Box(
            Modifier.size(size * 0.81f).clip(CircleShape)
                .background(
                    if (busy) Brush.linearGradient(listOf(BusyAmber, Coral))
                    else Brush.linearGradient(listOf(AccentLight, Accent))
                ),
            contentAlignment = Alignment.Center
        ) {
            if (avatarBitmap != null) {
                Image(avatarBitmap, contentDescription = "头像",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize())
            } else {
                Text("A", color = Color.White,
                    fontSize = if (size < 60.dp) 12.sp else 16.sp,
                    fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
internal fun QuickCard(
    title: String, desc: String, color: Color,
    modifier: Modifier = Modifier, onClick: () -> Unit
) {
    Column(
        modifier.fillMaxHeight().clip(RoundedCornerShape(20.dp)).background(color)
            .clickable { onClick() }.padding(16.dp)
    ) {
        Text(title, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(desc, color = SubInk, fontSize = 13.sp)
    }
}

@Composable
internal fun ChatAvatar(isUser: Boolean,
    bitmap: androidx.compose.ui.graphics.ImageBitmap?) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        // 头像不加阴影：每条消息一个阴影层，滚动时全在重绘
        Modifier.size(38.dp).clip(shape)
            .border(1.dp, Color.White.copy(alpha = 0.9f), shape)
            .background(if (isUser) UserAvatarBrush
                else AssistantAvatarBrush),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(bitmap,
                contentDescription = if (isUser) "我的头像" else "Aperio 头像",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize())
        } else {
            Text(if (isUser) "我" else "A", color = Color.White,
                fontSize = if (isUser) 15.sp else 10.sp,
                fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
internal fun BubbleTail(isUser: Boolean, color: Color) {
    Box(Modifier.padding(top = 13.dp)) {
        Canvas(Modifier.size(width = 8.dp, height = 12.dp)) {
            val path = androidx.compose.ui.graphics.Path().apply {
                if (isUser) {
                    moveTo(0f, 0f); lineTo(size.width, size.height / 2)
                    lineTo(0f, size.height)
                } else {
                    moveTo(size.width, 0f); lineTo(0f, size.height / 2)
                    lineTo(size.width, size.height)
                }
                close()
            }
            drawPath(path, color)
        }
    }
}

internal fun replyChunks(text: String): List<String> =
    replyChunksStatic(text)

internal fun replyChunksStatic(text: String): List<String> {
    if (text.length <= 720) return listOf(text)
    val out = ArrayList<String>()
    var start = 0
    while (text.length - start > 720) {
        // 只在 360~720 窗口内找换行：窗口内容齐了边界就定死，
        // 后面再追加也不会让已完成段落改边界重排
        var cut = text.indexOf('\n', start + 360)
        if (cut < 0 || cut > start + 720) cut = start + 720
        else cut += 1
        // 不劈开代理对（表情符号），免得段尾出乱码
        if (cut in 1 until text.length &&
            text[cut - 1].isHighSurrogate()) cut -= 1
        out += text.substring(start, cut)
        start = cut
    }
    out += text.substring(start)
    return out
}

/** 过程耗时：0.8秒 / 3.2秒 / 1分05秒，展开和摘要共用。 */
internal fun formatTraceDuration(ms: Long): String {
    if (ms <= 0L) return "0秒"
    val sec = ms / 1000.0
    if (sec < 60.0) return String.format(
        java.util.Locale.CHINA, "%.1f秒", sec)
    val totalSec = ms / 1000L
    return (totalSec / 60L).toString() + "分" +
        String.format(java.util.Locale.CHINA, "%02d秒", totalSec % 60L)
}
