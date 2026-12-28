package com.xlm.aperiolite.core

import com.xlm.aperiolite.part3.crossdevice.DeviceLinkState
import com.xlm.aperiolite.part3.crossdevice.DevicePlatform
import com.xlm.aperiolite.part3.crossdevice.PairedDeviceRecord
import java.util.Locale

/**
 * 统一设备互连桥接层（AP ↔ AP 与 AP → PC 共用视图与回执口径）。
 *
 * 目标：
 * 1. 把 [DeviceLink]（局域网/中继配对设备）与 [com.xlm.aperiolite.part3.crossdevice.CrossDeviceHub]
 *    统一成同一套在线状态、权限范围、能力清单与命令回执结构；
 * 2. 统一图片与普通文件的展示文案：图片只显示图片名与大小，文件显示文件名/类型/大小，
 *    绝不把 Base64、content:// URI 或一串数字 ID 直接暴露给用户。
 */
object DeviceInterconnectBridge {
    enum class DeviceKind { PHONE, PC, UNKNOWN }

    data class UnifiedDeviceState(
        val deviceId: String,
        val displayName: String,
        val kind: DeviceKind,
        val address: String = "",
        val online: Boolean = false,
        val lastSeenAtMs: Long = 0L,
        val scopes: Set<String> = emptySet(),
        val capabilities: Set<String> = emptySet()
    )

    data class UnifiedCommandReceipt(
        val requestId: String,
        val targetDeviceId: String,
        val kind: String,
        val ok: Boolean,
        val summary: String,
        val elapsedMs: Long = 0L
    )

    private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif")
    private val DOC_TYPE_LABELS = mapOf(
        "pdf" to "PDF文档",
        "txt" to "文本",
        "md" to "Markdown",
        "doc" to "Word文档",
        "docx" to "Word文档",
        "xls" to "表格",
        "xlsx" to "表格",
        "csv" to "CSV表格",
        "ppt" to "演示文稿",
        "pptx" to "演示文稿",
        "zip" to "压缩包",
        "7z" to "压缩包",
        "rar" to "压缩包",
        "mp3" to "音频",
        "wav" to "音频",
        "m4a" to "音频",
        "mp4" to "视频",
        "mov" to "视频",
        "mkv" to "视频",
        "apk" to "安装包",
        "json" to "JSON",
        "kt" to "代码",
        "py" to "代码",
        "js" to "代码"
    )

    val PHONE_DEFAULT_CAPABILITIES: Set<String> = setOf(
        "message", "ping", "battery", "device-info", "status",
        "notify", "clipboard", "clipboard-get", "flashlight-on", "flashlight-off",
        "volume-up", "volume-down", "volume-mute", "volume-unmute", "volume-get", "volume-set", "brightness-set",
        "media-play-pause", "media-next", "media-prev", "media-stop",
        "ring", "ring-stop", "vibrate", "screen-wake", "open-url",
        "open-app", "list-apps", "files",
        "agent-task", "capabilities", "open-camera", "open-ap", "latest-photo",
        "screen-capture", "ui-click", "ui-swipe", "ui-key", "ui-input"
    )

    val PC_DEFAULT_CAPABILITIES: Set<String> = setOf(
        "screenshot", "mouse", "key", "type-text", "window-list",
        "clipboard-get", "clipboard-set", "file-get", "file-put",
        "list", "open", "shell", "status", "ping"
    )

    fun fromCrossDeviceRecord(record: PairedDeviceRecord): UnifiedDeviceState {
        val kind = when (record.platform) {
            DevicePlatform.ANDROID -> DeviceKind.PHONE
            DevicePlatform.WINDOWS, DevicePlatform.MACOS, DevicePlatform.LINUX -> DeviceKind.PC
            else -> DeviceKind.UNKNOWN
        }
        val caps = when (kind) {
            DeviceKind.PHONE -> PHONE_DEFAULT_CAPABILITIES
            DeviceKind.PC -> PC_DEFAULT_CAPABILITIES
            DeviceKind.UNKNOWN -> emptySet()
        }
        return UnifiedDeviceState(
            deviceId = record.deviceId,
            displayName = record.displayName,
            kind = kind,
            address = record.lanHost.ifBlank { record.relayEndpoint },
            online = record.state == DeviceLinkState.ONLINE,
            lastSeenAtMs = record.lastSeenAtMs,
            scopes = record.authorizedScopes,
            capabilities = caps
        )
    }

    /** 统一发送 AP -> AP 设备操控命令并返回结构化回执（含耗时）。 */
    fun sendUnifiedCommand(
        store: com.xlm.aperiolite.data.Store,
        peer: com.xlm.aperiolite.data.PeerDevice,
        kind: String,
        text: String = ""
    ): UnifiedCommandReceipt {
        val t0 = System.currentTimeMillis()
        val reqId = java.util.UUID.randomUUID().toString()
        val (ok, msg) = DeviceLink.sendCommand(store, peer, kind, text)
        return receipt(
            requestId = reqId,
            targetDeviceId = peer.id,
            kind = kind,
            ok = ok,
            rawMessage = msg,
            elapsedMs = System.currentTimeMillis() - t0
        )
    }

    /** 构建统一命令回执，确保成功/失败都有可读摘要且不含原始协议噪音。 */
    fun receipt(
        requestId: String,
        targetDeviceId: String,
        kind: String,
        ok: Boolean,
        rawMessage: String,
        elapsedMs: Long = 0L
    ): UnifiedCommandReceipt {
        val clean = rawMessage.trim().replace(Regex("\\s+"), " ").take(240)
            .ifBlank { if (ok) "已执行" else "执行失败" }
        return UnifiedCommandReceipt(
            requestId = requestId.trim(),
            targetDeviceId = targetDeviceId.trim(),
            kind = kind.trim(),
            ok = ok,
            summary = clean,
            elapsedMs = elapsedMs.coerceAtLeast(0L)
        )
    }

    /**
     * 统一图片/普通文件展示标签：
     * - 图片 -> `图片 · xxx.png (1.2 MB)`
     * - 文件 -> `文件 · report.pdf (PDF文档, 420 KB)`
     * 自动过滤 `content://`、`file://` 与纯数字 ID，避免乱码直接上屏。
     */
    fun formatAttachmentLabel(
        fileName: String,
        mimeOrExt: String = "",
        sizeBytes: Long = -1L
    ): String {
        val stripped = fileName.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringBefore('?')
            .trim()
        val safeName = when {
            stripped.isBlank() -> "未命名文件"
            stripped.startsWith("content:") || stripped.startsWith("file:") -> "未命名文件"
            stripped.all { it.isDigit() } && stripped.length >= 6 -> "未命名文件"
            else -> stripped.take(80)
        }
        val ext = safeName.substringAfterLast('.', "")
            .ifBlank { mimeOrExt.substringAfterLast('/').substringAfterLast('.') }
            .lowercase(Locale.ROOT)
        val isImage = ext in IMAGE_EXTS || mimeOrExt.lowercase(Locale.ROOT).startsWith("image/")
        val sizePart = if (sizeBytes >= 0L) formatSize(sizeBytes) else ""
        return if (isImage) {
            if (sizePart.isNotEmpty()) "图片 · $safeName ($sizePart)" else "图片 · $safeName"
        } else {
            val typeLabel = DOC_TYPE_LABELS[ext] ?: ext.uppercase(Locale.ROOT).ifBlank { "文件" }
            if (sizePart.isNotEmpty()) "文件 · $safeName ($typeLabel, $sizePart)"
            else "文件 · $safeName ($typeLabel)"
        }
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 0L) return ""
        return when {
            bytes < 1024L -> "${bytes} B"
            bytes < 1024L * 1024L -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
            bytes < 1024L * 1024L * 1024L -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
            else -> String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }
}
