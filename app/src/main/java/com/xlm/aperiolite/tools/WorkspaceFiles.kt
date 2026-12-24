package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import com.xlm.aperiolite.core.AtomicFileStore
import java.io.File

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexWorkspaceFiles1 by lazy { Regex("第\\s*(\\d+)\\s*[-~到]\\s*(\\d+)\\s*行") }
private val cachedRegexWorkspaceFiles2 by lazy { Regex("lines?\\s*(\\d+)\\s*[-~]\\s*(\\d+)",
                RegexOption.IGNORE_CASE) }
private val cachedRegexWorkspaceFiles3 by lazy { Regex("第\\s*(\\d+)\\s*行起") }

/**
 * 工作区（绑定目录）文件工具纯逻辑：文件树列举、按行读片段、
 * 目录内搜索、精确替换改文件。借鉴主流编码代理的做法：
 * 只在绑定目录内活动（canonical 校验防 ../ 逃逸）、读带行号
 * 分段不整文件塞上下文、改文件用「原文必须恰好出现一次」的
 * 精确替换（对不上/多处命中直接失败明说，不猜）、密钥类
 * 文件不读不改。审阅/撤销由上层快照（ChangeReview）兜底。
 * 只依赖 java.io.File，单测用临时目录直跑。
 */
object WorkspaceFiles {

    data class WsResult(val ok: Boolean, val text: String)

    private val SKIP_DIRS = setOf(
        ".git", "node_modules", "build", ".gradle", ".idea",
        "__pycache__", ".next", "dist", "target")

    /** 密钥类文件：不读不改不搜，防把凭据喂给模型/写坏。 */
    fun isSecretFile(name: String): Boolean {
        val n = name.lowercase()
        return n == ".env" || n.startsWith(".env.") ||
            n == ".envrc" || n.endsWith(".pem") ||
            n.endsWith(".key") || n.endsWith(".p12") ||
            n.endsWith(".pfx") || n.endsWith(".keystore") ||
            n.endsWith(".jks") || n.startsWith("id_rsa") ||
            n.startsWith("id_ed25519") || n.startsWith("id_ecdsa") ||
            n.startsWith("id_dsa") || n == "credentials" ||
            n.startsWith("credentials.") || n == ".netrc" ||
            "secret" in n || "token" in n && n.endsWith(".json") ||
            n == "config" && ".ssh" in name.lowercase()
    }

    /**
     * 把相对路径解析进工作区：绝对路径只认已在区内的，
     * ../ 逃逸、符号链接跳出都拒绝。rel 空 = 工作区根。
     */
    fun resolveIn(root: File, rel: String): File? {
        val rootCanon = runCatching { root.canonicalFile }
            .getOrNull() ?: return null
        if (!rootCanon.isDirectory) return null
        val clean = rel.trim().trim('「', '」', '"', '\'', '<', '>')
            .replace('\\', '/')
        val f = when {
            clean.isEmpty() || clean == "." -> rootCanon
            clean.startsWith("/") -> File(clean)
            else -> File(rootCanon, clean)
        }
        val canon = runCatching { f.canonicalFile }.getOrNull()
            ?: return null
        if (canon.path != rootCanon.path &&
            !canon.path.startsWith(rootCanon.path + "/")) return null
        return canon
    }

    private fun relOf(root: File, f: File): String {
        val r = runCatching { root.canonicalFile }.getOrNull()
            ?: return f.name
        return if (f.path == r.path) "."
        else f.path.removePrefix(r.path + "/")
    }

    private fun fmtSize(bytes: Long): String = when {
        bytes < 1024L -> bytes.toString() + "B"
        bytes < 1024L * 1024 -> (bytes / 1024).toString() + "KB"
        else -> String.format(java.util.Locale.US, "%.1fMB",
            bytes / 1048576.0)
    }

    /** 文件树：深度/条数封顶，跳过构建与版本库目录并报数。 */
    fun tree(root: File, subRel: String = "",
             maxDepth: Int = 4, maxItems: Int = 300): WsResult {
        val start = resolveIn(root, subRel)
            ?: return WsResult(false,
                "路径不在工作区内，未列举：" + subRel)
        if (!start.exists()) return WsResult(false,
            "工作区里没有这个路径：" + subRel)
        if (start.isFile) return WsResult(true,
            relOf(root, start) + "（" + fmtSize(start.length()) +
                "，是文件不是目录）")
        val lines = mutableListOf<String>()
        var count = 0
        var skippedDirs = 0
        var truncated = false
        fun walk(dir: File, depth: Int) {
            if (truncated) return
            val kids = dir.listFiles()?.sortedWith(
                compareByDescending<File> { it.isDirectory }
                    .thenBy { it.name.lowercase() }) ?: return
            for (k in kids) {
                if (count >= maxItems) { truncated = true; return }
                // 符号链接跳出工作区：不列不跟（2026-12-17 审计）
                val rootPath = runCatching { root.canonicalFile.path }
                    .getOrNull()
                val kPath = runCatching { k.canonicalFile.path }
                    .getOrNull()
                if (rootPath == null || kPath == null ||
                    (kPath != rootPath &&
                        !kPath.startsWith(rootPath + "/"))) {
                    lines += "  ".repeat(depth) + k.name +
                        "（链接指向工作区外，不列）"
                    count++; continue
                }
                if (k.isDirectory && k.name in SKIP_DIRS) {
                    skippedDirs++; continue
                }
                count++
                val indent = "  ".repeat(depth)
                if (k.isDirectory) {
                    lines += indent + "📁 " + k.name + "/"
                    if (depth < maxDepth) walk(k, depth + 1)
                    else if ((k.listFiles()?.size ?: 0) > 0)
                        lines += indent + "  …（更深没展开，" +
                            "说「工作区文件 " + relOf(root, k) +
                            "」看里面）"
                } else {
                    lines += indent + k.name + "（" +
                        fmtSize(k.length()) + "）" +
                        if (isSecretFile(k.name)) "（密钥类，不读）"
                        else ""
                }
            }
        }
        walk(start, 0)
        val head = "工作区 " + root.path +
            (if (subRel.isNotBlank()) " / " + relOf(root, start)
             else "") + "，共列 " + count + " 项"
        val tail = buildString {
            if (truncated) append("\n…只列前 ").append(maxItems)
                .append(" 项，说子目录路径缩小范围")
            if (skippedDirs > 0) append("\n（跳过 ").append(skippedDirs)
                .append(" 个构建/版本库目录）")
        }
        return WsResult(true, head + "\n" +
            (if (lines.isEmpty()) "（空目录）"
             else lines.joinToString("\n")) + tail)
    }

    /**
     * 按行读片段：带行号，startLine 从 1 起，最多 maxLines 行。
     * 二进制/密钥/超大文件明说不读；总行数一并报，模型知道
     * 还剩多少、下一段从哪读。
     */
    fun readSlice(root: File, rel: String, startLine: Int = 1,
                  maxLines: Int = 200): WsResult {
        val f = resolveIn(root, rel)
            ?: return WsResult(false, "路径不在工作区内，未读：" + rel)
        if (!f.isFile) return WsResult(false,
            "工作区里没有这个文件：" + rel)
        if (isSecretFile(f.name)) return WsResult(false,
            "「" + f.name + "」是密钥类文件，不读不外发")
        if (f.length() > 2L * 1024 * 1024) return WsResult(false,
            relOf(root, f) + " 有 " + fmtSize(f.length()) +
                "，太大不整读；先用「工作区搜索 关键词」定位")
        val from = startLine.coerceAtLeast(1)
        val limit = maxLines.coerceIn(1, 500)
        val picked = mutableListOf<String>()
        var total = 0
        var binary = false
        try {
            f.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    total++
                    if (total <= 5 && '\u0000' in line) {
                        binary = true; break
                    }
                    if (total in from until from + limit)
                        picked += total.toString().padStart(5) +
                            "│" + line.take(400)
                    if (total > 200_000) break
                }
            }
        } catch (e: Exception) {
            return WsResult(false, "读不了 " + relOf(root, f) +
                "：" + (e.message ?: "读取出错"))
        }
        if (binary) return WsResult(false,
            relOf(root, f) + " 不是文本文件，读不了内容（" +
                fmtSize(f.length()) + "）")
        if (from > total && total > 0) return WsResult(false,
            relOf(root, f) + " 共 " + total + " 行，没有第 " +
                from + " 行")
        val end = minOf(total, from + picked.size - 1)
        val more = if (end < total)
            "\n…后面还有 " + (total - end) + " 行，说「工作区读 " +
                relOf(root, f) + " 第" + (end + 1) + "-" +
                minOf(total, end + limit) + "行」接着读" else ""
        return WsResult(true, relOf(root, f) + "（共 " + total +
            " 行，显示 " + from + "-" + end + "）：\n" +
            picked.joinToString("\n") + more)
    }

    /** 目录内文本搜索：文件数/单文件大小/命中数都封顶。 */
    fun search(root: File, keyword: String,
               maxFiles: Int = 500, maxHits: Int = 80): WsResult {
        val kw = keyword.trim()
        if (kw.isEmpty()) return WsResult(false, "还差要搜什么，告诉我搜什么就行")
        val start = resolveIn(root, "")
            ?: return WsResult(false, "工作区目录不存在")
        val hits = mutableListOf<String>()
        var scanned = 0
        var truncated = false
        start.walkTopDown()
            .onEnter { d ->
                d.name !in SKIP_DIRS &&
                    resolveIn(root, relOf(root, d)) != null
            }
            .forEach { f ->
                if (hits.size >= maxHits) { truncated = true; return@forEach }
                if (!f.isFile || isSecretFile(f.name)) return@forEach
                // 符号链接文件跳出工作区不搜（2026-12-17 审计）
                if (resolveIn(root, relOf(root, f)) == null)
                    return@forEach
                if (f.length() > 512L * 1024) return@forEach
                if (scanned >= maxFiles) { truncated = true; return@forEach }
                scanned++
                runCatching {
                    f.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEachIndexed { i, line ->
                            if (hits.size < maxHits && kw in line &&
                                '\u0000' !in line)
                                hits += relOf(root, f) + ":" +
                                    (i + 1) + " " +
                                    line.trim().take(160)
                        }
                    }
                }.onFailure { AppLog.swallowed("WorkspaceFiles", it) }
            }
        return if (hits.isEmpty()) WsResult(true,
            "工作区里搜了 " + scanned + " 个文本文件，没找到「" +
                kw + "」" + if (truncated) "（文件太多没搜完）" else "")
        else WsResult(true, "「" + kw + "」命中 " + hits.size +
            " 处（搜了 " + scanned + " 个文件）：\n" +
            hits.joinToString("\n") +
            if (truncated) "\n…命中太多，只列前 " + maxHits + " 处"
            else "")
    }

    /** 行级变化摘要（新增/删除行数+前几处），审阅用。 */
    fun diffLines(oldText: String, newText: String): String {
        if (oldText == newText) return "内容没变化"
        val oldCounts = oldText.lines().groupingBy { it }
            .eachCount().toMutableMap()
        val added = mutableListOf<String>()
        newText.lines().forEach { l ->
            val c = oldCounts[l] ?: 0
            if (c > 0) oldCounts[l] = c - 1 else added += l
        }
        val removed = mutableListOf<String>()
        oldCounts.forEach { (l, c) -> repeat(c) { removed += l } }
        return buildString {
            append("新增 ").append(added.size).append(" 行，删除 ")
                .append(removed.size).append(" 行")
            added.take(8).forEach {
                append("\n+ ").append(it.take(160)) }
            removed.take(8).forEach {
                append("\n- ").append(it.take(160)) }
            if (added.size > 8 || removed.size > 8)
                append("\n…（变化较多，只列前几处）")
        }
    }

    /**
     * 精确替换改文件：原文必须恰好出现一次才改；
     * 0 次（对不上）/多次（不确定改哪处）都失败明说、文件不动。
     * 原子写（临时文件+改名）+回读核对，半截不落盘。
     */
    fun editExact(root: File, rel: String, oldText: String,
                  newText: String): WsResult {
        val f = resolveIn(root, rel)
            ?: return WsResult(false, "路径不在工作区内，未改：" + rel)
        if (!f.isFile) return WsResult(false,
            "工作区里没有这个文件，未改：" + rel)
        if (isSecretFile(f.name)) return WsResult(false,
            "「" + f.name + "」是密钥类文件，不改")
        if (oldText.isEmpty()) return WsResult(false,
            "没给要替换的原文，未改")
        if (oldText == newText) return WsResult(false,
            "新旧内容一样，未改")
        if (f.length() > 1024L * 1024) return WsResult(false,
            relOf(root, f) + " 超过 1MB，不做精确替换，未改")
        val original = runCatching { f.readText(Charsets.UTF_8) }
            .getOrNull() ?: return WsResult(false,
            "读不了 " + relOf(root, f) + "，未改")
        if ('\u0000' in original) return WsResult(false,
            relOf(root, f) + " 不是文本文件，未改")
        var count = 0
        var idx = original.indexOf(oldText)
        while (idx >= 0) {
            count++
            idx = original.indexOf(oldText, idx + oldText.length)
        }
        if (count == 0) return WsResult(false,
            "原文在 " + relOf(root, f) +
                " 里找不到（可能已被改过），未改。" +
                "先「工作区读 " + relOf(root, f) + "」看现状再改")
        if (count > 1) return WsResult(false,
            "原文在 " + relOf(root, f) + " 里出现 " + count +
                " 处，不确定改哪处，未改。把原文带上更多上下文再试")
        val updated = original.replace(oldText, newText)
        return try {
            // 隐藏临时文件原子移动顶替，再回读核对（实现见
            // AtomicFileStore；异常抛回这里保留原话术）。
            // 失败保留旧文件原样，不再退回直写截断原文
            val written = AtomicFileStore.writeText(f, updated,
                AtomicFileStore.Options(
                    hiddenTmp = true, rethrow = true))
            if (!written) return WsResult(false,
                "改文件失败，未确认：" + relOf(root, f) +
                    "（旧内容原样保留）")
            val back = f.readText(Charsets.UTF_8)
            if (back == updated) WsResult(true,
                "已改 " + relOf(root, f) + "：\n" +
                    diffLines(original, updated))
            else WsResult(false, "写完回读对不上，不能确认改成功：" +
                relOf(root, f))
        } catch (e: Exception) {
            WsResult(false, "改文件失败，未确认：" +
                (e.message ?: "写入出错"))
        }
    }

    /* ---------- 指令解析（纯逻辑，单测覆盖） ---------- */

    data class ReadArgs(val path: String, val startLine: Int,
                        val maxLines: Int)

    /** 「工作区读 src/Main.kt 第10-40行」/「工作区文件 src」 */
    fun parseReadArgs(text: String): ReadArgs {
        var s = text.trim()
        for (p in listOf("请帮我", "帮我", "工作区读", "工作区文件",
            "工作区列", "读工作区", "看工作区"))
            s = s.removePrefix(p).trim()
        var start = 1
        var limit = 200
        val range = cachedRegexWorkspaceFiles1
            .find(s) ?: cachedRegexWorkspaceFiles2.find(s)
        if (range != null) {
            start = range.groupValues[1].toIntOrNull() ?: 1
            val end = range.groupValues[2].toIntOrNull() ?: start
            limit = (end - start + 1).coerceIn(1, 500)
            s = s.removeRange(range.range).trim()
        } else {
            cachedRegexWorkspaceFiles3.find(s)?.let { m ->
                start = m.groupValues[1].toIntOrNull() ?: 1
                s = s.removeRange(m.range).trim()
            }
        }
        val path = s.trim().trim('「', '」', '"', '\'')
            .substringBefore(' ').substringBefore('，')
            .trim()
        return ReadArgs(path, start, limit)
    }

    data class EditArgs(val path: String, val oldText: String,
                        val newText: String)

    /**
     * 改文件指令格式（模型/用户都照这个给）：
     * 工作区改文件 路径
     * <<<<<<<
     * 原文（须恰好出现一次）
     * =======
     * 新文
     * >>>>>>>
     * 也认「---改成---」分隔的简写。解析不了返回 null 明说格式。
     */
    fun parseEditArgs(text: String): EditArgs? {
        val s = text.trim()
        val head = s.lineSequence().firstOrNull()?.trim().orEmpty()
        val path = head.removePrefix("请帮我").removePrefix("帮我")
            .trim().removePrefix("工作区改文件")
            .removePrefix("工作区编辑").trim()
            .trim('「', '」', '"', '\'')
            .substringBefore(' ').trim()
        if (path.isEmpty()) return null
        val body = s.substringAfter('\n', "")
        val oldMark = body.indexOf("<<<<<<<")
        val midMark = body.indexOf("=======")
        val newMark = body.indexOf(">>>>>>>")
        if (oldMark >= 0 && midMark > oldMark && newMark > midMark) {
            val old = body.substring(
                body.indexOf('\n', oldMark).let {
                    if (it < 0) oldMark + 7 else it + 1 }, midMark)
                .removeSuffix("\n")
            val new = body.substring(
                body.indexOf('\n', midMark).let {
                    if (it < 0) midMark + 7 else it + 1 }, newMark)
                .removeSuffix("\n")
            if (old.isEmpty()) return null
            return EditArgs(path, old, new)
        }
        val sep = body.indexOf("---改成---")
        if (sep > 0) {
            val old = body.substring(0, sep).trim('\n')
            val new = body.substring(sep + 7).trim('\n')
            if (old.isEmpty()) return null
            return EditArgs(path, old, new)
        }
        return null
    }
}
