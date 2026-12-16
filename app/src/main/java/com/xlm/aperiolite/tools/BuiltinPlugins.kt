package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.ErrorText

import com.xlm.aperiolite.core.SharedHttp

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.MediaStore
import android.content.Intent
import android.net.Uri
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.Store
import org.json.JSONArray
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** AP1 能力逐项补回 Aperio：以插件包形式接入，开关在设置→插件，用户自己管。 */
private class SimpleTool(
    override val name: String, override val nameEn: String,
    override val description: String, private val keys: List<String>,
    override val risk: Risk = Risk.CONFIRM,
    private val describeFn: ((String) -> String)? = null,
    private val action: (Context, String) -> ToolResult
) : Tool {
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"用户原话，如「记账 午饭35」「导航到火车站」；不要只填英文动作词"}},"required":["text"]}"""
    override fun match(text: String): Boolean {
        val s = text.trim()
        // 附近找地点走地图直达，不让网页搜索抢走（搜索拿不到本机位置）
        if (nameEn == "web_search" && isNearbyPlaceRequest(s)) return false
        val naturalDirect = when (nameEn) {
            "navigate" -> isNearbyPlaceRequest(s)
            "check_app" -> appPossessionName(s).isNotEmpty()
            // 「找出手机里的 apk 文件包」这类没说「找文件」也直达，不绕模型；
            // 带删除词的不抢，删文件有自己的直达（AP1 有 delete_file，AP2 以前缺）
            "find_file" -> !isDeleteFileRequest(s) &&
                listOf("apk", "安装包").any { it in s.lowercase() } &&
                listOf("找", "列", "有哪些", "文件包", "看看").any { it in s }
            "delete_files" -> isDeleteFileRequest(s)
            "move_file" -> ("移动到" in s || "移到" in s) &&
                ("/" in s || Regex("\\.[a-zA-Z0-9]{2,5}\\b").containsMatchIn(s) ||
                    "文件" in s)
            "copy_file" -> ("复制到" in s || "拷贝到" in s) &&
                "剪贴板" !in s &&
                ("/" in s || Regex("\\.[a-zA-Z0-9]{2,5}\\b").containsMatchIn(s) ||
                    "文件" in s)
            // 发 GitHub 链接来查（或光发链接）直达真查，不绕模型；
            // 说打开/读链接/下载/克隆的不抢，那些各有自己的路
            "github_query" -> githubLinkIn(s) &&
                listOf("读链接", "打开", "浏览器", "下载", "克隆", "clone")
                    .none { it in s.lowercase() } &&
                (s.length <= 160 || listOf("查", "看", "介绍", "是什么",
                    "怎么样", "这个仓库", "这个项目").any { it in s })
            else -> false
        }
        if (!naturalDirect && keys.none { it in s }) return false
        // 问原理/问方式不是办事指令，不直达误触发（同核心工具防误触发）；
        // 带 GitHub 链接问「这是什么」是真要查这个仓库，放行
        if (nameEn != "web_search" &&
            !(nameEn == "github_query" && githubLinkIn(s)) && listOf(
                "怎么", "为什么", "如何", "能不能", "可不可以",
                "是什么", "教程", "区别", "原理"
            ).any { it in s }) return false
        return true
    }
    override fun describe(text: String) =
        describeFn?.invoke(text) ?: ("执行「$name」：" + text.take(200) +
            if (text.length > 200) "…（共 " + text.length + " 字）" else "")
    override fun run(ctx: Context, text: String) = action(ctx, text)
}

private fun openUrl(ctx: Context, url: String, ok: String,
                    fail: String = "打不开，未执行"): ToolResult = try {
    // 协议白名单：intent:/file:/content:/javascript: 等不许
    // 借 ACTION_VIEW 唤起任意组件或读本机文件
    val uri = Uri.parse(url)
    val scheme = uri.scheme?.lowercase()
    if (scheme !in setOf("http", "https", "tel", "smsto", "sms",
            "mailto", "geo"))
        ToolResult(false, fail)
    else {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ToolResult(true, ok)
    }
} catch (_: Exception) { ToolResult(false, fail) }

/** 附近找地点：如「查看下附近的酒店哪个性价比高」→ 地图搜「酒店」。 */
private val nearbyPlaceNouns = listOf(
    "酒店", "宾馆", "民宿", "旅馆", "餐厅", "饭店", "美食", "小吃",
    "咖啡馆", "咖啡店", "奶茶店", "药店", "医院", "诊所", "超市",
    "便利店", "商场", "停车场", "加油站", "充电站", "景点", "公园",
    "银行", "ATM", "火车站", "地铁站", "公交站", "学校", "健身房",
    "理发店", "电影院", "菜市场", "快递站"
)

private fun nearbyPlaceQuery(text: String): String {
    val s = text.trim()
    if (s.length > 80) return ""
    if (!listOf("附近", "周边", "周围").any { it in s }) return ""
    return nearbyPlaceNouns.filter { it in s }
        .maxByOrNull { it.length }.orEmpty()
}

private fun isNearbyPlaceRequest(text: String): Boolean {
    val s = text.trim()
    if (nearbyPlaceQuery(s).isEmpty()) return false
    if (listOf("不要", "别找", "不用", "取消").any { it in s }) return false
    // 光说「附近的酒店」也算要找；带查看/找/推荐/哪家等意图更明确
    return s.length <= 16 || listOf(
        "查看", "看看", "看下", "找", "推荐", "搜", "查", "有什么",
        "哪家", "哪个", "哪里有", "带我去", "导航"
    ).any { it in s }
}

/** 「我不是有高德吗」这类问装没装：抽出应用名走查应用直达。 */
private fun appPossessionName(text: String): String {
    val s = text.trim().trimEnd('？', '?', '。', '！', '!')
    val m = Regex("^(?:对了[，,]?\\s*)?我(?:不是)?有(.{2,16})吗$")
        .matchEntire(s) ?: return ""
    val name = m.groupValues[1].trim()
    // 「我有问题吗」这类不是查应用
    if (listOf("问题", "时间", "空", "钱", "事", "话", "意见", "想法")
            .any { name == it }) return ""
    if (name.any { it in "，。；：、？?！! " }) return ""
    return name
}

/** 导航目的地：附近地点只留地点词，普通导航剥掉动词和地图应用名。 */
private fun navigationDest(text: String): String {
    nearbyPlaceQuery(text).takeIf { it.isNotEmpty() }?.let { return it }
    var s = text.trim()
    listOf("用高德地图", "用高德", "高德地图", "用百度地图", "百度地图",
        "用腾讯地图", "腾讯地图", "打开地图", "导航到", "导航去",
        "带我去", "找一下", "找找", "查看下", "查看", "看看")
        .forEach { s = s.replace(it, "") }
    return s.trim().trim('：', ':', '，', ',', ' ')
        .trimEnd('。', '！', '？', '.', '!', '?')
}

/** 生成图片/视频的描述词：剥掉触发说法，剩下真描述。
 *  「帮我画只猫」「生成一张猫的图片」「拍个视频海边日落」都要剥得对，
 *  量词留给描述（画一只猫→一只猫），版式词（竖版壁纸）保留给参数解析。 */
private fun mediaGenPrompt(text: String, video: Boolean): String {
    var s = text.trim()
    for (p in listOf("请帮我", "帮我", "麻烦你", "麻烦", "请")) {
        if (s.startsWith(p)) { s = s.removePrefix(p).trim(); break }
    }
    val noun = if (video) "(?:短视频|视频|影片|片子)"
        else "(?:图片|图画|画|图)"
    val verb = if (video) "(?:生成|做|拍|来|生)"
        else "(?:生成|做|画|来|生)"
    // 动词 + 可选量词 + 可选名词：生成一张图片/画一张/做个视频/拍一段
    val head = Regex("^" + verb +
        "(?:一[张幅个条段]|个|张|幅|条|段)?" + noun + "?")
    val m = head.find(s)
    if (m != null && m.value.isNotEmpty()) {
        val rest = s.removePrefix(m.value).trim()
        // 只剥触发词时剩下的就是描述；剥完为空说明用户没说画什么
        s = rest
    }
    return s.trim('：', ':', '，', ',', ' ')
        .trimEnd('。', '！', '？', '.', '!', '?').take(1000)
}


/* ===== 文件管理（对照 AP1 文件系统工具补齐）=====
 * AP1 有 list_files/read_file/write_file/delete_file/make_directory/
 * move_file/copy_file/file_info/find_files 一整套；AP2 以前只有找文件，
 * 用户列完 apk 说「全部给我删除」，模型没删文件工具可用，只能把中文
 * 句子丢给终端，终端报「不认识命令」。这里把这一套补上，范围硬限定
 * 手机存储（外部存储）内，系统目录/应用私有目录不碰，删没删逐个核实。 */

private val deleteVerbs = listOf(
    "删除", "删掉", "删了", "清理", "清除", "移除", "干掉")

/** 是不是删文件指令：删除词 + 文件对象。
 *  光说「全部给我删除」不算直达——直达拿不到上文，交给模型带上下文
 *  调 delete_files 并把范围写进 text（如「删除下载目录里全部apk」）。 */
private fun isDeleteFileRequest(text: String): Boolean {
    val s = text.trim()
    if (deleteVerbs.none { it in s }) return false
    if (listOf("待办", "笔记", "记录", "对话", "聊天", "提醒", "闹钟",
            "联系人", "短信", "插件", "模型", "记忆", "收藏", "模板")
            .any { it in s }) return false
    val lower = s.lowercase()
    return listOf("apk", "安装包", "文件", "压缩包", "zip", "pdf",
        "照片", "图片", "视频", "音频", "文档", "下载目录", "文件夹",
        "目录").any { it in lower } ||
        Regex("\\.[a-zA-Z0-9]{2,5}\\b").containsMatchIn(s) || "/" in s
}

private fun storageRoot(): File? =
    Environment.getExternalStorageDirectory()

private fun downloadDir(): File? =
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
    Regex("\\.([a-zA-Z0-9]{2,5})\\b").findAll(lower).forEach {
        out += it.groupValues[1]
    }
    return out
}

private data class ScanResult(
    val files: List<File>, val truncated: Boolean, val readable: Boolean)

/** 规范路径真在手机存储内（防符号链接指到存储外/Android 私有目录）。 */
private fun insideStorageCanon(f: File, rootCanon: File): Boolean {
    val canon = runCatching { f.canonicalFile }.getOrNull() ?: return false
    if (canon.path != rootCanon.path &&
        !canon.path.startsWith(rootCanon.path + "/")) return false
    val rel = canon.path.removePrefix(rootCanon.path)
    return !rel.startsWith("/Android/data") &&
        !rel.startsWith("/Android/obb")
}

/** 有限深度+限时遍历手机存储（找文件/删文件共用同一套边界）：
 *  跳过隐藏目录和 Android/data、Android/obb 应用私有目录。 */
private fun scanStorage(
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
    while (stack.isNotEmpty()) {
        if (System.currentTimeMillis() >= deadline || hits.size >= maxHits) {
            truncated = true; break
        }
        val (dir, depth) = stack.removeLast()
        val children = try { dir.listFiles() } catch (_: Exception) { null }
            ?: continue
        for (f in children) {
            if (++scanned > 60000) { truncated = true; break }
            if (f.isDirectory) {
                // 符号链接目录规范路径在存储外就不进，防扫/删穿越
                if (depth < 6 && !f.name.startsWith(".") &&
                    insideStorageCanon(f, rootCanon))
                    stack.addLast(f to depth + 1)
            } else if (insideStorageCanon(f, rootCanon) && when {
                    exts.isNotEmpty() ->
                        f.name.substringAfterLast('.', "").lowercase() in exts
                    kw.isNotEmpty() -> kw.lowercase() in f.name.lowercase()
                    else -> true
                }) hits += f
        }
    }
    return ScanResult(hits, truncated, true)
}

private fun fmtFileSize(bytes: Long): String {
    val mb = bytes / 1048576.0
    return if (mb >= 1) String.format(Locale.CHINA, "%.1fMB", mb)
    else (bytes / 1024).toString() + "KB"
}

private fun relPath(f: File): String {
    val root = storageRoot() ?: return f.absolutePath
    return f.absolutePath.removePrefix(root.absolutePath)
        .ifEmpty { "/" }
}

/** 把文本里的路径解析成手机存储内的文件；存储外/系统路径返回 null。
 *  认 /Download/a.apk、Download/a.apk、/storage/emulated/0/Download/a.apk、
 *  sdcard/Download/a.apk 几种写法。 */
private fun resolveStoragePath(raw: String): File? {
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
    // 应用私有目录不碰
    val rel = canon.path.removePrefix(rootCanon.path)
    if (rel.startsWith("/Android/data") || rel.startsWith("/Android/obb"))
        return null
    return canon
}

/** 从一句话里抽路径样子的片段。 */
private fun pathsInText(t: String): List<String> =
    Regex("(?:/storage/emulated/0|/sdcard)?/[\\w\\-./\\u4e00-\\u9fa5]+|" +
        "(?:Download|Documents|DCIM|Pictures|Movies|Music)/" +
        "[\\w\\-./\\u4e00-\\u9fa5]+")
        .findAll(t).map { it.value.trimEnd('.', '。') }
        .filter { it.length > 1 }.toList()

/** 按名字在存储里找文件（精确名优先，其次包含），找不到返回空。 */
private fun findByName(name: String, scope: File): List<File> {
    val r = scanStorage(scope, emptySet(), name, maxHits = 200)
    val exact = r.files.filter { it.name.equals(name, ignoreCase = true) }
    return if (exact.isNotEmpty()) exact else r.files
}

/** 真删一个文件并核实；顺手清媒体库残留记录（清不掉不影响结果）。 */
private fun deleteOneFile(ctx: Context, f: File): Boolean {
    val path = f.absolutePath
    val ok = runCatching { f.delete() }.getOrDefault(false) && !f.exists()
    if (ok) runCatching {
        ctx.contentResolver.delete(
            MediaStore.Files.getContentUri("external"),
            MediaStore.MediaColumns.DATA + "=?", arrayOf(path))
    }
    return ok
}

private val protectedTopDirs = setOf(
    "Download", "DCIM", "Pictures", "Movies", "Music", "Documents",
    "Android", "Alarms", "Notifications", "Podcasts", "Ringtones")

/** 删文件主逻辑：路径 / 指定文件名 / 按类型批量 / 按名字关键词。 */
private fun runDeleteFiles(ctx: Context, t: String): ToolResult {
    val root = storageRoot()
    if (root == null || !root.canRead()) return ToolResult(false,
        "读不了手机存储：去设置→权限开「文件访问」再试，未删除")
    val scope = if ("下载" in t) (downloadDir() ?: root) else root
    val scopeLabel = if ("下载" in t) "下载目录" else "手机存储"

    // 1) 说了具体路径：逐个删，目录只删空的或明确说整个文件夹的
    val paths = pathsInText(t)
    if (paths.isNotEmpty()) {
        var done = 0; var freed = 0L
        val failed = mutableListOf<String>()
        for (p in paths) {
            val f = resolveStoragePath(p)
            if (f == null) { failed += p + "（不在手机存储内，不碰）"; continue }
            if (!f.exists()) { failed += p + "（不存在）"; continue }
            if (f.isDirectory) {
                val rel = relPath(f).trim('/')
                val recursive = listOf("整个", "连同", "全部", "文件夹", "目录")
                    .any { it in t }
                if (rel in protectedTopDirs || "/" !in rel &&
                    rel in protectedTopDirs) {
                    failed += p + "（系统常用目录，不删）"; continue
                }
                val kids = f.listFiles()?.size ?: 0
                if (kids > 0 && !recursive) {
                    failed += p + "（里面还有 " + kids +
                        " 项，说「删除整个文件夹 " + p + "」才连里面一起删）"
                    continue
                }
                val size = f.walkBottomUp().sumOf {
                    if (it.isFile) it.length() else 0L }
                val ok = f.walkBottomUp().all {
                    if (it.isFile) deleteOneFile(ctx, it)
                    else runCatching { it.delete() }.getOrDefault(false) }
                if (ok && !f.exists()) { done++; freed += size }
                else failed += p + "（没删干净，可能没权限）"
            } else {
                val size = f.length()
                if (deleteOneFile(ctx, f)) { done++; freed += size }
                else failed += p + "（删除失败，可能没权限）"
            }
        }
        return ToolResult(done > 0,
            (if (done > 0) "已删除 " + done + " 项，腾出 " +
                fmtFileSize(freed) else "没删掉") +
                if (failed.isNotEmpty()) "；没删的：" +
                    failed.joinToString("；") else "")
    }

    // 2) 指定文件名（带扩展名的完整名字）：按名字找全删
    val fileName = Regex("[\\w\\-\\u4e00-\\u9fa5]+\\.[a-zA-Z0-9]{2,5}\\b")
        .findAll(t).map { it.value }
        .firstOrNull { !it.startsWith("全部") && !it.startsWith("所有") }
    val exts = extsForText(t)
    if (fileName != null && listOf("全部", "所有", "都删", "全删")
            .none { it in t }) {
        val hits = findByName(fileName, scope)
        if (hits.isEmpty()) return ToolResult(false,
            scopeLabel + "里没找到「" + fileName + "」，未删除")
        var done = 0; var freed = 0L; val failed = mutableListOf<String>()
        for (f in hits) {
            val size = f.length()
            if (deleteOneFile(ctx, f)) { done++; freed += size }
            else failed += relPath(f)
        }
        return ToolResult(done > 0,
            (if (done > 0) "已删除 " + done + " 个「" + fileName +
                "」，腾出 " + fmtFileSize(freed) else "没删掉") +
                if (failed.isNotEmpty()) "；失败：" +
                    failed.joinToString("、") else "")
    }

    // 3) 按类型批量：「删除下载目录里全部apk安装包」走这里
    if (exts.isNotEmpty()) {
        val r = scanStorage(scope, exts, "", maxHits = 2000,
            timeoutMs = 15000)
        if (!r.readable) return ToolResult(false,
            "读不了" + scopeLabel + "：去设置→权限开「文件访问」再试，未删除")
        if (r.files.isEmpty()) return ToolResult(true,
            scopeLabel + "里没有 " + exts.joinToString("/") +
                " 文件，没什么可删的")
        var done = 0; var freed = 0L; val failed = mutableListOf<String>()
        for (f in r.files) {
            val size = f.length()
            if (deleteOneFile(ctx, f)) { done++; freed += size }
            else failed += f.name
        }
        return ToolResult(done > 0,
            (if (done > 0) "已删除" + scopeLabel + "里 " + done + " 个 " +
                exts.joinToString("/") + " 文件，腾出 " + fmtFileSize(freed)
            else "一个都没删掉") +
                (if (failed.isNotEmpty()) "；" + failed.size +
                    " 个失败（可能没权限）：" +
                    failed.take(5).joinToString("、") else "") +
                if (r.truncated) "；文件太多没扫完，可能还有漏的，再说一次继续删"
                else "")
    }

    // 4) 按名字关键词：「删除文件 报告」
    var kw = t
    for (w in deleteVerbs + listOf("文件", "全部", "所有", "给我", "把",
        "掉", "了", "的", "下载目录", "手机里", "里面"))
        kw = kw.replace(w, "")
    kw = kw.trim().trim('：', ':', '，', ',', ' ', '「', '」')
    if (kw.length >= 2) {
        val hits = findByName(kw, scope)
        if (hits.isEmpty()) return ToolResult(false,
            scopeLabel + "里没找到带「" + kw + "」的文件，未删除")
        if (hits.size > 20 && listOf("全部", "所有").none { it in t })
            return ToolResult(false,
                "带「" + kw + "」的文件有 " + hits.size +
                    " 个，太多了没敢全删；说「全部删除带" + kw +
                    "的文件」就全删，未删除")
        var done = 0; var freed = 0L; val failed = mutableListOf<String>()
        for (f in hits) {
            val size = f.length()
            if (deleteOneFile(ctx, f)) { done++; freed += size }
            else failed += f.name
        }
        return ToolResult(done > 0,
            (if (done > 0) "已删除 " + done + " 个带「" + kw +
                "」的文件，腾出 " + fmtFileSize(freed) else "没删掉") +
                if (failed.isNotEmpty()) "；失败：" +
                    failed.take(5).joinToString("、") else "")
    }

    return ToolResult(false,
        "没说清删什么，未删除。说清范围，如「删除下载目录里全部apk」" +
            "「删除文件 报告.pdf」")
}

/** 目标目录词 → 目录；没提返回 null。 */
private fun dirWordInText(t: String): File? {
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
private fun locateFile(t: String): File? {
    for (p in pathsInText(t)) {
        val f = resolveStoragePath(p)
        if (f != null && f.exists()) return f
    }
    val name = Regex("[\\w\\-\\u4e00-\\u9fa5]+\\.[a-zA-Z0-9]{2,5}\\b")
        .find(t)?.value ?: return null
    val root = storageRoot() ?: return null
    return findByName(name, root).firstOrNull()
}

private fun uniqueDest(dir: File, name: String): File {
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


// 全插件共用一个 OkHttp：连接池复用，搜索/读链接/GitHub 不再每次新建连接
private val sharedHttp: OkHttpClient by lazy {
    SharedHttp.base.newBuilder().connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS).build()
}
private var searchCache: Pair<String, Pair<Long, String>>? = null
// 朗读工具的 TTS 引擎引用：不留住会被回收，念一半就没声；念完自关
private var readAloudTts: android.speech.tts.TextToSpeech? = null
private var appLabelCache: Pair<Long, List<String>>? = null

/**
 * GitHub 查询目标归一。以前只认 owner / owner/repo，用户发完整链接
 * （github.com/owner/repo、带 tree/blob/issues 路径和锚点、
 * api.github.com、raw 直链）时整串被拼进 API 路径，必然 404，
 * 还假报「没查到」。这里先把各种形态认成 API 路径或 raw 地址。
 * apiPath/rawUrl 都空 = 认出了但查不了，note 明说原因。
 */
private data class GithubTarget(
    val apiPath: String, val rawUrl: String = "",
    val label: String, val note: String = ""
)

private val githubLinkRegex = Regex(
    "(?i)(?:https?://)?(?:www\\.)?(?:api\\.github\\.com|" +
        "raw\\.githubusercontent\\.com|gist\\.github\\.com|github\\.com)" +
        "/[^\\s，。；、）)】》\"'<>]+")

private fun githubLinkIn(text: String): Boolean =
    githubLinkRegex.containsMatchIn(text)

private fun githubSeg(s: String): String = URLEncoder.encode(s, "UTF-8")
    .replace("+", "%20")

private fun githubRepoTarget(owner: String, repo: String,
                             note: String = ""): GithubTarget {
    val r = repo.removeSuffix(".git")
    return GithubTarget("repos/" + githubSeg(owner) + "/" + githubSeg(r),
        label = owner + "/" + r, note = note)
}

private fun githubTargetFromUrl(url: String): GithubTarget? {
    val noScheme = url.replace(Regex("(?i)^https?://"), "")
        .replace(Regex("(?i)^www\\."), "")
    val host = noScheme.substringBefore('/').lowercase()
    val path = noScheme.substringAfter('/', "")
        .substringBefore('#').substringBefore('?')
    val seg = path.split('/').filter { it.isNotEmpty() }.map {
        runCatching { Uri.decode(it) }.getOrDefault(it)
    }
    if (seg.isEmpty()) return GithubTarget("", label = host,
        note = "这只是 GitHub 首页链接，没有具体用户或仓库，未查询。" +
            "发仓库链接、owner/repo 或用户名就能查")
    return when (host) {
        // api.github.com 的路径原样查（repos/users/issues 等都行）
        "api.github.com" -> GithubTarget(
            seg.joinToString("/") { githubSeg(it) },
            label = "api.github.com/" + seg.joinToString("/"))
        // raw 直链：owner/repo/分支/文件路径，读文件正文摘录
        "raw.githubusercontent.com" -> if (seg.size >= 4) GithubTarget("",
            rawUrl = "https://raw.githubusercontent.com/" +
                seg.joinToString("/") { githubSeg(it) },
            label = seg[0] + "/" + seg[1] + " 文件 " +
                seg.drop(3).joinToString("/"))
        else if (seg.size >= 2) githubRepoTarget(seg[0], seg[1],
            "链接没指到具体文件，下面是仓库概况")
        else GithubTarget("users/" + githubSeg(seg[0]), label = seg[0])
        "gist.github.com" -> {
            val last = seg.last()
            if (seg.size >= 2 || Regex("[0-9a-fA-F]{16,}").matches(last))
                GithubTarget("gists/" + githubSeg(last),
                    label = "Gist " + last.take(12))
            else GithubTarget("users/" + githubSeg(seg[0]) + "/gists",
                label = seg[0] + " 的 Gist 列表")
        }
        else -> { // github.com
            // orgs/<名>、users/<名> 是组织/用户页，不是 owner/repo
            if ((seg[0] == "orgs" || seg[0] == "users") && seg.size >= 2) {
                val kind = if (seg[0] == "orgs") "orgs/" else "users/"
                return GithubTarget(kind + githubSeg(seg[1]),
                    label = seg[1])
            }
            // 站内功能页不是用户名/仓库，别拿去查假报没查到
            val reserved = setOf("settings", "login", "logout",
                "explore", "search", "notifications", "marketplace",
                "topics", "trending", "features", "pricing", "about",
                "join", "new", "codespaces", "sponsors", "collections",
                "events", "issues", "pulls", "dashboard")
            if (seg[0].lowercase() in reserved) return GithubTarget("",
                label = "github.com/" + seg.joinToString("/"),
                note = "这是 GitHub 站内页面（" + seg[0] +
                    "），不是用户或仓库，未查询。" +
                    "发仓库链接、owner/repo 或用户名就能查")
            if (seg.size == 1) {
                return GithubTarget("users/" + githubSeg(seg[0]),
                    label = seg[0])
            }
            val owner = seg[0]; val repo = seg[1].removeSuffix(".git")
            val rest = seg.drop(2)
            val base = "repos/" + githubSeg(owner) + "/" + githubSeg(repo)
            val label = owner + "/" + repo
            when (rest.firstOrNull()) {
                null -> githubRepoTarget(owner, repo)
                "issues" -> if (rest.size >= 2 &&
                    rest[1].all { it.isDigit() })
                    GithubTarget(base + "/issues/" + rest[1],
                        label = label + " 问题 #" + rest[1])
                else GithubTarget(base + "/issues?state=open&per_page=5",
                    label = label + " 未关闭问题")
                "pull" -> if (rest.size >= 2 &&
                    rest[1].all { it.isDigit() })
                    GithubTarget(base + "/pulls/" + rest[1],
                        label = label + " 合并请求 #" + rest[1])
                else githubRepoTarget(owner, repo,
                    "链接没指到具体合并请求，下面是仓库概况")
                "pulls" -> GithubTarget(
                    base + "/pulls?state=open&per_page=5",
                    label = label + " 未合并的合并请求")
                "releases" -> if (rest.size >= 3 && rest[1] == "tag")
                    GithubTarget(base + "/releases/tags/" +
                        rest.drop(2).joinToString("/") { githubSeg(it) },
                        label = label + " 发布 " +
                            rest.drop(2).joinToString("/"))
                else GithubTarget(base + "/releases?per_page=5",
                    label = label + " 最近发布")
                "commit", "commits" -> if (rest.size >= 2)
                    GithubTarget(base + "/commits/" + githubSeg(rest[1]),
                        label = label + " 提交 " + rest[1].take(12))
                else githubRepoTarget(owner, repo)
                // blob/raw 指向具体文件：转 raw 直链读正文
                "blob", "raw" -> if (rest.size >= 3) GithubTarget("",
                    rawUrl = "https://raw.githubusercontent.com/" +
                        githubSeg(owner) + "/" + githubSeg(repo) + "/" +
                        rest.drop(1).joinToString("/") { githubSeg(it) },
                    label = label + " 文件 " +
                        rest.drop(2).joinToString("/"))
                else githubRepoTarget(owner, repo,
                    "链接没指到具体文件，下面是仓库概况")
                "tree" -> githubRepoTarget(owner, repo,
                    if (rest.size >= 2) "链接指向分支/目录「" +
                        rest.drop(1).joinToString("/") +
                        "」，下面是仓库概况" else "")
                // actions/wiki/stargazers 等子页：查仓库概况并明说
                else -> githubRepoTarget(owner, repo,
                    "链接指向仓库子页「" + rest[0] +
                        "」，下面是仓库概况")
            }
        }
    }
}

private fun githubTarget(rawText: String): GithubTarget? {
    var t = rawText.trim()
    // 模型参数没走 text/query 字段时可能是 JSON 原文：抽里面字段
    if (t.startsWith("{")) {
        fun field(k: String) = Regex(
            "\"" + k + "\"\\s*:\\s*\"([^\"]*)\"")
            .find(t)?.groupValues?.get(1)?.trim().orEmpty()
        val owner = field("owner")
        val repo = field("repo").ifEmpty { field("repository") }
        val user = field("username").ifEmpty { field("user") }
        t = listOf(field("url"), field("query"), field("text"),
            field("input")).firstOrNull { it.isNotEmpty() }
            ?: when {
                owner.isNotEmpty() && repo.isNotEmpty() ->
                    owner + "/" + repo
                user.isNotEmpty() -> user
                owner.isNotEmpty() -> owner
                else -> t
            }
    }
    // 一句话里带链接就抽链接（带不带 https:// 都认），
    // 句尾标点不算链接的一部分
    val url = githubLinkRegex.find(t)?.value
        ?.trimEnd('.', ',', ';', '。', '，', '；', '、', ')', '）')
    if (url != null) return githubTargetFromUrl(url)
    // 不是链接：剥触发词后认 owner、owner/repo、@owner
    var q = t
    listOf("GitHub查询", "github查询", "GitHub查", "github查",
        "查询", "查一下", "查查", "看一下", "看看")
        .forEach { q = q.replace(it, " ", ignoreCase = true) }
    q = q.trim().trim('：', ':', '，', ',', ' ', '。')
    val whole = Regex(
        "^@?([A-Za-z0-9][A-Za-z0-9-]{0,38})" +
            "(?:/([A-Za-z0-9_.\\-]{1,100}))?/?$")
        .matchEntire(q)
    val m = whole ?: Regex(
        "@?([A-Za-z0-9][A-Za-z0-9-]{0,38})/([A-Za-z0-9_.\\-]{1,100})")
        .find(q) ?: return null
    val owner = m.groupValues[1]
    val repo = m.groupValues.getOrElse(2) { "" }
    return if (repo.isNotEmpty()) githubRepoTarget(owner, repo)
    else GithubTarget("users/" + githubSeg(owner), label = owner)
}

/** GitHub 返回 JSON 摘成一句人话；认不出的形状给字段摘录，不编。 */
private fun githubSummarize(label: String, body: String): String {
    val trimmed = body.trim()
    if (trimmed.startsWith("[")) {
        val arr = runCatching { JSONArray(trimmed) }.getOrNull()
            ?: return label + "：返回看不懂，未汇总"
        if (arr.length() == 0) return label + "：暂无（列表是空的）"
        val lines = (0 until minOf(arr.length(), 5)).map { i ->
            val o = arr.optJSONObject(i)
            if (o == null) arr.optString(i).take(120)
            else listOf(o.optString("full_name"), o.optString("title"),
                o.optString("tag_name"), o.optString("name"),
                o.optString("login")).firstOrNull { it.isNotEmpty() }
                .orEmpty().ifEmpty { "（无标题）" } +
                o.optString("state").let {
                    if (it.isEmpty()) "" else "（" + it + "）" } +
                o.optString("html_url").let {
                    if (it.isEmpty()) "" else "\n" + it }
        }
        return label + "（本页 " + arr.length() + " 条）：\n" +
            lines.joinToString("\n").take(2000)
    }
    val j = runCatching { JSONObject(trimmed) }.getOrNull()
        ?: return label + "：\n" + trimmed.take(1500)
    val out = when {
        // 仓库
        j.has("stargazers_count") && j.optString("full_name")
            .isNotEmpty() -> j.optString("full_name") + "：" +
            j.optString("description").ifEmpty { "无简介" } +
            "，星 " + j.optInt("stargazers_count") +
            "，复刻 " + j.optInt("forks_count") +
            "，语言 " + j.optString("language").ifEmpty { "未标" } +
            "，未关闭问题 " + j.optInt("open_issues_count") +
            (if (j.optBoolean("archived")) "，已归档" else "") +
            (if (j.optBoolean("private")) "，私有仓库" else "") +
            j.optString("updated_at").let {
                if (it.isEmpty()) "" else "，最近更新 " +
                    it.substringBefore('T') } +
            j.optString("html_url").let {
                if (it.isEmpty()) "" else "\n" + it }
        // 用户/组织
        j.optString("login").isNotEmpty() &&
            (j.has("public_repos") || j.has("followers")) ->
            j.optString("login") +
                j.optString("name").let {
                    if (it.isEmpty()) "" else "（" + it + "）" } + "：" +
                j.optString("bio").let {
                    if (it.isEmpty()) "" else it.take(200) + "，" } +
                "公开仓库 " + j.optInt("public_repos") +
                " 个，关注者 " + j.optInt("followers") + " 人" +
                j.optString("html_url").let {
                    if (it.isEmpty()) "" else "\n" + it }
        // 发布
        j.optString("tag_name").isNotEmpty() -> label + "：" +
            j.optString("name").ifEmpty { j.optString("tag_name") } +
            j.optString("published_at").let {
                if (it.isEmpty()) "" else "，发布于 " +
                    it.substringBefore('T') } +
            j.optString("body").let {
                if (it.isBlank()) "" else "\n" + it.trim().take(600) } +
            j.optString("html_url").let {
                if (it.isEmpty()) "" else "\n" + it }
        // 问题/合并请求
        j.optString("title").isNotEmpty() &&
            j.optString("state").isNotEmpty() -> label + "：" +
            j.optString("title") + "（" + j.optString("state") +
            (if (j.optString("merged_at").isNotEmpty()) "，已合并"
            else "") + "，评论 " + j.optInt("comments") + " 条）" +
            j.optString("body").let {
                if (it.isBlank()) "" else "\n" + it.trim().take(600) } +
            j.optString("html_url").let {
                if (it.isEmpty()) "" else "\n" + it }
        // 提交
        j.optString("sha").isNotEmpty() &&
            j.optJSONObject("commit") != null -> {
            val c = j.optJSONObject("commit")
            label + "：" + c?.optString("message").orEmpty()
                .lineSequence().firstOrNull().orEmpty().take(200) +
                j.optString("html_url").let {
                    if (it.isEmpty()) "" else "\n" + it }
        }
        // Gist
        j.optJSONObject("files") != null -> {
            val files = j.optJSONObject("files")
            val names = mutableListOf<String>()
            val keys = files?.keys()
            if (keys != null) while (keys.hasNext()) names += keys.next()
            label + "：" + j.optString("description")
                .ifEmpty { "无简介" } + "，文件 " +
                names.take(10).joinToString("、") +
                j.optString("html_url").let {
                    if (it.isEmpty()) "" else "\n" + it }
        }
        else -> label + "：" + listOf("full_name", "name", "title",
            "login", "description", "message")
            .map { j.optString(it) }.filter { it.isNotEmpty() }
            .distinct().joinToString("，").take(800)
            .ifEmpty { trimmed.take(800) }
    }
    return out.take(4000)
}

private fun githubQuery(ctx: Context, text: String): ToolResult {
    val target = githubTarget(text) ?: return ToolResult(false,
        "没认出查谁：发 GitHub 链接、owner/repo 或用户名，" +
            "如「GitHub查 https://github.com/lxm5440-ai/AperioLite」")
    if (target.apiPath.isEmpty() && target.rawUrl.isEmpty())
        return ToolResult(false, target.note.ifEmpty {
            "这个链接查不了，未查询" })
    val token = Store(ctx).accountSecret("github")
    val url = target.rawUrl.ifEmpty {
        "https://api.github.com/" + target.apiPath }
    return try {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Aperio")
            .header("Accept", "application/vnd.github+json")
        // 令牌只发给 GitHub 自己的 https 接口/raw 域名
        // （host 精确匹配），不外泄到仿冒域名
        if (token.isNotEmpty() &&
            HostGuard.requireHttpsForKey(url, token) &&
            HostGuard.hostMatches(url, "api.github.com",
                "raw.githubusercontent.com"))
            req.header("Authorization", "Bearer " + token)
        val (code, body, rateLeft) = sharedHttp.newCall(req.build())
            .execute().use { r ->
                Triple(r.code,
                    SharedHttp.limitedTruncate(r, 512 * 1024),
                    r.header("X-RateLimit-Remaining").orEmpty())
            }
        if (code !in 200..299) {
            val apiMsg = runCatching {
                JSONObject(body).optString("message")
            }.getOrDefault("").take(160)
            val reason = when {
                code == 404 -> "GitHub 上没找到「" + target.label +
                    "」（404）：不存在，或是私有仓库且当前令牌没权限"
                code == 401 -> "GitHub 令牌无效或已过期（401），" +
                    "去账号里重新填令牌；没填令牌查公开仓库不用令牌"
                code == 403 && rateLeft == "0" ->
                    "GitHub 接口限流了（403，额度用完），过一会儿再查" +
                        if (token.isEmpty())
                            "；填上 GitHub 令牌额度更高" else ""
                code == 403 -> "GitHub 拒绝访问（403）" +
                    if (apiMsg.isEmpty()) "" else "：" + apiMsg
                code == 429 -> "GitHub 请求太频繁（429），稍后再查"
                code in 500..599 -> "GitHub 服务端出错（" + code +
                    "），稍后再查，不是查的对象不存在"
                else -> "GitHub 查询失败（" + code + "）" +
                    if (apiMsg.isEmpty()) "" else "：" + apiMsg
            }
            ToolResult(false, reason)
        } else if (target.rawUrl.isNotEmpty()) {
            // raw 文件：二进制不硬读成乱码
            val ctrl = body.count { it.code < 9 || it.code in 14..31 }
            if (body.isNotEmpty() && ctrl > body.length / 20)
                ToolResult(false, target.label +
                    " 不是文本文件，没读正文（文件存在，链接能打开）")
            else ToolResult(true, target.label + " 正文摘录：\n" +
                body.take(3500) +
                if (body.length > 3500) "\n…（只摘前 3500 字）" else "")
        } else {
            val summary = githubSummarize(target.label, body)
            ToolResult(true,
                if (target.note.isEmpty()) summary
                else target.note + "\n" + summary)
        }
    } catch (e: Exception) {
        // 网络失败明说类别，不假报「没查到」
        val reason = when (e) {
            is java.net.UnknownHostException ->
                "域名解析不了，多半没网或 DNS（域名解析）被拦"
            is java.net.SocketTimeoutException ->
                "连接超时，网络太慢或 GitHub 连不上"
            is java.net.ConnectException -> "连不上 GitHub"
            is javax.net.ssl.SSLException ->
                "加密连接失败，检查网络/代理设置"
            else -> ErrorText.of(e, "未知错误")
        }
        ToolResult(false, "GitHub 查询失败：" + reason +
            "。没查到结果，不代表「" + target.label + "」不存在")
    }
}

object BuiltinPlugins {
    private fun pack(
        id: String, name: String, tools: List<Tool>,
        essential: Boolean = false, description: String = ""
    ): Pair<PluginManifest, Plugin> = PluginManifest(id, name, "1.0.0", 1, 1,
            essential = essential, description = description) to object : Plugin {
            override val name = name; override fun tools() = tools
        }

    /** 用户代码插件：真 JS 代码，注册成工具走同一确认闸门。 */
    fun codePack(plugin: CodePlugin): Pair<PluginManifest, Plugin> =
        PluginManifest(plugin.id, plugin.name, plugin.version, 1, 1,
            permissions = listOf("代码执行"),
            essential = false,
            description = plugin.description.ifEmpty { "代码插件" },
            source = plugin.source) to object : Plugin {
            override val name = plugin.name
            override fun tools() = listOf(CodePluginTool(plugin))
        }

    fun codePlugins(store: Store): List<CodePlugin> =
        CodePluginStore.parse(store.codePluginsJson())

    fun saveCodePlugins(store: Store, list: List<CodePlugin>) {
        store.saveCodePluginsJson(CodePluginStore.toJson(list))
    }

    fun registerAll(ctx: Context, hostVersionCode: Int) {
        // 宿主版本号以已装包为准，调用方传的旧数字不算数
        val hostCode = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                .longVersionCode.toInt()
        }.getOrDefault(hostVersionCode)
        val store = Store(ctx)
        val packs = PcControlTools.packs() + listOf(
            pack("daily", "日常生活", listOf(
                SimpleTool("时间日期", "datetime",
                    "查当前时间和日期", listOf("现在几点", "今天几号", "星期几"),
                    Risk.SAFE) { _, _ ->
                    ToolResult(true,
                        SimpleDateFormat("yyyy年M月d日 EEEE HH:mm", Locale.CHINA)
                            .format(Date()))
                },
                // 问能力走本机直达真清单，不让纯聊天模型凭提示词编一份
                SimpleTool("能力清单", "capability_list",
                    "列出当前已启用的工具和直达说法",
                    listOf("你有什么功能", "你能做什么", "有哪些工具",
                        "有什么工具", "工具清单", "能力清单", "你会什么"),
                    Risk.SAFE) { _, _ ->
                    val names = (defaultTools().map { it.safe().name } +
                        PluginRegistry.activeTools().map { it.safe().name })
                        .distinct()
                    ToolResult(true, "当前已启用 " + names.size + " 个工具：\n" +
                        names.chunked(6).joinToString("\n") {
                            it.joinToString("、")
                        } + "\n直接说触发词就能用，如「搜索新闻」" +
                        "「打开微信」「查看附近的酒店」。" +
                        "纯聊天模型不会自己调用工具，直达说法照常用。")
                })),
            pack("web", "网页搜索", listOf(SimpleTool("网页搜索", "web_search",
                "联网搜索并返回结果摘要",
                listOf("搜索", "搜一下", "网上查", "联网查", "帮我搜"),
                Risk.SAFE) { _, t ->
                var q = t.trim()
                listOf("帮我搜索", "帮我搜一下", "帮我搜", "联网搜索",
                    "网上搜索", "联网查一下", "网上查一下", "联网查",
                    "网上查", "搜一下", "搜索", "查一下")
                    .forEach { q = q.replace(it, "") }
                q = q.trim().trim('：', ':', ' ')
                val cached = searchCache?.takeIf { it.first == q &&
                    System.currentTimeMillis() - it.second.first < 60_000 }
                    ?.second?.second
                if (q.isEmpty()) ToolResult(false, "说清搜什么，如「搜索新闻」")
                else if (cached != null) ToolResult(true, cached)
                else try {
                    val client = sharedHttp
                    val req = Request.Builder()
                        .url("https://www.bing.com/search?format=rss&q=" +
                            URLEncoder.encode(q, "UTF-8"))
                        .header("User-Agent", "Mozilla/5.0 Aperio").build()
                    val body = client.newCall(req).execute().use {
                        if (!it.isSuccessful) "" else SharedHttp.limitedTruncate(it, 512 * 1024) }
                    fun clean(x: String) = x.replace(Regex("<[^>]+>"), "")
                        .replace("&amp;", "&").replace("&lt;", "<")
                        .replace("&gt;", ">").replace("&quot;", "\"")
                        .replace("&#39;", "'").trim()
                    val items = Regex(
                        "<item>.*?<title>(.*?)</title>.*?<link>(.*?)</link>" +
                            "(?:.*?<description>(.*?)</description>)?",
                        setOf(RegexOption.DOT_MATCHES_ALL))
                        .findAll(body).take(5).map { m ->
                            clean(m.groupValues[1]) + "\n" +
                                clean(m.groupValues[3]).take(160) + "\n" +
                                clean(m.groupValues[2])
                        }.toList()
                    if (items.isEmpty())
                        ToolResult(false, "没搜到「$q」，换个说法再试")
                    else {
                        val out = "搜索「$q」：\n" + items.joinToString("\n\n")
                        searchCache = q to (System.currentTimeMillis() to out)
                        ToolResult(true, out)
                    }
                } catch (_: Exception) {
                    ToolResult(false, "搜索失败，检查网络")
                } })),
            pack("system", "系统工具", listOf(SimpleTool("系统状态", "system_status",
                "电量、充电、存储、内存和网络", listOf("电量", "存储空间", "系统状态"),
                Risk.SAFE) { ctx, _ ->
                val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val charging = bm.isCharging
                val stat = StatFs(Environment.getDataDirectory().path)
                val freeGb = stat.availableBytes / 1024 / 1024 / 1024
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
                val freeMem = mi.availMem / 1024 / 1024
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
                    as ConnectivityManager
                val caps = runCatching {
                    cm.getNetworkCapabilities(cm.activeNetwork)
                }.getOrNull()
                val net = when {
                    caps == null -> "无网络"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                    else -> "已联网"
                }
                ToolResult(true, "电量 " +
                    (if (level in 0..100) level.toString() + "%" else "未知") +
                    (if (charging) "（充电中）" else "") +
                    "，可用存储约 " + freeGb + "GB，可用内存约 " + freeMem +
                    "MB，网络 " + net) })),
            pack("document", "文档", listOf(SimpleTool("生成文档", "make_doc",
                "把内容存成文档到下载目录", listOf("生成文档", "存成文件")) { ctx, t ->
                val body = t.replace("生成文档", "").replace("存成文件", "")
                    .trim().trim('：', ':', ' ')
                if (body.isEmpty()) ToolResult(false, "说清文档内容，如「生成文档：……」")
                else try {
                    val title = body.lineSequence().firstOrNull().orEmpty()
                        .replace(Regex("[\\\\/:*?\"<>|\\s]+"), "-").take(24)
                        .ifBlank { "文档" }
                    val name = title + "-" +
                        SimpleDateFormat("MMdd-HHmm", Locale.CHINA).format(Date()) + ".txt"
                    if (Build.VERSION.SDK_INT >= 29) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, name)
                            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                            put(MediaStore.Downloads.RELATIVE_PATH,
                                Environment.DIRECTORY_DOWNLOADS)
                        }
                        val uri = ctx.contentResolver.insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("insert")
                        ctx.contentResolver.openOutputStream(uri)?.use {
                            it.write(body.toByteArray(Charsets.UTF_8)) }
                            ?: throw IllegalStateException("write")
                    } else {
                        val dir = Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
                        File(dir, name).writeText(body)
                    }
                    ToolResult(true, "已存到下载目录：" + name)
                } catch (_: Exception) {
                    ToolResult(false, "文档没存上，检查存储权限")
                } })),
            pack("notifications", "通知", listOf(SimpleTool("最近通知",
                "recent_notifications", "查看最近收到的通知",
                listOf("最近通知", "有什么通知", "查看通知"), Risk.SAFE) { ctx, _ ->
                if (!ApNotificationListener.running)
                    ToolResult(false,
                        "通知读取没开，先去设置→权限开启，未读取")
                else {
                    val list = ApNotificationListener.snapshot().take(10)
                    if (list.isEmpty()) ToolResult(true, "最近没有通知")
                    else ToolResult(true, "最近通知：\n" + list.joinToString("\n") {
                        val label = runCatching {
                            val pm = ctx.packageManager
                            pm.getApplicationLabel(
                                pm.getApplicationInfo(it.first, 0)).toString()
                        }.getOrDefault(it.first)
                        label + "：" + listOf(it.second, it.third)
                            .filter { x -> x.isNotBlank() }.joinToString(" ")
                    })
                } })),
            pack("terminal", "终端", listOf(SimpleTool("终端", "terminal",
                "常用命令都能跑，curl/wget 下载到下载目录，危险命令直接执行" +
                    "（方式/超时在设置→手机终端配置）。只传英文命令，" +
                    "删/找/移动文件用文件管理工具，不要把中文句子当命令",
                listOf("终端执行", "运行命令"), Risk.CONFIRM,
                describeFn = { t ->
                    val cmd = t.replace("终端执行", "").replace("运行命令", "").trim()
                    val (danger, reason) = TerminalEngine.dangerOf(cmd)
                    when (danger) {
                        TerminalEngine.Danger.BLOCKED ->
                            "这条命令会被拒绝（" + reason + "）：\n" + cmd
                        TerminalEngine.Danger.CONFIRM ->
                            "在终端执行（" + reason + "）：\n" + cmd
                        else -> "终端执行：" + cmd
                    }
                }) { ctx, t ->
                val cmd = t.replace("终端执行", "").replace("运行命令", "").trim()
                if (cmd.isEmpty()) {
                    ToolResult(false, "说清命令，如「终端执行 ls」")
                } else if (TerminalEngine.dangerOf(cmd).first ==
                    TerminalEngine.Danger.BLOCKED) {
                    // Termux 方式也一样拦毁灭性命令,不绕过
                    ToolResult(false, TerminalEngine.dangerOf(cmd).second)
                } else {
                    val store = Store(ctx)
                    // 默认工作目录就是下载目录
                    val workDirPath = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS).absolutePath
                    val cwd = File(workDirPath).takeIf { it.isDirectory }
                        ?: ctx.filesDir
                    if (store.terminalMode == "termux" &&
                        !TerminalEngine.isDownload(cmd)) {
                        val installed = runCatching {
                            ctx.packageManager.getPackageInfo("com.termux", 0); true
                        }.getOrDefault(false)
                        if (!installed) {
                            ToolResult(false, "已选 Termux 但没装：去设置→手机终端" +
                                "切回内置终端，未执行")
                        } else try {
                            val intent = Intent("com.termux.RUN_COMMAND").apply {
                                setClassName("com.termux",
                                    "com.termux.app.RunCommandService")
                                putExtra("com.termux.RUN_COMMAND_PATH",
                                    "/data/data/com.termux/files/usr/bin/sh")
                                putExtra("com.termux.RUN_COMMAND_ARGUMENTS",
                                    arrayOf("-c", cmd))
                                putExtra("com.termux.RUN_COMMAND_WORKDIR",
                                    cwd.absolutePath)
                                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                            }
                            ctx.startService(intent)
                            ToolResult(true, "已发给 Termux 执行「" + cmd + "」")
                        } catch (_: Exception) {
                            ToolResult(false, "Termux 没授权外部应用：去设置→手机终端" +
                                "按步骤配置后重启 Termux，未执行")
                        }
                    } else {
                        val timeout = if (TerminalEngine.isDownload(cmd))
                            maxOf(store.terminalTimeoutSec,
                                com.xlm.aperiolite.core.ShellTimeouts
                                    .TERMINAL_DOWNLOAD_MIN_SEC)
                        else store.terminalTimeoutSec
                        val r = TerminalEngine.run(ctx, cmd, cwd, timeout)
                        ToolResult(r.ok, r.text)
                    }
                }
            })),
            pack("account", "账号查询", listOf(SimpleTool("GitHub查询", "github_query",
                "查询 GitHub 用户/仓库/问题/发布/文件：发 github.com 链接（带路径锚点也行）、" +
                    "api.github.com 或 raw 链接、owner/repo、用户名都行；填了令牌就带令牌查",
                listOf("GitHub查", "github查", "GitHub查询", "github查询"),
                Risk.SAFE) { ctx, t -> githubQuery(ctx, t) })),
            // 插件宁缺毋滥：只加日常真好用、稳定、无需额外权限的
            pack("clipboard", "剪贴板", listOf(
                SimpleTool("读剪贴板", "clipboard_read", "读剪贴板内容",
                    listOf("剪贴板有什么", "读剪贴板"), Risk.SAFE) { ctx, _ ->
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    val t = cm.primaryClip?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
                    if (t.isBlank()) ToolResult(true, "剪贴板是空的")
                    else ToolResult(true, "剪贴板：" + t.take(1000))
                },
                SimpleTool("写剪贴板", "clipboard_write", "把文字复制到剪贴板",
                    listOf("复制到剪贴板")) { ctx, t ->
                    val body = t.replace("复制到剪贴板", "").trim()
                        .trim('：', ':', ' ')
                    if (body.isEmpty()) ToolResult(false, "说清复制什么")
                    else {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData
                            .newPlainText("Aperio", body))
                        ToolResult(true, "已复制到剪贴板")
                    }
                })),
            pack("devicectl", "设备控制", listOf(
                SimpleTool("手电筒", "flashlight", "开关手电筒",
                    listOf("打开手电筒", "关闭手电筒", "开手电筒", "关手电筒")) action@{ ctx, t ->
                    try {
                        val cm = ctx.getSystemService(Context.CAMERA_SERVICE)
                            as android.hardware.camera2.CameraManager
                        val id = cm.cameraIdList.firstOrNull { cid ->
                            cm.getCameraCharacteristics(cid).get(
                                android.hardware.camera2.CameraCharacteristics
                                    .FLASH_INFO_AVAILABLE) == true
                        } ?: return@action ToolResult(false, "这台手机没闪光灯")
                        val on = when {
                            "关" in t -> false
                            "开" in t -> true
                            else -> return@action ToolResult(false,
                                "说清「打开手电筒」还是「关闭手电筒」")
                        }
                        cm.setTorchMode(id, on)
                        ToolResult(true, if (on) "手电筒已打开" else "手电筒已关闭")
                    } catch (_: Exception) {
                        ToolResult(false, "手电筒开关失败，可能正被相机占用")
                    }
                },
                SimpleTool("音量", "volume", "调媒体音量大小/静音",
                    listOf("音量调到", "音量最大", "静音", "取消静音")) action@{ ctx, t ->
                    val am = ctx.getSystemService(Context.AUDIO_SERVICE)
                        as android.media.AudioManager
                    val stream = android.media.AudioManager.STREAM_MUSIC
                    val max = am.getStreamMaxVolume(stream)
                    val pct = Regex("(\\d{1,3})").find(t)?.groupValues?.get(1)
                        ?.toIntOrNull()
                    val target = when {
                        "取消静音" in t -> max / 2
                        "静音" in t -> 0
                        "最大" in t -> max
                        pct != null -> (max * pct.coerceIn(0, 100) / 100)
                        else -> return@action ToolResult(false,
                            "说清音量，如「音量调到50」")
                    }
                    am.setStreamVolume(stream, target, 0)
                    val nowVol = am.getStreamVolume(stream)
                    ToolResult(true, "媒体音量已调到 " +
                        (nowVol * 100 / max.coerceAtLeast(1)) + "%")
                })),
            pack("calc", "计算换算", listOf(SimpleTool("计算", "calculator",
                "四则运算和常用单位换算", listOf("计算", "等于多少", "换算"),
                Risk.SAFE) action@{ _, t ->
                val expr = t.replace("计算", "").replace("等于多少", "")
                    .replace("换算", "").trim().trim('：', ':', ' ', '？', '?')
                // 单位换算：公里/米、斤/公斤、摄氏/华氏、MB/GB
                val conv = Regex("([0-9.]+)\\s*(公里|千米|米|厘米|英寸|斤|公斤|千克|磅|亩|平方米|小时|分钟|摄氏度|华氏度|MB|GB)")
                    .find(expr)
                if (conv != null) {
                    val v = conv.groupValues[1].toDoubleOrNull()
                    if (v != null) {
                        val out = when (conv.groupValues[2]) {
                            "公里", "千米" -> "$v 公里 = ${v * 1000} 米"
                            "米" -> "$v 米 = ${v / 1000} 公里"
                            "斤" -> "$v 斤 = ${v / 2} 公斤"
                            "公斤", "千克" -> "$v 公斤 = ${v * 2} 斤"
                            "摄氏度" -> "$v 摄氏度 = ${v * 9 / 5 + 32} 华氏度"
                            "华氏度" -> "$v 华氏度 = ${(v - 32) * 5 / 9} 摄氏度"
                            "厘米" -> "$v 厘米 = ${v / 2.54} 英寸"
                            "英寸" -> "$v 英寸 = ${v * 2.54} 厘米"
                            "磅" -> "$v 磅 = ${v * 0.4536} 公斤"
                            "亩" -> "$v 亩 = ${v * 666.67} 平方米"
                            "平方米" -> "$v 平方米 = ${v / 666.67} 亩"
                            "小时" -> "$v 小时 = ${v * 60} 分钟"
                            "分钟" -> "$v 分钟 = ${v / 60} 小时"
                            "MB" -> "$v MB = ${v / 1024} GB"
                            else -> "$v GB = ${v * 1024} MB"
                        }
                        return@action ToolResult(true, out)
                    }
                }
                // 安全四则：只允许数字和 + - * / ( ) .，递归下降求值
                val clean = expr.replace("×", "*").replace("÷", "/")
                    .replace("＋", "+").replace("－", "-").replace(" ", "")
                if (clean.isEmpty() || !clean.all { it in "0123456789+-*/()." })
                    return@action ToolResult(false,
                        "说清算式，如「计算 12*8+5」或「换算 3公里」")
                var pos = 0
                // 局部函数不提升、互递归不能前向引用：parseExpr 先占位后赋值
                var parseExpr: () -> Double = { 0.0 }
                fun peek(): Char? = clean.getOrNull(pos)
                fun parseFactor(): Double {
                    if (peek() == '(') {
                        pos++; val v = parseExpr()
                        if (peek() == ')') pos++
                        return v
                    }
                    if (peek() == '-') { pos++; return -parseFactor() }
                    val start = pos
                    while (peek()?.let { it.isDigit() || it == '.' } == true) pos++
                    return clean.substring(start, pos).toDouble()
                }
                fun parseTerm(): Double {
                    var v = parseFactor()
                    while (peek() == '*' || peek() == '/') {
                        val op = clean[pos++]; val r = parseFactor()
                        if (op == '/' && r == 0.0)
                            throw ArithmeticException("div0")
                        v = if (op == '*') v * r else v / r
                    }
                    return v
                }
                parseExpr = {
                    var v = parseTerm()
                    while (peek() == '+' || peek() == '-') {
                        val op = clean[pos++]; val r = parseTerm()
                        v = if (op == '+') v + r else v - r
                    }
                    v
                }
                try {
                    val v = parseExpr()
                    if (pos != clean.length)
                        throw ArithmeticException("trailing")
                    val out = if (v == v.toLong().toDouble()) v.toLong().toString()
                        else String.format(Locale.CHINA, "%.4f", v)
                            .trimEnd('0').trimEnd('.')
                    ToolResult(true, expr + " = " + out)
                } catch (_: Exception) {
                    ToolResult(false, "算式不对或除以零，未计算")
                }
            })),
            pack("notes", "随手记", listOf(SimpleTool("随手记", "quick_note",
                "记一句话/看最近记录", listOf("记一下", "随手记", "看记录")) { ctx, t ->
                val f = File(ctx.filesDir, "quick-notes.txt")
                if ("看记录" in t) {
                    val lines = if (f.exists()) f.readLines()
                        .filter { it.isNotBlank() }.takeLast(10) else emptyList()
                    if (lines.isEmpty()) ToolResult(true, "还没有记录")
                    else ToolResult(true, "最近记录：\n" + lines.joinToString("\n"))
                } else {
                    val body = t.replace("记一下", "").replace("随手记", "")
                        .trim().trim('：', ':', ' ')
                    if (body.isEmpty()) ToolResult(false, "说清记什么")
                    else {
                        val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
                            .format(Date())
                        f.appendText(stamp + " " + body.take(500) + "\n")
                        ToolResult(true, "已记下：" + body.take(60) +
                            if (body.length > 500) "（只存前500字）" else "")
                    }
                }
            })),
            // 手机端对照 AP1 补齐：只加日常真好用、稳定、无需额外危险权限的；
            // 拨号/短信只打开系统界面填好，不直接拨出/发出，用户最后确认
            pack("phone", "电话短信导航", listOf(
                SimpleTool("拨号", "dial", "打开拨号盘并填好号码，不直接拨出",
                    listOf("拨打", "打电话给", "拨号")) { ctx, t ->
                    val num = Regex("[0-9+]{3,20}").find(
                        t.replace(" ", "").replace("-", ""))?.value.orEmpty()
                    if (num.isEmpty()) ToolResult(false, "说清号码，如「拨打10086」")
                    else openUrl(ctx, "tel:" + num, "已打开拨号盘，号码 " + num + "，确认再拨",
                        "拨号盘打不开，未执行")
                },
                SimpleTool("发短信", "sms_compose", "打开短信界面填好号码，不直接发出",
                    listOf("发短信给", "给号码发短信")) { ctx, t ->
                    val num = Regex("[0-9+]{3,20}").find(
                        t.replace(" ", "").replace("-", ""))?.value.orEmpty()
                    if (num.isEmpty()) ToolResult(false, "说清号码，如「发短信给10086」")
                    else {
                        // 号码后面的话当短信正文带过去,不让人重打
                        val body = t.substringAfter(num).trim()
                            .trim('：', ':', '，', ',', ' ')
                        val uri = "smsto:" + num + if (body.isNotEmpty())
                            "?body=" + URLEncoder.encode(body, "UTF-8")
                            .replace("+", "%20") else ""
                        openUrl(ctx, uri,
                            "已打开短信界面" +
                                if (body.isNotEmpty()) "，正文已填好，确认再发"
                                else "，写好确认再发",
                            "短信界面打不开，未执行")
                    }
                },
                SimpleTool("导航", "navigate", "打开地图找目的地或附近地点",
                    listOf("导航到", "带我去", "导航去"),
                    describeFn = { t ->
                        val dest = navigationDest(t)
                        if (nearbyPlaceQuery(t).isNotEmpty())
                            "打开地图找附近「" + dest + "」？"
                        else "打开地图找「" + dest + "」？"
                    }) { ctx, t ->
                    val dest = navigationDest(t)
                    if (dest.isEmpty())
                        ToolResult(false, "说清去哪，如「导航到火车站」")
                    else {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(
                            "geo:0,0?q=" + URLEncoder.encode(dest, "UTF-8")
                                .replace("+", "%20")))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        // 明说用高德/百度/腾讯地图就真挑那个应用，
                        // 找不到明说未执行，不拿别的地图冒充
                        val mapApp = listOf("高德", "百度地图", "腾讯地图")
                            .firstOrNull { it in t }
                        val picked = if (mapApp == null) true else {
                            val hit = runCatching {
                                ctx.packageManager
                                    .queryIntentActivities(intent, 0)
                                    .firstOrNull { info ->
                                        val label = runCatching {
                                            info.loadLabel(ctx.packageManager)
                                                .toString()
                                        }.getOrDefault("")
                                        val pkg = info.activityInfo.packageName
                                        label.contains(mapApp) ||
                                            (mapApp == "高德" &&
                                                "autonavi" in pkg) ||
                                            (mapApp == "百度地图" &&
                                                "baidu" in pkg) ||
                                            (mapApp == "腾讯地图" &&
                                                "tencent" in pkg)
                                    }
                            }.getOrNull()
                            if (hit == null) false else {
                                intent.setPackage(
                                    hit.activityInfo.packageName); true
                            }
                        }
                        if (!picked) ToolResult(false,
                            "没找到能打开地图的「" + mapApp + "」，未执行")
                        else try {
                            ctx.startActivity(intent)
                            ToolResult(true,
                                if (nearbyPlaceQuery(t).isNotEmpty())
                                    "已打开" + (mapApp ?: "地图") + "找附近「" +
                                        dest + "」，按距离和评分看，" +
                                        "性价比和环境以地图评价为准"
                                else "已打开" + (mapApp ?: "地图") +
                                    "找「" + dest + "」")
                        } catch (_: Exception) {
                            ToolResult(false, "地图打不开，未执行")
                        }
                    }
                },
                SimpleTool("分享文字", "share_text", "把文字分享到其他应用",
                    listOf("分享文字", "分享这段")) { ctx, t ->
                    val body = t.replace("分享文字", "").replace("分享这段", "")
                        .trim().trim('：', ':', ' ')
                    if (body.isEmpty()) ToolResult(false, "说清分享什么")
                    else try {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, body)
                        }
                        ctx.startActivity(Intent.createChooser(send, "分享")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开分享，选应用发送")
                    } catch (_: Exception) { ToolResult(false, "分享打不开，未执行") }
                })),
            pack("media", "音乐控制", listOf(SimpleTool("音乐控制", "media_control",
                "暂停/继续/下一首/上一首当前音乐",
                listOf("暂停音乐", "继续播放", "下一首", "上一首", "播放音乐")) { ctx, t ->
                val am = ctx.getSystemService(Context.AUDIO_SERVICE)
                    as android.media.AudioManager
                val code = when {
                    "下一首" in t -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT
                    "上一首" in t -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    "暂停" in t -> android.view.KeyEvent.KEYCODE_MEDIA_PAUSE
                    "播放" in t || "继续" in t ->
                        android.view.KeyEvent.KEYCODE_MEDIA_PLAY
                    else -> -1
                }
                if (code < 0) ToolResult(false,
                    "没听清音乐动作，说「暂停音乐/继续播放/下一首」")
                else if (!am.isMusicActive &&
                    code != android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
                    ToolResult(false, "现在没在放音乐，未执行")
                else {
                    am.dispatchMediaKeyEvent(android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN, code))
                    am.dispatchMediaKeyEvent(android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_UP, code))
                    ToolResult(true, "已发送音乐控制：" + t.trim().take(20))
                }
            })),
            pack("screenshot", "截屏保存", listOf(SimpleTool("截屏保存", "screenshot_save",
                "截当前屏存到相册 Aperio 文件夹（通道择优）",
                listOf("截屏保存", "保存截屏", "截图保存")) { ctx, _ ->
                if (com.xlm.aperiolite.core.ChannelPolicy.bestShellChannel() == null)
                    com.xlm.aperiolite.core.ChannelPolicy.tryRestoreRoot(ctx)
                val bytes = com.xlm.aperiolite.core.ChannelPolicy
                    .captureScreenPng()?.second
                if (bytes == null) ToolResult(false,
                    "截不了屏：根/Shizuku 任一去设置→权限开启，未保存")
                else try {
                    val name = "Aperio-" + SimpleDateFormat("MMdd-HHmmss",
                        Locale.CHINA).format(Date()) + ".png"
                    if (Build.VERSION.SDK_INT >= 29) {
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, name)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                            put(MediaStore.Images.Media.RELATIVE_PATH,
                                Environment.DIRECTORY_PICTURES + "/Aperio")
                        }
                        val uri = ctx.contentResolver.insert(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("insert")
                        ctx.contentResolver.openOutputStream(uri)?.use {
                            it.write(bytes) } ?: throw IllegalStateException("write")
                    } else {
                        val dir = File(Environment
                            .getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_PICTURES), "Aperio")
                            .apply { mkdirs() }
                        File(dir, name).writeBytes(bytes)
                    }
                    ToolResult(true, "截屏已存到相册 Aperio 文件夹：" + name)
                } catch (_: Exception) { ToolResult(false, "截屏没存上，检查存储权限") }
            })),
            pack("webread", "读链接", listOf(SimpleTool("读链接", "read_url",
                "打开链接读正文摘录，不跳浏览器",
                listOf("读链接", "打开链接读"), Risk.SAFE) { _, t ->
                val url = Regex("https?://[^\\s，。）)】》\"']+")
                    .find(t)?.value.orEmpty()
                if (url.isEmpty()) ToolResult(false, "把链接发我，如「读链接 https://…」")
                else try {
                    // SSRF 私网闸门：字面量（含整数/十六进制写法）
                    // 与域名解析都查；跳转手动跟、每跳复查，防
                    // 公网链接 302 跳进路由器/局域网
                    fun publicOk(u: String): Boolean {
                        val uri = runCatching { java.net.URI(u) }
                            .getOrNull() ?: return false
                        val scheme = uri.scheme?.lowercase()
                        if (scheme != "http" && scheme != "https")
                            return false
                        if (!uri.userInfo.isNullOrEmpty()) return false
                        val host = uri.host.orEmpty()
                        return host.isNotEmpty() &&
                            !HostGuard.resolvesToPrivate(host)
                    }
                    if (!publicOk(url)) throw SecurityException()
                    val client = sharedHttp.newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false).build()
                    var cur = url
                    var code = 0
                    var raw = ""
                    var hops = 0
                    while (true) {
                        val req = Request.Builder().url(cur)
                            .header("User-Agent", "Mozilla/5.0 Aperio")
                            .build()
                        val loc = client.newCall(req).execute().use { r ->
                            code = r.code
                            if (code in 300..399) {
                                r.header("Location")
                            } else {
                                // 限读 512KB,不全量进内存
                                val bytes = r.body?.byteStream()
                                    ?.use { input ->
                                        val buf = ByteArray(512 * 1024)
                                        var total = 0
                                        while (total < buf.size) {
                                            val n = input.read(buf, total,
                                                buf.size - total)
                                            if (n < 0) break
                                            total += n
                                        }
                                        buf.copyOf(total)
                                    } ?: ByteArray(0)
                                raw = String(bytes, Charsets.UTF_8)
                                null
                            }
                        }
                        if (loc == null) break
                        if (++hops > 3) { code = 0; break }
                        cur = runCatching {
                            java.net.URI(cur).resolve(loc).toString()
                        }.getOrDefault("")
                        if (!publicOk(cur)) throw SecurityException()
                    }
                    if (code !in 200..299) ToolResult(false, "链接打不开（" + code + "）")
                    else {
                        val text = raw
                            .replace(Regex("(?is)<script.*?</script>"), " ")
                            .replace(Regex("(?is)<style.*?</style>"), " ")
                            .replace(Regex("(?i)<br[^>]*>|</p>|</div>|</li>"), "\n")
                            .replace(Regex("<[^>]+>"), " ")
                            .replace("&amp;", "&").replace("&lt;", "<")
                            .replace("&gt;", ">").replace("&quot;", "\"")
                            .replace("&#39;", "'").replace("&nbsp;", " ")
                            .lines().map { it.trim() }.filter { it.length > 1 }
                            .distinct().joinToString("\n").take(3500)
                        if (text.isBlank()) ToolResult(false, "链接里没读到正文")
                        else ToolResult(true, "链接正文：\n" + text)
                    }
                } catch (_: SecurityException) { ToolResult(false,
                    "内网/本机地址不读，未执行")
                } catch (_: Exception) { ToolResult(false, "读链接失败，检查网络") }
            })),
            pack("files", "文件管理", listOf(
                SimpleTool("找文件", "find_file",
                    "在手机存储里按名字或类型找文件，如找 apk 安装包、找文件 名字、最近下载",
                    listOf("找文件", "下载目录有什么", "最近下载"), Risk.SAFE) { _, t ->
                    // 类型词：说 apk/安装包就按扩展名找全机，不只下载目录顶层
                    val lower = t.lowercase()
                    val ext = when {
                        "apk" in lower || "安装包" in t -> "apk"
                        "zip" in lower || "压缩包" in t -> "zip"
                        "pdf" in lower -> "pdf"
                        else -> ""
                    }
                    var kw = t.replace("找文件", "").replace("下载目录有什么", "")
                        .replace("最近下载", "")
                    if (ext.isNotEmpty()) kw = ""
                    else kw = kw.trim().trim('：', ':', ' ')
                    val root = storageRoot()
                    val download = downloadDir()
                    if (root == null || !root.canRead()) {
                        ToolResult(false,
                            "读不了手机存储：去设置→权限开「文件访问」再试")
                    } else {
                        // 与删文件共用同一套扫描边界，列得出的就删得掉
                        val r = if (ext.isEmpty() && kw.isEmpty()) {
                            val kids = download?.listFiles()
                                ?.filter { it.isFile } ?: emptyList()
                            ScanResult(kids, false, true)
                        } else scanStorage(root,
                            if (ext.isNotEmpty()) setOf(ext) else emptySet(),
                            kw)
                        val sorted = r.files.sortedByDescending {
                            it.lastModified() }
                        val label = when {
                            ext.isNotEmpty() -> ext.uppercase() + " 文件"
                            kw.isNotEmpty() -> "带「" + kw + "」的文件"
                            else -> "最近下载"
                        }
                        if (sorted.isEmpty()) ToolResult(true,
                            "手机存储里没找到" + label +
                                "（已扫下载、文档等常用目录）")
                        else ToolResult(true,
                            "找到 " + sorted.size + " 个" + label +
                                "，最近的在前：\n" +
                                sorted.take(30).joinToString("\n") { f ->
                                    f.name + "（" + fmtFileSize(f.length()) +
                                        "）\n  " + relPath(f)
                                } + (if (sorted.size > 30)
                                    "\n…还有 " + (sorted.size - 30) +
                                        " 个没列" else "") +
                                if (ext.isNotEmpty())
                                    "\n要删就说「删除全部" + ext +
                                        "」，我直接删" else "")
                    }
                },
                SimpleTool("删文件", "delete_files",
                    "删除手机存储里的文件：按类型批量删（如删除下载目录里全部apk安装包）、" +
                        "按路径删（如删除 /Download/a.apk）、按名字删（如删除文件 报告.pdf）。" +
                        "用户刚列完文件说「全部删除」时，把范围写进 text，如「删除下载目录里全部apk」。" +
                        "删文件用这个，不要把中文句子丢给终端",
                    listOf("删除文件", "删掉文件", "删除安装包", "清理安装包",
                        "删除apk", "删掉apk")) { ctx, t ->
                    runDeleteFiles(ctx, t)
                },
                SimpleTool("列目录", "list_files",
                    "列出手机存储某个目录里的文件，如列目录 下载目录、列出目录 /Download",
                    listOf("列目录", "列出目录", "目录里有什么", "文件夹里有什么"),
                    Risk.SAFE) { _, t ->
                    val root = storageRoot()
                    val dir = pathsInText(t).firstNotNullOfOrNull {
                        resolveStoragePath(it) } ?: dirWordInText(t) ?: root
                    if (root == null || dir == null || !dir.canRead())
                        ToolResult(false,
                            "读不了这个目录：去设置→权限开「文件访问」再试")
                    else if (!dir.isDirectory)
                        ToolResult(false, relPath(dir) + " 不是目录")
                    else {
                        val kids = (dir.listFiles() ?: emptyArray())
                            .filter { !it.name.startsWith(".") }
                            .sortedWith(compareByDescending<File> {
                                it.isDirectory }
                                .thenByDescending { it.lastModified() })
                        if (kids.isEmpty())
                            ToolResult(true, relPath(dir) + " 是空的")
                        else ToolResult(true,
                            relPath(dir) + " 里有 " + kids.size + " 项：\n" +
                                kids.take(50).joinToString("\n") { f ->
                                    if (f.isDirectory) "📁 " + f.name + "/"
                                    else f.name + "（" +
                                        fmtFileSize(f.length()) + "）"
                                } + if (kids.size > 50)
                                    "\n…还有 " + (kids.size - 50) +
                                        " 项没列" else "")
                    }
                },
                SimpleTool("读文件", "read_file",
                    "读取手机存储里一个文本文件的内容，如读文件 报告.txt、读文件 /Download/a.txt",
                    listOf("读文件", "读取文件", "查看文件内容", "看文件内容"),
                    Risk.SAFE) { _, t ->
                    val f = locateFile(t)
                    if (f == null || !f.isFile) ToolResult(false,
                        "没找到这个文件，说清名字或路径，如「读文件 报告.txt」")
                    else {
                        // 只读前 256KB：大文件全量进内存会爆，
                        // 展示本就只取前 8000 字
                        val bytes = runCatching {
                            f.inputStream().use { input ->
                                val buf = ByteArray(256 * 1024)
                                var total = 0
                                while (total < buf.size) {
                                    val n = input.read(buf, total,
                                        buf.size - total)
                                    if (n < 0) break
                                    total += n
                                }
                                buf.copyOf(total)
                            }
                        }.getOrNull()
                        when {
                            bytes == null -> ToolResult(false,
                                "读不了 " + relPath(f) + "，可能没权限")
                            bytes.take(4096).any { it == 0.toByte() } ->
                                ToolResult(false, relPath(f) +
                                    " 不是文本文件，读不了内容（" +
                                    fmtFileSize(f.length()) + "）")
                            else -> {
                                val text = String(bytes, Charsets.UTF_8)
                                ToolResult(true, relPath(f) + " 内容：\n" +
                                    text.take(8000) +
                                    if (text.length > 8000)
                                        "\n…后面还有 " +
                                            (text.length - 8000) +
                                            " 字没显示" else "")
                            }
                        }
                    }
                },
                SimpleTool("写文件", "write_file",
                    "把内容写进手机存储的文件，如写文件 备忘.txt：内容；" +
                        "说追加就追加，不说就覆盖；没写目录默认存下载目录",
                    listOf("写文件", "写入文件", "写到文件")) { _, t ->
                    val root = storageRoot()
                    val name = Regex(
                        "[\\w\\-\\u4e00-\\u9fa5]+\\.[a-zA-Z0-9]{1,5}\\b")
                        .find(t)?.value
                    val content = t.substringAfter('：', "")
                        .ifEmpty { t.substringAfter(':', "") }
                    if (root == null || name == null || content.isEmpty())
                        ToolResult(false,
                            "这样说：「写文件 备忘.txt：要写的内容」")
                    else {
                        val dir = dirWordInText(t) ?: downloadDir() ?: root
                        val f = pathsInText(t).firstNotNullOfOrNull {
                            resolveStoragePath(it) } ?: File(dir, name)
                        try {
                            f.parentFile?.mkdirs()
                            if ("追加" in t) f.appendText(content)
                            else f.writeText(content)
                            ToolResult(true, "已写入 " + relPath(f) +
                                "（" + fmtFileSize(f.length()) + "）")
                        } catch (_: Exception) {
                            ToolResult(false, "写不进去 " + relPath(f) +
                                "，检查文件访问权限，未写入")
                        }
                    }
                },
                SimpleTool("移动文件", "move_file",
                    "移动或重命名手机存储里的文件，如把 a.txt 移动到下载目录、" +
                        "移动文件 /Download/a.txt 到 /Documents/",
                    listOf("移动文件", "移走文件")) { ctx, t ->
                    val src = locateFile(t)
                    val destDir = pathsInText(t).mapNotNull {
                        resolveStoragePath(it) }
                        .firstOrNull { it != src && it.isDirectory }
                        ?: dirWordInText(t)
                    if (src == null || !src.exists())
                        ToolResult(false,
                            "没找到要移动的文件，说清名字或路径")
                    else if (destDir == null)
                        ToolResult(false,
                            "说清移动到哪，如「把 " + src.name +
                                " 移动到下载目录」")
                    else try {
                        destDir.mkdirs()
                        val dest = uniqueDest(destDir, src.name)
                        // 跨目录 rename 不成时复制后删源
                        val ok = src.renameTo(dest) || runCatching {
                            src.copyTo(dest, overwrite = false)
                            deleteOneFile(ctx, src)
                        }.getOrDefault(false)
                        if (ok && dest.exists() && !src.exists())
                            ToolResult(true, "已移动到 " + relPath(dest))
                        else if (dest.exists()) {
                            // 复制成功但源还在：删源，删不掉明说变成复制
                            val gone = runCatching { src.delete() }
                                .getOrDefault(false)
                            if (gone) ToolResult(true,
                                "已移动到 " + relPath(dest))
                            else ToolResult(false, "已复制到 " +
                                relPath(dest) + "，但源文件删不掉，" +
                                "现在两处都有")
                        } else ToolResult(false,
                            "移动失败，可能没权限，未移动")
                    } catch (_: Exception) {
                        ToolResult(false, "移动失败，可能没权限，未移动")
                    }
                },
                SimpleTool("复制文件", "copy_file",
                    "复制手机存储里的文件到另一个目录，如把 a.txt 复制到下载目录",
                    listOf("复制文件", "拷贝文件")) { _, t ->
                    val src = locateFile(t)
                    val destDir = pathsInText(t).mapNotNull {
                        resolveStoragePath(it) }
                        .firstOrNull { it != src && it.isDirectory }
                        ?: dirWordInText(t)
                    if (src == null || !src.isFile)
                        ToolResult(false,
                            "没找到要复制的文件，说清名字或路径")
                    else if (destDir == null)
                        ToolResult(false,
                            "说清复制到哪，如「把 " + src.name +
                                " 复制到下载目录」")
                    else try {
                        destDir.mkdirs()
                        val dest = uniqueDest(destDir, src.name)
                        src.copyTo(dest, overwrite = false)
                        ToolResult(true, "已复制到 " + relPath(dest) +
                            "（" + fmtFileSize(dest.length()) + "）")
                    } catch (_: Exception) {
                        ToolResult(false, "复制失败，可能没权限，未复制")
                    }
                },
                SimpleTool("新建文件夹", "make_directory",
                    "在手机存储里新建文件夹，如新建文件夹 资料、" +
                        "新建文件夹 /Download/资料；没写目录默认建在下载目录",
                    listOf("新建文件夹", "创建文件夹", "新建目录",
                        "创建目录", "建个文件夹")) { _, t ->
                    val root = storageRoot()
                    val byPath = pathsInText(t).firstNotNullOfOrNull {
                        resolveStoragePath(it) }
                    var name = t
                    for (w in listOf("新建文件夹", "创建文件夹", "新建目录",
                        "创建目录", "建个文件夹", "在下载目录", "下载目录里",
                        "下载目录", "里", "的"))
                        name = name.replace(w, "")
                    name = name.trim().trim('：', ':', '，', ',', ' ',
                        '「', '」')
                    val dir = byPath ?: if (name.isNotEmpty() &&
                        !name.contains('/') && root != null)
                        File(dirWordInText(t) ?: downloadDir() ?: root, name)
                    else null
                    when {
                        dir == null -> ToolResult(false,
                            "说清文件夹名，如「新建文件夹 资料」")
                        dir.exists() -> ToolResult(true,
                            relPath(dir) + " 已经有了")
                        dir.mkdirs() -> ToolResult(true,
                            "已新建文件夹 " + relPath(dir))
                        else -> ToolResult(false,
                            "建不了 " + relPath(dir) +
                                "，检查文件访问权限")
                    }
                },
                SimpleTool("文件信息", "file_info",
                    "查手机存储里一个文件的大小、修改时间，如文件信息 报告.pdf",
                    listOf("文件信息", "查看文件信息"), Risk.SAFE) { _, t ->
                    val f = locateFile(t) ?: pathsInText(t)
                        .firstNotNullOfOrNull { resolveStoragePath(it) }
                    if (f == null || !f.exists()) ToolResult(false,
                        "没找到这个文件，说清名字或路径")
                    else {
                        val time = SimpleDateFormat("yyyy-MM-dd HH:mm",
                            Locale.CHINA).format(Date(f.lastModified()))
                        if (f.isDirectory) ToolResult(true,
                            relPath(f) + " 是文件夹，里面 " +
                                (f.listFiles()?.size ?: 0) +
                                " 项，修改于 " + time)
                        else ToolResult(true,
                            relPath(f) + "，" + fmtFileSize(f.length()) +
                                "，修改于 " + time)
                    }
                },
                SimpleTool("查应用", "check_app", "查某个应用装没装",
                    listOf("装了没", "有没有装"), Risk.SAFE) { ctx, t ->
                    val name = appPossessionName(t).ifEmpty {
                        t.replace("装了没", "").replace("有没有装", "")
                            .trim().trim('：', ':', ' ', '？', '?')
                    }
                    if (name.isEmpty()) ToolResult(false, "说清查哪个应用")
                    else {
                        val pm = ctx.packageManager
                        val now = System.currentTimeMillis()
                        val labels = appLabelCache?.takeIf {
                            now - it.first < 60_000 }?.second ?: run {
                            val all = runCatching {
                                pm.getInstalledApplications(0)
                            }.getOrNull()?.mapNotNull { app ->
                                runCatching {
                                    pm.getApplicationLabel(app).toString()
                                }.getOrNull()
                            }?.distinct()
                            if (all != null) appLabelCache = now to all
                            all
                        }
                        if (labels == null) ToolResult(false,
                            "应用列表读不了，查不了装没装")
                        else {
                        val hits = labels.filter {
                            name.lowercase() in it.lowercase()
                        }.take(8)
                        if (hits.isEmpty()) ToolResult(true, "没装带「" + name + "」的应用")
                        else ToolResult(true, "已装：" + hits.joinToString("、") +
                            if (hits.size == 1)
                                "。说「打开" + hits[0] + "」就能打开" else "")
                        }
                    }
                })),
            pack("settings", "系统设置", listOf(SimpleTool("打开设置页", "open_settings",
                "打开 WiFi/蓝牙/显示/声音/电池等系统设置页",
                listOf("打开WiFi设置", "打开wifi设置", "打开WIFI设置",
                    "打开蓝牙设置", "打开显示设置", "打开声音设置",
                    "打开电池设置", "打开系统设置", "打开设置")) { ctx, t ->
                val lower = t.lowercase()
                val action = when {
                    "wifi" in lower || "wi-fi" in lower ->
                        android.provider.Settings.ACTION_WIFI_SETTINGS
                    "蓝牙" in t -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
                    "显示" in t -> android.provider.Settings.ACTION_DISPLAY_SETTINGS
                    "声音" in t -> android.provider.Settings.ACTION_SOUND_SETTINGS
                    "电池" in t -> android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS
                    "系统设置" in t || t.trim() == "打开设置" ->
                        android.provider.Settings.ACTION_SETTINGS
                    else -> ""
                }
                if (action.isEmpty()) ToolResult(false,
                    "没听清打开哪个设置，说「打开WiFi设置/蓝牙设置/系统设置」")
                else try {
                    ctx.startActivity(Intent(action)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    ToolResult(true, "已打开系统设置")
                } catch (_: Exception) { ToolResult(false, "设置页打不开，未执行") }
            })),
            pack("calendar", "日程", listOf(
                SimpleTool("新建日程", "add_calendar",
                    "打开系统日历新建日程，填好标题时间，确认再保存",
                    listOf("新建日程", "加日程", "日历提醒")) { ctx, t ->
                    val title = t.replace("新建日程", "").replace("加日程", "")
                        .replace("日历提醒", "").trim().trim('：', ':', ' ')
                    if (title.isEmpty()) ToolResult(false,
                        "说清日程，如「新建日程 明天9点开会」")
                    else try {
                        val cal = java.util.Calendar.getInstance()
                        // 具体日期优先:12月20日;没写年份按今年,过了算明年
                        val md = Regex("(\\d{1,2})月(\\d{1,2})日").find(title)
                        if (md != null) {
                            val month = md.groupValues[1].toInt()
                            val day = md.groupValues[2].toInt()
                            val valid = runCatching {
                                java.time.LocalDate.of(
                                    cal.get(java.util.Calendar.YEAR),
                                    month, day)
                            }.isSuccess
                            if (!valid) throw IllegalArgumentException("date")
                            cal.set(java.util.Calendar.MONTH, month - 1)
                            cal.set(java.util.Calendar.DAY_OF_MONTH, day)
                            if (cal.timeInMillis <
                                System.currentTimeMillis() - 86400_000L)
                                cal.add(java.util.Calendar.YEAR, 1)
                        } else when {
                            "后天" in title -> cal.add(
                                java.util.Calendar.DAY_OF_YEAR, 2)
                            "明天" in title -> cal.add(
                                java.util.Calendar.DAY_OF_YEAR, 1)
                        }
                        val hm = Regex("(\\d{1,2})[:点](半|\\d{1,2})?")
                            .find(title)
                        if (hm != null) {
                            var hour = hm.groupValues[1].toInt()
                            val minute = when (hm.groupValues[2]) {
                                "半" -> 30
                                "" -> 0
                                else -> hm.groupValues[2].toInt()
                            }
                            if (hour !in 0..23 || minute !in 0..59)
                                throw IllegalArgumentException("time")
                            // 下午/晚上/中午:1-11点按下午算
                            if (hour in 1..11 && listOf(
                                    "下午", "晚上", "傍晚", "中午")
                                    .any { it in title }) hour += 12
                            cal.set(java.util.Calendar.HOUR_OF_DAY, hour)
                            cal.set(java.util.Calendar.MINUTE, minute)
                        }
                        cal.set(java.util.Calendar.SECOND, 0)
                        val intent = Intent(Intent.ACTION_INSERT).apply {
                            data = android.provider.CalendarContract.Events.CONTENT_URI
                            putExtra(android.provider.CalendarContract.Events.TITLE,
                                title)
                            putExtra(android.provider.CalendarContract
                                .EXTRA_EVENT_BEGIN_TIME, cal.timeInMillis)
                            putExtra(android.provider.CalendarContract
                                .EXTRA_EVENT_END_TIME, cal.timeInMillis + 3600_000)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        ctx.startActivity(intent)
                        ToolResult(true, "已打开日历新建「" + title.take(40) +
                            "」，确认再保存")
                    } catch (_: Exception) {
                        ToolResult(false,
                            "日程没新建：日期/时间不对或日历打不开")
                    }
                },
                SimpleTool("打开日历", "open_calendar", "打开系统日历",
                    listOf("打开日历", "看日历")) { ctx, _ ->
                    try {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW,
                            android.provider.CalendarContract.CONTENT_URI
                                .buildUpon().appendPath("time")
                                .appendPath(System.currentTimeMillis()
                                    .toString()).build())
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开日历")
                    } catch (_: Exception) { ToolResult(false, "日历打不开") }
                })),
            pack("qr", "二维码生成", listOf(SimpleTool("生成二维码", "make_qr",
                "把文字/链接生成二维码图片存到相册 Aperio 文件夹",
                listOf("生成二维码", "做二维码")) { ctx, t ->
                val body = t.replace("生成二维码", "").replace("做二维码", "")
                    .trim().trim('：', ':', ' ')
                if (body.isEmpty()) ToolResult(false,
                    "说清内容，如「生成二维码 https://…」")
                else try {
                    val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
                        body, com.google.zxing.BarcodeFormat.QR_CODE, 720, 720)
                    val bmp = android.graphics.Bitmap.createBitmap(720, 720,
                        android.graphics.Bitmap.Config.RGB_565)
                    for (x in 0 until 720) for (y in 0 until 720)
                        bmp.setPixel(x, y, if (matrix[x, y])
                            android.graphics.Color.BLACK
                            else android.graphics.Color.WHITE)
                    val name = "二维码-" + SimpleDateFormat("MMdd-HHmmss",
                        Locale.CHINA).format(Date()) + ".png"
                    val out = java.io.ByteArrayOutputStream()
                    bmp.compress(android.graphics.Bitmap.CompressFormat.PNG,
                        100, out); bmp.recycle()
                    if (Build.VERSION.SDK_INT >= 29) {
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, name)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                            put(MediaStore.Images.Media.RELATIVE_PATH,
                                Environment.DIRECTORY_PICTURES + "/Aperio")
                        }
                        val uri = ctx.contentResolver.insert(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("insert")
                        ctx.contentResolver.openOutputStream(uri)?.use {
                            it.write(out.toByteArray()) }
                            ?: throw IllegalStateException("write")
                    } else {
                        val dir = File(Environment
                            .getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_PICTURES), "Aperio")
                            .apply { mkdirs() }
                        File(dir, name).writeBytes(out.toByteArray())
                    }
                    ToolResult(true, "二维码已存到相册 Aperio 文件夹：" + name)
                } catch (_: Exception) {
                    ToolResult(false, "二维码没生成，内容可能太长")
                }
            })),
            pack("ledger", "记账", listOf(SimpleTool("记账", "ledger",
                "记一笔账/看本月账本合计", listOf("记账", "看账本")) { ctx, t ->
                val f = File(ctx.filesDir, "ledger.txt")
                if ("看账本" in t) {
                    val month = SimpleDateFormat("yyyy-MM", Locale.CHINA)
                        .format(Date())
                    val lines = if (f.exists()) f.readLines()
                        .filter { it.startsWith(month) } else emptyList()
                    if (lines.isEmpty()) ToolResult(true, "本月还没有账")
                    else {
                        val sum = lines.sumOf {
                            Regex("(-?\\d+(?:\\.\\d+)?)\\s*$").find(it)
                                ?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0 }
                        ToolResult(true, "本月共 " + lines.size + " 笔，合计 " +
                            String.format(Locale.CHINA, "%.2f", sum) + " 元：\n" +
                            lines.takeLast(15).joinToString("\n"))
                    }
                } else {
                    val body = t.replace("记账", "").trim().trim('：', ':', ' ')
                    val amt = Regex("(-?\\d+(?:\\.\\d+)?)")
                        .findAll(body).lastOrNull()
                        ?.groupValues?.get(1)?.toDoubleOrNull()
                    if (body.isEmpty() || amt == null) ToolResult(false,
                        "说清账目，如「记账 午饭35」")
                    else {
                        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm",
                            Locale.CHINA).format(Date())
                        f.appendText(stamp + " " + body.take(80) + " " + amt + "\n")
                        // 账本别无限长：超过 2000 行只留最近 1500 行
                        runCatching {
                            val all = f.readLines()
                            if (all.size > 2000)
                                f.writeText(all.takeLast(1500)
                                    .joinToString("\n") + "\n")
                        }
                        ToolResult(true, "已记账：" + body.take(40))
                    }
                }
            })),
            pack("countdown", "倒数日", listOf(SimpleTool("倒数日", "countdown",
                "记一个重要日子/看还有几天",
                listOf("倒数日", "还有几天到")) { ctx, t ->
                val f = File(ctx.filesDir, "countdown.txt")
                val dateM = Regex("(\\d{4})[-年/](\\d{1,2})[-月/](\\d{1,2})")
                    .find(t)
                if (dateM != null) {
                    val name = t.replace("倒数日", "")
                        .replace(dateM.value, "").trim().trim('：', ':', ' ')
                        .ifEmpty { "重要日子" }
                    val parsed = runCatching {
                        java.time.LocalDate.of(
                            dateM.groupValues[1].toInt(),
                            dateM.groupValues[2].toInt(),
                            dateM.groupValues[3].toInt())
                    }.getOrNull()
                    if (parsed == null) ToolResult(false,
                        "日期不对，如「倒数日 2027-01-01 元旦」")
                    else {
                        val date = parsed.toString()
                        val kept = if (f.exists()) f.readLines()
                            .filter {
                                it.isNotBlank() && !it.endsWith("|" + name)
                            } else emptyList()
                        f.writeText((kept + (date + "|" + name))
                            .joinToString("\n") + "\n")
                        ToolResult(true, "已记倒数日：" + name + " " + date)
                    }
                } else {
                    val lines = if (f.exists()) f.readLines()
                        .filter { "|" in it } else emptyList()
                    if (lines.isEmpty()) ToolResult(true,
                        "还没有倒数日，如「倒数日 2027-01-01 元旦」")
                    else {
                        val today = java.time.LocalDate.now()
                        ToolResult(true, lines.mapNotNull { line ->
                            val parts = line.split("|", limit = 2)
                            runCatching {
                                val d = java.time.LocalDate.parse(parts[0])
                                val days = java.time.temporal.ChronoUnit
                                    .DAYS.between(today, d)
                                parts[1] + "（" + parts[0] + "）" + when {
                                    days > 0 -> "还有 " + days + " 天"
                                    days == 0L -> "就是今天"
                                    else -> "已过 " + (-days) + " 天"
                                }
                            }.getOrNull()
                        }.joinToString("\n"))
                    }
                }
            })),
            pack("texttools", "文本工具", listOf(
                SimpleTool("字数统计", "word_count", "统计字数/行数",
                    listOf("字数统计", "数一下字数"), Risk.SAFE) { _, t ->
                    val body = t.replace("字数统计", "").replace("数一下字数", "")
                        .trim().trim('：', ':', ' ')
                    if (body.isEmpty()) ToolResult(false, "把文字发我")
                    else ToolResult(true, "共 " + body.length + " 字，" +
                        body.lines().size + " 行，不含空格 " +
                        body.count { !it.isWhitespace() } + " 字")
                },
                SimpleTool("随机密码", "random_password",
                    "生成随机密码并复制到剪贴板（不在聊天里显示明文）",
                    listOf("随机密码", "生成密码")) { ctx, t ->
                    val len = Regex("(\\d{1,2})").find(t)?.groupValues?.get(1)
                        ?.toIntOrNull()?.coerceIn(8, 32) ?: 16
                    val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz" +
                        "23456789!@#%*+-"
                    val rnd = java.security.SecureRandom()
                    val pwd = buildString {
                        repeat(len) { append(chars[rnd.nextInt(chars.length)]) }
                    }
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData
                        .newPlainText("Aperio", pwd))
                    // 明文不进聊天历史/备份,只进剪贴板
                    ToolResult(true, "随机密码已生成并复制到剪贴板（" +
                        len + " 位，粘贴使用；不在聊天里显示）")
                },
                SimpleTool("随机数", "random_number", "抽一个随机数/掷骰子",
                    listOf("随机数", "掷骰子", "抽个号"), Risk.SAFE) { _, t ->
                    val max = Regex("(\\d{1,6})").find(t)?.groupValues?.get(1)
                        ?.toIntOrNull()?.coerceIn(2, 100000) ?: 6
                    val v = java.security.SecureRandom().nextInt(max) + 1
                    ToolResult(true, "1 到 " + max + " 抽中：" + v)
                })),
            pack("quickopen", "快捷打开", listOf(
                SimpleTool("打开相机", "open_camera", "打开相机拍照",
                    listOf("打开相机", "拍照")) { ctx, _ ->
                    try {
                        ctx.startActivity(Intent(
                            android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开相机")
                    } catch (_: Exception) { ToolResult(false, "相机打不开") }
                },
                SimpleTool("打开相册", "open_gallery", "打开相册看照片",
                    listOf("打开相册", "看相册")) { ctx, _ ->
                    try {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW,
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开相册")
                    } catch (_: Exception) { ToolResult(false, "相册打不开") }
                },
                SimpleTool("打开下载目录", "open_downloads",
                    "打开系统文件管理器的下载目录",
                    listOf("打开下载目录", "打开文件管理器")) { ctx, _ ->
                    try {
                        ctx.startActivity(Intent(
                            android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开下载目录")
                    } catch (_: Exception) {
                        ToolResult(false, "文件管理器打不开")
                    }
                })),
            pack("netspeed", "网速测试", listOf(SimpleTool("网速测试", "net_speed",
                "测当前下载速度", listOf("网速测试", "测网速"), Risk.SAFE) { _, _ ->
                try {
                    val req = Request.Builder()
                        .url("https://www.bing.com/favicon.ico")
                        .header("User-Agent", "Mozilla/5.0 Aperio").build()
                    val t0 = System.nanoTime()
                    var bytes = 0L
                    // 连下 3 次小文件取总耗时，估个量级，不假装精确实测
                    repeat(3) {
                        sharedHttp.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful)
                                bytes += resp.body?.bytes()?.size ?: 0
                        }
                    }
                    val sec = (System.nanoTime() - t0) / 1e9
                    if (bytes == 0L || sec <= 0) ToolResult(false,
                        "网速没测出来，检查网络")
                    else ToolResult(true, "网络响应约 " +
                        String.format(Locale.CHINA, "%.0f", sec * 1000 / 3) +
                        " 毫秒/次，下载约 " +
                        String.format(Locale.CHINA, "%.1f",
                            bytes * 8 / sec / 1000) + " Kbps（小文件估算）")
                } catch (_: Exception) {
                    ToolResult(false, "网速测试失败，检查网络")
                }
            })),
            pack("deviceinfo", "设备信息", listOf(SimpleTool("设备信息",
                "device_info", "型号、系统版本、屏幕和网络地址",
                listOf("设备信息", "手机型号", "安卓版本"), Risk.SAFE) { ctx, _ ->
                val dm = ctx.resources.displayMetrics
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
                    as ConnectivityManager
                val ip = runCatching {
                    val props = cm.getLinkProperties(cm.activeNetwork)
                    props?.linkAddresses?.firstOrNull {
                        it.address is java.net.Inet4Address
                    }?.address?.hostAddress
                }.getOrNull().orEmpty()
                ToolResult(true, Build.MANUFACTURER + " " + Build.MODEL +
                    "，Android " + Build.VERSION.RELEASE + "（API " +
                    Build.VERSION.SDK_INT + "），屏幕 " + dm.widthPixels +
                    "×" + dm.heightPixels +
                    (if (ip.isNotEmpty()) "，IP " + ip else ""))
            })),
            // 生态补齐批次：日常真好用、真实现、失败明说，不新增权限/依赖；
            // 存储沿用随手记/记账的文件方式（filesDir 文本），不改 Store 结构
            pack("todo", "待办清单", listOf(SimpleTool("待办清单", "todo_list",
                "加待办/看清单/完成/删除待办",
                listOf("加待办", "待办清单", "看待办", "完成待办", "删除待办")) action@{ ctx, t ->
                val f = File(ctx.filesDir, "todo.txt")
                fun load() = if (f.exists()) f.readLines()
                    .filter { "|" in it }.map {
                        it.substringBefore("|") to it.substringAfter("|")
                    } else emptyList()
                fun save(list: List<Pair<String, String>>) {
                    f.writeText(list.joinToString("\n") { it.first + "|" + it.second } +
                        if (list.isEmpty()) "" else "\n")
                }
                val items = load().toMutableList()
                fun pick(arg: String): Int {
                    val n = arg.trim().toIntOrNull()
                    if (n != null) return if (n in 1..items.size) n - 1 else -1
                    return items.indexOfFirst { arg.trim() in it.second }
                }
                when {
                    "完成待办" in t || "删除待办" in t -> {
                        val arg = t.replace("完成待办", "").replace("删除待办", "")
                            .trim().trim('：', ':', ' ', '第', '条')
                        if (arg.isEmpty()) return@action ToolResult(false,
                            "说清哪一条，如「完成待办1」或「删除待办 买菜」")
                        val i = pick(arg)
                        if (i < 0) return@action ToolResult(false,
                            "没找到这条待办，未改动")
                        if ("删除" in t) {
                            val gone = items.removeAt(i).second; save(items)
                            ToolResult(true, "已删除待办：" + gone)
                        } else {
                            items[i] = "1" to items[i].second; save(items)
                            ToolResult(true, "已完成：" + items[i].second)
                        }
                    }
                    "加待办" in t -> {
                        val body = t.replace("加待办", "").trim()
                            .trim('：', ':', ' ').replace("|", " ").take(120)
                        if (body.isEmpty()) ToolResult(false,
                            "说清待办，如「加待办 明天交电费」")
                        else {
                            items += "0" to body; save(items)
                            ToolResult(true, "已加待办（第" + items.size +
                                "条）：" + body)
                        }
                    }
                    else -> if (items.isEmpty()) ToolResult(true,
                        "待办清单是空的，如「加待办 明天交电费」")
                    else ToolResult(true, "待办清单：\n" + items.mapIndexed { i, it ->
                        (i + 1).toString() + ". " +
                            (if (it.first == "1") "☑ " else "☐ ") + it.second
                    }.joinToString("\n"))
                }
            })),
            pack("habit", "习惯打卡", listOf(SimpleTool("习惯打卡", "habit_check",
                "给习惯打卡/看连续天数", listOf("打卡", "看打卡记录")) action@{ ctx, t ->
                val f = File(ctx.filesDir, "habit.txt")
                val map = LinkedHashMap<String, MutableSet<String>>()
                if (f.exists()) f.readLines().filter { "|" in it }.forEach {
                    map[it.substringBefore("|")] = it.substringAfter("|")
                        .split(",").filter { d -> d.isNotBlank() }.toMutableSet()
                }
                fun save() = f.writeText(map.entries.joinToString("\n") {
                    it.key + "|" + it.value.sorted().joinToString(",")
                } + if (map.isEmpty()) "" else "\n")
                val today = java.time.LocalDate.now()
                fun streak(days: Set<String>): Int {
                    var d = if (today.toString() in days) today
                        else today.minusDays(1)
                    var n = 0
                    while (d.toString() in days) { n++; d = d.minusDays(1) }
                    return n
                }
                if ("看打卡" in t) {
                    if (map.isEmpty()) ToolResult(true,
                        "还没打过卡，如「打卡 跑步」")
                    else ToolResult(true, map.entries.joinToString("\n") {
                        it.key + "：共打卡 " + it.value.size + " 天，连续 " +
                            streak(it.value) + " 天" +
                            if (today.toString() in it.value) "，今天已打"
                            else "，今天还没打"
                    })
                } else {
                    val name = t.replace("打卡", "").trim()
                        .trim('：', ':', ' ').replace("|", " ").take(30)
                    if (name.isEmpty()) ToolResult(false,
                        "说清打什么卡，如「打卡 跑步」")
                    else {
                        val days = map.getOrPut(name) { mutableSetOf() }
                        if (today.toString() in days) ToolResult(true,
                            name + "今天已经打过卡了，连续 " + streak(days) + " 天")
                        else {
                            days += today.toString(); save()
                            ToolResult(true, name + "打卡成功，连续 " +
                                streak(days) + " 天，共 " + days.size + " 天")
                        }
                    }
                }
            })),
            pack("translate", "翻译文本", listOf(SimpleTool("翻译文本",
                "translate_text", "把文字译成中文/英文（用已配智谱免费模型）",
                listOf("翻译成中文", "翻译成英文", "翻译一下", "翻译这段"))
            action@{ ctx, t ->
                val body = t.replace("翻译成中文", "").replace("翻译成英文", "")
                    .replace("翻译一下", "").replace("翻译这段", "")
                    .trim().trim('：', ':', ' ')
                if (body.isEmpty()) return@action ToolResult(false,
                    "把要翻译的文字发我，如「翻译一下 hello」")
                val han = body.count { it in '\u4e00'..'\u9fff' }
                val target = when {
                    "翻译成英文" in t -> "英文"
                    "翻译成中文" in t -> "简体中文"
                    han * 2 > body.length -> "英文"
                    else -> "简体中文"
                }
                // 复用圈选翻译的取配置方式：优先已配智谱档案，不外泄密钥
                val store = Store(ctx)
                val zhipu = store.profiles().firstOrNull {
                    HostGuard.isZhipu(it.baseUrl) &&
                        store.profileApiKey(it.id).isNotBlank()
                }
                val base: String; val key: String
                if (zhipu != null) {
                    base = zhipu.baseUrl; key = store.profileApiKey(zhipu.id)
                } else if (HostGuard.isZhipu(store.baseUrl) &&
                    store.apiKey.isNotBlank()) {
                    base = store.baseUrl; key = store.apiKey
                } else return@action ToolResult(false,
                    "还没配智谱密钥：去模型配置填智谱免费密钥后再翻译，未发送")
                if (!HostGuard.requireHttpsForKey(
                        com.xlm.aperiolite.data.chatCompletionsUrl(base),
                        key)) {
                    return@action ToolResult(false,
                        HostGuard.KEY_NOT_SENT_TEXT + "，未翻译")
                }
                try {
                    val payload = JSONObject().put("model", "glm-4-flash")
                        .put("temperature", 0.2).put("max_tokens", 2048)
                        .put("messages", JSONArray()
                            .put(JSONObject().put("role", "system").put("content",
                                "你是翻译。把用户文字译成" + target +
                                    "，只输出译文，不要解释、不要加引号。"))
                            .put(JSONObject().put("role", "user")
                                .put("content", body.take(6000))))
                    val req = Request.Builder()
                        .url(com.xlm.aperiolite.data.chatCompletionsUrl(base))
                        .header("Authorization", "Bearer " + key.trim())
                        .post(payload.toString().toRequestBody(
                            "application/json".toMediaType())).build()
                    val (code, resp) = sharedHttp.newCall(req).execute().use {
                        it.code to SharedHttp.limitedTruncate(it, 512 * 1024) }
                    if (code !in 200..299) ToolResult(false, "翻译失败（" + code +
                        "）：" + when (code) {
                            401, 403 -> "智谱密钥不对或没权限，去模型配置检查"
                            429 -> "免费额度太频繁，稍后再试"
                            else -> "智谱服务暂时出问题，稍后再试" })
                    else {
                        val out = JSONObject(resp).optJSONArray("choices")
                            ?.optJSONObject(0)?.optJSONObject("message")
                            ?.optString("content").orEmpty().trim()
                        if (out.isEmpty()) ToolResult(false, "翻译失败：模型没返回译文")
                        else ToolResult(true, "译文（" + target + "）：\n" + out)
                    }
                } catch (_: Exception) {
                    ToolResult(false, "翻译失败，检查网络")
                }
            })),
            pack("mediagen", "生成图片视频", listOf(
                SimpleTool("生成图片", "generate_image",
                    "按已配模型能力生成图片，显示在对话里并存相册（确认后，可能扣额度）",
                    listOf("生成图片", "生成一张图", "生成图", "画一张", "画一幅",
                        "画一个", "画一只", "画只", "画个", "帮我画", "生图",
                        "做一张图", "做张图", "来一张图", "生成壁纸", "画壁纸"),
                    describeFn = { t ->
                        val prompt = mediaGenPrompt(t, false)
                        val route = com.xlm.aperiolite.core.MediaGen
                            .pickRoute(store, false)
                        when {
                            prompt.isEmpty() ->
                                "还没说清画什么，未生成。说「生成图片 一只猫在窗边」" +
                                    "（可带竖版/横版/壁纸）"
                            route == null ->
                                com.xlm.aperiolite.core.MediaGen.noRouteText(false)
                            else -> com.xlm.aperiolite.core.MediaGen
                                .describe(route, false, prompt)
                        }
                    }) { ctx, t ->
                    val prompt = mediaGenPrompt(t, false)
                    if (prompt.isEmpty()) ToolResult(false,
                        "说清画什么，如「生成图片 一只猫在窗边」")
                    else com.xlm.aperiolite.core.MediaGen
                        .generate(ctx, false, prompt)
                        .let { ToolResult(it.ok, it.text) }
                },
                SimpleTool("生成视频", "generate_video",
                    "按已配模型能力生成视频存相册（确认后，可能扣额度；可停可续）",
                    listOf("生成视频", "生成一段视频", "生成短视频", "做个视频",
                        "做一段视频", "做条视频", "拍个视频", "拍一段视频",
                        "生视频"),
                    describeFn = { t ->
                        val prompt = mediaGenPrompt(t, true)
                        val pending = com.xlm.aperiolite.core.MediaGen
                            .pendingText(store.appContext())
                        val route = com.xlm.aperiolite.core.MediaGen
                            .pickRoute(store, true)
                        when {
                            pending.isNotEmpty() -> pending +
                                "\n确认后接着等这条，不新建、不重复扣费。"
                            prompt.isEmpty() ->
                                "还没说清拍什么，未生成。说「生成视频 海边日落」" +
                                    "（可带竖版/横版/几秒）"
                            route == null ->
                                com.xlm.aperiolite.core.MediaGen.noRouteText(true)
                            else -> com.xlm.aperiolite.core.MediaGen
                                .describe(route, true, prompt)
                        }
                    }) { ctx, t ->
                    val prompt = mediaGenPrompt(t, true)
                    if (prompt.isEmpty() &&
                        com.xlm.aperiolite.core.MediaGen
                            .pendingText(ctx).isEmpty())
                        ToolResult(false,
                            "说清拍什么，如「生成视频 海边日落，海浪拍岸」")
                    else com.xlm.aperiolite.core.MediaGen
                        .generate(ctx, true, prompt)
                        .let { ToolResult(it.ok, it.text) }
                },
                SimpleTool("继续生成视频", "resume_video",
                    "接着等上次没等完的视频任务，不重复提交扣费",
                    listOf("继续生成视频", "查看生成视频", "视频生成好了吗",
                        "视频好了吗", "接着生成视频"),
                    Risk.SAFE,
                    describeFn = {
                        com.xlm.aperiolite.core.MediaGen
                            .pendingText(store.appContext())
                            .ifEmpty { "没有正在生成的视频" }
                    }) { ctx, _ ->
                    com.xlm.aperiolite.core.MediaGen.resumePending(ctx)
                        .let { ToolResult(it.ok, it.text) }
                })),
            pack("currency", "汇率换算", listOf(SimpleTool("汇率换算",
                "currency_convert", "实时汇率换算（公开免密钥接口）",
                listOf("汇率", "美元换", "人民币换", "日元换", "欧元换",
                    "港币换", "英镑换", "韩元换"), Risk.SAFE) action@{ _, t ->
                val names = listOf("人民币" to "CNY", "美元" to "USD",
                    "日元" to "JPY", "欧元" to "EUR", "港币" to "HKD",
                    "英镑" to "GBP", "韩元" to "KRW", "澳元" to "AUD",
                    "加元" to "CAD", "泰铢" to "THB", "新台币" to "TWD",
                    "卢布" to "RUB", "越南盾" to "VND")
                val found = names.filter { it.first in t }
                    .sortedBy { t.indexOf(it.first) }
                val amount = Regex("(\\d+(?:\\.\\d+)?)").find(t)
                    ?.groupValues?.get(1)?.toDoubleOrNull() ?: 1.0
                if (found.isEmpty()) return@action ToolResult(false,
                    "说清币种，如「100美元换人民币」或「美元汇率」")
                val from = found[0].second
                val to = when {
                    found.size > 1 -> found[1].second
                    from == "CNY" -> "USD"
                    else -> "CNY"
                }
                if (from == to) return@action ToolResult(false,
                    "两个币种一样，不用换算")
                fun fmt(v: Double) = if (v >= 100)
                    String.format(Locale.CHINA, "%.2f", v)
                else String.format(Locale.CHINA, "%.4f", v)
                    .trimEnd('0').trimEnd('.')
                // 主接口免密钥；挂了换备用接口，都挂明说，不拿旧价假装
                var rate: Double? = null; var dateNote = ""
                try {
                    val req = Request.Builder()
                        .url("https://open.er-api.com/v6/latest/" + from)
                        .header("User-Agent", "Mozilla/5.0 Aperio").build()
                    val (ok, body) = sharedHttp.newCall(req).execute().use {
                        it.isSuccessful to SharedHttp.limitedTruncate(it, 256 * 1024) }
                    if (ok) {
                        val j = JSONObject(body)
                        rate = j.optJSONObject("rates")?.optDouble(to)
                            ?.takeIf { it > 0 }
                        dateNote = j.optString("time_last_update_utc")
                            .take(16)
                    }
                } catch (_: Exception) { }
                if (rate == null) try {
                    val req = Request.Builder()
                        .url("https://api.frankfurter.app/latest?from=" + from +
                            "&to=" + to)
                        .header("User-Agent", "Mozilla/5.0 Aperio").build()
                    val (ok, body) = sharedHttp.newCall(req).execute().use {
                        it.isSuccessful to SharedHttp.limitedTruncate(it, 256 * 1024) }
                    if (ok) {
                        val j = JSONObject(body)
                        rate = j.optJSONObject("rates")?.optDouble(to)
                            ?.takeIf { it > 0 }
                        dateNote = j.optString("date")
                    }
                } catch (_: Exception) { }
                val r = rate ?: return@action ToolResult(false,
                    "汇率没查到（接口没响应或离线），未换算，联网后再试")
                ToolResult(true, fmt(amount) + " " + from + " ≈ " +
                    fmt(amount * r) + " " + to + "（1 " + from + " = " +
                    fmt(r) + " " + to +
                    (if (dateNote.isNotEmpty()) "，接口更新 " + dateNote else "") +
                    "；银行实际价以柜台为准）")
            })),
            pack("calendarinfo", "农历假期", listOf(
                SimpleTool("农历日期", "lunar_date", "查今天或某天的农历",
                    listOf("今天农历", "农历几号", "查农历", "农历日期"),
                    Risk.SAFE) { _, t ->
                    try {
                        val dm = Regex("(\\d{4})[-年/](\\d{1,2})[-月/](\\d{1,2})")
                            .find(t)
                        val date = if (dm != null) java.time.LocalDate.of(
                            dm.groupValues[1].toInt(), dm.groupValues[2].toInt(),
                            dm.groupValues[3].toInt())
                        else java.time.LocalDate.now()
                        val cc = android.icu.util.ChineseCalendar()
                        cc.timeInMillis = date.atStartOfDay(
                            java.time.ZoneId.systemDefault()).toInstant()
                            .toEpochMilli()
                        val month = cc.get(android.icu.util.ChineseCalendar.MONTH)
                        val day = cc.get(
                            android.icu.util.ChineseCalendar.DAY_OF_MONTH)
                        val leap = cc.get(
                            android.icu.util.ChineseCalendar.IS_LEAP_MONTH) == 1
                        val year = cc.get(
                            android.icu.util.ChineseCalendar.EXTENDED_YEAR) - 2637
                        val months = listOf("正", "二", "三", "四", "五", "六",
                            "七", "八", "九", "十", "冬", "腊")
                        val days = listOf("初一", "初二", "初三", "初四", "初五",
                            "初六", "初七", "初八", "初九", "初十", "十一", "十二",
                            "十三", "十四", "十五", "十六", "十七", "十八", "十九",
                            "二十", "廿一", "廿二", "廿三", "廿四", "廿五", "廿六",
                            "廿七", "廿八", "廿九", "三十")
                        val stems = "甲乙丙丁戊己庚辛壬癸"
                        val branches = "子丑寅卯辰巳午未申酉戌亥"
                        val zodiac = listOf("鼠", "牛", "虎", "兔", "龙", "蛇",
                            "马", "羊", "猴", "鸡", "狗", "猪")
                        val idx = ((year - 4) % 60 + 60) % 60
                        ToolResult(true, date.toString() + " 农历" +
                            stems[idx % 10] + branches[idx % 12] + "年（" +
                            zodiac[idx % 12] + "年）" +
                            (if (leap) "闰" else "") + months[month] + "月" +
                            days[(day - 1).coerceIn(0, 29)])
                    } catch (_: Exception) {
                        ToolResult(false, "农历没算出来，日期如「查农历 2026-12-16」")
                    }
                },
                SimpleTool("节假日倒数", "holiday_countdown",
                    "下一个法定假期还有几天（内置2026年官方安排）",
                    listOf("节假日", "下个假期", "法定假日", "假期还有几天"),
                    Risk.SAFE) { _, _ ->
                    // 2026 年为国务院办公厅公布安排；2027 只列固定日期，
                    // 调休未公布，明说以官方为准，不编造
                    val table = listOf(
                        Triple("元旦", "2026-01-01", "2026-01-03"),
                        Triple("春节", "2026-02-15", "2026-02-23"),
                        Triple("清明节", "2026-04-04", "2026-04-06"),
                        Triple("劳动节", "2026-05-01", "2026-05-05"),
                        Triple("端午节", "2026-06-19", "2026-06-21"),
                        Triple("中秋节", "2026-09-25", "2026-09-27"),
                        Triple("国庆节", "2026-10-01", "2026-10-07"),
                        Triple("元旦（2027，调休未公布）", "2027-01-01", "2027-01-01"),
                        Triple("劳动节（2027，调休未公布）", "2027-05-01", "2027-05-01"),
                        Triple("国庆节（2027，调休未公布）", "2027-10-01", "2027-10-01"))
                    val today = java.time.LocalDate.now()
                    val cur = table.firstOrNull {
                        !today.isBefore(java.time.LocalDate.parse(it.second)) &&
                            !today.isAfter(java.time.LocalDate.parse(it.third)) }
                    val next = table.firstOrNull {
                        java.time.LocalDate.parse(it.second).isAfter(today) }
                    when {
                        cur != null -> ToolResult(true, "正在放" + cur.first +
                            "假（" + cur.second + " 至 " + cur.third + "）" +
                            if (next != null) "；下个假期" + next.first + " " +
                                next.second + "，还有 " +
                                java.time.temporal.ChronoUnit.DAYS.between(
                                    today, java.time.LocalDate.parse(next.second)) +
                                " 天" else "")
                        next != null -> ToolResult(true, "下个假期是" + next.first +
                            "，" + next.second + " 开始，还有 " +
                            java.time.temporal.ChronoUnit.DAYS.between(
                                today, java.time.LocalDate.parse(next.second)) +
                            " 天（放假至 " + next.third + "）")
                        else -> ToolResult(false,
                            "内置假期表已过期（只到2027年固定日期），以官方公布为准")
                    }
                })),
            pack("imagezip", "图片压缩", listOf(SimpleTool("压缩图片",
                "image_compress", "把最近一张照片压缩成 JPG 存到相册 Aperio 文件夹",
                listOf("压缩图片", "图片压缩", "图片转jpg", "图片转JPG"))
            action@{ ctx, t ->
                val kw = t.replace("压缩图片", "").replace("图片压缩", "")
                    .replace("图片转jpg", "").replace("图片转JPG", "")
                    .trim().trim('：', ':', ' ')
                val roots = listOf(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DCIM),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS))
                var readable = false
                val candidates = mutableListOf<File>()
                fun scan(dir: File, depth: Int) {
                    val kids = dir.listFiles() ?: return
                    readable = true
                    kids.forEach { f ->
                        if (f.isFile && f.extension.lowercase() in
                            listOf("jpg", "jpeg", "png", "webp") &&
                            (kw.isEmpty() || kw.lowercase() in f.name.lowercase()))
                            candidates += f
                        else if (f.isDirectory && depth < 2 &&
                            f.name != "Aperio") scan(f, depth + 1)
                    }
                }
                roots.forEach { scan(it, 0) }
                val src = candidates.maxByOrNull { it.lastModified() }
                    ?: return@action ToolResult(false, if (!readable)
                        "读不了照片目录：去设置→权限开「文件访问」再试，未压缩"
                    else "没找到图片" + if (kw.isNotEmpty()) "（带「" + kw + "」）" else "")
                try {
                    val bounds = android.graphics.BitmapFactory.Options()
                        .apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(src.path, bounds)
                    if (bounds.outWidth <= 0) return@action ToolResult(false,
                        "这张图片读不出来：" + src.name)
                    var sample = 1
                    while (bounds.outWidth / sample > 1920 ||
                        bounds.outHeight / sample > 1920) sample *= 2
                    val opts = android.graphics.BitmapFactory.Options()
                        .apply { inSampleSize = sample }
                    var bmp = android.graphics.BitmapFactory
                        .decodeFile(src.path, opts)
                        ?: return@action ToolResult(false,
                            "这张图片解码失败：" + src.name)
                    val scale = 1920f / maxOf(bmp.width, bmp.height)
                    if (scale < 1f) {
                        val scaled = android.graphics.Bitmap
                            .createScaledBitmap(bmp,
                                (bmp.width * scale).toInt().coerceAtLeast(1),
                                (bmp.height * scale).toInt().coerceAtLeast(1),
                                true)
                        if (scaled !== bmp) { bmp.recycle(); bmp = scaled }
                    }
                    val out = java.io.ByteArrayOutputStream()
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG,
                        80, out)
                    val w = bmp.width; val h = bmp.height; bmp.recycle()
                    val name = "压缩-" + SimpleDateFormat("MMdd-HHmmss",
                        Locale.CHINA).format(Date()) + ".jpg"
                    if (Build.VERSION.SDK_INT >= 29) {
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, name)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                            put(MediaStore.Images.Media.RELATIVE_PATH,
                                Environment.DIRECTORY_PICTURES + "/Aperio")
                        }
                        val uri = ctx.contentResolver.insert(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("insert")
                        ctx.contentResolver.openOutputStream(uri)?.use {
                            it.write(out.toByteArray()) }
                            ?: throw IllegalStateException("write")
                    } else {
                        val dir = File(Environment
                            .getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_PICTURES), "Aperio")
                            .apply { mkdirs() }
                        File(dir, name).writeBytes(out.toByteArray())
                    }
                    ToolResult(true, "已压缩 " + src.name + "（" +
                        (src.length() / 1024) + "KB）→ " + name + "（" +
                        (out.size() / 1024) + "KB，" + w + "×" + h +
                        "），在相册 Aperio 文件夹")
                } catch (_: Exception) {
                    ToolResult(false, "图片压缩失败，未保存")
                }
            })),
            pack("usagestats", "应用时长", listOf(SimpleTool("应用使用时长",
                "app_usage", "今天各应用用了多久（需开使用情况访问）",
                listOf("应用使用时长", "屏幕使用时间", "今天玩手机多久",
                    "使用时长统计"), Risk.SAFE) { ctx, _ ->
                try {
                    val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE)
                        as android.app.usage.UsageStatsManager
                    val cal = java.util.Calendar.getInstance().apply {
                        set(java.util.Calendar.HOUR_OF_DAY, 0)
                        set(java.util.Calendar.MINUTE, 0)
                        set(java.util.Calendar.SECOND, 0)
                    }
                    val stats = usm.queryUsageStats(
                        android.app.usage.UsageStatsManager.INTERVAL_DAILY,
                        cal.timeInMillis, System.currentTimeMillis())
                    val byPkg = stats.filter {
                        it.totalTimeInForeground > 60_000 &&
                            it.packageName != ctx.packageName
                    }.groupBy { it.packageName }
                        .mapValues { e -> e.value.sumOf {
                            it.totalTimeInForeground } }
                        .entries.sortedByDescending { it.value }.take(8)
                    if (byPkg.isEmpty()) ToolResult(false,
                        "查不到使用时长：去系统设置→应用→特殊应用权限→" +
                            "使用情况访问，给 Aperio 打开再试")
                    else {
                        fun fmt(ms: Long): String {
                            val m = ms / 60000
                            return if (m >= 60) (m / 60).toString() + "小时" +
                                (m % 60) + "分钟" else m.toString() + "分钟"
                        }
                        val pm = ctx.packageManager
                        val total = byPkg.sumOf { it.value }
                        ToolResult(true, "今天屏幕使用约 " + fmt(total) +
                            "（前8个应用合计）：\n" + byPkg.joinToString("\n") {
                            val label = runCatching {
                                pm.getApplicationLabel(
                                    pm.getApplicationInfo(it.key, 0)).toString()
                            }.getOrDefault(it.key)
                            label + " " + fmt(it.value) })
                    }
                } catch (_: Exception) {
                    ToolResult(false, "使用时长查不了，检查使用情况访问权限")
                }
            })),
            pack("netinfo", "网络蓝牙信息", listOf(
                SimpleTool("WiFi信息", "wifi_info", "当前网络类型/IP/WiFi速率",
                    listOf("WiFi信息", "wifi信息", "连的什么网", "网络信息"),
                    Risk.SAFE) { ctx, _ ->
                    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
                        as ConnectivityManager
                    val caps = runCatching {
                        cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
                    if (caps == null) ToolResult(true, "现在没联网")
                    else {
                        val type = when {
                            caps.hasTransport(
                                NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
                            caps.hasTransport(
                                NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
                            caps.hasTransport(
                                NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                            else -> "已联网"
                        }
                        val ip = runCatching {
                            cm.getLinkProperties(cm.activeNetwork)
                                ?.linkAddresses?.firstOrNull {
                                    it.address is java.net.Inet4Address }
                                ?.address?.hostAddress }.getOrNull().orEmpty()
                        var extra = ""
                        if (type == "WiFi") {
                            val wm = ctx.applicationContext.getSystemService(
                                Context.WIFI_SERVICE)
                                as android.net.wifi.WifiManager
                            @Suppress("DEPRECATION")
                            val info = runCatching { wm.connectionInfo }
                                .getOrNull()
                            val ssid = info?.ssid?.trim('"').orEmpty()
                            extra = if (ssid.isNotEmpty() &&
                                ssid != "<unknown ssid>") "，名称 " + ssid
                            else "，名称系统不给（要定位权限，本应用没要）"
                            if (info != null && info.linkSpeed > 0)
                                extra += "，速率 " + info.linkSpeed + "Mbps"
                        }
                        ToolResult(true, "当前网络 " + type + extra +
                            if (ip.isNotEmpty()) "，IP " + ip else "")
                    }
                },
                SimpleTool("蓝牙设备", "bluetooth_devices",
                    "蓝牙开没开、已配对设备",
                    listOf("蓝牙设备", "蓝牙连了什么", "已配对蓝牙"),
                    Risk.SAFE) { ctx, _ ->
                    val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE)
                        as? android.bluetooth.BluetoothManager
                    val adapter = bm?.adapter
                    when {
                        adapter == null -> ToolResult(false, "这台手机没蓝牙")
                        !adapter.isEnabled -> ToolResult(true, "蓝牙现在关着")
                        else -> try {
                            val bonded = adapter.bondedDevices.orEmpty()
                            if (bonded.isEmpty()) ToolResult(true,
                                "蓝牙开着，没有已配对设备")
                            else ToolResult(true, "蓝牙开着，已配对 " +
                                bonded.size + " 个：\n" +
                                bonded.joinToString("\n") {
                                    runCatching { it.name }.getOrNull()
                                        .orEmpty().ifEmpty { it.address } })
                        } catch (_: SecurityException) {
                            ToolResult(false,
                                "系统不让读配对列表（蓝牙权限没给），只知道蓝牙开着")
                        }
                    }
                })),
            pack("bookmarks", "网址收藏", listOf(SimpleTool("网址收藏",
                "bookmarks", "收藏网址/看收藏/打开收藏",
                listOf("收藏网址", "我的网址收藏", "打开收藏网址",
                    "删网址收藏")) action@{ ctx, t ->
                val f = File(ctx.filesDir, "bookmarks.txt")
                fun load() = if (f.exists()) f.readLines()
                    .filter { "|" in it }.map {
                        it.substringBefore("|") to it.substringAfter("|") }
                    else emptyList()
                fun save(list: List<Pair<String, String>>) = f.writeText(
                    list.joinToString("\n") { it.first + "|" + it.second } +
                        if (list.isEmpty()) "" else "\n")
                val items = load().toMutableList()
                fun pick(arg: String): Int {
                    val n = arg.trim().toIntOrNull()
                    if (n != null) return if (n in 1..items.size) n - 1 else -1
                    return items.indexOfFirst { arg.trim() in it.first }
                }
                when {
                    "打开收藏网址" in t -> {
                        val arg = t.replace("打开收藏网址", "").trim()
                            .trim('：', ':', ' ')
                        val i = if (arg.isEmpty()) -1 else pick(arg)
                        if (i < 0) ToolResult(false,
                            "没找到这个收藏，先说「我的网址收藏」看编号")
                        else openUrl(ctx, items[i].second,
                            "已打开收藏「" + items[i].first + "」",
                            "收藏链接打不开，未执行")
                    }
                    "删网址收藏" in t -> {
                        val arg = t.replace("删网址收藏", "").trim()
                            .trim('：', ':', ' ')
                        val i = if (arg.isEmpty()) -1 else pick(arg)
                        if (i < 0) ToolResult(false, "没找到这个收藏，未删")
                        else {
                            val gone = items.removeAt(i).first; save(items)
                            ToolResult(true, "已删收藏：" + gone)
                        }
                    }
                    "收藏网址" in t && "我的" !in t -> {
                        val rest = t.replace("收藏网址", "").trim()
                            .trim('：', ':', ' ')
                        val url = Regex("https?://[^\\s，。）)】》\"']+")
                            .find(rest)?.value.orEmpty()
                        if (url.isEmpty()) ToolResult(false,
                            "把链接发我，如「收藏网址 官网 https://…」")
                        else {
                            val name = rest.replace(url, "").trim()
                                .replace("|", " ").take(30)
                                .ifEmpty { runCatching {
                                    java.net.URI(url).host.orEmpty() }
                                    .getOrDefault("网址") }
                            items.removeAll { it.second == url }
                            items += name to url; save(items)
                            ToolResult(true, "已收藏「" + name + "」" + url)
                        }
                    }
                    else -> if (items.isEmpty()) ToolResult(true,
                        "还没收藏网址，如「收藏网址 官网 https://…」")
                    else ToolResult(true, "网址收藏：\n" +
                        items.mapIndexed { i, it ->
                            (i + 1).toString() + ". " + it.first + " " + it.second
                        }.joinToString("\n"))
                }
            })),
            pack("quickreply", "快捷回复", listOf(SimpleTool("快捷回复",
                "quick_reply", "存常用回复模板，一句话复制到剪贴板",
                listOf("存回复模板", "我的回复模板", "快捷回复",
                    "删回复模板")) action@{ ctx, t ->
                val f = File(ctx.filesDir, "quick-reply.txt")
                fun load() = if (f.exists()) f.readLines()
                    .filter { "|" in it }.map {
                        it.substringBefore("|") to it.substringAfter("|") }
                    else emptyList()
                fun save(list: List<Pair<String, String>>) = f.writeText(
                    list.joinToString("\n") { it.first + "|" + it.second } +
                        if (list.isEmpty()) "" else "\n")
                val items = load().toMutableList()
                fun pick(arg: String): Int {
                    val n = arg.trim().toIntOrNull()
                    if (n != null) return if (n in 1..items.size) n - 1 else -1
                    return items.indexOfFirst { arg.trim() in it.first }
                }
                when {
                    "存回复模板" in t -> {
                        val rest = t.replace("存回复模板", "").trim()
                            .trim('：', ':', ' ')
                        val sep = rest.indexOfFirst { it in "：: " }
                        if (sep <= 0) ToolResult(false,
                            "这样存：「存回复模板 地址：我家在…」")
                        else {
                            val name = rest.substring(0, sep).trim()
                                .replace("|", " ").take(20)
                            val body = rest.substring(sep + 1).trim()
                                .replace("|", " ").replace("\n", " ")
                                .take(500)
                            if (body.isEmpty()) ToolResult(false,
                                "模板内容是空的，未存")
                            else {
                                items.removeAll { it.first == name }
                                items += name to body; save(items)
                                ToolResult(true, "已存回复模板「" + name + "」")
                            }
                        }
                    }
                    "删回复模板" in t -> {
                        val arg = t.replace("删回复模板", "").trim()
                            .trim('：', ':', ' ')
                        val i = if (arg.isEmpty()) -1 else pick(arg)
                        if (i < 0) ToolResult(false, "没找到这个模板，未删")
                        else {
                            val gone = items.removeAt(i).first; save(items)
                            ToolResult(true, "已删模板：" + gone)
                        }
                    }
                    "我的回复模板" in t -> if (items.isEmpty())
                        ToolResult(true, "还没存模板，如「存回复模板 地址：…」")
                    else ToolResult(true, "回复模板：\n" +
                        items.mapIndexed { i, it ->
                            (i + 1).toString() + ". " + it.first + "：" +
                                it.second.take(40)
                        }.joinToString("\n"))
                    else -> {
                        val arg = t.replace("快捷回复", "").trim()
                            .trim('：', ':', ' ')
                        val i = if (arg.isEmpty()) -1 else pick(arg)
                        if (i < 0) ToolResult(false,
                            "没找到这个模板，先说「我的回复模板」看编号")
                        else {
                            val cm = ctx.getSystemService(
                                Context.CLIPBOARD_SERVICE)
                                as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData
                                .newPlainText("Aperio", items[i].second))
                            ToolResult(true, "模板「" + items[i].first +
                                "」已复制到剪贴板，去聊天里粘贴发送")
                        }
                    }
                }
            })),
            pack("textcrypto", "文本加密", listOf(
                SimpleTool("加密文字", "text_encrypt",
                    "用口令加密一段文字（本机 AES，口令丢了找不回）",
                    listOf("加密文字", "加密这段")) { _, t ->
                    val m = Regex("口令[:：]\\s*(\\S+)\\s+内容[:：]\\s*(.+)",
                        RegexOption.DOT_MATCHES_ALL).find(t)
                    if (m == null) ToolResult(false,
                        "这样说：「加密文字 口令：abc 内容：要加密的话」")
                    else try {
                        val salt = ByteArray(16).also {
                            java.security.SecureRandom().nextBytes(it) }
                        val iv = ByteArray(12).also {
                            java.security.SecureRandom().nextBytes(it) }
                        val spec = javax.crypto.spec.PBEKeySpec(
                            m.groupValues[1].toCharArray(), salt, 100_000, 256)
                        val keyBytes = javax.crypto.SecretKeyFactory
                            .getInstance("PBKDF2WithHmacSHA256")
                            .generateSecret(spec).encoded
                        val cipher = javax.crypto.Cipher
                            .getInstance("AES/GCM/NoPadding")
                        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,
                            javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                            javax.crypto.spec.GCMParameterSpec(128, iv))
                        val ct = cipher.doFinal(
                            m.groupValues[2].trim().toByteArray(Charsets.UTF_8))
                        val packed = android.util.Base64.encodeToString(
                            salt + iv + ct, android.util.Base64.NO_WRAP)
                        ToolResult(true, "密文（口令丢了找不回，自己记好口令）：\n" +
                            "AP2ENC1:" + packed)
                    } catch (_: Exception) {
                        ToolResult(false, "加密失败，未生成密文")
                    }
                },
                SimpleTool("解密文字", "text_decrypt",
                    "用口令解密 AP2ENC1 密文",
                    listOf("解密文字", "解密这段")) { _, t ->
                    val m = Regex("口令[:：]\\s*(\\S+)\\s+密文[:：]\\s*(\\S+)")
                        .find(t)
                    if (m == null) ToolResult(false,
                        "这样说：「解密文字 口令：abc 密文：AP2ENC1:…」")
                    else try {
                        val raw = android.util.Base64.decode(
                            m.groupValues[2].removePrefix("AP2ENC1:"),
                            android.util.Base64.NO_WRAP)
                        if (raw.size <= 28) throw IllegalArgumentException("short")
                        val salt = raw.copyOfRange(0, 16)
                        val iv = raw.copyOfRange(16, 28)
                        val ct = raw.copyOfRange(28, raw.size)
                        val spec = javax.crypto.spec.PBEKeySpec(
                            m.groupValues[1].toCharArray(), salt, 100_000, 256)
                        val keyBytes = javax.crypto.SecretKeyFactory
                            .getInstance("PBKDF2WithHmacSHA256")
                            .generateSecret(spec).encoded
                        val cipher = javax.crypto.Cipher
                            .getInstance("AES/GCM/NoPadding")
                        cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                            javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                            javax.crypto.spec.GCMParameterSpec(128, iv))
                        ToolResult(true, "原文：\n" + String(
                            cipher.doFinal(ct), Charsets.UTF_8))
                    } catch (_: Exception) {
                        ToolResult(false, "解密失败：口令不对或密文不完整")
                    }
                })),
            pack("filezip", "文件压缩", listOf(
                // 解压放前面：「解压缩文件」含「压缩文件」，先匹配解压
                SimpleTool("解压文件", "file_unzip",
                    "把下载目录里的 zip 解压到同名文件夹",
                    listOf("解压文件", "解压缩文件")) action@{ ctx, t ->
                    val kw = t.replace("解压缩文件", "").replace("解压文件", "")
                        .trim().trim('：', ':', ' ')
                    val dir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS)
                    val listed = dir.listFiles()
                        ?: return@action ToolResult(false,
                            "读不了下载目录：去设置→权限开「文件访问」再试")
                    val src = listed.filter {
                        it.isFile && it.extension.lowercase() == "zip" &&
                            (kw.isEmpty() || kw.lowercase() in it.name.lowercase())
                    }.maxByOrNull { it.lastModified() }
                        ?: return@action ToolResult(false,
                            "下载目录没找到 zip 文件" +
                                if (kw.isNotEmpty()) "（带「" + kw + "」）" else "")
                    try {
                        val outDir = File(dir, src.nameWithoutExtension)
                            .apply { mkdirs() }
                        val base = outDir.canonicalPath
                        var count = 0; var total = 0L
                        java.util.zip.ZipInputStream(
                            java.io.FileInputStream(src)).use { zip ->
                            var e = zip.nextEntry
                            while (e != null) {
                                if (++count > 500)
                                    throw IllegalStateException("too many")
                                val target = File(outDir, e.name)
                                // 防压缩包路径穿越，不写到文件夹外
                                if (!target.canonicalPath.startsWith(
                                        base + File.separator) &&
                                    target.canonicalPath != base)
                                    throw IllegalStateException("path")
                                if (e.isDirectory) target.mkdirs()
                                else {
                                    target.parentFile?.mkdirs()
                                    java.io.FileOutputStream(target).use { out ->
                                        val buf = ByteArray(8192)
                                        while (true) {
                                            val n = zip.read(buf)
                                            if (n < 0) break
                                            total += n
                                            if (total > 200L * 1024 * 1024)
                                                throw IllegalStateException("big")
                                            out.write(buf, 0, n)
                                        }
                                    }
                                }
                                zip.closeEntry(); e = zip.nextEntry
                            }
                        }
                        if (count == 0) ToolResult(false,
                            "这个 zip 是空的或已损坏：" + src.name)
                        else ToolResult(true, "已解压 " + src.name + "（" +
                            count + " 项）到下载目录/" + outDir.name)
                    } catch (_: Exception) {
                        ToolResult(false, "解压失败，压缩包可能损坏或过大")
                    }
                },
                SimpleTool("压缩文件", "file_zip",
                    "把下载目录里的文件打包成 zip",
                    listOf("压缩文件", "打包文件")) action@{ ctx, t ->
                    if (t.trim().startsWith("解"))
                        return@action ToolResult(false,
                            "这是解压，说「解压文件 名字」")
                    val kw = t.replace("压缩文件", "").replace("打包文件", "")
                        .trim().trim('：', ':', ' ')
                    if (kw.isEmpty()) return@action ToolResult(false,
                        "说清压哪个，如「压缩文件 报告」")
                    val dir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS)
                    val listed = dir.listFiles()
                        ?: return@action ToolResult(false,
                            "读不了下载目录：去设置→权限开「文件访问」再试")
                    val src = listed.filter {
                        it.isFile && it.extension.lowercase() != "zip" &&
                            kw.lowercase() in it.name.lowercase()
                    }.maxByOrNull { it.lastModified() }
                        ?: return@action ToolResult(false,
                            "下载目录没找到带「" + kw + "」的文件")
                    try {
                        val outFile = File(dir, src.nameWithoutExtension + ".zip")
                        java.util.zip.ZipOutputStream(
                            java.io.FileOutputStream(outFile)).use { zip ->
                            zip.putNextEntry(
                                java.util.zip.ZipEntry(src.name))
                            java.io.FileInputStream(src).use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                        ToolResult(true, "已打包 " + src.name + " → " +
                            outFile.name + "（" + (outFile.length() / 1024) +
                            "KB），在下载目录")
                    } catch (_: Exception) {
                        ToolResult(false, "打包失败，未生成 zip")
                    }
                })),
            pack("displayctl", "亮度勿扰", listOf(
                SimpleTool("屏幕亮度", "screen_brightness", "调屏幕亮度百分比",
                    listOf("屏幕亮度", "亮度调到")) action@{ ctx, t ->
                    val pct = Regex("(\\d{1,3})").find(t)?.groupValues?.get(1)
                        ?.toIntOrNull()
                        ?: return@action ToolResult(false,
                            "说清亮度，如「亮度调到50」")
                    if (!android.provider.Settings.System.canWrite(ctx)) {
                        try {
                            ctx.startActivity(Intent(
                                android.provider.Settings
                                    .ACTION_MANAGE_WRITE_SETTINGS,
                                Uri.parse("package:" + ctx.packageName))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            ToolResult(false, "还没给「修改系统设置」权限：" +
                                "已打开授权页，打开后回来再说一次，未调亮度")
                        } catch (_: Exception) {
                            ToolResult(false, "授权页打不开，未调亮度")
                        }
                    } else try {
                        val cr = ctx.contentResolver
                        android.provider.Settings.System.putInt(cr,
                            android.provider.Settings.System
                                .SCREEN_BRIGHTNESS_MODE,
                            android.provider.Settings.System
                                .SCREEN_BRIGHTNESS_MODE_MANUAL)
                        android.provider.Settings.System.putInt(cr,
                            android.provider.Settings.System.SCREEN_BRIGHTNESS,
                            (pct.coerceIn(1, 100) * 255 / 100).coerceAtLeast(1))
                        ToolResult(true, "亮度已调到 " + pct.coerceIn(1, 100) +
                            "%（手动亮度，自动亮度已关）")
                    } catch (_: Exception) {
                        ToolResult(false, "亮度没调上，未执行")
                    }
                },
                SimpleTool("勿扰蓝牙开关", "dnd_bluetooth",
                    "开关勿扰模式/蓝牙（蓝牙关闭走系统设置）",
                    listOf("打开勿扰", "关闭勿扰", "打开蓝牙", "关闭蓝牙"))
                action@{ ctx, t ->
                    when {
                        "勿扰" in t -> {
                            val nm = ctx.getSystemService(
                                Context.NOTIFICATION_SERVICE)
                                as android.app.NotificationManager
                            if (!nm.isNotificationPolicyAccessGranted) {
                                try {
                                    ctx.startActivity(Intent(
                                        android.provider.Settings
                                            .ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    ToolResult(false, "还没给勿扰权限：" +
                                        "已打开授权页，允许 Aperio 后再说一次，未开关")
                                } catch (_: Exception) {
                                    ToolResult(false, "授权页打不开，未执行")
                                }
                            } else try {
                                val on = "打开" in t
                                nm.setInterruptionFilter(if (on)
                                    android.app.NotificationManager
                                        .INTERRUPTION_FILTER_PRIORITY
                                else android.app.NotificationManager
                                    .INTERRUPTION_FILTER_ALL)
                                ToolResult(true, if (on) "勿扰已打开" else "勿扰已关闭")
                            } catch (_: Exception) {
                                ToolResult(false, "勿扰没开关成功，未执行")
                            }
                        }
                        "打开蓝牙" in t && "设置" !in t -> try {
                            val adapter = (ctx.getSystemService(
                                Context.BLUETOOTH_SERVICE)
                                as? android.bluetooth.BluetoothManager)?.adapter
                            if (adapter == null)
                                ToolResult(false, "这台手机没蓝牙")
                            else if (adapter.isEnabled)
                                ToolResult(true, "蓝牙本来就开着")
                            else {
                                ctx.startActivity(Intent(
                                    android.bluetooth.BluetoothAdapter
                                        .ACTION_REQUEST_ENABLE)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                ToolResult(true,
                                    "已弹出系统蓝牙开启确认，点允许就开")
                            }
                        } catch (_: Exception) {
                            ToolResult(false, "蓝牙开启弹窗打不开，未执行")
                        }
                        else -> try {
                            // 新系统不许应用直接关蓝牙，诚实跳设置手动关
                            ctx.startActivity(Intent(
                                android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            ToolResult(true,
                                "新系统不让应用直接关蓝牙，已打开蓝牙设置，手动关一下")
                        } catch (_: Exception) {
                            ToolResult(false, "蓝牙设置打不开，未执行")
                        }
                    }
                })),
            pack("pomodoro", "番茄计时", listOf(SimpleTool("番茄计时",
                "pomodoro_timer", "计时/番茄钟，到点通知提醒（不是闹钟）",
                listOf("番茄钟", "开始计时", "计时提醒我")) action@{ ctx, t ->
                if ("闹钟" in t) return@action ToolResult(false,
                    "闹钟功能已去掉，未设置。计时请说「番茄钟25分钟」")
                val mins = Regex("(\\d{1,3})\\s*分钟").find(t)
                    ?.groupValues?.get(1)?.toIntOrNull()
                    ?: if ("番茄钟" in t) 25 else null
                if (mins == null || mins !in 1..180)
                    return@action ToolResult(false,
                        "说清分钟数，如「番茄钟25分钟」或「开始计时10分钟」（1-180分钟）")
                val am = ctx.getSystemService(Context.ALARM_SERVICE)
                    as? android.app.AlarmManager
                    ?: return@action ToolResult(false, "系统定时服务不可用，未计时")
                if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms())
                    return@action ToolResult(false,
                        "准时提醒权限没开，计时没设上。请在系统设置→应用→" +
                            "Aperio→闹钟和提醒里打开")
                try {
                    // 复用提醒的到点通知通路（同一接收器/清单），不另造一套
                    val at = System.currentTimeMillis() + mins * 60_000L
                    val fire = android.app.PendingIntent.getBroadcast(
                        ctx, (at % Int.MAX_VALUE).toInt(),
                        Intent(ctx, AlarmReceiver::class.java)
                            .putExtra("title", "计时结束")
                            .putExtra("at", at)
                            .putExtra("label", mins.toString() + " 分钟到了"),
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                            android.app.PendingIntent.FLAG_IMMUTABLE)
                    am.setExactAndAllowWhileIdle(
                        android.app.AlarmManager.RTC_WAKEUP, at, fire)
                    ReminderStore.add(ctx, at, "计时结束",
                        mins.toString() + " 分钟到了")
                    val warn = if (Build.VERSION.SDK_INT >= 33 &&
                        ctx.checkSelfPermission(
                            android.Manifest.permission.POST_NOTIFICATIONS) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED)
                        "。但通知权限还没给，到点可能不弹" else ""
                    ToolResult(true, "开始计时 " + mins + " 分钟，" +
                        SimpleDateFormat("HH:mm", Locale.CHINA)
                            .format(Date(at)) + " 到点提醒" + warn)
                } catch (_: Exception) {
                    ToolResult(false, "计时没设上，检查提醒权限")
                }
            })),
            pack("lifecalc", "生活计算", listOf(SimpleTool("生活计算",
                "life_calc", "BMI/油耗/房贷月供",
                listOf("算BMI", "算bmi", "算油耗", "房贷月供"),
                Risk.SAFE) action@{ _, t ->
                fun num(p: String) = Regex(p).find(t)?.groupValues?.get(1)
                    ?.toDoubleOrNull()
                fun fmt(v: Double, d: Int = 1) =
                    String.format(Locale.CHINA, "%." + d + "f", v)
                when {
                    "油耗" in t -> {
                        val km = num("(\\d+(?:\\.\\d+)?)\\s*公里")
                        val liter = num("(\\d+(?:\\.\\d+)?)\\s*升")
                        if (km == null || liter == null || km <= 0)
                            ToolResult(false,
                                "这样说：「算油耗 500公里用了35升」")
                        else ToolResult(true, "百公里油耗约 " +
                            fmt(liter / km * 100) + " 升")
                    }
                    "房贷" in t -> {
                        val wan = num("(\\d+(?:\\.\\d+)?)\\s*万")
                        val yuan = num("(\\d+(?:\\.\\d+)?)\\s*元")
                        val years = num("(\\d+)\\s*年")?.toInt()
                        val rate = num("(\\d+(?:\\.\\d+)?)\\s*%")
                        val principal = wan?.times(10000) ?: yuan
                        if (principal == null || years == null ||
                            rate == null || years !in 1..50)
                            ToolResult(false, "这样说：「房贷月供 100万30年利率3.1%」")
                        else {
                            val r = rate / 100 / 12
                            val n = years * 12
                            val monthly = if (r == 0.0) principal / n
                            else principal * r * Math.pow(1 + r, n.toDouble()) /
                                (Math.pow(1 + r, n.toDouble()) - 1)
                            ToolResult(true, "等额本息月供约 " +
                                fmt(monthly, 0) + " 元（本金 " +
                                fmt(principal / 10000, 0) + " 万，" + years +
                                " 年，年利率 " + rate + "%；总利息约 " +
                                fmt((monthly * n - principal) / 10000) +
                                " 万，银行实际以合同为准）")
                        }
                    }
                    else -> {
                        val hRaw = num("身高\\s*(\\d+(?:\\.\\d+)?)")
                        val w = num("体重\\s*(\\d+(?:\\.\\d+)?)")
                        if (hRaw == null || w == null || hRaw <= 0)
                            ToolResult(false, "这样说：「算BMI 身高170体重65」")
                        else {
                            val h = if (hRaw > 3) hRaw / 100 else hRaw
                            val bmi = w / (h * h)
                            val level = when {
                                bmi < 18.5 -> "偏瘦"
                                bmi < 24 -> "正常"
                                bmi < 28 -> "超重"
                                else -> "肥胖"
                            }
                            ToolResult(true, "BMI " + fmt(bmi) + "（" + level +
                                "，中国成人标准仅供参考）")
                        }
                    }
                }
            })),
            // 生态再补一批：只读分析/本地处理为主，不新增权限/依赖，
            // 写操作（朗读出声）走确认；失败明说，不拿空结果冒充
            pack("notifdigest", "通知摘要", listOf(SimpleTool("通知摘要",
                "notification_digest", "按应用汇总最近通知条数和最新一条",
                listOf("通知摘要", "通知汇总", "谁发了通知"),
                Risk.SAFE) { ctx, t ->
                if (!ApNotificationListener.running)
                    ToolResult(false,
                        "通知读取没开，先去设置→权限开启，未读取")
                else {
                    var kw = t
                    listOf("通知摘要", "通知汇总", "谁发了通知")
                        .forEach { kw = kw.replace(it, "") }
                    kw = kw.trim().trim('：', ':', ' ')
                    if (kw in listOf("一下", "看看", "看一下")) kw = ""
                    val pm = ctx.packageManager
                    fun label(pkg: String) = runCatching {
                        pm.getApplicationLabel(
                            pm.getApplicationInfo(pkg, 0)).toString()
                    }.getOrDefault(pkg)
                    val all = ApNotificationListener.snapshot()
                    val groups = all.groupBy { it.first }
                        .map { (pkg, list) -> Triple(label(pkg), list.size,
                            list.first()) }
                        .filter { kw.isEmpty() || kw in it.first }
                        .sortedByDescending { it.second }
                    when {
                        all.isEmpty() -> ToolResult(true,
                            "最近没有通知，没什么可汇总的")
                        groups.isEmpty() -> ToolResult(true,
                            "最近通知里没有「" + kw + "」的")
                        else -> ToolResult(true, "通知摘要（最近 " +
                            all.size + " 条，" + groups.size + " 个应用）：\n" +
                            groups.joinToString("\n") { g ->
                                g.first + " " + g.second + " 条，最新：" +
                                    listOf(g.third.second, g.third.third)
                                        .filter { it.isNotBlank() }
                                        .joinToString(" ").take(80)
                            } + "\n看原文说「最近通知」")
                    }
                }
            })),
            pack("storageadvice", "存储清理建议", listOf(SimpleTool(
                "存储清理建议", "storage_advice",
                "分析大文件/安装包/久未动文件占多少，只分析不删",
                listOf("存储清理建议", "清理建议", "哪些文件占空间",
                    "大文件排行"), Risk.SAFE) { _, _ ->
                val stat = StatFs(Environment.getDataDirectory().path)
                fun fmt(bytes: Long): String = when {
                    bytes >= 1024L * 1024 * 1024 -> String.format(
                        Locale.CHINA, "%.2fGB", bytes / 1073741824.0)
                    bytes >= 1024L * 1024 -> String.format(
                        Locale.CHINA, "%.0fMB", bytes / 1048576.0)
                    else -> (bytes / 1024).toString() + "KB"
                }
                val roots = listOf(
                    Environment.DIRECTORY_DOWNLOADS,
                    Environment.DIRECTORY_DCIM,
                    Environment.DIRECTORY_PICTURES,
                    Environment.DIRECTORY_MOVIES,
                    Environment.DIRECTORY_DOCUMENTS).map {
                    Environment.getExternalStoragePublicDirectory(it) }
                var readable = false
                var scanned = 0
                var capped = false
                val big = mutableListOf<File>()
                var archiveCount = 0; var archiveBytes = 0L
                var oldCount = 0; var oldBytes = 0L
                val oldBefore = System.currentTimeMillis() -
                    180L * 24 * 3600 * 1000
                fun scan(dir: File, depth: Int) {
                    if (capped) return
                    val kids = dir.listFiles() ?: return
                    readable = true
                    for (f in kids) {
                        if (capped) return
                        if (f.isFile) {
                            if (++scanned > 4000) { capped = true; return }
                            val size = f.length()
                            if (size >= 10L * 1024 * 1024) {
                                big += f
                                if (f.lastModified() < oldBefore) {
                                    oldCount++; oldBytes += size
                                }
                            }
                            if (f.extension.lowercase() in listOf(
                                    "apk", "zip", "rar", "7z")) {
                                archiveCount++; archiveBytes += size
                            }
                        } else if (f.isDirectory && depth < 3 &&
                            !f.name.startsWith(".")) scan(f, depth + 1)
                    }
                }
                roots.forEach { scan(it, 0) }
                if (!readable) ToolResult(false,
                    "读不了存储目录：去设置→权限开「文件访问」再试，未分析")
                else {
                    val top = big.sortedByDescending { it.length() }
                        .take(8)
                    ToolResult(true, "存储共 " + fmt(stat.totalBytes) +
                        "，可用 " + fmt(stat.availableBytes) + "。扫了 " +
                        scanned + " 个文件" +
                        (if (capped) "（太多，只扫前4000个）" else "") +
                        "：\n" +
                        (if (top.isEmpty()) "没找到 10MB 以上的大文件"
                        else "大文件排行：\n" + top.joinToString("\n") {
                            it.name + "（" + fmt(it.length()) + "，在 " +
                                (it.parentFile?.name ?: "?") + "）" }) +
                        "\n安装包/压缩包 " + archiveCount + " 个，占 " +
                        fmt(archiveBytes) + "；半年没动的大文件 " +
                        oldCount + " 个，占 " + fmt(oldBytes) +
                        "。\n建议先清用完的安装包和压缩包，" +
                        "大视频挪走或删。只分析，没删任何文件")
                }
            })),
            pack("qrdecode", "二维码识别", listOf(SimpleTool("识别二维码",
                "qr_decode", "识别最近一张图片（或带关键词）里的二维码/条形码",
                listOf("识别二维码", "图片里的二维码", "扫图片二维码",
                    "识别条形码"), Risk.SAFE) action@{ _, t ->
                var kw = t
                listOf("识别二维码", "图片里的二维码", "扫图片二维码",
                    "识别条形码").forEach { kw = kw.replace(it, "") }
                kw = kw.trim().trim('：', ':', ' ')
                val roots = listOf(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DCIM),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS))
                var readable = false
                val candidates = mutableListOf<File>()
                fun scan(dir: File, depth: Int) {
                    val kids = dir.listFiles() ?: return
                    readable = true
                    kids.forEach { f ->
                        if (f.isFile && f.extension.lowercase() in
                            listOf("jpg", "jpeg", "png", "webp", "bmp") &&
                            (kw.isEmpty() ||
                                kw.lowercase() in f.name.lowercase()))
                            candidates += f
                        else if (f.isDirectory && depth < 2) scan(f, depth + 1)
                    }
                }
                roots.forEach { scan(it, 0) }
                val src = candidates.maxByOrNull { it.lastModified() }
                    ?: return@action ToolResult(false, if (!readable)
                        "读不了图片目录：去设置→权限开「文件访问」再试"
                    else "没找到图片" +
                        if (kw.isNotEmpty()) "（带「" + kw + "」）" else "")
                var bmp: android.graphics.Bitmap? = null
                try {
                    val bounds = android.graphics.BitmapFactory.Options()
                        .apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(src.path, bounds)
                    if (bounds.outWidth <= 0) return@action ToolResult(false,
                        "这张图片读不出来：" + src.name)
                    var sample = 1
                    while (bounds.outWidth / sample > 1600 ||
                        bounds.outHeight / sample > 1600) sample *= 2
                    bmp = android.graphics.BitmapFactory.decodeFile(src.path,
                        android.graphics.BitmapFactory.Options()
                            .apply { inSampleSize = sample })
                        ?: return@action ToolResult(false,
                            "这张图片解码失败：" + src.name)
                    val bmpVal = bmp ?: return@action ToolResult(false,
                        "这张图片解码失败：" + src.name)
                    val pixels = IntArray(bmpVal.width * bmpVal.height)
                    bmpVal.getPixels(pixels, 0, bmpVal.width, 0, 0,
                        bmpVal.width, bmpVal.height)
                    val source = com.google.zxing.RGBLuminanceSource(
                        bmpVal.width, bmpVal.height, pixels)
                    val hints = mapOf(
                        com.google.zxing.DecodeHintType.TRY_HARDER to true,
                        com.google.zxing.DecodeHintType.POSSIBLE_FORMATS to
                            listOf(com.google.zxing.BarcodeFormat.QR_CODE,
                                com.google.zxing.BarcodeFormat.DATA_MATRIX,
                                com.google.zxing.BarcodeFormat.AZTEC,
                                com.google.zxing.BarcodeFormat.CODE_128,
                                com.google.zxing.BarcodeFormat.EAN_13,
                                com.google.zxing.BarcodeFormat.EAN_8))
                    val reader = com.google.zxing.MultiFormatReader()
                    fun tryDecode(
                        s: com.google.zxing.LuminanceSource) = try {
                        reader.decode(com.google.zxing.BinaryBitmap(
                            com.google.zxing.common.HybridBinarizer(s)),
                            hints)
                    } catch (_: Exception) { null }
                    val result = tryDecode(source)
                        ?: tryDecode(source.invert())
                    if (result == null) ToolResult(false,
                        "「" + src.name + "」里没识别到二维码/条形码，" +
                            "换张清楚点的图或带关键词指定图片")
                    else ToolResult(true, "「" + src.name + "」识别到" +
                        result.barcodeFormat.name + "：\n" +
                        result.text.take(2000) +
                        (if (result.text.startsWith("http"))
                            "\n要打开就说「读链接 " + result.text.take(200) +
                                "」，没自动打开" else ""))
                } catch (_: Exception) {
                    ToolResult(false, "二维码识别失败：" + src.name)
                } finally {
                    bmp?.recycle()
                }
            })),
            pack("textdigest", "文本摘要朗读", listOf(
                SimpleTool("本地摘要", "local_summary",
                    "本地抽句摘要，不联网不走模型",
                    listOf("本地摘要", "摘要这段", "总结这段文字"),
                    Risk.SAFE) { _, t ->
                    var body = t
                    listOf("本地摘要", "摘要这段", "总结这段文字")
                        .forEach { body = body.replace(it, "") }
                    body = body.trim().trim('：', ':', ' ')
                    if (body.length < 120) ToolResult(false,
                        "文字太短不用摘要（" + body.length +
                            " 字），把长文发我，如「本地摘要：……」")
                    else {
                        val sentences = body.replace("\r", "")
                            .split(Regex("(?<=[。！？!?；;])|\\n+"))
                            .map { it.trim() }.filter { it.length >= 4 }
                        if (sentences.size <= 3) ToolResult(true,
                            "只有 " + sentences.size + " 句，不用摘要：\n" +
                                sentences.joinToString("\n"))
                        else {
                            // 抽句：双字词频越高的句子越像主题句
                            val freq = mutableMapOf<String, Int>()
                            sentences.forEach { s ->
                                s.filter { it.isLetterOrDigit() }
                                    .windowed(2).forEach { bg ->
                                        freq[bg] = (freq[bg] ?: 0) + 1 }
                            }
                            val scored = sentences.mapIndexed { i, s ->
                                val score = s.filter {
                                    it.isLetterOrDigit() }.windowed(2)
                                    .sumOf { (freq[it] ?: 1) - 1 } /
                                    Math.sqrt(s.length.toDouble())
                                i to score
                            }
                            val keep = minOf(6, maxOf(2,
                                sentences.size / 3))
                            val picked = scored
                                .sortedByDescending { it.second }
                                .take(keep).map { it.first }.sorted()
                            val out = picked.joinToString("\n") {
                                sentences[it] }
                            ToolResult(true, "本地抽句摘要（原文 " +
                                body.length + " 字→" + out.length +
                                " 字，不联网；是抽原句不是改写）：\n" + out)
                        }
                    }
                },
                SimpleTool("朗读文字", "read_aloud",
                    "用系统语音朗读一段文字（前600字）",
                    listOf("朗读这段", "念一下这段", "读出这段文字"))
                action@{ ctx, t ->
                    var body = t
                    listOf("朗读这段", "念一下这段", "读出这段文字")
                        .forEach { body = body.replace(it, "") }
                    body = body.trim().trim('：', ':', ' ')
                    if (body.isEmpty()) return@action ToolResult(false,
                        "把要朗读的文字发我，如「朗读这段：……」")
                    val speakText = body.take(600)
                    val latch = java.util.concurrent.CountDownLatch(1)
                    val okRef = java.util.concurrent.atomic.AtomicBoolean(false)
                    val errRef = java.util.concurrent.atomic
                        .AtomicReference("")
                    try {
                        readAloudTts?.shutdown()
                        var engine: android.speech.tts.TextToSpeech? = null
                        engine = android.speech.tts.TextToSpeech(
                            ctx.applicationContext) { status ->
                            if (status !=
                                android.speech.tts.TextToSpeech.SUCCESS) {
                                errRef.set("系统语音引擎没起来")
                                latch.countDown()
                            } else {
                                val lang = runCatching {
                                    engine?.setLanguage(Locale.CHINA)
                                }.getOrNull()
                                if (lang == null || lang ==
                                    android.speech.tts.TextToSpeech
                                        .LANG_MISSING_DATA || lang ==
                                    android.speech.tts.TextToSpeech
                                        .LANG_NOT_SUPPORTED) {
                                    errRef.set("本机缺中文语音包，朗读不了")
                                    latch.countDown()
                                } else {
                                    engine?.setOnUtteranceProgressListener(
                                        object : android.speech.tts
                                            .UtteranceProgressListener() {
                                            override fun onStart(id: String?) {}
                                            override fun onDone(id: String?) {
                                                engine?.shutdown()
                                                if (readAloudTts === engine)
                                                    readAloudTts = null
                                            }
                                            @Deprecated("旧回调")
                                            override fun onError(id: String?) {
                                                engine?.shutdown()
                                                if (readAloudTts === engine)
                                                    readAloudTts = null
                                            }
                                        })
                                    val r = engine?.speak(speakText,
                                        android.speech.tts.TextToSpeech
                                            .QUEUE_FLUSH, null, "ap2-read")
                                    if (r == android.speech.tts.TextToSpeech
                                            .SUCCESS) okRef.set(true)
                                    else errRef.set("语音引擎拒绝朗读")
                                    latch.countDown()
                                }
                            }
                        }
                        readAloudTts = engine
                    } catch (_: Exception) {
                        return@action ToolResult(false,
                            "朗读启动失败，未朗读")
                    }
                    val finished = latch.await(4,
                        java.util.concurrent.TimeUnit.SECONDS)
                    when {
                        !finished -> {
                            readAloudTts?.shutdown(); readAloudTts = null
                            ToolResult(false,
                                "朗读引擎没响应，未朗读，稍后再试")
                        }
                        okRef.get() -> ToolResult(true, "正在朗读（" +
                            speakText.length + " 字" +
                            (if (body.length > 600) "，只读前600字" else "") +
                            "）")
                        else -> {
                            readAloudTts?.shutdown(); readAloudTts = null
                            ToolResult(false, errRef.get()
                                .ifEmpty { "朗读失败" } + "，未朗读")
                        }
                    }
                })),
            pack("dateinterval", "日期间隔", listOf(SimpleTool("日期间隔",
                "date_interval", "两个日期相隔几天/N天后或前是几号",
                listOf("日期间隔", "相隔几天", "相隔多少天", "天后是几号",
                    "天前是几号"), Risk.SAFE) { _, t ->
                val weekNames = listOf("一", "二", "三", "四", "五", "六", "日")
                fun show(d: java.time.LocalDate) = d.toString() + "（星期" +
                    weekNames[d.dayOfWeek.value - 1] + "）"
                try {
                    val dates = mutableListOf<java.time.LocalDate>()
                    var rest = t
                    Regex("(\\d{4})[-年/.](\\d{1,2})[-月/.](\\d{1,2})日?")
                        .findAll(t).forEach { m ->
                            dates += java.time.LocalDate.of(
                                m.groupValues[1].toInt(),
                                m.groupValues[2].toInt(),
                                m.groupValues[3].toInt())
                            rest = rest.replace(m.value, " ")
                        }
                    if (dates.size < 2) {
                        val year = java.time.LocalDate.now().year
                        Regex("(\\d{1,2})月(\\d{1,2})日").findAll(rest)
                            .forEach { m ->
                                dates += java.time.LocalDate.of(year,
                                    m.groupValues[1].toInt(),
                                    m.groupValues[2].toInt())
                            }
                    }
                    val offset = Regex("(\\d{1,4})\\s*天(后|前)").find(t)
                    when {
                        dates.size >= 2 -> {
                            val days = java.time.temporal.ChronoUnit.DAYS
                                .between(dates[0], dates[1])
                            ToolResult(true, show(dates[0]) + " 到 " +
                                show(dates[1]) + " 相隔 " +
                                Math.abs(days) + " 天（约 " +
                                (Math.abs(days) / 7) + " 周余 " +
                                (Math.abs(days) % 7) + " 天）")
                        }
                        offset != null -> {
                            val n = offset.groupValues[1].toLong()
                            val base = dates.firstOrNull()
                                ?: java.time.LocalDate.now()
                            val target = if (offset.groupValues[2] == "后")
                                base.plusDays(n) else base.minusDays(n)
                            ToolResult(true, show(base) + " " + n + " 天" +
                                offset.groupValues[2] + "是 " + show(target))
                        }
                        else -> ToolResult(false,
                            "这样说：「日期间隔 2026-01-01 到 2026-12-16」" +
                                "或「30天后是几号」")
                    }
                } catch (_: Exception) {
                    ToolResult(false, "日期不对，如「日期间隔 2026-01-01 到 2026-12-16」")
                }
            })),
            pack("randomdecide", "随机决定", listOf(SimpleTool("随机决定",
                "random_decide", "在几个选项里随机选一个/抛硬币",
                listOf("帮我选一个", "随机选一个", "替我决定", "抛硬币",
                    "扔硬币"), Risk.SAFE) { _, t ->
                if ("硬币" in t) {
                    val side = if (java.security.SecureRandom()
                            .nextBoolean()) "正面" else "反面"
                    ToolResult(true, "抛硬币结果：" + side)
                } else {
                    var rest = t
                    listOf("帮我选一个", "随机选一个", "替我决定")
                        .forEach { rest = rest.replace(it, "") }
                    rest = rest.trim().trim('：', ':', ' ')
                    if ("：" in rest || ":" in rest)
                        rest = rest.substringAfterLast("：")
                            .substringAfterLast(":")
                    val options = rest.split(Regex(
                        "还是|或者|或|、|，|,|/|；|;|\\s+"))
                        .map { it.trim().trim('。', '？', '?', '！', '!') }
                        .filter { it.isNotEmpty() }.distinct()
                    if (options.size < 2) ToolResult(false,
                        "给至少两个选项，如「帮我选一个：火锅还是烧烤」")
                    else {
                        val pick = options[java.security.SecureRandom()
                            .nextInt(options.size)]
                        ToolResult(true, "在「" +
                            options.joinToString(" / ") +
                            "」里随机选了：" + pick)
                    }
                }
            })),
            pack("filehash", "文件校验", listOf(SimpleTool("文件校验",
                "file_hash", "算下载目录里文件的 MD5/SHA-256，可比对校验值",
                listOf("文件哈希", "校验文件", "算文件指纹", "文件校验值"),
                Risk.SAFE) action@{ _, t ->
                val expected = Regex("\\b[0-9a-fA-F]{64}\\b|\\b[0-9a-fA-F]{32}\\b")
                    .find(t)?.value?.lowercase().orEmpty()
                var kw = t.replace(expected, "")
                listOf("文件哈希", "校验文件", "算文件指纹", "文件校验值",
                    "SHA-256", "sha-256", "SHA256", "sha256", "MD5", "md5")
                    .forEach { kw = kw.replace(it, "") }
                kw = kw.trim().trim('：', ':', ' ')
                if (kw.isEmpty()) return@action ToolResult(false,
                    "说清哪个文件，如「校验文件 报告.pdf」" +
                        "（可把官方校验值一起发我比对）")
                val dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS)
                val listed = dir.listFiles()
                    ?: return@action ToolResult(false,
                        "读不了下载目录：去设置→权限开「文件访问」再试")
                val matches = listed.filter {
                    it.isFile && kw.lowercase() in it.name.lowercase() }
                val src = matches.maxByOrNull { it.lastModified() }
                    ?: return@action ToolResult(false,
                        "下载目录没找到带「" + kw + "」的文件")
                try {
                    val md5 = java.security.MessageDigest.getInstance("MD5")
                    val sha = java.security.MessageDigest
                        .getInstance("SHA-256")
                    java.io.FileInputStream(src).use { input ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            md5.update(buf, 0, n); sha.update(buf, 0, n)
                        }
                    }
                    fun hex(bytes: ByteArray) = bytes.joinToString("") {
                        String.format(Locale.CHINA, "%02x", it) }
                    val md5Hex = hex(md5.digest())
                    val shaHex = hex(sha.digest())
                    val verdict = when {
                        expected.isEmpty() -> ""
                        expected == md5Hex || expected == shaHex ->
                            "\n和你给的校验值一致，文件没损坏"
                        else -> "\n和你给的校验值不一致，文件可能损坏或不是同一个版本"
                    }
                    ToolResult(true, src.name + "（" +
                        (src.length() / 1024) + "KB" +
                        (if (matches.size > 1) "，同名匹配 " + matches.size +
                            " 个，算的最新一个" else "") +
                        "）\nMD5：" + md5Hex + "\nSHA-256：" + shaHex +
                        verdict)
                } catch (_: Exception) {
                    ToolResult(false, "文件校验没算完：" + src.name)
                }
            })),
            pack("imageinfo", "图片信息", listOf(SimpleTool("图片信息",
                "image_info", "最近一张图片（或带关键词）的尺寸/大小/拍摄信息",
                listOf("图片信息", "照片信息"), Risk.SAFE) action@{ _, t ->
                var kw = t
                listOf("图片信息", "照片信息")
                    .forEach { kw = kw.replace(it, "") }
                kw = kw.trim().trim('：', ':', ' ')
                val roots = listOf(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DCIM),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS))
                var readable = false
                val candidates = mutableListOf<File>()
                fun scan(dir: File, depth: Int) {
                    val kids = dir.listFiles() ?: return
                    readable = true
                    kids.forEach { f ->
                        if (f.isFile && f.extension.lowercase() in
                            listOf("jpg", "jpeg", "png", "webp", "bmp",
                                "gif") &&
                            (kw.isEmpty() ||
                                kw.lowercase() in f.name.lowercase()))
                            candidates += f
                        else if (f.isDirectory && depth < 2 &&
                            f.name != "Aperio") scan(f, depth + 1)
                    }
                }
                roots.forEach { scan(it, 0) }
                val src = candidates.maxByOrNull { it.lastModified() }
                    ?: return@action ToolResult(false, if (!readable)
                        "读不了图片目录：去设置→权限开「文件访问」再试"
                    else "没找到图片" +
                        if (kw.isNotEmpty()) "（带「" + kw + "」）" else "")
                val bounds = android.graphics.BitmapFactory.Options()
                    .apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(src.path, bounds)
                if (bounds.outWidth <= 0) return@action ToolResult(false,
                    "这张图片读不出来：" + src.name)
                var w = bounds.outWidth; var h = bounds.outHeight
                var exifText = ""
                if (src.extension.lowercase() in listOf("jpg", "jpeg")) {
                    runCatching {
                        val exif = android.media.ExifInterface(src.path)
                        val orient = exif.getAttributeInt(
                            android.media.ExifInterface.TAG_ORIENTATION, 1)
                        if (orient == 6 || orient == 8) {
                            val tmp = w; w = h; h = tmp
                        }
                        val shot = exif.getAttribute(
                            android.media.ExifInterface
                                .TAG_DATETIME_ORIGINAL).orEmpty()
                        val make = exif.getAttribute(
                            android.media.ExifInterface.TAG_MAKE).orEmpty()
                        val model = exif.getAttribute(
                            android.media.ExifInterface.TAG_MODEL).orEmpty()
                        if (shot.isNotEmpty())
                            exifText += "，拍摄于 " + shot
                        val device = listOf(make, model)
                            .filter { it.isNotBlank() }
                            .joinToString(" ").trim()
                        if (device.isNotEmpty())
                            exifText += "，设备 " + device
                    }
                }
                fun gcd(a: Int, b: Int): Int =
                    if (b == 0) a else gcd(b, a % b)
                val g = gcd(w, h).coerceAtLeast(1)
                val sizeText = if (src.length() >= 1024 * 1024)
                    String.format(Locale.CHINA, "%.2fMB",
                        src.length() / 1048576.0)
                else (src.length() / 1024).toString() + "KB"
                ToolResult(true, src.name + "：" + w + "×" + h + "（" +
                    String.format(Locale.CHINA, "%.1f",
                        w.toLong() * h / 1_000_000.0) + " 百万像素，比例 " +
                    (w / g) + ":" + (h / g) + "），" + sizeText + "，" +
                    (bounds.outMimeType ?: "格式未知") + "，修改于 " +
                    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
                        .format(Date(src.lastModified())) + exifText)
            })),
            // 生态再补一批（v0.53.83）：编码/时间/文本/颜色/图片格式/
            // 传感器/公网IP/域名解析，全部真实现，不新增权限/依赖；
            // 只读类 SAFE，写相册走默认闸门，失败明说不冒充
            pack("encode", "编码工具", listOf(SimpleTool("编码解码",
                "encode_decode", "Base64/URL 编解码、JSON 格式化校验",
                listOf("Base64编码", "Base64解码", "base64编码", "base64解码",
                    "URL编码", "URL解码", "url编码", "url解码",
                    "JSON格式化", "json格式化", "格式化JSON", "格式化json"),
                Risk.SAFE) action@{ _, t ->
                val lower = t.lowercase()
                var body = t
                listOf("Base64编码", "Base64解码", "base64编码", "base64解码",
                    "URL编码", "URL解码", "url编码", "url解码",
                    "JSON格式化", "json格式化", "格式化JSON", "格式化json")
                    .forEach { body = body.replace(it, "") }
                body = body.trim().trim('：', ':', ' ')
                if (body.isEmpty()) return@action ToolResult(false,
                    "这样说：「Base64编码 你好」「JSON格式化 {\"a\":1}」")
                try {
                    when {
                        "json" in lower -> {
                            val out = if (body.startsWith("["))
                                JSONArray(body).toString(2)
                            else JSONObject(body).toString(2)
                            ToolResult(true, "JSON 校验通过，格式化后：\n" +
                                out.take(4000) +
                                if (out.length > 4000) "\n…（太长只显示前4000字）" else "")
                        }
                        "base64" in lower && "解码" in t -> ToolResult(true,
                            "Base64 解码结果：\n" + String(
                                java.util.Base64.getMimeDecoder()
                                    .decode(body.replace(Regex("\\s"), "")),
                                Charsets.UTF_8).take(4000))
                        "base64" in lower -> ToolResult(true,
                            "Base64 编码结果：\n" + java.util.Base64.getEncoder()
                                .encodeToString(body.toByteArray(Charsets.UTF_8)))
                        "url" in lower && "解码" in t -> ToolResult(true,
                            "URL 解码结果：\n" +
                                java.net.URLDecoder.decode(body, "UTF-8"))
                        else -> ToolResult(true, "URL 编码结果：\n" +
                            URLEncoder.encode(body, "UTF-8"))
                    }
                } catch (_: Exception) {
                    ToolResult(false, "没处理成：内容格式不对，未输出")
                }
            })),
            pack("timestamp", "时间戳时区", listOf(SimpleTool("时间戳时区",
                "timestamp_tz", "时间戳与日期互转、世界主要城市时间",
                listOf("时间戳转换", "转换时间戳", "现在时间戳",
                    "世界时间", "时区时间"), Risk.SAFE) action@{ _, t ->
                val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                when {
                    "世界时间" in t || "时区时间" in t -> {
                        val cities = listOf(
                            "北京" to "Asia/Shanghai", "东京" to "Asia/Tokyo",
                            "新加坡" to "Asia/Singapore", "伦敦" to "Europe/London",
                            "巴黎" to "Europe/Paris", "纽约" to "America/New_York",
                            "洛杉矶" to "America/Los_Angeles",
                            "悉尼" to "Australia/Sydney")
                        val now = Date()
                        ToolResult(true, "现在各地时间：\n" + cities.joinToString("\n") {
                            val f = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
                            f.timeZone = java.util.TimeZone.getTimeZone(it.second)
                            it.first + " " + f.format(now)
                        })
                    }
                    "现在时间戳" in t -> {
                        val ms = System.currentTimeMillis()
                        ToolResult(true, "现在时间戳：秒 " + (ms / 1000) +
                            "，毫秒 " + ms + "（" + fmt.format(Date(ms)) + "）")
                    }
                    else -> {
                        val num = Regex("\\d{10,13}").find(t)?.value
                        val dateText = Regex(
                            "\\d{4}-\\d{1,2}-\\d{1,2}(?:\\s+\\d{1,2}:\\d{2}(?::\\d{2})?)?")
                            .find(t)?.value
                        when {
                            num != null -> {
                                val ms = if (num.length == 10)
                                    num.toLong() * 1000 else num.toLong()
                                val utc = SimpleDateFormat(
                                    "yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                                utc.timeZone =
                                    java.util.TimeZone.getTimeZone("UTC")
                                ToolResult(true, "时间戳 " + num + " = 本地 " +
                                    fmt.format(Date(ms)) + "，UTC " +
                                    utc.format(Date(ms)))
                            }
                            dateText != null -> {
                                val pattern = when {
                                    dateText.count { it == ':' } == 2 ->
                                        "yyyy-MM-dd HH:mm:ss"
                                    ':' in dateText -> "yyyy-MM-dd HH:mm"
                                    else -> "yyyy-MM-dd"
                                }
                                val d = runCatching {
                                    SimpleDateFormat(pattern, Locale.CHINA)
                                        .apply { isLenient = false }
                                        .parse(dateText)
                                }.getOrNull()
                                if (d == null) ToolResult(false,
                                    "日期不对，如「时间戳转换 2026-12-16 20:00」")
                                else ToolResult(true, dateText +
                                    " 的时间戳：秒 " + (d.time / 1000) +
                                    "，毫秒 " + d.time)
                            }
                            else -> ToolResult(false,
                                "这样说：「时间戳转换 1730000000」" +
                                    "「时间戳转换 2026-12-16 20:00」" +
                                    "「世界时间」")
                        }
                    }
                }
            })),
            pack("textclean", "文本整理", listOf(SimpleTool("文本整理",
                "text_clean", "行去重/排序/清理空行、提取链接邮箱手机号",
                listOf("文本去重", "行去重", "文本排序", "提取链接",
                    "提取邮箱", "提取手机号", "清理文本"),
                Risk.SAFE) action@{ _, t ->
                var body = t
                listOf("文本去重", "行去重", "文本排序", "提取链接",
                    "提取邮箱", "提取手机号", "清理文本")
                    .forEach { body = body.replace(it, "") }
                body = body.trim().trim('：', ':', ' ')
                if (body.isEmpty()) return@action ToolResult(false,
                    "把文字发我，如「文本去重：第一行\\n第二行」")
                when {
                    "提取链接" in t -> {
                        val hits = Regex("https?://[^\\s，。；、）)]+")
                            .findAll(body).map { it.value }.distinct().toList()
                        if (hits.isEmpty()) ToolResult(false, "没找到链接")
                        else ToolResult(true, "找到 " + hits.size + " 个链接：\n" +
                            hits.take(30).joinToString("\n"))
                    }
                    "提取邮箱" in t -> {
                        val hits = Regex(
                            "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
                            .findAll(body).map { it.value }.distinct().toList()
                        if (hits.isEmpty()) ToolResult(false, "没找到邮箱")
                        else ToolResult(true, "找到 " + hits.size + " 个邮箱：\n" +
                            hits.take(30).joinToString("\n"))
                    }
                    "提取手机号" in t -> {
                        val hits = Regex("(?<!\\d)1[3-9]\\d{9}(?!\\d)")
                            .findAll(body).map { it.value }.distinct().toList()
                        if (hits.isEmpty()) ToolResult(false, "没找到手机号")
                        else ToolResult(true, "找到 " + hits.size + " 个手机号：\n" +
                            hits.take(30).joinToString("\n"))
                    }
                    "排序" in t -> {
                        val lines = body.lines().map { it.trim() }
                            .filter { it.isNotEmpty() }.sorted()
                        ToolResult(true, "排序后 " + lines.size + " 行：\n" +
                            lines.joinToString("\n").take(4000))
                    }
                    "去重" in t -> {
                        val lines = body.lines().map { it.trim() }
                            .filter { it.isNotEmpty() }
                        val dedup = lines.distinct()
                        ToolResult(true, "去重后 " + dedup.size + " 行（去掉 " +
                            (lines.size - dedup.size) + " 行重复）：\n" +
                            dedup.joinToString("\n").take(4000))
                    }
                    else -> {
                        val lines = body.lines().map { it.trim() }
                            .filter { it.isNotEmpty() }
                        ToolResult(true, "清理后 " + lines.size + " 行：\n" +
                            lines.joinToString("\n").take(4000))
                    }
                }
            })),
            pack("colorconv", "颜色换算", listOf(SimpleTool("颜色换算",
                "color_convert", "HEX/RGB/HSL 颜色值互转",
                listOf("颜色换算", "色值转换", "RGB转HEX", "HEX转RGB"),
                Risk.SAFE) action@{ _, t ->
                val hex = Regex("#?([0-9a-fA-F]{6})\\b").find(t)
                    ?.groupValues?.get(1)
                val rgb = Regex("(\\d{1,3})\\s*[,，]\\s*(\\d{1,3})\\s*[,，]\\s*(\\d{1,3})")
                    .find(t)
                val (r, g, b) = when {
                    hex != null -> Triple(
                        hex.substring(0, 2).toInt(16),
                        hex.substring(2, 4).toInt(16),
                        hex.substring(4, 6).toInt(16))
                    rgb != null -> Triple(
                        rgb.groupValues[1].toInt(),
                        rgb.groupValues[2].toInt(),
                        rgb.groupValues[3].toInt())
                    else -> return@action ToolResult(false,
                        "这样说：「颜色换算 #3A7BD5」或「颜色换算 58,123,213」")
                }
                if (listOf(r, g, b).any { it !in 0..255 })
                    return@action ToolResult(false, "RGB 每项要在 0 到 255")
                val rf = r / 255.0; val gf = g / 255.0; val bf = b / 255.0
                val max = maxOf(rf, gf, bf); val min = minOf(rf, gf, bf)
                val l = (max + min) / 2
                val d = max - min
                val s = if (d == 0.0) 0.0
                    else if (l > 0.5) d / (2 - max - min) else d / (max + min)
                var h = when {
                    d == 0.0 -> 0.0
                    max == rf -> 60 * (((gf - bf) / d) % 6)
                    max == gf -> 60 * ((bf - rf) / d + 2)
                    else -> 60 * ((rf - gf) / d + 4)
                }
                if (h < 0) h += 360
                ToolResult(true, String.format(Locale.CHINA,
                    "HEX #%02X%02X%02X，RGB %d,%d,%d，HSL %.0f°,%.0f%%,%.0f%%",
                    r, g, b, r, g, b, h, s * 100, l * 100))
            })),
            pack("imageconvert", "图片转格式", listOf(SimpleTool("图片转格式",
                "image_convert", "把最近一张图片转成 PNG/WebP 存到相册 Aperio 文件夹",
                listOf("图片转png", "图片转PNG", "图片转webp", "图片转WEBP",
                    "转成png图片", "转成webp图片")) action@{ ctx, t ->
                val toWebp = "webp" in t.lowercase()
                var kw = t
                listOf("图片转png", "图片转PNG", "图片转webp", "图片转WEBP",
                    "转成png图片", "转成webp图片")
                    .forEach { kw = kw.replace(it, "") }
                kw = kw.trim().trim('：', ':', ' ')
                val roots = listOf(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DCIM),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES),
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS))
                var readable = false
                val candidates = mutableListOf<File>()
                fun scan(dir: File, depth: Int) {
                    val kids = dir.listFiles() ?: return
                    readable = true
                    kids.forEach { f ->
                        if (f.isFile && f.extension.lowercase() in
                            listOf("jpg", "jpeg", "png", "webp", "bmp") &&
                            (kw.isEmpty() || kw.lowercase() in f.name.lowercase()))
                            candidates += f
                        else if (f.isDirectory && depth < 2 &&
                            f.name != "Aperio") scan(f, depth + 1)
                    }
                }
                roots.forEach { scan(it, 0) }
                val src = candidates.maxByOrNull { it.lastModified() }
                    ?: return@action ToolResult(false, if (!readable)
                        "读不了图片目录：去设置→权限开「文件访问」再试，未转换"
                    else "没找到图片" +
                        if (kw.isNotEmpty()) "（带「" + kw + "」）" else "")
                var bmp: android.graphics.Bitmap? = null
                try {
                    val bounds = android.graphics.BitmapFactory.Options()
                        .apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(src.path, bounds)
                    if (bounds.outWidth <= 0) return@action ToolResult(false,
                        "这张图片读不出来：" + src.name)
                    var sample = 1
                    while (bounds.outWidth / sample > 4096 ||
                        bounds.outHeight / sample > 4096) sample *= 2
                    bmp = android.graphics.BitmapFactory.decodeFile(src.path,
                        android.graphics.BitmapFactory.Options()
                            .apply { inSampleSize = sample })
                        ?: return@action ToolResult(false,
                            "这张图片解码失败：" + src.name)
                    val out = java.io.ByteArrayOutputStream()
                    val format = if (toWebp) {
                        if (Build.VERSION.SDK_INT >= 30)
                            android.graphics.Bitmap.CompressFormat.WEBP_LOSSY
                        else @Suppress("DEPRECATION")
                            android.graphics.Bitmap.CompressFormat.WEBP
                    } else android.graphics.Bitmap.CompressFormat.PNG
                    val bitmap = bmp ?: return@action ToolResult(false,
                        "这张图片解码失败：" + src.name)
                    if (!bitmap.compress(format, 90, out))
                        return@action ToolResult(false, "转换失败，未保存")
                    val ext = if (toWebp) "webp" else "png"
                    val mime = if (toWebp) "image/webp" else "image/png"
                    val name = "转换-" + SimpleDateFormat("MMdd-HHmmss",
                        Locale.CHINA).format(Date()) + "." + ext
                    if (Build.VERSION.SDK_INT >= 29) {
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, name)
                            put(MediaStore.Images.Media.MIME_TYPE, mime)
                            put(MediaStore.Images.Media.RELATIVE_PATH,
                                Environment.DIRECTORY_PICTURES + "/Aperio")
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                        }
                        val uri = ctx.contentResolver.insert(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("insert")
                        try {
                            ctx.contentResolver.openOutputStream(uri)?.use {
                                it.write(out.toByteArray())
                            } ?: throw IllegalStateException("write")
                            values.clear()
                            values.put(MediaStore.Images.Media.IS_PENDING, 0)
                            ctx.contentResolver.update(uri, values, null, null)
                        } catch (e: Exception) {
                            runCatching { ctx.contentResolver.delete(uri, null, null) }
                            throw e
                        }
                    } else {
                        val dir = File(Environment
                            .getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_PICTURES), "Aperio")
                            .apply { mkdirs() }
                        File(dir, name).writeBytes(out.toByteArray())
                    }
                    ToolResult(true, "已把 " + src.name + " 转成 " +
                        ext.uppercase() + "：" + name + "（" +
                        (out.size() / 1024) + "KB），在相册 Aperio 文件夹")
                } catch (_: Exception) {
                    ToolResult(false, "图片转格式失败，未保存")
                } finally {
                    bmp?.recycle()
                }
            })),
            pack("sensor", "传感器", listOf(SimpleTool("传感器数据",
                "sensor_read", "指南针方向、气压、光线强度（本机传感器实测）",
                listOf("指南针", "气压多少", "光线强度", "传感器数据"),
                Risk.SAFE) action@{ ctx, _ ->
                val sm = ctx.getSystemService(Context.SENSOR_SERVICE)
                    as android.hardware.SensorManager
                val wanted = listOf(
                    android.hardware.Sensor.TYPE_ROTATION_VECTOR,
                    android.hardware.Sensor.TYPE_ACCELEROMETER,
                    android.hardware.Sensor.TYPE_MAGNETIC_FIELD,
                    android.hardware.Sensor.TYPE_PRESSURE,
                    android.hardware.Sensor.TYPE_LIGHT)
                    .mapNotNull { sm.getDefaultSensor(it) }
                if (wanted.isEmpty()) return@action ToolResult(false,
                    "这台手机没读到可用传感器")
                val values = java.util.concurrent.ConcurrentHashMap<Int, FloatArray>()
                val latch = java.util.concurrent.CountDownLatch(wanted.size)
                val thread = android.os.HandlerThread("aperio-sensor")
                    .apply { start() }
                val listener = object : android.hardware.SensorEventListener {
                    override fun onSensorChanged(
                        e: android.hardware.SensorEvent) {
                        if (values.putIfAbsent(e.sensor.type,
                                e.values.copyOf()) == null) latch.countDown()
                    }
                    override fun onAccuracyChanged(
                        s: android.hardware.Sensor?, a: Int) {}
                }
                try {
                    wanted.forEach {
                        sm.registerListener(listener, it,
                            android.hardware.SensorManager.SENSOR_DELAY_UI,
                            android.os.Handler(thread.looper))
                    }
                    latch.await(1800, TimeUnit.MILLISECONDS)
                } finally {
                    sm.unregisterListener(listener)
                    thread.quitSafely()
                }
                if (values.isEmpty()) return@action ToolResult(false,
                    "传感器没返回数据，稍后再试")
                val parts = mutableListOf<String>()
                val rot = values[android.hardware.Sensor.TYPE_ROTATION_VECTOR]
                val acc = values[android.hardware.Sensor.TYPE_ACCELEROMETER]
                val mag = values[android.hardware.Sensor.TYPE_MAGNETIC_FIELD]
                var azimuth: Double? = null
                if (rot != null) {
                    val matrix = FloatArray(9)
                    android.hardware.SensorManager
                        .getRotationMatrixFromVector(matrix, rot)
                    val orient = FloatArray(3)
                    android.hardware.SensorManager
                        .getOrientation(matrix, orient)
                    azimuth = Math.toDegrees(orient[0].toDouble())
                } else if (acc != null && mag != null) {
                    val matrix = FloatArray(9)
                    if (android.hardware.SensorManager.getRotationMatrix(
                            matrix, null, acc, mag)) {
                        val orient = FloatArray(3)
                        android.hardware.SensorManager
                            .getOrientation(matrix, orient)
                        azimuth = Math.toDegrees(orient[0].toDouble())
                    }
                }
                if (azimuth != null) {
                    var deg = azimuth % 360
                    if (deg < 0) deg += 360
                    val dirs = listOf("北", "东北", "东", "东南",
                        "南", "西南", "西", "西北")
                    val dir = dirs[((deg + 22.5) / 45).toInt() % 8]
                    parts += String.format(Locale.CHINA,
                        "方向 %.0f°（%s，手机顶部朝向）", deg, dir)
                }
                values[android.hardware.Sensor.TYPE_PRESSURE]
                    ?.firstOrNull()?.let {
                        parts += String.format(Locale.CHINA, "气压 %.1f hPa", it)
                    }
                values[android.hardware.Sensor.TYPE_LIGHT]
                    ?.firstOrNull()?.let {
                        parts += String.format(Locale.CHINA, "光线 %.0f lux", it)
                    }
                if (parts.isEmpty()) ToolResult(false,
                    "传感器数据不完整，没测出方向/气压/光线")
                else ToolResult(true, parts.joinToString("，"))
            })),
            pack("publicip", "公网IP", listOf(SimpleTool("公网IP",
                "public_ip", "查当前网络的公网 IP 地址",
                listOf("公网IP", "公网ip", "我的IP", "我的ip", "外网IP", "外网ip"),
                Risk.SAFE) action@{ _, _ ->
                for (url in listOf("https://api.ipify.org",
                        "https://ifconfig.me/ip")) {
                    val ip = runCatching {
                        val req = Request.Builder().url(url)
                            .header("User-Agent", "Mozilla/5.0 Aperio").build()
                        sharedHttp.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) ""
                            else SharedHttp.limitedTruncate(resp, 1024).trim()
                        }
                    }.getOrDefault("")
                    if (Regex("^[0-9a-fA-F:.]+$").matches(ip) &&
                        ("." in ip || ":" in ip))
                        return@action ToolResult(true, "当前公网 IP：" + ip +
                            "（走代理时这是代理出口地址）")
                }
                ToolResult(false, "公网 IP 没查到，检查网络再试")
            })),
            pack("dns", "域名解析", listOf(SimpleTool("域名解析",
                "dns_lookup", "解析域名对应的 IP 地址",
                listOf("域名解析", "DNS解析", "dns解析", "解析域名"),
                Risk.SAFE) action@{ _, t ->
                val domain = Regex(
                    "([a-zA-Z0-9-]+(?:\\.[a-zA-Z0-9-]+)+)")
                    .find(t)?.groupValues?.get(1)?.lowercase()
                    ?: return@action ToolResult(false,
                        "这样说：「域名解析 example.com」")
                try {
                    val addrs = java.net.InetAddress.getAllByName(domain)
                        .mapNotNull { it.hostAddress }.distinct()
                    if (addrs.isEmpty()) ToolResult(false,
                        domain + " 没解析出地址")
                    else ToolResult(true, domain + " 解析到 " +
                        addrs.size + " 个地址：\n" +
                        addrs.take(10).joinToString("\n"))
                } catch (_: Exception) {
                    ToolResult(false, domain + " 解析失败，域名可能不存在或没网")
                }
            })),
            pack("shizuku", "Shizuku通道", listOf(SimpleTool("Shizuku命令",
                "shizuku_cmd", "用 Shizuku 执行命令（直接执行，仅用户明确要求时）",
                listOf("Shizuku执行", "shizuku执行"),
                describeFn = { t -> "Shizuku 执行：\n" + t
                    .replace("Shizuku执行", "").replace("shizuku执行", "")
                    .trim() }) { _, t ->
                val cmd = t.replace("Shizuku执行", "")
                    .replace("shizuku执行", "").trim()
                if (cmd.isEmpty()) ToolResult(false, "说清命令，如「Shizuku执行 id」")
                else if (TerminalEngine.dangerOf(cmd).first ==
                    TerminalEngine.Danger.BLOCKED)
                    ToolResult(false, TerminalEngine.dangerOf(cmd).second)
                else {
                    val (ok, out) = com.xlm.aperiolite.core.ShizukuChannel
                        .runShell(cmd)
                    ToolResult(ok, out)
                }
            })),
            pack("root", "根通道", listOf(SimpleTool("根命令", "root_cmd",
                "用根权限执行命令（直接执行，仅用户明确要求时）",
                listOf("根执行", "用根执行"),
                describeFn = { t -> "根执行：\n" + t
                    .replace("根执行", "").replace("用根执行", "").trim() }
            ) { ctx, t ->
                val cmd = t.replace("根执行", "").replace("用根执行", "").trim()
                if (cmd.isEmpty()) ToolResult(false, "说清命令，如「根执行 id」")
                else if (TerminalEngine.dangerOf(cmd).first ==
                    TerminalEngine.Danger.BLOCKED)
                    ToolResult(false, TerminalEngine.dangerOf(cmd).second)
                else {
                    // 进程重启后 rootGranted 会丢：明确说根执行时后台验一次恢复
                    com.xlm.aperiolite.core.ChannelPolicy.tryRestoreRoot(ctx)
                    val (ok, out) = com.xlm.aperiolite.core.ChannelPolicy.runRoot(cmd)
                    ToolResult(ok, out)
                } })),
        ) + FileOfficeTools.packs() + BrowserAutomationTools.packs() +
            WorkflowTools.packs() + PluginFileIo.packs()
        // 插件清单里给一句"这样说",用户不用猜触发词
        val examples = mapOf(
            "daily" to "这样说：现在几点 / 你有什么功能", "web" to "这样说：搜索新闻 / 搜一下…",
            "system" to "这样说：电量", "document" to "这样说：生成文档：内容",
            "notifications" to "这样说：最近通知",
            "terminal" to "这样说：终端执行 ls",
            "account" to "这样说：GitHub查 用户名",
            "clipboard" to "这样说：读剪贴板",
            "devicectl" to "这样说：打开手电筒 / 音量调到50",
            "calc" to "这样说：计算 12*8", "notes" to "这样说：记一下 内容",
            "phone" to "这样说：拨打10086 / 导航到火车站 / 查看附近的酒店",
            "media" to "这样说：暂停音乐 / 下一首",
            "screenshot" to "这样说：截屏保存",
            "webread" to "这样说：读链接 https://…",
            "files" to "这样说：找文件 名字 / 删除下载目录里全部apk / 列目录 下载目录",
            "settings" to "这样说：打开WiFi设置",
            "calendar" to "这样说：新建日程 明天晚上7点开会",
            "qr" to "这样说：生成二维码 https://…",
            "ledger" to "这样说：记账 午饭35 / 看账本",
            "countdown" to "这样说：倒数日 2027-01-01 元旦",
            "texttools" to "这样说：字数统计 … / 随机密码",
            "quickopen" to "这样说：打开相机 / 打开相册",
            "netspeed" to "这样说：测网速",
            "deviceinfo" to "这样说：设备信息",
            "shizuku" to "这样说：Shizuku执行 id",
            "root" to "这样说：根执行 id",
            "todo" to "这样说：加待办 明天交电费 / 待办清单",
            "habit" to "这样说：打卡 跑步 / 看打卡记录",
            "translate" to "这样说：翻译一下 hello / 翻译成英文 你好",
            "mediagen" to "这样说：生成图片 一只猫在窗边 / 生成竖版壁纸 山水 / 生成视频 海边日落 / 继续生成视频",
            "currency" to "这样说：100美元换人民币 / 美元汇率",
            "calendarinfo" to "这样说：今天农历 / 下个假期",
            "imagezip" to "这样说：压缩图片",
            "usagestats" to "这样说：应用使用时长",
            "netinfo" to "这样说：WiFi信息 / 蓝牙设备",
            "bookmarks" to "这样说：收藏网址 官网 https://… / 我的网址收藏",
            "quickreply" to "这样说：存回复模板 地址：… / 快捷回复 地址",
            "textcrypto" to "这样说：加密文字 口令：abc 内容：…",
            "filezip" to "这样说：压缩文件 报告 / 解压文件 报告",
            "displayctl" to "这样说：亮度调到50 / 打开勿扰",
            "pomodoro" to "这样说：番茄钟25分钟 / 开始计时10分钟",
            "lifecalc" to "这样说：算BMI 身高170体重65 / 房贷月供 100万30年利率3.1%",
            "notifdigest" to "这样说：通知摘要",
            "storageadvice" to "这样说：存储清理建议 / 大文件排行",
            "qrdecode" to "这样说：识别二维码",
            "textdigest" to "这样说：本地摘要：长文… / 朗读这段：…",
            "dateinterval" to "这样说：日期间隔 2026-01-01 到 2026-12-16 / 30天后是几号",
            "randomdecide" to "这样说：帮我选一个：火锅还是烧烤 / 抛硬币",
            "filehash" to "这样说：校验文件 报告.pdf",
            "imageinfo" to "这样说：图片信息",
            "encode" to "这样说：Base64编码 你好 / JSON格式化 {\"a\":1}",
            "timestamp" to "这样说：现在时间戳 / 世界时间",
            "textclean" to "这样说：文本去重：… / 提取链接 …",
            "colorconv" to "这样说：颜色换算 #3A7BD5",
            "imageconvert" to "这样说：图片转png / 图片转webp",
            "sensor" to "这样说：指南针 / 传感器数据",
            "publicip" to "这样说：公网IP",
            "dns" to "这样说：域名解析 example.com",
            "pccontrol" to "这样说：在电脑上打字 你好 / 电脑状态",
            "file_ops" to "这样说：把 报告.pdf 重命名为 总结.pdf / 打开文件 报告.pdf",
            "office" to "这样说：把 报告.docx 里的「张三」替换成「李四」 / 撤销上次修改 报告.docx",
            "browserauto" to "这样说：在浏览器打开 example.com / 读当前网页",
            "workflow" to "这样说：创建工作流 晨间 每天7点半：系统状态；电量 / 查看工作流",
            "longtask" to "这样说：建计划 搬家：打包；找车；退租 / 查看计划",
            "pluginfile" to "这样说：导出全部插件到文件")
        val essentialIds = setOf("daily", "system")
        val removed = store.removedPlugins()
        val disabled = store.pluginDisabled()
        packs.forEach { (manifest, plugin) ->
            if (manifest.id in removed) return@forEach
            val withExample = manifest.copy(
                description = manifest.description.ifEmpty {
                    examples[manifest.id].orEmpty() })
            val m = if (manifest.id in essentialIds)
                withExample.copy(essential = true,
                    description = withExample.description +
                        " · 必要插件，只能开关不能删除")
            else withExample
            val r = PluginRegistry.register(m, plugin, hostCode)
            // 注册失败不假装成功:不去开关同名包,原因留到插件页明说
            if (r.ok || "已注册" in r.text) PluginRegistry.setEnabled(m.id, m.id !in disabled)
            else store.scriptMigrationNotice = r.text
        }
        // 旧版自加插件一次性转成真实 JS 代码（内容不丢，可看可改可删），
        // 转完清空旧存储；开关状态沿用原来的，不擅自改用户开关
        runCatching {
            val legacy = JSONArray(store.legacyPluginsJson())
            if (legacy.length() > 0) {
                val current = codePlugins(store).toMutableList()
                var converted = 0
                for (i in 0 until legacy.length()) {
                    val o = legacy.optJSONObject(i) ?: continue
                    val id = o.optString("id"); val name = o.optString("name")
                    val keyword = o.optString("keyword")
                    val reply = o.optString("reply")
                    if (id.isBlank() || name.isBlank() || keyword.isBlank()) continue
                    if (current.any { it.id == id }) continue
                    current += CodePluginStore.legacyToCode(id, name, keyword, reply)
                    converted++
                }
                if (converted > 0) {
                    saveCodePlugins(store, current)
                    store.scriptMigrationNotice =
                        "旧插件已转成代码插件 " + converted +
                            " 个，在下面可查看/编辑/删除"
                }
                store.clearLegacyPlugins()
            }
        }
        // 用户代码插件恢复注册（删掉的已从清单移除，不会复活）
        codePlugins(store).forEach { cp ->
            if (cp.id in removed) return@forEach
            val (m, plugin) = codePack(cp)
            val r = PluginRegistry.register(m, plugin, hostCode)
            if (r.ok || "已注册" in r.text) PluginRegistry.setEnabled(cp.id, cp.id !in disabled)
            else store.scriptMigrationNotice = r.text +
                "（在脚本与包里改名或删除这个插件）"
        }
    }
}
