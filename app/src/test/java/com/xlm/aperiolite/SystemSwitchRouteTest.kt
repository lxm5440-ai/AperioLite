package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.tools.OpenAppTool
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 真机翻车固化：打开手电筒被当开应用找手电筒。 */
class SystemSwitchRouteTest {

    private fun fake(en: String): Tool = object : Tool {
        override val name = en
        override val nameEn = en
        override val description = en
        override val paramsSchema = "{}"
        override val risk = Risk.CONFIRM
        override fun match(text: String) = true
        override fun describe(text: String) = en
        override fun run(ctx: Context, text: String) =
            ToolResult(true, en)
    }

    @Test fun systemSwitchesRouteToRealToolsNotOpenApp() {
        val tools = listOf(OpenAppTool(), fake("flashlight"),
            fake("wifi_switch"), fake("dnd_bluetooth"),
            fake("screen_brightness"), fake("volume"))
        val cases = mapOf(
            "打开手电筒" to "flashlight",
            "把手电筒打开" to "flashlight",
            "把手电筒关掉" to "flashlight",
            "打开一下手电筒" to "flashlight",
            "打开闪光灯" to "flashlight",
            "打开WiFi" to "wifi_switch",
            "把WiFi关掉" to "wifi_switch",
            "关闭无线网" to "wifi_switch",
            "打开蓝牙" to "dnd_bluetooth",
            "把蓝牙打开" to "dnd_bluetooth",
            "开蓝牙" to "dnd_bluetooth",
            "打开勿扰" to "dnd_bluetooth",
            "亮度调到50" to "screen_brightness",
            "亮度调大" to "screen_brightness",
            "把亮度调小" to "screen_brightness",
            "音量调大" to "volume",
            "把音量调到30" to "volume")
        for ((text, want) in cases)
            assertEquals(text, want, DirectRouter.route(text, tools)?.nameEn)
    }

    @Test fun openAppRejectsSystemSwitchNames() {
        val tool = OpenAppTool()
        for (text in listOf("打开手电筒", "把手电筒打开", "打开WiFi",
            "打开蓝牙", "打开勿扰", "打开飞行模式", "打开热点"))
            assertFalse(text, tool.match(text))
        assertTrue(tool.match("打开微信"))
        assertTrue(tool.match("把微信打开"))
    }
}
