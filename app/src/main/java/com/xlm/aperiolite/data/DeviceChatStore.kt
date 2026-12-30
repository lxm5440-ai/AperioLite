package com.xlm.aperiolite.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.xlm.aperiolite.core.DeviceInterconnectBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

enum class DeviceMsgStatus { SENDING, DELIVERED, FAILED }

data class DeviceChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val peerId: String,
    val fromMe: Boolean,
    val text: String = "",
    val atMs: Long = System.currentTimeMillis(),
    val status: DeviceMsgStatus = DeviceMsgStatus.DELIVERED,
    val attachmentName: String = "",
    val attachmentPath: String = "",
    val attachmentSize: Long = -1L,
    val attachmentIsImage: Boolean = false
) {
    fun hasAttachment(): Boolean = attachmentName.isNotBlank() || attachmentPath.isNotBlank()

    fun displayAttachmentLabel(): String = DeviceInterconnectBridge.formatAttachmentLabel(
        fileName = attachmentName.ifBlank { File(attachmentPath).name },
        mimeOrExt = if (attachmentIsImage) "image/*" else "",
        sizeBytes = attachmentSize
    )
}

/**
 * 独立设备会话持久化存储（与普通 AI 聊天 Store.loadHistory() 完全隔离）。
 *
 * 每台配对设备单独存一个 JSON 文件：`filesDir/device_chats/<safePeerId>.json`，
 * 最多保留最近 200 条消息；每次写入原子递增 [changeVersion] 供 UI 实时刷新。
 */
object DeviceChatStore {
    private const val MAX_MESSAGES_PER_PEER = 200
    private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif")
    private val lock = Any()
    private val changeVersion = AtomicLong(0L)

    fun version(): Long = changeVersion.get()

    fun isImageName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in IMAGE_EXTS
    }

    /** 以文件头兜底识别图片，避免远端文件名缺扩展名/退化为数字时被当成普通文件。 */
    private fun detectImageExtension(file: File): String? = runCatching {
        val h = ByteArray(16)
        val n = file.inputStream().use { it.read(h) }
        fun ascii(offset: Int, value: String): Boolean =
            n >= offset + value.length && value.indices.all {
                h[offset + it].toInt().toChar() == value[it]
            }
        when {
            n >= 8 && h[0] == 0x89.toByte() && ascii(1, "PNG") -> "png"
            n >= 3 && h[0] == 0xFF.toByte() && h[1] == 0xD8.toByte() && h[2] == 0xFF.toByte() -> "jpg"
            ascii(0, "GIF87a") || ascii(0, "GIF89a") -> "gif"
            ascii(0, "RIFF") && ascii(8, "WEBP") -> "webp"
            ascii(0, "BM") -> "bmp"
            n >= 12 && ascii(4, "ftyp") &&
                (ascii(8, "heic") || ascii(8, "heix") || ascii(8, "heif") || ascii(8, "mif1")) -> "heic"
            else -> null
        }
    }.getOrNull()

    private fun dir(ctx: Context): File = File(ctx.filesDir, "device_chats").apply { mkdirs() }

    private fun safeFileName(peerId: String): String {
        val clean = peerId.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").take(64)
        return (if (clean.isBlank()) "unknown_peer" else clean) + ".json"
    }

    private fun fileFor(ctx: Context, peerId: String): File = File(dir(ctx), safeFileName(peerId))

    fun mediaCacheDir(ctx: Context): File = File(ctx.filesDir, "device_chat_media").apply { mkdirs() }

    /** 复制待发送附件到私有目录，确保重进会话后仍可预览图片/显示真实文件大小与名称。 */
    fun copyOutgoingAttachment(ctx: Context, uri: Uri): Triple<String, String, Long>? = runCatching {
        var displayName = "attachment"
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val v = c.getString(idx)?.trim().orEmpty()
                    if (v.isNotBlank() && !v.startsWith("content:") && !v.startsWith("file:")) {
                        displayName = v
                    }
                }
            }
        }
        val safeName = displayName.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80)
            .ifBlank { "attachment" }
        val dst = File(mediaCacheDir(ctx), "${System.currentTimeMillis()}_$safeName")
        var total = 0L
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            dst.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > 50L * 1024L * 1024L) {
                        dst.delete()
                        return@runCatching null
                    }
                    out.write(buf, 0, n)
                }
            }
        } ?: return@runCatching null
        if (total <= 0L) {
            dst.delete()
            return@runCatching null
        }
        Triple(displayName, dst.absolutePath, total)
    }.getOrNull()

    fun load(ctx: Context, peerId: String): List<DeviceChatMessage> = synchronized(lock) {
        val f = fileFor(ctx, peerId)
        if (!f.exists() || !f.isFile) return emptyList()
        runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id").ifBlank { UUID.randomUUID().toString() }
                    val status = runCatching {
                        DeviceMsgStatus.valueOf(o.optString("status", DeviceMsgStatus.DELIVERED.name))
                    }.getOrDefault(DeviceMsgStatus.DELIVERED)
                    add(
                        DeviceChatMessage(
                            id = id,
                            peerId = o.optString("peerId", peerId),
                            fromMe = o.optBoolean("fromMe", false),
                            text = o.optString("text"),
                            atMs = o.optLong("atMs", 0L),
                            status = status,
                            attachmentName = o.optString("attachmentName"),
                            attachmentPath = o.optString("attachmentPath"),
                            attachmentSize = o.optLong("attachmentSize", -1L),
                            attachmentIsImage = o.optBoolean("attachmentIsImage", false)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveLocked(ctx: Context, peerId: String, list: List<DeviceChatMessage>) {
        val capped = list.takeLast(MAX_MESSAGES_PER_PEER)
        val arr = JSONArray()
        capped.forEach { m ->
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("peerId", m.peerId)
                    .put("fromMe", m.fromMe)
                    .put("text", m.text)
                    .put("atMs", m.atMs)
                    .put("status", m.status.name)
                    .put("attachmentName", m.attachmentName)
                    .put("attachmentPath", m.attachmentPath)
                    .put("attachmentSize", m.attachmentSize)
                    .put("attachmentIsImage", m.attachmentIsImage)
            )
        }
        val f = fileFor(ctx, peerId)
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(arr.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(f)) {
            f.writeText(arr.toString(), Charsets.UTF_8)
            tmp.delete()
        }
        changeVersion.incrementAndGet()
    }

    fun append(ctx: Context, msg: DeviceChatMessage): Boolean = synchronized(lock) {
        val list = load(ctx, msg.peerId)
        if (list.any { it.id == msg.id }) return@synchronized false
        saveLocked(ctx, msg.peerId, list + msg)
        true
    }

    fun findMessage(ctx: Context, peerId: String, messageId: String): DeviceChatMessage? =
        load(ctx, peerId).firstOrNull { it.id == messageId }

    fun updateStatus(ctx: Context, peerId: String, msgId: String, status: DeviceMsgStatus) =
        synchronized(lock) {
            val list = load(ctx, peerId)
            val updated = list.map { if (it.id == msgId) it.copy(status = status) else it }
            saveLocked(ctx, peerId, updated)
        }

    private fun unreadPrefs(ctx: Context) =
        ctx.getSharedPreferences("device_chat_unread_v1", Context.MODE_PRIVATE)

    fun unreadCount(ctx: Context, peerId: String): Int =
        unreadPrefs(ctx).getInt(safeFileName(peerId), 0).coerceAtLeast(0)

    fun markRead(ctx: Context, peerId: String) {
        val prefs = unreadPrefs(ctx)
        val key = safeFileName(peerId)
        if (prefs.getInt(key, 0) != 0) {
            prefs.edit().remove(key).apply()
            changeVersion.incrementAndGet()
        }
    }

    private fun incrementUnread(ctx: Context, peerId: String) {
        val prefs = unreadPrefs(ctx)
        val key = safeFileName(peerId)
        val next = (prefs.getInt(key, 0) + 1).coerceAtMost(999)
        prefs.edit().putInt(key, next).apply()
    }

    fun clear(ctx: Context, peerId: String) = synchronized(lock) {
        saveLocked(ctx, peerId, emptyList())
        markRead(ctx, peerId)
    }

    fun deleteMessage(ctx: Context, peerId: String, msgId: String) = synchronized(lock) {
        val list = load(ctx, peerId)
        val next = list.filterNot { it.id == msgId }
        if (next.size != list.size) saveLocked(ctx, peerId, next)
    }

    fun appendIncomingText(ctx: Context, peerId: String, requestId: String, text: String) {
        val id = requestId.ifBlank { UUID.randomUUID().toString() }
        val inserted = append(
            ctx,
            DeviceChatMessage(
                id = id,
                peerId = peerId,
                fromMe = false,
                text = text,
                atMs = System.currentTimeMillis(),
                status = DeviceMsgStatus.DELIVERED
            )
        )
        if (inserted) incrementUnread(ctx, peerId)
    }

    /** 被控端记录收到的远程指令与本机真实执行回执；同 requestId 重放不重复入账。 */
    fun appendIncomingCommand(
        ctx: Context,
        peerId: String,
        requestId: String,
        commandText: String,
        receiptText: String
    ) {
        val baseId = requestId.ifBlank { UUID.randomUUID().toString() }
        val inserted = append(
            ctx,
            DeviceChatMessage(
                id = baseId + "_command",
                peerId = peerId,
                fromMe = false,
                text = "收到指令：${commandText.take(500)}",
                atMs = System.currentTimeMillis(),
                status = DeviceMsgStatus.DELIVERED
            )
        )
        if (inserted) incrementUnread(ctx, peerId)
        append(
            ctx,
            DeviceChatMessage(
                id = baseId + "_receipt",
                peerId = peerId,
                fromMe = true,
                text = receiptText.take(1000),
                atMs = System.currentTimeMillis(),
                status = DeviceMsgStatus.DELIVERED
            )
        )
    }

    fun appendIncomingFile(
        ctx: Context,
        peerId: String,
        file: File,
        messageId: String = UUID.randomUUID().toString()
    ): Boolean {
        val rawName = file.name.ifBlank { "收到文件" }
        val detectedExt = detectImageExtension(file)
        val image = isImageName(rawName) || detectedExt != null
        val cleanName = if (image && !isImageName(rawName)) {
            "远程画面_${System.currentTimeMillis()}.${detectedExt ?: "jpg"}"
        } else rawName
        val inserted = append(
            ctx,
            DeviceChatMessage(
                id = messageId.ifBlank { UUID.randomUUID().toString() },
                peerId = peerId,
                fromMe = false,
                text = "",
                atMs = System.currentTimeMillis(),
                status = DeviceMsgStatus.DELIVERED,
                attachmentName = cleanName,
                attachmentPath = file.absolutePath,
                attachmentSize = file.length().coerceAtLeast(0L),
                attachmentIsImage = image
            )
        )
        if (inserted) incrementUnread(ctx, peerId)
        return inserted
    }
}
