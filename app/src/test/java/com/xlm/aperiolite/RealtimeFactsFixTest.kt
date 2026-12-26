package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.CapabilityItem
import com.xlm.aperiolite.core.CapabilityScanner
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.ModelShortlist
import com.xlm.aperiolite.core.RealtimeFacts
import com.xlm.aperiolite.core.RouteFacts
import com.xlm.aperiolite.core.RouteKind
import com.xlm.aperiolite.core.RoutePriority
import com.xlm.aperiolite.data.FakeToolCallGuard
import com.xlm.aperiolite.data.ZeroActionGuard
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolCandidateSelector
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.builtinPackDaily
import com.xlm.aperiolite.tools.builtinPackSystem
import com.xlm.aperiolite.tools.builtinPackWeb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 实时事实修复集成回归（2026-12-23 审计 1-8，本地攒批
 * 未构建）：只读疑问放行直达、天气等走现有 web_search、
 * 系统提示删假保证、守卫扩实时、默认关包明说、环境
 * 注入防截断、短名单保底。天气已删不新建功能。
 */
class RealtimeFactsFixTest {

    private fun fake(name: String, en: String,
                     risk: Risk = Risk.SAFE,
                     desc: String = name): Tool = object : Tool {
        override val name = name
        override val nameEn = en
        override val description = desc
        override val paramsSchema = "{}"
        override val risk = risk
        override fun match(text: String) = false
        override fun describe(text: String) = name
        override fun run(ctx: Context, text: String) =
            ToolResult(true, name)
    }

    // 1 只读疑问放行、动作疑问仍交模型、否定仍拦
    @Test fun readonlyQuestionDirectsActionQuestionDoesNot() {
        for (q in listOf("电量多少？", "还剩多少电吗",
            "今天天气怎么样", "现在几点？"))
            assertEquals(q, RouteKind.DIRECT_TOOL,
                RoutePriority.choose(RouteFacts(q,
                    directHitReady = true,
                    directReadOnly = true)))
        assertEquals(RouteKind.LET_MODEL_DECIDE,
            RoutePriority.choose(RouteFacts("微信能打开吗",
                directHitReady = true,
                directReadOnly = false)))
        assertEquals(RouteKind.LET_MODEL_DECIDE,
            RoutePriority.choose(RouteFacts("不要查电量",
                directHitReady = true,
                directReadOnly = true)))
        // 真工具判定：system_status/web_search 只读，
        // 含写分支的 SAFE 不算
        val tools = builtinPackSystem().second.tools() +
            builtinPackWeb().second.tools() +
            builtinPackDaily().second.tools()
        for (t in tools)
            assertTrue(t.nameEn, DirectRouter.isReadOnlyDirect(t))
        assertFalse(DirectRouter.isReadOnlyDirect(
            fake("存储清理", "storage_advice")))
        assertFalse(DirectRouter.isReadOnlyDirect(
            fake("开应用", "open_app", Risk.CONFIRM)))
    }

    // 2 天气/新闻/股价等触发面走现有 web_search
    @Test fun realtimeTopicsStayInModelToolLoop() {
        val tools = builtinPackWeb().second.tools() +
            builtinPackSystem().second.tools() +
            builtinPackDaily().second.tools() +
            listOf(fake("开应用", "open_app", Risk.CONFIRM))
        for (q in listOf("今天北京天气怎么样", "明天会下雨吗",
            "查天气", "今天有什么新闻", "看看热搜",
            "茅台股价多少", "查汇率", "美元汇率多少",
            "昨晚比赛比分多少", "现在路况怎么样")) {
            // web_search 保留在模型候选/工具短名单中，由 Agent
            // 执行后再归纳；不允许 DirectRouter 把搜索结果原样贴出。
            assertNull(q, DirectRouter.route(q, tools))
            assertTrue(q, RealtimeFacts.directSearchQuery(q) != null)
            assertTrue(q, RealtimeFacts.shortlistFloorNames(q)
                .contains("web_search"))
        }
        assertEquals("system_status",
            DirectRouter.route("电量多少？", tools)?.nameEn)
        // 概念/写作不直达搜索
        for (q in listOf("股票是什么", "为什么会下雨",
            "写一篇关于天气的作文", "天气真好",
            "我喜欢看新闻", "不要查天气"))
            assertNull(q, RealtimeFacts.directSearchQuery(q))
        // 说明与口语表带实时词
        val web = builtinPackWeb().second.tools()[0]
        assertTrue(web.description.contains("天气"))
        assertTrue(web.description.contains("不要凭"))
        assertTrue(ModelShortlist.spokenNames(web)
            .containsAll(listOf("天气", "股价", "新闻")))
        assertEquals("北京今天天气",
            RealtimeFacts.directSearchQuery("帮我查一下北京今天天气吗"))
    }

    // 3+5 系统提示实时规矩、删假保证、默认关明说
    @Test fun promptRuleNoFalseGuarantee() {
        val withTools = RealtimeFacts.promptRule(true)
        assertTrue(withTools.contains("web_search"))
        assertTrue(withTools.contains("默认"))
        assertTrue(withTools.contains("不编"))
        assertTrue(withTools.contains("不保证") ||
            withTools.contains("不要声称本地直达已经查过"))
        val summary = CapabilityScanner.summaryForModel(
            listOf(CapabilityItem("工具·网页搜索", true, "搜索")),
            canCallTools = true)
        assertTrue(summary.contains("默认关闭"))
        assertFalse(summary.contains("同等可"))
        val noTools = CapabilityScanner.summaryForModel(
            emptyList(), canCallTools = false)
        assertTrue(noTools.contains("不保证已查到"))
        assertFalse(noTools.contains("已在你之前筛过"))
    }

    // 4 守卫扩实时：编数拦、诚实放行、汇总豁免
    @Test fun guardBlocksFabricatedRealtime() {
        assertTrue(FakeToolCallGuard.looksLike(
            "今天北京晴天，25度。", "今天北京天气怎么样"))
        assertTrue(FakeToolCallGuard.looksLike(
            "茅台现在涨了3.2%，报1680元。", "茅台股价多少"))
        assertTrue(FakeToolCallGuard.looksLike(
            "电量还剩85%。", "电量多少？"))
        assertTrue(FakeToolCallGuard.looksLike(
            "今天头条是某地举办大型活动，很多人参加。",
            "今天有什么新闻"))
        // 诚实说没查到/包关着放行，不按假分层拦
        assertFalse(FakeToolCallGuard.looksLike(
            "这次没查到，相关插件包默认关闭、不在本轮清单里，未核实。",
            "美元汇率多少"))
        // 真工具结果汇总豁免
        assertFalse(FakeToolCallGuard.looksLike(
            "今天北京晴天，25度。", "今天北京天气怎么样",
            allowClaim = true))
        // 概念问答不拦
        assertFalse(FakeToolCallGuard.looksLike(
            "股票是公司所有权的一部分，价格会涨跌。",
            "股票是什么"))
        // 零动作守卫：先驳回真查，再明说没查到
        assertEquals(ZeroActionGuard.Verdict.REJECT_RETRY,
            ZeroActionGuard.verdict("今天天气怎么样",
                "今天晴天，25度。", 0))
        assertEquals(ZeroActionGuard.Verdict.HANDOFF,
            ZeroActionGuard.verdict("今天天气怎么样",
                "今天晴天，25度。", 0, alreadyRetried = true))
        assertTrue(ZeroActionGuard.handoffText(
            true, true, "今天天气怎么样").contains("没真查到"))
        assertTrue(FakeToolCallGuard.replacementFor(
            "今天晴天，25度。", "今天天气怎么样")
            .contains("默认关闭"))
    }

    // 6 环境注入防截断
    @Test fun envHintSurvivesTruncation() {
        val env = "当前环境：2026年12月23日，电量85%。"
        val joined = RealtimeFacts.joinHintsPreservingEnv(
            listOf("长".repeat(9000), "技能".repeat(2000)),
            env)
        assertTrue(joined.length <= 6000)
        assertTrue(joined.endsWith(env))
        assertEquals(env, RealtimeFacts
            .joinHintsPreservingEnv(emptyList(), env))
        assertTrue(RealtimeFacts.joinHintsPreservingEnv(
            listOf("短"), "").contains("短"))
    }

    // 7 短名单保底：小预算+噪声强命中也保搜索/状态
    @Test fun shortlistFloorKeepsRealtimeTools() {
        val noise = (1..20).map {
            fake("文件工具$it", "file_tool_$it",
                desc = "今天天气怎么样搜一下文件") }
        val tools = noise + listOf(
            fake("网页搜索", "web_search", desc = "搜索"),
            fake("系统状态", "system_status", desc = "电量"),
            fake("时间日期", "datetime", desc = "时间"),
            fake("开应用", "open_app", Risk.CONFIRM))
        val sel = ModelShortlist.pick("今天天气怎么样",
            tools, keepNames = setOf("file_tool_1",
                "file_tool_2"), pickLimit = 3)
        assertTrue(sel.tools.any { it.nameEn == "web_search" })
        val sel2 = ModelShortlist.pick("电量多少？",
            tools, pickLimit = 3)
        assertTrue(sel2.tools.any {
            it.nameEn == "system_status" })
        // 包关着（不在可用集合）不假装保底
        val sel3 = ModelShortlist.pick("今天天气怎么样",
            tools.filter { it.nameEn != "web_search" },
            pickLimit = 3)
        assertFalse(sel3.tools.any { it.nameEn == "web_search" })
        // 放宽一轮与旧候选筛选同保底
        assertEquals("web_search", ModelShortlist.widenOnce(
            "茅台股价多少", tools, emptySet(), 1)[0].nameEn)
        val cand = ToolCandidateSelector.select(
            "今天天气怎么样搜一下", tools, 3)
        assertTrue(cand.tools.any { it.nameEn == "web_search" })
    }
}
