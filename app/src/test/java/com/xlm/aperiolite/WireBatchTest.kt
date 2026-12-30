package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.ArgKind
import com.xlm.aperiolite.core.ArgNormalize
import com.xlm.aperiolite.core.FollowUpReply
import com.xlm.aperiolite.core.Idempotency
import com.xlm.aperiolite.core.RepeatRunGuard
import com.xlm.aperiolite.core.RouteFacts
import com.xlm.aperiolite.core.RouteKind
import com.xlm.aperiolite.core.RoutePriority
import com.xlm.aperiolite.core.TurnMaterialStore
import com.xlm.aperiolite.tools.GateDecision
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolAntiLoop
import com.xlm.aperiolite.tools.ToolQueueItem
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.formatToolQueueResults
import com.xlm.aperiolite.tools.gateDecisionWithReason
import com.xlm.aperiolite.tools.parseModelCall
import com.xlm.aperiolite.tools.receiptGate
import com.xlm.aperiolite.tools.toolQueueItemsFromCalls
import com.xlm.aperiolite.tools.toolsJson
import com.xlm.aperiolite.tools.ExternalTaint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 待接线全接单测（2026-12-22）：消歧进主模型清单、追问
 * 上游真因派生、参数归一/补齐/精准重试、幂等/回执/
 * 错误当数据、模型优先闸门、统一路由裁决。假名假数据。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WireBatchTest {

    // ExternalTaint 是进程单例（意图/批准/污染标记）：
    // 每例前后清掉，不让别的测试的真实时间意图污染本类
    @Before fun clearTaintBefore() { ExternalTaint.clear() }
    @After fun clearTaintAfter() { ExternalTaint.clear() }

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

    private fun descOf(arr: org.json.JSONArray, nameEn: String):
            String {
        for (i in 0 until arr.length()) {
            val fn = arr.getJSONObject(i)
                .getJSONObject("function")
            if (fn.getString("name") == nameEn)
                return fn.getString("description")
        }
        return ""
    }

    @Test fun disambiguationInMainModelToolsJson() {
        val longDesc = "看屏幕".repeat(100)
        val tools = listOf(
            FakeTool("看屏幕", "screen",
                description = longDesc),
            FakeTool("截屏保存", "screenshot_save"),
            FakeTool("应用操作", "app_operate"))
        // 主模型全量清单：消歧注入且原说明不截断
        val full = toolsJson(tools)
        val screenDesc = descOf(full, "screen")
        assertTrue(screenDesc.startsWith(longDesc))
        assertTrue("【消歧】" in screenDesc)
        assertTrue("不保存截图" in screenDesc)
        assertTrue("【消歧】" in descOf(full, "screenshot_save"))
        // compact 清单同样注入并封顶
        val compact = toolsJson(tools, compact = true)
        assertTrue(descOf(compact, "screen").length <= 280)
        // 单独出现不注入、不白占上下文
        val single = toolsJson(listOf(tools[0]))
        assertFalse("【消歧】" in descOf(single, "screen"))
    }

    @Test fun derivePrevTaskRealCauses() {
        val t0 = 1_700_000_000_000L
        val history = listOf(
            FollowUpReply.PrevTurn("user",
                "把张三填入口腔就诊登记", t0),
            FollowUpReply.PrevTurn("assistant",
                "【直达执行·口腔就诊登记】失败：" +
                    "卡在系统权限「无障碍」没开，未填入",
                t0 + 5_000,
                trace = "1\t工具「口腔就诊登记」" +
                    "（script_oral_register）失败"),
            FollowUpReply.PrevTurn("user", "？", t0 + 60_000),
            FollowUpReply.PrevTurn("assistant",
                "上一步卡在系统权限「无障碍」没开。",
                t0 + 65_000))
        val prev = FollowUpReply.derivePrevTask(history)!!
        assertEquals("把张三填入口腔就诊登记", prev.taskText)
        // 已追问过一轮，第二句追问 attempts=1 仍绑原任务
        assertEquals(1, prev.attempts)
        assertEquals(t0 + 65_000, prev.atMs)
        assertEquals("无障碍", prev.missingPermission)
        assertEquals("script_oral_register", prev.toolName)
        assertTrue(prev.stuckReason!!.contains("无障碍"))
        // 缺权限第二轮交模型升级（2026-12-24 模型为
        // 主），承接提示带缺权限与已追问轮数不复读
        val plan = FollowUpReply.plan("？？", prev,
            t0 + 120_000)
        assertTrue(plan is FollowUpReply.Plan.HintForModel)
        assertTrue((plan as FollowUpReply.Plan.HintForModel)
            .prompt.contains("缺权限：无障碍"))
        // 过期不强绑
        assertTrue(FollowUpReply.isStale(prev,
            t0 + FollowUpReply.STALE_AFTER_MS + 120_000))
        assertTrue(FollowUpReply.plan("？", prev,
            t0 + FollowUpReply.STALE_AFTER_MS + 120_000)
            is FollowUpReply.Plan.TreatAsNew)
        // 没失败字样不编卡点；普通提及不冒充缺权限
        assertNull(FollowUpReply.extractStuckReason("已办好"))
        assertNull(FollowUpReply
            .extractMissingPermission("通知已发送"))
    }

    @Test fun derivePrevTaskEscalatesSecondFollowUp() {
        val t0 = 1_700_000_000_000L
        val history = listOf(
            FollowUpReply.PrevTurn("user", "查一下高铁票", t0),
            FollowUpReply.PrevTurn("assistant",
                "失败：网络连不上，没查到", t0 + 1_000),
            FollowUpReply.PrevTurn("user", "不行", t0 + 2_000),
            FollowUpReply.PrevTurn("assistant",
                "失败：网络连不上，没查到", t0 + 3_000))
        val prev = FollowUpReply.derivePrevTask(history)!!
        assertEquals(1, prev.attempts)
        val plan = FollowUpReply.plan("还是不行啊", prev,
            t0 + 4_000)
        assertTrue(plan is FollowUpReply.Plan.HintForModel)
        val prompt = (plan as FollowUpReply.Plan.HintForModel)
            .prompt
        assertTrue(prompt.contains("完全不同"))
        assertTrue(prompt.contains("已追问1轮"))
    }

    private val scrollTool = FakeTool("滚动", "browser_scroll",
        paramsSchema = """{"type":"object","properties":""" +
            """{"direction":{"type":"string",""" +
            """"enum":["down","up","top","bottom"]},""" +
            """"amount":{"type":"integer","default":300}},""" +
            """"required":["direction"]}""")

    @Test fun specsFromSchemaAndNormalizeWired() {
        val specs = ArgNormalize.specsFromSchema(
            scrollTool.paramsSchema)
        val direction = specs.first { it.field == "direction" }
        assertEquals(ArgKind.ENUM, direction.kind)
        assertTrue(direction.required)
        assertEquals("down", direction.synonyms["向下"])
        // 同义枚举+默认值归一进执行文本，notes 回显
        val parsed = parseModelCall(listOf(scrollTool),
            "browser_scroll", """{"direction":"向下"}""",
            "向下滚")
        assertFalse(parsed.argFailed)
        assertTrue(parsed.text.contains("down"))
        assertTrue(parsed.notes.any { "amount" in it })
    }

    @Test fun argHardIssueRetryHintAndQueueItem() {
        val parsed = parseModelCall(listOf(scrollTool),
            "browser_scroll", """{"direction":"斜着"}""",
            "滚一下")
        assertTrue(parsed.argFailed)
        assertTrue(parsed.retryHint.contains("direction"))
        assertTrue(parsed.askText.contains("没办成"))
        // 队列项带精准纠错，调用方据此重问模型一次
        val items = toolQueueItemsFromCalls(
            listOf(scrollTool),
            listOf("browser_scroll" to
                """{"direction":"斜着"}"""), "滚一下")
        val failed = items.single() as ToolQueueItem.Failed
        assertTrue(failed.argRetryHint.contains("direction"))
        assertEquals(failed.text, failed.argAskText)
    }

    @Test fun gapFillFromTurnMaterial() {
        TurnMaterialStore.clear()
        try {
            TurnMaterialStore.recordAttachedVideo(
                "content://media/video/1", now = 1_000L)
            val snap = TurnMaterialStore.snapshot(now = 2_000L)
            assertEquals("content://media/video/1",
                snap.attachedVideoPath)
            // 过期不冒充本条附带
            assertNull(TurnMaterialStore.snapshot(
                now = 1_000L +
                    TurnMaterialStore.ATTACHED_FRESH_MS + 1)
                .attachedVideoPath)
            TurnMaterialStore.recordOutput(
                "已保存到 /storage/emulated/0/Pictures/a.jpg")
            val snap2 = TurnMaterialStore.snapshot()
            assertEquals("/storage/emulated/0/Pictures/a.jpg",
                snap2.lastImagePath)
            assertEquals(snap2.lastImagePath,
                snap2.lastOutputPath)
            // 缺 videoPath 的插件调用用本条附带补并回显
            TurnMaterialStore.recordAttachedVideo(
                "content://media/video/2")
            val plugin = FakeTool("视频登记",
                "script_video_register",
                paramsSchema = """{"type":"object",""" +
                    """"properties":{"videoPath":""" +
                    """{"type":"string"},"name":""" +
                    """{"type":"string"}},""" +
                    """"required":["videoPath"]}""")
            val parsed = parseModelCall(listOf(plugin),
                "script_video_register",
                """{"name":"张三"}""", "登记这个视频")
            assertFalse(parsed.argFailed)
            assertTrue(parsed.text.contains(
                "content://media/video/2"))
            assertTrue(parsed.notes.any { "附带" in it })
        } finally {
            TurnMaterialStore.clear()
        }
    }

    @Test fun idempotencyInFlightAndJustSucceeded() {
        Idempotency.clear()
        try {
            val k1 = Idempotency.keyForText(
                "script_register", "填入  张三")
            val k2 = Idempotency.keyForText(
                "script_register", "填入 张三")
            assertEquals(k1, k2)
            assertTrue(Idempotency.tryBegin(k1, now = 1_000L))
            // 幂等拦截已删（删限制）：同一件进行中再办、
            // 刚成功再办都照办，只登记不拦；钥匙稳定性
            // 本身保留（观察/回执核对仍认得出同一件）
            assertTrue(Idempotency.tryBegin(k1, now = 2_000L))
            Idempotency.finish(k1, ok = true, now = 3_000L)
            assertTrue(Idempotency.tryBegin(k1, now = 4_000L,
                blockIfJustSucceeded = true))
            assertTrue(Idempotency.tryBegin(k1, now = 4_000L,
                blockIfJustSucceeded = false))
            Idempotency.finish(k1, ok = false, now = 5_000L)
        } finally {
            Idempotency.clear()
            RepeatRunGuard.clear()
        }
    }

    @Test fun receiptGateAndErrorAsDataHint() {
        // 录入类报成功但明说未登记：纠正为失败不假报
        val bad = receiptGate("script_register", "登记",
            ToolResult(true, "未登记，保存失败"))
        assertFalse(bad.ok)
        val pending = receiptGate("script_register", "登记",
            ToolResult(true, "等待回执中"))
        assertFalse(pending.ok)
        // 正常成功原样，不误判未确认
        val ok = receiptGate("script_register", "登记",
            ToolResult(true, "已登记，张三"))
        assertTrue(ok.ok)
        val plain = receiptGate("web_search", "搜索",
            ToolResult(true, "处理中"))
        assertTrue(plain.ok)
        // 写操作超时：错误当数据，提示先核对再重试
        val hint = ToolAntiLoop.failureHint(
            "登记超时", "script_register", "登记")
        assertTrue("timeout" in hint)
        assertTrue("先核对" in hint)
        assertTrue("声称未验证的操作已完成" in hint)
    }

    @Test fun modelFirstGateWiredInQueueGate() {
        val browser = FakeTool("浏览器", "browser_click")
        val (payGate, payReason) = gateDecisionWithReason(
            browser, "点击确认付款")
        assertEquals(GateDecision.NEED_CONFIRM, payGate)
        assertEquals("payment", payReason)
        val delete = FakeTool("删文件", "delete_files")
        // 外部内容污染期+非本人指令：注入确认
        val (injGate, injReason) = gateDecisionWithReason(
            delete, "删除全部", userText = "看看这个网页",
            tainted = true)
        assertEquals(GateDecision.NEED_CONFIRM, injGate)
        assertEquals("injection", injReason)
        // 用户本人明确删除指令直达，不设门槛
        assertEquals(GateDecision.RUN_DIRECT,
            gateDecisionWithReason(delete, "删除全部",
                userText = "删除全部文件",
                tainted = true).first)
        // 毁系统拒绝优先于付款确认
        val block = FakeTool("毁系统", "browser_click",
            risk = Risk.BLOCK)
        assertEquals(GateDecision.REFUSED,
            gateDecisionWithReason(block, "确认付款").first)
    }

    @Test fun resultAudienceInQueueFormat() {
        val results = listOf(Triple("登记", false,
            "【上一轮摘要】用户说：填入张三\n" +
                "没办成\n【失败恢复】换个办法"))
        val screen = formatToolQueueResults(results)
        assertFalse("上一轮摘要" in screen)
        assertFalse("失败恢复" in screen)
        assertTrue("没办成" in screen)
        val model = formatToolQueueResults(results,
            forModel = true)
        assertTrue("失败恢复" in model)
    }

    @Test fun routePriorityDispatchFacts() {
        // 否定句不直达，放行模型
        assertEquals(RouteKind.LET_MODEL_DECIDE,
            RoutePriority.choose(RouteFacts(
                "不要打开微信", directHitReady = true)))
        // 追问优先于直达
        assertEquals(RouteKind.FOLLOW_UP_PREV_TASK,
            RoutePriority.choose(RouteFacts(
                "？？接入app", hasPrevTask = true,
                directHitReady = true)))
        // 问能力本地总览；带宾语放行模型
        assertEquals(RouteKind.LOCAL_CATALOG,
            RoutePriority.choose(RouteFacts("你能做什么")))
        assertEquals(RouteKind.LET_MODEL_DECIDE,
            RoutePriority.choose(RouteFacts("你能做什么菜")))
        // 付款确认优先于追问/直达
        assertEquals(RouteKind.CONFIRM_FIRST,
            RoutePriority.choose(RouteFacts("？",
                hasPrevTask = true, paymentFinalTap = true,
                directHitReady = true)))
    }
}
