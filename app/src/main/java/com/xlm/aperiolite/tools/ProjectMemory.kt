package com.xlm.aperiolite.tools

import com.xlm.aperiolite.data.LogRedact
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexProjectMemory1 by lazy { Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?" +
            "-----END [A-Z ]*PRIVATE KEY-----") }
private val cachedRegexProjectMemory2 by lazy { Regex("\\bAKIA[A-Z0-9]{16}\\b") }
private val cachedRegexProjectMemory3 by lazy { Regex("\\bxox[baprs]-[A-Za-z0-9-]{10,}") }
private val cachedRegexProjectMemory4 by lazy { Regex("\\bglpat-[A-Za-z0-9_-]{10,}") }
private val cachedRegexProjectMemory5 by lazy { Regex("\\bhf_[A-Za-z0-9]{20,}") }
private val cachedRegexProjectMemory6 by lazy { Regex("\\bnpm_[A-Za-z0-9]{20,}") }
private val cachedRegexProjectMemory7 by lazy { Regex("(?i)([a-z][a-z0-9+.-]*://[^\\s/:@]+:)[^\\s/@]+(@)") }
private val cachedRegexProjectMemory8 by lazy { Regex("\\b\\d{17}[\\dXx]\\b") }

/**
 * 项目记忆写回（借鉴编码代理的项目 MEMORY.md 设计，只借
 * 设计不抄代码）：绑定工作区根目录的 MEMORY.md 是项目长期
 * 记忆，工具只能往后追加带日期的一条，不改不删已有内容；
 * 每轮注入时与 AGENTS.md 同样截断 3000 字——区别是
 * AGENTS.md 带开头、MEMORY.md 带结尾（最新追加在最后，
 * 带开头会让新记忆永远进不了上下文）。
 *
 * 敏感串过滤：追加前先过 LogRedact（密钥/令牌/配对码等
 * 形状）再过本文件补充规则（私钥块、云厂商密钥前缀、
 * 带密码的网址、身份证号形状），命中的换成 [已隐藏] 并
 * 在回执里报过滤了几处；整条只剩隐藏标记就拒绝写入。
 * 项目记忆会进模型上下文、可能随工作区被分享，密钥不许
 * 落进去。
 */
object ProjectMemory {
    const val FILE_NAME = "MEMORY.md"
    /** 与 AGENTS.md 注入相同的截断上限（字）。 */
    const val INJECT_LIMIT = 3000
    /** 单条追加上限：超了明说拆开记，不静默截断。 */
    const val MAX_ENTRY_CHARS = 2000
    // 注入时最多回读的尾部字节（3000 个中文约 9KB，留足余量）
    private const val TAIL_BYTES = 64 * 1024

    private val extraRules: List<Regex> = listOf(
        // 私钥块整段
        cachedRegexProjectMemory1,
        cachedRegexProjectMemory2,
        cachedRegexProjectMemory3,
        cachedRegexProjectMemory4,
        cachedRegexProjectMemory5,
        cachedRegexProjectMemory6,
        // 带密码的网址 scheme://user:pass@host
        cachedRegexProjectMemory7,
        // 身份证号形状（18 位，末位可 X）
        cachedRegexProjectMemory8
    )

    data class Sanitized(val text: String, val filtered: Int)

    /** 敏感串过滤：返回过滤后文本和命中处数。 */
    fun sanitize(raw: String): Sanitized {
        var out = raw
        var count = 0
        for (rule in extraRules) {
            val hits = rule.findAll(out).count()
            if (hits > 0) {
                count += hits
                out = if (rule.pattern.contains("://"))
                    rule.replace(out, "$1[已隐藏]$2")
                else rule.replace(out, "[已隐藏]")
            }
        }
        val redacted = LogRedact.redact(out)
        if (redacted != out) {
            // LogRedact 不报处数：按新增的 [已隐藏] 个数估
            val added = redacted.split("[已隐藏]").size -
                out.split("[已隐藏]").size
            count += added.coerceAtLeast(1)
            out = redacted
        }
        return Sanitized(out.trim(), count)
    }

    data class AppendResult(
        val ok: Boolean, val text: String,
        val filtered: Int = 0, val duplicate: Boolean = false
    )

    /**
     * 往绑定工作区 MEMORY.md 追加一条。root 必须是已绑定
     * 目录（调用方负责绑定校验）；这里再用 WorkspaceFiles
     * 的 canonical 校验确认 MEMORY.md 没被符号链接带出区外。
     */
    fun append(root: File, rawEntry: String,
               now: Date = Date()): AppendResult {
        val entryRaw = rawEntry.trim()
        if (entryRaw.isEmpty())
            return AppendResult(false, "还差要记什么，告诉我记什么就行，未写入")
        if (entryRaw.length > MAX_ENTRY_CHARS)
            return AppendResult(false,
                "这一条共 " + entryRaw.length + " 字，超过单条上限 " +
                    MAX_ENTRY_CHARS + " 字，未写入；拆成几条再记")
        val clean = sanitize(entryRaw)
        val entry = clean.text
        if (entry.isBlank() ||
            entry.replace("[已隐藏]", "").isBlank()) {
            return AppendResult(false,
                "这一条过滤掉敏感内容后没剩下可记的，未写入" +
                    "（密钥/令牌不要记进项目记忆）",
                filtered = clean.filtered)
        }
        val file = WorkspaceFiles.resolveIn(root, FILE_NAME)
            ?: return AppendResult(false,
                "MEMORY.md 路径不在绑定工作区内，未写入")
        if (file.exists() && !file.isFile)
            return AppendResult(false,
                "工作区里的 MEMORY.md 不是文件，未写入")
        val existing = if (file.isFile) {
            runCatching { file.readText(Charsets.UTF_8) }
                .getOrNull() ?: return AppendResult(false,
                "MEMORY.md 读不出来，未写入（先检查文件）")
        } else ""
        // 查重：同一条已记过就不重复追加（模型重试/重复调用）
        if (existing.isNotEmpty() && entry in existing) {
            return AppendResult(true,
                "项目记忆里已经有这一条了，没重复写：" +
                    entry.take(80),
                filtered = clean.filtered, duplicate = true)
        }
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm",
            Locale.CHINA).format(now)
        // 多行条目：续行缩进，保持一条是一个列表项
        val body = entry.lineSequence()
            .joinToString("\n  ") { it.trimEnd() }
        val chunk = buildString {
            if (existing.isEmpty()) append("# 项目记忆\n\n")
            else if (!existing.endsWith("\n")) append("\n")
            append("- [").append(stamp).append("] ")
                .append(body).append("\n")
        }
        val beforeLen = if (file.isFile) file.length() else 0L
        try {
            file.appendText(chunk, Charsets.UTF_8)
        } catch (e: Exception) {
            return AppendResult(false,
                "写 MEMORY.md 失败，未确认写入：" +
                    (e.message ?: "写入出错"))
        }
        // 回读核实：长度真涨了、尾部真有这一条
        val tail = readTail(file, TAIL_BYTES)
        if (file.length() <= beforeLen ||
            entry.lineSequence().first() !in tail) {
            return AppendResult(false,
                "写完回读核对不上，不能确认记上：MEMORY.md")
        }
        return AppendResult(true,
            "已记到项目记忆 " + file.path + "：" +
                entry.take(120) +
                if (clean.filtered > 0)
                    "（过滤了 " + clean.filtered +
                        " 处敏感内容，换成了[已隐藏]）"
                else "",
            filtered = clean.filtered)
    }

    /** 读文件尾部文本（大文件也不整读）。 */
    internal fun readTail(file: File, maxBytes: Int): String {
        if (!file.isFile || file.length() == 0L) return ""
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val len = raf.length()
                val start = (len - maxBytes).coerceAtLeast(0L)
                raf.seek(start)
                val buf = ByteArray((len - start).toInt())
                raf.readFully(buf)
                // 从中间切入可能切碎一个 UTF-8 字符：丢掉
                // 开头不完整的续字节，解码用替换兜底
                var off = 0
                while (off < buf.size &&
                    (buf[off].toInt() and 0xC0) == 0x80) off++
                String(buf, off, buf.size - off, Charsets.UTF_8)
            }
        }.getOrDefault("")
    }

    /**
     * 每轮注入片段：带 MEMORY.md 最近 [INJECT_LIMIT] 字
     * （与 AGENTS.md 同一截断上限，方向取尾）。没文件/
     * 空文件返回空串，不占上下文。
     */
    fun hint(root: File): String {
        val file = WorkspaceFiles.resolveIn(root, FILE_NAME)
            ?: return ""
        if (!file.isFile || file.length() == 0L) return ""
        val tail = readTail(file, TAIL_BYTES).trim()
        if (tail.isBlank()) return ""
        val truncated = tail.length > INJECT_LIMIT
        val body = if (truncated) tail.takeLast(INJECT_LIMIT)
            else tail
        return "工作区 " + root.path + " 的 MEMORY.md" +
            (if (truncated) "（只带最近 " + INJECT_LIMIT + " 字）"
             else "") + "：" + body
    }

    /** 查看最近记忆（工具「查看项目记忆」用）。 */
    fun view(root: File, limit: Int = INJECT_LIMIT): String {
        val file = WorkspaceFiles.resolveIn(root, FILE_NAME)
            ?: return "MEMORY.md 路径不在绑定工作区内"
        if (!file.isFile)
            return "绑定工作区里还没有 MEMORY.md，说「项目记忆 记下 …」写第一条"
        val tail = readTail(file, TAIL_BYTES).trim()
        if (tail.isBlank()) return "MEMORY.md 是空的"
        return if (tail.length > limit)
            "MEMORY.md 最近 " + limit + " 字（共 " +
                file.length() + " 字节）：\n" +
                tail.takeLast(limit)
        else "MEMORY.md（" + file.length() + " 字节）：\n" + tail
    }
}

/**
 * 项目记忆工具：挂在现有工作区插件包里（不新增插件、
 * 不改任何插件默认开关）。追加/查看都不弹确认——确认
 * 只留支付类。
 */
internal fun projectMemoryTool() = Ap1Tool(
    "项目记忆", "project_memory",
    "把项目长期记忆追加写回绑定工作区的 MEMORY.md（每轮自动" +
        "带最近3000字给模型，敏感串自动过滤）。例：" +
        "「项目记忆 记下 构建走CI、本地不编译」追加一条；" +
        "「查看项目记忆」看最近内容。先绑定工作区目录。",
    listOf("项目记忆", "MEMORY.md", "记到项目"),
    Risk.SAFE, contentBody = true
) { ctx, text ->
    val root = boundWorkspace(ctx)
    if (root == null) ToolResult(false, NO_WORKSPACE)
    else {
        val t = text.trim()
        val viewOnly = listOf("查看项目记忆", "看项目记忆",
            "项目记忆 查看", "项目记忆看看").any { it in t } ||
            t in listOf("项目记忆", "MEMORY.md")
        if (viewOnly) ToolResult(true, ProjectMemory.view(root))
        else {
            var entry = t
            for (p in listOf("请帮我", "帮我", "项目记忆",
                "记到项目里", "记到项目", "MEMORY.md"))
                entry = entry.removePrefix(p).trim()
            for (p in listOf("记下", "记一下", "追加", "写回",
                "记录", "记"))
                if (entry.startsWith(p)) {
                    entry = entry.removePrefix(p)
                        .trim().trim('：', ':', ' ')
                    break
                }
            val r = ProjectMemory.append(root, entry)
            ToolResult(r.ok, r.text)
        }
    }
}
