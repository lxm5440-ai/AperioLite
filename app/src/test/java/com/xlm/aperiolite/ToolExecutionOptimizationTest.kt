package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.CapabilityItem
import com.xlm.aperiolite.core.CapabilityScanner
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.MAX_MODEL_TOOL_RESULT_CHARS
import com.xlm.aperiolite.tools.compactResultForModel
import com.xlm.aperiolite.tools.defaultTools
import com.xlm.aperiolite.tools.normalizeToolResult
import com.xlm.aperiolite.tools.toolFromModelCall
import com.xlm.aperiolite.tools.toolQueueAllowed
import com.xlm.aperiolite.tools.toolsJson
import org.json.JSONObject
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

    @Test fun directRouterNarrowWhitelistOnly() {
        // 去规则化瘦身：不再全工具子串扫描按 SAFE 优先抢答，
        // 白名单外形状（办事）一律放行模型，哪怕工具 match 全中
        val confirm = FakeTool("确认工具", "confirm_tool", Risk.CONFIRM)
        val safe = FakeTool("安全工具", "safe_tool", Risk.SAFE)
        val block = FakeTool("禁止工具", "block_tool", Risk.BLOCK)
        assertEquals(null,
            DirectRouter.route("办事", listOf(confirm, safe, block))?.nameEn)
        assertEquals(null,
            DirectRouter.route("办事", listOf(block))?.nameEn)
        // 句首明确命令仍直达；不可用工具不挡后面的可用同名工具
        val unavailable = FakeTool("手电筒", "flashlight", Risk.SAFE,
            ready = false)
        val flash = FakeTool("手电筒", "flashlight", Risk.CONFIRM)
        assertEquals("flashlight",
            DirectRouter.route("打开手电筒",
                listOf(unavailable, flash))?.nameEn)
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
        val structuredReminder = toolFromModelCall(
            tools, "set_reminder",
            """{"hour":7,"minute":30,"day_offset":0,"repeat":"每天","label":"准备晚上的会"}""",
            "每天七点半提醒我准备晚上的会")?.second.orEmpty()
        assertTrue(structuredReminder.startsWith("\\u0001AP2_REMINDER_JSON:"))
        val reminderArgs = JSONObject(
            structuredReminder.removePrefix("\\u0001AP2_REMINDER_JSON:"))
        assertEquals(7, reminderArgs.getInt("hour"))
        assertEquals(30, reminderArgs.getInt("minute"))
        assertEquals("每天", reminderArgs.getString("repeat"))
        // 标签里的「晚上」只作为备注，不能再被 parseAlarm 改成 19:30。
        assertEquals("准备晚上的会", reminderArgs.getString("label"))
        val ticketReminder = toolFromModelCall(
            tools, "set_reminder",
            """{"hour":9,"minute":0,"day_offset":0,"label":"买明天的票"}""",
            "今天9点提醒我买明天的票")?.second.orEmpty()
        val ticketArgs = JSONObject(
            ticketReminder.removePrefix("\\u0001AP2_REMINDER_JSON:"))
        assertEquals(0, ticketArgs.getInt("day_offset"))
        assertEquals("买明天的票", ticketArgs.getString("label"))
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

    @Test fun compactForModelKeepsHeadTailAndMarker() {
        // 短文本原样，不动一个字
        assertEquals("短结果", compactResultForModel("短结果"))
        val exact = "y".repeat(MAX_MODEL_TOOL_RESULT_CHARS)
        assertEquals(exact, compactResultForModel(exact))
        // 超长：头尾都在、中间明说省略、总长不超上限
        val head = "开头结论"
        val tail = "结尾说明"
        val long = head + "x".repeat(30000) + tail
        val compacted = compactResultForModel(long)
        assertTrue(compacted.length <= MAX_MODEL_TOOL_RESULT_CHARS)
        assertTrue(compacted.startsWith(head))
        assertTrue(compacted.endsWith(tail))
        assertTrue("中间省略" in compacted)
        assertTrue(long.length.toString() in compacted)
        // 生成标记在文末：尾段保留
        val marker = "[生成图片：content://example/2]"
        val withMarker = "x".repeat(30000) + "\n" + marker
        val c2 = compactResultForModel(withMarker)
        assertTrue(c2.length <= MAX_MODEL_TOOL_RESULT_CHARS)
        assertTrue(marker in c2)
        // 生成标记落在被省略的中间：也要补回文末，不丢成品入口
        val midMarker = "x".repeat(15000) + marker +
            "y".repeat(15000)
        val c3 = compactResultForModel(midMarker)
        assertTrue(c3.length <= MAX_MODEL_TOOL_RESULT_CHARS)
        assertTrue(marker in c3)
    }

    @Test fun queueCapCountsPriorResults() {
        assertEquals(Int.MAX_VALUE, toolQueueAllowed(0))
        assertEquals(Int.MAX_VALUE, toolQueueAllowed(12))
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
