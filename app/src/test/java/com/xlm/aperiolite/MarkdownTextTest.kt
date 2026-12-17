package com.xlm.aperiolite

import com.xlm.aperiolite.ui.MarkdownBlockCache
import com.xlm.aperiolite.ui.MarkdownParser
import com.xlm.aperiolite.ui.MdAlign
import com.xlm.aperiolite.ui.MdBold
import com.xlm.aperiolite.ui.MdCode
import com.xlm.aperiolite.ui.MdCodeSpan
import com.xlm.aperiolite.ui.MdHeading
import com.xlm.aperiolite.ui.MdItalic
import com.xlm.aperiolite.ui.MdLink
import com.xlm.aperiolite.ui.MdList
import com.xlm.aperiolite.ui.MdParagraph
import com.xlm.aperiolite.ui.MdQuote
import com.xlm.aperiolite.ui.MdRule
import com.xlm.aperiolite.ui.MdStrike
import com.xlm.aperiolite.ui.MdTable
import com.xlm.aperiolite.ui.MdText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Markdown 富文本解析：块级/行内/流式未闭合/不误伤原文。 */
class MarkdownTextTest {

    private fun blocks(md: String, streaming: Boolean = false) =
        MarkdownParser.parse(md, streaming)

    private fun inline(md: String, streaming: Boolean = false) =
        MarkdownParser.parseInline(md, streaming)

    private fun plain(md: String, streaming: Boolean = false) =
        MarkdownParser.plainText(md, streaming)

    @Test fun headingLevelsAndNoSpaceChinese() {
        val b = blocks("# 一级\n\n##二级标题\n\n### 三级 ##")
        assertEquals(3, b.size)
        assertEquals(MdHeading(1, "一级", 0), b[0])
        assertEquals(2, (b[1] as MdHeading).level)
        assertEquals("二级标题", (b[1] as MdHeading).text)
        assertEquals("三级", (b[2] as MdHeading).text)
    }

    @Test fun boldItalicStrikeCodeSpan() {
        val nodes = inline("这是**重点**和*斜体*和~~删掉~~和`code**x**`")
        assertEquals("这是", (nodes[0] as MdText).text)
        assertEquals("重点",
            MarkdownParser.plainInline((nodes[1] as MdBold).children))
        assertTrue(nodes[3] is MdItalic)
        assertTrue(nodes[5] is MdStrike)
        // 代码段里的 ** 是原文，不再解析
        assertEquals("code**x**", (nodes[7] as MdCodeSpan).text)
    }

    @Test fun nestedBoldItalic() {
        val nodes = inline("**粗 *斜* 续** 与 ***又粗又斜***")
        val bold = nodes[0] as MdBold
        assertTrue(bold.children.any { it is MdItalic })
        assertEquals("粗 斜 续", MarkdownParser.plainInline(bold.children))
        val both = nodes[2] as MdBold
        assertTrue(both.children.single() is MdItalic)
        // **粗 *斜*** 星号串收尾也能配平
        assertEquals("粗 斜", plain("**粗 *斜***"))
    }

    @Test fun underscoreIntrawordAndMathNotEmphasis() {
        // 变量名/乘法不误伤
        assertEquals("a_b_c 和 3*5=15", plain("a_b_c 和 3*5=15"))
        assertEquals("重点", plain("__重点__"))
        assertEquals("斜", plain("_斜_"))
    }

    @Test fun unclosedFinalKeepsLiteralStreamingHides() {
        // 定稿没闭合按原文，不吞符号
        assertEquals("这是**重点", plain("这是**重点"))
        assertEquals("这是`code", plain("这是`code"))
        assertEquals("[注意] 说明", plain("[注意] 说明"))
        // 流式未闭合先按已生效显示，符号不露
        val nodes = inline("这是**重点", streaming = true)
        assertTrue(nodes[1] is MdBold)
        assertEquals("这是重点", plain("这是**重点", streaming = true))
        assertEquals("这是code", plain("这是`code", streaming = true))
        assertEquals("文字", plain("[文字](htt", streaming = true))
        assertEquals("文字", plain("[文字", streaming = true))
    }

    @Test fun codeFenceWithLanguageAndUnclosed() {
        val b = blocks("前言\n\n```kotlin\nval a = **1**\n```\n\n后记")
        assertEquals(3, b.size)
        val code = b[1] as MdCode
        assertEquals("kotlin", code.language)
        assertEquals("val a = **1**", code.code)
        // 流式未闭合围栏也是代码框
        val open = blocks("```python\nprint(1)", streaming = true)
        assertEquals("print(1)", (open.single() as MdCode).code)
        assertEquals("python", (open.single() as MdCode).language)
    }

    @Test fun listsOrderedUnorderedTaskNested() {
        val b = blocks("- 甲\n- 乙\n  - 乙一\n  - 乙二\n- 丙")
        val list = b.single() as MdList
        assertEquals(3, list.items.size)
        val sub = list.items[1].children.single() as MdList
        assertEquals(listOf("乙一", "乙二"),
            sub.items.map { it.text })

        val ordered = blocks("3. 三\n4. 四").single() as MdList
        assertTrue(ordered.ordered)
        assertEquals(3, ordered.start)

        val tasks = blocks("- [ ] 没做\n- [x] 做完")
            .single() as MdList
        assertEquals(false, tasks.items[0].checked)
        assertEquals(true, tasks.items[1].checked)
        assertEquals("做完", tasks.items[1].text)
    }

    @Test fun quoteAndRule() {
        val b = blocks("> 引用**粗**\n> 第二行\n\n---\n\n正文")
        assertTrue(b[0] is MdQuote)
        assertTrue(b[1] is MdRule)
        assertEquals("正文", (b[2] as MdParagraph).text)
        assertEquals("引用粗\n第二行", plain("> 引用**粗**\n> 第二行"))
    }

    @Test fun tableAlignEscapedPipeAndPadding() {
        val md = "| 名字 | 值 | 说明 |\n| :--- | ---: | :---: |\n" +
            "| 甲\\|乙 | **1** | 中 |\n| 丙 | 2 |"
        val table = blocks(md).single() as MdTable
        assertEquals(listOf("名字", "值", "说明"), table.headers)
        assertEquals(listOf(MdAlign.LEFT, MdAlign.RIGHT,
            MdAlign.CENTER), table.aligns)
        assertEquals("甲|乙", table.rows[0][0])
        assertEquals("", table.rows[1][2])
    }

    @Test fun linksSafeOnlyAndBareUrl() {
        val nodes = inline("[官网](https://example.com/a_(b)) 和 " +
            "看https://example.com/x。")
        val link = nodes[0] as MdLink
        assertEquals("https://example.com/a_(b)", link.url)
        val bare = nodes.filterIsInstance<MdLink>()[1]
        assertEquals("https://example.com/x", bare.url)
        // 危险协议不做链接、也不露括号
        val bad = inline("[点我](javascript:alert(1))")
        assertEquals("", (bad.single() as MdLink).url)
        assertEquals("点我", plain("[点我](javascript:alert(1))"))
        // 图片显示说明文字并可点开原图
        val img = inline("![示意图](https://example.com/a.png)")
            .single() as MdLink
        assertTrue(img.isImage)
        assertEquals("🖼 示意图",
            MarkdownParser.plainInline(img.children))
    }

    @Test fun escapesAndHtmlBr() {
        assertEquals("**不是粗体**", plain("\\*\\*不是粗体\\*\\*"))
        assertEquals("第一行\n第二行", plain("第一行<br>第二行"))
        // 泛型不被当 HTML 剥掉
        assertEquals("List<String>", plain("List<String>"))
    }

    @Test fun setextAndRuleAfterLongSentence() {
        val b = blocks("大标题\n===\n\n这是一句比较长的结论说明文字，后面跟分隔线。\n---\n\n下一节")
        assertEquals(1, (b[0] as MdHeading).level)
        assertTrue(b[1] is MdParagraph)
        assertTrue(b[2] is MdRule)
    }

    @Test fun streamingPendingMarkersHidden() {
        assertEquals("正文", plain("正文\n\n##", streaming = true))
        assertEquals("正文", plain("正文\n\n-", streaming = true))
        // 表格分隔行写一半先藏，写完变表格
        val half = blocks("| 甲 | 乙 |\n|---", streaming = true)
        assertTrue(half.single() is MdParagraph)
        val done = blocks("| 甲 | 乙 |\n| --- | --- |\n| 1 | 2 |",
            streaming = true)
        assertTrue(done.single() is MdTable)
    }

    @Test fun paragraphSoftBreakKept() {
        val b = blocks("第一行\n第二行\n\n新段")
        assertEquals("第一行\n第二行", (b[0] as MdParagraph).text)
        assertEquals(2, b.size)
    }

    @Test fun incrementalCacheReusesDoneBlocks() {
        val cache = MarkdownBlockCache()
        val first = cache.blocksFor("# 标题\n\n第一段。\n\n第二段写", true)
        val second = cache.blocksFor(
            "# 标题\n\n第一段。\n\n第二段写完了。\n\n- 列表", true)
        // 已完成块同一实例，Compose 可跳过重排
        assertSame(first[0], second[0])
        assertSame(first[1], second[1])
        assertEquals("第二段写完了。",
            (second[2] as MdParagraph).text)
        assertTrue(second[3] is MdList)
        // 定稿切换全文重切：未闭合标记回到原文口径
        val live = cache.blocksFor("这是**重点", true)
        assertEquals("这是重点",
            MarkdownParser.plainText("这是**重点", true))
        assertTrue(live.isNotEmpty())
        val fin = cache.blocksFor("这是**重点", false)
        assertEquals("这是**重点",
            (fin.single() as MdParagraph).text)
    }

    @Test fun pathologicalInputDoesNotHang() {
        // 满屏星号/括号不把解析拖成平方级
        val nasty = "*".repeat(5000) + "[".repeat(5000) +
            "`".repeat(999) + "a".repeat(5000)
        val start = System.nanoTime()
        blocks(nasty)
        inline(nasty, streaming = true)
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue("解析耗时 ${ms}ms", ms < 3000)
    }

    @Test fun looseListLazyContinuationAndRestartNumbers() {
        val loose = blocks("- 甲\n\n- 乙").single() as MdList
        assertEquals(listOf("甲", "乙"), loose.items.map { it.text })
        val lazy = blocks("- 第一行\n续行文字\n- 第二项")
            .single() as MdList
        assertEquals("第一行\n续行文字", lazy.items[0].text)
        // 模型常把有序列表全写 1.，渲染按 start+下标顺排
        val restart = blocks("1. 一\n1. 二\n1. 三").single() as MdList
        assertEquals(1, restart.start)
        assertEquals(3, restart.items.size)
    }

    @Test fun quoteNestedListTildeFenceIndentedCode() {
        val q = blocks("> 结论：\n> - 甲\n> - 乙").single() as MdQuote
        assertTrue(q.blocks.any { it is MdList })
        val tilde = blocks("~~~js\nlet a=1\n~~~").single() as MdCode
        assertEquals("js", tilde.language)
        val indented = blocks("说明\n\n    val x = 1\n    val y = 2")
        assertEquals("val x = 1\nval y = 2",
            (indented[1] as MdCode).code)
    }

    @Test fun linkTitleWwwMailtoDoubleBacktick() {
        val titled = inline("[官网](https://example.com \"标题\")")
            .single() as MdLink
        assertEquals("https://example.com", titled.url)
        val www = inline("去 www.example.com 看").filterIsInstance<MdLink>()
            .single()
        assertEquals("https://www.example.com", www.url)
        val mail = inline("<a@example.com>").single() as MdLink
        assertEquals("mailto:a@example.com", mail.url)
        assertEquals("a`b", plain("``a`b``"))
        assertEquals("跨\n行粗", plain("**跨\n行粗**"))
    }

    @Test fun crlfEmptyAndPlainTail() {
        assertEquals(2, blocks("# 标题\r\n\r\n正文").size)
        assertTrue(blocks("").isEmpty())
        assertTrue(blocks("  \n\n ").isEmpty())
        val long = "## 标题\n\n" + "正文。".repeat(2000) +
            "\n\n**最后结论**在这里"
        val tail = MarkdownParser.plainTail(long, false, 90)
        assertTrue(tail.endsWith("最后结论在这里"))
        assertTrue("**" !in tail && tail.length <= 90)
    }

    @Test fun streamingParagraphBecomesTableViaCache() {
        val cache = MarkdownBlockCache()
        val half = cache.blocksFor("| 甲 | 乙 |\n|---", true)
        assertTrue(half.single() is MdParagraph)
        val done = cache.blocksFor(
            "| 甲 | 乙 |\n| --- | --- |\n| 1 | 2 |", true)
        assertTrue(done.single() is MdTable)
        // 代码围栏流式长大：同一块重切、内容跟上
        val c1 = cache.blocksFor("```kotlin\nval a", true)
        val c2 = cache.blocksFor("```kotlin\nval a = 1\n```", true)
        assertEquals("val a", (c1.single() as MdCode).code)
        assertEquals("val a = 1", (c2.single() as MdCode).code)
    }
}
