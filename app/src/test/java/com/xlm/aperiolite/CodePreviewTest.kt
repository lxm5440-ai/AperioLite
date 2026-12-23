package com.xlm.aperiolite

import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.ModelShortlist
import com.xlm.aperiolite.core.ResultAudience
import com.xlm.aperiolite.tools.CodePreviewLogic
import com.xlm.aperiolite.tools.CodePreviewTool
import com.xlm.aperiolite.tools.ToolQueueItem
import com.xlm.aperiolite.tools.modelMetaMisuse
import com.xlm.aperiolite.tools.toolQueueItemsFromCalls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 代码预览（2026-12-23 真机：虚拟屏跑个烟花代码被模型
 * 乱调写文件空参+当前屏幕，内部过程整屏上屏）。
 * 意图直达、本地模板、乱调拦截、过程不上屏全固化。
 */
class CodePreviewTest {

    @Test
    fun fireworksRequestDirect() {
        // 真机原句
        assertTrue(CodePreviewLogic.isRequest("虚拟屏跑个烟花代码"))
        assertEquals("fireworks",
            CodePreviewLogic.effectOf("虚拟屏跑个烟花代码"))
        assertTrue(CodePreviewLogic.isRequest("跑个烟花代码"))
        assertTrue(CodePreviewLogic.isRequest("帮我写个雪花动画"))
        assertTrue(CodePreviewLogic.isRequest("预览屏来个星空效果"))
        assertTrue(CodePreviewLogic.isRequest("运行这段代码"))
        assertTrue(CodePreviewLogic.isRequest("烟花代码"))
        assertTrue(CodePreviewLogic.isRequest("能不能跑个爱心动画"))
        // 工具不干扰模型：不直达抢答，只进相关短名单
        // 供模型按需调用，用不用模型决定
        val tools = listOf(CodePreviewTool())
        assertEquals(null,
            DirectRouter.route("虚拟屏跑个烟花代码", tools))
        assertTrue(ModelShortlist.pick(
            "虚拟屏跑个烟花代码", tools).tools
            .any { it.nameEn == "code_preview" })
    }

    @Test
    fun notRequestShapes() {
        // 问概念/讨论/否定不直达
        assertFalse(CodePreviewLogic.isRequest("烟花代码怎么写"))
        assertFalse(CodePreviewLogic.isRequest("写代码能赚钱吗"))
        assertFalse(CodePreviewLogic.isRequest("不要跑烟花代码"))
        assertFalse(CodePreviewLogic.isRequest("帮我写代码"))
        assertFalse(CodePreviewLogic.isRequest("打开虚拟屏"))
        assertFalse(CodePreviewLogic.isRequest("虚拟屏"))
        assertFalse(CodePreviewLogic.isRequest("今天天气怎么样"))
        assertFalse(CodePreviewLogic.isRequest(""))
    }

    @Test
    fun templatesReal() {
        for ((effect, _) in CodePreviewLogic.EFFECTS) {
            val html = CodePreviewLogic.templateHtml(effect)
            assertTrue(effect, html.contains("<canvas"))
            assertTrue(effect, html.contains("requestAnimationFrame"))
            assertTrue(effect, html.contains("KIND='$effect'"))
            // 无外部资源，离线真跑
            assertFalse(effect, html.contains("http://"))
            assertFalse(effect, html.contains("https://"))
        }
        val plan = CodePreviewLogic.plan("虚拟屏跑个烟花代码")
        assertEquals("烟花", plan.title)
        assertTrue(plan.html.contains("boom"))
    }

    @Test
    fun pastedCodeRuns() {
        val html = "<html><body><canvas id=\"c\"></canvas>" +
            "<script>var x=1;</script></body></html>"
        assertTrue(CodePreviewLogic.isRequest("跑一下这段 $html"))
        assertEquals("custom",
            CodePreviewLogic.plan("预览 $html").effect)
        val js = "```js\nconst c=document.createElement" +
            "('canvas');function draw(){requestAnimationFrame" +
            "(draw)}draw();\n```\n跑一下"
        assertTrue(CodePreviewLogic.isRequest(js))
        assertTrue(CodePreviewLogic.plan(js).html
            .contains("createElement"))
    }

    @Test
    fun irrelevantCallsBlocked() {
        val u = "虚拟屏跑个烟花代码"
        // 真机乱调两件全拦
        assertTrue(CodePreviewLogic.isIrrelevantCall(
            "write_file", "{\"text\":\"虚拟屏跑个烟花代码\"}", u))
        assertTrue(CodePreviewLogic.isIrrelevantCall(
            "screen", "{\"text\":\"读当前屏幕\"}", u))
        assertTrue(modelMetaMisuse("write_file", "{}", u))
        assertTrue(modelMetaMisuse("screen", "{}", u))
        // 代码预览本身放行
        assertFalse(CodePreviewLogic.isIrrelevantCall(
            "code_preview", "{\"text\":\"$u\"}", u))
        // 写文件空参/整句当文件名同类拦，真写文件放行
        assertTrue(CodePreviewLogic.isIrrelevantCall(
            "write_file", "{}", "清除手机垃圾"))
        assertFalse(CodePreviewLogic.isIrrelevantCall(
            "write_file",
            "{\"text\":\"写文件 备忘.txt：明天开会\"}",
            "写文件 备忘.txt：明天开会"))
        // 没提屏幕读屏拦，真读屏放行
        assertTrue(CodePreviewLogic.isIrrelevantCall(
            "screen", "{}", "查一下电量"))
        assertFalse(CodePreviewLogic.isIrrelevantCall(
            "screen", "{}", "当前屏幕有什么"))
        assertFalse(CodePreviewLogic.isIrrelevantCall(
            "screen", "{}", "打开虚拟屏"))
        // 模型决定用不用：其余工具不拦，不干扰发挥
        assertFalse(CodePreviewLogic.isIrrelevantCall(
            "system_status", "{}", "虚拟屏跑个烟花代码，顺便查电量"))
        assertFalse(CodePreviewLogic.isIrrelevantCall(
            "web_search", "{}", "虚拟屏跑个烟花代码"))
    }

    @Test
    fun queueSubstitutesPreview() {
        // 模型乱调两件，队列只留一件代码预览真办原任务
        val items = toolQueueItemsFromCalls(
            listOf(CodePreviewTool()),
            listOf("write_file" to "{\"text\":\"虚拟屏跑个烟花代码\"}",
                "screen" to "{\"text\":\"读当前屏幕\"}"),
            "虚拟屏跑个烟花代码")
        assertEquals(1, items.size)
        val run = items[0] as ToolQueueItem.Run
        assertEquals("code_preview", run.tool.nameEn)
        assertEquals("虚拟屏跑个烟花代码", run.arg)
    }

    @Test
    fun internalProcessStripped() {
        val raw = "1. 「写文件」失败：这样说\n" +
            "过程共 9 步 · 用时 9.8秒\n" +
            "工具进度 1/2\n" +
            "✓ 2. 08:15:38 调用模型（deepseek）生成回复\n" +
            "耗时 9.5秒\n" +
            "模型决定调用 2 个工具：write_file、screen\n" +
            "（1/2）正在调用工具「当前屏幕」\n" +
            "工具执行完：成功 1 件，失败 1 件\n" +
            "已打开代码预览：烟花（点画面放一朵烟花，返回键关闭）"
        val shown = CodePreviewLogic.stripInternalProcess(raw)
        assertTrue(shown.contains("已打开代码预览：烟花"))
        assertFalse(shown.contains("过程共"))
        assertFalse(shown.contains("工具进度"))
        assertFalse(shown.contains("调用模型"))
        assertFalse(shown.contains("耗时"))
        assertFalse(shown.contains("模型决定调用"))
        assertFalse(shown.contains("工具执行完"))
        // 结果汇总上屏口径同剥
        assertFalse(ResultAudience.forScreen(raw)
            .contains("过程共"))
        // 正常结果不误伤
        assertEquals("电量 97%，可用存储约 40GB",
            CodePreviewLogic.stripInternalProcess(
                "电量 97%，可用存储约 40GB"))
    }
}
