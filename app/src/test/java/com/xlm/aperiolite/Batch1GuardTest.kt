package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.ExecutedLedger
import com.xlm.aperiolite.core.HealthProbe
import com.xlm.aperiolite.core.ReceiptStage
import com.xlm.aperiolite.core.RelayPollSchedule
import com.xlm.aperiolite.core.ToolProgress
import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.ModelDegradeChain
import com.xlm.aperiolite.data.compactToolHistory
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolCandidateSelector
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.ToolRiskLevel
import com.xlm.aperiolite.tools.ToolRiskLevels
import com.xlm.aperiolite.tools.ToolTier
import com.xlm.aperiolite.tools.ToolTiers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第九节第一批 8 项 + 直通加速纯逻辑单测（真机验收另算，未做）。 */
class Batch1GuardTest {

    private fun fakeTool(nameEn: String, risk: Risk = Risk.SAFE,
                         desc: String = ""): Tool = object : Tool {
        override val name = nameEn
        override val nameEn = nameEn
        override val description = desc
        override val paramsSchema = "{}"
        override val risk = risk
        override fun match(text: String) = false
        override fun describe(text: String) = nameEn
        override fun run(ctx: Context, text: String) =
            ToolResult(true, nameEn)
    }

    @Test fun selectorRanksButNeverNarrows() {
        // 删限制：只排序不筛选，模型能看到全部可用工具
        val tools = (1..20).map {
            fakeTool("tool_$it", desc = "无关功能$it")
        } + fakeTool("web_search", desc = "联网搜索网页新闻")
        val sel = ToolCandidateSelector.select(
            "帮我联网搜索今天的新闻", tools, 8)
        assertFalse(sel.narrowed)
        assertEquals(tools.size, sel.tools.size)
        assertTrue(sel.tools.any { it.nameEn == "web_search" })
    }

    @Test fun selectorKeepsFullWhenUnsure() {
        val tools = (1..20).map { fakeTool("tool_$it", desc = "功能$it") }
        val sel = ToolCandidateSelector.select("嗯", tools, 8)
        assertFalse(sel.narrowed)
        assertEquals(tools.size, sel.tools.size)
    }

    @Test fun selectorFiltersBlock() {
        val tools = listOf(
            fakeTool("web_search", desc = "联网搜索新闻"),
            fakeTool("evil", Risk.BLOCK, "联网搜索新闻")) +
            (1..15).map { fakeTool("tool_$it", desc = "别的$it") }
        val sel = ToolCandidateSelector.select(
            "联网搜索新闻", tools, 8)
        assertTrue(sel.tools.none { it.nameEn == "evil" })
    }

    @Test fun tiersAndRiskLevels() {
        assertEquals(ToolTier.L0, ToolTiers.tierOf("web_search"))
        assertEquals(ToolTier.L2, ToolTiers.tierOf("pc_click"))
        assertEquals(ToolTier.L1, ToolTiers.tierOf("some_tool"))
        assertEquals(ToolRiskLevel.READ,
            ToolRiskLevels.levelOf(fakeTool("battery")))
        assertEquals(ToolRiskLevel.UI_NAV,
            ToolRiskLevels.levelOf(fakeTool("open_app", Risk.CONFIRM)))
        assertEquals(ToolRiskLevel.MUTATE,
            ToolRiskLevels.levelOf(fakeTool("delete_files", Risk.CONFIRM)))
        assertEquals(ToolRiskLevel.DANGER,
            ToolRiskLevels.levelOf(fakeTool("terminal", Risk.CONFIRM)))
        assertEquals(ToolRiskLevel.DANGER,
            ToolRiskLevels.levelOf(fakeTool("x", Risk.BLOCK)))
    }

    @Test fun selectorScoreWithPrecomputedGramsMatches() {
        // userGrams 外提后打分结果与逐工具分词版完全一致
        val tool = fakeTool("web_search", desc = "联网搜索网页新闻")
        val userText = "帮我联网搜索今天的新闻"
        assertEquals(
            ToolCandidateSelector.score(userText, tool),
            ToolCandidateSelector.score(
                ToolCandidateSelector.grams(userText), tool))
    }

    @Test fun healthSnapshotLogic() {
        val ok = HealthProbe.snapshotOf(true, true, false, true, true)
        assertTrue(ok.channelReady)
        assertEquals("", ok.recoveryHint())
        // 没启动却报授权 = 不算数
        val fake = HealthProbe.snapshotOf(false, true, false, true, true)
        assertFalse(fake.channelReady)
        assertTrue(fake.recoveryHint().isNotEmpty())
        assertTrue(HealthProbe.needsChannel("screen"))
        assertFalse(HealthProbe.needsChannel("battery"))
    }

    @Test fun operationChannelHealthGateOnlyBlocksDependentTools() {
        val unavailable = HealthProbe.snapshotOf(
            shizukuPing = false, shizukuAuthorized = false,
            accessibilityAlive = false, micGranted = false,
            networkOnline = false)
        assertTrue(HealthProbe.unavailableReason("screen", unavailable)
            ?.isNotBlank() == true)
        assertEquals(null, HealthProbe.unavailableReason("battery", unavailable))

        val ready = HealthProbe.snapshotOf(
            shizukuPing = true, shizukuAuthorized = true,
            accessibilityAlive = false, micGranted = false,
            networkOnline = true)
        assertEquals(null, HealthProbe.unavailableReason("screen", ready))
    }

    @Test fun progressThrottleKeepsTerminal() {
        val token = 424242L
        assertTrue(ToolProgress.shouldPass(token, "正在执行", 1000))
        assertFalse(ToolProgress.shouldPass(token, "还在执行", 1100))
        assertTrue(ToolProgress.shouldPass(token, "执行完成", 1150))
        assertTrue(ToolProgress.shouldPass(token, "下一步", 1400))
    }

    @Test fun modelCapsLabels() {
        assertEquals(0, ModelCapabilities(
            tools = ModelCapabilities.NO).effectiveMaxTools())
        // 默认64/heavy96/widen128；弱模型按能力保守放宽
        assertEquals(64, ModelCapabilities(
            tools = ModelCapabilities.YES).effectiveMaxTools())
        assertEquals(64, ModelCapabilities(
            tools = ModelCapabilities.UNKNOWN).effectiveMaxTools())
        assertEquals(24, ModelCapabilities(
            tools = ModelCapabilities.PARTIAL).effectiveMaxTools())
        assertEquals(96, ModelCapabilities(
            tools = ModelCapabilities.YES)
            .effectiveMaxTools(heavy = true))
        assertEquals(128, ModelCapabilities(
            tools = ModelCapabilities.YES)
            .effectiveMaxTools(widen = true))
        assertEquals(128, ModelCapabilities(
            tools = ModelCapabilities.YES, maxTools = 128)
            .effectiveMaxTools())
        // 实测真上限 heavy/widen 也不突破
        assertEquals(5, ModelCapabilities(
            tools = ModelCapabilities.YES, maxTools = 5)
            .effectiveMaxTools(heavy = true, widen = true))
        assertEquals(5, ModelCapabilities(
            tools = ModelCapabilities.YES, maxTools = 5)
            .effectiveMaxTools())
        val round = ModelCapabilities.decode(ModelCapabilities(
            tools = ModelCapabilities.YES, maxTools = 7,
            timeoutMs = 60_000).encode())
        assertEquals(7, round.maxTools)
        assertEquals(60_000L, round.timeoutMs)
    }

    @Test fun shortlistHonorsMeasuredOneAndTwoToolBudgets() {
        val tools = (1..20).map {
            fakeTool("tool_$it", desc = "通用工具功能$it")
        }
        val one = com.xlm.aperiolite.core.ModelShortlist.pick(
            "帮我处理一个任务", tools, pickLimit = 1)
        val two = com.xlm.aperiolite.core.ModelShortlist.pick(
            "帮我处理一个任务", tools, pickLimit = 2)
        assertTrue("实测上限为 1 时不得多给", one.tools.size <= 1)
        assertTrue("实测上限为 2 时不得多给", two.tools.size <= 2)
        assertEquals(1, one.tools.size)
        assertEquals(2, two.tools.size)
    }

    @Test fun autoRouterHonorsMeasuredToolBudget() {
        assertEquals(1, com.xlm.aperiolite.core.AutoToolRouter
            .candidateBudget(ModelCapabilities(
                tools = ModelCapabilities.YES, maxTools = 1)))
        assertEquals(2, com.xlm.aperiolite.core.AutoToolRouter
            .candidateBudget(ModelCapabilities(
                tools = ModelCapabilities.YES, maxTools = 2)))
        assertEquals(64, com.xlm.aperiolite.core.AutoToolRouter
            .candidateBudget(ModelCapabilities(
                tools = ModelCapabilities.YES)))
        assertEquals(128, com.xlm.aperiolite.core.AutoToolRouter
            .candidateBudget(ModelCapabilities(
                tools = ModelCapabilities.YES, maxTools = 128)))
        assertEquals(0, com.xlm.aperiolite.core.AutoToolRouter
            .candidateBudget(ModelCapabilities(
                tools = ModelCapabilities.NO, maxTools = 8)))
    }

    @Test fun degradeChain() {
        assertEquals(ModelDegradeChain.Stage.PLAIN_CHAT,
            ModelDegradeChain.next(
                ModelDegradeChain.Stage.FULL_TOOLS,
                ModelDegradeChain.Failure.TOOLS_UNSUPPORTED))
        assertEquals(ModelDegradeChain.Stage.COMPACT_TOOLS,
            ModelDegradeChain.next(
                ModelDegradeChain.Stage.FULL_TOOLS,
                ModelDegradeChain.Failure.RATE_LIMIT))
        assertEquals(ModelDegradeChain.Stage.PLAIN_CHAT,
            ModelDegradeChain.next(
                ModelDegradeChain.Stage.COMPACT_TOOLS,
                ModelDegradeChain.Failure.BAD_JSON))
        assertEquals(ModelDegradeChain.Stage.GIVE_UP,
            ModelDegradeChain.next(
                ModelDegradeChain.Stage.PLAIN_CHAT,
                ModelDegradeChain.Failure.TIMEOUT))
        assertEquals(ModelDegradeChain.Failure.RATE_LIMIT,
            ModelDegradeChain.classify(429, ""))
        assertEquals(0, ModelDegradeChain.toolLimit(
            ModelDegradeChain.Stage.PLAIN_CHAT,
            ModelCapabilities(tools = ModelCapabilities.YES)))
    }

    @Test fun compactToolHistoryFoldsOnlyToolOutput() {
        val chat = "今天天气不错\n".repeat(50)
        assertEquals(chat, compactToolHistory(chat))
        val toolOut = "1. 「搜索」结果\n" +
            "at com.example.Foo.bar(Foo.kt:1)\n" + "长".repeat(2000)
        val folded = compactToolHistory(toolOut)
        assertTrue(folded.length < toolOut.length)
        assertFalse(folded.contains("at com.example"))
    }

    @Test fun relayPollSchedule() {
        // 双档自适应：待执行 1 秒；热档（前台/指令后 5 分钟内）1 秒
        assertEquals(1_000L, RelayPollSchedule.nextDelayMs(
            true, false, 999_999, 9, 0))
        assertEquals(1_000L, RelayPollSchedule.nextDelayMs(
            false, true, 999_999, 9, 0))
        assertEquals(1_000L, RelayPollSchedule.nextDelayMs(
            false, false, 5_000, 9, 0))
        assertEquals(1_000L, RelayPollSchedule.nextDelayMs(
            false, false, 299_999, 9, 0))
        // 冷档：超过 5 分钟没动静 15→30 秒封顶
        assertEquals(15_000L, RelayPollSchedule.nextDelayMs(
            false, false, 300_000, 0, 0))
        assertEquals(30_000L, RelayPollSchedule.nextDelayMs(
            false, false, 999_999, 99, 0))
        // 断线指数退避封顶 60 秒
        assertEquals(2_000L, RelayPollSchedule.nextDelayMs(
            true, true, 0, 0, 1))
        assertEquals(60_000L, RelayPollSchedule.nextDelayMs(
            true, true, 0, 0, 99))
    }

    @Test fun executedLedgerAndReceiptVerify() {
        var ids = listOf<String>()
        ids = ExecutedLedger.add(ids, "a")
        ids = ExecutedLedger.add(ids, "a")
        assertEquals(1, ids.size)
        assertTrue(ExecutedLedger.contains(ids, "a"))
        assertFalse(ExecutedLedger.contains(ids, "b"))
        repeat(250) { ids = ExecutedLedger.add(ids, "id$it") }
        assertEquals(ExecutedLedger.MAX, ids.size)
        assertTrue(ReceiptStage.verify("已执行", 2, "已执行", 2))
        assertFalse(ReceiptStage.verify("已执行", 2, "已收到", 2))
        assertFalse(ReceiptStage.verify("已执行", 2, "已执行", 1))
    }
}
