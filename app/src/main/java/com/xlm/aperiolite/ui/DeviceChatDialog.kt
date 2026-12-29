package com.xlm.aperiolite.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.DeviceInterconnectBridge
import com.xlm.aperiolite.core.DeviceLink
import com.xlm.aperiolite.data.DeviceChatMessage
import com.xlm.aperiolite.data.DeviceChatStore
import com.xlm.aperiolite.data.DeviceMsgStatus
import com.xlm.aperiolite.data.HostDevice
import com.xlm.aperiolite.data.PeerDevice
import com.xlm.aperiolite.data.Store
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 单台已配对设备的专属聊天界面（与普通 AI 聊天完全独立）。
 *
 * 复用现有 [DeviceLink]（发文本/上传文件/ping 探测）、[NodeServer]（收消息/收附件）
 * 与 [DeviceChatStore]（按设备持久化最近 200 条消息）。
 */
private data class PendingDeviceAttachment(
    val name: String,
    val path: String,
    val size: Long
) {
    companion object {
        const val MAX_COUNT = 10
        const val MAX_TOTAL_BYTES = 200L * 1024 * 1024
    }
}

@Composable
fun DeviceChatDialog(
    store: Store,
    peer: PeerDevice,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    val mainHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    var messages by remember(peer.id) { mutableStateOf(DeviceChatStore.load(ctx, peer.id)) }
    var draft by remember(peer.id) { mutableStateOf("") }
    var lastVersion by remember(peer.id) { mutableLongStateOf(DeviceChatStore.version()) }
    var online by remember(peer.id) { mutableStateOf<Boolean?>(null) }
    var checking by remember(peer.id) { mutableStateOf(false) }
    var statusTip by remember(peer.id) { mutableStateOf("") }
    var previewImagePath by remember { mutableStateOf<String?>(null) }
    // 附件先进入待发送区，用户点发送后才真正上传。
    var pendingAttachments by remember(peer.id) {
        mutableStateOf<List<PendingDeviceAttachment>>(emptyList())
    }
    var commandMode by remember(peer.id) { mutableStateOf(false) }
    var allowRemoteScreen by remember(peer.id) {
        mutableStateOf(
            com.xlm.aperiolite.core.DeviceDialogController
                .isScreenControlAllowed(ctx, peer.id)
        )
    }
    val listState = rememberLazyListState()

    fun refreshMessages() {
        messages = DeviceChatStore.load(ctx, peer.id)
        DeviceChatStore.markRead(ctx, peer.id)
        lastVersion = DeviceChatStore.version()
    }

    fun probeOnline() {
        if (checking) return
        checking = true
        AppExecutors.launch {
            val (ok, info) = DeviceLink.ping(store, peer)
            mainHandler.post {
                online = ok
                checking = false
                statusTip = if (ok) "已连接" else info.ifBlank { "当前离线" }
            }
        }
    }

    fun sendTextMsg(existing: DeviceChatMessage? = null, rawText: String = draft) {
        val text = (existing?.text ?: rawText).trim()
        if (text.isEmpty()) return
        val msg = existing?.copy(status = DeviceMsgStatus.SENDING) ?: DeviceChatMessage(
            id = UUID.randomUUID().toString(),
            peerId = peer.id,
            fromMe = true,
            text = text,
            atMs = System.currentTimeMillis(),
            status = DeviceMsgStatus.SENDING
        )
        if (existing == null) {
            DeviceChatStore.append(ctx, msg)
            draft = ""
        } else {
            DeviceChatStore.updateStatus(ctx, peer.id, msg.id, DeviceMsgStatus.SENDING)
        }
        refreshMessages()
        AppExecutors.launch {
            val (ok, err) = DeviceLink.sendText(peer, msg.text, requestId = msg.id)
            DeviceChatStore.updateStatus(
                ctx, peer.id, msg.id,
                if (ok) DeviceMsgStatus.DELIVERED else DeviceMsgStatus.FAILED
            )
            mainHandler.post {
                online = if (ok) true else online
                if (!ok && err.isNotBlank()) statusTip = err
                refreshMessages()
            }
        }
    }

    fun sendCommandMsg(kind: String, cmdText: String, displayLabel: String = cmdText) {
        val label = displayLabel.trim().ifBlank { kind }
        val msgId = UUID.randomUUID().toString()
        DeviceChatStore.append(
            ctx,
            DeviceChatMessage(
                id = msgId,
                peerId = peer.id,
                fromMe = true,
                text = "[指令] $label",
                atMs = System.currentTimeMillis(),
                status = DeviceMsgStatus.SENDING
            )
        )
        draft = ""
        refreshMessages()
        AppExecutors.launch {
            val (ok, replyText) = DeviceLink.sendCommand(store, peer, kind, cmdText, requestId = msgId)
            DeviceChatStore.updateStatus(
                ctx, peer.id, msgId,
                if (ok) DeviceMsgStatus.DELIVERED else DeviceMsgStatus.FAILED
            )
            if (replyText.isNotBlank()) {
                DeviceChatStore.appendIncomingText(
                    ctx, peer.id, "${msgId}_reply", replyText
                )
            }
            mainHandler.post {
                online = if (ok) true else online
                statusTip = replyText.ifBlank { if (ok) "指令已执行" else "指令失败" }
                refreshMessages()
            }
        }
    }

    fun sendFileMsg(localName: String, localPath: String, localSize: Long,
                    existingId: String? = null, caption: String = "",
                    onComplete: (() -> Unit)? = null) {
        val file = File(localPath)
        if (!file.exists()) {
            Toast.makeText(ctx, "本地附件文件已不存在，无法发送", Toast.LENGTH_SHORT).show()
            onComplete?.invoke()
            return
        }
        val msgId = existingId ?: UUID.randomUUID().toString()
        if (existingId == null) {
            DeviceChatStore.append(
                ctx,
                DeviceChatMessage(
                    id = msgId,
                    peerId = peer.id,
                    fromMe = true,
                    text = caption,
                    atMs = System.currentTimeMillis(),
                    status = DeviceMsgStatus.SENDING,
                    attachmentName = localName,
                    attachmentPath = localPath,
                    attachmentSize = localSize,
                    attachmentIsImage = DeviceChatStore.isImageName(localName)
                )
            )
        } else {
            DeviceChatStore.updateStatus(ctx, peer.id, msgId, DeviceMsgStatus.SENDING)
        }
        refreshMessages()
        val queued = AppExecutors.launch("device-file-upload") {
            val (ok, err) = DeviceLink.uploadFile(ctx, store, peer, Uri.fromFile(file))
            DeviceChatStore.updateStatus(
                ctx, peer.id, msgId,
                if (ok) DeviceMsgStatus.DELIVERED else DeviceMsgStatus.FAILED
            )
            mainHandler.post {
                online = if (ok) true else online
                // 成功但未导出下载目录时，保留接收端给出的部分完成提示，
                // 不把“已收到但未导出”压成普通成功而让用户误判。
                statusTip = err.ifBlank {
                    if (ok) "附件已送达对方" else "附件发送失败"
                }
                refreshMessages()
                onComplete?.invoke()
            }
        }
        if (!queued) {
            DeviceChatStore.updateStatus(ctx, peer.id, msgId, DeviceMsgStatus.FAILED)
            statusTip = "后台任务繁忙，附件未排入发送队列，可重试"
            refreshMessages()
            onComplete?.invoke()
        }
    }

    val pickAttachmentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val uniqueUris = uris.distinct()
        val availableSlots = (PendingDeviceAttachment.MAX_COUNT - pendingAttachments.size).coerceAtLeast(0)
        val selectedUris = uniqueUris.take(availableSlots)
        if (selectedUris.isEmpty()) {
            statusTip = "待发送区最多暂存 10 个附件；先发送或移除已有附件"
            return@rememberLauncherForActivityResult
        }
        val initialQueuedBytes = pendingAttachments.sumOf { it.size }
        AppExecutors.launch {
            val copiedItems = mutableListOf<PendingDeviceAttachment>()
            var rejected = 0
            var queuedBytes = initialQueuedBytes
            selectedUris.forEach { uri ->
                val copied = DeviceChatStore.copyOutgoingAttachment(ctx, uri)
                if (copied == null) rejected++ else {
                    val (name, path, size) = copied
                    if (queuedBytes + size > PendingDeviceAttachment.MAX_TOTAL_BYTES) {
                        File(path).delete()
                        rejected++
                    } else {
                        copiedItems.add(PendingDeviceAttachment(name, path, size))
                        queuedBytes += size
                    }
                }
            }
            mainHandler.post {
                val beforeCount = pendingAttachments.size
                if (copiedItems.isNotEmpty()) {
                    pendingAttachments = (pendingAttachments + copiedItems).distinctBy { it.path }.take(10)
                }
                val added = pendingAttachments.size - beforeCount
                val omitted = (uniqueUris.size - selectedUris.size) + rejected
                statusTip = when {
                    added == 0 -> "没有新附件加入（可能重复、文件无法读取或待发送总量超过 200MB）"
                    omitted > 0 -> "已加入 $added 个附件；另有 $omitted 个未加入（单个不超过 50MB，待发送总量不超过 200MB）"
                    else -> "已加入 $added 个附件；确认后点发送"
                }
            }
        }
    }

    LaunchedEffect(peer.id) {
        refreshMessages()
        probeOnline()
    }

    // 实时监听 NodeServer 写入的新消息或新附件
    LaunchedEffect(peer.id) {
        while (true) {
            delay(1200L)
            val v = DeviceChatStore.version()
            if (v != lastVersion) refreshMessages()
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
            color = Color(0xFFF4F6FA)
        ) {
            Column(Modifier.fillMaxSize()) {
                // 顶部状态栏
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.White)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("返回", fontSize = 14.sp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = peer.name,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF1A1F2C),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when (online) {
                                            true -> Color(0xFF22C55E)
                                            false -> Color(0xFFEF4444)
                                            null -> Color(0xFF9CA3AF)
                                        }
                                    )
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = when {
                                    checking -> "正在探测…"
                                    online == true -> "在线 · ${peer.address}"
                                    online == false -> "离线 · 可点重连"
                                    else -> peer.address
                                },
                                fontSize = 11.sp,
                                color = Color(0xFF6B7280),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    TextButton(enabled = !checking, onClick = { probeOnline() }) {
                        Text(if (checking) "…" else "重连", fontSize = 13.sp)
                    }
                    if (messages.isNotEmpty()) {
                        TextButton(onClick = {
                            DeviceChatStore.clear(ctx, peer.id)
                            refreshMessages()
                            statusTip = "已清空本设备会话记录"
                        }) {
                            Text("清空", fontSize = 13.sp, color = Color(0xFFDC2626))
                        }
                    }
                }

                if (statusTip.isNotBlank()) {
                    Text(
                        text = statusTip,
                        fontSize = 11.sp,
                        color = Color(0xFF4B5563),
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFFEFF3F9))
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // 消息列表
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (messages.isEmpty()) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 60.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "这是与「${peer.name}」的专属会话\n（与普通 AI 聊天完全分开，可发文字、图片和文件）",
                                    fontSize = 13.sp,
                                    color = Color(0xFF6B7280)
                                )
                            }
                        }
                    }
                    items(messages, key = { it.id }) { msg ->
                        DeviceChatBubble(
                            msg = msg,
                            onRetry = {
                                when {
                                    msg.hasAttachment() -> sendFileMsg(
                                        msg.attachmentName,
                                        msg.attachmentPath,
                                        msg.attachmentSize,
                                        existingId = msg.id
                                    )
                                    msg.text.startsWith("[指令] ") -> {
                                        val cmd = msg.text.removePrefix("[指令] ").trim()
                                        DeviceChatStore.updateStatus(ctx, peer.id, msg.id, DeviceMsgStatus.SENDING)
                                        refreshMessages()
                                        AppExecutors.launch {
                                            val (ok, replyText) = DeviceLink.sendCommand(
                                                store, peer, "agent-task", cmd, requestId = msg.id
                                            )
                                            DeviceChatStore.updateStatus(
                                                ctx, peer.id, msg.id,
                                                if (ok) DeviceMsgStatus.DELIVERED else DeviceMsgStatus.FAILED
                                            )
                                            if (replyText.isNotBlank()) {
                                                DeviceChatStore.appendIncomingText(
                                                    ctx, peer.id, "${msg.id}_reply", replyText
                                                )
                                            }
                                            mainHandler.post {
                                                online = if (ok) true else online
                                                statusTip = replyText.ifBlank { if (ok) "指令已执行" else "指令失败" }
                                                refreshMessages()
                                            }
                                        }
                                    }
                                    else -> sendTextMsg(existing = msg)
                                }
                            },
                            onPreviewImage = { path -> previewImagePath = path },
                            onOpenFile = { path ->
                                val f = File(path)
                                if (!f.exists()) {
                                    Toast.makeText(ctx, "文件已不存在", Toast.LENGTH_SHORT).show()
                                } else {
                                    runCatching {
                                        val uri = androidx.core.content.FileProvider.getUriForFile(
                                            ctx, "${ctx.packageName}.fileprovider", f
                                        )
                                        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                                            .setDataAndType(uri, "*/*")
                                            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                        ctx.startActivity(intent)
                                    }.onFailure {
                                        Toast.makeText(ctx, "当前目录暂不支持直接打开，请在文件管理查看", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        )
                    }
                }

                // 模式切换 + 快捷指令 + 看屏/操控权限开关条
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFFF8FAFC))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = if (!commandMode) "消息模式" else "切换消息",
                            fontSize = 11.sp,
                            fontWeight = if (!commandMode) FontWeight.Bold else FontWeight.Normal,
                            color = if (!commandMode) Color(0xFF2563EB) else Color(0xFF6B7280),
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (!commandMode) Color(0xFFDBEAFE) else Color.Transparent)
                                .clickable { commandMode = false }
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                        Text(
                            text = if (commandMode) "指令模式" else "切换指令",
                            fontSize = 11.sp,
                            fontWeight = if (commandMode) FontWeight.Bold else FontWeight.Normal,
                            color = if (commandMode) Color(0xFF7C3AED) else Color(0xFF6B7280),
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (commandMode) Color(0xFFEDE9FE) else Color.Transparent)
                                .clickable { commandMode = true }
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = if (allowRemoteScreen) "已允许看屏/操控" else "允许对方看屏/操控: 关",
                            fontSize = 10.sp,
                            color = if (allowRemoteScreen) Color(0xFF15803D) else Color(0xFF6B7280),
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (allowRemoteScreen) Color(0xFFDCFCE7) else Color(0xFFE5E7EB))
                                .clickable {
                                    val next = !allowRemoteScreen
                                    allowRemoteScreen = next
                                    com.xlm.aperiolite.core.DeviceDialogController
                                        .setScreenControlAllowed(ctx, peer.id, next)
                                    statusTip = if (next) "已允许「${peer.name}」查看/操控本机屏幕（仍需 Shizuku 授权）"
                                    else "已关闭「${peer.name}」看屏/操控权限"
                                }
                                .padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                    if (commandMode) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(
                                Triple("截屏", "screen-capture", ""),
                                Triple("最新照片", "latest-photo", ""),
                                Triple("电量", "battery", ""),
                                Triple("开相机", "open-camera", ""),
                                Triple("能力", "capabilities", "")
                            ).forEach { (label, kind, arg) ->
                                Text(
                                    text = label,
                                    fontSize = 11.sp,
                                    color = Color(0xFF374151),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color.White)
                                        .clickable { sendCommandMsg(kind, arg, label) }
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
                // 待发送附件预览：照片显示真实缩略图，文件显示名称和大小。
                if (pendingAttachments.isNotEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxWidth()
                            .background(Color(0xFFEFF4FB))
                            .heightIn(max = 180.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("待发送 ${pendingAttachments.size}/${PendingDeviceAttachment.MAX_COUNT} 个附件",
                                color = Color(0xFF1A1F2C), fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.weight(1f))
                            TextButton(onClick = {
                                pendingAttachments.forEach { File(it.path).delete() }
                                pendingAttachments = emptyList()
                            }) {
                                Text("全部移除", color = Color(0xFFDC2626), fontSize = 12.sp)
                            }
                        }
                        pendingAttachments.forEachIndexed { index, attachment ->
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                val isImage = DeviceChatStore.isImageName(attachment.name)
                                val thumb = remember(attachment.path, isImage) {
                                    if (isImage) decodeSampledBitmap(attachment.path, 240) else null
                                }
                                if (thumb != null) {
                                    Image(bitmap = thumb.asImageBitmap(), contentDescription = "待发送照片预览",
                                        modifier = Modifier.size(42.dp).clip(RoundedCornerShape(7.dp)),
                                        contentScale = ContentScale.Crop)
                                } else Text(if (isImage) "🖼️" else "📄", fontSize = 23.sp)
                                Spacer(Modifier.width(9.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(attachment.name, color = Color(0xFF1A1F2C), fontSize = 12.sp,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(DeviceInterconnectBridge.formatSize(attachment.size),
                                        color = Color(0xFF6B7280), fontSize = 10.sp)
                                }
                                TextButton(onClick = {
                                    File(attachment.path).delete()
                                    pendingAttachments = pendingAttachments.filterIndexed { i, _ -> i != index }
                                }) { Text("移除", color = Color(0xFFDC2626), fontSize = 11.sp) }
                            }
                        }
                    }
                }
                // 底部输入栏
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.White)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = {
                            runCatching { pickAttachmentLauncher.launch(arrayOf("*/*")) }
                                .onFailure {
                                    Toast.makeText(ctx, "打不开文件选择器", Toast.LENGTH_SHORT).show()
                                }
                        }
                    ) {
                        Text("📎", fontSize = 18.sp)
                    }
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        placeholder = {
                            Text(
                                if (commandMode) "发给 ${peer.name} 的指令（如：打开相机 / 截屏 / 电量）"
                                else "发给 ${peer.name}…（也可直接说：打开相机、查电量、截屏）",
                                fontSize = 13.sp
                            )
                        },
                        modifier = Modifier.weight(1f),
                        singleLine = false,
                        maxLines = 4,
                        shape = RoundedCornerShape(22.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(
                        enabled = draft.isNotBlank() || pendingAttachments.isNotEmpty(),
                        onClick = {
                            if (pendingAttachments.isNotEmpty()) {
                                val attachments = pendingAttachments
                                pendingAttachments = emptyList()
                                val caption = draft.trim()
                                draft = ""
                                fun sendNext(index: Int) {
                                    if (index >= attachments.size) return
                                    val attachment = attachments[index]
                                    statusTip = "正在发送第 ${index + 1}/${attachments.size} 个附件"
                                    sendFileMsg(attachment.name, attachment.path,
                                        attachment.size,
                                        caption = if (index == 0) caption else "",
                                        onComplete = { sendNext(index + 1) })
                                }
                                sendNext(0)
                                return@Button
                            }
                            val isNaturalCommand =
                                com.xlm.aperiolite.core.DeviceDialogController
                                    .parseNaturalCommand(draft) != null
                            if (commandMode || isNaturalCommand) {
                                sendCommandMsg("agent-task", draft, draft)
                            } else {
                                sendTextMsg()
                            }
                        },
                        shape = RoundedCornerShape(22.dp)
                    ) {
                        val naturalCommand = com.xlm.aperiolite.core.DeviceDialogController
                            .parseNaturalCommand(draft) != null
                        Text(if (commandMode || naturalCommand) "执行" else "发送", fontSize = 13.sp)
                    }
                }
            }
        }
    }

    // 图片全屏预览
    previewImagePath?.let { path ->
        val bmp = remember(path) { decodeSampledBitmap(path, 1600) }
        Dialog(
            onDismissRequest = { previewImagePath = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.92f))
                    .clickable { previewImagePath = null },
                contentAlignment = Alignment.Center
            ) {
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "图片预览",
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Text("无法预览该图片", color = Color.White, fontSize = 14.sp)
                }
            }
        }
    }
}

@Composable
private fun DeviceChatBubble(
    msg: DeviceChatMessage,
    onRetry: () -> Unit,
    onPreviewImage: (String) -> Unit,
    onOpenFile: (String) -> Unit = {}
) {
    val timeText = remember(msg.atMs) {
        if (msg.atMs <= 0L) "" else SimpleDateFormat("HH:mm", Locale.getDefault())
            .format(Date(msg.atMs))
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (msg.fromMe) Alignment.End else Alignment.Start
    ) {
        val bubbleBg = if (msg.fromMe) Color(0xFF2563EB) else Color.White
        val textColor = if (msg.fromMe) Color.White else Color(0xFF1A1F2C)

        Column(
            modifier = Modifier
                .widthIn(max = 280.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(bubbleBg)
                .padding(horizontal = 12.dp, vertical = 9.dp)
        ) {
            if (msg.hasAttachment()) {
                if (msg.attachmentIsImage && msg.attachmentPath.isNotBlank()) {
                    val thumb = remember(msg.attachmentPath) {
                        decodeSampledBitmap(msg.attachmentPath, 640)
                    }
                    if (thumb != null) {
                        Image(
                            bitmap = thumb.asImageBitmap(),
                            contentDescription = msg.attachmentName,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(180.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onPreviewImage(msg.attachmentPath) },
                            contentScale = ContentScale.Crop
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                    Text(
                        text = msg.displayAttachmentLabel(),
                        color = textColor.copy(alpha = 0.9f),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable(enabled = msg.attachmentPath.isNotBlank()) {
                            onOpenFile(msg.attachmentPath)
                        }
                    ) {
                        Text("📄", fontSize = 20.sp)
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(
                                text = msg.attachmentName.ifBlank { "未命名文件" },
                                color = textColor,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            val sizeLabel = DeviceInterconnectBridge.formatSize(msg.attachmentSize)
                            if (sizeLabel.isNotEmpty()) {
                                Text(
                                    text = sizeLabel,
                                    color = textColor.copy(alpha = 0.78f),
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }
            }
            if (msg.text.isNotBlank()) {
                Text(text = msg.text, color = textColor, fontSize = 14.sp)
            }
        }

        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (timeText.isNotEmpty()) {
                Text(timeText, fontSize = 10.sp, color = Color(0xFF9CA3AF))
            }
            if (msg.fromMe) {
                Spacer(Modifier.width(6.dp))
                when (msg.status) {
                    DeviceMsgStatus.SENDING -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(10.dp),
                            strokeWidth = 1.5.dp,
                            color = Color(0xFF6B7280)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("发送中", fontSize = 10.sp, color = Color(0xFF6B7280))
                    }
                    DeviceMsgStatus.DELIVERED -> {
                        Text("已送达", fontSize = 10.sp, color = Color(0xFF16A34A))
                    }
                    DeviceMsgStatus.FAILED -> {
                        Text("失败", fontSize = 10.sp, color = Color(0xFFDC2626))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "重试",
                            fontSize = 10.sp,
                            color = Color(0xFF2563EB),
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable { onRetry() }
                        )
                    }
                }
            }
        }
    }
}

private fun decodeSampledBitmap(path: String, maxDim: Int): Bitmap? = runCatching {
    val file = File(path)
    if (!file.exists() || !file.isFile) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    var sample = 1
    while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
        sample *= 2
    }
    BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
}.getOrNull()


/**
 * 被控端会话：从「连过我的设备」进入，查看主控发来的消息、
 * 指令与本机执行回执，并直接管理该设备的看屏/操控授权。
 * 单向配对不持有对方令牌，因此此页不伪装成可主动回发的双向聊天。
 */
@Composable
fun HostDeviceChatDialog(
    host: HostDevice,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    var messages by remember(host.id) {
        mutableStateOf(DeviceChatStore.load(ctx, host.id))
    }
    var lastVersion by remember(host.id) {
        mutableLongStateOf(DeviceChatStore.version())
    }
    var allowScreen by remember(host.id) {
        mutableStateOf(
            com.xlm.aperiolite.core.DeviceDialogController
                .isScreenControlAllowed(ctx, host.id)
        )
    }
    var previewImagePath by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()

    fun refresh() {
        messages = DeviceChatStore.load(ctx, host.id)
        DeviceChatStore.markRead(ctx, host.id)
        lastVersion = DeviceChatStore.version()
    }

    LaunchedEffect(host.id) {
        refresh()
        while (true) {
            delay(900L)
            val version = DeviceChatStore.version()
            if (version != lastVersion) refresh()
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxSize()
                .statusBarsPadding().navigationBarsPadding(),
            color = Color(0xFFF4F6FA)
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().background(Color.White)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onDismiss) { Text("返回") }
                    Column(Modifier.weight(1f)) {
                        Text(
                            host.name,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF1A1F2C),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "被控端会话 · 收到的消息与执行回执",
                            fontSize = 11.sp,
                            color = Color(0xFF6B7280)
                        )
                    }
                    TextButton(onClick = { refresh() }) { Text("刷新") }
                }

                Row(
                    Modifier.fillMaxWidth().background(Color.White)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "允许此设备看屏/操控本机",
                            fontSize = 13.sp,
                            color = Color(0xFF1F2937),
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            if (allowScreen)
                                "已允许；截屏和触控仍要求本机 Shizuku 已授权"
                            else "默认关闭；主控的截屏、点击、滑动和输入请求会被拒绝",
                            fontSize = 10.sp,
                            color = Color(0xFF6B7280)
                        )
                    }
                    Switch(
                        checked = allowScreen,
                        onCheckedChange = { enabled ->
                            allowScreen = enabled
                            com.xlm.aperiolite.core.DeviceDialogController
                                .setScreenControlAllowed(ctx, host.id, enabled)
                        }
                    )
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f).fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (messages.isEmpty()) {
                        item {
                            Box(
                                Modifier.fillMaxWidth().padding(top = 64.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "这里会显示主控发来的文字、设备指令，以及本机实际执行结果。",
                                    color = Color(0xFF6B7280),
                                    fontSize = 13.sp
                                )
                            }
                        }
                    }
                    items(messages, key = { it.id }) { msg ->
                        DeviceChatBubble(
                            msg = msg,
                            onRetry = {},
                            onPreviewImage = { previewImagePath = it },
                            onOpenFile = {}
                        )
                    }
                }
                Text(
                    "此设备通过单向配对连接；如需从本机主动回复，请让双方互相配对。",
                    Modifier.fillMaxWidth().background(Color.White)
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    color = Color(0xFF6B7280),
                    fontSize = 11.sp
                )
            }
        }
    }

    previewImagePath?.let { path ->
        val bmp = remember(path) { decodeSampledBitmap(path, 1600) }
        Dialog(
            onDismissRequest = { previewImagePath = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.92f))
                    .clickable { previewImagePath = null },
                contentAlignment = Alignment.Center
            ) {
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "图片预览",
                        modifier = Modifier.fillMaxSize().padding(16.dp),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Text("无法预览该图片", color = Color.White)
                }
            }
        }
    }
}
