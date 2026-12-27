package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.xlm.aperiolite.core.AtomicFileStore
import com.xlm.aperiolite.core.ChannelPolicy
import com.xlm.aperiolite.core.Stop
import java.io.File
import java.util.Locale

// 高频常量正则统一缓存（避免函数内重复编译）
private val cachedOptRegexBuiltinFileOps1 by lazy { Regex("[-_ ]v?\\d+(?:\\.\\d+)+") }
private val cachedOptRegexBuiltinFileOps2 by lazy { Regex("[-_ ]v?(\\d+(?:\\.\\d+)+)") }

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexBuiltinFileOps1 by lazy { Regex("\\.([a-zA-Z0-9]{2,5})\\b") }
private val cachedRegexBuiltinFileOps2 by lazy { Regex("(?:/storage/emulated/0|/sdcard)?/[\\w\\-./\\u4e00-\\u9fa5]+|" +
        "(?:Download|Documents|DCIM|Pictures|Movies|Music)/" +
        "[\\w\\-./\\u4e00-\\u9fa5]+") }
private val cachedRegexBuiltinFileOps3 by lazy { Regex("^.+ \\(\\d+\\)(\\.[A-Za-z0-9]{1,10})?$") }
private val cachedRegexBuiltinFileOps5 by lazy { Regex("「([^」]{1,120})」") }
private val cachedRegexBuiltinFileOps6 by lazy { Regex(
        "[\\w\\-\\u4e00-\\u9fa5]+(?:\\.[a-zA-Z0-9]{1,10})+\\b") }
private val cachedRegexBuiltinFileOps7 by lazy { Regex("[\\w\\-\\u4e00-\\u9fa5]+\\.[a-zA-Z0-9]{2,5}\\b") }

internal fun storageRoot(): File? =
    Environment.getExternalStorageDirectory()

internal fun downloadDir(): File? =
    Environment.getExternalStoragePublicDirectory(
        Environment.DIRECTORY_DOWNLOADS)

/** 文本里提到的类型 → 扩展名集合。目录词先剥掉：
 *  「视频目录全部文件」是删目录里全部文件，不是只删视频。 */
private fun extsForText(t: String): Set<String> {
    var s = t
    for (w in listOf("文档目录", "图片目录", "视频目录", "音乐目录",
            "相机目录", "下载目录", "文档文件夹", "文档里",
            "图片里", "视频里", "音乐里"))
        s = s.replace(w, "")
    val lower = s.lowercase()
    val out = mutableSetOf<String>()
    if ("apk" in lower || "安装包" in s) out += "apk"
    if ("zip" in lower || "压缩包" in s) out += "zip"
    if ("pdf" in lower) out += "pdf"
    if ("照片" in s || "图片" in s) out += listOf("jpg", "jpeg", "png", "webp")
    if ("视频" in s) out += listOf("mp4", "mkv", "mov", "avi")
    if ("音频" in s || "音乐文件" in s) out += listOf("mp3", "flac", "wav", "m4a")
    if ("文档" in s) out += listOf("doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt")
    // 「所有.apk文件」这类直接写扩展名的
    cachedRegexBuiltinFileOps1.findAll(lower).forEach {
        out += it.groupValues[1]
    }
    return out
}

/** 文件名是不是这类文件：正常扩展名 + 浏览器重名副本
 *  「AP2.apk (12)」都算——副本扩展名不在末尾，旧版按
 *  substringAfterLast 判会把它们全漏掉，用户在文件管理器里
 *  明明看得到 apk、AP 却报「没有 apk」。 */
internal fun nameMatchesExts(name: String, exts: Set<String>): Boolean {
    if (exts.isEmpty()) return true
    val lower = name.lowercase()
    return exts.any { ext ->
        lower.endsWith("." + ext) ||
            Regex("\\." + Regex.escape(ext) + "\\s*\\(\\d+\\)$")
                .containsMatchIn(lower)
    }
}

internal data class ScanResult(
    val files: List<File>, val truncated: Boolean, val readable: Boolean,
    /** 扫不全的原因（人话）；空=真扫完了。 */
    val incomplete: String = "",
    /** 没进的隐藏目录数：shell find 能补扫，补上后不算漏。 */
    val hiddenSkipped: Int = 0,
    /** 没跟进去的符号链接/指向存储外目录数：三路都补不全，
     *  必须声明漏扫，不能报「没有/全删完」。 */
    val symlinkSkipped: Int = 0,
    /** truncated 是不是只因隐藏目录没进（shell 补扫后可清）。 */
    val hiddenOnlyTruncation: Boolean = false)

/** 规范路径真在手机存储内（防符号链接指到存储外/Android 私有目录）。 */
private fun insideStorageCanon(f: File, rootCanon: File): Boolean {
    val canon = runCatching { f.canonicalFile }.getOrNull() ?: return false
    if (canon.path != rootCanon.path &&
        !canon.path.startsWith(rootCanon.path + "/")) return false
    return true // 删限制：Android/data、obb 照扫照办
}

/** 有限深度+限时遍历手机存储（找文件/删文件共用同一套边界）：
 *  跳过隐藏目录和 Android/data、Android/obb 应用私有目录。 */
internal fun scanStorage(
    scope: File, exts: Set<String>, kw: String,
    maxHits: Int = 300, timeoutMs: Long = 8000
): ScanResult {
    if (!scope.canRead()) return ScanResult(emptyList(), false, false)
    val root = storageRoot() ?: return ScanResult(emptyList(), false, false)
    val rootCanon = runCatching { root.canonicalFile }.getOrNull()
        ?: return ScanResult(emptyList(), false, false)
    if (!insideStorageCanon(scope, rootCanon))
        return ScanResult(emptyList(), false, false)
    val hits = mutableListOf<File>()
    val deadline = System.currentTimeMillis() + timeoutMs
    val stack = ArrayDeque<Pair<File, Int>>()
    stack.addLast(scope to 0)
    var scanned = 0
    var truncated = false
    var readable = true
    var hiddenSkipped = 0
    var symlinkSkipped = 0
    while (stack.isNotEmpty()) {
        if (System.currentTimeMillis() >= deadline || hits.size >= maxHits) {
            truncated = true; break
        }
        val (dir, depth) = stack.removeLast()
        val children = try { dir.listFiles() } catch (e: Exception) {
            AppLog.swallowed("BuiltinFileOps", e); null }
        if (children == null) {
            // 某个目录读不了就是没扫全，不能当空目录报「没有」
            truncated = true
            if (dir == scope) readable = false
            continue
        }
        for (f in children) {
            if (++scanned > 60000) {
                truncated = true; stack.clear(); break
            }
            if (f.isDirectory) {
                // 符号链接目录一律不进：指向存储内也会把目标
                // 文件当成本目录的扫出来删掉，防扫/删穿越；
                // 隐藏/符号链接/太深没进去都算没扫完，要声明漏扫，
                // 不能静默跳过再报「没有」
                when {
                    f.name.startsWith(".") -> hiddenSkipped++
                    isSymlink(f) || !insideStorageCanon(f, rootCanon) ->
                        symlinkSkipped++
                    depth < 6 -> stack.addLast(f to depth + 1)
                    else -> truncated = true
                }
            } else if (when {
                    // 父目录已验在存储内；文件条目本身（含符号链接、
                    // 悬空链接）按名字算命中，删的也是条目本身，
                    // 不因链接目标在存储外就静默漏掉
                    exts.isNotEmpty() -> nameMatchesExts(f.name, exts)
                    kw.isNotEmpty() -> kw.lowercase() in f.name.lowercase()
                    else -> true
                }) hits += f
        }
    }
    val hiddenOnly = !truncated && hiddenSkipped > 0 &&
        symlinkSkipped == 0
    if (hiddenSkipped > 0 || symlinkSkipped > 0) truncated = true
    val reasons = mutableListOf<String>()
    if (hiddenSkipped > 0)
        reasons += hiddenSkipped.toString() +
            " 个隐藏目录没进，里面的文件可能漏"
    if (symlinkSkipped > 0)
        reasons += symlinkSkipped.toString() +
            " 个符号链接目录没跟进去，目标里的文件可能漏"
    return ScanResult(dedupeCanonical(hits), truncated, readable,
        reasons.joinToString("；"), hiddenSkipped, symlinkSkipped,
        hiddenOnly)
}


/** shell 单引号转义：路径/关键词拼进命令前必过这里。 */
internal fun shellQuote(raw: String): String =
    "'" + raw.replace("'", "'\\''") + "'"

/** 只读 find 命令（根/Shizuku 兜底发现）：含隐藏目录、不限深度，
 *  只剪掉 Android/data、Android/obb 应用私有目录。
 *  文件管理器能看到的 apk 多半在隐藏/深层目录或没开全部文件
 *  访问时 File 扫描看不见的地方，光靠 scanStorage 会报「没有」。 */
internal fun shellFindCommand(
    scopePath: String, exts: Set<String>, kw: String, maxHits: Int,
    excludePaths: List<String> = emptyList()
): String {
    val pats = when {
        exts.isNotEmpty() -> exts.flatMap { ext ->
            listOf("-iname " + shellQuote("*." + ext),
                "-iname " + shellQuote("*." + ext + " (*)"))
        }
        kw.isNotEmpty() -> listOf("-iname " + shellQuote(
            "*" + kw.replace("\\", "\\\\").replace("*", "\\*")
                .replace("?", "\\?").replace("[", "\\[") + "*"))
        else -> emptyList()
    }
    // 符号链接条目（-type l）也算命中：文件管理器里看得见，
    // 删的也是链接本身；只认 -type f 会静默漏掉它们
    val match = if (pats.isEmpty()) "\\( -type f -o -type l \\)"
        else "\\( -type f -o -type l \\) \\( " +
            pats.joinToString(" -o ") + " \\)"
    // 排除目录（如「排除下载目录」）：结果里不许出现，
    // 也不占 head 名额把真命中挤掉
    val exclude = excludePaths.joinToString("") { p ->
        " ! -path " + shellQuote(p) +
            " ! -path " + shellQuote(p + "/*")
    }
    return "find " + shellQuote(scopePath) + exclude +
        " " + match + " -print 2>/dev/null | head -n " +
        (maxHits + 1)
}

/** 发现结果过滤：条目父目录真在 scope 内、名字对得上。
 *  只 canonical 化父目录、保留最后一截原名：符号链接条目
 *  返回链接本身（删链接不删目标），名字也按链接名判；
 *  旧版返回 canonical 目标，链接名对得上却被目标名/目标
 *  位置过滤掉，或删到目标文件。 */
private fun discoveredFile(
    path: String, scopeCanon: File, rootCanon: File,
    exts: Set<String>, kw: String
): File? {
    val f = File(path.trim())
    if (f.name.isEmpty() || f.name == "." || f.name == "..") return null
    val parent = f.parentFile ?: return null
    val parentCanon = runCatching { parent.canonicalFile }
        .getOrNull() ?: return null
    if (parentCanon.path != scopeCanon.path &&
        !parentCanon.path.startsWith(scopeCanon.path + "/")) return null
    if (!insideStorageCanon(parentCanon, rootCanon)) return null
    if (exts.isNotEmpty() && !nameMatchesExts(f.name, exts))
        return null
    if (exts.isEmpty() && kw.isNotEmpty() &&
        kw.lowercase() !in f.name.lowercase()) return null
    return File(parentCanon, f.name)
}

/** 系统媒体索引里找：文件管理器「安装包」分类走的就是这类索引，
 *  隐藏目录/深层目录里的 apk 也在里面。查不到不报错，返回空。 */
private fun mediaStoreDiscover(
    ctx: Context, scopeCanon: File, rootCanon: File,
    exts: Set<String>, kw: String, maxHits: Int
): List<File> {
    val out = mutableListOf<File>()
    runCatching {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (exts.isNotEmpty()) {
            for (ext in exts) {
                clauses += MediaStore.MediaColumns.DISPLAY_NAME +
                    " LIKE ?"
                args += "%." + ext
                clauses += MediaStore.MediaColumns.DISPLAY_NAME +
                    " LIKE ?"
                args += "%." + ext + " (%"
            }
            if ("apk" in exts) {
                clauses += MediaStore.MediaColumns.MIME_TYPE + "=?"
                args += "application/vnd.android.package-archive"
            }
        } else if (kw.isNotEmpty()) {
            clauses += MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?"
            args += "%" + kw.replace("%", "\\%")
                .replace("_", "\\_") + "%"
        }
        val selection = if (clauses.isEmpty()) null
            else clauses.joinToString(" OR ") { "(" + it + ")" }
        ctx.contentResolver.query(
            MediaStore.Files.getContentUri("external"),
            arrayOf(MediaStore.MediaColumns.DATA),
            selection, args.toTypedArray(), null)?.use { c ->
            val col = c.getColumnIndex(MediaStore.MediaColumns.DATA)
            if (col >= 0) while (c.moveToNext() &&
                out.size <= maxHits) {
                if (Stop.shouldAbort()) break
                val path = c.getString(col) ?: continue
                discoveredFile(path, scopeCanon, rootCanon, exts, kw)
                    ?.let { out += it }
            }
        }
    }.onFailure { AppLog.swallowed("BuiltinFileOps", it) }
    return out
}

/**
 * 三路合并发现（找文件/删文件共用，列得出的就删得掉）：
 * ① File 扫描 ② 系统媒体索引 ③ 已授权根/Shizuku 只读 find。
 * 旧版只有①：没开全部文件访问时扫描几乎看不见别人下载的
 * apk、隐藏/深层目录又被跳过，0.2 秒就报「没有 apk」。
 * 没开全部文件访问、又没有 shell 通道时，扫不全就标 truncated，
 * 绝不把「看不见」报成「没有」。
 */
internal fun discoverFiles(
    ctx: Context?, scope: File, exts: Set<String>, kw: String,
    maxHits: Int = 300, timeoutMs: Long = 15000
): ScanResult {
    val base = scanStorage(scope, exts, kw, maxHits, timeoutMs)
    val root = storageRoot() ?: return base
    val rootCanon = runCatching { root.canonicalFile }.getOrNull()
        ?: return base
    val scopeCanon = runCatching { scope.canonicalFile }.getOrNull()
        ?: return base
    // 三路路径写法不一（/sdcard 与 /storage/emulated/0、
    // 符号链接目录别名），按 canonical 去重，同一文件只算一个
    val byPath = LinkedHashMap<String, File>()
    base.files.forEach { byPath.putIfAbsent(canonicalKey(it), it) }
    // 除隐藏没进以外的截断（超时/超量/符号链接等）单独记，
    // shell 补扫隐藏时不能把这些一起清掉
    var truncated = base.truncated && !base.hiddenOnlyTruncation
    if (ctx != null && byPath.size <= maxHits) {
        mediaStoreDiscover(ctx, scopeCanon, rootCanon, exts, kw,
            maxHits).forEach {
            byPath.putIfAbsent(canonicalKey(it), it) }
    }
    // shell 只读 find：已授权才走；以前授权过根的静默恢复一次
    var shellOk = false
    if (ctx != null && !Stop.shouldAbort()) {
        if (ChannelPolicy.bestShellChannel() == null)
            ChannelPolicy.tryRestoreRoot(ctx)
        if (ChannelPolicy.bestShellChannel() != null) {
            val cmd = shellFindCommand(
                scopeCanon.absolutePath, exts, kw, maxHits)
            val got = ChannelPolicy.runShellBytes(
                cmd, timeoutSec = 20, retryOnEmpty = true)
            if (got != null) {
                shellOk = true
                val lines = String(got.second, Charsets.UTF_8)
                    .lines().filter { it.isNotBlank() }
                if (lines.size > maxHits) truncated = true
                lines.take(maxHits).forEach { line ->
                    discoveredFile(line, scopeCanon, rootCanon,
                        exts, kw)?.let {
                        byPath.putIfAbsent(canonicalKey(it), it) }
                }
            }
        }
    }
    val allFiles = Build.VERSION.SDK_INT < 30 ||
        Environment.isExternalStorageManager()
    // 媒体索引+File 扫描都可能漏（没全部文件访问时尤其），
    // 没有 shell 兜底扫全时不能断言「没有」
    if (!shellOk && !allFiles) truncated = true
    if (byPath.size > maxHits) truncated = true
    // shell find 进隐藏目录：只因隐藏没进的截断可清；
    // 没 shell 补扫时隐藏漏扫仍算没扫完。符号链接目录
    // find 也不跟，漏扫声明保留
    if (base.hiddenOnlyTruncation && !shellOk) truncated = true
    val reasons = mutableListOf<String>()
    if (base.hiddenSkipped > 0 && !shellOk)
        reasons += base.hiddenSkipped.toString() +
            " 个隐藏目录没进，里面的文件可能漏"
    if (base.symlinkSkipped > 0)
        reasons += base.symlinkSkipped.toString() +
            " 个符号链接目录没跟进去，目标里的文件可能漏"
    if (!shellOk && !allFiles)
        reasons += "没开「全部文件访问」，别人下载的文件可能看不见"
    return ScanResult(
        byPath.values.take(maxHits), truncated,
        base.readable || byPath.isNotEmpty() || shellOk,
        reasons.joinToString("；"),
        if (shellOk) 0 else base.hiddenSkipped,
        base.symlinkSkipped)
}


/**
 * 分批续扫状态：待扫目录栈跨批保留。旧版每调一次 delete_files
 * 都从根目录重新扫、6万条/15秒截断后回「再说一次继续扫」，
 * 模型换说法重调又从头扫，60步也扫不完（真机 2026-12-24）。
 * 现在工具内部一批批接着扫到栈空为止，一次调用真删完，
 * 不再把续扫甩给模型/用户反复重调。
 */
internal class ScanBatchState(scope: File) {
    val stack = ArrayDeque<Pair<File, Int>>()
    var scanned = 0
    var unreadableDirs = 0
    var deepSkipped = 0
    /** 隐藏目录没进数（shell find 可补，补不上要声明）。 */
    var hiddenSkipped = 0
    /** 符号链接/指向存储外目录没跟数（三路都补不全，要声明）。 */
    var symlinkSkipped = 0
    var batches = 0
    init { stack.addLast(scope to 0) }
    val done: Boolean get() = stack.isEmpty()
}

/** 扫一批（条数或时长到限就停，栈留着下一批续扫，不丢进度）。 */
internal fun scanStorageBatch(
    rootCanon: File, exts: Set<String>, kw: String,
    state: ScanBatchState, batchEntries: Int = 20000,
    batchMs: Long = 8000, maxDepth: Int = 12,
    excludeCanonPaths: Set<String> = emptySet()
): List<File> {
    val hits = mutableListOf<File>()
    val deadline = System.currentTimeMillis() + batchMs
    var inBatch = 0
    state.batches++
    while (state.stack.isNotEmpty()) {
        if (inBatch >= batchEntries ||
            System.currentTimeMillis() >= deadline) break
        if (Stop.shouldAbort()) break
        val (dir, depth) = state.stack.removeLast()
        val children = try { dir.listFiles() } catch (e: Exception) {
            AppLog.swallowed("BuiltinFileOps", e); null }
        if (children == null) { state.unreadableDirs++; continue }
        for (f in children) {
            state.scanned++; inBatch++
            if (f.isDirectory) {
                when {
                    // 用户明确排除的目录（如排除下载）不进，
                    // 这是按要求跳过，不算漏扫
                    excludeCanonPaths.isNotEmpty() &&
                        runCatching { f.canonicalPath }.getOrNull()
                            in excludeCanonPaths -> Unit
                    f.name.startsWith(".") -> state.hiddenSkipped++
                    isSymlink(f) ||
                        !insideStorageCanon(f, rootCanon) ->
                        state.symlinkSkipped++
                    depth < maxDepth ->
                        state.stack.addLast(f to depth + 1)
                    else -> state.deepSkipped++
                }
            } else if (when {
                    // 父目录已验 canonical 在存储内，文件不再逐个
                    // canonical（每文件一次系统调用是扫描慢的主因）；
                    // 符号链接文件删的是链接本身，不跟目标
                    exts.isNotEmpty() -> nameMatchesExts(f.name, exts)
                    kw.isNotEmpty() ->
                        kw.lowercase() in f.name.lowercase()
                    else -> true
                }) hits += f
        }
    }
    return hits
}

/**
 * 批量删除专用：分批续扫到真扫完（媒体索引+文件遍历+已授权
 * shell 三路合并），一次调用拿全清单再真删。扫不全只剩
 * 真原因（没全部文件访问看不见别人的文件/目录读不了/太深），
 * 明说原因收尾，不再回「再说一次继续扫」诱发模型循环重调。
 */
internal fun discoverFilesComplete(
    ctx: Context?, scope: File, exts: Set<String>, kw: String,
    excludeDirs: List<File> = emptyList()
): ScanResult {
    val root = storageRoot()
        ?: return ScanResult(emptyList(), true, false, "读不了手机存储")
    val rootCanon = runCatching { root.canonicalFile }.getOrNull()
        ?: return ScanResult(emptyList(), true, false, "读不了手机存储")
    val scopeCanon = runCatching { scope.canonicalFile }.getOrNull()
        ?: return ScanResult(emptyList(), true, false, "读不了目标目录")
    if (!insideStorageCanon(scope, rootCanon))
        return ScanResult(emptyList(), true, false, "目标不在手机存储内")
    val excludeCanon = excludeDirs.mapNotNull {
        runCatching { it.canonicalPath }.getOrNull() }.toSet()
    fun excluded(f: File): Boolean {
        if (excludeCanon.isEmpty()) return false
        val parent = f.parentFile?.let {
            runCatching { it.canonicalPath }.getOrNull() }
            ?: return false
        return excludeCanon.any { parent == it ||
            parent.startsWith(it + "/") }
    }
    // 三路按 canonical 去重：/sdcard 与 /storage/emulated/0
    // 等别名路径指向同一文件时只算一个，不重复删/重复计数
    val byPath = LinkedHashMap<String, File>()
    fun offer(f: File) {
        if (!excluded(f)) byPath.putIfAbsent(canonicalKey(f), f)
    }
    // ① 媒体索引全量（安装包分类走的就是它，深层/隐藏也在）
    if (ctx != null) mediaStoreDiscover(
        ctx, scopeCanon, rootCanon, exts, kw, 50000)
        .forEach { offer(it) }
    // ② 文件遍历分批续扫到栈空（每批让出检查停止，不截断丢弃）
    val state = ScanBatchState(scope)
    val scopeReadable = scope.canRead()
    while (!state.done && !Stop.shouldAbort()) {
        scanStorageBatch(rootCanon, exts, kw, state,
            excludeCanonPaths = excludeCanon)
            .forEach { offer(it) }
        if (byPath.size > 50000) break
    }
    // ③ 已授权 shell 只读 find 全量兜底
    var shellOk = false
    var shellOverflow = false
    if (ctx != null && !Stop.shouldAbort()) {
        if (ChannelPolicy.bestShellChannel() == null)
            ChannelPolicy.tryRestoreRoot(ctx)
        if (ChannelPolicy.bestShellChannel() != null) {
            val got = ChannelPolicy.runShellBytes(
                shellFindCommand(scopeCanon.absolutePath, exts, kw,
                    50000, excludeCanon.toList()),
                timeoutSec = 60, retryOnEmpty = true)
            if (got != null) {
                shellOk = true
                val lines = String(got.second, Charsets.UTF_8).lines()
                    .filter { it.isNotBlank() }
                // 超过上限被 head 截掉的不能静默丢，要声明没扫全
                if (lines.size > 50000) shellOverflow = true
                lines.take(50000)
                    .forEach { line ->
                        discoveredFile(line, scopeCanon, rootCanon,
                            exts, kw)?.let { offer(it) } }
            }
        }
    }
    val allFiles = Build.VERSION.SDK_INT < 30 ||
        Environment.isExternalStorageManager()
    val reasons = mutableListOf<String>()
    if (Stop.shouldAbort()) reasons += "已停止"
    if (!shellOk && !allFiles)
        reasons += "没开「全部文件访问」，别人下载的文件可能看不见"
    if (state.unreadableDirs > 0)
        reasons += state.unreadableDirs.toString() + " 个目录读不了"
    if (state.deepSkipped > 0)
        reasons += "超过12层深的目录没进"
    // 隐藏目录 shell find 能补扫，补不上必须声明漏扫；
    // 符号链接目录三路都不跟进去，永远声明
    if (state.hiddenSkipped > 0 && !shellOk)
        reasons += state.hiddenSkipped.toString() +
            " 个隐藏目录没进，里面的文件可能漏"
    if (state.symlinkSkipped > 0)
        reasons += state.symlinkSkipped.toString() +
            " 个符号链接目录没跟进去，目标里的文件可能漏"
    if (byPath.size > 50000 || shellOverflow)
        reasons += "文件超过5万个"
    if (!state.done && !Stop.shouldAbort() &&
        byPath.size <= 50000)
        reasons += "还没扫完"
    return ScanResult(byPath.values.toList(), reasons.isNotEmpty(),
        scopeReadable || byPath.isNotEmpty() || shellOk,
        reasons.joinToString("；"),
        if (shellOk) 0 else state.hiddenSkipped,
        state.symlinkSkipped)
}

internal fun fmtFileSize(bytes: Long): String {
    val mb = bytes / 1048576.0
    return if (mb >= 1) String.format(Locale.CHINA, "%.1fMB", mb)
    else (bytes / 1024).toString() + "KB"
}

internal fun relPath(f: File): String {
    val root = storageRoot() ?: return f.absolutePath
    return f.absolutePath.removePrefix(root.absolutePath)
        .ifEmpty { "/" }
}

/** 把文本里的路径解析成手机存储内的文件；存储外/系统路径返回 null。
 *  认 /Download/a.apk、Download/a.apk、/storage/emulated/0/Download/a.apk、
 *  sdcard/Download/a.apk 几种写法。 */
internal fun resolveStoragePath(raw: String): File? {
    val root = storageRoot() ?: return null
    var p = raw.trim().trim('「', '」', '"', '\'', '，', ',', '。', ' ')
    p = p.removePrefix("/storage/emulated/0").removePrefix("/sdcard")
    if (p.isEmpty() || p == "/") return null
    val f = if (p.startsWith("/")) File(root, p.removePrefix("/"))
        else File(root, p)
    val canon = runCatching { f.canonicalFile }.getOrNull() ?: return null
    val rootCanon = runCatching { root.canonicalFile }.getOrNull()
        ?: return null
    if (canon.path == rootCanon.path) return null
    if (!canon.path.startsWith(rootCanon.path + "/")) return null
    return canon
}

/**
 * 路径原文对应的文件（不 canonical 化最后一截）：
 * 删符号链接时要删链接本身，resolveStoragePath 返回的是
 * 目标文件，拿它删会删到目标。父目录仍验 canonical 在存储内。
 */
private fun rawStorageFile(raw: String): File? {
    val root = storageRoot() ?: return null
    var p = raw.trim().trim('「', '」', '"', '\'', '，', ',', '。', ' ')
    p = p.removePrefix("/storage/emulated/0").removePrefix("/sdcard")
    if (p.isEmpty() || p == "/") return null
    if (p.split('/').any { it == ".." }) return null
    val f = if (p.startsWith("/")) File(root, p.removePrefix("/"))
        else File(root, p)
    val rootCanon = runCatching { root.canonicalFile }.getOrNull()
        ?: return null
    val parentCanon = f.parentFile?.let {
        runCatching { it.canonicalFile }.getOrNull() } ?: return null
    if (parentCanon.path != rootCanon.path &&
        !parentCanon.path.startsWith(rootCanon.path + "/")) return null
    return f
}

/** 从一句话里抽路径样子的片段。 */
internal fun pathsInText(t: String): List<String> =
    cachedRegexBuiltinFileOps2
        .findAll(t).map { it.value.trimEnd('.', '。') }
        .filter { it.length > 1 }.toList()

/**
 * 多目录完整发现（相册=DCIM+Pictures、Documents和DCIM等）：
 * 逐目录分批扫完再 canonical 去重合并；某个目录读不了/
 * 不存在要单独声明，不静默当空目录，也不拖垮其他目录
 * 已扫到的结果。排除目录（如排除下载）三路都不收。
 */
internal fun discoverFilesCompleteMulti(
    ctx: Context?, scopes: List<File>, exts: Set<String>, kw: String,
    excludeDirs: List<File> = emptyList()
): ScanResult {
    if (scopes.isEmpty())
        return ScanResult(emptyList(), true, false, "没有可扫的目录")
    // canonical 去重 + 被大目录包含的小目录不重复扫
    val canonScopes = LinkedHashMap<String, File>()
    scopes.forEach { s ->
        val key = runCatching { s.canonicalPath }
            .getOrDefault(s.absolutePath)
        canonScopes.putIfAbsent(key, s)
    }
    val keys = canonScopes.keys.toList()
    val effective = canonScopes.entries.filter { (k, _) ->
        keys.none { other -> other != k &&
            k.startsWith(other + "/") }
    }.map { it.value }
    val excludeCanon = excludeDirs.mapNotNull {
        runCatching { it.canonicalPath }.getOrNull() }.toSet()
    val byPath = LinkedHashMap<String, File>()
    val reasons = LinkedHashSet<String>()
    var readableAny = false
    var hidden = 0
    var symlink = 0
    for (scope in effective) {
        val r = discoverFilesComplete(ctx, scope, exts, kw, excludeDirs)
        if (r.readable) readableAny = true
        else reasons += (scope.name.ifEmpty { "手机存储" }) +
            " 目录读不了或不存在"
        r.incomplete.split("；").filter { it.isNotBlank() }
            .forEach { reasons += it }
        hidden += r.hiddenSkipped
        symlink += r.symlinkSkipped
        r.files.forEach { f ->
            val parent = f.parentFile?.let {
                runCatching { it.canonicalPath }.getOrNull() }
            val excluded = parent != null && excludeCanon.any {
                parent == it || parent.startsWith(it + "/") }
            if (!excluded)
                byPath.putIfAbsent(canonicalKey(f), f)
        }
        if (Stop.shouldAbort()) {
            reasons += "已停止"
            break
        }
    }
    return ScanResult(byPath.values.toList(), reasons.isNotEmpty(),
        readableAny || byPath.isNotEmpty(),
        reasons.joinToString("；"), hidden, symlink)
}

/** 按名字在存储里找文件（精确名优先，其次包含），找不到返回空。 */
private fun findByName(
    ctx: Context?, name: String, scope: File): ScanResult {
    val r = discoverFiles(ctx, scope, emptySet(), name, maxHits = 200)
    val exact = r.files.filter { it.name.equals(name, ignoreCase = true) }
    // truncated/readable/漏扫原因一起带回：没扫完时
    // 「没找到」不能报成「没有」
    return ScanResult(if (exact.isNotEmpty()) exact else r.files,
        r.truncated, r.readable, r.incomplete,
        r.hiddenSkipped, r.symlinkSkipped)
}

/**
 * 删除专用按名完整扫描：文件名/关键词也走分批续扫到真扫完
 * （多目录合并），不再用 200 条/15 秒截断的快速发现——
 * 截断时同名文件可能漏掉一个就误删/漏删还报删完。
 * 返回全部包含命中，精确名过滤由调用方做（还要查
 * 动词粘连的候选名，不能在这里先把包含命中丢掉）。
 */
private fun findByNameCompleteMulti(
    ctx: Context?, name: String, scopes: List<File>,
    excludeDirs: List<File> = emptyList()
): ScanResult = discoverFilesCompleteMulti(
    ctx, scopes, emptySet(), name, excludeDirs)

/** 是不是符号链接（链接本身和目标要分开对待，删链接不删目标）。 */
internal fun isSymlink(f: File): Boolean = try {
    java.nio.file.Files.isSymbolicLink(f.toPath())
} catch (_: Exception) {
    // 兜底：与「父目录 canonical + 原名」比。直接拿 canonical
    // 和 absolute 比会把 /sdcard 这类父目录别名误判成链接
    runCatching {
        val parent = f.absoluteFile.parentFile ?: return@runCatching false
        f.canonicalPath != File(parent.canonicalFile, f.name).path
    }.getOrDefault(false)
}

/** 条目还在不在：悬空符号链接 exists()=false 但链接本身还在，
 *  不能当「本来就不存在」，删它才是真删。 */
internal fun entryPresent(f: File): Boolean =
    f.exists() || isSymlink(f)

/**
 * canonical 去重键：同一真实文件经 /sdcard、/storage/emulated/0、
 * 符号链接目录别名等不同写法出现时只算一个。符号链接条目
 * 用「父目录 canonical + 链接名」单独成键——它和目标是两个
 * 条目，删目标不等于删链接，不能去重掉任何一个；
 * 同一链接经别名父目录出现则仍去重。
 */
internal fun canonicalKey(f: File): String {
    if (isSymlink(f)) {
        val parent = f.absoluteFile.parentFile
        val parentCanon = parent?.let {
            runCatching { it.canonicalPath }.getOrNull() }
        if (parentCanon != null)
            return "link:" + parentCanon + "/" + f.name
    }
    return runCatching { f.canonicalPath }
        .getOrDefault(f.absoluteFile.normalize().path)
}

/** 按 canonical 去重，保留第一次出现的写法。 */
internal fun dedupeCanonical(files: List<File>): List<File> {
    val byKey = LinkedHashMap<String, File>()
    files.forEach { byKey.putIfAbsent(canonicalKey(it), it) }
    return byKey.values.toList()
}

/**
 * 递归删目录：逐项查停止、逐项验 canonical 还在目标目录内；
 * 子项是符号链接只删链接本身，绝不钻进去删目标。
 * 返回 (全删完没, 删掉字节数)。
 */
private fun deleteTreeChecked(ctx: Context, dir: File):
    Pair<Boolean, Long> {
    val dirCanon = runCatching { dir.canonicalFile }.getOrNull()
        ?: return false to 0L
    var freed = 0L
    var allOk = true
    fun walk(f: File): Boolean {
        if (Stop.shouldAbort()) return false
        // 扫到后已被别人删掉的条目：不算我们删的（不计字节），
        // 但也不因此报整棵没删干净
        if (!entryPresent(f)) return true
        if (isSymlink(f)) {
            // 只删链接本身，不碰目标；悬空链接 exists() 本来
            // 就是 false，必须验链接本身消失才算删掉
            return runCatching { f.delete() }.getOrDefault(false) &&
                !entryPresent(f)
        }
        val canon = runCatching { f.canonicalFile }.getOrNull()
            ?: return false
        if (canon.path != dirCanon.path &&
            !canon.path.startsWith(dirCanon.path + "/")) return false
        if (f.isDirectory) {
            val kids = f.listFiles() ?: return false
            var ok = true
            for (kid in kids) {
                if (Stop.shouldAbort()) { ok = false; break }
                if (!walk(kid)) ok = false
            }
            if (!ok) return false
            if (!entryPresent(f)) return true
            return runCatching { f.delete() }.getOrDefault(false) &&
                !entryPresent(f)
        }
        val size = f.length()
        val wasPresent = entryPresent(f)
        val ok = deleteOneFile(ctx, f)
        if (ok) freed += size
        // 本来就不存在的不计真删字节，也不拖垮整棵结果
        return ok || !wasPresent
    }
    allOk = walk(dir)
    return (allOk && !entryPresent(dir)) to freed
}

/**
 * 真删一个文件并核实；顺手清媒体库残留记录（清不掉不影响结果）。
 * 本来就不存在的返回 false——不是我们删的，不许计真删；
 * 悬空符号链接算存在，删后验链接本身消失。
 */
internal fun deleteOneFile(ctx: Context, f: File): Boolean {
    if (!entryPresent(f)) return false
    val path = f.absolutePath
    val ok = runCatching { f.delete() }.getOrDefault(false) &&
        !entryPresent(f)
    if (ok) runCatching {
        ctx.contentResolver.delete(
            MediaStore.Files.getContentUri("external"),
            MediaStore.MediaColumns.DATA + "=?", arrayOf(path))
    }.onFailure { AppLog.swallowed("BuiltinFileOps", it) }
    return ok
}


internal data class DeleteOutcome(
    val done: Int, val freed: Long,
    val failed: List<File>, val stopped: Boolean,
    /** 本来就不存在的个数：不是我们删的，不计 done/字节。 */
    val alreadyGone: Int = 0,
    /** 删没删没核实成功的个数（回查失败/中途停止未处理）：
     *  不计 done，也不能说它们还在。 */
    val unverified: Int = 0)

/** shell 回查哨兵：回查循环真跑完才打印，缺了就是没核实。 */
internal const val SHELL_RECHECK_SENTINEL = "__AP_RECHECK_DONE__"

/**
 * shell 回查判定（纯逻辑可单测）：回查命令逐个报还剩的
 * 序号（不用路径，文件名带换行/空格也不串），最后打印哨兵。
 * 只有 ok 且哨兵是最后一行才可信；回查失败、输出被截断、
 * 哨兵缺失时整批未核实——绝不把「没回查到」当「删没了」。
 * 返回 (核实已删的下标, 还剩的下标)；未核实时前者为空、
 * 后者为全部下标。
 */
internal fun shellRecheckVerdict(
    chunkSize: Int, recheckOk: Boolean, recheckOut: String
): Pair<Set<Int>, Set<Int>> {
    val all = (0 until chunkSize).toSet()
    if (!recheckOk || chunkSize <= 0) return emptySet<Int>() to all
    val lines = recheckOut.lines().map { it.trim() }
        .filter { it.isNotEmpty() }
    if (lines.lastOrNull() != SHELL_RECHECK_SENTINEL)
        return emptySet<Int>() to all
    val survivors = lines.dropLast(1)
        .mapNotNull { it.toIntOrNull() }
        .filter { it in 1..chunkSize }
        .map { it - 1 }.toSet()
    return (all - survivors) to survivors
}

/** shell 回查命令：报还剩的序号（-e 或 -L，悬空链接也算还剩）。 */
internal fun shellRecheckCommand(quotedPaths: String): String =
    "i=0; for p in " + quotedPaths +
        "; do i=\$((i+1)); if [ -e \"\$p\" ] || [ -L \"\$p\" ]; " +
        "then printf '%s\\n' \"\$i\"; fi; done; printf '%s\\n' " +
        shellQuote(SHELL_RECHECK_SENTINEL)

/**
 * 批量真删并逐个核实：先 File.delete，删不掉的（没全部文件
 * 访问、文件是别的的应用下载的）再走已授权根/Shizuku 批量 rm，
 * 删完用 shell 回查还剩哪些——只认核实没了的，不假报已删。
 * 回查失败/中途停止时未处理的 chunk 一律不算 done；
 * 本来就不存在的不计真删；同一文件别名路径 canonical 去重。
 * 发现得到却删不掉，正是「文件管理器里有、AP 删不了」的后半截。
 */
internal fun deleteFilesVerified(
    ctx: Context, hits: List<File>): DeleteOutcome {
    val unique = dedupeCanonical(hits)
    val sizes = unique.associateWith {
        if (isSymlink(it)) 0L else it.length() }
    var done = 0; var freed = 0L; var stopped = false
    var alreadyGone = 0; var unverified = 0
    val remaining = mutableListOf<File>()
    for (f in unique) {
        if (Stop.shouldAbort()) { stopped = true; remaining += f; continue }
        if (!entryPresent(f)) { alreadyGone++; continue }
        if (deleteOneFile(ctx, f)) { done++; freed += sizes[f] ?: 0L }
        else if (!entryPresent(f)) alreadyGone++
        else remaining += f
    }
    if (remaining.isEmpty() || stopped)
        return DeleteOutcome(done, freed, remaining, stopped,
            alreadyGone, unverified)
    if (ChannelPolicy.bestShellChannel() == null)
        ChannelPolicy.tryRestoreRoot(ctx)
    if (ChannelPolicy.bestShellChannel() == null)
        return DeleteOutcome(done, freed, remaining, stopped,
            alreadyGone, unverified)
    // 默认全部未删，只有回查核实没了的才从 failed 里摘掉计 done；
    // 中途停止/回查失败的 chunk 和后面没处理的 chunk 都留在这里
    val failed = remaining.toMutableList()
    val chunks = remaining.chunked(50)
    for ((chunkIndex, chunk) in chunks.withIndex()) {
        val unprocessedAfter = chunks.drop(chunkIndex + 1)
            .sumOf { it.size }
        if (Stop.shouldAbort()) {
            stopped = true
            unverified += chunk.size + unprocessedAfter
            break
        }
        // rm 前再查存在：已经没了的不计真删，也不进 rm 批次
        val present = chunk.filter { entryPresent(it) }
        val goneNow = chunk.filter { !entryPresent(it) }
        if (goneNow.isNotEmpty()) {
            alreadyGone += goneNow.size
            failed.removeAll(goneNow.toSet())
        }
        if (present.isEmpty()) continue
        if (Stop.shouldAbort()) {
            stopped = true
            unverified += present.size + unprocessedAfter
            break
        }
        val quoted = present.joinToString(" ") {
            shellQuote(it.absolutePath) }
        ChannelPolicy.runShell("rm -f -- " + quoted)
        if (Stop.shouldAbort()) {
            // rm 可能已删掉一部分，但没回查就不算 done
            stopped = true
            unverified += present.size + unprocessedAfter
            break
        }
        val (ok, out) = ChannelPolicy.runShell(
            shellRecheckCommand(quoted))
        val (verifiedDone, _) =
            shellRecheckVerdict(present.size, ok, out)
        if (!ok || out.lines().map { it.trim() }
                .filter { it.isNotEmpty() }.lastOrNull() !=
            SHELL_RECHECK_SENTINEL) {
            // 回查本身失败：整批未核实，后面的 chunk 也不再
            // 盲删（删了也核实不了），全部不算 done
            unverified += present.size + unprocessedAfter
            break
        }
        for (i in verifiedDone) {
            val f = present[i]
            done++; freed += sizes[f] ?: 0L
            failed.remove(f)
            runCatching {
                ctx.contentResolver.delete(
                    MediaStore.Files.getContentUri("external"),
                    MediaStore.MediaColumns.DATA + "=?",
                    arrayOf(f.absolutePath))
            }.onFailure { AppLog.swallowed("BuiltinFileOps", it) }
        }
        // 还剩的留在 failed 里：核实还在，不是未核实
    }
    return DeleteOutcome(done, freed, failed, stopped,
        alreadyGone, unverified)
}

/** 删除结果尾注：本来不存在/未核实单独说，不混进已删数。 */
internal fun deleteOutcomeNote(outcome: DeleteOutcome): String {
    val parts = mutableListOf<String>()
    if (outcome.alreadyGone > 0)
        parts += outcome.alreadyGone.toString() +
            " 个本来就不存在，没算删掉"
    if (outcome.unverified > 0)
        parts += outcome.unverified.toString() +
            " 个删没删没核实成功，没算删掉"
    return if (parts.isEmpty()) ""
        else "；" + parts.joinToString("；")
}

private val protectedTopDirs = setOf(
    "Download", "DCIM", "Pictures", "Movies", "Music", "Documents",
    "Android", "Alarms", "Notifications", "Podcasts", "Ringtones")

/**
 * 旧安装包分组键：NowBar-v1.7-signed.apk / AP-v0.53.185-signed.apk
 * / NowBar-S20U-v1.2-complete.zip 这类按应用名前缀+扩展名分组；
 * 没版本号的只认重名副本序号（Foo.apk (2) 与 Foo.apk 同组）。
 * 序号在扩展名后（Foo.apk (2)）要先剥再判扩展名，原先先查
 * 扩展名直接返回 null，副本永远进不了组、旧包清理漏删它；
 * 无版本件单独成组（#plain 后缀），不与同前缀带版本件混组
 * ——无版本件可能是手动改名的最新版，不能按最旧误删，
 * 它只和自己的重名副本比。单件组在调用方不删，不猜。
 */
internal fun oldPackageGroupKey(name: String): String? {
    var raw = name.trim()
    val copySuffix = Regex("\\s*\\(\\d+\\)$").find(raw)
    if (copySuffix != null)
        raw = raw.dropLast(copySuffix.value.length).trim()
    val lower = raw.lowercase()
    val ext = when {
        lower.endsWith(".apk") -> "apk"
        lower.endsWith(".zip") -> "zip"
        else -> return null
    }
    var base = raw.dropLast(ext.length + 1)
    val copy = Regex("\\s*\\(\\d+\\)$").find(base)
    if (copy != null) base = base.dropLast(copy.value.length)
    val ver = cachedOptRegexBuiltinFileOps1
        .find(base)
    val prefix = if (ver != null) base.substring(0, ver.range.first)
        .trim('-', '_', ' ') else base.trim()
    if (prefix.isEmpty()) return null
    return prefix.lowercase() + "." + ext +
        if (ver == null) "#plain" else ""
}

/** 重名副本形状：序号在扩展名后（Foo.apk (2)）或前（Foo (2).apk）。 */
internal fun isOldPackageCopy(name: String): Boolean =
    Regex("\\s*\\(\\d+\\)(\\.(apk|zip))?$", RegexOption.IGNORE_CASE)
        .containsMatchIn(name.trim())

/** 文件名里的版本号（数值元组）；没版本返回空（副本按最旧）。 */
internal fun packageVersionOf(name: String): List<Int> {
    val m = cachedOptRegexBuiltinFileOps2
        .find(name) ?: return emptyList()
    return m.groupValues[1].split(".").mapNotNull { it.toIntOrNull() }
}

/**
 * 一组同应用安装包里要删的旧件下标：留版本号最高的一件
 * （同版本先留原件、副本按最旧，再比修改时间最新），
 * 其余全是旧的。副本下载时间往往比原件新，只比修改
 * 时间会留副本删原件。单件组不删。纯逻辑可单测，
 * 真删逐个核实在调用方。
 */
internal fun oldPackageDeleteIndexes(
    names: List<String>, modifiedMs: List<Long>): Set<Int> {
    val groups = names.indices
        .mapNotNull { i -> oldPackageGroupKey(names[i])?.let { it to i } }
        .groupBy({ it.first }, { it.second })
    val out = mutableSetOf<Int>()
    for ((_, idx) in groups) {
        if (idx.size < 2) continue
        val keep = idx.maxWithOrNull(compareBy<Int>(
            { packageVersionOf(names[it]).joinToString(".") {
                n -> n.toString().padStart(6, '0') } },
            { if (isOldPackageCopy(names[it])) 0 else 1 },
            { modifiedMs.getOrElse(it) { 0L } })) ?: continue
        out += idx.filter { it != keep }
    }
    return out
}

/**
 * 删除范围解析（纯逻辑可单测）：relDirs 是相对手机存储的
 * 目录（""=整个存储），可多目录（相册=DCIM+Pictures，
 * Documents和DCIM等并列都认）；excludeDownload 表示
 * 明确排除下载目录。没提目录默认整个存储；提到整个存储
 * 时文中目录只是举例，不缩小范围。
 */
internal data class DeleteScopeSpec(
    val relDirs: List<String>, val label: String,
    val excludeDownload: Boolean, val specific: Boolean)

internal fun deleteScopeSpec(t: String): DeleteScopeSpec {
    // 注意不能用裸「除下载」：「删除下载目录」里就含这个子串
    val excludeDownload = listOf(
        "排除下载", "不要下载", "不含下载", "除了下载",
        "除下载目录外", "除下载外",
        "下载目录除外", "下载除外", "下载目录外", "别删下载",
        "不删下载", "下载的不要", "下载目录不要", "不要动下载",
        "不动下载").any { it in t }
    val wholeStorage = listOf("手机存储", "全部文件夹", "所有文件夹",
        "整个手机", "全手机", "所有目录", "全部目录", "存储里全部",
        "存储全部", "整个存储", "全盘").any { it in t }
    if (wholeStorage) return DeleteScopeSpec(
        listOf(""),
        if (excludeDownload) "手机存储（排除下载目录）" else "手机存储",
        excludeDownload, specific = false)
    fun dirWord(name: String): Boolean =
        Regex("(?i)(?<![A-Za-z0-9_.-])" + name +
            "(?![A-Za-z0-9_.-])").containsMatchIn(t)
    val album = "相册" in t
    val dirs = mutableListOf<String>()
    if (!excludeDownload &&
        ("下载" in t || dirWord("Downloads?"))) dirs += "Download"
    if (dirWord("Documents") || "文档目录" in t ||
        "文档文件夹" in t || "文档里" in t) dirs += "Documents"
    if (dirWord("DCIM") || "相机目录" in t || album) dirs += "DCIM"
    if (dirWord("Pictures") || "图片目录" in t ||
        "图片里" in t || album)
        dirs += "Pictures"
    if (dirWord("Movies") || "视频目录" in t || "视频里" in t)
        dirs += "Movies"
    if (dirWord("Music") || "音乐目录" in t || "音乐里" in t)
        dirs += "Music"
    if (dirs.isEmpty()) return DeleteScopeSpec(
        listOf(""),
        if (excludeDownload) "手机存储（排除下载目录）" else "手机存储",
        excludeDownload, specific = false)
    val label = if (album && dirs == listOf("DCIM", "Pictures"))
        "相册（DCIM和Pictures）"
    else dirs.joinToString("和") { d ->
        when (d) {
            "Download" -> "下载目录"
            else -> d + "目录"
        }
    }
    return DeleteScopeSpec(dirs, label, excludeDownload,
        specific = true)
}

/** 文件名候选：primary 是剥掉动词/范围粘连后的名字，
 *  alternates 是剥之前的形态（真文件名可能就叫那个，
 *  删前要查，不能闷头删 primary）。 */
internal data class FileNameCandidates(
    val primary: String, val alternates: List<String>)

private val fileNameStripPrefixes = listOf(
    "Documents", "Pictures", "Downloads", "Download", "Movies",
    "Music", "DCIM",
    "下载目录", "手机存储", "文档目录", "图片目录", "视频目录",
    "音乐目录", "下载", "删除", "删掉", "删了", "清理", "清除",
    "移除", "干掉", "全部", "所有", "文件", "目录", "相册",
    "给我", "帮我", "请把", "把", "请", "的", "里", "中")

private fun validFileNameForm(name: String): Boolean {
    val base = name.substringBeforeLast('.', "")
    val ext = name.substringAfterLast('.', "")
    // 扩展名须带字母（v1.2、0.53 这类版本号不是文件名）
    return base.isNotEmpty() && ext.length in 1..10 &&
        ext.any { it.isLetter() } &&
        ext.all { it.isLetterOrDigit() }
}

private fun stripFileNamePrefixes(raw: String): FileNameCandidates? {
    // 「全部.apk」是类型说法不是文件名，不许当具体文件，
    // 更不许反过来扩大成按类型批量（调用方走类型分支）
    if (Regex("^(全部|所有)\\.[A-Za-z0-9]+$").matches(raw))
        return null
    val chain = mutableListOf(raw)
    var cur = raw
    while (true) {
        val prefix = fileNameStripPrefixes
            .firstOrNull { cur.startsWith(it, ignoreCase = true) } ?: break
        val rest = cur.drop(prefix.length)
        if (!validFileNameForm(rest)) break
        chain += rest
        cur = rest
    }
    if (!validFileNameForm(cur)) return null
    // 动词粘连剥完才露出「全部.apk」也要拦（删除全部.apk文件）
    if (Regex("^(全部|所有)\\.[A-Za-z0-9]+$").matches(cur))
        return null
    return FileNameCandidates(cur,
        chain.dropLast(1).filter { validFileNameForm(it) }
            .distinct())
}

/**
 * 从一句话抽具体文件名：「删除报告.pdf」动词粘连要剥成
 * 报告.pdf；「删除全部报告.pdf」是删全部同名报告.pdf，
 * 不是按 pdf 类型批量删，更不是找「全部报告.pdf」。
 * 带序号副本名（报告 (1).pdf / Foo.apk (2)）整名认。
 */
internal fun explicitFileNameCandidates(
    t: String): FileNameCandidates? {
    val quoted = cachedRegexBuiltinFileOps5.find(t)
        ?.groupValues?.get(1)?.trim()
        ?.takeIf { "." in it && "/" !in it }
    if (quoted != null && validFileNameForm(quoted))
        return FileNameCandidates(quoted, emptyList())
    val copyName = Regex(
        "[\\w\\-\\u4e00-\\u9fa5]+(?:\\.[a-zA-Z0-9]{1,10})?" +
            "\\s*\\(\\d+\\)(?:\\.[a-zA-Z0-9]{1,10})?")
        .findAll(t).map { it.value.trim() }
        .firstOrNull { "." in it }
    if (copyName != null) {
        // 副本名也可能粘连动词（删除报告 (1).pdf）
        var cur: String = copyName
        val chain = mutableListOf(cur)
        while (true) {
            val prefix = fileNameStripPrefixes
                .firstOrNull { cur.startsWith(it, ignoreCase = true) } ?: break
            val rest = cur.drop(prefix.length).trim()
            if (rest.isEmpty() || rest.startsWith("(")) break
            chain += rest
            cur = rest
        }
        return FileNameCandidates(cur,
            chain.dropLast(1).distinct())
    }
    return cachedRegexBuiltinFileOps6.findAll(t)
        .map { it.value }
        .firstNotNullOfOrNull { stripFileNamePrefixes(it) }
}

/**
 * 旧安装包分支门控：说了具体路径/具体文件名就不抢；
 * 非安装包（旧照片只留最新）不抢。必须有旧/只留最新标记
 * 且有安装包语境。
 */
internal fun isOldPackageRequest(t: String): Boolean {
    if (pathsInText(t).isNotEmpty()) return false
    if (explicitFileNameCandidates(t) != null) return false
    val lower = t.lowercase()
    val marker = listOf("只留最新", "保留最新", "留最新版",
        "旧安装包", "旧apk", "旧包", "旧的安装包", "旧的apk")
        .any { it in lower || it in t }
    if (!marker) return false
    return listOf("安装包", "旧包", "apk", "压缩包", "zip")
        .any { it in lower || it in t }
}

/** 只留最新但不是安装包：不能扩大成按类型全删，要明说未删。 */
internal fun isLatestOnlyNonPackage(t: String): Boolean {
    if (pathsInText(t).isNotEmpty()) return false
    if (explicitFileNameCandidates(t) != null) return false
    if (listOf("只留最新", "保留最新", "留最新版")
            .none { it in t }) return false
    val lower = t.lowercase()
    return listOf("安装包", "旧包", "apk", "压缩包", "zip")
        .none { it in lower || it in t }
}

/**
 * 带序号副本分支门控：具体路径不抢；具体非安装包文件
 * （删除重复报告.pdf）不抢；点名某个副本（Foo.apk (2)）
 * 只删那个，不扩大到全部副本。AP2.apk+副本是前缀模式，放行。
 */
internal fun isDuplicateCopyRequest(t: String): Boolean {
    if (listOf("副本", "带序号", "重复").none { it in t })
        return false
    if (pathsInText(t).isNotEmpty()) return false
    val cand = explicitFileNameCandidates(t) ?: return true
    if (isOldPackageCopy(cand.primary)) return false
    val ext = cand.primary.substringAfterLast('.', "").lowercase()
    return ext == "apk" || ext == "zip"
}

/** 按名字关键词：剥动词/范围/目录词，剩下的才是关键词。 */
internal fun deleteKeywordInText(t: String): String {
    var kw = t
    for (w in listOf("排除下载目录", "下载目录除外", "不要下载目录",
            "手机存储", "全部文件夹", "所有文件夹", "下载目录",
            "文档目录", "图片目录", "视频目录", "音乐目录",
            "相册", "下载", "文件夹", "目录", "文件", "全部",
            "所有", "清空", "给我", "帮我", "里面", "把", "请",
            "掉", "了", "的", "里", "中"))
        kw = kw.replace(w, "")
    for (w in deleteVerbs) kw = kw.replace(w, "")
    for (w in listOf("Documents", "DCIM", "Pictures", "Movies",
            "Music", "Downloads", "Download"))
        kw = kw.replace(Regex("(?i)" + w), "")
    kw = kw.trim().trim('：', ':', '，', ',', ' ', '「', '」',
        '。', '.', '、')
    if (kw.length > 2 && kw.startsWith("删")) kw = kw.drop(1)
    return kw.trim()
}

/** 删文件主逻辑：路径 / 指定文件名 / 按类型批量 / 按名字关键词。
 *  范围认多目录（Documents/DCIM/Pictures/Movies/Music/相册）
 *  与排除下载；文件名/关键词/类型/旧包/副本都走完整分批扫描；
 *  具体路径/具体文件名优先，旧包/副本分支不抢。 */
internal fun runDeleteFiles(ctx: Context, t: String): ToolResult {
    val root = storageRoot()
        ?: return ToolResult(false, "读不了手机存储，未删除")
    // 没开全部文件访问时 root.canRead() 也可能为真却看不见别人
    // 下载的 apk——不靠它判生死，三路合并找，找不全明说原因
    val spec = deleteScopeSpec(t)
    val scopes = spec.relDirs.map {
        if (it.isEmpty()) root else File(root, it) }
    val scopeLabel = spec.label
    val excludeDirs = if (spec.excludeDownload)
        listOf(File(root, "Download")) else emptyList()
    val explicitAll = listOf("全部", "所有", "都删", "全删", "清空")
        .any { it in t }
    fun unreadable() = ToolResult(false,
        "读不了" + scopeLabel + "：去设置→权限开「文件访问」" +
            "再试，未删除")
    fun scanNote(r: ScanResult): String =
        if (r.incomplete.isNotEmpty())
            "；扫不全的原因：" + r.incomplete +
                "，本轮到此为止，不要重复调用" else ""

    // 0a) 旧安装包只留最新版：按应用分组留最高版本一件，
    // 旧的逐个真删核实；具体路径/具体文件名/非安装包不抢。
    if (isOldPackageRequest(t)) {
        val exts = if ("安装包" in t) setOf("apk", "zip")
            else extsForText(t).intersect(setOf("apk", "zip"))
                .ifEmpty { setOf("apk") }
        val r = discoverFilesCompleteMulti(
            ctx, scopes, exts, "", excludeDirs)
        if (!r.readable) return unreadable()
        val files = r.files.filter {
            entryPresent(it) && (!it.isDirectory || isSymlink(it)) }
        val delIdx = oldPackageDeleteIndexes(
            files.map { it.name }, files.map { it.lastModified() })
        val hits = delIdx.map { files[it] }
        if (hits.isEmpty()) return ToolResult(!r.truncated,
            scopeLabel + "里没有可删的旧安装包" +
                "（每个应用只剩最新版或单件），没删任何文件。" +
                "本轮已自动分批扫完，不要重复调用" + scanNote(r))
        val outcome = deleteFilesVerified(ctx, hits)
        val failed = outcome.failed.map { it.name }
        return ToolResult(
            failed.isEmpty() && !outcome.stopped && !r.truncated &&
                outcome.unverified == 0,
            (when {
                outcome.stopped -> "已停止，只删了 " + outcome.done +
                    "/" + hits.size + " 个旧安装包，其余未删或未核实"
                failed.isNotEmpty() -> "只删了 " + outcome.done +
                    "/" + hits.size + " 个旧安装包，腾出 " +
                    fmtFileSize(outcome.freed)
                r.truncated -> "已分批扫完并删了 " + outcome.done +
                    " 个旧安装包，腾出 " + fmtFileSize(outcome.freed)
                else -> "已删除" + scopeLabel + "里 " + outcome.done +
                    " 个旧安装包（每个应用的最新版都留着），腾出 " +
                    fmtFileSize(outcome.freed)
            }) +
                if (failed.isNotEmpty()) "；" + failed.size +
                    " 个失败（可能没权限）：" +
                    failed.take(5).joinToString("、") else "" +
                deleteOutcomeNote(outcome) + scanNote(r))
    }
    if (isLatestOnlyNonPackage(t)) return ToolResult(false,
        "「只留最新版」目前只认安装包，还差要删哪类文件，" +
            "未删除。删具体文件说文件名，删一类说类型和范围")

    // 0) 带序号的重复下载副本：「AP2.apk (12)」「报告 (1).pdf」。
    // 单独认、单独删，逐个核实；具体路径/具体文件不抢。
    if (isDuplicateCopyRequest(t)) {
        val dupName = cachedRegexBuiltinFileOps3
        // 说了 AP2.apk 这类前缀就只删这个前缀的副本，不扩大范围
        val prefix = explicitFileNameCandidates(t)?.primary
        // AP2.apk 的副本有 AP2.apk (2) 和 AP2 (2).apk 两形，
        // 按主名搜再过滤，只按全名搜会漏第二形
        val prefixBase = prefix?.let {
            it.substringBeforeLast('.', it) }
        val r = if (prefixBase != null)
            discoverFilesCompleteMulti(
                ctx, scopes, emptySet(), prefixBase, excludeDirs)
        else discoverFilesCompleteMulti(
            ctx, scopes, extsForText(t), "", excludeDirs)
        if (!r.readable) return unreadable()
        val hits = r.files.filter { f ->
            dupName.matches(f.name) &&
                (prefix == null || prefixBase == null ||
                    f.name.startsWith(prefix, ignoreCase = true) ||
                    f.name.startsWith(prefixBase + " (",
                        ignoreCase = true))
        }
        if (hits.isEmpty()) return ToolResult(!r.truncated,
            scopeLabel + "能扫到的范围里没有" +
                (if (prefix != null) "「" + prefix + "」开头的" else "") +
                "带序号副本，未删除。本轮已自动分批扫完，" +
                "不要重复调用" + scanNote(r))
        val outcome = deleteFilesVerified(ctx, hits)
        val failed = outcome.failed.map { it.name }
        return ToolResult(
            failed.isEmpty() && !outcome.stopped && !r.truncated &&
                outcome.unverified == 0,
            (when {
                outcome.stopped -> "已停止，只删了 " + outcome.done +
                    "/" + hits.size + " 个带序号副本，腾出 " +
                    fmtFileSize(outcome.freed) + "，其余未删或未核实"
                failed.isNotEmpty() -> "只删了 " + outcome.done +
                    "/" + hits.size + " 个带序号副本，腾出 " +
                    fmtFileSize(outcome.freed)
                r.truncated -> "已分批扫完并删了 " + outcome.done +
                    " 个带序号副本，腾出 " + fmtFileSize(outcome.freed)
                else -> "已删除" + scopeLabel + "里 " + outcome.done +
                    " 个带序号副本，腾出 " + fmtFileSize(outcome.freed)
            }) +
                if (failed.isNotEmpty()) "；" + failed.size +
                    " 个失败（可能没权限）：" +
                    failed.take(5).joinToString("、") else "" +
                deleteOutcomeNote(outcome) + scanNote(r))
    }

    // 1) 说了具体路径：逐个删，同一文件不同写法 canonical
    // 去重只删一次。符号链接只删链接本身；不存在不计真删。
    val paths = pathsInText(t)
    if (paths.isNotEmpty()) {
        val seen = LinkedHashSet<String>()
        val uniquePaths = paths.filter { p ->
            val raw = rawStorageFile(p)
            val key = if (raw != null) canonicalKey(raw) else p
            seen.add(key)
        }
        var done = 0; var freed = 0L
        val failed = mutableListOf<String>()
        for (p in uniquePaths) {
            if (Stop.shouldAbort()) {
                failed += p + "（已停止，未删）"; continue
            }
            val raw = rawStorageFile(p)
            if (raw == null) {
                failed += p + "（不在手机存储内，不碰）"; continue
            }
            if (isSymlink(raw)) {
                // 删链接本身，目标不动；悬空链接验链接消失
                if (runCatching { raw.delete() }
                        .getOrDefault(false) && !entryPresent(raw))
                    done++
                else failed += p + "（链接删除失败，可能没权限）"
                continue
            }
            val f = resolveStoragePath(p)
            if (f == null) {
                failed += p + "（不在手机存储内，不碰）"; continue
            }
            if (!entryPresent(f)) {
                failed += p + "（不存在，没算删掉）"; continue
            }
            if (f.isDirectory) {
                if (f.listFiles() == null) {
                    failed += p + "（读不了里面有什么，没敢删）"
                    continue
                }
                val (ok, size) = deleteTreeChecked(ctx, f)
                if (ok && !entryPresent(f)) { done++; freed += size }
                else failed += p + if (Stop.shouldAbort())
                    "（已停止，没删干净）" else "（没删干净，可能没权限）"
            } else {
                val size = f.length()
                if (deleteOneFile(ctx, f)) { done++; freed += size }
                else if (!entryPresent(f))
                    failed += p + "（不存在，没算删掉）"
                else failed += p + "（删除失败，可能没权限）"
            }
        }
        return ToolResult(failed.isEmpty(),
            (if (failed.isNotEmpty()) "只删了 " + done + "/" +
                uniquePaths.size + " 项，腾出 " + fmtFileSize(freed)
            else "已删除 " + done + " 项，腾出 " + fmtFileSize(freed)) +
                if (failed.isNotEmpty()) "；没删的：" +
                    failed.joinToString("；") else "")
    }

    // 2) 指定完整文件名：只删名字完全一致的，不拿包含匹配
    // 凑数；「全部+文件名」只删全部同名，不扩大成按类型批量。
    // 动词粘连候选（删除报告.pdf 的真名可能就是它）先查清，
    // 两种形态都有同名文件时不猜。完整分批扫描找全同名。
    val cand = explicitFileNameCandidates(t)
    if (cand != null) {
        val found = findByNameCompleteMulti(
            ctx, cand.primary, scopes, excludeDirs)
        val exactPrimary = dedupeCanonical(found.files.filter {
            it.name.equals(cand.primary, ignoreCase = true) })
        val exactAlts = dedupeCanonical(cand.alternates.flatMap { alt ->
            found.files.filter {
                it.name.equals(alt, ignoreCase = true) }
        })
        if (exactPrimary.isNotEmpty() && exactAlts.isNotEmpty())
            return ToolResult(false,
                "「" + cand.primary + "」和「" +
                    exactAlts.first().name + "」都有同名文件：" +
                    (exactPrimary + exactAlts).take(5)
                        .joinToString("、") { relPath(it) } +
                    "，分不清删哪个，未删除；说完整路径再删")
        val altNames = exactAlts.map { it.name.lowercase() }
            .distinct()
        if (exactPrimary.isEmpty() && altNames.size > 1)
            return ToolResult(false,
                "有几种粘连形态的同名文件：" +
                    exactAlts.take(5).joinToString("、") {
                        relPath(it) } +
                    "，分不清删哪个，未删除；说完整路径再删")
        val fileName = if (exactPrimary.isEmpty() &&
            exactAlts.isNotEmpty()) exactAlts.first().name
            else cand.primary
        val exact = if (exactPrimary.isNotEmpty()) exactPrimary
            else exactAlts
        if (exact.isEmpty()) return ToolResult(false,
            if (!found.readable || found.truncated)
                "没扫完" + scopeLabel +
                    (if (found.incomplete.isNotEmpty())
                        "（" + found.incomplete + "）" else "") +
                    "，不能确定有没有「" + fileName + "」，未删除"
            else if (found.files.isNotEmpty())
                scopeLabel + "里没有名字完全叫「" + fileName +
                    "」的文件，只有名字带它的：" +
                    found.files.take(5).joinToString("、") { it.name } +
                    "，没敢删；说完整名字或路径再删，未删除"
            else scopeLabel + "里没找到「" + fileName + "」，未删除")
        if (exact.size > 1 && !explicitAll) return ToolResult(false,
            "有 " + exact.size + " 个同名文件「" + fileName + "」：" +
                exact.take(5).joinToString("、") { relPath(it) } +
                (if (exact.size > 5) " 等" else "") +
                "，分不清删哪个，未删除；说路径删一个，" +
                "或说「删除全部" + fileName + "」全删")
        val outcome = deleteFilesVerified(ctx, exact)
        val failed = outcome.failed.map { relPath(it) }
        return ToolResult(
            failed.isEmpty() && !found.truncated &&
                !outcome.stopped && outcome.unverified == 0,
            (when {
                outcome.stopped -> "已停止，只删了 " + outcome.done +
                    "/" + exact.size + " 个「" + fileName +
                    "」，其余未删或未核实"
                failed.isNotEmpty() -> "只删了 " + outcome.done +
                    "/" + exact.size + " 个「" + fileName +
                    "」，腾出 " + fmtFileSize(outcome.freed)
                found.truncated -> "删了已扫到的 " + outcome.done +
                    " 个「" + fileName + "」，腾出 " +
                    fmtFileSize(outcome.freed) +
                    "，但没扫完，可能还有同名的漏了"
                else -> "已删除 " + outcome.done + " 个「" +
                    fileName + "」，腾出 " + fmtFileSize(outcome.freed)
            }) +
                if (failed.isNotEmpty()) "；失败：" +
                    failed.joinToString("、") else "" +
                deleteOutcomeNote(outcome) + scanNote(found))
    }

    // 3) 按类型批量：「删除下载目录里全部apk安装包」走这里
    val exts = extsForText(t)
    if (exts.isNotEmpty()) {
        val r = discoverFilesCompleteMulti(
            ctx, scopes, exts, "", excludeDirs)
        if (!r.readable) return unreadable()
        if (r.files.isEmpty()) return ToolResult(!r.truncated,
            scopeLabel + "能扫到的范围里没有 " +
                exts.joinToString("/") + " 文件，没什么可删的。" +
                "本轮已自动分批扫完，不要重复调用" + scanNote(r))
        val outcome = deleteFilesVerified(ctx, r.files)
        val failed = outcome.failed.map { it.name }
        return ToolResult(
            failed.isEmpty() && !outcome.stopped && !r.truncated &&
                outcome.unverified == 0,
            (when {
                outcome.stopped -> "已停止，只删了 " + outcome.done +
                    "/" + r.files.size + " 个 " +
                    exts.joinToString("/") + " 文件，腾出 " +
                    fmtFileSize(outcome.freed) + "，其余未删或未核实"
                failed.isNotEmpty() -> "只删了 " + outcome.done +
                    "/" + r.files.size + " 个 " +
                    exts.joinToString("/") + " 文件，腾出 " +
                    fmtFileSize(outcome.freed)
                r.truncated -> "已分批扫完并删了 " + outcome.done +
                    " 个 " + exts.joinToString("/") + " 文件，腾出 " +
                    fmtFileSize(outcome.freed)
                else -> "已删除" + scopeLabel + "里 " + outcome.done +
                    " 个 " + exts.joinToString("/") + " 文件，腾出 " +
                    fmtFileSize(outcome.freed)
            }) +
                if (failed.isNotEmpty()) "；" + failed.size +
                    " 个失败（可能没权限）：" +
                    failed.take(5).joinToString("、") else "" +
                deleteOutcomeNote(outcome) + scanNote(r))
    }

    // 3b) 点名目录里全部文件：「删除相册全部」「清空下载目录」。
    // 只限点名目录；没点名目录的「删除全部文件」不扩大到全存储。
    if (explicitAll && spec.specific) {
        val r = discoverFilesCompleteMulti(
            ctx, scopes, emptySet(), "", excludeDirs)
        if (!r.readable) return unreadable()
        val hits = r.files.filter {
            entryPresent(it) && (!it.isDirectory || isSymlink(it)) }
        if (hits.isEmpty()) return ToolResult(!r.truncated,
            scopeLabel + "能扫到的范围里没有文件，没什么可删的。" +
                "本轮已自动分批扫完，不要重复调用" + scanNote(r))
        val outcome = deleteFilesVerified(ctx, hits)
        val failed = outcome.failed.map { it.name }
        return ToolResult(
            failed.isEmpty() && !outcome.stopped && !r.truncated &&
                outcome.unverified == 0,
            (when {
                outcome.stopped -> "已停止，只删了 " + outcome.done +
                    "/" + hits.size + " 个文件，腾出 " +
                    fmtFileSize(outcome.freed) + "，其余未删或未核实"
                failed.isNotEmpty() -> "只删了 " + outcome.done +
                    "/" + hits.size + " 个文件，腾出 " +
                    fmtFileSize(outcome.freed)
                r.truncated -> "已分批扫完并删了 " + outcome.done +
                    " 个文件，腾出 " + fmtFileSize(outcome.freed)
                else -> "已删除" + scopeLabel + "里 " + outcome.done +
                    " 个文件，腾出 " + fmtFileSize(outcome.freed)
            }) +
                if (failed.isNotEmpty()) "；" + failed.size +
                    " 个失败（可能没权限）：" +
                    failed.take(5).joinToString("、") else "" +
                deleteOutcomeNote(outcome) + scanNote(r))
    }

    // 4) 按名字关键词：「删除文件 报告」，完整分批扫描
    val kw = deleteKeywordInText(t)
    if (looksLikeSentenceKeyword(kw)) return ToolResult(false,
        "这句不像具体文件名，没按整句搜，也没删任何文件。" +
            "清垃圾说「清除手机垃圾」，删具体文件说文件名")
    if (kw.length >= 2) {
        val found = findByNameCompleteMulti(
            ctx, kw, scopes, excludeDirs)
        val hits = dedupeCanonical(found.files)
        if (hits.isEmpty()) return ToolResult(false,
            if (!found.readable || found.truncated)
                "没扫完" + scopeLabel +
                    (if (found.incomplete.isNotEmpty())
                        "（" + found.incomplete + "）" else "") +
                    "，不能确定有没有带「" + kw + "」的文件，未删除"
            else scopeLabel + "里没找到带「" + kw + "」的文件，未删除")
        // 多命中不猜：没说全部就列出来，未删除
        if (hits.size > 1 && !explicitAll)
            return ToolResult(false,
                "带「" + kw + "」的文件" +
                    (if (found.truncated) "至少" else "有") + " " +
                    hits.size + " 个：" +
                    hits.take(5).joinToString("、") { relPath(it) } +
                    (if (hits.size > 5) " 等" else "") +
                    "，分不清删哪个，未删除；说完整名字/路径删一个，" +
                    "或说「全部删除带" + kw + "的文件」全删" +
                    scanNote(found))
        val outcome = deleteFilesVerified(ctx, hits)
        val failed = outcome.failed.map { it.name }
        return ToolResult(
            failed.isEmpty() && !found.truncated &&
                !outcome.stopped && outcome.unverified == 0,
            (when {
                outcome.stopped -> "已停止，只删了 " + outcome.done +
                    "/" + hits.size + " 个带「" + kw +
                    "」的文件，其余未删或未核实"
                failed.isNotEmpty() -> "只删了 " + outcome.done +
                    "/" + hits.size + " 个带「" + kw +
                    "」的文件，腾出 " + fmtFileSize(outcome.freed)
                found.truncated -> "删了已扫到的 " + outcome.done +
                    " 个带「" + kw + "」的文件，腾出 " +
                    fmtFileSize(outcome.freed) +
                    "，但没扫完，可能还有漏的"
                else -> "已删除 " + outcome.done + " 个带「" + kw +
                    "」的文件，腾出 " + fmtFileSize(outcome.freed)
            }) +
                if (failed.isNotEmpty()) "；失败：" +
                    failed.take(5).joinToString("、") else "" +
                deleteOutcomeNote(outcome) + scanNote(found))
    }

    return ToolResult(false,
        "还差要删什么，未删除。告诉我删哪个文件、或哪一类文件就行")
}

/** 目标目录词 → 目录；没提返回 null。 */
internal fun dirWordInText(t: String): File? {
    val root = storageRoot() ?: return null
    fun dirWord(name: String): Boolean =
        Regex("(?i)(?<![A-Za-z0-9_.-])" + name +
            "(?![A-Za-z0-9_.-])").containsMatchIn(t)
    val dir = when {
        "下载" in t || dirWord("Downloads?") -> downloadDir()
        "文档" in t || dirWord("Documents") ->
            File(root, "Documents")
        dirWord("DCIM") || "相机目录" in t -> File(root, "DCIM")
        "相册" in t || "图片目录" in t || dirWord("Pictures") ->
            File(root, "Pictures")
        "视频目录" in t || dirWord("Movies") -> File(root, "Movies")
        "音乐目录" in t || dirWord("Music") -> File(root, "Music")
        else -> null
    } ?: return null
    // 常用目录被换成指向存储外的符号链接时不跟
    val rootCanon = runCatching { root.canonicalFile }.getOrNull()
        ?: return null
    return if (insideStorageCanon(dir, rootCanon)) dir else null
}

/** 从一句话定位一个已有文件：先路径，后文件名搜索。 */
internal fun locateFileScan(t: String, ctx: Context? = null): ScanResult {
    for (p in pathsInText(t)) {
        val f = resolveStoragePath(p)
        if (f != null && f.exists())
            return ScanResult(listOf(f), false, true)
    }
    // 动词粘连（打开报告.pdf）先剥，剥不出再退回裸正则
    val name = explicitFileNameCandidates(t)?.primary
        ?: cachedRegexBuiltinFileOps7.find(t)?.value
        ?: return ScanResult(emptyList(), false, true)
    val root = storageRoot()
        ?: return ScanResult(emptyList(), false, false)
    val found = findByName(ctx, name, root)
    // 多同名全带回，调用方明说分不清，不猜第一个；
    // 漏扫原因一起带回，没扫完不能说没找到
    return ScanResult(found.files, found.truncated, found.readable,
        found.incomplete, found.hiddenSkipped, found.symlinkSkipped)
}

/** 多同名定位：列路径明说分不清，调用方不猜第一个。 */
internal fun ambiguousLocateText(scan: ScanResult): String? =
    if (scan.files.size <= 1) null
    else "有 " + scan.files.size + " 个同名/相近文件：" +
        scan.files.take(5).joinToString("、") { relPath(it) } +
        (if (scan.files.size > 5) " 等" else "") +
        "，分不清是哪个，没办成；说完整路径再试"

/** 没定位到时的话：没扫完就不能说「没找到」，只能说不能确定。 */
internal fun locateMissText(scan: ScanResult, what: String): String =
    if (!scan.readable || scan.truncated)
        "没扫完手机存储（读不了或文件太多），不能确定" + what +
            "在不在，没办成；说清完整路径再试"
    else "没找到" + what + "，说清名字或路径"

internal fun uniqueDest(dir: File, name: String): File {
    var dest = File(dir, name)
    if (!dest.exists()) return dest
    val base = name.substringBeforeLast('.', name)
    val ext = name.substringAfterLast('.', "")
    var i = 1
    while (dest.exists()) {
        dest = File(dir, base + "(" + i + ")" +
            if (ext.isNotEmpty()) "." + ext else "")
        i++
    }
    return dest
}


/* ===== 真成功核实小工具：复制/落盘/剪贴板都回读核对，
 * 核对不过就报失败并清理残缺，不拿「已发送/已写入」冒充完成 ===== */

private fun sha256HexOrNull(f: File): String? = runCatching {
    val md = java.security.MessageDigest.getInstance("SHA-256")
    f.inputStream().use { input ->
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    md.digest().joinToString("") { String.format(Locale.CHINA, "%02x", it) }
}.getOrNull()

/**
 * 复制并核长度+哈希。目标本来就存在时直接失败、绝不删它
 * （以前 copyTo 抛异常后 catch 删目标，既有文件会被误删）；
 * 只有这次新建的残缺目标才清理，源文件不动。
 */
internal fun copyVerified(src: File, dest: File): Boolean {
    if (!src.isFile) return false
    if (dest.exists()) return false
    if (runCatching { src.canonicalPath == dest.canonicalPath }
            .getOrDefault(false)) return false
    // 先复制到同目录临时文件核对，再改名到目标：
    // 失败只删临时文件，既有目标和源文件都不动
    val parent = dest.parentFile ?: return false
    val temp = File(parent, "." + dest.name + ".copy-" +
        System.nanoTime())
    return try {
        val srcLen = src.length()
        src.copyTo(temp, overwrite = false)
        val srcHash = sha256HexOrNull(src)
        val ok = temp.isFile && temp.length() == srcLen &&
            srcHash != null && srcHash == sha256HexOrNull(temp)
        if (!ok) {
            runCatching { temp.delete() }.onFailure { AppLog.swallowed("BuiltinFileOps", it) }
            false
        } else if (dest.exists()) {
            runCatching { temp.delete() }.onFailure { AppLog.swallowed("BuiltinFileOps", it) }
            false
        } else {
            val moved = AtomicFileStore
                .renameNoOverwrite(temp, dest)
            if (!moved) runCatching { temp.delete() }.onFailure { AppLog.swallowed("BuiltinFileOps", it) }
            moved && dest.isFile && dest.length() == srcLen
        }
    } catch (_: Exception) {
        runCatching { temp.delete() }.onFailure { AppLog.swallowed("BuiltinFileOps", it) }
        false
    }
}

/** 临时文件换到目标：目标已有先挪作备份，换失败把备份挪回，
 *  不先截断旧文件再写新内容（写一半失败旧文件还在）。
 *  实现收在 core/AtomicFileStore。 */
internal fun replaceWithTemp(temp: File, dest: File): Boolean =
    AtomicFileStore.replaceTemp(temp, dest)

/** 原子写字节：先写同目录隐藏临时文件并核长度，再备份轮换顶替旧文件。 */
private fun atomicWriteBytes(f: File, bytes: ByteArray): Boolean =
    AtomicFileStore.writeBytes(f, bytes, AtomicFileStore.Options(
        verifyLength = true, hiddenTmp = true,
        replaceMode = AtomicFileStore.ReplaceMode.BACKUP_SWAP))

internal fun atomicWriteText(f: File, text: String): Boolean {
    val bytes = text.toByteArray(Charsets.UTF_8)
    if (!atomicWriteBytes(f, bytes)) return false
    return runCatching { f.readBytes().contentEquals(bytes) }
        .getOrDefault(false)
}

/** 追加并回读尾部核对；写一半失败把文件截回原长度，不留半行。 */
internal fun appendTextVerified(f: File, text: String): Boolean {
    val bytes = text.toByteArray(Charsets.UTF_8)
    val before = if (f.exists()) f.length() else 0L
    return try {
        java.io.FileOutputStream(f, true).use { it.write(bytes); it.flush() }
        if (f.length() != before + bytes.size) throw IllegalStateException()
        if (bytes.isNotEmpty()) {
            val tail = ByteArray(bytes.size)
            java.io.RandomAccessFile(f, "r").use { raf ->
                raf.seek(before); raf.readFully(tail)
            }
            if (!tail.contentEquals(bytes)) throw IllegalStateException()
        }
        true
    } catch (_: Exception) {
        runCatching {
            java.io.RandomAccessFile(f, "rw").use { it.setLength(before) }
        }.onFailure { AppLog.swallowed("BuiltinFileOps", it) }
        false
    }
}

/** 文件不存在返回空；存在但读不了返回 null（别当空清单再覆盖写没）。 */
internal fun readLinesOrNull(f: File): List<String>? =
    if (!f.exists()) emptyList()
    else runCatching { f.readLines() }.getOrNull()

/** 写剪贴板后回读比对；回读不到/不一致就不报成功。 */
internal fun clipboardWriteVerified(ctx: Context, text: String): Boolean =
    try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData
            .newPlainText("Aperio", text))
        val back = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(ctx)?.toString()
        back == text
    } catch (_: Exception) { false }

internal data class SavedMedia(val name: String, val size: Long)

/** 存到公共目录并核实：MediaStore 走 IS_PENDING，写完查 update
 *  结果再回读实际文件名/大小；核对不过删掉这条记录并抛错，
 *  调用方报失败，不拿预定文件名冒充真存上了。 */
internal fun saveBytesPublic(
    ctx: Context, collection: Uri, publicDir: String, subDir: String,
    name: String, mime: String, bytes: ByteArray
): SavedMedia {
    if (bytes.isEmpty()) throw IllegalStateException("empty")
    if (Build.VERSION.SDK_INT >= 29) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH,
                if (subDir.isEmpty()) publicDir else publicDir + "/" + subDir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(collection, values)
            ?: throw IllegalStateException("insert")
        try {
            ctx.contentResolver.openOutputStream(uri, "w")?.use {
                it.write(bytes); it.flush()
            } ?: throw IllegalStateException("write")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            if (ctx.contentResolver.update(uri, values, null, null) != 1)
                throw IllegalStateException("pending")
            var actualName = ""; var actualSize = -1L
            ctx.contentResolver.query(uri, arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    actualName = c.getString(0).orEmpty()
                    if (!c.isNull(1)) actualSize = c.getLong(1)
                }
            }
            if (actualName.isEmpty() || actualSize != bytes.size.toLong())
                throw IllegalStateException("verify")
            return SavedMedia(actualName, actualSize)
        } catch (e: Exception) {
            runCatching { ctx.contentResolver.delete(uri, null, null) }.onFailure { AppLog.swallowed("BuiltinFileOps", it) }
            throw e
        }
    }
    val base = Environment.getExternalStoragePublicDirectory(publicDir)
    val dir = if (subDir.isEmpty()) base else File(base, subDir)
    if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("mkdir")
    val dest = uniqueDest(dir, name)
    if (!atomicWriteBytes(dest, bytes)) throw IllegalStateException("write")
    return SavedMedia(dest.name, dest.length())
}
