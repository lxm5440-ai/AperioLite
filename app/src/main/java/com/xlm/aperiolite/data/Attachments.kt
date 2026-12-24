package com.xlm.aperiolite.data

import androidx.compose.runtime.Immutable

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexAttachments1 by lazy { Regex("[\\u0000-\\u001f\\u007f]") }
private val cachedRegexAttachments2 by lazy { Regex("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+") }
private val cachedRegexAttachments3 by lazy { Regex("^[A-Za-z0-9+/=\\s]{200,}$") }
private val cachedRegexAttachments4 by lazy { Regex(
        "\\[附(照片|图片|文件|视频|音频)[：:「]([^\\]」\\n]{1,120})[\\]」]") }
private val cachedRegexAttachments5 by lazy { Regex("分析文件「([^」\\n]{1,120})」") }

/**
 * 消息附件的结构化记录（借鉴主流聊天应用：消息里只存引用，
 * 不把图片/文件本体塞进历史）。本体仍走原发送链路（内存
 * base64 / 本机提取文字），这里只记名称/类型/大小/来源/
 * 内容引用，随消息存盘、备份，重启后气泡还能显示带了什么。
 * 纯逻辑无 Android 依赖，单测直跑（@Immutable 只是
 * Compose 稳定性标记注解，不带运行时逻辑）。
 */
@Immutable
data class MsgAttachment(
    val id: String = "",
    val name: String,
    val mime: String = "",
    val sizeBytes: Long = 0L,
    /** picker 选文件 / camera 拍照 / extracted 本机提取文字 /
     *  pasted 粘贴长文本 / generated 生成 / legacy 旧标记迁移 */
    val source: String = "picker",
    /** 内容引用：本地路径、content://、inline:image/jpeg、
     *  extracted-text:N字 等；绝不存 base64 本体 */
    val ref: String = "",
    /** image / video / audio / text / file */
    val kind: String = ""
)

const val MAX_MSG_ATTACHMENTS = 10

private val ATT_SOURCES = setOf(
    "picker", "camera", "extracted", "pasted", "generated", "legacy")
private val ATT_KINDS = setOf("image", "video", "audio", "text", "file")

fun attachmentKindFor(mime: String, name: String): String {
    val m = mime.trim().lowercase()
    return when {
        m.startsWith("image/") -> "image"
        m.startsWith("video/") -> "video"
        m.startsWith("audio/") -> "audio"
        m.startsWith("text/") || m in setOf(
            "application/json", "application/xml") -> "text"
        else -> when (name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic" -> "image"
            "mp4", "mkv", "mov", "avi", "webm" -> "video"
            "mp3", "m4a", "wav", "ogg", "flac", "aac" -> "audio"
            "txt", "md", "json", "csv", "log", "kt", "java", "py",
                "js", "ts", "xml", "html", "css" -> "text"
            else -> "file"
        }
    }
}

fun attachmentMimeForName(name: String): String =
    when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "wav" -> "audio/wav"
        "txt", "md", "log" -> "text/plain"
        "json" -> "application/json"
        "csv" -> "text/csv"
        "pdf" -> "application/pdf"
        "docx" -> "application/vnd.openxmlformats-officedocument" +
            ".wordprocessingml.document"
        "xlsx" -> "application/vnd.openxmlformats-officedocument" +
            ".spreadsheetml.sheet"
        "pptx" -> "application/vnd.openxmlformats-officedocument" +
            ".presentationml.presentation"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }

private fun cleanAttField(s: String, max: Int): String =
    s.replace(cachedRegexAttachments1, " ")
        .trim().take(max)

/**
 * 清洗附件记录：坏项丢弃不整条陪葬、封顶、去重。
 * 引用里若误塞了 data:/base64 长串直接截掉本体只留类型，
 * 防历史被附件本体撑爆（旧代码/外部备份都可能这么干）。
 */
fun sanitizeAttachments(list: List<MsgAttachment>): List<MsgAttachment> {
    val out = mutableListOf<MsgAttachment>()
    val seen = mutableSetOf<String>()
    for (a in list) {
        if (out.size >= MAX_MSG_ATTACHMENTS) break
        val name = cleanAttField(a.name, 120)
        if (name.isEmpty()) continue
        var mime = cleanAttField(a.mime, 80).lowercase()
        if (mime.isNotEmpty() &&
            !cachedRegexAttachments2.matches(mime))
            mime = ""
        if (mime.isEmpty()) mime = attachmentMimeForName(name)
        var ref = cleanAttField(a.ref, 512)
        // 先判原始长度再截断：超长/base64 本体绝不存残片
        if (a.ref.length > 512 || ref.startsWith("data:") ||
            cachedRegexAttachments3.matches(a.ref.trim()))
            ref = "inline:" + mime
        val kind = a.kind.trim().lowercase().takeIf { it in ATT_KINDS }
            ?: attachmentKindFor(mime, name)
        val source = a.source.trim().lowercase()
            .takeIf { it in ATT_SOURCES } ?: "picker"
        val size = a.sizeBytes.coerceIn(0L, 2_000_000_000L)
        var id = cleanAttField(a.id, 64)
        if (id.isEmpty()) id = "att-" +
            (name + "|" + mime + "|" + size + "|" + ref)
                .hashCode().toUInt().toString(16)
        if (!seen.add(id)) continue
        out += MsgAttachment(id, name, mime, size, source, ref, kind)
    }
    return out
}

/**
 * 旧记录兼容：以前附件只写在正文标记里
 * （[附照片：x]/[附文件：x]/[附视频：x]/分析文件「x」），
 * 读到没有结构化字段的旧消息时从标记迁移出记录，
 * 大小未知记 0 不编数。下次存盘就带结构化字段了。
 */
fun legacyAttachmentsFromText(text: String): List<MsgAttachment> {
    val out = mutableListOf<MsgAttachment>()
    val marker = cachedRegexAttachments4
    for (m in marker.findAll(text)) {
        val name = m.groupValues[2].trim()
        if (name.isEmpty()) continue
        val kind = when (m.groupValues[1]) {
            "照片", "图片" -> "image"
            "视频" -> "video"
            "音频" -> "audio"
            else -> attachmentKindFor("", name)
        }
        out += MsgAttachment(
            name = name, mime = attachmentMimeForName(name),
            source = "legacy", ref = "legacy-marker", kind = kind)
    }
    if (out.isEmpty()) {
        cachedRegexAttachments5.find(text)?.let { m ->
            val name = m.groupValues[1].trim()
            if (name.isNotEmpty()) out += MsgAttachment(
                name = name, mime = attachmentMimeForName(name),
                source = "legacy", ref = "legacy-marker",
                kind = attachmentKindFor("", name))
        }
    }
    return sanitizeAttachments(out)
}

fun formatAttachmentSize(bytes: Long): String = when {
    bytes <= 0L -> ""
    bytes < 1024L -> bytes.toString() + "B"
    bytes < 1024L * 1024 -> (bytes / 1024).toString() + "KB"
    else -> String.format(java.util.Locale.US, "%.1fMB",
        bytes / 1048576.0)
}

/** 气泡里一行附件说明，如「📎 报告.docx · 128KB · 文件」。 */
fun attachmentLabel(a: MsgAttachment): String {
    val kindText = when (a.kind) {
        "image" -> "图片"; "video" -> "视频"; "audio" -> "音频"
        "text" -> "文本"; else -> "文件"
    }
    val size = formatAttachmentSize(a.sizeBytes)
    return "📎 " + a.name +
        (if (size.isEmpty()) "" else " · " + size) + " · " + kindText
}

fun attachmentsSummary(list: List<MsgAttachment>): String =
    sanitizeAttachments(list).joinToString("\n") { attachmentLabel(it) }

/**
 * 待发附件合并：同类单槽（照片/二进制附件）新替旧，
 * 提取文本文件可多份累加（多附件）。replaceKinds 里的
 * kind 先清掉再加新记录，其余保留、顺序稳定。
 */
fun mergePendingAttachments(
    existing: List<MsgAttachment>,
    added: MsgAttachment,
    replaceKinds: Set<String> = emptySet()
): List<MsgAttachment> = sanitizeAttachments(
    existing.filter { it.kind !in replaceKinds } + added)
