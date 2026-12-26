package com.xlm.aperiolite.ui

import com.xlm.aperiolite.core.AppLog

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.local.LamaBoxLogic
import com.xlm.aperiolite.local.LamaModelCatalog
import com.xlm.aperiolite.local.LamaModelStore
import com.xlm.aperiolite.tools.LamaMaskHolder
import com.xlm.aperiolite.tools.WatermarkLogic
import com.xlm.aperiolite.tools.repairBitmapRegion
import com.xlm.aperiolite.tools.saveLamaResult
import com.xlm.aperiolite.tools.LamaSaveResult
import kotlin.math.max

/**
 * 手拉框选消除（2026-12-22）：在图上拖一个框圈住水印/贴纸/
 * 不想要的东西，点「消除框选区」走 LaMa 本地修复，成不了
 * 回退简单填充并明说原因；结果另存相册 Aperio、原图不动。
 * 框选区同时记进 LamaMaskHolder，随后说去水印/去贴纸也
 * 按这个框修。模型管理（下载约209MB完整版/导入自备
 * .tflite/删除/状态）就在本界面，不用另找设置。
 * 入口按钮由主界面接线（本文件只提供完整对话框流程）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LamaMaskRepairDialog(
    bitmap: Bitmap,
    sourceName: String,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit = {}
) {
    val ctx = LocalContext.current
    var box by remember { mutableStateOf<FloatArray?>(null) }
    var dragStart by remember { mutableStateOf<Offset?>(null) }
    var dragNow by remember { mutableStateOf<Offset?>(null) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var busy by remember { mutableStateOf(false) }
    var status by remember {
        mutableStateOf(LamaModelStore.status(ctx).plainText)
    }
    var result by remember { mutableStateOf("") }
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var showOriginal by remember { mutableStateOf(false) }

    fun dismissEditor() {
        if (busy) return
        previewBitmap?.let { if (it !== bitmap && !it.isRecycled) it.recycle() }
        previewBitmap = null
        onDismiss()
    }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    fun post(block: () -> Unit) {
        mainHandler.post(block)
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        result = "正在导入校验模型…"
        AppExecutors.launch("lama-import") {
            val text = try {
                val name = uri.lastPathSegment
                    ?.substringAfterLast('/') ?: "lama-import.tflite"
                ctx.contentResolver.openInputStream(uri)?.use {
                    LamaModelStore.importFromStreamIn(
                        LamaModelStore.dir(ctx), it, name)
                } ?: "失败：读不了选中的文件，没导入"
            } catch (apErr: Exception) { AppLog.swallowed("LamaMaskUi", apErr);
                "失败：导入没跑成，没改动现有模型"
            }
            post {
                busy = false
                result = text
                status = LamaModelStore.status(ctx).plainText
            }
        }
    }

    ModalBottomSheet(onDismissRequest = { dismissEditor() }) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large
        ) {
            Column(
                Modifier.padding(16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("框选消除", style =
                        MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f))
                    TextButton(onClick = { dismissEditor() }) {
                        Text("关闭 ×")
                    }
                }
                Text("在图上拖一个框，圈住水印/贴纸/不想要的" +
                    "东西，再点「消除框选区」。本地修复，不上传，" +
                    "原图不动、新图另存相册 Aperio。",
                    style = MaterialTheme.typography.bodySmall)
                Box(
                    Modifier.fillMaxWidth()
                        .aspectRatio(
                            bitmap.width.toFloat() /
                                max(1, bitmap.height))
                        .background(Color.Black)
                        .onSizeChanged { viewSize = it }
                        .pointerInput(previewBitmap) {
                            if (previewBitmap == null) detectDragGestures(
                                onDragStart = { offset ->
                                    dragStart = offset
                                    dragNow = offset
                                },
                                onDrag = { change, _ ->
                                    dragNow = change.position
                                },
                                onDragEnd = {
                                    val s = dragStart
                                    val e = dragNow
                                    if (s != null && e != null &&
                                        viewSize.width > 0 &&
                                        viewSize.height > 0) {
                                        box = LamaBoxLogic.normalize(
                                            s.x / viewSize.width,
                                            s.y / viewSize.height,
                                            e.x / viewSize.width,
                                            e.y / viewSize.height)
                                        box?.let {
                                            LamaMaskHolder.set(it)
                                        }
                                    }
                                    dragStart = null
                                    dragNow = null
                                },
                                onDragCancel = {
                                    dragStart = null
                                    dragNow = null
                                }
                            )
                        }
                ) {
                    Image(
                        bitmap = (previewBitmap?.takeIf { !showOriginal } ?: bitmap).asImageBitmap(),
                        contentDescription = sourceName,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.FillBounds
                    )
                    Canvas(Modifier.fillMaxSize()) {
                        val live = if (dragStart != null &&
                            dragNow != null &&
                            viewSize.width > 0) {
                            LamaBoxLogic.normalize(
                                dragStart!!.x / viewSize.width,
                                dragStart!!.y / viewSize.height,
                                dragNow!!.x / viewSize.width,
                                dragNow!!.y / viewSize.height)
                        } else box
                        if (live != null) {
                            val l = live[0] * size.width
                            val t = live[1] * size.height
                            val w = (live[2] - live[0]) * size.width
                            val h = (live[3] - live[1]) *
                                size.height
                            drawRect(
                                color = Color(0xFFFF5252),
                                topLeft = Offset(l, t),
                                size = Size(w, h),
                                style = Stroke(width = 3f)
                            )
                            drawRect(
                                color = Color(0x33FF5252),
                                topLeft = Offset(l, t),
                                size = Size(w, h)
                            )
                        }
                    }
                }
                Text(
                    if (box == null)
                        "还没框选：按住图片拖动圈住要消除的地方"
                    else "已框选一块，点「消除框选区」；" +
                        "框错了重新拖一次就行",
                    style = MaterialTheme.typography.bodySmall)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement =
                        Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        enabled = box != null && !busy,
                        onClick = {
                            val b = box ?: return@Button
                            val px = LamaBoxLogic.toPixels(
                                b, bitmap.width, bitmap.height)
                            val region = WatermarkLogic.Region(
                                px[0], px[1], px[2], px[3],
                                "框选区域", false)
                            busy = true
                            result = "正在本地修复，模型大，" +
                                "可能要等一会儿…"
                            AppExecutors.launch("lama-repair") {
                                val (outBmp, note) = try {
                                    repairBitmapRegion(
                                        ctx, bitmap, region)
                                } catch (_: OutOfMemoryError) {
                                    null to "内存不够，这处没修成，" +
                                        "未保存、原图没动"
                                } catch (_: Exception) {
                                    null to "修复没跑成，未保存、" +
                                        "原图没动"
                                }
                                post {
                                    busy = false
                                    if (outBmp == null) {
                                        result = note
                                    } else {
                                        previewBitmap?.let {
                                            if (it !== bitmap && !it.isRecycled)
                                                it.recycle()
                                        }
                                        previewBitmap = outBmp
                                        showOriginal = false
                                        result = note + "。先检查效果，确认后再保存；原图不会被覆盖。"
                                    }
                                }
                            }
                        }
                    ) { Text("消除框选区") }
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            box = null
                            LamaMaskHolder.clear()
                        }
                    ) { Text("重框") }
                    OutlinedButton(
                        enabled = !busy,
                        onClick = { dismissEditor() }
                    ) { Text("关闭") }
                }
                if (previewBitmap != null) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(onClick = { showOriginal = true }) { Text("查看原图") }
                        OutlinedButton(onClick = { showOriginal = false }) { Text("查看修复结果") }
                        Button(enabled = !busy, onClick = {
                            val ready = previewBitmap ?: return@Button
                            busy = true
                            result = "正在保存修复结果…"
                            AppExecutors.launch("lama-save") {
                                val saved = try { saveLamaResult(ctx, ready) }
                                catch (apErr: Exception) {
                                    AppLog.swallowed("LamaMaskUi", apErr)
                                    LamaSaveResult(false,
                                        "保存失败，原图未改动；修复结果仍保留，可重试")
                                }
                                post {
                                    busy = false
                                    result = saved.message
                                    if (saved.success) {
                                        if (!ready.isRecycled) ready.recycle()
                                        previewBitmap = null
                                        onSaved(saved.message)
                                    }
                                }
                            }
                        }) { Text("确认保存") }
                    }
                    OutlinedButton(enabled = !busy, onClick = {
                        previewBitmap?.let { if (!it.isRecycled) it.recycle() }
                        previewBitmap = null
                        showOriginal = false
                        result = "已放弃这次修复，原图保持不变。"
                    }) { Text("放弃修复结果") }
                }
                if (result.isNotEmpty())
                    Text(result, style =
                        MaterialTheme.typography.bodySmall)
                Text("本地修复模型", style =
                    MaterialTheme.typography.titleSmall)
                Text(status, style =
                    MaterialTheme.typography.bodySmall)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement =
                        Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            result = "正在下载修复模型" +
                                "（约209MB），别关这个界面…"
                            AppExecutors.launch("lama-download") {
                                val text = LamaModelStore
                                    .downloadBlocking(ctx,
                                        LamaModelCatalog
                                            .verifiedFp32) { pct ->
                                        post {
                                            result = "正在下载" +
                                                "修复模型 " + pct +
                                                "%（约209MB）…"
                                        }
                                    }
                                post {
                                    busy = false
                                    result = text
                                    status = LamaModelStore
                                        .status(ctx).plainText
                                }
                            }
                        }
                    ) { Text("下载模型") }
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            importLauncher.launch(
                                arrayOf("*/*"))
                        }
                    ) { Text("导入模型") }
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            result = LamaModelStore.delete(ctx)
                            status = LamaModelStore.status(ctx)
                                .plainText
                        }
                    ) { Text("删除模型") }
                }
                Text(LamaModelCatalog.INT8_NOTE, style =
                    MaterialTheme.typography.bodySmall)
            }
        }
    }
}
