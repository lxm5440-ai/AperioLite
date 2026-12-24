package com.xlm.aperiolite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Markdown（标记语法）富文本渲染：回复不再露出 ** ## 等符号。
 *
 * 为什么自写不加依赖：mikepenz multiplatform-markdown-renderer 新版
 * 可能要求更高 Compose/Kotlin、Composdown 未发布、KMP Markdown
 * 新版要 compileSdk 37，都与本仓 AGP 8.7.2 / Kotlin 2.1.21 /
 * Compose BOM 2025.02.00 / compileSdk 35 不合，盲加会把构建拖死。
 * 自写轻量解析只覆盖聊天回复真正用到的子集，零新依赖、包不增。
 *
 * 本文件上半是纯 Kotlin 解析（无 Compose 类型），可本地实编实跑；
 * 下半是 Compose 渲染。流式（streaming=true）时未闭合标记按
 * 「已生效」处理（**重点 先粗起来、``` 先进代码框、[文字](htt
 * 先显示文字），符号不闪烁；定稿（streaming=false）后没闭合的
 * 标记按原文显示，不吞用户/模型真想写的符号。
 */

// ================= 纯解析：块级模型 =================

// @Immutable 约定（性能攒批）：解析产物字段全 val、内含 List
// 按不可变用——解析器建好后不再原地改（rows/items 等局部
// ArrayList 构造后即弃引用，缓存复用同一实例），渲染只读。
// 流式增量复用已完成块靠的就是参数相等可跳过重排。
@Immutable
internal sealed interface MdBlock {
    /** 在原文中的起始偏移，流式增量重切尾巴用。 */
    val srcStart: Int
}

@Immutable
internal data class MdHeading(
    val level: Int, val text: String, override val srcStart: Int = 0
) : MdBlock

@Immutable
internal data class MdParagraph(
    val text: String, override val srcStart: Int = 0
) : MdBlock

@Immutable
internal data class MdCode(
    val language: String, val code: String, override val srcStart: Int = 0
) : MdBlock

@Immutable
internal data class MdQuote(
    val blocks: List<MdBlock>, override val srcStart: Int = 0
) : MdBlock

@Immutable
internal data class MdItem(
    val text: String,
    /** null=普通项，false=未勾选任务，true=已勾选任务。 */
    val checked: Boolean? = null,
    val children: List<MdBlock> = emptyList()
)

@Immutable
internal data class MdList(
    val ordered: Boolean,
    val start: Int,
    val items: List<MdItem>,
    override val srcStart: Int = 0
) : MdBlock

internal enum class MdAlign { LEFT, CENTER, RIGHT }

@Immutable
internal data class MdTable(
    val headers: List<String>,
    val aligns: List<MdAlign>,
    val rows: List<List<String>>,
    override val srcStart: Int = 0
) : MdBlock

@Immutable
internal data class MdRule(override val srcStart: Int = 0) : MdBlock

// ================= 纯解析：行内模型 =================

@Immutable
internal sealed interface MdInline

@Immutable
internal data class MdText(val text: String) : MdInline
@Immutable
internal data class MdCodeSpan(val text: String) : MdInline
@Immutable
internal data class MdBold(val children: List<MdInline>) : MdInline
@Immutable
internal data class MdItalic(val children: List<MdInline>) : MdInline
@Immutable
internal data class MdStrike(val children: List<MdInline>) : MdInline

/** url 为空 = 流式中链接还没写完，只显示文字、不可点。 */
@Immutable
internal data class MdLink(
    val children: List<MdInline>, val url: String, val isImage: Boolean = false
) : MdInline

internal object MarkdownParser {

    private const val MAX_DEPTH = 8
    // 找闭合标记的搜索窗：超长内容不可能是行内强调，封顶防病态
    // 输入（满屏星号）把解析拖成 O(n²) 卡死主线程。
    private const val MAX_INLINE_SPAN = 4000
    private const val MAX_LINK_LABEL = 500
    private const val MAX_LINK_DEST = 2000

    fun parse(text: String, streaming: Boolean = false): List<MdBlock> {
        val norm = text.replace("\r\n", "\n").replace('\r', '\n')
        val lines = norm.split('\n')
        val offsets = IntArray(lines.size)
        var acc = 0
        for (i in lines.indices) {
            offsets[i] = acc
            acc += lines[i].length + 1
        }
        return parseBlocks(lines, offsets, 0, lines.size, streaming, 0)
    }

    // ---------- 行工具 ----------

    private fun indentCols(line: String): Int {
        var cols = 0
        for (c in line) {
            if (c == ' ') cols++ else if (c == '\t') cols += 4 else break
        }
        return cols
    }

    /** 去掉至多 [cols] 列缩进（制表符按 4 列，部分消费补空格）。 */
    private fun dropIndent(line: String, cols: Int): String {
        var rest = cols
        var i = 0
        while (i < line.length && rest > 0) {
            when (line[i]) {
                ' ' -> { rest--; i++ }
                '\t' -> {
                    if (rest >= 4) { rest -= 4; i++ }
                    else return " ".repeat(4 - rest) + line.substring(i + 1)
                }
                else -> return line.substring(i)
            }
        }
        return line.substring(i)
    }

    private val fenceRe = Regex("""^ {0,3}(`{3,}|~{3,})[ \t]*(.*)$""")
    private val headingRe =
        Regex("""^ {0,3}(#{1,6})(?:[ \t]+|(?=[\u4e00-\u9fff]))(.*)$""")
    private val setext1Re = Regex("""^ {0,3}=+[ \t]*$""")
    private val setext2Re = Regex("""^ {0,3}-+[ \t]*$""")
    private val sepCellRe = Regex("""^:?-+:?$""")
    private val wsRe = Regex("""\s+""")
    private val headingTailRe = Regex("""[ \t]+#+[ \t]*$""")
    private val emailRe = Regex("""^[^@\s]+@[^@\s]+\.[^@\s]+$""")
    private val htmlTagRe =
        Regex("""^/?([a-zA-Z][a-zA-Z0-9]*)\b[^>]*/?$""")

    /** 分隔线（横线/星号/下划线三连）：手写判定，长星号串不让正则回溯爆栈。 */
    private fun isRule(line: String): Boolean {
        if (indentCols(line) > 3) return false
        val t = line.trim()
        if (t.length < 3 || t[0] !in "-*_") return false
        var count = 0
        for (c in t) {
            if (c == t[0]) count++
            else if (c != ' ' && c != '\t') return false
        }
        return count >= 3
    }
    private val quoteRe = Regex("""^ {0,3}>[ \t]?(.*)$""")
    private val itemRe =
        Regex("""^([ \t]*)([-*+]|\d{1,9}[.)])(?:[ \t]+(.*)|[ \t]*)$""")
    private val taskRe = Regex("""^\[([ xX])\][ \t]+(.*)$""")
    private val pendingRe =
        Regex("""^(?:#{1,6}|[-*+>]|`{1,2}|~{1,2}|\d{1,9}[.)])$""")

    private data class ItemHead(
        val indent: Int, val ordered: Boolean, val number: Int,
        val contentCol: Int, val content: String
    )

    private fun itemHead(line: String): ItemHead? {
        val m = itemRe.matchEntire(line) ?: return null
        val indent = indentCols(m.groupValues[1])
        if (indent > 12) return null
        val marker = m.groupValues[2]
        val ordered = marker[0].isDigit()
        val number = if (ordered)
            marker.dropLast(1).toIntOrNull() ?: 1 else 1
        // 内容列 = 缩进 + 标记宽 + 一个空格（续行对齐基准）
        val contentCol = indent + marker.length + 1
        return ItemHead(indent, ordered, number, contentCol,
            m.groupValues[3])
    }

    /** 表格分隔行单元格对齐；不是分隔行返回 null。 */
    private fun tableAligns(line: String): List<MdAlign>? {
        val cells = splitTableRow(line)
        if (cells.size < 2) return null
        val out = ArrayList<MdAlign>(cells.size)
        for (c in cells) {
            val t = c.trim()
            if (!sepCellRe.matches(t)) return null
            out += when {
                t.startsWith(":") && t.endsWith(":") && t.length > 1 ->
                    MdAlign.CENTER
                t.endsWith(":") -> MdAlign.RIGHT
                else -> MdAlign.LEFT
            }
        }
        return out
    }

    /** 拆表格行：处理 \| 转义与首尾竖线。 */
    internal fun splitTableRow(line: String): List<String> {
        var s = line.trim()
        if (s.startsWith("|")) s = s.substring(1)
        if (s.endsWith("|") && !s.endsWith("\\|")) s = s.dropLast(1)
        val cells = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length && s[i + 1] == '|') {
                cur.append('|'); i += 2
            } else if (c == '|') {
                cells += cur.toString().trim(); cur.clear(); i++
            } else {
                cur.append(c); i++
            }
        }
        cells += cur.toString().trim()
        return cells
    }

    private fun isTableStart(lines: List<String>, i: Int, end: Int): Boolean {
        if (i + 1 >= end) return false
        if ('|' !in lines[i]) return false
        val aligns = tableAligns(lines[i + 1]) ?: return false
        return splitTableRow(lines[i]).size >= 2 && aligns.size >= 2
    }

    /** 流式中写了一半的表格分隔行（如 |---）：先藏起来不闪。 */
    private fun isPendingTableSep(line: String): Boolean {
        val t = line.trim()
        return t.length >= 2 && t.all { it in "|-: " } &&
            '-' in t && '|' in t
    }

    // ---------- 块级解析 ----------

    private fun parseBlocks(
        lines: List<String>, offsets: IntArray,
        from: Int, end: Int, streaming: Boolean, depth: Int
    ): List<MdBlock> {
        val out = ArrayList<MdBlock>()
        var i = from
        while (i < end) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty()) { i++; continue }
            val start = offsets[i]

            // 流式尾巴只写了半个标记（## / - / > / ``）：先不显示，
            // 等下一片补齐，避免符号闪一下又变样。
            if (streaming && i == end - 1 && pendingRe.matches(trimmed)) {
                i++; continue
            }

            // 代码围栏 ``` / ~~~，未闭合（流式）收到文末也是代码框
            val fence = fenceRe.matchEntire(line)
            if (fence != null &&
                !(fence.groupValues[1][0] == '`' &&
                    '`' in fence.groupValues[2])) {
                val marks = fence.groupValues[1]
                val lang = fence.groupValues[2].trim()
                    .split(wsRe).firstOrNull().orEmpty()
                val body = ArrayList<String>()
                i++
                while (i < end) {
                    val close = fenceRe.matchEntire(lines[i])
                    if (close != null &&
                        close.groupValues[1][0] == marks[0] &&
                        close.groupValues[1].length >= marks.length &&
                        close.groupValues[2].isBlank()) {
                        i++; break
                    }
                    body += lines[i]; i++
                }
                out += MdCode(lang,
                    body.joinToString("\n").trimEnd('\n'), start)
                continue
            }

            // 标题 # ~ ######（中文模型常写 ##标题 不带空格，一并认）
            val heading = headingRe.matchEntire(line)
            if (heading != null) {
                val text = heading.groupValues[2].trim()
                    .replace(headingTailRe, "").trim()
                if (text.isNotEmpty())
                    out += MdHeading(heading.groupValues[1].length,
                        text, start)
                i++; continue
            }

            if (isRule(line)) {
                out += MdRule(start); i++; continue
            }

            // 表格：表头行 + 分隔行 + 数据行
            if (isTableStart(lines, i, end)) {
                val headers = splitTableRow(line)
                val aligns = tableAligns(lines[i + 1])!!
                val cols = maxOf(headers.size, aligns.size)
                val rows = ArrayList<List<String>>()
                i += 2
                while (i < end && lines[i].isNotBlank() &&
                    '|' in lines[i] && !fenceRe.matches(lines[i])) {
                    val cells = splitTableRow(lines[i])
                    rows += List(cols) { cells.getOrElse(it) { "" } }
                    i++
                }
                out += MdTable(
                    List(cols) { headers.getOrElse(it) { "" } },
                    List(cols) { aligns.getOrElse(it) { MdAlign.LEFT } },
                    rows, start)
                continue
            }

            // 引用 > ：剥掉标记后递归解析，引用里也能有列表/粗体
            if (quoteRe.matches(line) && depth < MAX_DEPTH) {
                val inner = ArrayList<String>()
                val innerOff = ArrayList<Int>()
                while (i < end) {
                    val q = quoteRe.matchEntire(lines[i])
                    if (q != null) {
                        inner += q.groupValues[1]
                        innerOff += offsets[i]; i++
                    } else if (lines[i].isBlank() && i + 1 < end &&
                        quoteRe.matches(lines[i + 1])) {
                        inner += ""; innerOff += offsets[i]; i++
                    } else break
                }
                val blocks = parseBlocks(inner,
                    innerOff.toIntArray(), 0, inner.size,
                    streaming, depth + 1)
                if (blocks.isNotEmpty()) out += MdQuote(blocks, start)
                continue
            }

            // 列表（无序/有序/任务，含嵌套）
            val head = itemHead(line)
            if (head != null && depth < MAX_DEPTH) {
                val (list, next) = parseList(lines, offsets, i, end,
                    streaming, depth)
                out += list; i = next; continue
            }

            // 缩进代码块（4 空格，只在块开头认，段落续行不算）
            if (indentCols(line) >= 4) {
                val body = ArrayList<String>()
                while (i < end &&
                    (indentCols(lines[i]) >= 4 || lines[i].isBlank())) {
                    body += if (lines[i].isBlank()) ""
                        else dropIndent(lines[i], 4)
                    i++
                }
                while (body.isNotEmpty() && body.last().isBlank())
                    body.removeAt(body.lastIndex)
                if (body.isNotEmpty())
                    out += MdCode("", body.joinToString("\n"), start)
                continue
            }

            // 段落：收到空行或下一个块的开头为止；软换行保留成
            // 换行（聊天习惯），不按标准 Markdown 拼成空格。
            val para = ArrayList<String>()
            var setext = 0
            while (i < end) {
                val l = lines[i]
                val t = l.trim()
                if (t.isEmpty()) break
                if (para.isNotEmpty()) {
                    // Setext 标题下划线：=== 必认；--- 只在单行短
                    // 标题时认，长句后的 --- 多半是分隔线不误伤。
                    if (setext1Re.matches(l)) {
                        setext = 1; i++; break
                    }
                    if (setext2Re.matches(l) &&
                        para.size == 1 && para[0].length <= 40 &&
                        para[0].none { it in "。！？；：" }) {
                        setext = 2; i++; break
                    }
                    if (fenceRe.matches(l) || headingRe.matches(l) ||
                        isRule(l) || quoteRe.matches(l) ||
                        itemHead(l) != null) break
                    if (isTableStart(lines, i, end)) break
                    // 流式表格分隔行写一半：藏掉这一行、段落先按
                    // 普通行显示，等分隔行写完再变表格。
                    if (streaming && i == end - 1 && '|' in para.last() &&
                        isPendingTableSep(l)) {
                        i++; break
                    }
                }
                para += dropIndent(l, minOf(3, indentCols(l)))
                    .trimEnd()
                i++
            }
            val text = para.joinToString("\n").trim()
            if (text.isNotEmpty()) {
                if (setext > 0) out += MdHeading(setext, text, start)
                else out += MdParagraph(text, start)
            }
        }
        return out
    }

    private fun parseList(
        lines: List<String>, offsets: IntArray,
        from: Int, end: Int, streaming: Boolean, depth: Int
    ): Pair<MdList, Int> {
        val first = itemHead(lines[from])!!
        val baseIndent = first.indent
        val ordered = first.ordered
        val items = ArrayList<MdItem>()
        var i = from
        while (i < end) {
            val head = itemHead(lines[i]) ?: break
            // 同级同类才算同一列表；缩进明显更深的是子列表，
            // 由上一项的续行收集，不在这里开新项。
            if (head.indent > baseIndent + 1) break
            if (head.ordered != ordered && items.isNotEmpty()) break
            val contentCol = head.contentCol
            val body = ArrayList<String>()
            val bodyOff = ArrayList<Int>()
            body += head.content; bodyOff += offsets[i]
            i++
            // 收集本项续行：缩进够深的（子列表/代码/续段）、空行
            // 后仍属本项的、以及不像新块的懒续行。
            while (i < end) {
                val l = lines[i]
                if (l.isBlank()) {
                    // 空行后看下一行：还是本项续行或同级新项才留
                    var j = i + 1
                    while (j < end && lines[j].isBlank()) j++
                    if (j >= end) { i = j; break }
                    val nh = itemHead(lines[j])
                    val belongs = indentCols(lines[j]) >= contentCol ||
                        (nh != null && nh.indent <= baseIndent + 1 &&
                            nh.ordered == ordered)
                    if (!belongs) break
                    if (nh != null && nh.indent <= baseIndent + 1 &&
                        indentCols(lines[j]) < contentCol) {
                        i = j; break
                    }
                    body += ""; bodyOff += offsets[i]; i++
                    continue
                }
                val nh = itemHead(l)
                if (nh != null && nh.indent <= baseIndent + 1) break
                if (indentCols(l) >= contentCol) {
                    body += dropIndent(l, contentCol)
                    bodyOff += offsets[i]; i++; continue
                }
                // 懒续行：没缩进但也不是新块开头，算本项段落续行
                if (fenceRe.matches(l) || headingRe.matches(l) ||
                    isRule(l) || quoteRe.matches(l) ||
                    isTableStart(lines, i, end)) break
                body += l.trim(); bodyOff += offsets[i]; i++
            }
            items += makeItem(body, bodyOff, streaming, depth)
        }
        return MdList(ordered, first.number, items,
            offsets[from]) to i
    }

    private fun makeItem(
        body: List<String>, bodyOff: List<Int>,
        streaming: Boolean, depth: Int
    ): MdItem {
        var checked: Boolean? = null
        val lines = body.toMutableList()
        if (lines.isNotEmpty()) {
            val task = taskRe.matchEntire(lines[0].trim())
            if (task != null) {
                checked = task.groupValues[1].lowercase() == "x"
                lines[0] = task.groupValues[2]
            }
        }
        val blocks = parseBlocks(lines, bodyOff.toIntArray(),
            0, lines.size, streaming, depth + 1)
        val firstPara = blocks.firstOrNull() as? MdParagraph
        return if (firstPara != null)
            MdItem(firstPara.text, checked, blocks.drop(1))
        else MdItem("", checked, blocks)
    }

    // ---------- 行内解析 ----------

    fun parseInline(
        src: String, streaming: Boolean = false, depth: Int = 0
    ): List<MdInline> {
        if (depth > MAX_DEPTH) return listOf(MdText(src))
        val out = ArrayList<MdInline>()
        val buf = StringBuilder()
        fun flush() {
            if (buf.isNotEmpty()) {
                out += MdText(buf.toString()); buf.clear()
            }
        }
        fun emit(node: MdInline) { flush(); out += node }

        var i = 0
        while (i < src.length) {
            val c = src[i]
            val rest = src.length - i

            // 转义 \* \` \[ 等：只认标点，\n 这类字母不吞
            if (c == '\\' && rest > 1 &&
                src[i + 1] in "\\`*_{}[]()#+-.!|~<>\"'") {
                buf.append(src[i + 1]); i += 2; continue
            }
            if (c == '\\' && rest > 1 && src[i + 1] == '\n') {
                buf.append('\n'); i += 2; continue
            }

            // 行内代码 `code` / ``code``
            if (c == '`') {
                var run = 0
                while (i + run < src.length && src[i + run] == '`') run++
                val close = findCodeClose(src, i + run, run)
                if (close >= 0) {
                    var code = src.substring(i + run, close)
                        .replace('\n', ' ')
                    if (code.length > 2 && code.first() == ' ' &&
                        code.last() == ' ' && code.isNotBlank())
                        code = code.substring(1, code.length - 1)
                    emit(MdCodeSpan(code)); i = close + run; continue
                }
                if (streaming) {
                    // 还没写完的代码先按代码显示，不露反引号
                    val code = src.substring(i + run).replace('\n', ' ')
                    if (code.isNotEmpty()) emit(MdCodeSpan(code))
                    i = src.length; continue
                }
                buf.append("`".repeat(run)); i += run; continue
            }

            // 图片 ![说明](地址) / 链接 [文字](地址)
            val isImage = c == '!' && rest > 1 && src[i + 1] == '['
            if (isImage || c == '[') {
                val labelStart = i + if (isImage) 2 else 1
                val link = tryLink(src, labelStart, streaming, depth)
                if (link != null) {
                    val (node, next) = link
                    if (isImage) {
                        val alt = plainInline(node.children)
                            .ifBlank { "图片" }
                        emit(MdLink(listOf(MdText("🖼 " + alt)),
                            node.url, isImage = true))
                    } else emit(node)
                    i = next; continue
                }
                // 流式尾巴 [文字 还没写完：先只显示文字
                if (streaming && '\n' !in src.substring(labelStart)) {
                    buf.append(src.substring(labelStart))
                    i = src.length; continue
                }
                buf.append(c); i++; continue
            }

            // 自动链接 <https://…> / <邮箱>
            if (c == '<') {
                val gt = src.indexOf('>', i + 1)
                if (gt > i + 1 && gt - i <= MAX_LINK_DEST) {
                    val inside = src.substring(i + 1, gt).trim()
                    val url = when {
                        isSafeUrl(inside) -> inside
                        isEmail(inside) -> "mailto:" + inside
                        else -> null
                    }
                    if (url != null) {
                        emit(MdLink(listOf(MdText(inside)), url))
                        i = gt + 1; continue
                    }
                    // 常见 HTML 标签 <br>/<p> 等：<br> 转换行，
                    // 其余剥掉只留文字；泛型 <String> 不在名单里，
                    // 按原文显示不误伤。
                    val tag = htmlTagRe.matchEntire(inside)?.groupValues?.get(1)
                        ?.lowercase()
                    if (tag != null && tag in HTML_TAGS) {
                        if (tag == "br") buf.append('\n')
                        i = gt + 1; continue
                    }
                }
                buf.append(c); i++; continue
            }

            // 裸链接 https://… / www.…
            if ((c == 'h' || c == 'w') &&
                (i == 0 || src[i - 1] in " \t\n（【《「『\"'"
                    || src[i - 1].code > 127) &&
                (src.startsWith("https://", i) ||
                    src.startsWith("http://", i) ||
                    src.startsWith("www.", i))) {
                var j = i
                while (j < src.length && src[j] !in " \t\n<>\"'" &&
                    src[j] !in "。，、；：！？）】》」』") j++
                var url = src.substring(i, j)
                // 句尾标点与不配平的右括号不算链接一部分
                while (url.isNotEmpty() && url.last() in ".,;:!?") {
                    url = url.dropLast(1); j--
                }
                while (url.endsWith(")") &&
                    url.count { it == '(' } < url.count { it == ')' }) {
                    url = url.dropLast(1); j--
                }
                while (url.endsWith("]") &&
                    url.count { it == '[' } < url.count { it == ']' }) {
                    url = url.dropLast(1); j--
                }
                val href = if (url.startsWith("www."))
                    "https://" + url else url
                if (url.length > 8 && isSafeUrl(href)) {
                    emit(MdLink(listOf(MdText(url)), href))
                    i = j; continue
                }
                buf.append(c); i++; continue
            }

            // 删除线 ~~文字~~
            if (c == '~' && rest > 1 && src[i + 1] == '~' &&
                rest > 2 && !src[i + 2].isWhitespace()) {
                val close = findClose(src, i + 2, "~~")
                if (close > i + 2) {
                    emit(MdStrike(parseInline(
                        src.substring(i + 2, close), streaming,
                        depth + 1)))
                    i = close + 2; continue
                }
                if (streaming && close < 0) {
                    emit(MdStrike(parseInline(
                        src.substring(i + 2), streaming, depth + 1)))
                    i = src.length; continue
                }
                buf.append("~~"); i += 2; continue
            }

            // 粗斜体 *** / 粗体 ** / 斜体 *，下划线同理（词内不认，
            // a_b_c、3*5 这类不误伤）
            if (c == '*' || c == '_') {
                var run = 0
                while (i + run < src.length && src[i + run] == c) run++
                val prev = if (i == 0) ' ' else src[i - 1]
                val after = i + run
                val nextOk = after < src.length &&
                    !src[after].isWhitespace()
                val prevOk = if (c == '_')
                    !(prev.isLetterOrDigit() || prev == '_')
                else !(prev.isDigit() && after < src.length &&
                    src[after].isDigit())
                if (nextOk && prevOk) {
                    val use = minOf(run, 3)
                    val close = findEmClose(src, after, c, use)
                    if (close > after) {
                        val inner = parseInline(
                            src.substring(after, close), streaming,
                            depth + 1)
                        emit(when (use) {
                            3 -> MdBold(listOf(MdItalic(inner)))
                            2 -> MdBold(inner)
                            else -> MdItalic(inner)
                        })
                        i = close + use; continue
                    }
                    if (streaming && close < 0) {
                        // 未闭合先按已生效渲染，闭合到达不跳变
                        val inner = parseInline(
                            src.substring(after), streaming, depth + 1)
                        emit(when (use) {
                            3 -> MdBold(listOf(MdItalic(inner)))
                            2 -> MdBold(inner)
                            else -> MdItalic(inner)
                        })
                        i = src.length; continue
                    }
                }
                buf.append(c.toString().repeat(run)); i += run; continue
            }

            buf.append(c); i++
        }
        flush()
        return mergeText(out)
    }

    private val HTML_TAGS = setOf(
        "br", "p", "div", "span", "b", "strong", "i", "em", "u", "s",
        "ul", "ol", "li", "table", "thead", "tbody", "tr", "td", "th",
        "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "pre",
        "code", "a", "hr", "img", "sub", "sup", "small", "mark")

    private fun mergeText(nodes: List<MdInline>): List<MdInline> {
        val out = ArrayList<MdInline>(nodes.size)
        for (n in nodes) {
            val last = out.lastOrNull()
            if (n is MdText && last is MdText)
                out[out.lastIndex] = MdText(last.text + n.text)
            else out += n
        }
        return out
    }

    private fun findCodeClose(src: String, from: Int, run: Int): Int {
        var i = from
        val limit = minOf(src.length, from + MAX_INLINE_SPAN)
        while (i < limit) {
            if (src[i] == '`') {
                var r = 0
                while (i + r < src.length && src[i + r] == '`') r++
                if (r == run) return i
                i += r
            } else i++
        }
        return -1
    }

    private fun findClose(src: String, from: Int, mark: String): Int {
        val limit = minOf(src.length, from + MAX_INLINE_SPAN)
        var i = src.indexOf(mark, from)
        while (i in 0 until limit) {
            val inner = src.substring(from, i)
            if (inner.isNotBlank() && !inner.endsWith(' ') &&
                !inner.endsWith('\n')) return i
            i = src.indexOf(mark, i + 1)
        }
        return -1
    }

    /**
     * 找强调闭合：星号串长度须够用（** 闭合可借 *** 的前两个，
     * 多出的留给外层）；单 * 闭合不能是 ** 的一半；下划线闭合后
     * 不能紧跟字母数字（词内不认）。
     */
    private fun findEmClose(
        src: String, from: Int, mark: Char, use: Int
    ): Int {
        val limit = minOf(src.length, from + MAX_INLINE_SPAN)
        var i = from
        while (i < limit) {
            if (src[i] == mark) {
                var r = 0
                while (i + r < src.length && src[i + r] == mark) r++
                val innerOk = i > from &&
                    !src[i - 1].isWhitespace()
                val afterOk = mark != '_' || i + r >= src.length ||
                    !(src[i + r].isLetterOrDigit() || src[i + r] == '_')
                if (innerOk && afterOk) {
                    if (r == use) return i
                    // **粗 *斜***：多出的星号先闭合内层斜体，
                    // 剩下 use 个闭合外层；内层没有未闭合标记时
                    // 不抢（*斜 **粗** 续* 的 ** 不是斜体闭合）。
                    if (r > use && r - use <= 2 &&
                        hasUnmatched(src, from, i, mark, r - use))
                        return i + (r - use)
                }
                i += r
            } else i++
        }
        return -1
    }

    /** [from,to) 内有没有未配对的长度为 [len] 的标记串。 */
    private fun hasUnmatched(
        src: String, from: Int, to: Int, mark: Char, len: Int
    ): Boolean {
        var count = 0
        var i = from
        while (i < to) {
            if (src[i] == mark) {
                var r = 0
                while (i + r < to && src[i + r] == mark) r++
                if (r == len) count++
                i += r
            } else i++
        }
        return count % 2 == 1
    }

    /** 只放行 http/https/mailto/tel，javascript: 等一律不做链接。 */
    internal fun isSafeUrl(url: String): Boolean {
        val u = url.trim()
        if (u.isEmpty() || u.any { it.isWhitespace() }) return false
        val lower = u.lowercase()
        return lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("mailto:") || lower.startsWith("tel:")
    }

    private fun isEmail(s: String): Boolean =
        emailRe.matches(s)

    /**
     * 试解析 [文字](地址 "标题")；成功返回节点与结束下标。
     * 地址不安全/相对路径时只留文字（节点 url 空、不可点，
     * 但也不露括号符号）；结构不完整返回 null 交回原文。
     */
    private fun tryLink(
        src: String, labelStart: Int, streaming: Boolean, depth: Int
    ): Pair<MdLink, Int>? {
        // 找配平的 ]（允许文字里嵌一层 [] 与转义）
        var i = labelStart
        var nest = 0
        val labelLimit = minOf(src.length, labelStart + MAX_LINK_LABEL)
        var labelEnd = -1
        while (i < labelLimit) {
            when (src[i]) {
                '\\' -> i++
                '[' -> nest++
                ']' -> if (nest == 0) { labelEnd = i; break } else nest--
                '\n' -> if (src.getOrNull(i + 1) == '\n') return null
            }
            i++
        }
        if (labelEnd < 0) return null
        val label = src.substring(labelStart, labelEnd)
        val after = labelEnd + 1
        if (after >= src.length || src[after] != '(') {
            // 流式尾巴正好停在 ] ：多半 ( 还没来，先只显示文字；
            // 定稿的 [注意] 这类保持原文不吞括号。
            return if (streaming && after >= src.length)
                MdLink(parseInline(label, streaming, depth + 1),
                    "") to after
            else null
        }
        // 找配平的 )（地址里可有括号，如维基百科链接）
        var j = after + 1
        var paren = 0
        val destLimit = minOf(src.length, after + MAX_LINK_DEST)
        var destEnd = -1
        while (j < destLimit) {
            when (src[j]) {
                '\\' -> j++
                '(' -> paren++
                ')' -> if (paren == 0) { destEnd = j; break }
                    else paren--
                '\n' -> return null
            }
            j++
        }
        if (destEnd < 0) {
            // 流式中地址还没写完：文字先显示、暂不可点
            return if (streaming)
                MdLink(parseInline(label, streaming, depth + 1),
                    "") to src.length
            else null
        }
        var dest = src.substring(after + 1, destEnd).trim()
        dest = if (dest.startsWith("<") && '>' in dest)
            dest.substring(1, dest.indexOf('>'))
        else dest.split(wsRe).firstOrNull().orEmpty()
        dest = dest.replace("\\(", "(").replace("\\)", ")")
        val href = when {
            isSafeUrl(dest) -> dest
            dest.startsWith("www.") -> "https://" + dest
            isEmail(dest) -> "mailto:" + dest
            else -> ""
        }
        val children = parseInline(label, streaming, depth + 1)
            .ifEmpty { listOf(MdText(dest)) }
        return MdLink(children, href) to destEnd + 1
    }

    // ---------- 纯文本提取（语音胶囊/预览用，不露符号） ----------

    fun plainInline(nodes: List<MdInline>): String {
        val sb = StringBuilder()
        for (n in nodes) when (n) {
            is MdText -> sb.append(n.text)
            is MdCodeSpan -> sb.append(n.text)
            is MdBold -> sb.append(plainInline(n.children))
            is MdItalic -> sb.append(plainInline(n.children))
            is MdStrike -> sb.append(plainInline(n.children))
            is MdLink -> sb.append(plainInline(n.children))
        }
        return sb.toString()
    }

    fun plainText(text: String, streaming: Boolean = false): String {
        val sb = StringBuilder()
        fun walk(blocks: List<MdBlock>) {
            for (b in blocks) {
                if (sb.isNotEmpty() && !sb.endsWith('\n')) sb.append('\n')
                when (b) {
                    is MdHeading -> sb.append(plainInline(
                        parseInline(b.text, streaming)))
                    is MdParagraph -> sb.append(plainInline(
                        parseInline(b.text, streaming)))
                    is MdCode -> sb.append(b.code)
                    is MdQuote -> walk(b.blocks)
                    is MdList -> for (item in b.items) {
                        sb.append(plainInline(
                            parseInline(item.text, streaming)))
                        if (item.children.isNotEmpty()) {
                            sb.append('\n'); walk(item.children)
                        }
                        sb.append('\n')
                    }
                    is MdTable -> {
                        sb.append(b.headers.joinToString(" ") {
                            plainInline(parseInline(it, streaming)) })
                        for (row in b.rows) {
                            sb.append('\n')
                            sb.append(row.joinToString(" ") {
                                plainInline(parseInline(it, streaming)) })
                        }
                    }
                    is MdRule -> Unit
                }
            }
        }
        walk(parse(text, streaming))
        return sb.toString().trim()
    }

    /** 回复尾巴纯文本（语音胶囊只露最后几十字）：长文只解析尾段。 */
    fun plainTail(
        text: String, streaming: Boolean = false, maxChars: Int = 90
    ): String {
        val seg = if (text.length <= 4000) text else {
            val cut = text.length - 4000
            val blank = text.indexOf("\n\n", cut)
            if (blank >= 0) text.substring(blank + 2)
            else text.substring(cut)
        }
        return plainText(seg, streaming).takeLast(maxChars)
    }
}

/**
 * 流式增量缓存：新文本是旧文本续写时，已完成块原样复用
 * （同一实例，Compose 跳过重排），只从最后一块开头重切尾巴，
 * 长回复不逐片全文重解析。流式/定稿切换时全文重切一次
 * （未闭合标记的定稿口径不同）。
 */
internal class MarkdownBlockCache {
    private var lastText: String = ""
    private var lastStreaming: Boolean = false
    private var lastBlocks: List<MdBlock> = emptyList()

    fun blocksFor(text: String, streaming: Boolean): List<MdBlock> {
        if (text == lastText && streaming == lastStreaming &&
            lastBlocks.isNotEmpty()) return lastBlocks
        val out: List<MdBlock> =
            if (streaming == lastStreaming && lastBlocks.isNotEmpty() &&
                text.length > lastText.length &&
                text.startsWith(lastText)) {
                val done = lastBlocks.dropLast(1)
                val tailStart = lastBlocks.last().srcStart
                if (tailStart in 0..text.length) {
                    val tail = MarkdownParser.parse(
                        text.substring(tailStart), streaming)
                        .map { shift(it, tailStart) }
                    done + tail
                } else MarkdownParser.parse(text, streaming)
            } else MarkdownParser.parse(text, streaming)
        lastText = text; lastStreaming = streaming; lastBlocks = out
        return out
    }

    private fun shift(b: MdBlock, by: Int): MdBlock = when (b) {
        is MdHeading -> b.copy(srcStart = b.srcStart + by)
        is MdParagraph -> b.copy(srcStart = b.srcStart + by)
        is MdCode -> b.copy(srcStart = b.srcStart + by)
        is MdQuote -> b.copy(srcStart = b.srcStart + by)
        is MdList -> b.copy(srcStart = b.srcStart + by)
        is MdTable -> b.copy(srcStart = b.srcStart + by)
        is MdRule -> b.copy(srcStart = b.srcStart + by)
    }
}

/**
 * 定稿长文全局缓存：气泡滚出屏幕被回收、滚回来时不重解析。
 * 只缓存够长的（短文解析便宜），条数封顶防内存涨。
 */
internal object MarkdownCache {
    private const val MAX_ENTRIES = 32
    private const val MIN_CACHE_LEN = 200
    private val map = object : LinkedHashMap<String, List<MdBlock>>(
        16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, List<MdBlock>>
        ): Boolean = size > MAX_ENTRIES
    }

    fun blocksFor(text: String): List<MdBlock> {
        if (text.length < MIN_CACHE_LEN || text.length > 60_000)
            return MarkdownParser.parse(text, streaming = false)
        synchronized(map) { map[text]?.let { return it } }
        val parsed = MarkdownParser.parse(text, streaming = false)
        synchronized(map) { map[text] = parsed }
        return parsed
    }
}

// ================= Compose 渲染 =================

/** 渲染配色：默认光轨台面（墨色字/浅蓝强调），用户气泡可传白字。 */
@Immutable
internal data class MarkdownColors(
    val text: Color = Ink,
    val link: Color = Color(0xFF2E7FC2),
    val muted: Color = SubInk,
    val accent: Color = Accent,
    val codeSpanBg: Color = AccentLight.copy(alpha = 0.35f),
    val quoteBar: Color = AccentLight,
    val tableHeaderBg: Color = AccentLight.copy(alpha = 0.28f),
    val tableBorder: Color = AccentLight.copy(alpha = 0.55f)
)

/**
 * Markdown 富文本。字号以气泡正文 15sp 为基准乘 [fontScale]
 * （双指缩放同比例），行高 21sp 基准与原纯文本气泡一致。
 * 选字复制仍走长按弹窗（原文拖选+复制消息），这里不套
 * SelectionContainer，免得和气泡长按菜单抢手势。
 */
@Composable
internal fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    fontScale: Float = 1f,
    streaming: Boolean = false,
    colors: MarkdownColors = MarkdownColors(),
    onOpenLink: ((String) -> Unit)? = null,
    onCopyCode: ((String) -> Unit)? = null
) {
    val streamCache = remember { MarkdownBlockCache() }
    val blocks = if (streaming) streamCache.blocksFor(text, true)
        else MarkdownCache.blocksFor(text)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (block in blocks) {
            key(block.srcStart, block.javaClass) {
                MdBlockView(block, fontScale, streaming, colors,
                    onOpenLink, onCopyCode)
            }
        }
    }
}

@Composable
private fun MdBlockView(
    block: MdBlock, fontScale: Float, streaming: Boolean,
    colors: MarkdownColors,
    onOpenLink: ((String) -> Unit)?, onCopyCode: ((String) -> Unit)?
) {
    when (block) {
        is MdHeading -> {
            val size = when (block.level) {
                1 -> 20f; 2 -> 18f; 3 -> 16.5f; 4 -> 15.5f
                else -> 15f
            }
            MdInlineText(block.text, fontScale, streaming, colors,
                onOpenLink, baseSize = size,
                baseStyle = SpanStyle(
                    color = if (block.level <= 2 &&
                        colors.text == Ink) Color(0xFF2E7FC2)
                        else colors.text,
                    fontWeight = FontWeight.Bold))
        }
        is MdParagraph -> MdInlineText(block.text, fontScale,
            streaming, colors, onOpenLink)
        is MdCode -> MdCodeBlock(block, fontScale, onCopyCode)
        is MdQuote -> Row(
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(colors.quoteBar.copy(alpha = 0.14f))
                .height(IntrinsicSize.Min)
        ) {
            Box(Modifier.width(3.dp).fillMaxHeight()
                .background(colors.quoteBar))
            Column(
                Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                for (inner in block.blocks) {
                    key(inner.srcStart, inner.javaClass) {
                        MdBlockView(inner, fontScale, streaming,
                            colors.copy(text = colors.text
                                .copy(alpha = 0.88f)),
                            onOpenLink, onCopyCode)
                    }
                }
            }
        }
        is MdList -> Column(
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            block.items.forEachIndexed { idx, item ->
                key(idx) {
                    MdListItem(block, idx, item, fontScale, streaming,
                        colors, onOpenLink, onCopyCode)
                }
            }
        }
        is MdTable -> MdTableView(block, fontScale, streaming,
            colors, onOpenLink)
        is MdRule -> Box(
            Modifier.widthIn(min = 100.dp, max = 220.dp)
                .fillMaxWidth().padding(vertical = 3.dp)
                .height(1.dp)
                .background(colors.accent.copy(alpha = 0.45f)))
    }
}

@Composable
private fun MdListItem(
    list: MdList, idx: Int, item: MdItem, fontScale: Float,
    streaming: Boolean, colors: MarkdownColors,
    onOpenLink: ((String) -> Unit)?, onCopyCode: ((String) -> Unit)?
) {
    // 不 fillMaxWidth/weight：短列表气泡保持收缩宽度，不撑满
    Row {
        val marker = when {
            item.checked == true -> "☑"
            item.checked == false -> "☐"
            list.ordered -> (list.start + idx).toString() + "."
            else -> "•"
        }
        Text(marker,
            color = if (item.checked != null) colors.accent
                else colors.muted,
            fontSize = (15f * fontScale).sp,
            lineHeight = (21f * fontScale).sp,
            fontWeight = if (list.ordered || item.checked != null)
                FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.widthIn(min = 22.dp)
                .padding(end = 2.dp))
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (item.text.isNotEmpty()) {
                MdInlineText(item.text, fontScale, streaming, colors,
                    onOpenLink,
                    baseStyle = if (item.checked == true) SpanStyle(
                        color = colors.muted,
                        textDecoration = TextDecoration.LineThrough)
                    else SpanStyle())
            }
            for (child in item.children) {
                key(child.srcStart, child.javaClass) {
                    MdBlockView(child, fontScale, streaming, colors,
                        onOpenLink, onCopyCode)
                }
            }
        }
    }
}

@Composable
private fun MdCodeBlock(
    block: MdCode, fontScale: Float,
    onCopyCode: ((String) -> Unit)?
) {
    // 终端同款深色代码卡：白气泡里一眼分得清，语言名+复制在顶栏
    var copied by remember(block.code) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF0B0F14))
            .border(1.dp, Color(0xFF2A3B4D), RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(block.language.ifBlank { "代码" },
                color = Color(0xFF9FB3C8),
                fontSize = (11f * fontScale).sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f))
            if (onCopyCode != null) {
                Text(if (copied) "已复制" else "复制",
                    color = if (copied) Color(0xFF7EE2A8)
                        else Color(0xFF8FC7F2),
                    fontSize = (12f * fontScale).sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .semantics { contentDescription = "复制代码" }
                        .clickable {
                            onCopyCode(block.code); copied = true
                        }
                        .padding(horizontal = 8.dp, vertical = 3.dp))
            }
        }
        Spacer(Modifier.height(4.dp))
        Box(Modifier.fillMaxWidth()
            .horizontalScroll(rememberScrollState())) {
            Text(block.code.ifEmpty { " " },
                color = Color(0xFFE6EDF3),
                fontFamily = FontFamily.Monospace,
                fontSize = (13f * fontScale).sp,
                lineHeight = (18f * fontScale).sp)
        }
    }
}

@Composable
private fun MdTableView(
    block: MdTable, fontScale: Float, streaming: Boolean,
    colors: MarkdownColors, onOpenLink: ((String) -> Unit)?
) {
    // 列宽按内容估：短列不占地方、长列封顶换行；整表横滑，
    // 不把气泡撑宽。表头浅蓝底+粗体，格线光轨浅蓝。
    val colWidths = remember(block) {
        block.headers.indices.map { c ->
            val longest = (listOf(block.headers[c]) +
                block.rows.map { it.getOrElse(c) { "" } })
                .maxOf { it.length }
            (longest * 9 + 24).coerceIn(64, 168).dp
        }
    }
    Box(Modifier.fillMaxWidth()
        .clip(RoundedCornerShape(10.dp))
        .border(1.dp, colors.tableBorder, RoundedCornerShape(10.dp))
        .horizontalScroll(rememberScrollState())) {
        Column {
            MdTableRow(block.headers, block.aligns, colWidths,
                fontScale, streaming, colors, onOpenLink,
                header = true)
            block.rows.forEachIndexed { r, row ->
                key(r) {
                    MdTableRow(row, block.aligns, colWidths,
                        fontScale, streaming, colors, onOpenLink,
                        header = false)
                }
            }
        }
    }
}

@Composable
private fun MdTableRow(
    cells: List<String>, aligns: List<MdAlign>,
    colWidths: List<androidx.compose.ui.unit.Dp>,
    fontScale: Float, streaming: Boolean,
    colors: MarkdownColors, onOpenLink: ((String) -> Unit)?,
    header: Boolean
) {
    Row(
        Modifier.height(IntrinsicSize.Min)
            .background(if (header) colors.tableHeaderBg
                else Color.Transparent)
    ) {
        cells.forEachIndexed { c, cell ->
            key(c) {
                Box(
                    Modifier.width(colWidths.getOrElse(c) { 96.dp })
                        .fillMaxHeight()
                        .border(0.5.dp, colors.tableBorder)
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                ) {
                    MdInlineText(cell, fontScale, streaming, colors,
                        onOpenLink, baseSize = 13.5f,
                        textAlign = when (aligns.getOrElse(c) {
                            MdAlign.LEFT }) {
                            MdAlign.CENTER -> TextAlign.Center
                            MdAlign.RIGHT -> TextAlign.End
                            MdAlign.LEFT -> TextAlign.Start
                        },
                        baseStyle = if (header) SpanStyle(
                            fontWeight = FontWeight.Bold)
                            else SpanStyle())
                }
            }
        }
    }
}

/** 一段行内富文本：解析+拼 AnnotatedString 都缓存，流式只重拼尾巴。 */
@Composable
private fun MdInlineText(
    src: String, fontScale: Float, streaming: Boolean,
    colors: MarkdownColors, onOpenLink: ((String) -> Unit)?,
    baseSize: Float = 15f, baseStyle: SpanStyle = SpanStyle(),
    textAlign: TextAlign? = null
) {
    // onOpenLink 不进缓存键：回调实例每帧可能换，但指向同一
    // AppState 处理函数，旧实例照样有效；进了键会逐帧重拼。
    val annotated = remember(src, streaming, colors, fontScale,
        baseSize, baseStyle) {
        buildAnnotatedString {
            withStyle(baseStyle) {
                appendInline(
                    MarkdownParser.parseInline(src, streaming),
                    colors, fontScale, baseSize, onOpenLink)
            }
        }
    }
    Text(annotated,
        color = colors.text,
        fontSize = (baseSize * fontScale).sp,
        lineHeight = (baseSize * 1.4f * fontScale).sp,
        textAlign = textAlign)
}

private fun AnnotatedString.Builder.appendInline(
    nodes: List<MdInline>, colors: MarkdownColors,
    fontScale: Float, baseSize: Float,
    onOpenLink: ((String) -> Unit)?
) {
    for (node in nodes) when (node) {
        is MdText -> append(node.text)
        is MdCodeSpan -> withStyle(SpanStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = ((baseSize - 1.5f) * fontScale).sp,
            background = colors.codeSpanBg,
            color = if (colors.text == Ink) Color(0xFF1D5C8F)
                else colors.text)) { append(node.text) }
        is MdBold -> withStyle(SpanStyle(
            fontWeight = FontWeight.Bold)) {
            appendInline(node.children, colors, fontScale,
                baseSize, onOpenLink)
        }
        is MdItalic -> withStyle(SpanStyle(
            fontStyle = FontStyle.Italic)) {
            appendInline(node.children, colors, fontScale,
                baseSize, onOpenLink)
        }
        is MdStrike -> withStyle(SpanStyle(
            textDecoration = TextDecoration.LineThrough,
            color = colors.muted)) {
            appendInline(node.children, colors, fontScale,
                baseSize, onOpenLink)
        }
        is MdLink -> {
            if (node.url.isEmpty() || onOpenLink == null) {
                // 地址没写完/不安全/没接打开回调：只显示文字
                withStyle(SpanStyle(color = colors.link)) {
                    appendInline(node.children, colors, fontScale,
                        baseSize, onOpenLink)
                }
            } else {
                val url = node.url
                withLink(LinkAnnotation.Clickable(
                    tag = url,
                    styles = TextLinkStyles(style = SpanStyle(
                        color = colors.link,
                        textDecoration = TextDecoration.Underline))
                ) { onOpenLink(url) }) {
                    appendInline(node.children, colors, fontScale,
                        baseSize, onOpenLink)
                }
            }
        }
    }
}
