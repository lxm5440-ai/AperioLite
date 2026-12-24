package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.ArgGapFill
import com.xlm.aperiolite.core.AssistPrompt
import com.xlm.aperiolite.core.FollowUpReply
import com.xlm.aperiolite.core.ModelShortlist
import com.xlm.aperiolite.core.PrevTask
import com.xlm.aperiolite.core.ReceiptCheck
import com.xlm.aperiolite.core.ReceiptVerdict
import com.xlm.aperiolite.core.RouteFacts
import com.xlm.aperiolite.core.RouteKind
import com.xlm.aperiolite.core.RoutePriority
import com.xlm.aperiolite.core.TurnMaterial
import com.xlm.aperiolite.tools.CodePreviewLogic
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gemini 六块（模型是主、工具辅助）借思路自研并入的
 * 回归：零命中不塞工具/疑问不抢答/问号追问交模型/
 * 参数不悄塞旧素材/回执误判修/预览保存导出放行/
 * 问屏幕只提示不擅发。预览断网与路径防绕过在
 * CodePreviewActivity（Android 层），这里测纯逻辑面。
 */
class ModelFirstSixTest {

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        override val description: String = ""
    ) : Tool {
        override val risk: Risk = Risk.CONFIRM
        override val paramsSchema =
            "{\"type\":\"object\",\"properties\":{}}"
        override fun match(text: String): Boolean = false
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            ToolResult(true, "已办")
    }

    @Test fun pureChatNoDiverseFillNoTools() {
        val tools = listOf(
            FakeTool("打开应用", "open_app", "打开应用"),
            FakeTool("联网搜索", "web_search", "搜索"),
            FakeTool("蓝牙", "bluetooth_manage", "蓝牙配对"),
            FakeTool("生成图片", "generate_image", "生成图片"),
            FakeTool("找文件", "find_file", "查找文件"))
        // 2026-12-24 模型为主：纯寒暄照挂工具+补候选，
        // 用不用由模型决定，规则不替它决定
        val sel = ModelShortlist.pick("你好", tools)
        assertTrue(sel.pickedCount > 0)
        assertTrue(ModelShortlist.shouldExposeTools("你好"))
        assertTrue(ModelShortlist.shouldExposeTools("谢谢"))
        // 带附件/办事/疑问照常挂工具
        assertTrue(ModelShortlist.shouldExposeTools("你好", true))
        assertTrue(ModelShortlist.shouldExposeTools("帮我打开微信"))
        assertTrue(ModelShortlist.shouldExposeTools("今天天气怎么样"))
    }

    @Test fun questionFormNotDirectTool() {
        assertEquals(RouteKind.LET_MODEL_DECIDE,
            RoutePriority.choose(RouteFacts(
                "微信能打开吗", directHitReady = true)))
        // 请求形不是疑问，照常直达不绕模型
        assertEquals(RouteKind.DIRECT_TOOL,
            RoutePriority.choose(RouteFacts(
                "能不能帮我打开微信", directHitReady = true)))
        assertEquals(RouteKind.DIRECT_TOOL,
            RoutePriority.choose(RouteFacts(
                "打开微信", directHitReady = true)))
        // modelFirst=false 保留旧直达
        assertEquals(RouteKind.DIRECT_TOOL,
            RoutePriority.choose(RouteFacts(
                "微信能打开吗", directHitReady = true,
                modelFirst = false)))
        // 硬边界不受 modelFirst 影响
        assertEquals(RouteKind.REFUSE_DESTRUCTIVE,
            RoutePriority.choose(RouteFacts(
                "打开微信", directHitReady = true,
                destructiveSystemOp = true)))
    }

    @Test fun pureQuestionMarkGoesToModel() {
        val prev = PrevTask(
            taskText = "把张三填入口腔就诊登记",
            prevReply = "没填入：对方应用没准备好",
            stuckReason = "对方应用没准备好", atMs = 1_000L)
        val r = FollowUpReply.plan("？", prev, 2_000L)
        assertTrue(r is FollowUpReply.Plan.HintForModel)
        assertTrue((r as FollowUpReply.Plan.HintForModel)
            .prompt.contains("对方应用没准备好"))
        // 旧本地直答保留在 modelFirst=false
        assertTrue(FollowUpReply.plan("？", prev, 2_000L,
            modelFirst = false)
            is FollowUpReply.Plan.AnswerHere)
        // 明确缺权限也交模型想绕行（2026-12-24 模型
        // 为主），不本地固定话术断言绕不过去抢答
        val perm = prev.copy(missingPermission = "无障碍")
        val permPlan = FollowUpReply.plan("？", perm, 2_000L)
        assertTrue(permPlan is FollowUpReply.Plan.HintForModel)
        assertTrue((permPlan as FollowUpReply.Plan.HintForModel)
            .prompt.contains("缺权限：无障碍"))
    }

    @Test fun recentMaterialRiskGate() {
        // 本地加工类可补最近一份并回显；外发类没明说不补
        assertTrue(ArgGapFill.recentFallbackAllowed(
            "去水印", "remove_watermark"))
        assertFalse(ArgGapFill.recentFallbackAllowed(
            "把合同发出去", "share_file"))
        assertFalse(ArgGapFill.recentFallbackAllowed(
            "删掉那个", "delete_files"))
        assertFalse(ArgGapFill.recentFallbackAllowed(
            "上传", "browser_upload"))
        // 明说指代一律可补
        assertTrue(ArgGapFill.recentFallbackAllowed(
            "把上一份发出去", "share_file"))
        assertTrue(ArgGapFill.recentFallbackAllowed(
            "这张去水印", "remove_watermark"))
        // fill 层：关掉时不塞旧素材、缺参如实报
        val mat = TurnMaterial(lastImagePath = "/tmp/old.jpg")
        val off = ArgGapFill.fill(JSONObject(),
            setOf("imagePath"), mat, allowRecentFallback = false)
        assertEquals(listOf("imagePath"), off.stillMissing)
        val on = ArgGapFill.fill(JSONObject(),
            setOf("imagePath"), mat)
        assertEquals("/tmp/old.jpg",
            on.args.optString("imagePath"))
    }

    @Test fun receiptZeroErrorAndEcho() {
        // 零错误写法不误判失败
        for (t in listOf("已保存，errorCode=0", "错误0个，已登记",
                "失败0次，已保存", "no errors, saved ok 已保存",
                "errors=0 已写入", "0个错误，已保存"))
            assertEquals(t, ReceiptVerdict.VERIFIED,
                ReceiptCheck.verify(t))
        // 只有零错误、没办成证据：还没确认，不假报
        assertEquals(ReceiptVerdict.UNVERIFIED,
            ReceiptCheck.verify("errorCode=0"))
        // 英文词边界：terror 含 error 子串不是失败
        assertEquals(ReceiptVerdict.UNVERIFIED,
            ReceiptCheck.verify("terror movie list"))
        assertEquals(ReceiptVerdict.FAILED,
            ReceiptCheck.verify("save error"))
        // 纯回显不算办成；真回读到内容算核实
        assertEquals(ReceiptVerdict.UNVERIFIED,
            ReceiptCheck.verify("收到：张三，准备检查",
                contentHint = "张三"))
        assertEquals(ReceiptVerdict.VERIFIED,
            ReceiptCheck.verify("结果：张三 13800000000",
                contentHint = "张三 13800000000"))
    }

    @Test fun codePreviewSaveExportAllowed() {
        // 同时要运行和保存/导出：write_file 不误拦
        for (u in listOf("跑个烟花代码并保存成文件",
                "运行这段代码，导出文件",
                "预览一下，再另存一份"))
            assertFalse(u, CodePreviewLogic.isIrrelevantCall(
                "write_file", "{\"text\":\"x\"}", u))
        // 没说保存仍拦乱调
        assertTrue(CodePreviewLogic.isIrrelevantCall(
            "write_file", "{}", "虚拟屏跑个烟花代码"))
    }

    @Test fun screenQuestionHintOnly() {
        for (q in listOf("这页什么意思", "当前屏幕上写的啥",
                "帮我回一下这条消息", "这段话翻译一下这里"))
            assertTrue(q, AssistPrompt.looksLikeScreenQuestion(q))
        for (q in listOf("今天天气怎么样", "帮我打开微信", ""))
            assertFalse(q, AssistPrompt.looksLikeScreenQuestion(q))
        // 只提示不擅发：prepare 没勾开关时 prompt 不带屏幕
        val ask = AssistPrompt.prepare(null, "这页什么意思",
            "屏幕秘密文字", attachScreen = false,
            history = emptyList())!!
        assertEquals(0, ask.attachedChars)
        assertFalse(ask.prompt.contains("屏幕秘密文字"))
    }
}
