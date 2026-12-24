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

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexBuiltinFileOps1 by lazy { Regex("\\.([a-zA-Z0-9]{2,5})\\b") }
private val cachedRegexBuiltinFileOps2 by lazy { Regex("(?:/storage/emulated/0|/sdcard)?/[\\w\\-./\\u4e00-\\u9fa5]+|" +
        "(?:Download|Documents|DCIM|Pictures|Movies|Music)/" +
        "[\\w\\-./\\u4e00-\\u9fa5]+") }
private val cachedRegexBuiltinFileOps3 by lazy { Regex("^.+ \\(\\d+\\)(\\.[A-Za-z0-9]{1,10})?$") }
private val cachedRegexBuiltinFileOps4 by lazy { Regex("([A-Za-z][A-Za-z0-9_\\-]*\\.apk)") }
private val cachedRegexBuiltinFileOps5 by lazy { Regex("「([^」]{1,120})」") }
private val cachedRegexBuiltinFileOps6 by lazy { Regex(
        "[\\w\\-\\u4e00-\\u9fa5]+(?:\\.[a-zA-Z0-9]{1,10})+\\b") }
private val cachedRegexBuiltinFileOps7 by lazy { Regex("[\\w\\-\\u4e00-\\u9fa5]+\\.[a-zA-Z0-9]{2,5}\\b") }

internal fun storageRoot(): File? =
    Environment.getExternalStorageDirectory()

internal fun downloadDir(): File? =
    Environment.getExternalStoragePublicDirectory(
        Environment.DIRECTORY_DOWNLOADS)

/** 文本里提到的类型 → 扩展名集合。 */
private fun extsForText(t: String): Set<String> {
    val lower = t.lowercase()
    val out = mutableSetOf<String>()
    if ("apk" in lower || "安装包" in t) out += "apk"
    if ("zip" in lower || "压缩包" in t) out += "zip"
    if ("pdf" in lower) out += "pdf"
    if ("照片" in t || "图片" in t) out += listOf("jpg", "jpeg", "png", "webp")
    if ("视频" in t) out += listOf("mp4", "mkv", "mov", "avi")
    if ("音频" in t || "音乐文件" in t) out += listOf("mp3", "flac", "wav", "m4a")
    if ("文档" in t) out += listOf("doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt")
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
    val incomplete: String = "")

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
                // 到深度上限没进去的目录算没扫完，要声明
                if (!f.name.startsWith(".") && !isSymlink(f) &&
                    insideStorageCanon(f, rootCanon)) {
                    if (depth < 6) stack.addLast(f to depth + 1)
                    else truncated = true
                }
            } else if (insideStorageCanon(f, rootCanon) && when {
                    exts.isNotEmpty() -> nameMatchesExts(f.name, exts)
                    kw.isNotEmpty() -> kw.lowercase() in f.name.lowercase()
                    else -> true
                }) hits += f
        }
    }
    return ScanResult(hits, truncated, readable)
}


/** shell 单引号转义：路径/关键词拼进命令前必过这里。 */
internal fun shellQuote(raw: String): String =
    "'" + raw.replace("'", "'\\''") + "'"

/** 只读 find 命令（根/Shizuku 兜底发现）：含隐藏目录、不限深度，
 *  只剪掉 Android/data、Android/obb 应用私有目录。
 *  文件管理器能看到的 apk 多半在隐藏/深层目录或没开全部文件
 *  访问时 File 扫描看不见的地方，光靠 scanStorage 会报「没有」。 */
internal fun shellFindCommand(
    scopePath: String, exts: Set<String>, kw: String, maxHits: Int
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
    val match = if (pats.isEmpty()) "-type f"
        else "-type f \\( " + pats.joinToString(" -o ") + " \\)"
    return "find " + shellQuote(scopePath) +
        " " + match + " -print 2>/dev/null | head -n " +
        (maxHits + 1)
}

/** 发现结果过滤：必须真在 scope 内、不进应用私有目录、名字对得上。 */
private fun discoveredFile(
    path: String, scopeCanon: File, rootCanon: File,
    exts: Set<String>, kw: String
): File? {
    val f = File(path.trim())
    if (f.name.isEmpty()) return null
    val canon = runCatching { f.canonicalFile }.getOrNull() ?: return null
    if (canon.path != scopeCanon.path &&
        !canon.path.startsWith(scopeCanon.path + "/")) return null
    if (!insideStorageCanon(canon, rootCanon)) return null
    if (exts.isNotEmpty() && !nameMatchesExts(canon.name, exts))
        return null
    if (exts.isEmpty() && kw.isNotEmpty() &&
        kw.lowercase() !in canon.name.lowercase()) return null
    return canon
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
    val byPath = LinkedHashMap<String, File>()
    base.files.forEach { byPath[it.absolutePath] = it }
    var truncated = base.truncated
    if (ctx != null && byPath.size <= maxHits) {
        mediaStoreDiscover(ctx, scopeCanon, rootCanon, exts, kw,
            maxHits).forEach { byPath.putIfAbsent(it.absolutePath, it) }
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
                        byPath.putIfAbsent(it.absolutePath, it) }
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
    return ScanResult(
        byPath.values.take(maxHits), truncated,
        base.readable || byPath.isNotEmpty() || shellOk)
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
    var batches = 0
    init { stack.addLast(scope to 0) }
    val done: Boolean get() = stack.isEmpty()
}

/** 扫一批（条数或时长到限就停，栈留着下一批续扫，不丢进度）。 */
internal fun scanStorageBatch(
    rootCanon: File, exts: Set<String>, kw: String,
    state: ScanBatchState, batchEntries: Int = 20000,
    batchMs: Long = 8000, maxDepth: Int = 12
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
                if (!f.name.startsWith(".") && !isSymlink(f) &&
                    insideStorageCanon(f, rootCanon)) {
                    if (depth < maxDepth)
                        state.stack.addLast(f to depth + 1)
                    else state.deepSkipped++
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
    ctx: Context?, scope: File, exts: Set<String>, kw: String
): ScanResult {
    val root = storageRoot()
        ?: return ScanResult(emptyList(), true, false, "读不了手机存储")
    val rootCanon = runCatching { root.canonicalFile }.getOrNull()
        ?: return ScanResult(emptyList(), true, false, "读不了手机存储")
    val scopeCanon = runCatching { scope.canonicalFile }.getOrNull()
        ?: return ScanResult(emptyList(), true, false, "读不了目标目录")
    if (!insideStorageCanon(scope, rootCanon))
        return ScanResult(emptyList(), true, false, "目标不在手机存储内")
    val byPath = LinkedHashMap<String, File>()
    // ① 媒体索引全量（安装包分类走的就是它，深层/隐藏也在）
    if (ctx != null) mediaStoreDiscover(
        ctx, scopeCanon, rootCanon, exts, kw, 50000)
        .forEach { byPath.putIfAbsent(it.absolutePath, it) }
    // ② 文件遍历分批续扫到栈空（每批让出检查停止，不截断丢弃）
    val state = ScanBatchState(scope)
    val scopeReadable = scope.canRead()
    while (!state.done && !Stop.shouldAbort()) {
        scanStorageBatch(rootCanon, exts, kw, state)
            .forEach { byPath.putIfAbsent(it.absolutePath, it) }
        if (byPath.size > 50000) break
    }
    // ③ 已授权 shell 只读 find 全量兜底
    var shellOk = false
    if (ctx != null && !Stop.shouldAbort()) {
        if (ChannelPolicy.bestShellChannel() == null)
            ChannelPolicy.tryRestoreRoot(ctx)
        if (ChannelPolicy.bestShellChannel() != null) {
            val got = ChannelPolicy.runShellBytes(
                shellFindCommand(scopeCanon.absolutePath, exts, kw, 50000),
                timeoutSec = 60, retryOnEmpty = true)
            if (got != null) {
                shellOk = true
                String(got.second, Charsets.UTF_8).lines()
                    .filter { it.isNotBlank() }.take(50000)
                    .forEach { line ->
                        discoveredFile(line, scopeCanon, rootCanon,
                            exts, kw)?.let {
                            byPath.putIfAbsent(it.absolutePath, it) } }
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
    if (byPath.size > 50000) reasons += "文件超过5万个"
    return ScanResult(byPath.values.toList(), reasons.isNotEmpty(),
        scopeReadable || byPath.isNotEmpty() || shellOk,
        reasons.joinToString("；"))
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

/** 按名字在存储里找文件（精确名优先，其次包含），找不到返回空。 */
private fun findByName(
    ctx: Context?, name: String, scope: File): ScanResult {
    val r = discoverFiles(ctx, scope, emptySet(), name, maxHits = 200)
    val exact = r.files.filter { it.name.equals(name, ignoreCase = true) }
    // truncated/readable 一起带回：没扫完时「没找到」不能报成「没有」
    return ScanResult(if (exact.isNotEmpty()) exact else r.files,
        r.truncated, r.readable)
}

/** 是不是符号链接（链接本身和目标要分开对待，删链接不删目标）。 */
internal fun isSymlink(f: File): Boolean = try {
    java.nio.file.Files.isSymbolicLink(f.toPath())
} catch (_: Exception) {
    runCatching {
        f.canonicalPath != f.absoluteFile.normalize().path
    }.getOrDefault(false)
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
        if (isSymlink(f)) {
            // 只删链接本身，不碰目标
            return runCatching { f.delete() }.getOrDefault(false) &&
                !f.exists()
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
            return runCatching { f.delete() }.getOrDefault(false) &&
                !f.exists()
        }
        val size = f.length()
        val ok = deleteOneFile(ctx, f)
        if (ok) freed += size
        return ok
    }
    allOk = walk(dir)
    return (allOk && !dir.exists()) to freed
}

/** 真删一个文件并核实；顺手清媒体库残留记录（清不掉不影响结果）。 */
internal fun deleteOneFile(ctx: Context, f: File): Boolean {
    val path = f.absolutePath
    val ok = runCatching { f.delete() }.getOrDefault(false) && !f.exists()
    if (ok) runCatching {
        ctx.contentResolver.delete(
            MediaStore.Files.getContentUri("external"),
            MediaStore.MediaColumns.DATA + "=?", arrayOf(path))
    }.onFailure { AppLog.swallowed("BuiltinFileOps", it) }
    return ok
}


internal data class DeleteOutcome(
    val done: Int, val freed: Long,
    val failed: List<File>, val stopped: Boolean)

/**
 * 批量真删并逐个核实：先 File.delete，删不掉的（没全部文件
 * 访问、文件是别的的应用下载的）再走已授权根/Shizuku 批量 rm，
 * 删完用 shell 回查还剩哪些——只认核实没了的，不假报已删。
 * 发现得到却删不掉，正是「文件管理器里有、AP 删不了」的后半截。
 */
internal fun deleteFilesVerified(
    ctx: Context, hits: List<File>): DeleteOutcome {
    val sizes = hits.associateWith { it.length() }
    var done = 0; var freed = 0L; var stopped = false
    val remaining = mutableListOf<File>()
    for (f in hits) {
        if (Stop.shouldAbort()) { stopped = true; remaining += f; continue }
        if (deleteOneFile(ctx, f)) { done++; freed += sizes[f] ?: 0L }
        else remaining += f
    }
    if (remaining.isEmpty() || stopped)
        return DeleteOutcome(done, freed, remaining, stopped)
    if (ChannelPolicy.bestShellChannel() == null)
        ChannelPolicy.tryRestoreRoot(ctx)
    if (ChannelPolicy.bestShellChannel() == null)
        return DeleteOutcome(done, freed, remaining, stopped)
    val stillThere = mutableSetOf<String>()
    var shellVerified = true
    for (chunk in remaining.chunked(50)) {
        if (Stop.shouldAbort()) { stopped = true; shellVerified = false; break }
        val quoted = chunk.joinToString(" ") {
            shellQuote(it.absolutePath) }
        ChannelPolicy.runShell("rm -f -- " + quoted)
        val (ok, out) = ChannelPolicy.runShell(
            "for p in " + quoted +
                "; do [ -e \"\$p\" ] && printf '%s\\n' \"\$p\"; done; true")
        if (!ok && out.isNotBlank() &&
            chunk.none { it.absolutePath in out }) {
            // 回查本身失败：不能断言删没了，整批算未核实
            shellVerified = false
            chunk.forEach { stillThere += it.absolutePath }
        } else {
            out.lines().map { it.trim() }.filter { it.isNotEmpty() }
                .forEach { stillThere += it }
        }
    }
    if (!shellVerified && stillThere.isEmpty())
        remaining.forEach { stillThere += it.absolutePath }
    val failed = mutableListOf<File>()
    for (f in remaining) {
        if (f.absolutePath in stillThere) failed += f
        else {
            done++; freed += sizes[f] ?: 0L
            runCatching {
                ctx.contentResolver.delete(
                    MediaStore.Files.getContentUri("external"),
                    MediaStore.MediaColumns.DATA + "=?",
                    arrayOf(f.absolutePath))
            }.onFailure { AppLog.swallowed("BuiltinFileOps", it) }
        }
    }
    return DeleteOutcome(done, freed, failed, stopped)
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
    val ver = Regex("[-_ ]v?\\d+(?:\\.\\d+)+")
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
    val m = Regex("[-_ ]v?(\\d+(?:\\.\\d+)+)")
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

/** 删文件主逻辑：路径 / 指定文件名 / 按类型批量 / 按名字关键词。 */
internal fun runDeleteFiles(ctx: Context, t: String): ToolResult {
    val root = storageRoot()
        ?: return ToolResult(false, "读不了手机存储，未删除")
    // 没开全部文件访问时 root.canRead() 也可能为真却看不见别人
    // 下载的 apk——不靠它判生死，discoverFiles 三路合并找，
    // 找不全会明说没扫完，不假报「没有」
    // 「删除手机存储全部apk（包括下载目录…所有文件夹）」里
    // 提到下载只是举例，不能把范围缩到下载目录（真机漏删主因之一）
    val wholeStorage = listOf("手机存储", "全部文件夹", "所有文件夹",
        "整个手机", "全手机", "所有目录", "全部目录", "存储里全部",
        "存储全部").any { it in t }
    val downloadOnly = !wholeStorage && "下载" in t
    val scope = if (downloadOnly) (downloadDir() ?: root) else root
    val scopeLabel = if (downloadOnly) "下载目录" else "手机存储"

    // 0a) 旧安装包只留最新版：「删除下载目录旧安装包只留
    // 最新版」按应用分组留最高版本一件，旧的逐个真删核实；
    // 单件/认不出版本的不碰，绝不把最新版一起删掉。
    if (listOf("只留最新", "保留最新", "留最新版", "旧安装包",
            "旧apk", "旧包").any { it in t.lowercase() || it in t }) {
        val exts = if ("安装包" in t) setOf("apk", "zip")
            else extsForText(t).intersect(setOf("apk", "zip"))
                .ifEmpty { setOf("apk") }
        val r = discoverFilesComplete(ctx, scope, exts, "")
        if (!r.readable) return ToolResult(false,
            "读不了" + scopeLabel + "：去设置→权限开「文件访问」" +
                "再试，未删除")
        val files = r.files.filter { it.isFile }
        val delIdx = oldPackageDeleteIndexes(
            files.map { it.name }, files.map { it.lastModified() })
        val hits = delIdx.map { files[it] }
        if (hits.isEmpty()) return ToolResult(true,
            scopeLabel + "里没有可删的旧安装包" +
                "（每个应用只剩最新版或单件），没删任何文件。" +
                "本轮已自动分批扫完，不要重复调用" +
                if (r.incomplete.isNotEmpty())
                    "；扫不全的原因：" + r.incomplete else "")
        val outcome = deleteFilesVerified(ctx, hits)
        val failed = outcome.failed.map { it.name }
        return ToolResult(
            failed.isEmpty() && !outcome.stopped,
            (when {
                outcome.stopped -> "已停止，只删了 " + outcome.done +
                    "/" + hits.size + " 个旧安装包，其余未删"
                failed.isNotEmpty() -> "只删了 " + outcome.done +
                    "/" + hits.size + " 个旧安装包，腾出 " +
                    fmtFileSize(outcome.freed)
                r.truncated -> "已分批扫完并删了 " + outcome.done +
                    " 个旧安装包，腾出 " + fmtFileSize(outcome.freed) +
                    "；扫不全的原因：" + r.incomplete +
                    "，本轮到此为止，不要重复调用"
                else -> "已删除" + scopeLabel + "里 " + outcome.done +
                    " 个旧安装包（每个应用的最新版都留着），腾出 " +
                    fmtFileSize(outcome.freed)
            }) +
                if (failed.isNotEmpty()) "；" + failed.size +
                    " 个失败（可能没权限）：" +
                    failed.take(5).joinToString("、") else "")
    }

    // 0) 带序号的重复下载副本：「AP2.apk (12)」「报告 (1).pdf」。
    // 这类名字扩展名不在末尾（或序号在扩展名前），按类型删会删到
    // 正常文件、漏掉副本，所以单独认、单独删，逐个核实真删掉。
    if (listOf("副本", "带序号", "重复").any { it in t }) {
        val dupName = cachedRegexBuiltinFileOps3
        // 说了 AP2.apk 这类前缀就只删这个前缀的副本，不扩大范围
        val prefix = cachedRegexBuiltinFileOps4
            .find(t)?.groupValues?.get(1)
        var scanTruncated = false
        var scanIncomplete = ""
        val candidates = if (downloadOnly) {
            // 下载目录只删这一层，不钻子文件夹；读不了不当空目录
            val listed = scope.listFiles() ?: return ToolResult(false,
                "读不了下载目录：去设置→权限开「文件访问」再试，未删除，" +
                    "不能确定有没有副本")
            listed.filter { it.isFile }
        } else {
            val r = discoverFilesComplete(ctx, scope, emptySet(), "")
            if (!r.readable) return ToolResult(false,
                "读不了" + scopeLabel + "：去设置→权限开「文件访问」再试，未删除")
            scanTruncated = r.truncated
            scanIncomplete = r.incomplete
            r.files
        }
        val hits = candidates.filter { f ->
            dupName.matches(f.name) &&
                (prefix == null ||
                    f.name.startsWith(prefix, ignoreCase = true))
        }
        if (hits.isEmpty()) return ToolResult(true,
            if (scanTruncated) scopeLabel +
                "能扫到的范围里没有" +
                (if (prefix != null) "「" + prefix + "」开头的" else "") +
                "带序号副本，未删除。本轮已自动分批扫完，" +
                "不要重复调用；扫不全的原因：" + scanIncomplete
            else
            scopeLabel + "里没有" +
                (if (prefix != null) "「" + prefix + "」开头的" else "") +
                "带序号副本（应用私有目录没扫），未删除任何文件")
        val outcome = deleteFilesVerified(ctx, hits)
        val done = outcome.done; val freed = outcome.freed
        val stopped = outcome.stopped
        val failed = outcome.failed.map { it.name }
        return ToolResult(failed.isEmpty() && !stopped,
            (when {
                stopped -> "已停止，只删了 " + done + "/" + hits.size +
                    " 个带序号副本，腾出 " + fmtFileSize(freed) +
                    "，其余未删"
                failed.isNotEmpty() -> "只删了 " + done + "/" + hits.size +
                    " 个带序号副本，腾出 " + fmtFileSize(freed)
                scanTruncated -> "已分批扫完并删了 " + done +
                    " 个带序号副本，腾出 " + fmtFileSize(freed) +
                    "；扫不全的原因：" + scanIncomplete +
                    "，本轮到此为止，不要重复调用"
                else -> "已删除" + scopeLabel + "里 " + done +
                    " 个带序号副本，腾出 " + fmtFileSize(freed)
            }) +
                if (failed.isNotEmpty()) "；" + failed.size +
                    " 个失败（可能没权限）：" +
                    failed.take(5).joinToString("、") +
                    (if (scanTruncated)
                        "；扫不全的原因：" + scanIncomplete else "")
                else "")
    }

    // 1) 说了具体路径：逐个删。目录非空只认明确递归语义
    // （整个文件夹/连同里面/递归删除…），光说「删除文件夹 X」
    // 只是称呼类型，不算连里面一起删。符号链接只删链接本身。
    val paths = pathsInText(t)
    if (paths.isNotEmpty()) {
        var done = 0; var freed = 0L
        val failed = mutableListOf<String>()
        val recursive = listOf(
            "整个文件夹", "整个目录", "连同里面", "连里面一起",
            "包括里面", "递归删除", "全部内容", "连同内容")
            .any { it in t }
        for (p in paths) {
            if (Stop.shouldAbort()) {
                failed += p + "（已停止，未删）"; continue
            }
            val raw = rawStorageFile(p)
            if (raw == null) {
                failed += p + "（不在手机存储内，不碰）"; continue
            }
            if (isSymlink(raw)) {
                // 删链接本身，目标不动
                if (runCatching { raw.delete() }.getOrDefault(false) &&
                    !raw.exists()) done++
                else failed += p + "（链接删除失败，可能没权限）"
                continue
            }
            val f = resolveStoragePath(p)
            if (f == null) { failed += p + "（不在手机存储内，不碰）"; continue }
            if (!f.exists()) { failed += p + "（不存在）"; continue }
            if (f.isDirectory) {
                val listedKids = f.listFiles()
                if (listedKids == null) {
                    failed += p + "（读不了里面有什么，没敢删）"; continue
                }
                val kids = listedKids.size
                // 删限制：说删文件夹就连里面一起删，不用固定词
                val (ok, size) = deleteTreeChecked(ctx, f)
                if (ok) { done++; freed += size }
                else failed += p + if (Stop.shouldAbort())
                    "（已停止，没删干净）" else "（没删干净，可能没权限）"
            } else {
                val size = f.length()
                if (deleteOneFile(ctx, f)) { done++; freed += size }
                else failed += p + "（删除失败，可能没权限）"
            }
        }
        return ToolResult(failed.isEmpty(),
            (if (failed.isNotEmpty()) "只删了 " + done + "/" +
                paths.size + " 项，腾出 " + fmtFileSize(freed)
            else "已删除 " + done + " 项，腾出 " + fmtFileSize(freed)) +
                if (failed.isNotEmpty()) "；没删的：" +
                    failed.joinToString("；") else "")
    }

    // 2) 指定完整文件名：只删名字完全一致的，不拿包含匹配
    // 凑数（删「报告.pdf」不许删到「我的报告.pdf」）；
    // 多个同名没说全部就不猜，列路径让用户说清哪个。
    val quotedName = cachedRegexBuiltinFileOps5.find(t)
        ?.groupValues?.get(1)?.trim()
        ?.takeIf { "." in it && "/" !in it }
    val fileName = quotedName ?: cachedRegexBuiltinFileOps6
        .findAll(t).map { it.value }
        .firstOrNull { !it.startsWith("全部") && !it.startsWith("所有") }
    val exts = extsForText(t)
    val explicitAll = listOf("全部", "所有", "都删", "全删")
        .any { it in t }
    if (fileName != null) {
        val found = findByName(ctx, fileName, scope)
        val exact = found.files.filter {
            it.name.equals(fileName, ignoreCase = true) }
        if (exact.isEmpty()) return ToolResult(false,
            if (!found.readable || found.truncated)
                "没扫完" + scopeLabel + "（读不了或文件太多），" +
                    "不能确定有没有「" + fileName + "」，未删除"
            else if (found.files.isNotEmpty())
                scopeLabel + "里没有名字完全叫「" + fileName +
                    "」的文件，只有名字带它的：" +
                    found.files.take(5).joinToString("、") { it.name } +
                    "，没敢删；说完整名字或路径再删，未删除"
            else scopeLabel + "里没找到「" + fileName +
                "」（应用私有目录没扫），未删除")
        if (exact.size > 1 && !explicitAll) return ToolResult(false,
            "有 " + exact.size + " 个同名文件「" + fileName + "」：" +
                exact.take(5).joinToString("、") { relPath(it) } +
                (if (exact.size > 5) " 等" else "") +
                "，分不清删哪个，未删除；说路径删一个，" +
                "或说「删除全部" + fileName + "」全删")
        val hits = exact
        val outcome = deleteFilesVerified(ctx, hits)
        val done = outcome.done; val freed = outcome.freed
        val stopped = outcome.stopped
        val failed = outcome.failed.map { relPath(it) }
        return ToolResult(
            failed.isEmpty() && !found.truncated && !stopped,
            (when {
                stopped -> "已停止，只删了 " + done + "/" + hits.size +
                    " 个「" + fileName + "」，其余未删"
                failed.isNotEmpty() -> "只删了 " + done + "/" + hits.size +
                    " 个「" + fileName + "」，腾出 " + fmtFileSize(freed)
                found.truncated -> "删了已扫到的 " + done + " 个「" +
                    fileName + "」，腾出 " + fmtFileSize(freed) +
                    "，但没扫完，可能还有同名的漏了"
                else -> "已删除 " + done + " 个「" + fileName +
                    "」，腾出 " + fmtFileSize(freed)
            }) +
                if (failed.isNotEmpty()) "；失败：" +
                    failed.joinToString("、") +
                    (if (found.truncated) "；另外没扫完，可能还有漏的" else "")
                else "")
    }

    // 3) 按类型批量：「删除下载目录里全部apk安装包」走这里
    if (exts.isNotEmpty()) {
        val r = discoverFilesComplete(ctx, scope, exts, "")
        if (!r.readable) return ToolResult(false,
            "读不了" + scopeLabel + "：去设置→权限开「文件访问」再试，未删除")
        if (r.files.isEmpty()) return ToolResult(true,
            scopeLabel + "能扫到的范围里没有 " +
                exts.joinToString("/") + " 文件，没什么可删的。" +
                "本轮已自动分批扫完，不要重复调用" +
                if (r.incomplete.isNotEmpty())
                    "；扫不全的原因：" + r.incomplete else "")
        val outcome = deleteFilesVerified(ctx, r.files)
        val done = outcome.done; val freed = outcome.freed
        val stopped = outcome.stopped
        val failed = outcome.failed.map { it.name }
        return ToolResult(failed.isEmpty() && !stopped,
            (when {
                stopped -> "已停止，只删了 " + done + "/" +
                    r.files.size + " 个 " + exts.joinToString("/") +
                    " 文件，腾出 " + fmtFileSize(freed) + "，其余未删"
                failed.isNotEmpty() -> "只删了 " + done + "/" +
                    r.files.size + " 个 " + exts.joinToString("/") +
                    " 文件，腾出 " + fmtFileSize(freed)
                r.truncated -> "已分批扫完并删了 " + done + " 个 " +
                    exts.joinToString("/") + " 文件，腾出 " +
                    fmtFileSize(freed) + "；扫不全的原因：" +
                    r.incomplete + "，本轮到此为止，不要重复调用"
                else -> "已删除" + scopeLabel + "里 " + done + " 个 " +
                    exts.joinToString("/") + " 文件，腾出 " +
                    fmtFileSize(freed)
            }) +
                if (failed.isNotEmpty()) "；" + failed.size +
                    " 个失败（可能没权限）：" +
                    failed.take(5).joinToString("、") +
                    (if (r.truncated)
                        "；扫不全的原因：" + r.incomplete else "")
                else "")
    }

    // 4) 按名字关键词：「删除文件 报告」
    var kw = t
    for (w in deleteVerbs + listOf("文件", "全部", "所有", "给我", "把",
        "掉", "了", "的", "下载目录", "手机里", "里面"))
        kw = kw.replace(w, "")
    kw = kw.trim().trim('：', ':', '，', ',', ' ', '「', '」')
    // 整句指令不是文件名：不拿整句搜，交回清理/扫描或模型理解
    if (looksLikeSentenceKeyword(kw)) return ToolResult(false,
        "这句不像具体文件名，没按整句搜，也没删任何文件。" +
            "清垃圾说「清除手机垃圾」，删具体文件说文件名")
    if (kw.length >= 2) {
        val found = findByName(ctx, kw, scope)
        val hits = found.files
        if (hits.isEmpty()) return ToolResult(false,
            if (!found.readable || found.truncated)
                "没扫完" + scopeLabel + "（读不了或文件太多），" +
                    "不能确定有没有带「" + kw + "」的文件，未删除"
            else scopeLabel + "里没找到带「" + kw +
                "」的文件（应用私有目录没扫），未删除")
        // 多命中不猜：没说全部就列出来，未删除
        if (hits.size > 1 && listOf("全部", "所有").none { it in t })
            return ToolResult(false,
                "带「" + kw + "」的文件" +
                    (if (found.truncated) "至少" else "有") + " " +
                    hits.size + " 个：" +
                    hits.take(5).joinToString("、") { relPath(it) } +
                    (if (hits.size > 5) " 等" else "") +
                    "，分不清删哪个，未删除；说完整名字/路径删一个，" +
                    "或说「全部删除带" + kw + "的文件」全删")
        val outcome = deleteFilesVerified(ctx, hits)
        val done = outcome.done; val freed = outcome.freed
        val stopped = outcome.stopped
        val failed = outcome.failed.map { it.name }
        return ToolResult(
            failed.isEmpty() && !found.truncated && !stopped,
            (when {
                stopped -> "已停止，只删了 " + done + "/" + hits.size +
                    " 个带「" + kw + "」的文件，其余未删"
                failed.isNotEmpty() -> "只删了 " + done + "/" + hits.size +
                    " 个带「" + kw + "」的文件，腾出 " + fmtFileSize(freed)
                found.truncated -> "删了已扫到的 " + done + " 个带「" +
                    kw + "」的文件，腾出 " + fmtFileSize(freed) +
                    "，但没扫完，可能还有漏的"
                else -> "已删除 " + done + " 个带「" + kw +
                    "」的文件，腾出 " + fmtFileSize(freed)
            }) +
                if (failed.isNotEmpty()) "；失败：" +
                    failed.take(5).joinToString("、") +
                    (if (found.truncated) "；另外没扫完，可能还有漏的" else "")
                else "")
    }

    return ToolResult(false,
        "还差要删什么，未删除。告诉我删哪个文件、或哪一类文件就行")
}

/** 目标目录词 → 目录；没提返回 null。 */
internal fun dirWordInText(t: String): File? {
    val root = storageRoot() ?: return null
    val dir = when {
        "下载" in t -> downloadDir()
        "文档" in t -> File(root, "Documents")
        "相册" in t || "图片目录" in t -> File(root, "Pictures")
        "视频目录" in t -> File(root, "Movies")
        "音乐目录" in t -> File(root, "Music")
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
    val name = cachedRegexBuiltinFileOps7
        .find(t)?.value ?: return ScanResult(emptyList(), false, true)
    val root = storageRoot()
        ?: return ScanResult(emptyList(), false, false)
    val found = findByName(ctx, name, root)
    // 多同名全带回，调用方明说分不清，不猜第一个
    return ScanResult(found.files, found.truncated, found.readable)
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
