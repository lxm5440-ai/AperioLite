package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.ArgNormalize
import com.xlm.aperiolite.core.AutoToolRouter
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.FollowUpReply
import com.xlm.aperiolite.core.ModelShortlist
import com.xlm.aperiolite.core.PrevTask
import com.xlm.aperiolite.core.RoutePriority
import com.xlm.aperiolite.tools.OpenAppTool
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.isCapabilityListRequest
import com.xlm.aperiolite.tools.modelCallBlockReason
import com.xlm.aperiolite.tools.parseAppOperateText
import com.xlm.aperiolite.tools.toolFromModelCall
import com.xlm.aperiolite.tools.toolQueueItemsFromCalls
import com.xlm.aperiolite.ui.isCallScreenQuestion
import com.xlm.aperiolite.ui.parseWakeToolCalls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 指令理解批（2026-12-24 用户：发的指令 AP 看不懂或
 * 操作不了）：口语指令逐条自测——否定分句、疑问祈使、
 * 概念词正文、追问看成败、复合句、看屏让位、短名单
 * 上下文、底部窗 tool_calls 解析。同指令自己验证，
 * 不靠用户真机逐个撞。
 */
class InstructionUnderstandingTest {

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        override val risk: Risk,
        private val words: List<String>
    ) : Tool {
        override val description: String =
            name + " " + words.joinToString(" ")
        override val paramsSchema =
            "{\"type\":\"object\",\"properties\":{}}"
        override fun match(text: String): Boolean =
            words.any { it in text }
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            ToolResult(true, name)
    }

    @Test fun negationOnlyBlocksItsClause() {
        // 内容里的别/不要是被记/被搜的东西，不是叫停
        for (t in listOf("记一下别迟到", "提醒我明天别忘带伞",
                "搜索不要钱的游戏", "翻译一下别走",
                "记一下明天问他怎么去")) {
            assertFalse(t, DirectRouter.isNegated(t))
            assertTrue(t, modelCallBlockReason(t,
                "quick_note").isEmpty())
        }
        // 混合指令：肯定分句办，被否定那件不办
        assertFalse(DirectRouter.isNegated(
            "不要打开微信，打开支付宝"))
        assertTrue(modelCallBlockReason(
            "不要打开微信，打开支付宝", "open_app").isEmpty())
        assertTrue(modelCallBlockReason(
            "打开微信，不要删除文件", "open_app").isEmpty())
        assertTrue(modelCallBlockReason(
            "打开微信，不要删除文件",
            "delete_files").isNotEmpty())
        // 单分句叫停仍拦
        assertTrue(DirectRouter.isNegated("不要打开微信"))
        assertTrue(modelCallBlockReason("不要打开微信",
            "open_app").isNotEmpty())
        assertTrue(DirectRouter.isNegated("别打开微信"))
    }

    @Test fun imperativeQuestionFormIsRequest() {
        for (t in listOf("打开微信行不行", "打开微信好吗",
                "打开微信可以吗", "能不能打开微信",
                "能打开微信吗", "可不可以打开微信",
                "开手电筒？", "下一首？", "把手电筒打开行不行",
                "打开微信？")) {
            assertTrue(t, modelCallBlockReason(t,
                "open_app").isEmpty())
        }
        // 2026-12-24 疑问不硬拦模型：问状态/问方式也
        // 交模型判断讲解还是直接办；直达防抢答窄形状
        // 仍认这些形状 defer 给模型（不本地抢答）
        for (t in listOf("微信能打开吗", "打开微信了吗",
                "这样行不行", "微信怎么打开")) {
            assertTrue(t, modelCallBlockReason(t,
                "open_app").isEmpty())
            assertTrue(t,
                DirectRouter.isDirectQuestionShape(t))
        }
    }

    @Test fun conceptWordsInContentAreNotQuestions() {
        assertFalse(DirectRouter.isConceptQuestion(
            "记一下明天问他怎么去"))
        assertFalse(DirectRouter.isConceptQuestion(
            "翻译一下为什么他没来"))
        assertFalse(DirectRouter.isConceptQuestion(
            "提醒我明天问张三为什么没来"))
        assertTrue(DirectRouter.isConceptQuestion(
            "微信怎么打开"))
        assertTrue(DirectRouter.isConceptQuestion(
            "翻译怎么说"))
    }

    @Test fun followUpNeedsFailureEvidence() {
        val success = PrevTask("打开微信",
            prevReply = "已打开微信")
        assertFalse(FollowUpReply.hasFailureEvidence(success))
        assertTrue(FollowUpReply.plan("不行", success, 2_000L)
            is FollowUpReply.Plan.TreatAsNew)
        assertTrue(FollowUpReply.plan("？", success, 2_000L)
            is FollowUpReply.Plan.TreatAsNew)
        val failed = PrevTask("打开微信",
            prevReply = "没办成：没找到微信",
            stuckReason = "没找到微信")
        assertTrue(FollowUpReply.hasFailureEvidence(failed))
        assertFalse(FollowUpReply.plan("？", failed, 2_000L)
            is FollowUpReply.Plan.TreatAsNew)
        // 弱追问连说整句承接
        assertTrue(RoutePriority.looksLikeFollowUp(
            "换个办法再试试"))
        assertTrue(RoutePriority.looksLikeFollowUp(
            "怎么还没好？"))
    }

    @Test fun compositeAndOpenAppTail() {
        val status = FakeTool("系统状态", "system_status",
            Risk.SAFE, listOf("电量"))
        val open = OpenAppTool()
        // 无标点多件事拆两段逐个办
        val all = DirectRouter.routeAll("查电量打开微信",
            listOf(status, open))
        assertEquals(2, all.size)
        val all2 = DirectRouter.routeAll("打开微信查电量",
            listOf(status, open))
        assertEquals(2, all2.size)
        // 打开应用带后续动作不直达整段当应用名
        assertFalse(open.match("打开微信发消息给张三"))
        assertFalse(open.match("打开微信查电量"))
        assertTrue(open.match("打开微信"))
        assertTrue(open.match("打开微信行不行"))
        // 混合否定是多步复合：不再规则抽肯定分句抢办，
        // 整句放行模型按分句理解（模型闸门拦被否定那件）
        assertNull(DirectRouter.route(
            "不要打开微信，打开支付宝", listOf(open)))
    }

    @Test fun capabilityCompositeNotSwallowed() {
        assertFalse(isCapabilityListRequest(
            "用什么工具打开微信"))
        assertFalse(isCapabilityListRequest(
            "帮我看看有什么工具能打开微信"))
        assertFalse(isCapabilityListRequest("你能做什么菜"))
        assertTrue(isCapabilityListRequest("你能做什么"))
        assertTrue(isCapabilityListRequest("有什么工具"))
    }

    @Test fun screenQuestionYieldsToCommands() {
        for (t in listOf("打开屏幕亮度调到50", "屏幕太暗了调亮",
                "帮我看看电量", "帮我找文件报告",
                "读一下这段文字", "打开微信")) {
            assertFalse(t, isCallScreenQuestion(t))
        }
        assertTrue(isCallScreenQuestion("这个页面按钮在哪"))
        assertTrue(isCallScreenQuestion("帮我看看这个页面"))
    }

    @Test fun chatAndShortlistRecall() {
        // 2026-12-24 模型为主：闲聊也挂工具交模型判断
        assertFalse(AutoToolRouter.pureChatSkipsTools(
            "哈哈哈，笑死我了"))
        assertFalse(AutoToolRouter.pureChatSkipsTools(
            "今天心情不错"))
        assertFalse(AutoToolRouter.pureChatSkipsTools("靠你了"))
        assertFalse(AutoToolRouter.pureChatSkipsTools(
            "今天天气怎么样"))
        // 指代句带上文：删文件工具进短名单
        val del = FakeTool("删除文件", "delete_files",
            Risk.CONFIRM, listOf("删除"))
        val note = FakeTool("随手记", "quick_note",
            Risk.CONFIRM, listOf("记一下"))
        val sel = ModelShortlist.pick(
            "第二个也删了 找文件列出文件 删除文件",
            listOf(del, note), emptySet(), 12)
        assertTrue(sel.tools.any { it.nameEn == "delete_files" })
        // 口语别名召回
        val vol = FakeTool("音量", "volume", Risk.CONFIRM,
            listOf("音量"))
        val sel2 = ModelShortlist.pick("音量调大一点",
            listOf(vol, note), emptySet(), 12)
        assertTrue(sel2.tools.any { it.nameEn == "volume" })
    }

    @Test fun argArrayAndStructuredFields() {
        // browser_steps 数组参数不再判 invalid_type
        val specs = ArgNormalize.specsFromSchema(
            "{\"type\":\"object\",\"properties\":" +
                "{\"steps\":{\"type\":\"array\"}}," +
                "\"required\":[\"steps\"]}")
        val norm = ArgNormalize.normalize(
            org.json.JSONObject(
                "{\"steps\":[{\"action\":\"open\"}]}"),
            specs)
        assertTrue(norm.issues.isEmpty())
        // 结构化字段合成指令，不塞 JSON 原文
        val ledger = FakeTool("记账", "ledger",
            Risk.CONFIRM, listOf("记账"))
        val r1 = toolFromModelCall(listOf(ledger), "ledger",
            "{\"amount\":35,\"item\":\"午饭\"}",
            "午饭花了35")
        assertTrue(r1!!.second.contains("午饭"))
        assertFalse(r1.second.startsWith("{"))
        // 多文本字段不丢真内容
        val search = FakeTool("搜索", "web_search",
            Risk.SAFE, listOf("搜索"))
        val r2 = toolFromModelCall(listOf(search),
            "web_search",
            "{\"text\":\"搜索\",\"query\":\"今天油价\"}",
            "查今天油价")
        assertTrue(r2!!.second.contains("今天油价"))
        // 英文动作词回退原话
        val flash = FakeTool("手电筒", "flashlight",
            Risk.CONFIRM, listOf("手电"))
        val r3 = toolFromModelCall(listOf(flash),
            "flashlight", "{\"text\":\"on\"}", "打开手电")
        assertEquals("打开手电", r3!!.second)
        // 纯文本 arguments 不丢失
        val note = FakeTool("随手记", "quick_note",
            Risk.CONFIRM, listOf("记一下"))
        val r4 = toolFromModelCall(listOf(note),
            "quick_note", "明天开会", "记一下明天开会")
        assertTrue(r4!!.second.contains("明天开会"))
    }

    @Test fun operateVariantsAndRepeatable() {
        assertEquals("抖音" to "上滑",
            parseAppOperateText("继续上滑抖音"))
        assertEquals("抖音" to "上滑",
            parseAppOperateText("再上滑抖音"))
        assertEquals("抖音" to "上滑",
            parseAppOperateText("上滑抖音视频"))
        // 可重复动作不去重
        val media = FakeTool("媒体", "media_control",
            Risk.CONFIRM, listOf("下一首"))
        val items = toolQueueItemsFromCalls(listOf(media),
            listOf("media_control" to
                "{\"text\":\"下一首\"}",
                "media_control" to
                    "{\"text\":\"下一首\"}"),
            "下一首，下一首")
        assertEquals(2, items.size)
    }

    @Test fun wakeToolCallsParse() {
        val raw = "{\"choices\":[{\"message\":{" +
            "\"content\":null,\"tool_calls\":[{" +
            "\"function\":{\"name\":\"open_app\"," +
            "\"arguments\":\"{\\\"app\\\":\\\"微信\\\"}\"}}]}}]}"
        val calls = parseWakeToolCalls(raw, false, false)
        assertEquals(1, calls.size)
        assertEquals("open_app", calls[0].first)
        assertTrue(calls[0].second.contains("微信"))
        assertTrue(parseWakeToolCalls(
            "{\"choices\":[{\"message\":{\"content\":\"好\"}}]}",
            false, false).isEmpty())
        assertTrue(parseWakeToolCalls(
            "{\"choices\":[{\"message\":{\"content\":\"调用：{\\\"name\\\":\\\"open_app\\\",\\\"arguments\\\":{\\\"app\\\":\\\"微信\\\"}}\"}}]}",
            false, false).single().second.contains("微信"))
        assertTrue(parseWakeToolCalls(
            "{\"choices\":[{\"message\":{\"content\":\"{\\\"name\\\":\\\"open_app\\\",\\\"arguments\\\":\\\"bad\\\"}\"}}]}",
            false, false).isEmpty())
        val legacy = parseWakeToolCalls(
            "{\"choices\":[{\"message\":{\"function_call\":{" +
                "\"name\":\"open_app\",\"arguments\":\"{\\\"app\\\":\\\"微信\\\"}\"}}}]}",
            false, false)
        assertEquals(1, legacy.size)
        assertEquals("open_app", legacy[0].first)
        assertTrue(legacy[0].second.contains("微信"))
    }
}
