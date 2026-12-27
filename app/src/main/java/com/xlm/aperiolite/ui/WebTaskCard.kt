package com.xlm.aperiolite.ui

import android.content.Intent
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.xlm.aperiolite.core.BrowserAutomation
import com.xlm.aperiolite.core.Stop

/**
 * Pure, unit-testable rules for rendering in-chat web automation task cards.
 */
object WebTaskCardLogic {
    private val urlRegex = Regex("""https?://[^\s)\]"'<>]+""")

    fun isWebTaskMessage(text: String, trace: String): Boolean {
        val combined = "$text\n$trace".lowercase()
        return combined.contains("browser_") ||
            combined.contains("通用浏览器") ||
            combined.contains("网页任务") ||
            combined.contains("手动接管") ||
            combined.contains("交回 ap")
    }

    fun extractWebTaskUrl(text: String, trace: String): String =
        urlRegex.find(text)?.value
            ?: urlRegex.find(trace)?.value
            ?: ""

    fun statusText(manualTakeover: Boolean, cancelled: Boolean): String = when {
        cancelled -> "已取消网页任务"
        manualTakeover -> "手动接管中 · AP 已暂停操作"
        else -> "等待操作或可随时打开接管"
    }

    fun takeoverButtonLabel(manualTakeover: Boolean): String =
        if (manualTakeover) "交回 AP" else "接管网页"
}

/**
 * Muse-style in-chat browser takeover card:
 * - Header: soft blue globe badge + "浏览器" + live status + quick 接管/交回 & 取消 pills
 * - Preview: rounded live webpage screenshot captured by GeneralBrowserActivity (auto-refreshes on resume)
 * - Footer: full-width "打开浏览器" pill button
 */
@Composable
fun WebTaskCard(
    text: String,
    trace: String,
    accent: Color,
    ink: Color,
    subInk: Color,
    onNotice: (String) -> Unit
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var refreshTick by remember { mutableIntStateOf(0) }
    var manualTakeover by remember(refreshTick) {
        mutableStateOf(BrowserAutomation.isManualTakeover(ctx))
    }
    var cancelled by remember { mutableStateOf(false) }
    val needUser = remember(refreshTick) { BrowserAutomation.loadNeedUser(ctx) }

    // 实时轮询刷新：停留在聊天页也能每 1.8s 刷新一次缩略图与接管状态，无需反复切页
    androidx.compose.runtime.LaunchedEffect(cancelled) {
        if (cancelled) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(1800L)
            refreshTick++
        }
    }

    // 每次从通用浏览器切回聊天页时自动刷新接管状态与最新网页截图
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val previewMeta = remember(refreshTick) { BrowserAutomation.loadPreviewMeta(ctx) }
    val previewBitmap = remember(refreshTick) {
        val file = BrowserAutomation.previewImageFile(ctx)
        if (file.isFile && file.length() > 0L) {
            runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
        } else null
    }
    val url = remember(text, trace, previewMeta) {
        previewMeta?.url?.takeIf { it.isNotBlank() }
            ?: WebTaskCardLogic.extractWebTaskUrl(text, trace)
    }

    fun openBrowser() {
        val opened = runCatching {
            ctx.startActivity(Intent(ctx, GeneralBrowserActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }.isSuccess
        if (!opened) onNotice("打不开通用浏览器")
    }

    val subtitle = when {
        cancelled -> WebTaskCardLogic.statusText(manualTakeover, true)
        manualTakeover -> WebTaskCardLogic.statusText(true, false)
        !needUser.isNullOrBlank() -> "需要你处理 · " + needUser
        !previewMeta?.title.isNullOrBlank() -> previewMeta!!.title
        else -> WebTaskCardLogic.statusText(false, false)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(Color(0xFFECEDF0))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Header row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFFD6E6FF)),
                contentAlignment = Alignment.Center
            ) {
                GlobeLineIcon(
                    color = Color(0xFF1D6FE8),
                    modifier = Modifier.size(22.dp)
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    "浏览器",
                    color = ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
                Text(
                    subtitle,
                    color = when {
                        cancelled -> Color(0xFF64748B)
                        manualTakeover -> Color(0xFFD97706)
                        !needUser.isNullOrBlank() -> Color(0xFFB45309)
                        else -> subInk
                    },
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (manualTakeover) Color(0xFFFFF4E5) else Color.White)
                        .border(
                            0.8.dp,
                            if (manualTakeover) Color(0xFFF59E0B) else Color(0xFFD7DAE0),
                            RoundedCornerShape(999.dp)
                        )
                        .clickable {
                            val next = !manualTakeover
                            if (BrowserAutomation.setManualTakeover(ctx, next)) {
                                manualTakeover = next
                                cancelled = false
                                onNotice(if (next) "已接管网页，AP 不会抢夺控制权" else "已交回 AP，可继续执行任务")
                            } else {
                                onNotice("切换接管状态失败，请重试")
                            }
                        }
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        WebTaskCardLogic.takeoverButtonLabel(manualTakeover),
                        color = if (manualTakeover) Color(0xFFB45309) else ink,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
                if (!cancelled) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color.White)
                            .border(0.8.dp, Color(0xFFEBD0CE), RoundedCornerShape(999.dp))
                            .clickable {
                                BrowserAutomation.setManualTakeover(ctx, true)
                                Stop.stop()
                                manualTakeover = true
                                cancelled = true
                                onNotice("已暂停并取消网页自动化控制")
                            }
                            .padding(horizontal = 9.dp, vertical = 5.dp)
                    ) {
                        Text("取消", color = Color(0xFFB42318), fontSize = 11.sp)
                    }
                }
            }
        }

        if (!needUser.isNullOrBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFFFFF4E5))
                    .clickable { openBrowser() }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("需要你处理：$needUser。点击打开浏览器完成验证/登录。",
                    color = Color(0xFF92400E), fontSize = 12.sp,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }

        // Live webpage preview frame
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 110.dp, max = 270.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.White)
                .border(0.8.dp, Color(0xFFE1E4EA), RoundedCornerShape(16.dp))
                .clickable { openBrowser() },
            contentAlignment = Alignment.Center
        ) {
            if (previewBitmap != null) {
                Image(
                    bitmap = previewBitmap.asImageBitmap(),
                    contentDescription = "当前网页预览",
                    contentScale = ContentScale.Crop,
                    alignment = Alignment.TopCenter,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(250.dp)
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    GlobeLineIcon(
                        color = subInk.copy(alpha = 0.35f),
                        modifier = Modifier.size(30.dp)
                    )
                    Text(
                        "点击下方「打开浏览器」查看当前页面并接管",
                        color = subInk,
                        fontSize = 12.sp
                    )
                    if (url.isNotBlank()) {
                        Text(
                            url,
                            color = accent,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // Full-width bottom pill button
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(Color.White)
                .border(0.8.dp, Color(0xFFDCDEE4), RoundedCornerShape(999.dp))
                .clickable { openBrowser() },
            contentAlignment = Alignment.Center
        ) {
            Text(
                "打开浏览器",
                color = ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun GlobeLineIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = Stroke(width = size.minDimension * 0.085f)
        val r = size.minDimension * 0.42f
        val cx = size.width / 2f
        val cy = size.height / 2f
        drawCircle(color = color, radius = r, center = Offset(cx, cy), style = stroke)
        drawOval(
            color = color,
            topLeft = Offset(cx - r * 0.46f, cy - r),
            size = Size(r * 0.92f, r * 2f),
            style = stroke
        )
        drawLine(
            color = color,
            start = Offset(cx - r, cy),
            end = Offset(cx + r, cy),
            strokeWidth = stroke.width
        )
        drawLine(
            color = color,
            start = Offset(cx - r * 0.86f, cy - r * 0.46f),
            end = Offset(cx + r * 0.86f, cy - r * 0.46f),
            strokeWidth = stroke.width * 0.85f
        )
        drawLine(
            color = color,
            start = Offset(cx - r * 0.86f, cy + r * 0.46f),
            end = Offset(cx + r * 0.86f, cy + r * 0.46f),
            strokeWidth = stroke.width * 0.85f
        )
    }
}
