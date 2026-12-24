package com.xlm.aperiolite

import com.xlm.aperiolite.core.FollowUpReply
import com.xlm.aperiolite.core.PrevTask
import com.xlm.aperiolite.core.RouteFacts
import com.xlm.aperiolite.core.RouteKind
import com.xlm.aperiolite.core.RoutePriority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 外壳优化B（2026-12-22 本地攒批）：确定性规则只管硬
 * 边界与无歧义、低置信放行模型、追问绑上一任务状态
 * 不复读。只测 RoutePriority/FollowUpReply 纯逻辑，
 * 已有覆盖见 ApRouteRegressionTest/ExhaustiveRouteTest，
 * 这里只补差距：否定/纠正/带主语弱词误绑、问能力
 * 否定与宾语误判、多轮追问升级、卡点长段复读。
 * 假名假数据。
 */
class HarnessLearnBTest {

    private fun route(q: String, prev: Boolean = true) =
        RoutePriority.choose(
            RouteFacts(q, hasPrevTask = prev))

    private fun prev(
        attempts: Int = 0,
        permission: String? = null,
        stuck: String? = "对方应用没准备好",
        reply: String = "没填入：对方应用没准备好",
        atMs: Long = 1_000L,
        task: String = "张三填入口腔就诊登记工具"
    ) = PrevTask(
        taskText = task, prevReply = reply,
        stuckReason = stuck, toolName = "口腔就诊登记",
        missingPermission = permission, atMs = atMs,
        attempts = attempts)

    // ---- 低置信放行：弱词带主语/新信息不强绑 ----

    @Test fun weakFollowUpNeedsWholeSentence() {
        // 整句弱词仍承接（含语气尾巴/前缀）
        for (q in listOf("不行", "不行啊", "还是不行", "不对",
                "没反应", "没反应啊", "还是没反应",
                "怎么了", "咋了", "怎么回事", "咋回事",
                "然后呢", "所以呢",
                // 呢/了是词本身、外层啊是尾巴，只摘啊
                "然后呢啊", "所以呢啊", "怎么了啊",
                "还没好吗", "到底怎么回事", "换一种办法",
                "换个方法吧", "再试试啊",
                // 强短语先于行不行尾巴判定，不成死条目
                "你到底行不行"))
            assertEquals(q, RouteKind.FOLLOW_UP_PREV_TASK,
                route(q))
        // 带主语/宾语/新话题：低置信放行模型结合历史
        for (q in listOf("他没反应", "手机没反应了怎么办",
                "他怎么了", "故事然后呢", "饭还没好了吗",
                "这样做不对吧我觉得", "这个方法不行换别的"))
            assertEquals(q, RouteKind.LET_MODEL_DECIDE, route(q))
    }

    @Test fun negationAndCorrectionNotFollowUp() {
        // 否定叫停不是催重试
        for (q in listOf("别再试试了", "不用再试试了",
                "不用换个办法了", "别换办法了", "算了不用了",
                "别弄了"))
            assertEquals(q, RouteKind.LET_MODEL_DECIDE, route(q))
            // 追问计划同口径：不绑旧任务重试
        for (q in listOf("别再试试了", "不用换个办法了"))
            assertTrue(q, FollowUpReply.plan(q, prev(), 2_000L)
                is FollowUpReply.Plan.TreatAsNew)
        // 纠正带新信息放行模型按纠正办，不整句重试
        for (q in listOf("不对，是李四", "不对，应该是明天",
                "不是，改成下午三点"))
            assertEquals(q, RouteKind.LET_MODEL_DECIDE, route(q))
        // 问新动作行不行/对不对不是上一件失败
        for (q in listOf("打开微信行不行", "这样对不对",
                "明天去好不好"))
            assertEquals(q, RouteKind.LET_MODEL_DECIDE, route(q))
        // 为什么没+新动作低置信放行；填入类强短语仍绑
        assertEquals(RouteKind.LET_MODEL_DECIDE,
            route("为什么没打开微信"))
        assertEquals(RouteKind.FOLLOW_UP_PREV_TASK,
            route("为什么没填进去"))
        assertEquals(RouteKind.FOLLOW_UP_PREV_TASK,
            route("为什么没反应"))
    }

    // ---- 问能力：否定/宾语/复合任务不回清单 ----

    @Test fun catalogNegationObjectCompound() {
        for (q in listOf("你能做什么", "你能做什么？",
                "你能做什么事", "你会什么技能", "能力清单",
                "工具清单给我看看", "有哪些工具"))
            assertEquals(q, RouteKind.LOCAL_CATALOG,
                route(q, prev = false))
        for (q in listOf("不要列能力清单", "别说你能做什么了",
                "不用介绍你有什么功能", "为什么你能做什么",
                "你能做什么菜", "你会什么语言",
                "你有什么功能可以查电量",
                "你能做什么，打开微信"))
            assertEquals(q, RouteKind.LET_MODEL_DECIDE,
                route(q, prev = false))
        // 复合句直达已判定 ready 时不被清单吞后件
        assertEquals(RouteKind.DIRECT_TOOL,
            RoutePriority.choose(RouteFacts(
                "你能做什么，打开微信",
                directHitReady = true)))
        // 否定句调用方误判 ready 也不直达，放行模型
        assertEquals(RouteKind.LET_MODEL_DECIDE,
            RoutePriority.choose(RouteFacts(
                "不要打开微信", directHitReady = true)))
        assertEquals(RouteKind.DIRECT_TOOL,
            RoutePriority.choose(RouteFacts(
                "别忘了打开微信", directHitReady = true)))
        // 追问形状仍优先于直达，防查同名应用病灶复发
        assertEquals(RouteKind.FOLLOW_UP_PREV_TASK,
            RoutePriority.choose(RouteFacts(
                "？？接入app", hasPrevTask = true,
                directHitReady = true)))
    }

    @Test fun explainReasonHasNoUserText() {
        val (kind, reason) = RoutePriority.explain(
            RouteFacts("张三填入口腔就诊登记工具",
                hasPrevTask = true))
        assertEquals(RouteKind.LET_MODEL_DECIDE, kind)
        assertFalse(reason.contains("张三"))
        assertTrue(reason.isNotBlank())
    }

    // ---- 追问状态：过期/未来/上一条非任务不强绑 ----

    @Test fun followUpStateValidity() {
        // 状态时间来自未来：不可信，不强绑
        assertTrue(FollowUpReply.plan("？",
            prev(atMs = 1_000L + FollowUpReply.FUTURE_SKEW_MS
                + 60_000L), 1_000L)
            is FollowUpReply.Plan.TreatAsNew)
        // 轻微时钟偏差内仍承接（交模型）
        assertTrue(FollowUpReply.plan("？",
            prev(atMs = 61_000L), 1_000L)
            is FollowUpReply.Plan.HintForModel)
        // 上一条本身是追问/问能力，不是真任务不绑
        for (task in listOf("？", "为什么没填进去",
                "你能做什么", "有哪些工具"))
            assertTrue(task, FollowUpReply.plan(
                "？", prev(task = task), 2_000L)
                is FollowUpReply.Plan.TreatAsNew)
        // atMs=0 调用方没传：兼容按刚发生（现有接线）
        assertTrue(FollowUpReply.plan("？",
            prev(atMs = 0L), 9_999_999L)
            is FollowUpReply.Plan.HintForModel)
    }

    // ---- 多轮追问：不复读同一卡点，升级换路径 ----

    @Test fun multiTurnFollowUpEscalates() {
        // 首轮纯问号：模型是主，带摘要交模型承接
        assertTrue(FollowUpReply.plan("？", prev(), 2_000L)
            is FollowUpReply.Plan.HintForModel)
        // 第二轮还问：不再原样报卡点，转模型换路径
        val second = FollowUpReply.plan(
            "？", prev(attempts = 1), 2_000L)
        assertTrue(second is FollowUpReply.Plan.HintForModel)
        val prompt =
            (second as FollowUpReply.Plan.HintForModel).prompt
        assertTrue(prompt.contains("已追问1轮"))
        assertTrue(prompt.contains("完全不同的路径"))
        assertTrue(prompt.contains("不要原样再说一遍"))
        // 缺权限第二轮也交模型升级想绕行（2026-12-24
        // 模型为主），不本地断言绕不过去
        val perm2 = FollowUpReply.plan("？",
            prev(attempts = 1, permission = "无障碍"), 2_000L)
        assertTrue(perm2 is FollowUpReply.Plan.HintForModel)
        assertTrue((perm2 as FollowUpReply.Plan.HintForModel)
            .prompt.contains("缺权限：无障碍"))
        val perm3 = FollowUpReply.plan("？",
            prev(attempts = 2, permission = "无障碍"), 2_000L)
        assertTrue(perm3 is FollowUpReply.Plan.HintForModel)
        assertTrue((perm3 as FollowUpReply.Plan.HintForModel)
            .prompt.contains("缺权限：无障碍"))
    }

    @Test fun stuckVerbatimLongChunkNotRepeated() {
        // 调用方拿上一条长回复截断当卡点：报出来即复读
        val longReply = "没填入：" + "对方应用没有准备好，".repeat(20)
        val r = FollowUpReply.plan("？",
            prev(stuck = longReply.take(160),
                reply = longReply), 2_000L)
        assertTrue(r is FollowUpReply.Plan.HintForModel)
        // 短卡点也交模型承接，不本地抢答
        assertTrue(FollowUpReply.plan("？", prev(), 2_000L)
            is FollowUpReply.Plan.HintForModel)
    }

    // ---- 防复读归一化：标点/标注差异不算新回复 ----

    @Test fun avoidRepeatNormalized() {
        // 只差标点/标注：仍是复读
        val r1 = FollowUpReply.avoidVerbatimRepeat(
            "【直达执行·登记】没填入：对方应用没准备好",
            "没填入，对方应用没准备好。")
        assertTrue(r1.contains("已经自动重试"))
        // 新回复包住旧话只多一句空话：复读
        val r2 = FollowUpReply.avoidVerbatimRepeat(
            "没填入：对方应用没准备好，请稍后再试",
            "没填入：对方应用没准备好，请稍后再试一下吧")
        assertTrue(r2.contains("已经自动重试"))
        // 带明确进展的新结果不误换成失败话术
        val r3 = FollowUpReply.avoidVerbatimRepeat(
            "没填入：对方应用没准备好",
            "没填入：对方应用没准备好，刚已补上张三填好了")
        assertEquals(
            "没填入：对方应用没准备好，刚已补上张三填好了", r3)
        // 真新结果原样
        assertEquals("已打开微信",
            FollowUpReply.avoidVerbatimRepeat(
                "没填入：对方应用没准备好", "已打开微信"))
    }
}
