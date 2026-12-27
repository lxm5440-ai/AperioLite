package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.DeviceStateSummary
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.tools.ExternalTaint
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.TOOL_FALLBACK_PRINCIPLE
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolQueueItem
import com.xlm.aperiolite.tools.ToolPipeline
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.formatToolQueueResults
import com.xlm.aperiolite.tools.runToolQueueSequential
import com.xlm.aperiolite.tools.parseModelCall
import com.xlm.aperiolite.tools.planToolQueueFallback
import com.xlm.aperiolite.tools.stripToolQueueFallback
import com.xlm.aperiolite.tools.toolQueueItemsFromCalls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 去规则化瘦身之二：找不到工具/元工具误调救不回/纯闲聊
 * 硬找工具一律退回模型自然答，不上屏「没有能办它的工具」；
 * 已知工具参数问题、禁止操作保持硬拦明说不回退。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ToolFallbackToModelTest {

    // ExternalTaint/Stop 是进程单例：意图/批准/取消/熔断残留会串类
    @Before fun clearSingletonsBefore() { ExternalTaint.clear(); Stop.reset() }
    @After fun clearSingletonsAfter() { ExternalTaint.clear(); Stop.reset() }

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        override val risk: Risk = Risk.SAFE,
        override val description: String = "说明",
        override val paramsSchema: String =
            """{"type":"object","properties":{"text":{"type":"string"}}}"""
    ) : Tool {
        override fun match(text: String): Boolean = false
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            ToolResult(true, "ok")
    }

    private val capability = FakeTool("能力清单", "capability_list")
    private val openApp = FakeTool("打开应用", "open_app")
    private val scrollTool = FakeTool("滚动", "browser_scroll",
        paramsSchema = """{"type":"object","properties":""" +
            """{"direction":{"type":"string",""" +
            """"enum":["down","up","top","bottom"]},""" +
            """"amount":{"type":"integer","default":300}},""" +
            """"required":["direction"]}""")
    private val blockedTool = FakeTool("禁止的事", "blocked_thing",
        risk = Risk.BLOCK)

    private fun singleFailed(items: List<ToolQueueItem>):
        ToolQueueItem.Failed {
        assertEquals(1, items.size)
        return items.single() as ToolQueueItem.Failed
    }

    @Test fun identicalCallsInOneModelBatchExecuteOnlyOnce() {
        val same = """{"direction":"down","amount":300}"""
        val items = toolQueueItemsFromCalls(
            listOf(scrollTool),
            listOf(
                "browser_scroll" to same,
                "browser_scroll" to same
            ),
            "向下滚动页面")
        assertEquals(1, items.size)
        assertTrue(items.single() is ToolQueueItem.Run)

        // 参数或工具不同不是重复，必须保留。
        val different = toolQueueItemsFromCalls(
            listOf(scrollTool),
            listOf(
                "browser_scroll" to """{"direction":"down"}""",
                "browser_scroll" to """{"direction":"up"}"""
            ),
            "先向下再向上滚动")
        assertEquals(2, different.size)
    }

    @Test fun unknownToolFallsBackToModel() {
        val items = toolQueueItemsFromCalls(
            listOf(capability, openApp),
            listOf("set_light_scene" to """{"text":"紫色呼吸"}"""),
            "帮我把阳台的灯调成紫色呼吸模式")
        val failed = singleFailed(items)
        assertTrue(failed.fallbackToModel)
        assertFalse(failed.text.contains("没有能办"))
        assertFalse(failed.text.contains("没找到能办"))
        val plan = planToolQueueFallback(items)
        assertTrue(plan.allFallback)
        assertTrue(plan.executable.isEmpty())
        assertTrue(plan.observation.contains("不要报工具名"))
        assertFalse(plan.observation.contains("set_light_scene"))
    }

    @Test fun metaMisuseWithoutDirectRescueFallsBack() {
        // 任务句被调成能力清单，直达也没有真工具救回
        val items = toolQueueItemsFromCalls(
            listOf(capability, openApp),
            listOf("capability_list" to "{}"),
            "帮我把阳台的灯调成紫色呼吸模式")
        val failed = singleFailed(items)
        assertTrue(failed.fallbackToModel)
        assertTrue(planToolQueueFallback(items).allFallback)
    }

    @Test fun pureChatHardToolSearchFallsBack() {
        val items = toolQueueItemsFromCalls(
            listOf(capability, openApp),
            listOf("whatever_tool" to "{}"),
            "搞鸡毛")
        val failed = singleFailed(items)
        assertTrue(failed.fallbackToModel)
        // 纯闲聊硬分类已删（闲聊照挂工具、模型自己决定
        // 用不用）：编造工具名仍退回模型自然答，观察
        // 只说没有对应工具，不再给这句贴闲聊标签
        assertTrue(failed.modelObservation
            .contains("没有对应可执行的工具"))
        assertFalse(failed.text.contains("听到了"))
    }

    @Test fun knownToolArgProblemDoesNotFallBack() {
        val items = toolQueueItemsFromCalls(
            listOf(scrollTool),
            listOf("browser_scroll" to """{"direction":"斜着"}"""),
            "滚一下")
        val failed = singleFailed(items)
        assertFalse(failed.fallbackToModel)
        // 参数精准重试的路保留
        assertTrue(failed.argRetryHint.contains("direction"))
        assertFalse(planToolQueueFallback(items).allFallback)
    }

    @Test fun blockedToolDoesNotFallBack() {
        val items = toolQueueItemsFromCalls(
            listOf(blockedTool),
            listOf("blocked_thing" to """{"text":"做这件禁止的事"}"""),
            "做这件禁止的事")
        val failed = singleFailed(items)
        assertFalse(failed.fallbackToModel)
        assertTrue(failed.text.contains("禁止操作"))
        // 同类：禁止工具带空参也不能落到缺参只问一点/
        // 改参重试，仍硬说禁止操作、不回退模型
        val emptyArgs = singleFailed(toolQueueItemsFromCalls(
            listOf(blockedTool),
            listOf("blocked_thing" to "{}"),
            "做这件禁止的事"))
        assertFalse(emptyArgs.fallbackToModel)
        assertTrue(emptyArgs.text.contains("禁止操作"))
        assertTrue(emptyArgs.argRetryHint.isEmpty())
        // 同类入口（直控 ApCommand 也走 parseModelCall）：
        // 禁止级先定性，空参/坏参/原话带「禁止」都不许
        // 变成参数重试或不认识
        for (args in listOf("{}", "不是JSON",
            """{"text":"做这件禁止的事"}""")) {
            val parsed = parseModelCall(listOf(blockedTool),
                "blocked_thing", args, "做这件禁止的事")
            assertNull(parsed.tool)
            assertEquals("blocked_thing",
                parsed.blockedTool?.nameEn)
            assertFalse(parsed.argFailed)
            assertTrue(parsed.retryHint.isEmpty())
        }
        // 用户真问能力清单时模型乱选禁止工具：改走真清单
        // 救回，不执行禁止工具，也不误报禁止操作
        val rerouted = parseModelCall(
            listOf(capability, blockedTool), "blocked_thing",
            "{}", "你有什么工具")
        assertEquals("capability_list", rerouted.tool?.nameEn)
        assertNull(rerouted.blockedTool)
        val queueRerouted = toolQueueItemsFromCalls(
            listOf(capability, blockedTool),
            listOf("blocked_thing" to "{}"), "你有什么工具")
        assertEquals(1, queueRerouted.size)
        assertEquals("capability_list",
            (queueRerouted.single() as ToolQueueItem.Run)
                .tool.nameEn)
    }

    @Test fun mixedPlanStripsOnlyFallback() {
        val items = toolQueueItemsFromCalls(
            listOf(scrollTool),
            listOf(
                "browser_scroll" to """{"direction":"down"}""",
                "set_light_scene" to """{"text":"紫色呼吸"}"""),
            "向下滚一下，再把阳台的灯调成紫色呼吸模式")
        val plan = planToolQueueFallback(items)
        assertFalse(plan.allFallback)
        assertEquals(1, plan.fallback.size)
        assertEquals(1, plan.executable.size)
        assertTrue(plan.executable.single() is ToolQueueItem.Run)
        assertEquals(plan.executable, stripToolQueueFallback(items))
        assertTrue(plan.observation.contains(TOOL_FALLBACK_PRINCIPLE))
    }

    @Test fun helperDefaultsAndEmptyPlan() {
        // 旧构造默认不回退（兼容存量 Failed 构造点）
        val hard = ToolQueueItem.Failed("某工具", "真失败明说")
        assertFalse(hard.fallbackToModel)
        val plan = planToolQueueFallback(listOf(hard))
        assertFalse(plan.allFallback)
        assertEquals(listOf(hard), plan.executable)
        assertEquals("", plan.observation)
        val empty = planToolQueueFallback(emptyList())
        assertFalse(empty.allFallback)
        assertTrue(empty.executable.isEmpty())
        assertEquals("", empty.observation)
    }

    @Test fun emptyResultsFormatToNothingOnScreen() {
        // 全部回退滤空后汇总为空，不拼「没有工具结果」上屏
        assertEquals("", formatToolQueueResults(emptyList()))
        assertEquals("", formatToolQueueResults(
            emptyList(), forModel = true))
    }

    // ---- 硬闸门不回退：否定/付款碰未知工具 ----

    @Test fun negatedUnknownToolDoesNotFallBack() {
        // 用户明说不要，模型编造删除工具：硬拦明说，
        // 不退回模型自然答（同类漏网：以前只有已知工具拦）
        val failed = singleFailed(toolQueueItemsFromCalls(
            listOf(capability, openApp),
            listOf("delete_thing" to """{"text":"删除全部"}"""),
            "不要删除文件"))
        assertFalse(failed.fallbackToModel)
        assertTrue(failed.text.contains("不做了"))
        // 元工具误调碰否定同理
        val meta = singleFailed(toolQueueItemsFromCalls(
            listOf(capability, openApp),
            listOf("capability_list" to "{}"),
            "不要列出全部工具"))
        assertFalse(meta.fallbackToModel)
    }

    @Test fun questionUnknownToolFallsBackToModel() {
        // 纯疑问+编造工具：没真工具可执行，退回模型
        // 自然答（模型为主），不硬拦教换说法；已知动作
        // 工具的疑问闸门仍硬拦（见 EntryFollowUpTest）
        val failed = singleFailed(toolQueueItemsFromCalls(
            listOf(capability, openApp),
            listOf("open_thing" to """{"text":"打开微信"}"""),
            "微信能打开吗"))
        assertTrue(failed.fallbackToModel)
    }

    @Test fun paymentUnknownToolDoesNotFallBack() {
        // 编造的付款入口：硬说未执行，不退回模型自然答
        // 冒充已付（付款确认不弱化）
        val failed = singleFailed(toolQueueItemsFromCalls(
            listOf(capability, openApp),
            listOf("browser_pay_now" to
                """{"text":"确认付款"}"""),
            "确认付款"))
        assertFalse(failed.fallbackToModel)
        assertTrue(failed.text.contains("未执行"))
    }

    // ---- 确认 reason 区分：注入不误报付款 ----

    @Test fun injectionConfirmReasonIsInjection() {
        val ctx = RuntimeEnvironment.getApplication()
        val delete = FakeTool("删文件", "delete_files",
            risk = Risk.CONFIRM)
        var reason = ""
        Stop.reset()
        ExternalTaint.clear()
        ExternalTaint.mark("browser_read")
        try {
            val outcome = runToolQueueSequential(ctx,
                listOf(ToolQueueItem.Run(delete, "删除全部")),
                token = Stop.token(),
                userText = "看看这个网页") { _, _, _, r ->
                reason = r
            }
            assertTrue(outcome.paused)
            assertEquals("injection", reason)
        } finally {
            ExternalTaint.clear()
            Stop.reset()
        }
    }

    @Test fun paymentConfirmReasonIsPayment() {
        val ctx = RuntimeEnvironment.getApplication()
        val browser = FakeTool("浏览器", "browser_click",
            risk = Risk.CONFIRM)
        var reason = ""
        Stop.reset()
        ExternalTaint.clear()
        try {
            val outcome = runToolQueueSequential(ctx,
                listOf(ToolQueueItem.Run(browser, "点击确认付款")),
                token = Stop.token(),
                userText = "点击确认付款") { _, _, _, r ->
                reason = r
            }
            assertTrue(outcome.paused)
            assertEquals("payment", reason)
        } finally {
            Stop.reset()
        }
    }

    @Test fun refusedSingleNotRecordedAsLastAction() {
        // 被闸门拒绝=没真执行，不记上次动作误导模型
        val ctx = RuntimeEnvironment.getApplication()
        DeviceStateSummary.clear()
        Stop.reset()
        try {
            val r = ToolPipeline.runSingle(ctx, blockedTool,
                "做这件禁止的事", Stop.token())
            assertFalse(r.ok)
            assertNull(DeviceStateSummary.snapshot())
        } finally {
            DeviceStateSummary.clear()
            Stop.reset()
        }
    }
}
