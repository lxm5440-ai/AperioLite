package com.xlm.aperiolite.tools

import android.content.Context
import android.os.Environment
import android.os.StatFs
import com.xlm.aperiolite.core.Stop
import java.io.File
import java.util.Locale

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexStorageCleanup1 by lazy { Regex("不(清理|清除|清|删|扫描|查)") }
private val cachedRegexStorageCleanup2 by lazy { Regex("^我(刚|已经)?.{0,4}(清理|清除|删).{0,4}(了|过)") }

/** 存储清理/扫描意图：只认明确说法，不拿整句当文件名。 */
internal enum class StorageIntent { NONE, SCAN, CLEAN }

internal fun storageIntent(text: String): StorageIntent {
    val s = text.trim().trimEnd('。', '！', '!', ' ')
    if (s.isEmpty() || s.length > 60) return StorageIntent.NONE
    // 否定不触发：别/不用/先不/没让你…都算；「别忘了清理」
    // 「别担心清理」是催办不是叫停，例外词先摘掉再判
    // （与 DirectRouter.isNegated 同口径，这里独立守一道，
    // 模型调工具时原话也走这里判删不删）。
    var negCheck = s
    for (ex in listOf("不要紧", "别担心", "别忘了", "别忘记",
            "不用谢", "不客气", "别客气", "不得不", "不能不",
            "要不要", "特别", "区别", "别人", "告别", "类别",
            "性别", "识别", "别墅", "别致", "分别", "差别",
            "级别", "别名", "派别", "别称", "送别", "久别",
            "别离", "别扭"))
        negCheck = negCheck.replace(ex, "")
    if (listOf("不要", "别", "不用", "不想", "禁止", "不许",
            "不准", "取消", "先不", "没让你", "谁让你")
            .any { it in negCheck })
        return StorageIntent.NONE
    if (cachedRegexStorageCleanup1.containsMatchIn(negCheck))
        return StorageIntent.NONE
    // 疑问/讨论不触发：「清理缓存会不会删照片」「是否要清理」
    // 是在问，不许真删（storage_advice 标 SAFE，疑问闸门
    // 原先放行 SAFE，这里必须自己拦住）。请求式疑问照办：
    // 「能不能帮我清理垃圾」是下令不是提问。
    val requestForm = listOf("能不能帮我", "可不可以帮我",
        "可以帮我", "能帮我").any { s.startsWith(it) }
    if (listOf("怎么", "如何", "为什么", "为何", "教程", "原理",
            "方法", "技巧", "注意事项", "有什么用", "什么意思",
            "是什么", "会不会", "是否", "是不是", "哪个好",
            "有什么影响", "会怎样", "后果", "怎么样")
            .any { it in s })
        return StorageIntent.NONE
    if (!requestForm &&
        listOf("能不能", "可不可以").any { it in s })
        return StorageIntent.NONE
    if (s.endsWith("吗") || s.endsWith("？") || s.endsWith("?"))
        return StorageIntent.NONE
    // 已完成/在陈述过去，不重复删：「我刚清理了垃圾」
    if (listOf("已经清理", "已经清除", "清理过了", "清理完了",
            "清完了", "删完了", "刚才清理", "上次清理",
            "昨天清理", "前天清理").any { it in s } ||
        cachedRegexStorageCleanup2
            .containsMatchIn(s))
        return StorageIntent.NONE
    // 打开/下载/卸载清理类软件是操作应用，不是清垃圾：
    // 「打开手机清理大师」不许被当成清理指令真删文件
    val head = s.removePrefix("请帮我").removePrefix("帮我")
        .removePrefix("麻烦你").removePrefix("请").trim()
    if (listOf("打开", "启动", "下载", "安装", "卸载")
            .any { head.startsWith(it) })
        return StorageIntent.NONE
    if ((head.startsWith("删除") || head.startsWith("删掉")) &&
        listOf("软件", "应用", "app", "App").any { it in head })
        return StorageIntent.NONE
    // 先备份/先告诉我再清理是多步顺序，直达清理会跳过前一步，
    // 落回模型按顺序办
    if ("先备份" in s || ("备份" in s && "再" in s) ||
        ("之前先" in s && ("清理" in s || "清除" in s)))
        return StorageIntent.NONE
    val junk = listOf("垃圾", "缓存", "临时文件", "清理空间", "腾空间",
        "手机清理", "清理手机", "存储清理")
    val cleanVerb = listOf("清除", "清理", "清掉", "删掉", "删除",
        "清一清", "清一下", "清清", "清缓存", "清垃圾", "清临时",
        "清空间", "清空缓存", "清空垃圾", "删了", "都删", "全删",
        "删光")
    val scanVerb = listOf("扫描", "查询", "查一下", "检查", "看看", "看一下",
        "分析", "统计", "概览")
    val hasJunk = junk.any { it in s }
    val hasClean = cleanVerb.any { it in s }
    val hasScan = scanVerb.any { it in s }
    // 点名删具体东西（照片/短信…）不是清存储垃圾：
    // 「删除缓存的照片」「清理垃圾短信」落回删文件/模型，
    // 不许拿清缓存顶替、删完还报清理成功
    if (hasClean && listOf("照片", "图片", "视频", "短信",
            "联系人", "邮件").any { it in s })
        return StorageIntent.NONE
    // 清理垃圾：清除手机垃圾 / 查询最近垃圾然后删除 / 帮我清缓存
    if (hasJunk && (hasClean || "然后删" in s || "再删" in s))
        return StorageIntent.CLEAN
    if (listOf("腾空间", "腾点空间", "腾出空间", "腾些空间")
            .any { it in s })
        return StorageIntent.CLEAN
    if (s in listOf("清除手机垃圾", "清理手机垃圾", "手机清理",
            "清理垃圾", "清除垃圾", "清理缓存", "清除缓存",
            "清缓存", "清垃圾"))
        return StorageIntent.CLEAN
    // 扫描概览：扫描手机文件 / 看看垃圾有多少 / 存储概览
    if ((hasScan && (hasJunk || "手机文件" in s || "存储" in s ||
            "手机里" in s || "大文件" in s)) ||
        s in listOf("扫描手机文件", "扫描存储", "存储概览",
            "手机文件概览", "大文件排行", "哪些文件占空间"))
        return StorageIntent.SCAN
    if (listOf("扫描手机", "扫描一下手机").any { it in s })
        return StorageIntent.SCAN
    // 只问多少不下令删：「缓存占多少」「最近垃圾有多少」
    if (hasJunk && listOf("占多少", "有多少", "占了多少")
            .any { it in s })
        return StorageIntent.SCAN
    if ("大文件" in s && listOf("有哪些", "排行", "看看", "查")
            .any { it in s })
        return StorageIntent.SCAN
    if (hasJunk && hasScan) return StorageIntent.SCAN
    return StorageIntent.NONE
}

/** 句子像不像一句完整指令（不能拿来当文件名关键词搜）。 */
internal fun looksLikeSentenceKeyword(kw: String): Boolean {
    val s = kw.trim()
    if (s.length > 20) return true
    return listOf("查询", "扫描", "然后", "垃圾", "清理", "清除",
        "手机文件", "最近产生").any { it in s }
}

internal data class FileMeta(
    val name: String, val path: String,
    val size: Long, val modified: Long)

internal data class StorageBuckets(
    val cacheTemp: List<FileMeta>, val empty: List<FileMeta>,
    val large: List<FileMeta>, val recent: List<FileMeta>,
    val byKind: Map<String, Pair<Int, Long>>,
    val totalCount: Int, val totalBytes: Long)

private fun kindOf(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic" -> "图片"
        "mp4", "mkv", "mov", "avi", "webm" -> "视频"
        "mp3", "flac", "wav", "m4a", "ogg" -> "音频"
        "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md",
            "pdf" -> "文档"
        "apk" -> "安装包"
        "zip", "rar", "7z", "tar", "gz" -> "压缩包"
        else -> "其他"
    }
}

/** 是不是能安全删的缓存/临时文件：路径或后缀明确，正在下载的不碰。 */
internal fun isSafeJunk(meta: FileMeta, now: Long): Boolean {
    val lowerPath = meta.path.lowercase().replace('\\', '/')
    val segments = lowerPath.split('/')
    val ext = meta.name.substringAfterLast('.', "").lowercase()
    val ageMs = now - meta.modified
    // 一小时内动过的未完成下载可能还在下，不碰
    if (ext in listOf("part", "crdownload", "download") &&
        ageMs < 3600_000L) return false
    if (segments.any { it in listOf("cache", "caches", "tmp", "temp",
            ".cache", "code_cache") }) return true
    if (ext in listOf("tmp", "temp", "cache", "part", "crdownload"))
        return true
    if (meta.name.startsWith(".") &&
        (meta.name.endsWith(".tmp") || meta.name.endsWith(".cache")))
        return true
    return false
}

internal fun bucketize(
    files: List<FileMeta>, now: Long = System.currentTimeMillis()
): StorageBuckets {
    val cacheTemp = mutableListOf<FileMeta>()
    val empty = mutableListOf<FileMeta>()
    val large = mutableListOf<FileMeta>()
    val recent = mutableListOf<FileMeta>()
    val byKind = linkedMapOf<String, Pair<Int, Long>>()
    var totalBytes = 0L
    for (f in files) {
        totalBytes += f.size
        val kind = kindOf(f.name)
        val old = byKind[kind] ?: (0 to 0L)
        byKind[kind] = (old.first + 1) to (old.second + f.size)
        when {
            f.size == 0L -> empty += f
            isSafeJunk(f, now) -> cacheTemp += f
        }
        if (f.size >= 100L * 1024 * 1024) large += f
        if (now - f.modified in 0..7L * 24 * 3600 * 1000) recent += f
    }
    return StorageBuckets(cacheTemp, empty,
        large.sortedByDescending { it.size },
        recent.sortedByDescending { it.modified },
        byKind, files.size, totalBytes)
}

private fun fmtBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(
        Locale.CHINA, "%.2fGB", bytes / 1073741824.0)
    bytes >= 1024L * 1024 -> String.format(
        Locale.CHINA, "%.1fMB", bytes / 1048576.0)
    bytes >= 1024 -> (bytes / 1024).toString() + "KB"
    else -> bytes.toString() + "B"
}

private data class WalkResult(
    val files: List<File>, val truncated: Boolean,
    val unreadable: Int, val readable: Boolean)

/** 有界遍历手机存储：跳应用自己的文件夹和链接目录，缓存目录照扫。 */
private fun walkStorage(root: File): WalkResult {
    if (!root.canRead()) return WalkResult(emptyList(), false, 1, false)
    val out = mutableListOf<File>()
    var truncated = false
    var unreadable = 0
    var readable = false
    val deadline = System.currentTimeMillis() + 15000
    val stack = ArrayDeque<Pair<File, Int>>()
    stack.addLast(root to 0)
    var scanned = 0
    while (stack.isNotEmpty()) {
        if (Stop.shouldAbort() ||
            System.currentTimeMillis() >= deadline) {
            truncated = true; break
        }
        val (dir, depth) = stack.removeLast()
        val kids = try { dir.listFiles() } catch (_: Exception) { null }
        if (kids == null) { unreadable++; continue }
        readable = true
        for (f in kids) {
            if (++scanned > 60000) {
                truncated = true; stack.clear(); break
            }
            val rel = f.absolutePath.removePrefix(root.absolutePath)
            if (rel.startsWith("/Android/data") ||
                rel.startsWith("/Android/obb")) continue
            if (f.isDirectory) {
                if (isSymlink(f)) continue
                if (depth < 6) stack.addLast(f to depth + 1)
                else truncated = true
            } else if (f.isFile) out += f
        }
    }
    return WalkResult(out, truncated, unreadable, readable)
}

private fun bucketLine(label: String, items: List<FileMeta>): String =
    label + " " + items.size + " 个，占 " +
        fmtBytes(items.sumOf { it.size })

/**
 * 存储扫描/清理真工具：先分类报告，清理时只删缓存/临时/空文件
 * 并逐个核实；大文件和最近文件只列不删，要删用户点名。
 */
internal fun runStorageCleanup(ctx: Context, text: String): ToolResult {
    val intent = storageIntent(text).let {
        if (it == StorageIntent.NONE) StorageIntent.SCAN else it
    }
    val root = storageRoot() ?: return ToolResult(false,
        "读不了手机存储，没扫成。去设置里开文件访问再试")
    val walk = walkStorage(root)
    if (!walk.readable) return ToolResult(false,
        "读不了手机存储，没扫成。去设置里开文件访问再试")
    val metas = walk.files.map {
        FileMeta(it.name, it.absolutePath, it.length(), it.lastModified())
    }
    val b = bucketize(metas)
    val stat = runCatching {
        StatFs(Environment.getDataDirectory().path)
    }.getOrNull()
    val head = buildString {
        append("扫了 ").append(b.totalCount).append(" 个文件，共 ")
            .append(fmtBytes(b.totalBytes))
        if (stat != null) append("；手机可用空间 ")
            .append(fmtBytes(stat.availableBytes))
        if (walk.truncated) append("（文件太多没扫完，下面是已扫到的）")
        if (walk.unreadable > 0) append("（有 ").append(walk.unreadable)
            .append(" 处读不了，统计可能漏）")
        append("。有些应用自己的文件夹看不到，没算进去。\n")
        append(bucketLine("缓存/临时", b.cacheTemp)).append("；")
            .append(bucketLine("空文件", b.empty)).append("；")
            .append(bucketLine("大文件(100MB以上)", b.large))
            .append("；")
            .append(bucketLine("最近7天", b.recent)).append("。")
    }
    if (intent == StorageIntent.SCAN) {
        val kinds = b.byKind.entries
            .sortedByDescending { it.value.second }
            .joinToString("；") {
                it.key + " " + it.value.first + " 个/" +
                    fmtBytes(it.value.second)
            }
        val topLarge = if (b.large.isEmpty()) ""
        else "\n最大的几个：" + b.large.take(5).joinToString("、") {
            it.name + "(" + fmtBytes(it.size) + ")"
        }
        val topRecent = if (b.recent.isEmpty()) ""
        else "\n最近的几个：" + b.recent.take(5).joinToString("、") {
            it.name
        }
        return ToolResult(true, head + "\n按类型：" + kinds +
            topLarge + topRecent +
            "\n只扫描，没删任何文件。要清缓存空文件就说「清除手机垃圾」")
    }
    // 清理：只删安全项，逐个核实
    val safePaths = (b.cacheTemp + b.empty).map { it.path }.toSet()
    val safeFiles = walk.files.filter { it.absolutePath in safePaths }
    if (safeFiles.isEmpty()) return ToolResult(true, head +
        "\n没有能安全删的缓存、临时或空文件，没删任何文件。" +
        if (b.large.isNotEmpty())
            "大文件占得多，要删哪个点名说" else "")
    val outcome = deleteFilesVerified(ctx, safeFiles)
    val tail = when {
        outcome.stopped -> "已停止，删了 " + outcome.done + "/" +
            safeFiles.size + " 个，腾出 " + fmtBytes(outcome.freed)
        outcome.failed.isNotEmpty() -> "删了 " + outcome.done + "/" +
            safeFiles.size + " 个安全项，腾出 " +
            fmtBytes(outcome.freed) + "；" + outcome.failed.size +
            " 个没删掉，可能没权限"
        else -> "已删 " + outcome.done +
            " 个缓存/临时/空文件，腾出 " + fmtBytes(outcome.freed)
    }
    return ToolResult(
        outcome.failed.isEmpty() && !outcome.stopped,
        head + "\n" + tail +
            "。大文件和最近文件没动，要删哪个点名说")
}
