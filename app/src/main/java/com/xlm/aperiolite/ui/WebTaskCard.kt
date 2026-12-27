package com.xlm.aperiolite.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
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
import androidx.compose.runtime.LaunchedEffect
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
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.BrowserAutomation
import com.xlm.aperiolite.core.BrowserAutomation.TaskStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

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

    fun statusBadgeText(state: BrowserAutomation.TaskState, manualTakeover: Boolean, cancelled: Boolean): String = when {
        cancelled || state.taskStatus == TaskStatus.CANCELLED -> "已取消"
        state.needUser || state.taskStatus == TaskStatus.NEED_USER -> "需要你处理"
        manualTakeover || state.taskStatus == TaskStatus.PAUSED -> "已暂停"
        state.taskStatus == TaskStatus.RUNNING -> "执行中"
        state.taskStatus == TaskStatus.FAILED -> "执行失败"
        state.taskStatus == TaskStatus.COMPLETED -> "已完成"
        else -> "后台就绪"
    }

    fun statusText(manualTakeover: Boolean, cancelled: Boolean): String = when {
        cancelled -> "已取消网页任务"
        manualTakeover -> "手动接管中 · AP 已暂停操作"
        else -> "等待操作或可随时打开接管"
    }

    fun takeoverButtonLabel(manualTakeover: Boolean): String =
        if (manualTakeover) "交回 AP" else "接管网页"
}

/**
 * 实时订阅后台 BrowserHostService 状态的聊天内网页任务卡片：
 * - 通过 BroadcastReceiver 即时接收 TaskState 更新，无需离开或重进聊天页
 * - 异步解码最新节流压缩截图，避免阻塞主线程
 * - 遇到登录/验证码时高亮提示「需要你处理」与具体原因，不自动强跳浏览器
 * - 点击「打开浏览器」直接挂载后台正在运行的同一个 WebView 实例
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
    var taskState by remember { mutableStateOf(BrowserAutomation.loadTaskState(ctx)) }
    var manualTakeover by remember { mutableStateOf(BrowserAutomation.isManualTakeover(ctx)) }
    var cancelled by remember { mutableStateOf(taskState.taskStatus == TaskStatus.CANCELLED) }
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }

    fun syncState() {
        val loaded = BrowserAutomation.loadTaskState(ctx)
        taskState = loaded
        manualTakeover = BrowserAutomation.isManualTakeover(ctx)
        if (loaded.taskStatus == TaskStatus.CANCELLED) {
            cancelled = true
        } else if (loaded.taskStatus == TaskStatus.RUNNING) {
            cancelled = false
        }
        refreshTick++
    }

    // 实时订阅后台宿主的跨进程广播
    DisposableEffect(ctx) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                syncState()
            }
        }
        val filter = IntentFilter(BrowserAutomation.ACTION_TASK_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            ctx.registerReceiver(receiver, filter)
        }
        onDispose {
            runCatching { ctx.unregisterReceiver(receiver) }
                .onFailure { AppLog.swallowed("注销浏览器状态广播", it) }
        }
    }

    // 页面回到前台时立即同步一次
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                syncState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 仅在运行中保持低频兜底轮询，防止极端情况下广播延迟
    LaunchedEffect(taskState.taskStatus, cancelled) {
        if (cancelled || taskState.taskStatus != TaskStatus.RUNNING) return@LaunchedEffect
        while (true) {
            delay(3_000L)
            syncState()
        }
    }

    // 后台线程解码最新截图，避免阻塞 Compose 主线程
    LaunchedEffect(refreshTick, taskState.lastUpdated, taskState.screenshotPath) {
        val path = taskState.screenshotPath.ifBlank {
            BrowserAutomation.previewImageFile(ctx).absolutePath
        }
        val file = File(path)
        if (file.isFile && file.length() > 0L) {
            val decoded = withContext(Dispatchers.IO) {
                runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            }
            if (decoded != null) previewBitmap = decoded
        }
    }

    val url = remember(text, trace, taskState.pageUrl) {
        taskState.pageUrl.takeIf { it.isNotBlank() }
            ?: WebTaskCardLogic.extractWebTaskUrl(text, trace)
    }

    fun openBrowser() {
        val opened = runCatching {
            ctx.startActivity(Intent(ctx, GeneralBrowserActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        }.isSuccess
        if (!opened) onNotice("打不开通用浏览器")
    }

    val isNeedUser = !cancelled && (taskState.needUser || taskState.taskStatus == TaskStatus.NEED_USER)
    val badgeText = WebTaskCardLogic.statusBadgeText(taskState, manualTakeover, cancelled)
    val subtitle = when {
        cancelled -> WebTaskCardLogic.statusText(manualTakeover, true)
        isNeedUser -> taskState.needUserReason.ifBlank { "需要你处理登录或验证码" }
        taskState.currentStep.isNotBlank() -> taskState.currentStep
        manualTakeover -> WebTaskCardLogic.statusText(true, false)
        taskState.pageTitle.isNotBlank() -> taskState.pageTitle
        else -> WebTaskCardLogic.statusText(false, false)
    }

    val cardBg = if (isNeedUser) Color(0xFFFFF8EE) else Color(0xFFECEDF0)
    val cardBorder = if (isNeedUser) Color(0xFFF59E0B) else Color.Transparent

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(cardBg)
            .then(
                if (isNeedUser) Modifier.border(1.dp, cardBorder, RoundedCornerShape(22.dp))
                else Modifier
            )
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
                    .background(if (isNeedUser) Color(0xFFFFE6BF) else Color(0xFFD6E6FF)),
                contentAlignment = Alignment.Center
            ) {
                GlobeLineIcon(
                    color = if (isNeedUser) Color(0xFFD97706) else Color(0xFF1D6FE8),
                    modifier = Modifier.size(22.dp)
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        "浏览器",
                        color = ink,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(
                                when {
                                    isNeedUser -> Color(0xFFF59E0B)
                                    cancelled -> Color(0xFFE2E8F0)
                                    taskState.taskStatus == TaskStatus.RUNNING -> Color(0xFFDBEAFE)
                                    taskState.taskStatus == TaskStatus.COMPLETED -> Color(0xFFDCFCE7)
                                    taskState.taskStatus == TaskStatus.FAILED -> Color(0xFFFEE2E2)
                                    manualTakeover -> Color(0xFFFEF3C7)
                                    else -> Color(0xFFE5E7EB)
                                }
                            )
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        Text(
                            badgeText,
                            color = when {
                                isNeedUser -> Color.White
                                cancelled -> Color(0xFF475569)
                                taskState.taskStatus == TaskStatus.RUNNING -> Color(0xFF1D4ED8)
                                taskState.taskStatus == TaskStatus.COMPLETED -> Color(0xFF15803D)
                                taskState.taskStatus == TaskStatus.FAILED -> Color(0xFFB91C1C)
                                manualTakeover -> Color(0xFFB45309)
                                else -> Color(0xFF4B5563)
                            },
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
                Text(
                    subtitle,
                    color = when {
                        isNeedUser -> Color(0xFFB45309)
                        cancelled -> Color(0xFF64748B)
                        manualTakeover -> Color(0xFFD97706)
                        else -> subInk
                    },
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (manualTakeover || isNeedUser) Color(0xFFFFF4E5) else Color.White)
                        .border(
                            0.8.dp,
                            if (manualTakeover || isNeedUser) Color(0xFFF59E0B) else Color(0xFFD7DAE0),
                            RoundedCornerShape(999.dp)
                        )
                        .clickable {
                            val next = !manualTakeover
                            if (next) {
                                if (BrowserAutomation.setManualTakeover(ctx, true)) {
                                    manualTakeover = true
                                    cancelled = false
                                    onNotice("已接管网页，AP 不会抢夺控制权")
                                } else {
                                    onNotice("切换接管状态失败，请重试")
                                }
                            } else {
                                if (BrowserAutomation.resumeTask(ctx)) {
                                    manualTakeover = false
                                    cancelled = false
                                    syncState()
                                    onNotice("已交回 AP，后台可继续执行任务")
                                } else {
                                    onNotice("恢复任务失败，请重试")
                                }
                            }
                        }
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        if (isNeedUser) "继续任务" else WebTaskCardLogic.takeoverButtonLabel(manualTakeover),
                        color = if (manualTakeover || isNeedUser) Color(0xFFB45309) else ink,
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
                                BrowserAutomation.stopTask(ctx)
                                manualTakeover = true
                                cancelled = true
                                syncState()
                                onNotice("已暂停并取消网页自动化控制")
                            }
                            .padding(horizontal = 9.dp, vertical = 5.dp)
                    ) {
                        Text("取消", color = Color(0xFFB42318), fontSize = 11.sp)
                    }
                }
            }
        }

        // Live webpage preview frame
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 110.dp, max = 270.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.White)
                .border(0.8.dp, if (isNeedUser) Color(0xFFFCD34D) else Color(0xFFE1E4EA), RoundedCornerShape(16.dp))
                .clickable { openBrowser() },
            contentAlignment = Alignment.Center
        ) {
            val bmp = previewBitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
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
                        if (isNeedUser) "请点击下方「打开浏览器」完成操作后继续"
                        else "点击下方「打开浏览器」查看后台实时页面",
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
                .background(if (isNeedUser) Color(0xFFD97706) else Color.White)
                .border(
                    0.8.dp,
                    if (isNeedUser) Color(0xFFD97706) else Color(0xFFDCDEE4),
                    RoundedCornerShape(999.dp)
                )
                .clickable { openBrowser() },
            contentAlignment = Alignment.Center
        ) {
            Text(
                if (isNeedUser) "打开浏览器处理" else "打开浏览器",
                color = if (isNeedUser) Color.White else ink,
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
