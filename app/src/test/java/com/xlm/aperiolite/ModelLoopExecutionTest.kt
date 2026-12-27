package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.ArgKind
import com.xlm.aperiolite.core.ArgNormalize
import com.xlm.aperiolite.core.ArgSpec
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.tools.ExternalTaint
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolArgs
import com.xlm.aperiolite.tools.ToolLoopNext
import com.xlm.aperiolite.tools.ToolQueueItem
import com.xlm.aperiolite.tools.ToolQueueOutcome
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.ModelRole
import com.xlm.aperiolite.data.ModelRoles
import com.xlm.aperiolite.data.RoleCandidate
import com.xlm.aperiolite.tools.formatToolQueueResults
import com.xlm.aperiolite.tools.isToolLoopNoProgress
import com.xlm.aperiolite.tools.modelCallBlockReason
import com.xlm.aperiolite.tools.parseModelCall
import com.xlm.aperiolite.tools.planToolLoopFallback
import com.xlm.aperiolite.tools.planToolLoopNext
import com.xlm.aperiolite.tools.planToolQueueFallback
import com.xlm.aperiolite.tools.toolLoopSignature
import com.xlm.aperiolite.tools.toolQueueItemsFromCalls
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 模型是主、工具辅助（2026-12-24）：工具结果回模型
 * 继续下一步的纯逻辑 + 执行层放宽回归。接线在
 * MainActivity（并行批），这里只验计划/观察/放宽。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelLoopExecutionTest {

    @Before fun clearSingletonsBefore() { ExternalTaint.clear(); Stop.reset() }
    @After fun clearSingletonsAfter() { ExternalTaint.clear(); Stop.reset() }


    private class FakeTool(
        override val name: String,
        override val nameEn: String
    ) : Tool {
        override val description = "说明"
        override val paramsSchema =
            """{"type":"object","properties":{"text":{"type":"string"}}}"""
        override val risk: Risk = Risk.SAFE
        override fun match(text: String) = false
        override fun describe(text: String) = name
        override fun run(ctx: Context, text: String) =
            ToolResult(true, "ok")
    }

    @Test fun loopReturnsResultsToModelNoRoundCap() {
        val outcome = ToolQueueOutcome(listOf(
            Triple("查文件", true, "找到 a.txt"),
            Triple("删文件", false, "失败：没权限")))
        // 第 99 轮也照样回模型，不设轮数上限
        val plan = planToolLoopNext(outcome, round = 99)
        assertEquals(ToolLoopNext.RETURN_TO_MODEL, plan.next)
        assertTrue("找到 a.txt" in plan.observation)
        assertTrue("继续调用" in plan.observation)
        assertTrue("不要声称" in plan.observation)
    }

    @Test fun loopWaitsConfirmAndStops() {
        // 付款/外部发送删除暂停：等确认，不回模型绕过
        assertEquals(ToolLoopNext.WAIT_CONFIRM,
            planToolLoopNext(ToolQueueOutcome(
                emptyList(), paused = true)).next)
        // 已停止：不回模型复活旧任务
        assertEquals(ToolLoopNext.STOPPED,
            planToolLoopNext(ToolQueueOutcome(
                emptyList(), aborted = true)).next)
    }

    @Test fun questionGateFallsBackNegationHardStops() {
        val openApp = FakeTool("打开应用", "open_app")
        // 疑问不硬拦模型（2026-12-24 定死）：模型已选
        // 工具就照常真执行，讲解还是直接办由模型定，
        // 不再变回退项/罐头终局；直达防抢答另层 defer
        val q = toolQueueItemsFromCalls(listOf(openApp),
            listOf("open_app" to """{"text":"微信"}"""),
            "微信能打开吗").single() as ToolQueueItem.Run
        assertEquals("open_app", q.tool.nameEn)
        val neg = toolQueueItemsFromCalls(listOf(openApp),
            listOf("open_app" to """{"text":"微信"}"""),
            "不要打开微信").single() as ToolQueueItem.Failed
        assertFalse(neg.fallbackToModel)
    }

    @Test fun normalizeRelaxedCoercions() {
        val specs = listOf(
            ArgSpec("repeat", kind = ArgKind.ENUM,
                allowedValues = listOf("none", "daily")),
            ArgSpec("count", kind = ArgKind.INTEGER,
                min = 1.0, max = 10.0),
            ArgSpec("enabled", kind = ArgKind.BOOLEAN),
            ArgSpec("tags", kind = ArgKind.ARRAY),
            ArgSpec("title"))
        val r = ArgNormalize.normalize(JSONObject()
            .put("repeat", "daily_repeat")
            .put("count", "99个")
            .put("enabled", "on")
            .put("tags", "单值")
            .put("title", JSONObject().put("a", 1)), specs)
        assertTrue(r.issues.isEmpty())
        assertEquals("daily", r.args.optString("repeat"))
        assertEquals(10, r.args.optInt("count"))
        assertTrue(r.args.optBoolean("enabled"))
        assertEquals(1, r.args.optJSONArray("tags")!!.length())
        assertTrue("a" in r.args.optString("title"))
    }

    @Test fun typedArgsRelaxed() {
        val args = ToolArgs.of(
            "repeat" to "daily-repeat",
            "enabled" to "on",
            "names" to listOf("甲", 2, true))
        assertEquals("daily",
            args.enumValue("repeat", listOf("none", "daily")))
        assertEquals(true, args.bool("enabled"))
        assertEquals(listOf("甲", "2", "true"),
            args.textList("names"))
    }

    @Test fun githubTrendingQueriesNormalizeByPeriodAndLanguage() {
        val dailyTsA = toolLoopSignature(listOf(
            "github_trending" to "GitHub今日热门 language:typescript"))
        val dailyTsB = toolLoopSignature(listOf(
            "github_trending" to "换一批没推荐过的，语言：TypeScript"))
        val weeklyTs = toolLoopSignature(listOf(
            "github_trending" to "GitHub本周热门 language:typescript"))
        val dailyGo = toolLoopSignature(listOf(
            "github_trending" to "GitHub今日热门 language:go"))
        assertEquals(dailyTsA, dailyTsB)
        assertFalse(dailyTsA == weeklyTs)
        assertFalse(dailyTsA == dailyGo)
        assertTrue(com.xlm.aperiolite.tools.ReadOnlySuccessClosure
            .isReadOnly("github_trending", "language:typescript"))
    }

    @Test fun mixedTrendingResultsOnlyCloseTheSuccessfulLanguage() {
        val entry = com.xlm.aperiolite.tools.ToolLoopEntry.MAIN
        com.xlm.aperiolite.tools.resetToolLoopLedger(entry)
        val tsCall = "github_trending" to "language:typescript"
        val goCall = "github_trending" to "language:go"
        val tsSignature = toolLoopSignature(listOf(tsCall))
        val goSignature = toolLoopSignature(listOf(goCall))
        val batchSignature = toolLoopSignature(listOf(tsCall, goCall))
        val outcome = ToolQueueOutcome(
            results = listOf(
                Triple("GitHub热门", true, "TypeScript results"),
                Triple("GitHub热门", false, "Go query failed")),
            typedResults = listOf(
                com.xlm.aperiolite.tools.ToolOutcome.Success(
                    "TypeScript results"),
                com.xlm.aperiolite.tools.ToolOutcome.Failure(
                    "Go query failed")),
            itemSignatures = listOf(tsSignature, goSignature))
        planToolLoopNext(outcome, round = 1,
            signature = batchSignature, entry = entry)
        assertTrue(com.xlm.aperiolite.tools.toolLoopItemWarned(
            entry, tsSignature))
        assertFalse(com.xlm.aperiolite.tools.toolLoopItemWarned(
            entry, goSignature))
        com.xlm.aperiolite.tools.resetToolLoopLedger(entry)
    }

    @Test fun successfulTrendingQueryIsBlockedBeforeSecondNetworkCall() {
        val entry = com.xlm.aperiolite.tools.ToolLoopEntry.MAIN
        com.xlm.aperiolite.tools.resetToolLoopLedger(entry)
        val signature = toolLoopSignature(listOf(
            "github_trending" to "language:typescript"))
        val text = "GitHub Trending · 今日\\nowner/project"
        val outcome = ToolQueueOutcome(
            results = listOf(Triple("GitHub热门", true, text)),
            typedResults = listOf(
                com.xlm.aperiolite.tools.ToolOutcome.Success(text)),
            itemSignatures = listOf(signature))
        planToolLoopNext(outcome, round = 1,
            signature = signature, entry = entry)
        assertTrue(com.xlm.aperiolite.tools.toolLoopItemWarned(
            entry, signature))
        val otherLanguage = toolLoopSignature(listOf(
            "github_trending" to "language:go"))
        assertFalse(com.xlm.aperiolite.tools.toolLoopItemWarned(
            entry, otherLanguage))
        val ordinaryRead = toolLoopSignature(listOf(
            "read_file" to "path:/docs/guide.md"))
        assertFalse(com.xlm.aperiolite.tools.toolLoopItemWarned(
            entry, ordinaryRead))
        com.xlm.aperiolite.tools.resetToolLoopLedger(entry)
    }

    @Test fun successfulTrendingQueryKeepsToolAvailableForOtherLanguages() {
        val trending = FakeTool("GitHub热门", "github_trending")
        val status = FakeTool("系统状态", "system_status")
        val signature = toolLoopSignature(listOf(
            "github_trending" to "language:typescript",
            "system_status" to "{}"))
        val observation = "[工具观察·真结果] 成功 2 件，失败 0 件\n" +
            "[状态] GitHub热门 status=done\n" +
            "[状态] 系统状态 status=done"
        val remaining = com.xlm.aperiolite.tools.ReadOnlySuccessClosure
            .stripSucceeded(listOf(trending, status), signature, observation)
        assertEquals(listOf("github_trending"),
            remaining.map { it.nameEn })
    }

    @Test fun noProgressOnlySameCallSameObservation() {
        val sig = toolLoopSignature(
            listOf("web_search" to "{\"q\":\"天气\"}"))
        // 相同调用+相同观察 = 无进展；改参数/结果变了都不是
        assertTrue(isToolLoopNoProgress(sig, "观察A", sig, "观察A"))
        assertFalse(isToolLoopNoProgress(sig, "观察A",
            toolLoopSignature(
                listOf("web_search" to "{\"q\":\"新闻\"}")),
            "观察A"))
        assertFalse(isToolLoopNoProgress(sig, "观察A", sig, "观察B"))
        assertFalse(isToolLoopNoProgress("", "", "", ""))
    }

    @Test fun fallbackObservationReturnsToModelWithTools() {
        val items = toolQueueItemsFromCalls(
            listOf(FakeTool("打开应用", "open_app")),
            listOf("no_such_tool" to "{}"), "帮我办件事")
        val plan = planToolLoopFallback(
            planToolQueueFallback(items), round = 7)
        assertEquals(ToolLoopNext.RETURN_TO_MODEL, plan.next)
        assertEquals(7, plan.round)
        assertTrue(plan.observation.isNotBlank())
    }

    @Test fun negationBlocksOnlyNamedAction() {
        // 叫停一件不一票否决无关工具
        assertTrue(modelCallBlockReason(
            "不要打开微信", "open_app").isNotEmpty())
        assertEquals("", modelCallBlockReason(
            "不要打开微信", "web_search"))
        assertEquals("", modelCallBlockReason(
            "不要打开微信", "quick_note"))
        assertTrue(modelCallBlockReason(
            "打开微信，不要删除文件", "delete_files")
            .isNotEmpty())
        assertEquals("", modelCallBlockReason(
            "打开微信，不要删除文件", "open_app"))
        // 内容型句首正文的不要是内容不是叫停
        assertEquals("", modelCallBlockReason(
            "搜索不要钱的游戏", "web_search"))
        assertEquals("", modelCallBlockReason(
            "记一下别迟到", "quick_note"))
    }

    @Test fun explicitBindingOnlyBlocksStructure() {
        val visionNo = RoleCandidate("p1", "p1",
            "https://api.example.com/v1", "some-vision-model",
            true, visionState = ModelCapabilities.NO)
        // 实测判✕：explicit 放行（界面只提示），严格判定仍报
        assertEquals("", ModelRoles.explicitIneligibleReason(
            ModelRole.VISION, visionNo))
        assertTrue(ModelRoles.ineligibleReason(
            ModelRole.VISION, visionNo).isNotEmpty())
        // 没密钥是结构问题，explicit 也拦
        assertTrue(ModelRoles.explicitIneligibleReason(
            ModelRole.VISION,
            visionNo.copy(hasKey = false)).isNotEmpty())
    }

    @Test fun longArgsAndExtraFieldsNotTruncatedEarly() {
        val tool = FakeTool("写文件", "write_file")
        val longText = "长".repeat(30000)
        val parsed = parseModelCall(listOf(tool), "write_file",
            JSONObject().put("text", longText)
                .put("path", "/tmp/" + "a".repeat(1000))
                .toString(), "写文件")
        assertTrue(parsed.text.length > 30000)
        assertTrue("a".repeat(1000) in parsed.text)
    }

    @Test fun modelSummaryBudgetWidened() {
        // 多件喂模型单件至少 2000 字，不再 500 字砍没
        val results = (1..20).map {
            Triple("工具$it", true, "x".repeat(3000)) }
        val model = formatToolQueueResults(results,
            forModel = true)
        assertTrue(model.length > 20000)
    }
}
