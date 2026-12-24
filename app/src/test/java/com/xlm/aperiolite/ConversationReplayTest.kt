package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.FollowUpReply
import com.xlm.aperiolite.core.RouteFacts
import com.xlm.aperiolite.core.RouteKind
import com.xlm.aperiolite.core.RoutePriority
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.data.stepVariant
import com.xlm.aperiolite.data.switchVariant
import com.xlm.aperiolite.data.variantCount
import com.xlm.aperiolite.data.withVariantAppended
import com.xlm.aperiolite.tools.OpenAppTool
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.contextualDeleteText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对话回放集成测试（2026-12-23 技术点 6）：真机翻车都不是
 * 单句错，是多轮状态串错——填入失败后「？？」被当新指令、
 * 追问复读、问完能力下一句被清单吞、手电筒后「关掉」省略、
 * 清单后「现在删」删错范围/重复删。单句用例已有
 * ApRouteRegressionTest/EntryFollowUpTest，这里固化的是
 * 整段对话逐轮回放：每轮用真实历史派生上一件
 * （FollowUpReply.derivePrevTask）、真实直达判定
 * （DirectRouter.route + 上下文合成）、真实优先级裁决
 * （RoutePriority.choose）与追问计划（FollowUpReply.plan），
 * 断言每轮落点和跨轮不变量（不复读、不教换说法、追问
 * 摘要带原任务、attempts 递增升级）。助手回复是模拟的
 * 真机失败文案形状，假名假数据。
 */
class ConversationReplayTest {

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        private val matchWords: List<String> = emptyList(),
        override val risk: Risk = Risk.CONFIRM
    ) : Tool {
        override val description: String = name
        override val paramsSchema: String = "{}"
        override fun match(text: String): Boolean =
            matchWords.any { it in text }
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            ToolResult(true, "已办")
    }

    private val tools = listOf(
        FakeTool("口腔就诊登记", "script_0123456789abcdef"),
        FakeTool("能力清单", "capability_list",
            risk = Risk.SAFE),
        OpenAppTool(),
        FakeTool("手电筒", "flashlight", listOf("手电筒")),
        FakeTool("删文件", "delete_files", listOf("删除")))

    /** 一轮回放：用户原话 + 模拟助手回复（下一轮的历史）。
     *  atMin 是相对分钟（测过期追问）；waitingConfirm/
     *  payment 是调用方事实（等确认答复/付款最后一下）。 */
    private data class Turn(
        val user: String,
        val assistant: String = "",
        val trace: String = "",
        val atMin: Long = 0,
        val waitingConfirm: Boolean = false,
        val payment: Boolean = false)

    /** 每轮期望：裁决落点 + 直达工具（可空）+ 追问计划
     *  形状（hint/answer/new，可空=不查）。 */
    private data class Expect(
        val kind: RouteKind,
        val toolEn: String? = null,
        val plan: String? = null)

    private val baseMs = 1_700_000_000_000L

    /**
     * 逐轮回放并断言。组装口径与主聊天一致：上一件从
     * 历史派生、过期不强绑；上下文短句（关掉/现在删）先
     * 合成明确指令再直达；直达命中且非否定/疑问才算
     * directHitReady（RoutePriority 内部再兜底一层）。
     */
    private fun replay(turns: List<Turn>,
                       expects: List<Expect>) {
        assertEquals("轮数与期望数对齐", turns.size,
            expects.size)
        val history = mutableListOf<FollowUpReply.PrevTurn>()
        var prevAssistant = ""
        for ((i, turn) in turns.withIndex()) {
            val now = baseMs + turn.atMin * 60_000L
            val prev = FollowUpReply.derivePrevTask(history)
            val stale = FollowUpReply.isStale(prev, now)
            val historyTexts = history.map { it.text }
            val effective =
                DirectRouter.contextualToggleText(
                    turn.user, historyTexts)
                    ?: contextualDeleteText(
                        turn.user, prevAssistant)
                    ?: turn.user
            val direct = DirectRouter.route(effective, tools)
            val kind = RoutePriority.choose(RouteFacts(
                userText = turn.user,
                hasPrevTask = prev != null && !stale,
                paymentFinalTap = turn.payment,
                waitingConfirmAnswer = turn.waitingConfirm,
                directHitReady = direct != null))
            val want = expects[i]
            assertEquals("第${i + 1}轮「${turn.user}」裁决",
                want.kind, kind)
            if (want.toolEn != null)
                assertEquals("第${i + 1}轮直达工具",
                    want.toolEn, direct?.nameEn)
            if (want.plan != null) {
                val plan = FollowUpReply.plan(
                    turn.user, prev, now)
                val shape = when (plan) {
                    is FollowUpReply.Plan.AnswerHere ->
                        "answer"
                    is FollowUpReply.Plan.HintForModel ->
                        "hint"
                    is FollowUpReply.Plan.TreatAsNew -> "new"
                }
                assertEquals("第${i + 1}轮追问计划",
                    want.plan, shape)
                // 跨轮不变量：本地答不复读上一条、不教
                // 换说法；给模型的摘要必须带原任务
                if (plan is FollowUpReply.Plan.AnswerHere) {
                    assertNotEquals("第${i + 1}轮不复读",
                        prevAssistant.trim(),
                        plan.text.trim())
                    for (teach in listOf("请换个说法",
                        "请换一种说法", "说清楚一点",
                        "请说清楚"))
                        assertFalse("第${i + 1}轮不教换说法",
                            teach in plan.text)
                }
                if (plan is FollowUpReply.Plan.HintForModel)
                    assertTrue("第${i + 1}轮摘要带原任务",
                        prev != null &&
                            prev.taskText.take(20) in
                            plan.prompt)
            }
            history += FollowUpReply.PrevTurn(
                "user", turn.user, now)
            if (turn.assistant.isNotBlank()) {
                history += FollowUpReply.PrevTurn(
                    "assistant", turn.assistant, now,
                    turn.trace)
                prevAssistant = turn.assistant
            }
        }
    }

    /** 真机大病回放：填入登记失败→连环追问不丢绑定、
     *  不回能力清单、第二轮起升级换路。 */
    @Test fun fillInFailureFollowUpsStayBound() {
        replay(
            listOf(
                Turn("张三 男 44岁 左下6根管治疗 300元 " +
                    "填入口腔就诊登记工具",
                    assistant = "没填进去，登记工具没办成。",
                    trace = "工具「口腔就诊登记」" +
                        "（script_0123456789abcdef）失败"),
                Turn("？？",
                    assistant = "刚才没填进去，我换个" +
                        "办法再试。"),
                Turn("？？接入app",
                    assistant = "还是没接入，我再换" +
                        "一条路。"),
                Turn("为什么没填")),
            listOf(
                Expect(RouteKind.DIRECT_TOOL,
                    "script_0123456789abcdef"),
                Expect(RouteKind.FOLLOW_UP_PREV_TASK,
                    plan = "hint"),
                Expect(RouteKind.FOLLOW_UP_PREV_TASK,
                    plan = "hint"),
                Expect(RouteKind.FOLLOW_UP_PREV_TASK,
                    plan = "hint")))
        // attempts 递增且升级提示真出现：手工再派生一遍
        val history = listOf(
            FollowUpReply.PrevTurn("user",
                "张三 男 44岁 填入口腔就诊登记工具",
                baseMs),
            FollowUpReply.PrevTurn("assistant",
                "没填进去。", baseMs),
            FollowUpReply.PrevTurn("user", "？？", baseMs),
            FollowUpReply.PrevTurn("assistant",
                "换个办法再试。", baseMs),
            FollowUpReply.PrevTurn("user", "？？接入app",
                baseMs),
            FollowUpReply.PrevTurn("assistant",
                "还是没接入。", baseMs))
        val prev = FollowUpReply.derivePrevTask(history)
        assertEquals(2, prev?.attempts)
        val plan = FollowUpReply.plan("为什么没填", prev,
            baseMs)
        assertTrue(plan is FollowUpReply.Plan.HintForModel)
        assertTrue("升级换完全不同路径",
            "完全不同" in
                (plan as FollowUpReply.Plan.HintForModel)
                    .prompt)
    }

    /** 手电筒翻车回放：打开不找应用、「关掉」省略句
     *  去规则化后放行模型靠摘要理解、之后新指令不被
     *  旧上下文粘住。 */
    @Test fun flashlightThenBareToggle() {
        replay(
            listOf(
                Turn("打开手电筒",
                    assistant = "手电筒已打开。"),
                Turn("关掉",
                    assistant = "手电筒已关闭。"),
                Turn("打开微信")),
            listOf(
                Expect(RouteKind.DIRECT_TOOL, "flashlight"),
                Expect(RouteKind.LET_MODEL_DECIDE),
                Expect(RouteKind.DIRECT_TOOL, "open_app")))
    }

    /** 问能力回放：无上文「？」不强绑、问能力给总览、
     *  下一句真活不被清单吞、带宾语的不是问能力。 */
    @Test fun catalogDoesNotSwallowNextTask() {
        replay(
            listOf(
                Turn("？",
                    assistant = "我在，你说。"),
                Turn("你能做什么",
                    assistant = "我能打开应用、查文件、" +
                        "登记记录等。"),
                Turn("打开微信",
                    assistant = "已打开微信。"),
                Turn("你能做什么菜")),
            listOf(
                Expect(RouteKind.LET_MODEL_DECIDE),
                Expect(RouteKind.LOCAL_CATALOG),
                Expect(RouteKind.DIRECT_TOOL, "open_app"),
                Expect(RouteKind.LET_MODEL_DECIDE)))
    }

    /** 缺权限回放：追问交模型想绕行/说明出路（2026-12-24
     *  模型为主）、第二轮升级不复读、之后新指令照常
     *  直达不被旧卡点粘住。 */
    @Test fun missingPermissionFollowUp() {
        replay(
            listOf(
                Turn("帮我点一下微信里的确定按钮",
                    assistant = "卡在系统权限「无障碍」" +
                        "没开，没办成。"),
                Turn("？",
                    assistant = "还是卡在系统权限" +
                        "「无障碍」没开。"),
                Turn("还是不行",
                    assistant = "无障碍打开后我直接接着办。"),
                Turn("打开手电筒")),
            listOf(
                Expect(RouteKind.LET_MODEL_DECIDE),
                Expect(RouteKind.FOLLOW_UP_PREV_TASK,
                    plan = "hint"),
                Expect(RouteKind.FOLLOW_UP_PREV_TASK,
                    plan = "hint"),
                Expect(RouteKind.DIRECT_TOOL, "flashlight")))
    }

    /** 否定/纠正/新主语回放：叫停、带新信息的纠正、
     *  带主语的没反应都不是追问重试，放行模型理解。 */
    @Test fun stopAndCorrectionAreNotFollowUps() {
        replay(
            listOf(
                Turn("帮我点一下微信里的确定按钮",
                    assistant = "没办成，界面没找到" +
                        "确定按钮。"),
                Turn("算了别弄了",
                    assistant = "好，这件先放下。"),
                Turn("不对，是李四",
                    assistant = "好，按李四算。"),
                Turn("手机没反应")),
            listOf(
                Expect(RouteKind.LET_MODEL_DECIDE),
                Expect(RouteKind.LET_MODEL_DECIDE),
                Expect(RouteKind.LET_MODEL_DECIDE),
                Expect(RouteKind.LET_MODEL_DECIDE)))
    }

    /** 过期追问回放：隔两小时的「？」不强绑旧任务；
     *  之后的新指令照常直达。 */
    @Test fun staleFollowUpNotBound() {
        replay(
            listOf(
                Turn("帮我点一下微信里的确定按钮",
                    assistant = "没办成，界面没找到" +
                        "确定按钮。", atMin = 0),
                Turn("？", atMin = 121),
                Turn("打开手电筒", atMin = 122)),
            listOf(
                Expect(RouteKind.LET_MODEL_DECIDE),
                Expect(RouteKind.LET_MODEL_DECIDE,
                    plan = "new"),
                Expect(RouteKind.DIRECT_TOOL, "flashlight")))
    }

    /** 删除范围回放：清单后「现在删」按上文范围直达
     *  真删工具；已删完再说「现在删」不重复删。 */
    @Test fun contextualDeleteScopeAndNoRepeat() {
        replay(
            listOf(
                Turn("下载目录里apk太多了",
                    assistant = "下载目录里有 22 个 " +
                        "apk，要删除全部apk吗？"),
                Turn("现在删",
                    assistant = "【直达执行·删文件】" +
                        "已删除 22 个文件"),
                Turn("现在删")),
            listOf(
                Expect(RouteKind.LET_MODEL_DECIDE),
                Expect(RouteKind.DIRECT_TOOL,
                    "delete_files"),
                Expect(RouteKind.LET_MODEL_DECIDE)))
    }

    /** 付款确认回放：付款最后一下先确认、确认答复先
     *  处理、之后恢复正常直达。 */
    @Test fun paymentConfirmThenResume() {
        replay(
            listOf(
                Turn("把这笔钱付了", payment = true,
                    assistant = "付款最后一下请你确认。"),
                Turn("确认", waitingConfirm = true,
                    assistant = "已按确认处理。"),
                Turn("打开手电筒")),
            listOf(
                Expect(RouteKind.CONFIRM_FIRST),
                Expect(RouteKind.ANSWER_PENDING_CONFIRM),
                Expect(RouteKind.DIRECT_TOOL, "flashlight")))
    }

    /** 重新生成切版+再来一次+防复读回放：旧版不丢、
     *  切版正文同步、重复失败文案被换成升级说法、
     *  带真进展的新回复不误换。 */
    @Test fun regenerateVariantsAndAntiRepeat() {
        val first = Msg("assistant", "第一版回复。",
            at = baseMs)
        val second = first.withVariantAppended(
            "第二版回复。", at = baseMs + 1000)
        assertEquals(2, second.variantCount())
        assertEquals("第二版回复。", second.text)
        assertEquals("第一版回复。",
            second.stepVariant(-1).text)
        assertEquals("第二版回复。",
            second.switchVariant(0).stepVariant(1).text)
        // 「再来一次」去规则化后放行模型靠摘要承接
        assertNull(DirectRouter.contextualRepeatText("再来一次",
            listOf("去除多余的部分，还有贴纸")))
        // 同一句失败文案再回一遍 = 复读，必须换说法
        val fail = "没填进去，登记工具没办成。"
        val repeated = FollowUpReply.avoidVerbatimRepeat(
            fail, fail)
        assertNotEquals(fail, repeated)
        assertTrue("重试" in repeated)
        // 带真进展的新回复原样放行
        val progress = "已填入登记工具，这次办成了。"
        assertEquals(progress,
            FollowUpReply.avoidVerbatimRepeat(fail,
                progress))
    }
}
