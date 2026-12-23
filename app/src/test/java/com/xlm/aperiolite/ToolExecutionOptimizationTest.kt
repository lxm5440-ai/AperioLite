package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.CapabilityItem
import com.xlm.aperiolite.core.CapabilityScanner
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.defaultTools
import com.xlm.aperiolite.tools.normalizeToolResult
import com.xlm.aperiolite.tools.toolFromModelCall
import com.xlm.aperiolite.tools.toolQueueAllowed
import com.xlm.aperiolite.tools.toolsJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 工具执行全面优化回归：路由、参数保真、结果收口、清单瘦身。 */
class ToolExecutionOptimizationTest {

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        override val risk: Risk,
        private val hit: Boolean = true,
        private val ready: Boolean = true,
        override val description: String = "说明",
        override val paramsSchema: String =
            """{"type":"object","properties":{"text":{"type":"string","description":"长说明"}}}"""
    ) : Tool {
        override fun available(): Boolean = ready
        override fun match(text: String): Boolean = hit
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            ToolResult(true, "ok")
    }

    @Test fun directRouterKeepsSafeFirstPriority() {
        val confirm = FakeTool("确认工具", "confirm_tool", Risk.CONFIRM)
        val safe = FakeTool("安全工具", "safe_tool", Risk.SAFE)
        val block = FakeTool("禁止工具", "block_tool", Risk.BLOCK)
        assertEquals("safe_tool",
            DirectRouter.route("办事", listOf(confirm, safe, block))?.nameEn)
        assertEquals("confirm_tool",
            DirectRouter.route("办事", listOf(block, confirm))?.nameEn)
        assertEquals("block_tool",
            DirectRouter.route("办事", listOf(block))?.nameEn)
        // 不可用工具不参与路由，也不挡后面的可用工具
        val unavailable = FakeTool("不可用", "unavailable", Risk.SAFE,
            ready = false)
        assertEquals("confirm_tool",
            DirectRouter.route("办事", listOf(unavailable, confirm))?.nameEn)
    }

    @Test fun toolsJsonFiltersDuplicatesAndCompacts() {
        val unavailable = FakeTool("旧工具", "same_tool", Risk.SAFE,
            ready = false)
        val available = FakeTool("新工具", "same_tool", Risk.SAFE)
        val block = FakeTool("禁止", "block_tool", Risk.BLOCK)
        val bad = FakeTool("坏参数", "bad_tool", Risk.SAFE,
            paramsSchema = "not-json")
        val full = toolsJson(listOf(unavailable, available, block, bad))
        assertEquals(1, full.length())
        assertEquals("same_tool", full.getJSONObject(0)
            .getJSONObject("function").getString("name"))
        val compact = toolsJson(listOf(available), compact = true)
        val params = compact.getJSONObject(0)
            .getJSONObject("function").getJSONObject("parameters")
        assertFalse(params.getJSONObject("properties")
            .getJSONObject("text").has("description"))
    }

    @Test fun modelCallParametersKeepMeaning() {
        val tools = defaultTools()
        // open_app 兼容 text 字段；提醒保留事项和中文重复规律
        assertEquals("打开微信", toolFromModelCall(
            tools, "open_app", """{"text":"打开微信"}""", "打开微信")?.second)
        assertEquals("每天7点30分提醒我吃药", toolFromModelCall(
            tools, "set_reminder",
            """{"hour":7,"minute":30,"repeat":"每天","label":"吃药"}""",
            "每天七点半提醒我吃药")?.second)
        // screen 的 action+target 不丢点击目标
        assertEquals("点击确定", toolFromModelCall(
            tools, "screen", """{"action":"click","target":"确定"}""",
            "点确定")?.second)
        // 双重编码 arguments 解一层
        assertEquals("打开微信", toolFromModelCall(
            tools, "open_app",
            """{"arguments":"{\"app\":\"微信\"}"}""", "打开微信")?.second)
    }

    @Test fun multilineContentToolKeepsFormat() {
        val doc = FakeTool("生成文档", "make_doc", Risk.CONFIRM)
        val hit = toolFromModelCall(listOf(doc), "make_doc",
            """{"text":"第一行\n第二行"}""", "生成文档")
        assertEquals("第一行\n第二行", hit?.second)
    }

    @Test fun blankAndLongResultsAreHonest() {
        val blank = normalizeToolResult("删文件", ToolResult(true, "  "))
        assertFalse(blank.ok)
        assertTrue("没确认办成" in blank.text)
        val marker = "[生成图片：content://example/1]"
        val long = normalizeToolResult("生成图片",
            ToolResult(true, "x".repeat(30000) + "\n" + marker))
        assertTrue(long.ok)
        assertTrue(long.text.length <= 24000)
        assertTrue(marker in long.text)
        assertTrue("结果太长" in long.text)
    }

    @Test fun queueCapCountsPriorResults() {
        assertEquals(8, toolQueueAllowed(0))
        assertEquals(5, toolQueueAllowed(3))
        assertEquals(0, toolQueueAllowed(8))
        assertEquals(0, toolQueueAllowed(12))
    }

    @Test fun capabilitySummaryDoesNotRepeatToolNames() {
        val items = (1..30).map {
            CapabilityItem("工具·工具$it", true, "说明")
        } + CapabilityItem("通道·直达", true, "可用") +
            CapabilityItem("工具·不可用", false, "当前不可用")
        val summary = CapabilityScanner.summaryForModel(items, true)
        assertTrue("可用工具 30 个" in summary)
        assertFalse("工具·工具1" in summary)
        assertTrue("通道·直达" in summary)
        assertTrue("工具·不可用" in summary)
    }
}
