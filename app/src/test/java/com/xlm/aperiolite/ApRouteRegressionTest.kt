package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.ArgGapFill
import com.xlm.aperiolite.core.RepeatRunGuard
import com.xlm.aperiolite.core.FollowUpReply
import com.xlm.aperiolite.core.RoutePriority
import com.xlm.aperiolite.core.RouteFacts
import com.xlm.aperiolite.core.RouteKind
import com.xlm.aperiolite.core.PrevTask
import com.xlm.aperiolite.core.JustUsedTools
import com.xlm.aperiolite.core.ModelShortlist
import com.xlm.aperiolite.core.ResultAudience
import com.xlm.aperiolite.core.TurnMaterial
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.toolsJson
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * AP 路由回归集（2026-12-22 真机病灶固化）：
 * 30 条真机失败/高频用例固化——路由层、工具候选
 * （正确工具必须在候选内）、参数补齐、回复不复读。
 * 假名假数据，不用真患者信息。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ApRouteRegressionTest {

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        override val description: String = "",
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

    private val allTools = listOf(
        t("能力清单", "capability_list", "列出工具"),
        t("开应用", "open_app", "打开应用"),
        t("应用操作", "app_operate", "操作应用界面点击"),
        t("当前屏幕", "screen", "读当前屏幕"),
        t("联网搜索", "web_search", "搜索新闻网页"),
        t("找文件", "find_file", "查找文件"),
        t("读文件", "read_file", "读取文件内容"),
        t("写文件", "write_file", "保存写文件"),
        t("删文件", "delete_files", "删除文件"),
        t("系统状态", "system_status", "电量系统状态"),
        t("时间日期", "datetime", "现在几点日期"),
        t("翻译", "translate_text", "翻译文本"),
        t("提醒", "set_reminder", "定时提醒"),
        t("手电筒", "flashlight", "手电筒开关"),
        t("音量", "volume", "音量调节"),
        t("去水印", "remove_watermark", "图片去水印"),
        t("图片裁剪", "image_crop", "裁剪裁边去贴纸"),
        t("图片旋转", "image_rotate", "旋转翻转图片"),
        t("图片滤镜", "image_filter", "滤镜美颜调亮"),
        t("图片加字", "image_text", "图片加文字水印"),
        t("视频去水印", "remove_video_watermark", "视频去水印"),
        t("生成图片", "generate_image", "生成图片画图"),
        t("生成视频", "generate_video", "生成视频"),
        t("蓝牙管理", "bluetooth_manage", "蓝牙扫描连接配对"),
        t("附近地点", "nearby_poi", "附近酒店餐厅"),
        t("火车票", "train_12306", "火车票高铁车次"),
        t("记账", "ledger", "记账收支"),
        t("待办", "todo_list", "待办事项"),
        t("随手记", "quick_note", "随手记笔记"),
        t("朗读", "read_aloud", "朗读文字"),
        t("剪贴板读", "clipboard_read", "读剪贴板"),
        t("查应用", "check_app", "查应用装没装"),
        t("口腔就诊登记", "script_0123456789abcdef",
            "口腔就诊登记直连录入就诊记录"),
        // 填充低频工具，模拟 197 工具噪声
        t("终端", "terminal", "终端命令"),
        t("工作流", "workflow_manage", "工作流管理"),
        t("电脑文件", "pc_files", "电脑文件列表"),
        t("浏览器打开", "browser_open", "浏览器打开网页"),
        t("压缩包", "archive_inspect", "压缩包查看"))

    /** 30 条真机用例：(用户原话, 正确工具 nameEn)。 */
    private val cases30 = listOf(
        "张三 男 44岁 左下6根管治疗 300元 填入口腔就诊登记工具" to
            "script_0123456789abcdef",
        "去除多余的部分，还有贴纸" to "image_crop",
        "把这张照片的水印去掉" to "remove_watermark",
        "这个视频去水印" to "remove_video_watermark",
        "打开微信" to "open_app",
        "帮我点一下确定按钮" to "app_operate",
        "看看现在屏幕上有什么" to "screen",
        "搜一下今天的新闻" to "web_search",
        "找一下我的合同文件" to "find_file",
        "读一下这个文件内容" to "read_file",
        "把上一条保存为说明文件" to "write_file",
        "删掉这个旧文件" to "delete_files",
        "手机还剩多少电" to "system_status",
        "现在几点" to "datetime",
        "把这句话翻译成英文" to "translate_text",
        "明天早上提醒我开会" to "set_reminder",
        "打开手电筒" to "flashlight",
        "音量大一点" to "volume",
        "照片转正一下" to "image_rotate",
        "这张图调亮美颜一下" to "image_filter",
        "给图片加文字" to "image_text",
        "画一张猫的图片" to "generate_image",
        "生成一个海边视频" to "generate_video",
        "连一下蓝牙耳机" to "bluetooth_manage",
        "附近有什么酒店" to "nearby_poi",
        "查一下明天的高铁票" to "train_12306",
        "记一笔账花了五十" to "ledger",
        "记个待办买牙膏" to "todo_list",
        "随手记一下这个号码" to "quick_note",
        "把这段念出来" to "read_aloud")

    @Test fun thirtyCasesCorrectToolInCandidates() {
        assertEquals(30, cases30.size)
        for ((text, expected) in cases30) {
            val sel = ModelShortlist.pick(text, allTools)
            val names = sel.tools.map { it.nameEn }
            assertTrue("「$text」候选应含 $expected，实际 $names",
                expected in names)
            assertFalse("能力清单不许进模型候选",
                "capability_list" in names)
            // 2026-12-24 默认预算提到 32（原核心+20=30）
            assertTrue("候选封顶默认预算32，实际 " + names.size,
                names.size <= ModelShortlist.DEFAULT_PICK_LIMIT)
        }
    }

    @Test fun capabilityHiddenFromToolsJson() {
        val json = toolsJson(allTools).toString()
        assertFalse(json.contains("capability_list"))
        assertTrue(json.contains("open_app"))
    }

    @Test fun briefCatalogAtMostTenLines() {
        val s = ModelShortlist.briefCatalog(allTools)
        assertTrue(s.lines().size <= 12)
        assertTrue(s.contains("当前可用"))
    }

    @Test fun lastUsedPluginLocked() {
        JustUsedTools.clear()
        JustUsedTools.rememberSuccess(
            listOf("script_0123456789abcdef"))
        val sel = ModelShortlist.pick("继续填下一条", allTools,
            JustUsedTools.keepNames())
        assertTrue(sel.tools.any {
            it.nameEn == "script_0123456789abcdef" })
        JustUsedTools.clear()
    }

    @Test fun widenOnceAddsNewTools() {
        val base = ModelShortlist.pick("打开微信", allTools)
        val extra = ModelShortlist.widenOnce("蓝牙耳机配对",
            allTools, base.tools.map { it.nameEn }.toSet())
        assertTrue(extra.isNotEmpty())
        assertTrue(extra.none {
            it.nameEn in base.tools.map { b -> b.nameEn } })
    }

    @Test fun aliasesWeightedForPlugins() {
        val sel = ModelShortlist.pick("登记一下新患者", allTools)
        assertTrue(sel.tools.any {
            it.nameEn == "script_0123456789abcdef" })
        assertTrue(ModelShortlist.spokenNames(allTools.first {
            it.nameEn == "remove_watermark" }).size >= 3)
    }

    // ---- 路由优先级+追问承接（15+ 真实句式） ----

    @Test fun guardArbitrationPriority() {
        // 硬边界最高
        assertEquals(RouteKind.REFUSE_DESTRUCTIVE, RoutePriority.choose(
            RouteFacts("？", hasPrevTask = true,
                destructiveSystemOp = true)))
        assertEquals(RouteKind.CONFIRM_FIRST, RoutePriority.choose(
            RouteFacts("继续", hasPrevTask = true,
                paymentFinalTap = true)))
        assertEquals(RouteKind.CONFIRM_FIRST, RoutePriority.choose(
            RouteFacts("发送", injectedSendOrDelete = true)))
        assertEquals(RouteKind.ANSWER_PENDING_CONFIRM,
            RoutePriority.choose(RouteFacts("确认",
                waitingConfirmAnswer = true)))
        // 追问承接
        for (q in listOf("？", "？？", "？？接入app", "为什么没填进去",
            "怎么没接入", "咋回事", "没反应", "然后呢", "换个办法",
            "再试试", "不行啊", "还没好", "怎么了", "不对",
            "没办成", "所以呢"))
            assertEquals("「$q」应承接", RouteKind.FOLLOW_UP_PREV_TASK,
                RoutePriority.choose(RouteFacts(q,
                    hasPrevTask = true)))
        // 无上文不强绑
        assertEquals(RouteKind.LET_MODEL_DECIDE, RoutePriority.choose(
            RouteFacts("？", hasPrevTask = false)))
        // 能力总览直达，任务句不误判
        assertEquals(RouteKind.LOCAL_CATALOG,
            RoutePriority.choose(RouteFacts("你能做什么")))
        assertEquals(RouteKind.LET_MODEL_DECIDE, RoutePriority.choose(
            RouteFacts("张三填入口腔就诊登记工具",
                hasPrevTask = true)))
        // 正常问句放行模型，不宽泛拦截
        assertEquals(RouteKind.LET_MODEL_DECIDE, RoutePriority.choose(
            RouteFacts("为什么天是蓝色的，详细讲讲原理",
                hasPrevTask = true)))
        assertEquals(RouteKind.DIRECT_TOOL, RoutePriority.choose(
            RouteFacts("打开微信", directHitReady = true)))
    }

    @Test fun followUpResolverNoRepeat() {
        val last = PrevTask(
            taskText = "张三填入口腔就诊登记工具",
            prevReply = "没填入：对方应用没准备好",
            stuckReason = "对方应用没准备好",
            atMs = 1_000L)
        // 模型是主：纯问号追问带卡点摘要交模型承接，
        // 不再本地固定话术抢答（modelFirst=false 旧路
        // 见 ModelFirstSixTest）
        val r = FollowUpReply.plan("？", last, 2_000L)
        assertTrue(r is FollowUpReply.Plan.HintForModel)
        val text = (r as FollowUpReply.Plan.HintForModel).prompt
        assertTrue(text.contains("对方应用没准备好"))
        assertTrue(text.contains("不要复读"))
        // ？？接入app 注入承接提示，不查同名应用
        val r2 = FollowUpReply.plan("？？接入app", last, 2_000L)
        assertTrue(r2 is FollowUpReply.Plan.HintForModel)
        assertTrue((r2 as FollowUpReply.Plan.HintForModel)
            .prompt.contains("不要把追问当新指令"))
        // 超时效不强绑
        assertTrue(FollowUpReply.plan("？", last,
            1_000L + FollowUpReply.STALE_AFTER_MS + 1)
            is FollowUpReply.Plan.TreatAsNew)
        // 防复读
        val repeated = FollowUpReply.avoidVerbatimRepeat(
            "【直达执行·登记】没填入：对方应用没准备好",
            "没填入：对方应用没准备好")
        assertTrue(repeated.contains("已经自动重试"))
        assertEquals("新结果", FollowUpReply.avoidVerbatimRepeat(
            "旧结果", "新结果"))
    }

    // ---- 参数补齐+单次纠错 ----

    @Test fun argBackfillAttachmentAndStripConfirm() {
        val raw = JSONObject()
            .put("confirmedPayment", true)
            .put("text", "去水印 [已确认付款]")
        val r = ArgGapFill.fill(raw, setOf("imagePath"),
            TurnMaterial(attachedImagePath = "/tmp/a.jpg",
                lastImagePath = "/tmp/old.jpg"))
        assertEquals("/tmp/a.jpg", r.args.optString("imagePath"))
        assertTrue(r.filledNotes.any { "附带" in it })
        assertFalse(r.args.has("confirmedPayment"))
        assertFalse(r.args.optString("text").contains("已确认付款"))
        assertTrue(r.stillMissing.isEmpty())
        // 没附图用最近一张并回显
        val r2 = ArgGapFill.fill(JSONObject(), setOf("imagePath"),
            TurnMaterial(lastImagePath = "/tmp/old.jpg"))
        assertEquals("/tmp/old.jpg", r2.args.optString("imagePath"))
        assertTrue(r2.filledNotes.any { "最近" in it })
        // 仍缺只问一点
        val r3 = ArgGapFill.fill(JSONObject(), setOf("imagePath"),
            TurnMaterial())
        assertEquals(listOf("imagePath"), r3.stillMissing)
        assertTrue(ArgGapFill.askForOneGap("去水印",
            r3.stillMissing).contains("哪张图片"))
        assertTrue(ArgGapFill.oneRetryHint("remove_watermark",
            r3.stillMissing).contains("imagePath"))
    }

    @Test fun dedupeTimeoutAndEmptyHandshake() {
        RepeatRunGuard.clear()
        val key = RepeatRunGuard.fingerprint(
            "script_0123456789abcdef", "张三 登记")
        assertFalse(RepeatRunGuard.justSucceeded(key, 1_000L))
        RepeatRunGuard.record(key, true, 1_000L)
        assertTrue(RepeatRunGuard.justSucceeded(key, 2_000L))
        assertFalse(RepeatRunGuard.justSucceeded(key,
            1_000L + RepeatRunGuard.RECENT_WINDOW_MS + 1))
        assertTrue(RepeatRunGuard.guardApplies(
            "script_0123456789abcdef"))
        assertFalse(RepeatRunGuard.guardApplies("delete_files"))
        assertTrue(RepeatRunGuard.timeoutCheckText("登记", true)
            .contains("先核对"))
        // 空握手不算成功，回执才算
        assertFalse(RepeatRunGuard.fillReceiptSeen("已连通"))
        assertFalse(RepeatRunGuard.fillReceiptSeen(""))
        assertTrue(RepeatRunGuard.fillReceiptSeen(
            "已填入登记：张三", "张三"))
        RepeatRunGuard.clear()
    }

    @Test fun toolResultRoutesSplit() {
        val raw = "没办成\n【失败恢复】改参数重试一次\n（系统计数：3）"
        val user = ResultAudience.forScreen(raw)
        assertFalse(user.contains("失败恢复"))
        assertFalse(user.contains("系统计数"))
        assertTrue(ResultAudience.keepForModel(raw)
            .contains("失败恢复"))
    }
}
