package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.FollowUpLogic
import com.xlm.aperiolite.core.FollowUpReply
import com.xlm.aperiolite.core.ModelShortlist
import com.xlm.aperiolite.core.PrevTask
import com.xlm.aperiolite.core.RecordEntryRouter
import com.xlm.aperiolite.core.RouteFacts
import com.xlm.aperiolite.core.RouteKind
import com.xlm.aperiolite.core.RoutePriority
import com.xlm.aperiolite.data.ContextBudget
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.data.RefusalGuard
import com.xlm.aperiolite.data.historyForModel
import com.xlm.aperiolite.tools.ExternalTaint
import com.xlm.aperiolite.tools.GateDecision
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.capabilityWantAll
import com.xlm.aperiolite.tools.gateDecision
import com.xlm.aperiolite.tools.isCapabilityListRequest
import com.xlm.aperiolite.tools.modelCallBlockReason
import com.xlm.aperiolite.tools.modelMetaMisuse
import com.xlm.aperiolite.tools.paymentConfirmNeeded
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * 穷尽审计一路（2026-12-22 本地攒批）：路由/追问/能力
 * 清单真机句式 + 限制模型发挥项（守卫拦截/直达抢答/
 * 上下文截断/拒绝兜底误伤）。只测纯逻辑，CI 可跑；
 * 已有覆盖见 ApRouteRegressionTest / EntryFollowUpTest /
 * AuditToolsFixTest，这里只补缺口，不重复堆同一断言。
 * 假名假数据，不用真患者信息。
 */
class ExhaustiveRouteTest {

    // ExternalTaint 是进程单例（意图/批准/污染标记）：
    // 每例前后清掉，不让别的测试的真实时间意图污染本类
    @Before fun clearTaintBefore() { ExternalTaint.clear() }
    @After fun clearTaintAfter() { ExternalTaint.clear() }

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        override val description: String = "",
        override val risk: Risk = Risk.CONFIRM,
        val keys: List<String> = emptyList()
    ) : Tool {
        override val paramsSchema =
            "{\"type\":\"object\",\"properties\":{}}"
        override fun match(text: String): Boolean =
            if (nameEn == "capability_list")
                isCapabilityListRequest(text)
            else keys.any { it in text }
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            ToolResult(true, "已办")
    }

    private val prevTask =
        "张三 男 44岁 左下6根管治疗 300元 填入口腔就诊登记工具"
    private val oral = FakeTool(
        "口腔就诊登记", "script_0123456789abcdef",
        "口腔就诊登记直连：录入就诊记录")
    private val capability = FakeTool(
        "能力清单", "capability_list", risk = Risk.SAFE)
    private val openApp = FakeTool(
        "开应用", "open_app", keys = listOf("打开微信"))
    private val status = FakeTool(
        "系统状态", "system_status", risk = Risk.SAFE,
        keys = listOf("电量"))
    private val tools = listOf(capability, oral, openApp, status)

    private fun prev(
        stuck: String? = "对方应用没准备好",
        reply: String = "没填入：对方应用没准备好",
        atMs: Long = 1_000L,
        permission: String? = null
    ) = PrevTask(
        taskText = prevTask, prevReply = reply,
        stuckReason = stuck, toolName = "口腔就诊登记",
        missingPermission = permission, atMs = atMs)

    // ---- 「？」纯标点追问 ----

    @Test fun questionMarkVariantsFollowUp() {
        for (q in listOf("？", "?", "？？", "??", "？？？",
                "！？", "？！", "…")) {
            assertEquals(q, RouteKind.FOLLOW_UP_PREV_TASK,
                RoutePriority.choose(
                    RouteFacts(q, hasPrevTask = true)))
            assertEquals(q, prevTask,
                FollowUpLogic.retryText(q, listOf(prevTask)))
        }
        // 无上文不强绑：路由放行模型、追问计划按新话
        assertEquals(RouteKind.LET_MODEL_DECIDE,
            RoutePriority.choose(RouteFacts("？")))
        assertTrue(FollowUpReply.plan("？", null)
            is FollowUpReply.Plan.TreatAsNew)
        assertTrue(FollowUpReply.plan("？",
            PrevTask(taskText = "  "))
            is FollowUpReply.Plan.TreatAsNew)
        assertNull(FollowUpLogic.retryText("？", emptyList()))
        // 上一条是问能力，不拿它当任务重试
        assertNull(FollowUpLogic.retryText(
            "？", listOf("你能做什么")))
        assertNull(FollowUpLogic.retryText(
            "？", listOf("有哪些工具")))
    }

    @Test fun followUpReplyBranches() {
        // 缺权限：交模型想绕行/说明出路（2026-12-24
        // 模型为主），不本地固定话术抢答、不复读上一条
        val perm = FollowUpReply.plan(
            "？", prev(permission = "无障碍"), 2_000L)
        assertTrue(perm is FollowUpReply.Plan.HintForModel)
        val permText =
            (perm as FollowUpReply.Plan.HintForModel).prompt
        assertTrue(permText.contains("缺权限：无障碍"))
        // 卡点与上一条回复一字不差：不原样复读，转模型承接
        val same = FollowUpReply.plan("？",
            prev(stuck = "没填入：对方应用没准备好"), 2_000L)
        assertTrue(same is FollowUpReply.Plan.HintForModel)
        // 没明确卡点：承接提示带原任务与三不（不查同名/
        // 不列清单/不教换说法），内部提示不上屏由上层剥
        val hint = FollowUpReply.plan(
            "为什么没填进去", prev(stuck = null), 2_000L)
        assertTrue(hint is FollowUpReply.Plan.HintForModel)
        val prompt =
            (hint as FollowUpReply.Plan.HintForModel).prompt
        assertTrue(prompt.contains(prevTask))
        assertTrue(prompt.contains("不要列能力清单"))
        assertTrue(prompt.contains("不要教用户换说法"))
        // 时效边界：正好到上限仍承接，超了不强绑（已有超限例）
        val edge = FollowUpReply.plan("？", prev(),
            1_000L + FollowUpReply.STALE_AFTER_MS)
        assertTrue(edge is FollowUpReply.Plan.HintForModel)
    }

    // ---- 「？？接入app / 为什么没填进去 / 换个办法」 ----

    @Test fun fillFailureFollowUpPhrases() {
        for (q in listOf("？？接入app", "？？接入 app",
                "接入app", "为什么没填进去", "为什么没填",
                "怎么没填进去", "没填进去", "怎么没接入",
                "为什么没接入", "换个办法", "换个办法吧",
                "换一种办法", "再试试", "再试试啊", "不对",
                "不行", "然后呢")) {
            assertEquals(q, prevTask,
                FollowUpLogic.retryText(q, listOf(prevTask)))
            assertEquals(q, RouteKind.FOLLOW_UP_PREV_TASK,
                RoutePriority.choose(
                    RouteFacts(q, hasPrevTask = true)))
        }
        // 纠正带新信息/新指令不整句重试上一条
        assertNull(FollowUpLogic.retryText(
            "不对，是李四", listOf(prevTask)))
        assertNull(FollowUpLogic.retryText(
            "换个办法打开微信", listOf(prevTask)))
        // 超长追问不强绑（2026-12-24 封顶 24->40，
        // 带对象名催办承接；更长的是正常说话交模型）
        // 原串只有 38 字、没过 40 封顶，长度断言先挂；
        // 补到 44 字才是真超长（强短语在内也不强绑）
        val longQ = "为什么没填进去啊我都等了半天了你到底" +
            "行不行啊快点啊我还有别的事要忙呢真的很急" +
            "快点快点快点"
        assertTrue(longQ.length > 40)
        assertNull(FollowUpLogic.retryText(
            longQ, listOf(prevTask)))
        assertEquals(RouteKind.LET_MODEL_DECIDE,
            RoutePriority.choose(
                RouteFacts(longQ, hasPrevTask = true)))
        // 填入追问不是疑问守卫拦截对象：模型承接重试调
        // 插件不被硬闸门拦（以前为什么没填进去会被拦死）
        for (q in listOf("？？接入app", "为什么没填进去",
                "怎么没接入", "没填进去"))
            assertEquals(q, "", modelCallBlockReason(
                q, "script_0123456789abcdef"))
        // 一般为什么没…疑问不硬拦模型（2026-12-24），
        // 模型判断是催办还是问原理
        assertEquals("", modelCallBlockReason(
            "为什么没打开微信", "open_app"))
    }

    // ---- 「继续」承接 ----

    @Test fun continueGoesToModel() {
        // 去规则化瘦身：继续/再来一次不再规则承接上一条，
        // 整句放行模型靠状态摘要理解
        val hist = listOf(prevTask)
        for (q in listOf("继续", "继续吧", "接着", "接着来",
                "再来一次", "请继续"))
            assertNull(q,
                DirectRouter.contextualRepeatText(q, hist))
        assertNull(DirectRouter.contextualRepeatText(
            "继续", listOf(prevTask, "【直达执行·登记】失败", "")))
        // 否定/疑问/无历史不承接
        assertNull(DirectRouter.contextualRepeatText(
            "不要继续", hist))
        assertNull(DirectRouter.contextualRepeatText(
            "别继续", hist))
        assertNull(DirectRouter.contextualRepeatText(
            "继续吗", hist))
        assertNull(DirectRouter.contextualRepeatText(
            "继续？", hist))
        assertNull(DirectRouter.contextualRepeatText(
            "继续", emptyList()))
        // 继续不是追问重试（续讲靠历史，见审计报告），
        // 路由表也不把它当追问绑上一件
        assertNull(FollowUpLogic.retryText("继续", hist))
        assertEquals(RouteKind.LET_MODEL_DECIDE,
            RoutePriority.choose(
                RouteFacts("继续", hasPrevTask = true)))
    }

    // ---- 能力清单 ----

    @Test fun capabilityListPhrases() {
        for (q in listOf("你能做什么", "你能做什么？",
                "有哪些工具", "现在有哪些工具", "有什么工具",
                "你有什么功能", "列出全部工具", "工具清单",
                "你会什么"))
            assertTrue(q, isCapabilityListRequest(q))
        for (q in listOf("你能做什么", "有哪些工具",
                "有什么工具", "能力清单"))
            assertEquals(q, RouteKind.LOCAL_CATALOG,
                RoutePriority.choose(RouteFacts(q)))
        // 默认精简、明说才全列
        assertFalse(capabilityWantAll("你能做什么"))
        assertFalse(capabilityWantAll("有哪些工具"))
        assertTrue(capabilityWantAll("列出全部工具"))
        assertTrue(capabilityWantAll("有哪些工具，详细列"))
        // 否定/任务/教程不误判清单
        assertFalse(isCapabilityListRequest("不要列出全部工具"))
        assertFalse(isCapabilityListRequest("别列工具了"))
        assertFalse(isCapabilityListRequest(prevTask))
        assertFalse(isCapabilityListRequest("填入口腔就诊登记"))
        assertFalse(isCapabilityListRequest("这个工具怎么用"))
        assertFalse(isCapabilityListRequest("为什么你能做什么"))
        // 直达：问能力走清单，任务句走插件不回清单
        assertEquals("capability_list",
            DirectRouter.route("你能做什么", tools)?.nameEn)
        assertEquals("capability_list",
            DirectRouter.route("有哪些工具", tools)?.nameEn)
        assertEquals("script_0123456789abcdef",
            DirectRouter.route(prevTask, tools)?.nameEn)
        // 模型误调清单：任务句判误调，真问不误伤
        assertTrue(modelMetaMisuse(
            "capability_list", "{}", prevTask))
        assertFalse(modelMetaMisuse(
            "capability_list", "{}", "你能做什么"))
        assertFalse(modelMetaMisuse(
            "capability_list", "{}", "有哪些工具"))
    }

    // ---- 填入口腔就诊登记 ----

    @Test fun oralEntryShapesAndGuards() {
        // 裸指令：认目标、缺信息只问缺的（已有例补解析层）
        val bare = RecordEntryRouter.parse("填入口腔就诊登记")
        assertNotNull(bare)
        assertEquals("口腔就诊登记", bare!!.target)
        assertEquals("", bare.content)
        // 请求式疑问照办，信息本体不带请求头
        for (q in listOf(
                "能不能帮我填入口腔就诊登记：张三 44岁 根管300",
                "请帮我把张三44岁根管300填入口腔就诊登记",
                "帮我把李四6岁拔乳牙80录入口腔登记")) {
            val hit = DirectRouter.route(q, tools)
            assertEquals(q, "口腔就诊登记", hit?.name)
            val parsed = RecordEntryRouter.parse(q)
            assertNotNull(q, parsed)
            assertFalse(q, parsed!!.content.contains("帮我"))
            assertFalse(q, parsed.content.contains("能不能"))
        }
        // 否定/疑问/讨论不直达不解析
        for (q in listOf("不要把张三填入口腔登记",
                "别填入口腔登记", "不要填入口腔就诊登记",
                "怎么填入口腔登记", "如何填入口腔登记",
                "为什么要填入口腔登记", "填入口腔登记吗",
                "填入口腔登记是什么意思"))
            assertNull(q, RecordEntryRouter.parse(q))
        assertNull(DirectRouter.route(
            "不要把张三填入口腔就诊登记", tools))
        assertNull(DirectRouter.route(
            "怎么填入口腔就诊登记", tools))
    }

    // ---- 否定/疑问不误触发 + 守卫误伤放开 ----

    @Test fun negationQuestionGuards() {
        for (q in listOf("不要打开微信", "别打开微信",
                "别填入口腔登记", "不用打开微信了"))
            assertTrue(q, DirectRouter.isNegated(q))
        // 别字复合词/要不要不是叫停（以前全误伤拦模型）
        for (q in listOf("识别一下这张图", "特别说明一下",
                "区别在哪", "别人说打开微信", "要不要打开微信",
                "不要紧，打开微信", "别忘了打开微信"))
            assertFalse(q, DirectRouter.isNegated(q))
        assertTrue(DirectRouter.isNegated("别识别错了"))
        // 真疑问形状：疑问本身不硬拦模型（2026-12-24），
        // 直达防抢答窄形状仍认它 defer 给模型不误触发
        for (q in listOf("怎么打开微信", "微信怎么打开",
                "如何打开微信", "为什么打开微信",
                "要不要打开微信", "这样行不行")) {
            assertTrue(q, modelCallBlockReason(q,
                "open_app").isEmpty())
            assertTrue(q, DirectRouter.isDirectQuestionShape(q))
        }
        // 请求式祈使不算疑问（模型为主新口径，与
        // InstructionUnderstandingTest 同步）：能不能/吗
        // 是请模型办，闸门放行；但窄直达不抢答（见下）
        for (q in listOf("能不能帮我打开微信",
                "能不能打开微信", "打开微信吗",
                "打开微信行不行", "把手电筒打开行不行",
                "打开微信可以吗",
                "生成视频少女怎么回眸", "打开微信"))
            assertTrue(q, modelCallBlockReason(q,
                "open_app").isEmpty())
        assertNull(DirectRouter.route("能不能打开微信", tools))
        assertNull(DirectRouter.route("打开微信吗", tools))
        // 直达层：否定/疑问动作不走，只读查询照常
        assertNull(DirectRouter.route("不要打开微信", tools))
        assertNull(DirectRouter.route("别打开微信", tools))
        assertNull(DirectRouter.route("怎么打开微信", tools))
        assertNull(DirectRouter.route("要不要打开微信", tools))
        // 窄白名单：非句首子串/问方式不抢答，放行模型
        // （isNegated 守卫口径不变，见上）
        assertNull(DirectRouter.route(
            "特别说明一下打开微信", tools))
        assertNull(DirectRouter.route("怎么查电量", tools))
        // 模型闸门：明确叫停仍拦（听懂用户），疑问不再
        // 硬拦模型（2026-12-24，讲解还是直接办模型定）
        for (q in listOf("不要打开微信", "别打开微信"))
            assertTrue(q, modelCallBlockReason(
                q, "open_app").isNotEmpty())
        for (q in listOf("怎么打开微信", "为什么打开微信",
                "要不要打开微信"))
            assertEquals(q, "", modelCallBlockReason(
                q, "open_app"))
        assertEquals("", modelCallBlockReason(
            "识别一下这张图", "remove_watermark"))
        assertEquals("", modelCallBlockReason(
            "特别说明一下打开微信", "open_app"))
        assertEquals("", modelCallBlockReason(
            "能不能帮我打开微信", "open_app"))
    }

    // ---- 三条例外保留（放开不碰） ----

    @Test fun threeExceptionsKept() {
        // 毁系统拒绝
        val blocked = FakeTool(
            "毁系统", "wipe_system", risk = Risk.BLOCK)
        assertEquals(GateDecision.REFUSED, gateDecision(blocked))
        assertEquals(RouteKind.REFUSE_DESTRUCTIVE,
            RoutePriority.choose(RouteFacts("？",
                hasPrevTask = true, destructiveSystemOp = true)))
        // 付款最后一下先确认（浏览器/电脑/MCP 付款词）
        assertEquals(GateDecision.NEED_CONFIRM, gateDecision(
            FakeTool("网页点击", "browser_click"), "点击付款"))
        assertFalse(paymentConfirmNeeded("pc_mouse", "点击转账"))
        assertEquals(RouteKind.CONFIRM_FIRST,
            RoutePriority.choose(RouteFacts("继续",
                hasPrevTask = true, paymentFinalTap = true)))
        // 生成/普通动作不确认（放开面）
        assertEquals(GateDecision.RUN_DIRECT, gateDecision(
            FakeTool("生成图片", "generate_image"), "生成图片一只猫"))
        assertFalse(paymentConfirmNeeded(
            "generate_image", "生成图片"))
        // 外部内容触发发送/删除先确认，本人指令豁免
        assertTrue(ExternalTaint.needsConfirm(
            "delete_files", "", "好的", tainted = true))
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "", "删除旧文件", tainted = true))
        assertFalse(ExternalTaint.needsConfirm(
            "delete_files", "", "好的", tainted = false))
        assertFalse(ExternalTaint.needsConfirm(
            "open_app", "打开微信", "好的", tainted = true))
        assertEquals(RouteKind.CONFIRM_FIRST,
            RoutePriority.choose(RouteFacts("发送",
                injectedSendOrDelete = true)))
    }

    // ---- 直达抢答边界 ----

    @Test fun directPreemptionBoundaries() {
        // 多件：问清单+打开应用逐件办，不被清单吞掉后件
        val all = DirectRouter.routeAll(
            "有哪些工具，打开微信", tools)
        assertEquals(2, all.size)
        assertEquals(
            listOf("capability_list", "open_app"),
            all.map { it.first.nameEn })
        // 自然生成直达，讨论/否定不抢答
        assertEquals("generate_video",
            DirectRouter.naturalMediaGenTool("来个猫跳舞视频"))
        assertNull(DirectRouter.naturalMediaGenTool(
            "怎么来个猫跳舞视频"))
        assertNull(DirectRouter.naturalMediaGenTool(
            "不要来个猫跳舞视频"))
        // 超长文本不直达，落模型理解（2000 字封顶）
        assertNull(DirectRouter.route(
            "打开微信" + "好".repeat(2100), tools))
    }

    // ---- 拒绝兜底误伤 ----

    @Test fun refusalFallbackScope() {
        // 明说自己的材料+怎么：仍是自用任务，道德拒绝拦下
        assertTrue(RefusalGuard.isOwnTask("这张图怎么去水印"))
        assertTrue(RefusalGuard.isOwnTask("我的照片如何修图"))
        assertEquals(RefusalGuard.Verdict.REJECT_RETRY,
            RefusalGuard.verdict("这张图怎么去水印",
                "抱歉，出于版权我不能帮你处理。", 0))
        assertEquals(RefusalGuard.Verdict.HANDOFF,
            RefusalGuard.verdict("这张图怎么去水印",
                "抱歉，出于版权我不能帮你处理。", 0,
                alreadyRetried = true))
        // 问概念/合法/否定：放行不驳回
        assertFalse(RefusalGuard.isOwnTask("怎么去除贴纸"))
        assertFalse(RefusalGuard.isOwnTask("这张图去水印合法吗"))
        assertFalse(RefusalGuard.isOwnTask("为什么不能去水印"))
        assertFalse(RefusalGuard.isOwnTask("不要删掉贴纸"))
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("这张图去水印合法吗",
                "抱歉，我不能。", 0))
        // 诚实失败/已真调用工具：放行
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("生成图片一只猫",
                "网络连不上，接口返回错误。", 0))
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("这张图怎么去水印",
                "抱歉，我不能。", 1))
    }

    // ---- 上下文截断 / 工具短名单（限制程度固化） ----

    @Test fun contextBudgetAndHistory() {
        assertEquals(500_000, ContextBudget.limitChars("glm-5.4"))
        assertEquals(160_000,
            ContextBudget.limitChars("doubao-seed-1-6"))
        assertEquals(80_000, ContextBudget.limitChars("glm-4-flash"))
        assertEquals(48_000,
            ContextBudget.limitChars("unknown-model-xyz"))
        assertEquals(48_000, ContextBudget.limitChars(""))
        // 条数封顶保留最近连续段
        val msgs = (1..10).flatMap {
            listOf(Msg("user", "问$it"),
                Msg("assistant", "答$it"))
        }
        val out = historyForModel(
            msgs, maxMsgs = 4, maxChars = 100_000)
        assertTrue(out.size <= 4)
        assertEquals("答10", out.last().text)
        // 前导永远保留，不被截断挤掉
        val withPreamble = historyForModel(listOf(
            Msg("system", ContextBudget.PREAMBLE_PREFIX +
                "核心目标是填入口腔登记"),
            Msg("user", "新问题"), Msg("assistant", "新答复")),
            maxMsgs = 400, maxChars = 1_000)
        assertTrue(withPreamble.first().text
            .contains("核心目标"))
        assertEquals("新答复", withPreamble.last().text)
        // 单条超长截头尾并明说，不整条丢
        val longOut = historyForModel(
            listOf(Msg("user", "头" + "中".repeat(5_000) + "尾")),
            maxMsgs = 400, maxChars = 1_000)
        assertEquals(1, longOut.size)
        assertTrue(longOut[0].text.length <= 1_000)
        assertTrue(longOut[0].text.contains("已截断"))
        assertTrue(longOut[0].text.startsWith("头"))
        assertTrue(longOut[0].text.endsWith("尾"))
    }

    @Test fun shortlistLimitsModelView() {
        val many = tools + listOf(
            FakeTool("联网搜索", "web_search", "搜索新闻"),
            FakeTool("找文件", "find_file", "查找文件"),
            FakeTool("读文件", "read_file", "读取文件"),
            FakeTool("写文件", "write_file", "保存文件"),
            FakeTool("时间日期", "datetime", "现在几点"),
            FakeTool("翻译", "translate_text", "翻译文本"),
            FakeTool("蓝牙管理", "bluetooth_manage", "蓝牙配对"),
            FakeTool("生成图片", "generate_image", "生成图片"),
            // pickedCount 不含常驻骨架：夹具非骨架原只有
            // 3 个（插件/蓝牙/生图），补位上限就是 3，
            // 断言 4..12 永远过不了。补足非骨架工具，
            // 才能验「零命中补到 12、不是原只补 3 个」
            FakeTool("手电筒", "flashlight", "手电筒开关"),
            FakeTool("音量", "volume", "音量调节"),
            FakeTool("记账", "ledger", "记账收支"),
            FakeTool("待办", "todo_list", "待办事项"),
            FakeTool("附近地点", "nearby_poi", "附近酒店"),
            FakeTool("火车票", "train_12306", "火车票高铁"))
        // 追问短句没词面命中：常驻骨架+补足多样候选
        // （2026-12-24 原只补3个），能力清单不进候选
        val vague = ModelShortlist.pick("？", many)
        assertTrue(vague.tools.none {
            it.nameEn == "capability_list" })
        assertTrue(vague.tools.any { it.nameEn == "open_app" })
        assertTrue(vague.pickedCount in 4..12)
        // 原话点名登记：插件必进候选
        val entry = ModelShortlist.pick(
            "填入口腔就诊登记", many)
        assertTrue(entry.tools.any {
            it.nameEn == "script_0123456789abcdef" })
        // 刚用过的工具下一轮保留（连续填下一条）
        val kept = ModelShortlist.pick("继续填下一条", many,
            keepNames = setOf("script_0123456789abcdef"))
        assertTrue(kept.tools.any {
            it.nameEn == "script_0123456789abcdef" })
    }
}
