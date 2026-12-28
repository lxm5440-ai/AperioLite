package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.AutoToolRouter
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.FollowUpLogic
import com.xlm.aperiolite.core.FollowUpReply
import com.xlm.aperiolite.core.ModelShortlist
import com.xlm.aperiolite.core.PrevTask
import com.xlm.aperiolite.core.RouteFacts
import com.xlm.aperiolite.core.RouteKind
import com.xlm.aperiolite.core.RoutePriority
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 2026-12-24 用户定死：工具/规则不许限制模型发挥，
 * 模型是主、工具只是辅助，只留三例外（付款最后一下
 * 用户点、毁系统拒绝、外部内容触发发送/删除先确认，
 * 在闸门层不在本文件）。本文件回归本批放宽：
 * 纯闲聊照挂工具/照问选工具模型、短名单默认预算与
 * 挑选封顶大幅提高、零/低命中补足多样候选、点名必进、
 * widenOnce 全给（含删文件/终端）、疑问不硬拦模型
 * （直达防抢答窄形状只 defer 给模型）、概念词收窄、
 * 否定保留为听懂叫停、缺权限追问交模型想绕行。
 * 假名假数据。本地攒批，未构建未真机验。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelFree20261224Test {

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        override val description: String = name,
        override val risk: Risk = Risk.CONFIRM
    ) : Tool {
        override val paramsSchema =
            "{\"type\":\"object\",\"properties\":{}}"
        override fun match(text: String): Boolean = false
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            ToolResult(true, "已办")
    }

    private fun t(name: String, en: String, desc: String = name) =
        FakeTool(name, en, desc)

    private val tools = listOf(
        t("能力清单", "capability_list", "列出工具"),
        t("开应用", "open_app", "打开应用"),
        t("应用操作", "app_operate", "操作应用界面点击"),
        t("当前屏幕", "screen", "读当前屏幕"),
        t("联网搜索", "web_search", "搜索新闻网页"),
        t("找文件", "find_file", "查找文件"),
        t("读文件", "read_file", "读取文件内容"),
        t("写文件", "write_file", "保存写文件"),
        t("删文件", "delete_files", "删除文件"),
        t("终端", "terminal", "运行命令"),
        t("系统状态", "system_status", "电量系统状态"),
        t("时间日期", "datetime", "现在几点日期"),
        t("翻译", "translate_text", "翻译文本"),
        t("记账", "ledger", "记账收支"),
        t("待办清单", "todo_list", "待办事项"),
        t("随手记", "quick_note", "随手记笔记"),
        t("提醒", "set_reminder", "定时提醒"),
        t("火车票", "train_12306", "火车票高铁车次"),
        t("存储清理", "storage_advice", "扫描存储清理缓存"),
        t("蓝牙管理", "bluetooth_manage", "蓝牙扫描连接配对"),
        t("音量", "volume", "音量调节"),
        t("屏幕亮度", "screen_brightness", "调屏幕亮度"),
        t("截屏保存", "screenshot_save", "截屏保存文件"),
        t("手电筒", "flashlight", "手电筒开关"),
        t("去水印", "remove_watermark", "图片去水印"),
        t("视频去水印", "remove_video_watermark", "视频去水印"),
        t("图片加字", "image_text", "图片加文字水印"),
        t("包裹助手", "parcel_helper", "快递查询物流跟踪"),
        t("口腔就诊登记", "script_0123456789abcdef",
            "口腔就诊登记直连录入就诊记录"))

    @Test fun pureChatStillExposesToolsAndRouter() {
        // 寒暄/感谢/吐槽照挂工具、照问选工具模型，
        // 用不用工具由模型自己决定，规则不替它决定
        for (q in listOf("你好", "谢谢", "在吗", "搞鸡毛",
                "今天心情不错", "晚安"))
            assertTrue(q, ModelShortlist.shouldExposeTools(q))
        for (q in listOf("你好", "谢谢你的帮助", "在吗",
                "搞鸡毛", "什么鬼"))
            assertFalse(q, AutoToolRouter.shouldSkipRouter(q))
        assertFalse(AutoToolRouter.pureChatSkipsTools("你好"))
        // 寒暄句短名单也有骨架+候选，模型想办事有得选
        val sel = ModelShortlist.pick("你好", tools)
        assertTrue(sel.tools.any { it.nameEn == "open_app" })
        assertTrue("寒暄也补候选，实际 " + sel.pickedCount,
            sel.pickedCount > 0)
    }

    @Test fun shortlistCanIncludeEligibleDormantToolsWithoutActivatingThem() {
        val active = listOf(t("计算器", "calculator", "数学计算"))
        val dormant = listOf(
            t("指南针", "compass", "方向传感器"),
            FakeTool("危险工具", "blocked_dormant", "禁止能力", Risk.BLOCK),
            t("重复计算器", "calculator", "重复项")
        )
        val pool = ModelShortlist.includeDormantCandidates(active, dormant)
        assertEquals(listOf("calculator", "compass"),
            pool.map { it.nameEn })
    }

    @Test fun shortlistBudgetAndFillWidened() {
        assertEquals(64, ModelShortlist.DEFAULT_PICK_LIMIT)
        assertEquals(256, ModelShortlist.MAX_PICKED)
        // 默认预算 64：模型可见更广泛的工具候选
        val def = ModelShortlist.pick("记账花了五十", tools)
        assertTrue("默认总量<=64，实际 " + def.tools.size,
            def.tools.size <= 64)
        assertTrue("ledger" in def.tools.map { it.nameEn })
        // 实测小上限仍尊重（能力事实，不是规则限制）
        val weak = ModelShortlist.pick("记账花了五十", tools,
            pickLimit = 6)
        assertTrue(weak.tools.size <= 6)
        assertTrue("ledger" in weak.tools.map { it.nameEn })
        // 零命中补到 24 个多样候选（原只补 12 个）
        val vague = ModelShortlist.pick("？", tools)
        assertTrue("零命中补位应>3，实际 " + vague.pickedCount,
            vague.pickedCount > 3)
        assertTrue(vague.pickedCount <= 24)
        assertTrue(vague.tools.any { it.nameEn == "open_app" })
        assertFalse(vague.tools.any {
            it.nameEn == "capability_list" })
        // 实测上限超过旧 64 时不再被全局旧上限吞掉
        val many = (1..40).map {
            t("登记工具$it", "reg_$it", "登记记录") }
        assertEquals(40, ModelShortlist.pick(
            "登记一下", many, pickLimit = 64).pickedCount)
    }

    @Test fun namedToolAlwaysInShortlist() {
        // 点名中文名/英文名必进，小预算也不被挤掉
        val byName = ModelShortlist.pick(
            "用包裹助手查一下", tools, pickLimit = 6)
        assertTrue("parcel_helper" in
            byName.tools.map { it.nameEn })
        val byEn = ModelShortlist.pick(
            "用 parcel_helper 查一下", tools, pickLimit = 6)
        assertTrue("parcel_helper" in
            byEn.tools.map { it.nameEn })
        // 被否定点名不抢位（听懂叫停，不是限制）
        val neg = ModelShortlist.pick(
            "不要删文件，帮我找合同文件", tools, pickLimit = 6)
        assertTrue("find_file" in neg.tools.map { it.nameEn })
        assertFalse("delete_files" in neg.tools.map { it.nameEn })
    }

    @Test fun widenOnceGivesEverythingIncludingDestructive() {
        val base = ModelShortlist.pick("打开微信", tools)
        val shown = base.tools.map { it.nameEn }.toSet()
        val extra = ModelShortlist.widenOnce(
            "蓝牙耳机配对", tools, shown)
        assertTrue(extra.isNotEmpty())
        assertTrue(extra.none { it.nameEn in shown })
        // 模型明说不够用：删文件/终端这类首轮随机补位
        // 藏起的工具放宽批全给，不再藏
        val all = ModelShortlist.widenOnce(
            "？", tools, emptySet(), extraCount = 64)
        val names = all.map { it.nameEn }
        assertTrue("delete_files" in names)
        assertTrue("terminal" in names)
    }

    @Test fun questionDoesNotHardBlockModel() {
        // 疑问语义交模型：死守卫已删，模型闸门放行
        // （闸门口径见 InstructionUnderstandingTest；
        // 这里锁直达窄形状 defer 与路由表，见下）
        // 直达防抢答窄形状只 defer 给模型，不直达误执行
        for (q in listOf("微信能打开吗", "怎么打开微信",
                "打开微信行不行", "能不能打开微信",
                "要不要打开微信"))
            assertTrue(q, DirectRouter.isDirectQuestionShape(q))
        // 明说帮我办是请求形，不是提问
        assertFalse(DirectRouter.isDirectQuestionShape(
            "能不能帮我打开微信"))
        assertFalse(DirectRouter.isDirectQuestionShape("打开微信"))
        // 内容型句首正文带吗是内容
        assertFalse(DirectRouter.isDirectQuestionShape("翻译你好吗"))
        // 路由表：动作类疑问 defer 模型，只读疑问直达真查
        assertEquals(RouteKind.LET_MODEL_DECIDE,
            RoutePriority.choose(RouteFacts(
                "微信能打开吗", directHitReady = true)))
        assertEquals(RouteKind.DIRECT_TOOL,
            RoutePriority.choose(RouteFacts(
                "电量多少？", directHitReady = true,
                directReadOnly = true)))
        assertEquals(RouteKind.DIRECT_TOOL,
            RoutePriority.choose(RouteFacts(
                "能不能帮我打开微信", directHitReady = true)))
    }

    @Test fun conceptQuestionNarrowed() {
        // 请求形不再算概念疑问
        assertFalse(DirectRouter.isConceptQuestion("能不能打开微信"))
        assertFalse(DirectRouter.isConceptQuestion("可不可以关机"))
        // 句首问方式/原理仍算（直达 defer 模型）
        assertTrue(DirectRouter.isConceptQuestion("微信怎么打开"))
        assertTrue(DirectRouter.isConceptQuestion("为什么打不开"))
        assertTrue(DirectRouter.isConceptQuestion("教程在哪"))
        // 内容正文带概念词不算
        assertFalse(DirectRouter.isConceptQuestion(
            "记一下明天问他怎么去"))
        assertFalse(DirectRouter.isConceptQuestion("打开微信"))
        // 粗筛收窄：别担心不再拦，无需是明确叫停
        assertFalse(DirectRouter.isQuestionOrNegation("别担心电脑"))
        assertTrue(DirectRouter.isQuestionOrNegation("无需重启"))
        assertTrue(DirectRouter.isQuestionOrNegation("不要关电脑"))
        assertFalse(DirectRouter.isQuestionOrNegation("电脑关机"))
    }

    @Test fun negationIsListeningNotLimiting() {
        // 明确叫停仍认（照办违背指令才是问题）
        for (q in listOf("不要打开微信", "别打开微信",
                "不用打开微信了", "无需打开微信"))
            assertTrue(q, DirectRouter.isNegated(q))
        // 偏好陈述/混合指令/内容正文/例外词不算叫停
        for (q in listOf("不喜欢这张图", "不要打开微信，打开支付宝",
                "记一下别迟到", "别忘了打开微信",
                "识别一下这张图"))
            assertFalse(q, DirectRouter.isNegated(q))
        // 否定句不直达，交模型理解
        assertNull(DirectRouter.route("不要打开微信", tools))
    }

    @Test fun followUpGuardsRelaxed() {
        // 带对象名的长追问承接（原 24 字一刀切）
        assertTrue(RoutePriority.looksLikeFollowUp(
            "你刚才不是说能打开微信吗为什么现在又不行了到底怎么回事"))
        assertEquals("打开微信看看消息",
            FollowUpLogic.retryText(
                "你刚才不是说能打开微信吗为什么又不行",
                listOf("打开微信看看消息")))
        // 短任务也承接
        assertEquals("拍照", FollowUpLogic.retryText(
            "？", listOf("拍照")))
        // 叫停/纠正不是追问重试
        assertNull(FollowUpLogic.retryText(
            "算了别再试了", listOf("打开微信看看消息")))
        assertNull(FollowUpLogic.retryText(
            "不对，是李四", listOf("把张三填入口腔就诊登记")))
        // 缺权限追问交模型想绕行，不本地固定话术抢答
        val perm = PrevTask(
            taskText = "点一下确定", prevReply = "没点成",
            stuckReason = "缺无障碍权限",
            missingPermission = "无障碍", atMs = 1_000L)
        val plan = FollowUpReply.plan("怎么了", perm, 2_000L)
        assertTrue(plan is FollowUpReply.Plan.HintForModel)
        val prompt = (plan as FollowUpReply.Plan.HintForModel)
            .prompt
        assertTrue(prompt.contains("缺权限：无障碍"))
        assertTrue(prompt.contains("不用这个"))
        // 防复读话术不再让用户把原话再发一遍
        val repeated = FollowUpReply.avoidVerbatimRepeat(
            "没办成：对方应用没准备好", "没办成：对方应用没准备好")
        assertTrue(repeated.contains("不用把原话再发一遍"))
    }
}
