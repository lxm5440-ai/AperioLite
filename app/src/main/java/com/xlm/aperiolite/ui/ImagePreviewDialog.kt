package com.xlm.aperiolite.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.xlm.aperiolite.core.AppExecutors
import kotlin.math.max

/**
 * Pure, unit-testable state rules for the in-app image preview viewer.
 */
object ImagePreviewStateLogic {
    const val MIN_ZOOM = 1f
    const val MAX_ZOOM = 4f

    data class ViewerState(
        val zoom: Float = 1f,
        val offsetX: Float = 0f,
        val offsetY: Float = 0f
    )

    fun applyZoomPan(current: ViewerState, panX: Float, panY: Float, zoomFactor: Float): ViewerState {
        val nextZoom = (current.zoom * zoomFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (nextZoom <= MIN_ZOOM + 0.01f) {
            return ViewerState(zoom = MIN_ZOOM, offsetX = 0f, offsetY = 0f)
        }
        val maxPan = (nextZoom - 1f) * 600f
        return ViewerState(
            zoom = nextZoom,
            offsetX = (current.offsetX + panX).coerceIn(-maxPan, maxPan),
            offsetY = (current.offsetY + panY).coerceIn(-maxPan, maxPan)
        )
    }

    fun reset(): ViewerState = ViewerState()

    fun shouldDismissOnOutsideTap(policy: UiInteractionGuard.DismissPolicy): Boolean =
        policy.dismissOnOutsideTap

    fun shouldDismissOnBack(policy: UiInteractionGuard.DismissPolicy): Boolean =
        policy.dismissOnBackPress
}

/**
 * Unified full-screen in-app image preview dialog.
 * Guarantees reliable exit in all states (loading, loaded, error, rotated, zoomed):
 * - Explicit top-left "← 返回" button
 * - Explicit top-right "×" close button
 * - Tap background / outside image to dismiss
 * - System Back key / gesture via DialogProperties + BackHandler
 * - statusBarsPadding() + navigationBarsPadding() so controls are never hidden
 * - Built-in "外部打开" fallback to launch system gallery when desired
 */
@Composable
fun ImagePreviewDialog(
    uriText: String,
    title: String = "图片预览",
    onDismiss: () -> Unit,
    onOpenExternal: (() -> Unit)? = null
) {
    val ctx = LocalContext.current
    val policy = remember {
        UiInteractionGuard.policyFor(UiInteractionGuard.OverlayKind.IMAGE_PREVIEW)
    }
    var loading by remember(uriText) { mutableStateOf(true) }
    var loadError by remember(uriText) { mutableStateOf<String?>(null) }
    var bitmap by remember(uriText) { mutableStateOf<Bitmap?>(null) }
    var viewerState by remember(uriText) { mutableStateOf(ImagePreviewStateLogic.ViewerState()) }

    LaunchedEffect(uriText) {
        loading = true
        loadError = null
        bitmap = null
        AppExecutors.launch("image-preview") {
            val result = runCatching {
                val uri = Uri.parse(uriText)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                ctx.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, bounds)
                }
                val maxSide = max(bounds.outWidth, bounds.outHeight)
                var sample = 1
                while (maxSide / (sample * 2) >= 2048) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                ctx.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                } ?: throw IllegalStateException("无法读取图片内容")
            }
            val decoded = result.getOrNull()
            val err = result.exceptionOrNull()?.message
            (ctx as? android.app.Activity)?.runOnUiThread {
                if (decoded != null) {
                    bitmap = decoded
                    loadError = null
                } else {
                    loadError = err ?: "图片已失效或无法解码"
                }
                loading = false
            } ?: run {
                if (decoded != null) bitmap = decoded
                else loadError = err ?: "图片已失效或无法解码"
                loading = false
            }
        }
    }

    Dialog(
        onDismissRequest = {
            if (ImagePreviewStateLogic.shouldDismissOnBack(policy)) onDismiss()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = policy.dismissOnBackPress,
            dismissOnClickOutside = policy.dismissOnOutsideTap
        )
    ) {
        BackHandler(enabled = policy.dismissOnBackPress) {
            onDismiss()
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xE60B1220))
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() }
                ) {
                    if (ImagePreviewStateLogic.shouldDismissOnOutsideTap(policy)) {
                        onDismiss()
                    }
                }
        ) {
            // Main image / loading / error content
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(top = 64.dp, bottom = 56.dp, start = 8.dp, end = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                when {
                    loading -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(
                                color = Color.White,
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(34.dp)
                            )
                            Text("正在加载图片…", color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp)
                        }
                    }
                    bitmap != null -> {
                        val bmp = bitmap!!
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = title,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable(
                                    indication = null,
                                    interactionSource = remember { MutableInteractionSource() }
                                ) {
                                    // Keep image taps from dismissing; background taps dismiss.
                                }
                                .pointerInput(uriText) {
                                    detectTransformGestures { _, pan, zoom, _ ->
                                        viewerState = ImagePreviewStateLogic.applyZoomPan(
                                            viewerState, pan.x, pan.y, zoom
                                        )
                                    }
                                }
                                .graphicsLayer {
                                    scaleX = viewerState.zoom
                                    scaleY = viewerState.zoom
                                    translationX = viewerState.offsetX
                                    translationY = viewerState.offsetY
                                }
                        )
                    }
                    else -> {
                        Column(
                            modifier = Modifier
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color(0xFF1A2436))
                                .clickable(
                                    indication = null,
                                    interactionSource = remember { MutableInteractionSource() }
                                ) { }
                                .padding(horizontal = 24.dp, vertical = 20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                "图片加载失败",
                                color = Color.White,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                loadError ?: "可能已被移动或删除",
                                color = Color.White.copy(alpha = 0.72f),
                                fontSize = 13.sp
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (onOpenExternal != null) {
                                    OutlinedButton(onClick = onOpenExternal) {
                                        Text("外部打开", color = Color.White)
                                    }
                                }
                                Button(
                                    onClick = onDismiss,
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E6BE6))
                                ) {
                                    Text("返回", color = Color.White)
                                }
                            }
                        }
                    }
                }
            }

            // Always-visible top bar with explicit Back and Close controls
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .background(Color(0x660B1220))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() }
                    ) { }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.White.copy(alpha = 0.16f))
                        .clickable { onDismiss() }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("← 返回", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                }
                Text(
                    text = title,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (onOpenExternal != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color.White.copy(alpha = 0.16f))
                            .clickable { onOpenExternal() }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("外部打开", color = Color.White, fontSize = 12.sp)
                    }
                }
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.18f))
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center
                ) {
                    Text("×", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Medium)
                }
            }

            // Bottom helper bar with zoom reset & tap-outside hint
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                if (viewerState.zoom > 1.01f) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color.White.copy(alpha = 0.2f))
                            .clickable { viewerState = ImagePreviewStateLogic.reset() }
                            .padding(horizontal = 14.dp, vertical = 7.dp)
                    ) {
                        Text("重置缩放", color = Color.White, fontSize = 12.sp)
                    }
                } else {
                    Text(
                        "点击空白处或按返回键退出",
                        color = Color.White.copy(alpha = 0.65f),
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}
