package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import com.xlm.aperiolite.core.AtomicFileStore
import com.xlm.aperiolite.core.ErrorText

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.xlm.aperiolite.core.FileTextExtractor
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.core.ToolProgress
import com.xlm.aperiolite.data.LogRedact
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexFileOfficeTools1 by lazy { Regex("(?:/storage/emulated/0|/sdcard)?/[\\w\\-./\\u4e00-\\u9fa5（）()]+|" +
        "(?:Download|Documents|DCIM|Pictures|Movies|Music)/" +
        "[\\w\\-./\\u4e00-\\u9fa5（）()]+") }
private val cachedRegexFileOfficeTools2 by lazy { Regex("[\\w\\-\\u4e00-\\u9fa5（）()]+\\.[a-zA-Z][a-zA-Z0-9]{0,4}\\b") }
private val cachedRegexFileOfficeTools3 by lazy { Regex("\\.([a-zA-Z][a-zA-Z0-9]{0,4})\\b") }
private val cachedRegexFileOfficeTools4 by lazy { Regex("^(?:请|帮我|麻烦你?)?\\s*重命名\\s*(.+?)\\s*(?:为|成)\\s*(.+)$") }
private val cachedRegexFileOfficeTools5 by lazy { Regex("^(?:请|帮我|麻烦你?)?\\s*(?:把|将)\\s*(.+?)\\s*(?:重命名为|改名为|更名为|命名为|改成)\\s*(.+)$") }
private val cachedRegexFileOfficeTools6 by lazy { Regex("^(.+?)\\s*(?:重命名为|改名为|更名为)\\s*(.+)$") }
private val cachedRegexFileOfficeTools7 by lazy { Regex("\\.(docx|xlsx|pptx|pdf)\\b", RegexOption.IGNORE_CASE) }
private val cachedRegexFileOfficeTools8 by lazy { Regex("[/\\\\:*?\"<>|]") }
private val cachedRegexFileOfficeTools9 by lazy { Regex("(?:带|名字里有|文件名里有|包含)「(.+?)」") }
private val cachedRegexFileOfficeTools10 by lazy { Regex("文件名里(?:的)?「(.+?)」(?:替换成|换成|改成)「(.*?)」") }
private val cachedRegexFileOfficeTools11 by lazy { Regex("把「(.+?)」(?:替换成|换成|改成)「(.*?)」") }
private val cachedRegexFileOfficeTools12 by lazy { Regex("(?:改名为|重命名为|改成|前缀(?:是|为)?)\\s*「?([^「」，。]+?)」?(?:\\s*[-_]?\\s*序号|\\s*[-_]?\\s*编号)?\\s*$") }
private val cachedRegexFileOfficeTools13 by lazy { Regex("<row\\b[^>]*\\br=\"(\\d+)\"") }
private val cachedRegexFileOfficeTools14 by lazy { Regex("<Relationship\\b[^>]*>") }
private val cachedRegexFileOfficeTools15 by lazy { Regex("\\bId=\"([^\"]+)\"") }
private val cachedRegexFileOfficeTools16 by lazy { Regex("\\bTarget=\"([^\"]+)\"") }
private val cachedRegexFileOfficeTools17 by lazy { Regex("<sheet\\b[^>]*\\br:id=\"([^\"]+)\"") }
private val cachedRegexFileOfficeTools18 by lazy { Regex("xl/worksheets/sheet\\d+\\.xml") }
private val cachedRegexFileOfficeTools19 by lazy { Regex("<p:sldId\\b[^>]*\\br:id=\"([^\"]+)\"") }
private val cachedRegexFileOfficeTools20 by lazy { Regex("ppt/slides/slide\\d+\\.xml") }
private val cachedRegexFileOfficeTools21 by lazy { Regex("slide(\\d+)") }
private val cachedRegexFileOfficeTools22 by lazy { Regex("word/(header|footer)\\d+\\.xml") }
private val cachedRegexFileOfficeTools23 by lazy { Regex("ppt/notesSlides/notesSlide\\d+\\.xml") }
private val cachedRegexFileOfficeTools24 by lazy { Regex("\\.(docx|xlsx|pptx|doc|xls|ppt)\\b",
        RegexOption.IGNORE_CASE) }
private val cachedRegexFileOfficeTools25 by lazy { Regex("(?:追加|末尾加|后面加|文末加|加上|添加)" +
                "(?:一段|一行|一句话|文字|内容)?\\s*[:：]?\\s*(.+)$",
                RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexFileOfficeTools26 by lazy { Regex("「(.+?)」") }
private val cachedRegexFileOfficeTools27 by lazy { Regex("里(?:的|面)?\\s*(.+?)\\s*(?:替换成|替换为|换成|改成|改为)\\s*(.+)$") }
private val cachedRegexFileOfficeTools28 by lazy { Regex("(?:把|将)\\s*(.+?)\\s*(?:替换成|替换为|换成|改成|改为)\\s*(.+)$") }
private val cachedRegexFileOfficeTools29 by lazy { Regex("(?:替换)\\s*(.+?)\\s*(?:为|成)\\s*(.+)$") }
private val cachedRegexFileOfficeTools30 by lazy { Regex("/Root\\s+(\\d+)\\s+(\\d+)\\s+R") }
private val cachedRegexFileOfficeTools31 by lazy { Regex("/Size\\s+(\\d+)") }
private val cachedRegexFileOfficeTools32 by lazy { Regex("startxref\\s+(\\d+)") }
private val cachedRegexFileOfficeTools33 by lazy { Regex("/ID\\s*\\[[^\\]]*\\]") }
private val cachedRegexFileOfficeTools34 by lazy { Regex("/Pages\\s+(\\d+)\\s+(\\d+)\\s+R") }
private val cachedRegexFileOfficeTools35 by lazy { Regex("/Count\\s+(\\d+)") }
private val cachedRegexFileOfficeTools36 by lazy { Regex("/Kids\\s*\\[(.*?)\\]", RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexFileOfficeTools37 by lazy { Regex("/MediaBox\\s*\\[\\s*([\\d.]+)\\s+([\\d.]+)\\s+" +
        "([\\d.]+)\\s+([\\d.]+)\\s*\\]") }
private val cachedRegexFileOfficeTools38 by lazy { Regex("\\.pdf\\b", RegexOption.IGNORE_CASE) }
private val cachedRegexFileOfficeTools39 by lazy { Regex("(?:追加一页|追加|加一页|末尾加|后面加|加上)" +
            "(?:文字|内容)?\\s*[:：]?\\s*(.+)$",
            RegexOption.DOT_MATCHES_ALL) }

/**
 * 文件管理剩余项 + Office 直接改字（对照 AP1 文件系统工具补齐的后半套）。
 *
 * 已有（BuiltinPlugins，不重名）：find_file / delete_files / list_files /
 * read_file / write_file / move_file / copy_file / make_directory / file_info。
 * 本文件补：rename_file / open_file / share_file / batch_files /
 * office_edit / office_undo / pdf_append_page。
 *
 * 边界与既有文件工具一致：只碰手机存储（外部存储）内，
 * Android/data、Android/obb 应用私有目录和系统目录不碰；
 * 路径一律 canonical 后校验，防 ../ 穿越；限时/限量/流式复制，
 * 写文件走同目录临时文件 + 原子改名，失败明说、不假装成功。
 *
 * Office 改字是真改 zip 容器里的 XML 文字节点（docx/xlsx/pptx），
 * 保留其余条目原样（顺序/时间/存储方式），改前自动备份到同目录
 * .aperio-backup/ 并记变更记录，office_undo 一键恢复。
 * PDF 只做末尾追加文字页（文字渲染成图片页，保证中文能显示），
 * 不改原有页面文字；加密或目录结构被压缩的 PDF 明说未改。
 *
 * 集成：BuiltinPlugins.registerAll 的 packs 列表尾部 `+ FileOfficeTools.packs()`；
 * 打开/分享外部存储文件一律先流式复制到 cache/share/ 再交给
 * FileProvider（有大小上限），file_paths.xml 不再开整个外部
 * 存储，共享授权只覆盖这一份副本。
 */

/** 本文件自带工具形状（BuiltinPlugins 的 SimpleTool 是 private）。 */
private class FoTool(
    override val name: String, override val nameEn: String,
    override val description: String, private val keys: List<String>,
    override val risk: Risk = Risk.CONFIRM,
    private val matchFn: ((String) -> Boolean)? = null,
    private val describeFn: ((String) -> String)? = null,
    private val action: (Context, String) -> ToolResult
) : Tool {
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"结合上下文补全的完整指令，带清文件名/路径和要改的内容，如「把 报告.docx 里的「张三」替换成「李四」」；不要只填英文动作词"}},"required":["text"]}"""

    override fun match(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 4000) return false
        if (listOf("不要", "别改", "别动", "取消", "不用了").any { it in s } &&
            "追加" !in s) return false
        val hit = matchFn?.invoke(s) ?: keys.any { it in s }
        if (!hit) return false
        // 问原理/问方式不是办事指令；但带具体文件名的长句多半是真办事
        // （追加内容里也可能有「怎么」），只拦短句式提问。
        if (s.length <= 40 && foFileNamesIn(s).isEmpty() &&
            com.xlm.aperiolite.core.DirectRouter
                .isConceptQuestion(s)) return false
        return true
    }

    override fun describe(text: String) =
        describeFn?.invoke(text) ?: ("执行「$name」：" +
            LogRedact.redact(text).take(200) +
            if (text.length > 200) "…（共 " + text.length + " 字）" else "")

    override fun run(ctx: Context, text: String) = action(ctx, text)
}

/** 带中文原因的失败，run 层转成明说的 ToolResult。 */
internal class FoException(message: String) : Exception(message)

/* ===== 路径与定位（与 BuiltinPlugins 同一套边界，独立实现防耦合） ===== */

private fun foStorageRoot(): File? = Environment.getExternalStorageDirectory()

private fun foDownloadDir(): File? =
    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

private fun foRelPath(f: File): String {
    val root = foStorageRoot() ?: return f.absolutePath
    return f.absolutePath.removePrefix(root.absolutePath).ifEmpty { "/" }
}

private fun foFmtSize(bytes: Long): String {
    val mb = bytes / 1048576.0
    return if (mb >= 1) String.format(Locale.CHINA, "%.1fMB", mb)
    else (bytes / 1024).toString() + "KB"
}

/** 文本里的路径样片段：/Download/a.docx、Download/a.docx、/sdcard/... 等。 */
private fun foPathsInText(t: String): List<String> =
    cachedRegexFileOfficeTools1
        .findAll(t).map { it.value.trimEnd('.', '。') }
        .filter { it.length > 1 }.toList()

/** 文本里的文件名（带字母开头的扩展名，版本号 0.53.84 不算）。 */
private fun foFileNamesIn(t: String): List<String> =
    cachedRegexFileOfficeTools2
        .findAll(t).map { it.value }.toList()

/**
 * 把路径解析成手机存储内的文件；存储外/系统路径返回 null。
 * canonical 后校验前缀，../ 和符号链接穿越都挡住；
 * Android/data、Android/obb 不碰。allowRoot 时允许存储根目录本身。
 */
private fun foResolvePath(raw: String, allowRoot: Boolean = false): File? {
    val root = foStorageRoot() ?: return null
    var p = raw.trim().trim('「', '」', '"', '\'', '，', ',', '。', ' ')
    p = p.removePrefix("/storage/emulated/0").removePrefix("/sdcard")
    if (p.isEmpty() || p == "/") return if (allowRoot) root else null
    val f = File(root, p.removePrefix("/"))
    val canon = runCatching { f.canonicalFile }.getOrNull() ?: return null
    val rootCanon = runCatching { root.canonicalFile }.getOrNull() ?: return null
    if (canon.path == rootCanon.path) return if (allowRoot) canon else null
    if (!canon.path.startsWith(rootCanon.path + "/")) return null
    val rel = canon.path.removePrefix(rootCanon.path)
    if (rel.startsWith("/Android/data") || rel.startsWith("/Android/obb"))
        return null
    return canon
}

/** 校验一个已定位文件确实在存储内（定位搜索的结果也复查）。 */
private fun foInsideStorage(f: File): Boolean {
    val root = foStorageRoot() ?: return false
    val canon = runCatching { f.canonicalFile }.getOrNull() ?: return false
    val rootCanon = runCatching { root.canonicalFile }.getOrNull() ?: return false
    if (!canon.path.startsWith(rootCanon.path + "/")) return false
    val rel = canon.path.removePrefix(rootCanon.path)
    return !rel.startsWith("/Android/data") && !rel.startsWith("/Android/obb")
}

private val foProtectedTopDirs = setOf(
    "Download", "DCIM", "Pictures", "Movies", "Music", "Documents",
    "Android", "Alarms", "Notifications", "Podcasts", "Ringtones")

/** 目录词 → 目录；没提返回 null。承接「下载目录」这类自然话。 */
private fun foDirWordInText(t: String): File? {
    val root = foStorageRoot() ?: return null
    return when {
        "下载" in t -> foDownloadDir()
        "文档目录" in t || "文档里" in t -> File(root, "Documents")
        "相册" in t || "图片目录" in t -> File(root, "Pictures")
        "视频目录" in t -> File(root, "Movies")
        "音乐目录" in t -> File(root, "Music")
        else -> null
    }
}

private data class FoScan(
    val files: List<File>, val truncated: Boolean, val readable: Boolean)

/** 有限深度+限时遍历：跳过隐藏目录和应用私有目录，用户停止立刻停。 */
private fun foScan(
    scope: File, exts: Set<String>, kw: String,
    maxHits: Int = 300, timeoutMs: Long = 8000, maxDepth: Int = 6
): FoScan {
    if (!scope.canRead()) return FoScan(emptyList(), false, false)
    val root = foStorageRoot() ?: return FoScan(emptyList(), false, false)
    val hits = mutableListOf<File>()
    val deadline = System.currentTimeMillis() + timeoutMs
    val stack = ArrayDeque<Pair<File, Int>>()
    stack.addLast(scope to 0)
    var scanned = 0
    var truncated = false
    while (stack.isNotEmpty()) {
        if (Stop.shouldAbort() || System.currentTimeMillis() >= deadline ||
            hits.size >= maxHits) { truncated = true; break }
        val (dir, depth) = stack.removeLast()
        val children = try { dir.listFiles() } catch (_: Exception) { null }
            ?: continue
        for (f in children) {
            if (++scanned > 60000) { truncated = true; break }
            if (f.isDirectory) {
                val rel = f.absolutePath.removePrefix(root.absolutePath)
                if (depth < maxDepth && !f.name.startsWith(".") &&
                    !rel.startsWith("/Android/data") &&
                    !rel.startsWith("/Android/obb"))
                    stack.addLast(f to depth + 1)
            } else if (when {
                    exts.isNotEmpty() ->
                        f.name.substringAfterLast('.', "").lowercase() in exts
                    kw.isNotEmpty() -> kw.lowercase() in f.name.lowercase()
                    else -> true
                }) hits += f
        }
    }
    return FoScan(hits, truncated, true)
}

private sealed class FoLocate {
    class Found(val f: File) : FoLocate()
    class Many(val list: List<File>, val name: String) : FoLocate()
    class None(val name: String) : FoLocate()
    /** 没扫全/读不了：不能认定找到的就是唯一那个，未执行。 */
    class Blocked(val msg: String) : FoLocate()
}

private fun foLocateMsg(loc: FoLocate, what: String = "文件"): String = when (loc) {
    is FoLocate.Many -> "有 " + loc.list.size + " 个都叫「" + loc.name +
        "」的" + what + "，分不清指哪个，未执行：\n" +
        loc.list.take(6).joinToString("\n") { foRelPath(it) } +
        "\n带上目录再说，如「下载目录里的" + loc.name + "」"
    is FoLocate.None -> if (loc.name.isEmpty())
        "没听清是哪个" + what + "，带上文件名再说，如「报告.docx」"
    else "手机存储里没找到「" + loc.name + "」，未执行" +
        "（先去设置→权限确认「文件访问」已开）"
    is FoLocate.Blocked -> loc.msg
    is FoLocate.Found -> ""
}

/** 按完整文件名定位：说清目录时先在该目录找；多处同名不明说猜一个。 */
private fun foLocateByName(name: String, scopeHint: File?): FoLocate {
    val root = foStorageRoot() ?: return FoLocate.None(name)
    if (!root.canRead()) return FoLocate.None(name)
    if (scopeHint != null && scopeHint.isDirectory) {
        val direct = File(scopeHint, name)
        if (direct.isFile && foInsideStorage(direct)) return FoLocate.Found(direct)
    }
    val r = foScan(root, emptySet(), name, maxHits = 200)
    if (!r.readable) return FoLocate.Blocked(
        "读不了手机存储，未执行（去设置→权限确认「文件访问」已开）")
    val exact = r.files.filter {
        it.name.equals(name, ignoreCase = true) && foInsideStorage(it) }
    // 没扫全时看到 1 个同名也不能认定唯一：没扫到的地方可能还有
    // 一个，改错文件还报成功最伤。带目录直达命中的上面已返回。
    if (r.truncated && exact.size <= 1) return FoLocate.Blocked(
        "文件太多没扫全，不能确认「" + name + "」是不是唯一一个，未执行。" +
            "带上目录再说，如「下载目录里的" + name + "」")
    return when {
        exact.size == 1 -> FoLocate.Found(exact[0])
        exact.size > 1 -> {
            val inHint = if (scopeHint == null) emptyList()
                else exact.filter { it.parentFile == scopeHint }
            if (inHint.size == 1) FoLocate.Found(inHint[0])
            else FoLocate.Many(exact, name)
        }
        else -> FoLocate.None(name)
    }
}

/** 从一句话定位文件：先路径，后文件名（可限定扩展名）。 */
private fun foLocateInText(t: String, exts: Set<String>? = null): FoLocate {
    for (p in foPathsInText(t)) {
        val f = foResolvePath(p) ?: continue
        if (f.isFile && (exts == null ||
                f.name.substringAfterLast('.', "").lowercase() in exts))
            return FoLocate.Found(f)
    }
    val names = foFileNamesIn(t).filter {
        exts == null || it.substringAfterLast('.', "").lowercase() in exts }
    val name = names.firstOrNull() ?: return FoLocate.None("")
    return foLocateByName(name, foDirWordInText(t))
}

/** 文件名合法性：返回错误原因，合法返回 null。 */
private fun foNameError(name: String): String? = when {
    name.isBlank() -> "名字是空的"
    name.length > 120 -> "名字太长（最多 120 字）"
    name == "." || name == ".." -> "这个名字不合法"
    name.startsWith(".") -> "不能以点开头（会变成隐藏文件）"
    name.any { it in "/\\:*?\"<>|" || it.code < 0x20 } ->
        "名字里不能有 / \\ : * ? \" < > | 这些符号"
    else -> null
}

private fun foCleanName(raw: String): String = raw.trim()
    .trim('「', '」', '"', '\'', '，', ',', '。', ' ')
    .removeSuffix("谢谢").removeSuffix("吧").trim()

/* ===== 流式复制 / 原子替换 / 备份与变更记录 ===== */

/** 流式复制（64KB 缓冲），限量+限时+可停止；返回字节数，失败 -1。 */
private fun foStreamCopy(
    input: InputStream, output: OutputStream,
    limit: Long = Long.MAX_VALUE, deadline: Long = Long.MAX_VALUE
): Long {
    val buf = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        if (Stop.shouldAbort()) return -1
        if (System.currentTimeMillis() > deadline) return -1
        val n = input.read(buf)
        if (n < 0) break
        total += n
        if (total > limit) return -1
        output.write(buf, 0, n)
    }
    output.flush()
    return total
}

private fun foCopyFile(src: File, dst: File, limit: Long = Long.MAX_VALUE,
                       deadline: Long = Long.MAX_VALUE): Boolean = try {
    dst.parentFile?.mkdirs()
    val n = FileInputStream(src).use { input ->
        FileOutputStream(dst).use { output ->
            val copied = foStreamCopy(input, output, limit, deadline)
            if (copied >= 0) runCatching { output.fd.sync() }.onFailure { AppLog.swallowed("FileOfficeTools", it) }
            copied
        }
    }
    n == src.length() && dst.length() == src.length()
} catch (_: Exception) { false }

/**
 * 同目录临时文件原子替换目标：先 rename 直达；个别文件系统不许覆盖时
 * 把原文件挪开再换入，换入失败把原文件挪回，不留半成品。
 * 实现收在 core/AtomicFileStore。
 */
private fun foAtomicReplace(tmp: File, dest: File): Boolean =
    AtomicFileStore.replaceTemp(tmp, dest, tryDirectRenameFirst = true)

private fun foBackupDir(f: File): File =
    File(f.parentFile ?: foStorageRoot(), ".aperio-backup")

private fun foTimeStamp(): String =
    SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.CHINA).format(Date())

/**
 * 改前备份原文件到同目录 .aperio-backup/，核实大小；
 * 每个文件只留最近 10 份，旧的清掉。失败返回 null（调用方应中止修改）。
 */
private fun foMakeBackup(f: File, tag: String): File? {
    val dir = foBackupDir(f)
    if (!dir.exists() && !dir.mkdirs()) return null
    // 备份名唯一：同毫秒两次备份不许互相覆盖（覆盖了撤销就
    // 回到错的版本）；已存在就加序号换名
    var bak = File(dir, f.name + "." + foTimeStamp() + "." + tag + ".bak")
    var seq = 1
    while (bak.exists()) {
        bak = File(dir, f.name + "." + foTimeStamp() + "-" + seq +
            "." + tag + ".bak")
        seq++
    }
    if (!foCopyFile(f, bak)) { bak.delete(); return null }
    runCatching {
        val mine = foListBackups(f)
        mine.drop(10).forEach { it.delete() }
    }.onFailure { AppLog.swallowed("FileOfficeTools", it) }
    return bak
}

/** 某文件的备份清单（新到旧）：严格匹配
 *  「原名.时间戳[-序号].标签.bak」形状。以前只认前缀+.bak，
 *  同目录里名字相近的别的文件备份/手工放的 .bak 会被误认成
 *  这个文件的备份，撤销时恢复错文件。 */
internal fun foListBackups(f: File): List<File> {
    val dir = foBackupDir(f)
    if (!dir.isDirectory) return emptyList()
    val pattern = Regex("^" + Regex.escape(f.name) +
        "\\.\\d{8}-\\d{6}-\\d{3}(-\\d+)?\\.(office|pdf|undo)\\.bak$")
    return dir.listFiles { x -> pattern.matches(x.name) }
        ?.sortedWith(compareByDescending<File> { it.lastModified() }
            .thenByDescending { it.name })
        ?: emptyList()
}

/** 文件指纹（大小+修改时间+SHA-256）：改前拍、换入前复查，
 *  源文件被别的软件改过就中止，不拿旧内容盖新版本。 */
internal data class FoFingerprint(
    val length: Long, val modified: Long, val sha256: String
)

internal fun foFingerprint(f: File): FoFingerprint? = try {
    val md = java.security.MessageDigest.getInstance("SHA-256")
    FileInputStream(f).use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            if (Stop.shouldAbort()) return null
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    FoFingerprint(f.length(), f.lastModified(),
        md.digest().joinToString("") { "%02x".format(it) })
} catch (_: Exception) { null }

/** 内容是否还是拍指纹时那份（只比大小+哈希，mtime 抖动不算改）。 */
internal fun foUnchanged(f: File, fp: FoFingerprint?): Boolean {
    if (fp == null) return false
    val now = foFingerprint(f) ?: return false
    return now.length == fp.length && now.sha256 == fp.sha256
}

/** 变更记录追加一行到备份目录，office_undo 可查看。 */
private fun foLogChange(f: File, line: String) {
    runCatching {
        val dir = foBackupDir(f)
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
            .format(Date())
        File(dir, "变更记录.txt").appendText(
            stamp + " " + f.name + " " + line + "\n", Charsets.UTF_8)
    }.onFailure { AppLog.swallowed("FileOfficeTools", it) }
}

private fun foScanMedia(ctx: Context, vararg files: File) {
    runCatching {
        MediaScannerConnection.scanFile(ctx,
            files.map { it.absolutePath }.toTypedArray(), null, null)
    }.onFailure { AppLog.swallowed("FileOfficeTools", it) }
}

private fun foExtsForText(t: String): Set<String> {
    val lower = t.lowercase()
    val out = mutableSetOf<String>()
    if ("apk" in lower || "安装包" in t) out += "apk"
    if ("zip" in lower || "压缩包" in t) out += "zip"
    if ("pdf" in lower) out += "pdf"
    if ("照片" in t || "图片" in t) out += listOf("jpg", "jpeg", "png", "webp", "gif")
    if ("视频" in t) out += listOf("mp4", "mkv", "mov", "avi", "webm")
    if ("音频" in t || "音乐文件" in t) out += listOf("mp3", "flac", "wav", "m4a", "ogg")
    if ("文档" in t) out += listOf("doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "pdf")
    cachedRegexFileOfficeTools3.findAll(lower).forEach {
        out += it.groupValues[1] }
    return out
}

/* ===== 重命名 ===== */

private data class FoRenameSpec(val sourceText: String, val newName: String)

private fun foParseRename(t: String): FoRenameSpec? {
    val s = t.trim()
    val patterns = listOf(
        cachedRegexFileOfficeTools4,
        cachedRegexFileOfficeTools5,
        cachedRegexFileOfficeTools6)
    for (p in patterns) {
        val m = p.find(s) ?: continue
        val src = m.groupValues[1].trim()
        val newName = foCleanName(m.groupValues[2])
        if (src.isNotEmpty() && newName.isNotEmpty())
            return FoRenameSpec(src, newName)
    }
    return null
}

private fun foIsRenameRequest(t: String): Boolean {
    val s = t.trim()
    if (listOf("批量", "全部", "所有").any { it in s }) return false
    // Office 改字句（把报告.docx里的张三改成李四）不抢
    if (cachedRegexFileOfficeTools7
            .containsMatchIn(s) && listOf("里的", "里面", "中把", "中的")
            .any { it in s }) return false
    if (listOf("重命名", "改名为", "更名为").any { it in s })
        return foParseRename(s) != null
    // 「把 a.txt 改成 b.txt」：两边都带扩展名才算重命名
    return "改成" in s && foFileNamesIn(s).size >= 2 &&
        foParseRename(s) != null
}

private fun foRunRename(ctx: Context, t: String): ToolResult {
    val spec = foParseRename(t) ?: return ToolResult(false,
        "这样说：「把 报告.pdf 重命名为 总结.pdf」")
    // 源定位：路径/文件名优先；没带扩展名就按名字关键词在范围内找
    var loc = foLocateInText(spec.sourceText)
    if (loc is FoLocate.None && loc.name.isEmpty()) {
        var kw = spec.sourceText
        for (w in listOf("下载目录里的", "下载目录里", "下载目录", "文件",
            "文件夹", "目录里的", "里的", "把", "将"))
            kw = kw.replace(w, "")
        kw = kw.trim().trim('「', '」', '，', ',', ' ')
        if (kw.length >= 2) {
            val scope = foDirWordInText(t) ?: foStorageRoot()
            if (scope != null) {
                val hits = foScan(scope, emptySet(), kw, maxHits = 50)
                    .files.filter { foInsideStorage(it) }
                val exactBase = hits.filter {
                    it.name.substringBeforeLast('.') == kw || it.name == kw }
                loc = when {
                    exactBase.size == 1 -> FoLocate.Found(exactBase[0])
                    hits.size == 1 -> FoLocate.Found(hits[0])
                    hits.size > 1 -> FoLocate.Many(hits, kw)
                    else -> FoLocate.None(kw)
                }
            }
        }
    }
    if (loc !is FoLocate.Found) return ToolResult(false, foLocateMsg(loc))
    val src = loc.f
    val rel = foRelPath(src).trim('/')
    if (rel in foProtectedTopDirs)
        return ToolResult(false, "「$rel」是系统常用目录，不重命名，未执行")
    var newName = spec.newName
    // 新名没带扩展名、原文件有：自动补上原扩展名并明说
    val oldExt = src.name.substringAfterLast('.', "")
    var extNote = ""
    if (src.isFile && oldExt.isNotEmpty() &&
        !newName.substringAfterLast('.', "").let {
            it.length in 1..5 && it.all { c -> c.isLetterOrDigit() } &&
                '.' in newName }) {
        newName += "." + oldExt
        extNote = "（新名没写扩展名，已保留 ." + oldExt + "）"
    }
    foNameError(newName)?.let {
        return ToolResult(false, "新名字不行：$it，未重命名") }
    if (newName == src.name)
        return ToolResult(true, "已经叫「$newName」了，没改动")
    val dest = File(src.parentFile, newName)
    if (!foInsideStorage(dest))
        return ToolResult(false, "新位置不在手机存储内，不碰，未重命名")
    if (dest.exists())
        return ToolResult(false,
            "同目录已经有「$newName」了，不覆盖，未重命名。换个名字再说")
    val ok = AtomicFileStore.renameNoOverwrite(src, dest)
    if (!ok || !dest.exists() || src.exists())
        return ToolResult(false,
            "重命名失败，可能没权限，未改名（去设置→权限确认「文件访问」已开）")
    foScanMedia(ctx, src, dest)
    return ToolResult(true,
        "已重命名：" + foRelPath(dest) + extNote)
}

/* ===== 打开 / 分享文件 ===== */

private fun foMimeOf(f: File): String {
    val ext = f.name.substringAfterLast('.', "").lowercase()
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
    return when (ext) {
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "doc" -> "application/msword"
        "xls" -> "application/vnd.ms-excel"
        "ppt" -> "application/vnd.ms-powerpoint"
        "pdf" -> "application/pdf"
        "apk" -> "application/vnd.android.package-archive"
        "zip" -> "application/zip"
        "txt", "md", "log" -> "text/plain"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "mp4" -> "video/mp4"
        "mp3" -> "audio/mpeg"
        else -> "application/octet-stream"
    }
}

/** 分享副本文件名（纯逻辑，可单测）：时间戳前缀防撞，名字里的路径分隔符洗掉。 */
internal fun shareCopyName(original: String, stamp: Long): String {
    val clean = original.replace(cachedRegexFileOfficeTools8, "_")
        .trim().trim('.').take(120).ifBlank { "file" }
    return stamp.toString() + "-" + clean
}

/**
 * 给其他应用的 Uri（打开/分享/装 APK 共用）：文件已在
 * FileProvider 允许的 cache 子目录里就直达；手机存储里的
 * 文件流式复制一份到 cache/share/ 再共享副本——file_paths
 * 不再开整个外部存储，授权只覆盖这一份副本，别的路径
 * 顺不过去。有大小上限，旧副本超过一天顺手清。
 * 返回 (Uri, 是否副本)，超限/复制失败返回 null 明说。
 */
internal fun shareUriForFile(
    ctx: Context, f: File,
    maxBytes: Long = 300L * 1024 * 1024,
    deadlineMs: Long = 120_000
): Pair<Uri, Boolean>? {
    try {
        return FileProvider.getUriForFile(
            ctx, ctx.packageName + ".fileprovider", f) to false
    } catch (apErr: IllegalArgumentException) { AppLog.swallowed("FileOfficeTools", apErr);
        // 不在允许目录里（手机存储文件）：落到副本路线
    } catch (apErr: Exception) { AppLog.swallowed("FileOfficeTools", apErr);
        return null
    }
    if (f.length() > maxBytes) return null
    val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
    runCatching {
        val cutoff = System.currentTimeMillis() - 24 * 3600 * 1000L
        dir.listFiles()?.filter { it.lastModified() < cutoff }
            ?.forEach { it.delete() }
    }.onFailure { AppLog.swallowed("FileOfficeTools", it) }
    val copy = File(dir, shareCopyName(f.name,
        System.currentTimeMillis()))
    if (!foCopyFile(f, copy, limit = maxBytes,
            deadline = System.currentTimeMillis() + deadlineMs)) {
        copy.delete(); return null
    }
    return try {
        FileProvider.getUriForFile(
            ctx, ctx.packageName + ".fileprovider", copy) to true
    } catch (_: Exception) { copy.delete(); null }
}

private fun foUriFor(ctx: Context, f: File): Pair<Uri, Boolean>? =
    shareUriForFile(ctx, f)
private fun foIsOpenFileRequest(t: String): Boolean {
    val s = t.trim()
    if ("下载目录" in s && foFileNamesIn(s).isEmpty()) return false
    if (listOf("打开文件", "打开这个文件", "用其他应用打开", "打开文档")
            .any { it in s }) return true
    // 「打开 报告.pdf」带扩展名才算打开文件，不抢「打开微信」
    return s.startsWith("打开") && foFileNamesIn(s).isNotEmpty()
}

private fun foRunOpenFile(ctx: Context, t: String): ToolResult {
    val loc = foLocateInText(t)
    if (loc !is FoLocate.Found) return ToolResult(false, foLocateMsg(loc))
    val f = loc.f
    val (uri, copied) = foUriFor(ctx, f) ?: return ToolResult(false,
        "这个文件太大（" + foFmtSize(f.length()) +
            "），没法转交给其他应用打开，未打开。可以说「分享文件 " +
            f.name + "」试试")
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, foMimeOf(f))
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return try {
        ctx.startActivity(intent)
        // startActivity 不抛异常只证明交出去了，可能停在应用
        // 选择器或目标应用打开失败，不冒充已打开
        ToolResult(true, "已交给其他应用打开 " + foRelPath(f) +
            if (copied) "（经副本打开，原文件没动）" else "")
    } catch (_: android.content.ActivityNotFoundException) {
        ToolResult(false, "手机里没有能打开「" + f.name +
            "」的应用，未打开。装个能打开这种文件的应用，或说「分享文件 " +
            f.name + "」发出去")
    } catch (_: Exception) {
        ToolResult(false, "打开「" + f.name + "」失败，未打开")
    }
}

private fun foIsShareFileRequest(t: String): Boolean {
    val s = t.trim()
    if (listOf("分享文字", "分享这段").any { it in s }) return false
    if (listOf("分享文件", "把文件分享", "文件分享出去").any { it in s })
        return true
    return "分享" in s && foFileNamesIn(s).isNotEmpty()
}

private fun foRunShareFile(ctx: Context, t: String): ToolResult {
    val loc = foLocateInText(t)
    if (loc !is FoLocate.Found) return ToolResult(false, foLocateMsg(loc))
    val f = loc.f
    val (uri, copied) = foUriFor(ctx, f) ?: return ToolResult(false,
        "这个文件太大（" + foFmtSize(f.length()) +
            "），没法转交分享，未分享")
    val send = Intent(Intent.ACTION_SEND).apply {
        type = foMimeOf(f)
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, f.name)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return try {
        ctx.startActivity(Intent.createChooser(send, "分享 " + f.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_GRANT_READ_URI_PERMISSION))
        ToolResult(true, "已打开分享，选应用发送「" + f.name + "」" +
            if (copied) "（发的是副本，原文件没动）" else "")
    } catch (_: Exception) {
        ToolResult(false, "分享打不开，未分享")
    }
}

/* ===== 批量处理：批量改名 / 批量移动 / 批量复制 ===== */

private const val FO_BATCH_MAX = 200

private fun foIsBatchRequest(t: String): Boolean {
    val s = t.trim()
    if (listOf("批量", "全部", "所有").none { it in s }) return false
    return listOf("改名", "重命名", "移动", "移到", "复制", "拷贝")
        .any { it in s }
}

/** 批量范围：说了路径用路径，说了目录词用目录词，没说默认下载目录并明说。 */
private fun foBatchScope(t: String): Pair<File?, String> {
    for (p in foPathsInText(t)) {
        val f = foResolvePath(p, allowRoot = true)
        if (f != null && f.isDirectory) return f to foRelPath(f)
    }
    foDirWordInText(t)?.let { return it to foRelPath(it) }
    val dl = foDownloadDir()
    return dl to "下载目录（没说范围，默认这里）"
}

private fun foBatchTargets(
    t: String, scope: File
): Triple<List<File>, String, String> {
    var typeText = t
    for (w in listOf("下载目录", "文档目录", "图片目录", "视频目录", "音乐目录"))
        typeText = typeText.replace(w, "")
    val exts = foExtsForText(typeText)
    val kw = cachedRegexFileOfficeTools9.find(t)
        ?.groupValues?.get(1)?.trim().orEmpty()
    val recursive = listOf("包括子文件夹", "含子文件夹", "递归", "子目录里")
        .any { it in t }
    var scanError = ""
    val files = if (recursive) {
        val r = foScan(scope, exts, kw, maxHits = FO_BATCH_MAX + 1,
            timeoutMs = 15000, maxDepth = 4)
        if (!r.readable) scanError = "范围目录读不了，未执行"
        else if (r.truncated && r.files.size <= FO_BATCH_MAX)
            scanError = "文件太多没扫全，未执行。缩小范围再说" +
                "（只处理某一种类型、或名字带某个词的）"
        r.files
    } else {
        val children = scope.listFiles()
        if (children == null) scanError = "范围目录读不了，未执行"
        (children ?: emptyArray())
            .filter { it.isFile && !it.name.startsWith(".") }
            .filter { f ->
                (exts.isEmpty() ||
                    f.name.substringAfterLast('.', "").lowercase() in exts) &&
                    (kw.isEmpty() || kw.lowercase() in f.name.lowercase())
            }
    }.filter { foInsideStorage(it) }
        .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
    val desc = buildString {
        if (exts.isNotEmpty()) append(exts.joinToString("/")).append(" 文件")
        else append("文件")
        if (kw.isNotEmpty()) append("（名字带「").append(kw).append("」）")
        if (!recursive) append("（只处理这一层，不含子文件夹）")
    }
    return Triple(files, desc, scanError)
}

private fun foRunBatch(ctx: Context, t: String): ToolResult {
    val root = foStorageRoot()
    if (root == null || !root.canRead()) return ToolResult(false,
        "读不了手机存储：去设置→权限开「文件访问」再试，未执行")
    val op = when {
        listOf("改名", "重命名").any { it in t } -> "rename"
        listOf("移动", "移到").any { it in t } -> "move"
        listOf("复制", "拷贝").any { it in t } -> "copy"
        else -> return ToolResult(false,
            "这样说：「批量把下载目录里所有 jpg 改名为 照片-序号」" +
                "「把下载目录里所有 apk 批量移动到文档目录」")
    }
    val verbAt = listOf("移动", "移到", "复制", "拷贝", "改名", "重命名")
        .map { t.indexOf(it) }.filter { it > 0 }.minOrNull() ?: t.length
    val (scope, scopeLabel) = foBatchScope(t.substring(0, verbAt))
    if (scope == null || !scope.isDirectory || !scope.canRead())
        return ToolResult(false,
            "范围目录读不了：去设置→权限开「文件访问」再试，未执行")
    val (targets, desc, scanError) = foBatchTargets(t, scope)
    if (scanError.isNotEmpty()) return ToolResult(false, scanError)
    if (targets.isEmpty()) return ToolResult(true,
        scopeLabel + "里没有符合的" + desc + "，没什么可处理的")
    if (targets.size > FO_BATCH_MAX) return ToolResult(false,
        "符合的" + desc + "有 " + targets.size + " 个，超过一次 " +
            FO_BATCH_MAX + " 个的上限，未执行。缩小范围再说" +
            "（如只处理某一种类型、或名字带某个词的）")
    val deadline = System.currentTimeMillis() + 120_000
    return when (op) {
        "rename" -> foBatchRename(ctx, t, targets, scopeLabel, desc, deadline)
        else -> foBatchMoveCopy(ctx, t, targets, scope, scopeLabel, desc,
            move = op == "move", deadline)
    }
}

private fun foBatchRename(
    ctx: Context, t: String, targets: List<File>,
    scopeLabel: String, desc: String, deadline: Long
): ToolResult {
    // 模式一：文件名里的「旧」替换成「新」
    val replaceM = cachedRegexFileOfficeTools10
        .find(t) ?: cachedRegexFileOfficeTools11.find(t)
    // 模式二：前缀 + 序号
    var prefix = ""
    if (replaceM == null) {
        val pm = cachedRegexFileOfficeTools12
            .find(t.trim().removeSuffix("谢谢").removeSuffix("吧").trim())
        prefix = foCleanName(pm?.groupValues?.get(1).orEmpty())
            .removeSuffix("-序号").removeSuffix("序号")
            .removeSuffix("-编号").removeSuffix("编号").trim()
        if (prefix.isEmpty()) return ToolResult(false,
            "说清改成什么样，如「批量把下载目录里所有 jpg 改名为 照片-序号」" +
                "或「批量把文件名里的「旧」替换成「新」」，未执行")
        foNameError(prefix)?.let {
            return ToolResult(false, "前缀不行：$it，未执行") }
    }
    val oldWord = replaceM?.groupValues?.get(1).orEmpty()
    val newWord = replaceM?.groupValues?.get(2).orEmpty()
    // 先算好全部新名，撞名（与现有文件或彼此）整批不执行
    val plan = mutableListOf<Pair<File, File>>()
    val used = mutableSetOf<String>()
    var skipped = 0
    targets.forEachIndexed { i, f ->
        val ext = f.name.substringAfterLast('.', "")
        val newName = if (replaceM != null) {
            if (oldWord !in f.name) { skipped++; return@forEachIndexed }
            f.name.replace(oldWord, newWord)
        } else {
            prefix + "-" + String.format(Locale.CHINA, "%03d", i + 1) +
                if (ext.isNotEmpty()) "." + ext else ""
        }
        if (foNameError(newName) != null) { skipped++; return@forEachIndexed }
        if (!used.add((f.parentFile?.absolutePath ?: "") + "/" +
                newName.lowercase())) { skipped++; return@forEachIndexed }
        plan += f to File(f.parentFile, newName)
    }
    if (plan.isEmpty()) return ToolResult(skipped == 0,
        scopeLabel + "里的" + desc + "没有需要改名的，没改动" +
            if (skipped > 0) "（跳过 " + skipped + " 个，名字不合要求）"
            else "")
    val sourcePaths = plan.map { it.first.absolutePath }.toSet()
    val clash = plan.filter { it.second.exists() &&
        it.second.absolutePath !in sourcePaths }
    if (clash.isNotEmpty()) return ToolResult(false,
        "新名字和已有文件撞了（如「" + clash[0].second.name +
            "」已存在），整批未执行，换个前缀再说")
    // 两阶段改名：先全挪到临时名，再落最终名，防彼此互撞
    val stamp = System.currentTimeMillis()
    val staged = mutableListOf<Pair<File, File>>() // 临时文件 to 最终文件
    val failed = mutableListOf<String>()
    for ((index, pair) in plan.withIndex()) {
        if (Stop.shouldAbort() || System.currentTimeMillis() > deadline) {
            failed += "已停止/超时，剩下的没处理"; break
        }
        ToolProgress.report("批量改名 " + (index + 1) + "/" + plan.size)
        val tmp = File(pair.first.parentFile,
            ".ap2batch-" + stamp + "-" + index + ".tmp")
        if (AtomicFileStore.renameNoOverwrite(pair.first, tmp))
            staged += tmp to pair.second
        else failed += pair.first.name + "（改不了，可能没权限）"
    }
    var done = 0
    val doneLines = mutableListOf<String>()
    val originals = plan.associate { it.second to it.first }
    for ((tmp, dest) in staged) {
        if (AtomicFileStore.renameNoOverwrite(tmp, dest) &&
            dest.exists()) {
            done++
            if (doneLines.size < 15)
                doneLines += (originals[dest]?.name ?: "?") + " → " + dest.name
            foScanMedia(ctx, dest)
        } else {
            // 落名失败：尽量把临时名改回原名，别把文件留在临时名上
            val orig = originals[dest]
            val back = orig != null &&
                AtomicFileStore.renameNoOverwrite(tmp, orig)
            failed += dest.name + if (back) "（没改成，已恢复原名）"
                else "（没改成，文件在临时名 " + tmp.name + "，手动改回）"
        }
    }
    // 部分失败不算成功：ok 只给全成，模型汇总才不会吞掉失败
    return ToolResult(done > 0 && failed.isEmpty() && skipped == 0,
        (if (done > 0) "已批量改名 " + done + " 个（" + scopeLabel +
            "里的" + desc + "，按修改时间编号）：\n" +
            doneLines.joinToString("\n") +
            if (done > doneLines.size) "\n…还有 " +
                (done - doneLines.size) + " 个" else ""
        else "一个都没改成") +
            (if (skipped > 0) "\n跳过 " + skipped + " 个（名字不合要求）"
            else "") +
            if (failed.isNotEmpty()) "\n失败 " + failed.size + " 个：" +
                failed.take(8).joinToString("；") else "")
}

private fun foBatchMoveCopy(
    ctx: Context, t: String, targets: List<File>, scope: File,
    scopeLabel: String, desc: String, move: Boolean, deadline: Long
): ToolResult {
    val verb = if (move) "移动" else "复制"
    // 目标目录：到/至 后面的路径或目录词
    val afterTo = t.substringAfterLast("到", "").ifEmpty {
        t.substringAfterLast("至", "") }
    var destDir: File? = null
    for (p in foPathsInText(afterTo)) {
        val f = foResolvePath(p, allowRoot = true)
        if (f != null) { destDir = f; break }
    }
    if (destDir == null) destDir = foDirWordInText(afterTo)
    if (destDir == null) return ToolResult(false,
        "说清批量" + verb + "到哪，如「把下载目录里所有 apk 批量" + verb +
            "到文档目录」，未执行")
    if (!foInsideStorage(destDir) && destDir != foStorageRoot())
        return ToolResult(false, "目标不在手机存储内，不碰，未执行")
    if (runCatching { destDir.canonicalFile }.getOrNull() ==
        runCatching { scope.canonicalFile }.getOrNull())
        return ToolResult(false, "目标就是来源目录，没什么可" + verb + "的")
    if (!destDir.exists() && !destDir.mkdirs())
        return ToolResult(false,
            "目标目录建不了 " + foRelPath(destDir) + "，检查文件访问权限，未执行")
    var done = 0
    var bytes = 0L
    val failed = mutableListOf<String>()
    for ((index, src) in targets.withIndex()) {
        if (Stop.shouldAbort() || System.currentTimeMillis() > deadline) {
            failed += "已停止/超时，剩下的 " + (targets.size - index) +
                " 个没处理"; break
        }
        ToolProgress.report("批量" + verb + " " + (index + 1) + "/" +
            targets.size + "：" + src.name)
        // 同名自动加 (1)(2)，不覆盖
        var dest = File(destDir, src.name)
        if (dest.exists()) {
            val base = src.name.substringBeforeLast('.', src.name)
            val ext = src.name.substringAfterLast('.', "")
            var i = 1
            while (dest.exists()) {
                dest = File(destDir, base + "(" + i + ")" +
                    if (ext.isNotEmpty()) "." + ext else ""); i++
            }
        }
        val size = src.length()
        val ok = if (move &&
                AtomicFileStore.renameNoOverwrite(src, dest) &&
                dest.exists() && !src.exists()) true
            else if (foCopyFile(src, dest, deadline = deadline)) {
                if (!move) true
                else if (runCatching { src.delete() }.getOrDefault(false) &&
                    !src.exists()) true
                else { failed += src.name + "（已复制过去但源删不掉，两处都有）"
                    done++; bytes += size; foScanMedia(ctx, dest); continue }
            } else { dest.delete(); false }
        if (ok) { done++; bytes += size; foScanMedia(ctx, src, dest) }
        else failed += src.name + "（" + verb + "失败，可能没权限）"
    }
    return ToolResult(done > 0 && failed.isEmpty(),
        (if (done > 0) "已批量" + verb + " " + done + " 个" + desc +
            "（" + foFmtSize(bytes) + "）到 " + foRelPath(destDir)
        else "一个都没" + verb + "成") +
            if (failed.isNotEmpty()) "；失败 " + failed.size + " 个：" +
                failed.take(8).joinToString("；") else "")
}

/* ===== Office 改字核心（docx/xlsx/pptx 都是 zip + XML） ===== */

internal fun foEscapeXml(s: String): String = s
    .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\r", "&#xD;")

internal data class FoReplaceStat(
    val count: Int, val firstContext: String)

/**
 * 在 XML 的文字单元里做替换：单元 = 段落（docx w:p / pptx a:p）或
 * 共享字符串（xlsx si / inlineStr 的 is）。一句话常被拆进多个文字节点
 * （如「张」「三」两个 w:t），逐节点替换会漏；这里按单元拼全文匹配，
 * 命中后把替换后的全文写回第一个节点、其余节点清空
 * （该段落内各小段的单独格式会合并成第一段的格式，内容不丢）。
 * 没命中的单元原样保留，不动一个字节。
 */
internal fun foReplaceInUnits(
    xml: String, unitTag: String, textTag: String,
    old: String, new: String
): Pair<String, FoReplaceStat> {
    if (old.isEmpty()) return xml to FoReplaceStat(0, "")
    val unitRe = Regex("<" + unitTag + "(?:\\s[^>]*)?>.*?</" + unitTag + ">",
        RegexOption.DOT_MATCHES_ALL)
    val textRe = Regex("(<" + textTag + "(?:\\s[^>]*)?>)(.*?)(</" +
        textTag + ">)", RegexOption.DOT_MATCHES_ALL)
    var count = 0
    var context = ""
    fun occurrences(hay: String): Int {
        var n = 0; var i = hay.indexOf(old)
        while (i >= 0) { n++; i = hay.indexOf(old, i + old.length) }
        return n
    }
    val out = unitRe.replace(xml) { m ->
        val unit = m.value
        val nodes = textRe.findAll(unit).toList()
        if (nodes.isEmpty()) return@replace unit
        val plain = nodes.joinToString("") {
            FileTextExtractor.unescapeXml(it.groupValues[2]) }
        val hits = occurrences(plain)
        if (hits == 0) return@replace unit
        count += hits
        if (context.isEmpty()) {
            val at = plain.indexOf(old)
            val from = maxOf(0, at - 18)
            val to = minOf(plain.length, at + old.length + 18)
            context = (if (from > 0) "…" else "") +
                plain.substring(from, to).replace("\n", " ") +
                if (to < plain.length) "…" else ""
        }
        val replaced = plain.replace(old, new)
        var first = true
        textRe.replace(unit) { n ->
            if (first) {
                first = false
                var open = n.groupValues[1]
                // 首尾空格要保住就得声明 xml:space
                if ((replaced.startsWith(" ") || replaced.endsWith(" ")) &&
                    "xml:space" !in open)
                    open = open.removeSuffix(">") +
                        " xml:space=\"preserve\">"
                open + foEscapeXml(replaced) + n.groupValues[3]
            } else n.groupValues[1] + n.groupValues[3]
        }
    }
    if (count > 0) return out to FoReplaceStat(count, context)
    // 单元正则没罩住的（如文本框里的嵌套段落）：退到逐文字节点替换
    var nodeCount = 0
    val nodeOut = textRe.replace(xml) { n ->
        val plain = FileTextExtractor.unescapeXml(n.groupValues[2])
        val hits = occurrences(plain)
        if (hits == 0) n.value
        else {
            nodeCount += hits
            if (context.isEmpty()) context = plain.take(60)
            n.groupValues[1] + foEscapeXml(plain.replace(old, new)) +
                n.groupValues[3]
        }
    }
    return nodeOut to FoReplaceStat(nodeCount, context)
}

/** docx 文末追加段落：插在 sectPr（页面设置）之前，没有就插 </w:body> 前。 */
internal fun foAppendDocxXml(xml: String, text: String): String {
    val paras = text.lines().filter { it.isNotEmpty() }
        .joinToString("") { line ->
            "<w:p><w:r><w:t xml:space=\"preserve\">" +
                foEscapeXml(line) + "</w:t></w:r></w:p>" }
    if (paras.isEmpty()) throw FoException("追加内容是空的")
    val bodyEnd = xml.lastIndexOf("</w:body>")
    if (bodyEnd < 0) throw FoException("这个 docx 结构不完整（找不到正文结尾），未修改")
    val sect = xml.lastIndexOf("<w:sectPr", bodyEnd)
    val lastParaEnd = xml.lastIndexOf("</w:p>", bodyEnd)
    val at = if (sect > lastParaEnd) sect else bodyEnd
    return xml.substring(0, at) + paras + xml.substring(at)
}

/** pptx 在一页的最后一个文本框末尾追加段落。 */
internal fun foAppendPptxSlideXml(xml: String, text: String): String {
    val paras = text.lines().filter { it.isNotEmpty() }
        .joinToString("") { line ->
            "<a:p><a:r><a:t>" + foEscapeXml(line) + "</a:t></a:r></a:p>" }
    if (paras.isEmpty()) throw FoException("追加内容是空的")
    // 幻灯片文本框是 p:txBody（段落才是 a:p），少数生成器用 a:txBody
    val at = maxOf(xml.lastIndexOf("</p:txBody>"),
        xml.lastIndexOf("</a:txBody>"))
    if (at < 0) throw FoException(
        "最后一页没有可追加的文本框，未修改。可以先替换已有文字")
    return xml.substring(0, at) + paras + xml.substring(at)
}

/** xlsx 在一张表末尾追加一行（inlineStr，不动共享字符串表）。 */
internal fun foAppendXlsxSheetXml(xml: String, text: String): String {
    val lines = text.lines().filter { it.isNotEmpty() }
    if (lines.isEmpty()) throw FoException("追加内容是空的")
    val maxRow = cachedRegexFileOfficeTools13.findAll(xml)
        .mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0
    val rows = lines.mapIndexed { i, line ->
        val r = maxRow + 1 + i
        "<row r=\"" + r + "\"><c r=\"A" + r +
            "\" t=\"inlineStr\"><is><t xml:space=\"preserve\">" +
            foEscapeXml(line) + "</t></is></c></row>"
    }.joinToString("")
    return when {
        "</sheetData>" in xml ->
            xml.replaceFirst("</sheetData>", rows + "</sheetData>")
        "<sheetData/>" in xml ->
            xml.replaceFirst("<sheetData/>", "<sheetData>" + rows + "</sheetData>")
        else -> throw FoException("这个 xlsx 表结构不完整（找不到数据区），未修改")
    }
}

/** 读 zip 里一个小 XML 条目（限 4MB），读不到返回 null。 */
private fun foReadZipEntryText(zip: ZipFile, name: String): String? {
    val e = zip.getEntry(name) ?: return null
    if (e.size > 4 * 1024 * 1024) return null
    return runCatching {
        zip.getInputStream(e).use { input ->
            val out = ByteArrayOutputStream()
            if (foStreamCopy(input, out, limit = 4 * 1024 * 1024) < 0) null
            else String(out.toByteArray(), Charsets.UTF_8)
        }
    }.getOrNull()
}

/** rels 文件里 Id → Target 映射。 */
private fun foRelsMap(zip: ZipFile, relsName: String): Map<String, String> {
    val xml = foReadZipEntryText(zip, relsName) ?: return emptyMap()
    return cachedRegexFileOfficeTools14.findAll(xml).mapNotNull { m ->
        val id = cachedRegexFileOfficeTools15.find(m.value)
            ?.groupValues?.get(1) ?: return@mapNotNull null
        val target = cachedRegexFileOfficeTools16.find(m.value)
            ?.groupValues?.get(1) ?: return@mapNotNull null
        id to target
    }.toMap()
}

/** 追加目标部件：docx 正文 / xlsx 第一张表 / pptx 最后一页。 */
private fun foAppendPart(zip: ZipFile, ext: String): String? = when (ext) {
    "docx" -> "word/document.xml".takeIf { zip.getEntry(it) != null }
    "xlsx" -> {
        var part: String? = null
        val wb = foReadZipEntryText(zip, "xl/workbook.xml")
        val rid = wb?.let {
            cachedRegexFileOfficeTools17.find(it)
                ?.groupValues?.get(1) }
        if (rid != null) {
            val target = foRelsMap(zip, "xl/_rels/workbook.xml.rels")[rid]
            if (target != null) {
                val normalized = if (target.startsWith("/"))
                    target.removePrefix("/") else "xl/" + target
                if (zip.getEntry(normalized) != null) part = normalized
            }
        }
        part ?: zip.entries().toList()
            .map { it.name }
            .filter { cachedRegexFileOfficeTools18.matches(it) }
            .sorted().firstOrNull()
    }
    "pptx" -> {
        var part: String? = null
        val pres = foReadZipEntryText(zip, "ppt/presentation.xml")
        val rids = pres?.let {
            cachedRegexFileOfficeTools19.findAll(it)
                .map { m -> m.groupValues[1] }.toList() } ?: emptyList()
        val rels = foRelsMap(zip, "ppt/_rels/presentation.xml.rels")
        val last = rids.lastOrNull()?.let { rels[it] }
        if (last != null) {
            val normalized = if (last.startsWith("/"))
                last.removePrefix("/") else "ppt/" + last
            if (zip.getEntry(normalized) != null) part = normalized
        }
        part ?: zip.entries().toList()
            .map { it.name }
            .filter { cachedRegexFileOfficeTools20.matches(it) }
            .maxByOrNull {
                cachedRegexFileOfficeTools21.find(it)?.groupValues?.get(1)
                    ?.toIntOrNull() ?: 0 }
    }
    else -> null
}

/** 替换要扫的部件与对应的单元/文字标签。 */
private fun foReplacePartKind(ext: String, entry: String): Pair<String, String>? =
    when (ext) {
        "docx" -> if (entry == "word/document.xml" ||
            cachedRegexFileOfficeTools22.matches(entry) ||
            entry == "word/footnotes.xml" || entry == "word/comments.xml")
            "w:p" to "w:t" else null
        "xlsx" -> when {
            entry == "xl/sharedStrings.xml" -> "si" to "t"
            cachedRegexFileOfficeTools18.matches(entry) ->
                "is" to "t"
            else -> null
        }
        "pptx" -> if (cachedRegexFileOfficeTools20.matches(entry) ||
            cachedRegexFileOfficeTools23.matches(entry))
            "a:p" to "a:t" else null
        else -> null
    }

/**
 * 重写 zip 到临时文件：要改的部件载入内存改 XML，其余条目流式原样复制
 * （保留顺序、时间戳和 STORED/DEFLATED 方式，zip 注释也保留）。
 * 限条目数/单部件大小/解压总量，防压缩炸弹；超时或用户停止抛 FoException。
 */
internal fun foRewriteZip(
    src: File, tmp: File, deadline: Long,
    editPart: (String) -> Boolean,
    edit: (String, ByteArray) -> ByteArray
): Int {
    val zip = try { ZipFile(src) } catch (_: Exception) {
        throw FoException("这个文件打不开（可能已损坏或不是真 Office 文件），未修改") }
    zip.use {
        val entries = it.entries().toList()
        // 重名条目拒绝改：getEntry/阅读器取哪份不确定，
        // 改完可能正文是另一份，宁可明说未改
        if (entries.map { e -> e.name.lowercase() }.distinct().size !=
            entries.size)
            throw FoException("文件内部有重名部件，结构异常，未修改")
        if (entries.size > 3000)
            throw FoException("文件内部条目太多（" + entries.size + " 个），未修改")
        var totalOut = 0L
        FileOutputStream(tmp).use { fos ->
            ZipOutputStream(fos).use { zos ->
                it.comment?.let { c -> runCatching { zos.setComment(c) } }
                for (entry in entries) {
                    if (Stop.shouldAbort())
                        throw FoException("已停止，未修改")
                    if (System.currentTimeMillis() > deadline)
                        throw FoException("处理超时，未修改")
                    val out = ZipEntry(entry.name)
                    out.time = entry.time
                    when {
                        entry.isDirectory -> {
                            out.method = ZipEntry.STORED
                            out.size = 0; out.crc = 0
                            zos.putNextEntry(out); zos.closeEntry()
                        }
                        editPart(entry.name) -> {
                            if (entry.size > 16 * 1024 * 1024)
                                throw FoException("文件内部正文太大，未修改")
                            val raw = it.getInputStream(entry).use { input ->
                                val buf = ByteArrayOutputStream()
                                if (foStreamCopy(input, buf,
                                        limit = 16 * 1024 * 1024,
                                        deadline = deadline) < 0)
                                    throw FoException("读取文件正文失败，未修改")
                                buf.toByteArray()
                            }
                            val edited = edit(entry.name, raw)
                            totalOut += edited.size
                            if (totalOut > 512L * 1024 * 1024)
                                throw FoException("文件解压后太大，未修改")
                            out.method = ZipEntry.DEFLATED
                            zos.putNextEntry(out)
                            zos.write(edited)
                            zos.closeEntry()
                        }
                        else -> {
                            if (entry.method == ZipEntry.STORED) {
                                out.method = ZipEntry.STORED
                                out.size = entry.size
                                out.crc = entry.crc
                            } else out.method = ZipEntry.DEFLATED
                            zos.putNextEntry(out)
                            val copied = it.getInputStream(entry).use { input ->
                                foStreamCopy(input, zos,
                                    limit = 512L * 1024 * 1024 - totalOut,
                                    deadline = deadline) }
                            if (copied < 0)
                                throw FoException("复制文件内容失败，未修改")
                            totalOut += copied
                            zos.closeEntry()
                        }
                    }
                }
            }
            runCatching { fos.fd.sync() }.onFailure { AppLog.swallowed("FileOfficeTools", it) }
        }
        return entries.size
    }
}

/**
 * 校验重写后的 zip：逐条读完验 CRC，未改条目与源文件
 * 大小/CRC 必须一致，改过的条目能完整读出。以前只数条目数，
 * 条目内容损坏/被截断也报改成功。
 */
internal fun foVerifyZip(
    src: File, tmp: File, changedParts: Set<String>
): Boolean = runCatching {
    ZipFile(src).use { srcZip ->
        ZipFile(tmp).use { tmpZip ->
            val srcEntries = srcZip.entries().toList()
            val tmpEntries = tmpZip.entries().toList()
            if (srcEntries.size != tmpEntries.size) return@runCatching false
            for ((se, te) in srcEntries.zip(tmpEntries)) {
                if (se.name != te.name) return@runCatching false
                if (te.isDirectory) continue
                // 逐条读完：CRC 对不上 ZipFile 会抛错
                var total = 0L
                tmpZip.getInputStream(te).use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > 512L * 1024 * 1024)
                            return@runCatching false
                    }
                }
                if (te.size >= 0 && total != te.size)
                    return@runCatching false
                if (se.name !in changedParts &&
                    (se.size != te.size || se.crc != te.crc))
                    return@runCatching false
            }
            true
        }
    }
}.getOrDefault(false)

/** Office 数字签名检测：_xmlsignatures 部件在就是签过名，
 *  改文字会让签名失效，结果里必须明说。 */
internal fun foHasOfficeSignature(f: File): Boolean = runCatching {
    ZipFile(f).use { zip ->
        zip.entries().toList().any { e ->
            val n = e.name.lowercase()
            n.startsWith("_xmlsignatures/") ||
                n.contains("/_xmlsignatures/") ||
                n == "meta-inf/signature.xml"
        }
    }
}.getOrDefault(false)

/* ===== Office 改字工具 ===== */

private val foOfficeExts = setOf("docx", "xlsx", "pptx")
private val foOldOfficeExts = setOf("doc", "xls", "ppt")

private fun foIsOfficeEditRequest(t: String): Boolean {
    val s = t.trim()
    if (listOf("重命名", "改名为", "批量").any { it in s }) return false
    val hasOffice = cachedRegexFileOfficeTools24.containsMatchIn(s)
    if (!hasOffice) return false
    return listOf("替换", "换成", "改成", "改为", "追加", "末尾加",
        "后面加", "加上", "添加一段", "添加一行", "改文字", "改文档")
        .any { it in s }
}


/** 追加内容：取触发词之后第一个冒号后面的部分（内容里的时间 12:30 不能截断）。 */
private fun foContentAfterColon(t: String, triggers: List<String>): String {
    val at = triggers.map { t.indexOf(it) }.filter { it >= 0 }.minOrNull()
        ?: return ""
    val rest = t.substring(at)
    val colon = listOf(rest.indexOf('：'), rest.indexOf(':'))
        .filter { it >= 0 }.minOrNull() ?: return ""
    return rest.substring(colon + 1)
}

private data class FoOfficeOp(
    val replaceOld: String?, val replaceNew: String?, val appendText: String?,
    val appendOriginalLength: Int = 0)

private fun foParseOfficeOp(t: String, fileName: String): FoOfficeOp? {
    val s = t.trim()
    val isAppend = listOf("追加", "末尾加", "后面加", "文末加")
        .any { it in s } ||
        (listOf("加上", "添加").any { it in s } &&
            listOf("替换", "换成", "改成").none { it in s })
    if (isAppend) {
        // 内容在冒号后最可靠；没有冒号就取触发词之后的部分
        var content = foContentAfterColon(s,
            listOf("追加", "末尾加", "后面加", "文末加", "加上", "添加"))
        if (content.isBlank()) {
            val m = cachedRegexFileOfficeTools25.find(s)
            content = m?.groupValues?.get(1).orEmpty()
        }
        content = content.trim().trim('「', '」')
        // 内容里若还带着文件名，说明没解析对
        if (content.isBlank() || content == fileName) return null
        return FoOfficeOp(null, null, content.take(20000), content.length)
    }
    // 替换：带引号最可靠「旧」替换成「新」
    val quoted = cachedRegexFileOfficeTools26.findAll(s).map { it.groupValues[1] }
        .toList()
    if (quoted.size >= 2 && listOf("替换", "换成", "改成", "改为")
            .any { it in s })
        return FoOfficeOp(quoted[0], quoted[1], null)
    val patterns = listOf(
        cachedRegexFileOfficeTools27,
        cachedRegexFileOfficeTools28,
        cachedRegexFileOfficeTools29)
    for (p in patterns) {
        val m = p.find(s) ?: continue
        var old = m.groupValues[1].trim().trim('「', '」', '"', '\'', ' ')
        var new = m.groupValues[2].trim().trim('「', '」', '"', '\'', ' ')
            .trimEnd('。', '！', '吧')
        // 旧词里混进文件名（如「报告.docx里的张三」没被第一条罩住）时剥掉
        if (fileName.isNotEmpty() && old.startsWith(fileName))
            old = old.removePrefix(fileName)
                .removePrefix("里的").removePrefix("里").trim()
        if (old.isNotEmpty() && old != fileName && new.isNotEmpty() &&
            old.length <= 500 && new.length <= 2000)
            return FoOfficeOp(old, new, null)
    }
    return null
}

private fun foRunOfficeEdit(ctx: Context, t: String): ToolResult {
    // 旧格式明说边界
    val oldFmt = foFileNamesIn(t).firstOrNull {
        it.substringAfterLast('.', "").lowercase() in foOldOfficeExts }
    val loc = foLocateInText(t, foOfficeExts)
    if (loc !is FoLocate.Found) {
        if (oldFmt != null) return ToolResult(false,
            "「" + oldFmt + "」是旧版 Office 格式（.doc/.xls/.ppt），" +
                "不能直接改文字，未修改。用 WPS/Office 另存为 " +
                oldFmt.substringAfterLast('.') + "x 后再说")
        return ToolResult(false, foLocateMsg(loc, "文档") +
            "。这样说：「把 报告.docx 里的「张三」替换成「李四」」")
    }
    val f = loc.f
    val ext = f.name.substringAfterLast('.', "").lowercase()
    if (f.length() > 100L * 1024 * 1024)
        return ToolResult(false, "文件太大（" + foFmtSize(f.length()) +
            "），超过 100MB 不直接改，未修改")
    val op = foParseOfficeOp(t, f.name) ?: return ToolResult(false,
        "没听清改什么，未修改。这样说：「把 " + f.name +
            " 里的「旧文字」替换成「新文字」」或「给 " + f.name +
            " 追加一段：要加的内容」")
    val deadline = System.currentTimeMillis() + 60_000
    val srcFp = foFingerprint(f) ?: return ToolResult(false,
        "读取「" + f.name + "」失败，未修改")
    val signed = foHasOfficeSignature(f)
    val tmp = File(f.parentFile,
        "." + f.name + ".ap2tmp-" + System.currentTimeMillis())
    var replacements = 0
    var context = ""
    val changedParts = mutableListOf<String>()
    try {
        ToolProgress.report("正在改 " + f.name + " …")
        val appendPart = if (op.appendText != null) {
            val part = ZipFile(f).use { foAppendPart(it, ext) }
                ?: throw FoException(
                    "这个文件里找不到可追加的位置（结构不完整），未修改")
            part
        } else null
        val entries = foRewriteZip(f, tmp, deadline,
            editPart = { name ->
                if (appendPart != null) name == appendPart
                else foReplacePartKind(ext, name) != null
            },
            edit = { name, raw ->
                val xml = String(raw, Charsets.UTF_8)
                val edited = if (op.appendText != null) {
                    when (ext) {
                        "docx" -> foAppendDocxXml(xml, op.appendText)
                        "xlsx" -> foAppendXlsxSheetXml(xml, op.appendText)
                        else -> foAppendPptxSlideXml(xml, op.appendText)
                    }
                } else {
                    val (unit, tag) = foReplacePartKind(ext, name)
                        ?: return@foRewriteZip raw
                    val (out, stat) = foReplaceInUnits(
                        xml, unit, tag, op.replaceOld!!, op.replaceNew!!)
                    if (stat.count > 0) {
                        replacements += stat.count
                        if (context.isEmpty()) context = stat.firstContext
                        changedParts += name
                    }
                    out
                }
                edited.toByteArray(Charsets.UTF_8)
            })
        if (op.appendText == null && replacements == 0) {
            tmp.delete()
            return ToolResult(false, "「" + f.name + "」里没找到「" +
                op.replaceOld + "」，未修改（可能文字被拆开或写法不同，" +
                "照原文一字不差再说一次）")
        }
        val changedSet = if (appendPart != null) setOf(appendPart)
            else changedParts.toSet()
        if (!foVerifyZip(f, tmp, changedSet)) {
            tmp.delete()
            return ToolResult(false, "改完逐条校验没通过，原文件没动，未修改")
        }
        // 源文件复查：改的过程中被别的软件改过就中止，
        // 不拿基于旧内容的结果盖掉新版本
        if (!foUnchanged(f, srcFp)) {
            tmp.delete()
            return ToolResult(false,
                "「" + f.name + "」在修改期间被改过，未修改，请再说一次")
        }
        // 先备份再换入：备份失败就不改，绝不裸改；
        // 备份内容也要和源指纹一致才算备份对了版本
        val bak = foMakeBackup(f, "office") ?: run {
            tmp.delete()
            return ToolResult(false, "备份原文件失败，为安全起见未修改")
        }
        if (!foUnchanged(bak, srcFp) || !foUnchanged(f, srcFp)) {
            tmp.delete()
            return ToolResult(false,
                "「" + f.name + "」在修改期间被改过，未修改，请再说一次")
        }
        if (!foAtomicReplace(tmp, f)) {
            tmp.delete()
            return ToolResult(false,
                "新文件换入失败，原文件没动，未修改（备份在 " +
                    foRelPath(bak) + "）")
        }
        foScanMedia(ctx, f)
        val summary = if (op.appendText != null) {
            val where = when (ext) {
                "docx" -> "文末"
                "xlsx" -> "第一张表末尾新行"
                else -> "最后一页"
            }
            "已给「" + f.name + "」" + where + "追加：" +
                op.appendText.take(100) +
                (if (op.appendText.length > 100) "…" else "") +
                if (op.appendOriginalLength > op.appendText.length)
                    "\n注意：追加内容共 " + op.appendOriginalLength +
                        " 字，只追加了前 " + op.appendText.length +
                        " 字，其余未追加，分几次再说"
                else ""
        } else {
            "已改「" + f.name + "」：把「" + op.replaceOld + "」替换成「" +
                op.replaceNew + "」，共 " + replacements + " 处" +
                if (context.isNotEmpty()) "\n原文附近：" + context else ""
        }
        foLogChange(f, summary.replace("\n", " ") +
            "；备份 " + bak.name)
        return ToolResult(true, summary +
            (if (signed)
                "\n注意：原文件带数字签名，修改后签名已失效，" +
                    "需要重新签名；撤销恢复可回到签名版。"
            else "") +
            "\n原文件已备份到 " + foRelPath(bak) +
            "，说「撤销上次修改 " + f.name + "」可恢复")
    } catch (e: FoException) {
        tmp.delete()
        return ToolResult(false,
            ErrorText.userMessage(e.message, "修改失败，未修改"))
    } catch (_: Exception) {
        tmp.delete()
        return ToolResult(false,
            "修改「" + f.name + "」失败，原文件没动，未修改")
    }
}

/* ===== 撤销 / 查看修改记录 ===== */

private fun foIsOfficeUndoRequest(t: String): Boolean {
    val s = t.trim()
    val hasFile = foFileNamesIn(s).isNotEmpty() ||
        listOf("文档", "文件").any { it in s }
    if (!hasFile) return false
    return listOf("撤销上次修改", "撤销修改", "恢复备份", "还原备份",
        "查看修改记录", "修改记录", "改动记录").any { it in s }
}

private fun foRunOfficeUndo(ctx: Context, t: String): ToolResult {
    val loc = foLocateInText(t)
    if (loc !is FoLocate.Found) return ToolResult(false, foLocateMsg(loc))
    val f = loc.f
    val dir = foBackupDir(f)
    if ("记录" in t) {
        val log = File(dir, "变更记录.txt")
        if (!log.isFile) return ToolResult(true,
            "「" + f.name + "」还没有修改记录（Aperio 改过才会记）")
        val lines = runCatching {
            log.readLines(Charsets.UTF_8)
                .filter { f.name in it }.takeLast(20)
        }.getOrDefault(emptyList())
        return if (lines.isEmpty()) ToolResult(true,
            "「" + f.name + "」还没有修改记录")
        else ToolResult(true, "「" + f.name + "」修改记录（最近 " +
            lines.size + " 条）：\n" + lines.joinToString("\n"))
    }
    val backups = foListBackups(f)
    if (backups.isEmpty()) return ToolResult(false,
        "「" + f.name + "」没有 Aperio 的备份，恢复不了，未改动" +
            "（只有 Aperio 改过的文件才有备份）")
    val bak = backups[0]
    val srcFp = foFingerprint(f)
    val bakFp = foFingerprint(bak)
    if (srcFp == null || bakFp == null) return ToolResult(false,
        "读取文件失败，未恢复，原文件没动")
    // 撤销前把当前版本也备份，撤销本身可再撤销
    val curBak = foMakeBackup(f, "undo") ?: return ToolResult(false,
        "备份当前版本失败，为安全起见未恢复")
    if (!foUnchanged(curBak, srcFp) || !foUnchanged(f, srcFp) ||
        !foUnchanged(bak, bakFp)) {
        return ToolResult(false,
            "文件在恢复期间被改过，未恢复，原文件没动，请再说一次")
    }
    val tmp = File(f.parentFile,
        "." + f.name + ".ap2tmp-" + System.currentTimeMillis())
    if (!foCopyFile(bak, tmp)) {
        tmp.delete()
        return ToolResult(false, "读取备份失败，未恢复，原文件没动")
    }
    if (!foUnchanged(f, srcFp) || !foUnchanged(bak, bakFp)) {
        tmp.delete()
        return ToolResult(false,
            "文件在恢复期间被改过，未恢复，原文件没动，请再说一次")
    }
    if (!foAtomicReplace(tmp, f)) {
        tmp.delete()
        return ToolResult(false, "恢复换入失败，原文件没动，未恢复")
    }
    // 恢复后逐字节核对哈希，不只比大小
    if (!foUnchanged(f, bakFp)) return ToolResult(false,
        "恢复后内容校验对不上，未确认恢复成功；撤销前版本备份在 " +
            curBak.name)
    foScanMedia(ctx, f)
    val whenText = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
        .format(Date(bak.lastModified()))
    foLogChange(f, "已撤销恢复到 " + whenText + " 的备份 " + bak.name +
        "；撤销前版本备份 " + curBak.name)
    return ToolResult(true, "已把「" + f.name + "」恢复到 " + whenText +
        " 修改前的版本。撤销前的版本也备份了（" + curBak.name +
        "），再说一次「撤销上次修改 " + f.name + "」可换回来")
}

/* ===== PDF 追加文字页（增量更新，不动原有页面） ===== */

/**
 * 在 PDF 末尾追加图片页（文字先渲染成图，保证中文在任何阅读器能显示；
 * 代价是追加页文字不可选中复制，工具结果里明说）。
 * 用 PDF 增量更新：原文件字节原样保留，只在尾部追加新对象 +
 * 新 xref + trailer（/Prev 指回旧 xref），原有页面一个字节不改。
 * 加密 PDF、或目录（Catalog/Pages）被压进对象流的 PDF 解析不了，
 * 抛 FoException 明说未改，不硬来。
 * 返回追加后的总页数。
 */
/** PDF 数字签名检测（流式扫，不整份读内存）：签过名的 PDF
 *  追加页后签名校验会显示修改过，结果里必须明说。 */
internal fun foPdfHasSignature(src: File): Boolean = try {
    val needles = listOf("/ByteRange", "/SigFlags", "/Type/Sig",
        "/Type /Sig")
    FileInputStream(src).use { input ->
        val buf = ByteArray(64 * 1024)
        var carry = ""
        while (true) {
            if (Stop.shouldAbort()) return false
            val n = input.read(buf)
            if (n < 0) break
            val chunk = carry + String(buf, 0, n, Charsets.ISO_8859_1)
            if (needles.any { it in chunk }) return true
            carry = chunk.takeLast(32)
        }
        false
    }
} catch (_: Exception) { false }

/** 流式找对象体（最后一处定义）：扫文件记位置，只把对象体
 *  本身（封顶 1MB）读进内存，不整份 PDF 读进来。 */
private fun foPdfObjectBody(src: File, num: Int, gen: Int): String? {
    val pattern = Regex("(?:^|\\n)" + num + "\\s+" + gen + "\\s+obj\\b")
    var lastEnd = -1L
    FileInputStream(src).use { input ->
        val buf = ByteArray(64 * 1024)
        var carry = ""
        var carryBase = 0L
        var pos = 0L
        while (true) {
            if (Stop.shouldAbort()) return null
            val n = input.read(buf)
            if (n < 0) break
            val chunk = carry + String(buf, 0, n, Charsets.ISO_8859_1)
            pattern.findAll(chunk).forEach { m ->
                lastEnd = carryBase + m.range.last + 1
            }
            val keep = minOf(chunk.length, 64)
            carry = chunk.takeLast(keep)
            carryBase = pos + n - keep
            pos += n
        }
    }
    if (lastEnd < 0) return null
    return RandomAccessFile(src, "r").use { raf ->
        val len = minOf(1024L * 1024, raf.length() - lastEnd)
        if (len <= 0) return@use null
        val body = ByteArray(len.toInt())
        raf.seek(lastEnd)
        raf.readFully(body)
        val text = String(body, Charsets.ISO_8859_1)
        val end = text.indexOf("endobj")
        if (end < 0) null else text.substring(0, end)
    }
}

internal fun foPdfAppendImagePages(
    src: File, tmp: File, jpegs: List<ByteArray>, imgW: Int, imgH: Int
): Int {
    if (jpegs.isEmpty()) throw FoException("追加内容是空的")
    val srcLen = src.length()
    if (srcLen > 60L * 1024 * 1024)
        throw FoException("PDF 太大（超过 60MB），未修改")
    // 流式/随机读解析：只读头尾和目录对象，不整份读内存
    // （以前 readBytes+整串 String，60MB 文件吃 120MB+ 内存）
    val tail = RandomAccessFile(src, "r").use { raf ->
        if (raf.length() < 8)
            throw FoException("这个文件不是 PDF，未修改")
        val head = ByteArray(5)
        raf.readFully(head)
        if (String(head, Charsets.ISO_8859_1) != "%PDF-")
            throw FoException("这个文件不是 PDF，未修改")
        val tailLen = minOf(raf.length(), 256L * 1024).toInt()
        val tailBuf = ByteArray(tailLen)
        raf.seek(raf.length() - tailLen)
        raf.readFully(tailBuf)
        String(tailBuf, Charsets.ISO_8859_1)
    }
    if ("/Encrypt" in tail)
        throw FoException("这个 PDF 有加密/权限保护，不能追加页，未修改")
    val rootM = cachedRegexFileOfficeTools30.findAll(tail)
        .lastOrNull() ?: throw FoException(
            "这个 PDF 结构特殊（找不到目录），未修改")
    val rootNum = rootM.groupValues[1].toInt()
    val rootGen = rootM.groupValues[2].toInt()
    val size = cachedRegexFileOfficeTools31.findAll(tail).lastOrNull()
        ?.groupValues?.get(1)?.toIntOrNull()
        ?: throw FoException("这个 PDF 结构特殊（找不到对象表），未修改")
    val prevXref = cachedRegexFileOfficeTools32.findAll(tail).lastOrNull()
        ?.groupValues?.get(1)?.toLongOrNull()
        ?: throw FoException("这个 PDF 结构特殊（找不到交叉引用），未修改")
    val idPart = cachedRegexFileOfficeTools33.findAll(tail).lastOrNull()
        ?.value.orEmpty()

    val catalog = foPdfObjectBody(src, rootNum, rootGen)
        ?: throw FoException(
            "这个 PDF 的目录被压缩存放，解析不了，未修改")
    val pagesM = cachedRegexFileOfficeTools34.find(catalog)
        ?: throw FoException("这个 PDF 结构特殊（找不到页面树），未修改")
    val pagesNum = pagesM.groupValues[1].toInt()
    val pagesGen = pagesM.groupValues[2].toInt()
    val pagesBody = foPdfObjectBody(src, pagesNum, pagesGen)
        ?: throw FoException(
            "这个 PDF 的页面树被压缩存放，解析不了，未修改")
    if ("stream" in pagesBody)
        throw FoException("这个 PDF 结构特殊，未修改")
    val countM = cachedRegexFileOfficeTools35.find(pagesBody)
        ?: throw FoException("这个 PDF 结构特殊（读不到页数），未修改")
    val oldCount = countM.groupValues[1].toInt()
    val kidsM = cachedRegexFileOfficeTools36
        .find(pagesBody)
        ?: throw FoException(
            "这个 PDF 的页面列表是间接存放的，解析不了，未修改")
    val mediaM = cachedRegexFileOfficeTools37.find(pagesBody)
    val pageW = mediaM?.let {
        it.groupValues[3].toDouble() - it.groupValues[1].toDouble() }
        ?.takeIf { it in 100.0..2000.0 } ?: 595.0
    val pageH = mediaM?.let {
        it.groupValues[4].toDouble() - it.groupValues[2].toDouble() }
        ?.takeIf { it in 100.0..3000.0 } ?: 842.0
    fun fmtNum(d: Double): String =
        if (d == d.toLong().toDouble()) d.toLong().toString()
        else String.format(Locale.US, "%.2f", d)

    // 原文件流式复制到临时文件，追加部分直接边组装边写，
    // 不在内存里攒整份追加字节
    val offsets = sortedMapOf<Int, Pair<Long, Int>>()
    var xrefAt = 0L
    var nextNum = size
    FileOutputStream(tmp).use { fos ->
        FileInputStream(src).use { input ->
            if (foStreamCopy(input, fos) != srcLen)
                throw FoException("复制原 PDF 失败，未修改") }
        var written = srcLen
        fun writeBytes(b: ByteArray) { fos.write(b); written += b.size }
        fun writeAscii(str: String) =
            writeBytes(str.toByteArray(Charsets.ISO_8859_1))
        writeAscii("\n")
        val newPageNums = mutableListOf<Int>()
        for (jpeg in jpegs) {
            val imageNum = nextNum++
            val contentNum = nextNum++
            val pageNum = nextNum++
            newPageNums += pageNum
            offsets[imageNum] = written to 0
            writeAscii(imageNum.toString() + " 0 obj\n" +
                "<< /Type /XObject /Subtype /Image /Width " + imgW +
                " /Height " + imgH +
                " /ColorSpace /DeviceRGB /BitsPerComponent 8" +
                " /Filter /DCTDecode /Length " + jpeg.size +
                " >>\nstream\n")
            writeBytes(jpeg)
            writeAscii("\nendstream\nendobj\n")
            val content = "q\n" + fmtNum(pageW) + " 0 0 " +
                fmtNum(pageH) + " 0 0 cm\n/Im0 Do\nQ\n"
            offsets[contentNum] = written to 0
            writeAscii(contentNum.toString() + " 0 obj\n" +
                "<< /Length " + content.length + " >>\nstream\n" +
                content + "endstream\nendobj\n")
            offsets[pageNum] = written to 0
            writeAscii(pageNum.toString() + " 0 obj\n" +
                "<< /Type /Page /Parent " + pagesNum + " " +
                pagesGen + " R" +
                " /MediaBox [0 0 " + fmtNum(pageW) + " " +
                fmtNum(pageH) + "]" +
                " /Resources << /XObject << /Im0 " + imageNum +
                " 0 R >> >>" +
                " /Contents " + contentNum + " 0 R >>\nendobj\n")
        }
        // 重写 Pages 对象：页数增加、Kids 尾部加上新页，其余键保留
        val newKids = kidsM.groupValues[1].trim() +
            newPageNums.joinToString("") { " " + it + " 0 R" }
        var newPagesBody = pagesBody.replace(countM.value,
            "/Count " + (oldCount + jpegs.size))
        newPagesBody = newPagesBody.replace(kidsM.value,
            "/Kids [" + newKids + " ]")
        offsets[pagesNum] = written to pagesGen
        writeAscii(pagesNum.toString() + " " + pagesGen + " obj" +
            newPagesBody + "endobj\n")
        xrefAt = written
        writeAscii("xref\n")
        val nums = offsets.keys.sorted()
        var i = 0
        while (i < nums.size) {
            var j = i
            while (j + 1 < nums.size && nums[j + 1] == nums[j] + 1) j++
            writeAscii(nums[i].toString() + " " + (j - i + 1) + "\n")
            for (k in i..j) {
                val (off, gen) = offsets.getValue(nums[k])
                writeAscii(String.format(Locale.US,
                    "%010d %05d n \n", off, gen))
            }
            i = j + 1
        }
        writeAscii("trailer\n<< /Size " + nextNum + " /Root " +
            rootNum + " " + rootGen + " R /Prev " + prevXref +
            (if (idPart.isNotEmpty()) " " + idPart else "") +
            " >>\nstartxref\n" + xrefAt + "\n%%EOF\n")
        fos.flush()
        runCatching { fos.fd.sync() }.onFailure { AppLog.swallowed("FileOfficeTools", it) }
    }
    // 校验：新 startxref 真指向 xref，尾部有 %%EOF
    val ok = runCatching {
        RandomAccessFile(tmp, "r").use { raf ->
            if (raf.length() <= srcLen) return@use false
            raf.seek(xrefAt)
            val buf = ByteArray(4)
            raf.readFully(buf)
            if (String(buf, Charsets.ISO_8859_1) != "xref")
                return@use false
            raf.seek(maxOf(0, raf.length() - 64))
            val tailBuf = ByteArray((raf.length() -
                maxOf(0, raf.length() - 64)).toInt())
            raf.readFully(tailBuf)
            "%%EOF" in String(tailBuf, Charsets.ISO_8859_1)
        }
    }.getOrDefault(false)
    if (!ok) throw FoException("追加后校验没通过，原文件没动，未修改")
    return oldCount + jpegs.size
}

/** 把文字渲染成 A4 图片页（JPEG），系统字体保证中文显示。
 *  返回（图片页, 原本需要的总页数）：超过 30 页只渲染前 30 页，
 *  调用方必须把截断明说，不许静默丢页还报全追加。 */
private fun foRenderTextPages(text: String): Pair<List<ByteArray>, Int> {
    val w = 1240; val h = 1754
    val margin = 110f
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 44f
    }
    val lineHeight = 66f
    val maxWidth = w - margin * 2
    val lines = mutableListOf<String>()
    for (para in text.lines()) {
        if (para.isEmpty()) { lines += ""; continue }
        var rest = para
        while (rest.isNotEmpty()) {
            val n = paint.breakText(rest, true, maxWidth, null)
            if (n <= 0) break
            lines += rest.substring(0, n)
            rest = rest.substring(n)
        }
    }
    val perPage = ((h - margin * 2) / lineHeight).toInt().coerceAtLeast(1)
    val allPages = lines.chunked(perPage)
    val pages = allPages.take(30)
    return pages.map { pageLines ->
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            var y = margin + 44f
            for (line in pageLines) {
                if (line.isNotEmpty()) canvas.drawText(line, margin, y, paint)
                y += lineHeight
            }
            val out = ByteArrayOutputStream()
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, 88, out) ||
                out.size() == 0)
                throw FoException("文字页渲染失败，未修改")
            out.toByteArray()
        } finally {
            bmp.recycle()
        }
    } to allPages.size
}

private fun foIsPdfAppendRequest(t: String): Boolean {
    val s = t.trim()
    if (!cachedRegexFileOfficeTools38.containsMatchIn(s))
        return false
    return listOf("追加", "加一页", "加页", "末尾加", "后面加", "加上")
        .any { it in s }
}

private fun foRunPdfAppend(ctx: Context, t: String): ToolResult {
    val loc = foLocateInText(t, setOf("pdf"))
    if (loc !is FoLocate.Found) return ToolResult(false,
        foLocateMsg(loc, "PDF") +
            "。这样说：「给 报告.pdf 追加一页：要加的文字」")
    val f = loc.f
    var content = foContentAfterColon(t,
        listOf("追加", "加一页", "末尾加", "后面加", "加上"))
    if (content.isBlank()) {
        val m = cachedRegexFileOfficeTools39.find(t.trim())
        content = m?.groupValues?.get(1).orEmpty()
    }
    content = content.trim().trim('「', '」')
    if (content.isBlank() || content == f.name) return ToolResult(false,
        "没听清要追加什么文字，未修改。这样说：「给 " + f.name +
            " 追加一页：要加的文字」")
    if (content.length > 15000) return ToolResult(false,
        "追加文字太长（" + content.length +
            " 字，上限 15000 字），分几次追加，未修改")
    val tmp = File(f.parentFile,
        "." + f.name + ".ap2tmp-" + System.currentTimeMillis())
    return try {
        ToolProgress.report("正在给 " + f.name + " 追加文字页 …")
        val (jpegs, neededPages) = foRenderTextPages(content)
        if (jpegs.isEmpty()) return ToolResult(false,
            "追加内容是空的，未修改")
        val srcFp = foFingerprint(f) ?: return ToolResult(false,
            "读取「" + f.name + "」失败，未修改")
        val signed = foPdfHasSignature(f)
        val totalPages = foPdfAppendImagePages(f, tmp, jpegs, 1240, 1754)
        // 源文件复查：追加期间被别的软件改过就中止不覆盖
        if (!foUnchanged(f, srcFp)) {
            tmp.delete()
            return ToolResult(false,
                "「" + f.name + "」在追加期间被改过，未修改，请再说一次")
        }
        val bak = foMakeBackup(f, "pdf") ?: run {
            tmp.delete()
            return ToolResult(false, "备份原文件失败，为安全起见未修改")
        }
        if (!foUnchanged(bak, srcFp) || !foUnchanged(f, srcFp)) {
            tmp.delete()
            return ToolResult(false,
                "「" + f.name + "」在追加期间被改过，未修改，请再说一次")
        }
        if (!foAtomicReplace(tmp, f)) {
            tmp.delete()
            return ToolResult(false,
                "新文件换入失败，原文件没动，未修改（备份在 " +
                    foRelPath(bak) + "）")
        }
        foScanMedia(ctx, f)
        val summary = "已给「" + f.name + "」末尾追加 " + jpegs.size +
            " 页文字，现在共 " + totalPages + " 页：" +
            content.take(80) + (if (content.length > 80) "…" else "") +
            if (neededPages > jpegs.size)
                "\n注意：内容原本需要 " + neededPages +
                    " 页，一次最多追加 30 页，只追加了前 " +
                    jpegs.size + " 页，其余未追加，分几次再说"
            else ""
        foLogChange(f, summary.replace("\n", " ") + "；备份 " + bak.name)
        ToolResult(true, summary +
            "\n说明：只在末尾加页，原有页面文字没动；追加页是图片形式" +
            "（保证中文能显示），文字不可选中复制。" +
            (if (signed)
                "\n注意：原 PDF 带数字签名，追加后签名校验会显示" +
                    "文件被修改过；撤销恢复可回到签名版。"
            else "") +
            "\n原文件已备份到 " + foRelPath(bak) +
            "，说「撤销上次修改 " + f.name + "」可恢复")
    } catch (e: FoException) {
        tmp.delete()
        ToolResult(false,
            ErrorText.userMessage(e.message, "追加失败，未修改"))
    } catch (_: Exception) {
        tmp.delete()
        ToolResult(false, "给「" + f.name + "」追加页失败，原文件没动，未修改")
    }
}

/* ===== 工具包出口（集成点） ===== */

object FileOfficeTools {

    /** 全部工具（直达路由/模型调用共用同一批）。 */
    fun tools(): List<Tool> = listOf(
        FoTool("重命名文件", "rename_file",
            "重命名手机存储里的文件或文件夹，如「把 报告.pdf 重命名为 总结.pdf」" +
                "「把下载目录里的 a.txt 改名为 b.txt」；新名没写扩展名自动保留原扩展名，" +
                "同名已存在不覆盖",
            listOf("重命名", "改名为"),
            matchFn = { foIsRenameRequest(it) },
            describeFn = { t ->
                val spec = foParseRename(t)
                if (spec == null) "重命名文件"
                else "把「" + spec.sourceText.take(40) + "」重命名为「" +
                    spec.newName.take(40) + "」"
            }) { ctx, t -> foRunRename(ctx, t) },
        FoTool("打开文件", "open_file",
            "用手机里合适的应用打开一个文件，如「打开文件 报告.pdf」" +
                "「打开下载目录里的 报告.docx」",
            listOf("打开文件"),
            matchFn = { foIsOpenFileRequest(it) }) { ctx, t ->
            foRunOpenFile(ctx, t) },
        FoTool("分享文件", "share_file",
            "把一个文件分享到其他应用，如「分享文件 报告.pdf」" +
                "「把 报告.docx 分享出去」",
            listOf("分享文件"),
            matchFn = { foIsShareFileRequest(it) }) { ctx, t ->
            foRunShareFile(ctx, t) },
        FoTool("批量处理文件", "batch_files",
            "批量改名/移动/复制手机存储里的文件，一次最多 200 个。" +
                "如「批量把下载目录里所有 jpg 改名为 照片-序号」" +
                "「批量把文件名里的「旧」替换成「新」」" +
                "「把下载目录里所有 apk 批量移动到文档目录」" +
                "「批量复制下载目录里的 pdf 到文档目录」；" +
                "没说范围默认下载目录，只处理这一层（含子文件夹要明说）",
            listOf("批量改名", "批量重命名", "批量移动", "批量复制"),
            matchFn = { foIsBatchRequest(it) }) { ctx, t ->
            foRunBatch(ctx, t) },
        FoTool("改文档文字", "office_edit",
            "直接改 docx/xlsx/pptx 里的文字：替换如「把 报告.docx 里的「张三」" +
                "替换成「李四」」，追加如「给 报告.docx 追加一段：内容」" +
                "「给 表格.xlsx 追加一行：内容」「给 演示.pptx 追加：内容」。" +
                "改前自动备份，可撤销；旧格式 doc/xls/ppt 不能直接改",
            listOf("替换成", "追加一段"),
            matchFn = { foIsOfficeEditRequest(it) }) { ctx, t ->
            foRunOfficeEdit(ctx, t) },
        FoTool("撤销文档修改", "office_undo",
            "撤销 Aperio 对文档/PDF 的上次修改并恢复备份，或查看修改记录。" +
                "如「撤销上次修改 报告.docx」「查看修改记录 报告.docx」",
            listOf("撤销上次修改", "恢复备份", "查看修改记录"),
            matchFn = { foIsOfficeUndoRequest(it) }) { ctx, t ->
            foRunOfficeUndo(ctx, t) },
        FoTool("PDF追加页", "pdf_append_page",
            "在 PDF 末尾追加文字页，如「给 报告.pdf 追加一页：要加的文字」。" +
                "只加页不改原有页面文字；追加页是图片形式保证中文显示，" +
                "文字不可选中复制；加密 PDF 不能追加",
            listOf("追加一页"),
            matchFn = { foIsPdfAppendRequest(it) }) { ctx, t ->
            foRunPdfAppend(ctx, t) }
    )

    /**
     * 两个插件包，形状同 BuiltinPlugins.pack。
     * 集成：registerAll 里 packs 列表尾部 `+ FileOfficeTools.packs()`，
     * 开关/删除/重名检查都走现有 PluginRegistry，不用改别处。
     */
    fun packs(): List<Pair<PluginManifest, Plugin>> {
        val all = tools()
        fun pack(id: String, name: String, desc: String,
                 toolNames: List<String>): Pair<PluginManifest, Plugin> {
            val packTools = all.filter { it.nameEn in toolNames }
            return PluginManifest(id, name, "1.0.0", 1, 1,
                permissions = listOf("文件访问"),
                description = desc) to object : Plugin {
                override val name = name
                override fun tools() = packTools
            }
        }
        return listOf(
            pack("file_ops", "文件操作",
                "这样说：把 报告.pdf 重命名为 总结.pdf / 打开文件 报告.pdf / " +
                    "分享文件 报告.pdf / 批量把下载目录里所有 jpg 改名为 照片-序号",
                listOf("rename_file", "open_file", "share_file", "batch_files")),
            pack("office", "Office文档",
                "这样说：把 报告.docx 里的「张三」替换成「李四」 / " +
                    "给 报告.pdf 追加一页：文字 / 撤销上次修改 报告.docx",
                listOf("office_edit", "office_undo", "pdf_append_page"))
        )
    }
}
