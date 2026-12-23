package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.ArgGapFill
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.ResultAudience
import com.xlm.aperiolite.data.FakeToolCallGuard
import com.xlm.aperiolite.tools.CodePreviewLogic
import com.xlm.aperiolite.tools.OpenAppTool
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.builtinPackDevicectl
import com.xlm.aperiolite.tools.builtinPackDisplayctl
import com.xlm.aperiolite.tools.parseModelCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-23 真机截图三问题：
 * 1. 「打开手电」截断句报「手电筒还差要处理的内容」；
 * 2. 【直达执行·手电筒】/【直达执行失败·开应用】上屏；
 * 3. 「打开虚拟屏微信」被当开应用找「虚拟屏微信」。
 */
class DirectFix20261223Test {

    private fun fake(en: String, name: String = en): Tool =
        object : Tool {
            override val name = name
            override val nameEn = en
            override val description = en
            override val paramsSchema =
                """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}"""
            override val risk = Risk.CONFIRM
            override fun match(text: String) = false
            override fun describe(text: String) = en
            override fun run(ctx: Context, text: String) =
                ToolResult(true, en)
        }

    private fun realSwitchTools(): List<Tool> =
        builtinPackDevicectl().second.tools() +
            builtinPackDisplayctl().second.tools()

    @Test fun truncatedSwitchesRouteDirect() {
        val tools = listOf(OpenAppTool()) + realSwitchTools()
        val cases = mapOf(
            "打开手电" to "flashlight",
            "关闭手电" to "flashlight",
            "开手电" to "flashlight",
            "关手电" to "flashlight",
            "把手电打开" to "flashlight",
            "把手电关掉" to "flashlight",
            "打开闪光" to "flashlight",
            "关闪光" to "flashlight",
            "开闪光灯" to "flashlight",
            "打开无线" to "wifi_switch",
            "关无线" to "wifi_switch",
            "把无线打开" to "wifi_switch",
            "打开Wi-Fi" to "wifi_switch",
            "音量调高" to "volume",
            "声音调低" to "volume",
            "把音量调高" to "volume",
            "亮度调高" to "screen_brightness",
            "亮度调低" to "screen_brightness",
            "亮度亮一点" to "screen_brightness",
            "把亮度调低" to "screen_brightness")
        for ((text, want) in cases)
            assertEquals(text, want,
                DirectRouter.route(text, tools)?.nameEn)
        // 日常话不误触发截断形状
        val flash = tools.first { it.nameEn == "flashlight" }
        assertFalse(flash.match("手电筒没电了"))
        assertFalse(flash.match("打开手电筒吗"))
        assertFalse(OpenAppTool().match("打开闪光"))
        assertFalse(OpenAppTool().match("打开无线"))
    }

    @Test fun noArgSwitchNeverAsksForContent() {
        // 缺参话术不套无参开关：只问方向
        val ask = ArgGapFill.askForOneGap("手电筒",
            listOf("text"), "flashlight")
        assertFalse("要处理的内容" in ask)
        assertTrue("打开还是关上" in ask)
        assertFalse("要处理的内容" in
            ArgGapFill.askForOneGap("手电筒", listOf("text")))
        assertTrue("调大还是调小" in ArgGapFill.askForOneGap(
            "音量", listOf("text"), "volume"))
        // 非开关工具原话术不变
        assertTrue("要处理的内容" in ArgGapFill.askForOneGap(
            "登记", listOf("text"), "record_entry"))
        // 模型空参选开关：按原话方向补规范指令真办
        val tools = listOf(fake("flashlight", "手电筒"),
            fake("volume", "音量"))
        val on = parseModelCall(tools, "flashlight", "{}",
            "打开手电")
        assertEquals("打开手电筒", on.text)
        val off = parseModelCall(tools, "flashlight", "{}",
            "太亮了关掉吧")
        assertEquals("关闭手电筒", off.text)
        val vol = parseModelCall(tools, "volume", "{}",
            "声音太小了")
        assertEquals("音量调大", vol.text)
        // 音量没方向不猜：落只问方向，不报缺内容
        val volAsk = parseModelCall(tools, "volume", "{}",
            "音量")
        assertTrue(volAsk.argFailed)
        assertFalse("要处理的内容" in volAsk.askText)
        assertTrue("调大还是调小" in volAsk.askText)
    }

    @Test fun directLabelNotOnScreenButKeptInternal() {
        assertEquals("手电筒打开了", ResultAudience.forScreen(
            "【直达执行·手电筒】手电筒打开了"))
        assertEquals("没找到应用「微信」",
            ResultAudience.forScreen(
                "【直达执行失败·开应用】没找到应用「微信」"))
        // 队列标注+计数：标注剥掉，编号结果保留
        val queue = ResultAudience.forScreen(
            "【直达执行·有失败·手电筒、开应用】" +
                "（成功 1 件，失败 1 件）" +
                "1. 「手电筒」手电筒打开了\n" +
                "2. 「开应用」失败：没找到")
        assertFalse("直达执行" in queue)
        assertTrue("手电筒打开了" in queue)
        assertTrue("失败：没找到" in queue)
        // 代码块里的标注字样是代码，一字不动
        val code = "```\n【直达执行·示例】\n```"
        assertEquals(code, ResultAudience.forScreen(code))
        // 防仿冒校验保留：模型正文带标注照样认出来
        assertTrue(FakeToolCallGuard.hasDirectLabel(
            "【直达执行·删文件】已删除 12 个"))
        assertTrue(FakeToolCallGuard.looksLike(
            "【直达执行·删文件】已删除 12 个", "删文件"))
        // 内部标记拆分：存盘留标记，上屏只给正文
        val (label, body) = FakeToolCallGuard.splitDirectLabel(
            "【直达执行失败·开应用】没找到应用「微信」")
        assertEquals("【直达执行失败·开应用】", label)
        assertEquals("没找到应用「微信」", body)
        val (noLabel, plain) =
            FakeToolCallGuard.splitDirectLabel("手电筒打开了")
        assertEquals("", noLabel)
        assertEquals("手电筒打开了", plain)
        // 喂模型的历史清洗仍剥标注断模仿链
        assertFalse("直达执行" in FakeToolCallGuard
            .sanitizeAssistantHistory(
                "【直达执行·手电筒】手电筒打开了"))
    }

    @Test fun virtualScreenOpenAppStripsPrefix() {
        val tool = OpenAppTool()
        for (text in listOf("打开虚拟屏微信", "打开虚拟屏里的微信",
            "在虚拟屏打开微信", "虚拟屏打开微信",
            "用虚拟屏打开微信", "把虚拟屏微信打开",
            "把微信在虚拟屏打开", "打开预览屏微信")) {
            assertTrue(text, tool.match(text))
            assertTrue(text, tool.hasVirtualContext(text))
            assertEquals(text, "在虚拟屏打开应用「微信」",
                tool.describe(text))
        }
        // 光打开虚拟屏不抢：落当前屏幕工具
        assertFalse(tool.match("打开虚拟屏"))
        assertFalse(tool.hasVirtualContext("打开虚拟屏"))
        // 虚拟屏跑代码/效果不抢：代码预览语境
        assertFalse(tool.match("打开虚拟屏跑个烟花代码"))
        assertFalse(tool.match("打开虚拟屏烟花"))
        assertTrue(CodePreviewLogic.isRequest("打开虚拟屏烟花"))
        assertFalse(CodePreviewLogic.isRequest("打开虚拟屏微信"))
        // 直达路由：虚拟屏微信走开应用，不找「虚拟屏微信」
        val tools = listOf(OpenAppTool(), fake("screen", "当前屏幕"))
        assertEquals("open_app",
            DirectRouter.route("打开虚拟屏微信", tools)?.nameEn)
        assertEquals("open_app",
            DirectRouter.route("在虚拟屏打开微信", tools)?.nameEn)
        // 模型路径：只给应用名也带回虚拟屏语境
        val call = parseModelCall(tools, "open_app",
            """{"app":"微信"}""", "打开虚拟屏微信")
        assertEquals("打开虚拟屏微信", call.text)
        val call2 = parseModelCall(tools, "open_app", "{}",
            "在虚拟屏打开微信")
        assertEquals("在虚拟屏打开微信", call2.text)
    }
}
