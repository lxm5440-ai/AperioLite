package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.ArgGapFill
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.ResultAudience
import com.xlm.aperiolite.tools.AppOperateTool
import com.xlm.aperiolite.tools.OpenAppTool
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.parseAppOperateText
import com.xlm.aperiolite.tools.parseModelCall
import com.xlm.aperiolite.ui.FloatingTaskNotification
import com.xlm.aperiolite.ui.ScreenShareLogic
import com.xlm.aperiolite.ui.VirtualScreenLogic
import com.xlm.aperiolite.ui.WakeAnswerLogic
import com.xlm.aperiolite.ui.WakeLaunchLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-23 真机追加四批：
 * 1.「上滑抖音」报还差内容；2.直达开应用前缀仍上屏
 * （唤醒窗漏剥）；3.边操作边问小欧/虚拟屏小窗操控；
 * 4.界面外呼叫小欧拉主界面，应底部窗。
 */
class AppOperateWakeShare20261223Test {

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

    @Test fun naturalOperateFormsRouteDirect() {
        val tool = AppOperateTool()
        val cases = mapOf(
            "上滑抖音" to ("抖音" to "上滑"),
            "下滑抖音" to ("抖音" to "下滑"),
            "抖音上滑" to ("抖音" to "上滑"),
            "在抖音上滑" to ("抖音" to "上滑"),
            "在抖音里上滑" to ("抖音" to "上滑"),
            "抖音里上滑" to ("抖音" to "上滑"),
            "刷抖音" to ("抖音" to "刷下一个"),
            "刷一下抖音" to ("抖音" to "刷下一个"),
            "抖音刷下一个" to ("抖音" to "刷下一个"),
            "抖音刷下一个视频" to ("抖音" to "刷下一个"),
            "抖音刷上一个" to ("抖音" to "刷上一个"),
            "左滑微信" to ("微信" to "左滑"),
            "微信右滑" to ("微信" to "右滑"),
            "帮我上滑抖音" to ("抖音" to "上滑"),
            "上滑一下抖音" to ("抖音" to "上滑"),
            "上滑抖音一下" to ("抖音" to "上滑"),
            "把抖音刷一下" to ("抖音" to "刷下一个"),
            "抖音返回" to ("抖音" to "返回"),
            "点抖音中间" to ("抖音" to "点中间"),
            "打开抖音上滑" to ("抖音" to "上滑"))
        for ((text, want) in cases) {
            assertEquals(text, want, parseAppOperateText(text))
            assertTrue(text, tool.match(text))
        }
        assertEquals("在「抖音」里上滑", tool.describe("上滑抖音"))
        val tools = listOf(OpenAppTool(), AppOperateTool())
        // 去规则化瘦身：上滑抖音类带语境操作不再直达抢答，
        // 放行模型决定调 app_operate（parse/match 本身不变）
        for (text in listOf("上滑抖音", "刷抖音",
                "抖音刷下一个", "下滑抖音"))
            assertNull(text, DirectRouter.route(text, tools))
    }

    @Test fun dailyTalkDoesNotTriggerOperate() {
        val tool = AppOperateTool()
        for (text in listOf(
                "我想刷抖音", "我要刷抖音", "刷抖音真费时间",
                "上滑抖音吗", "怎么上滑抖音", "别上滑抖音",
                "不要刷抖音", "抖音上滑没反应", "抖音上滑不了",
                "我上滑抖音了", "上滑抖音的时候卡住了",
                "返回抖音", "刷朋友圈", "上滑屏幕",
                "抖音上滑好玩吗", "这个模型怎么样"))
            assertFalse(text, tool.match(text))
    }

    @Test fun modelEmptyArgOperateFilledFromUserWords() {
        val tools = listOf(fake("app_operate", "操作接入应用"))
        // 模型空参：原话补规范指令，不报还差内容
        val empty = parseModelCall(tools, "app_operate", "{}",
            "上滑抖音")
        assertEquals("在抖音里上滑", empty.text)
        assertFalse(empty.argFailed)
        // 模型给自然说法 text：规范化
        assertEquals("在抖音里刷下一个", parseModelCall(
            tools, "app_operate",
            """{"text":"刷抖音"}""", "刷抖音").text)
        // 模型只给应用+动作（含英文动作）
        assertEquals("在抖音里上滑", parseModelCall(
            tools, "app_operate",
            """{"app":"抖音","action":"swipe_up"}""",
            "上滑一下").text)
        // 模型乱给 text、原话清楚：以原话为准
        assertEquals("在抖音里下滑", parseModelCall(
            tools, "app_operate",
            """{"text":"随便"}""", "下滑抖音").text)
        // 实在没应用没动作：只问一个点，不说还差内容
        val ask = parseModelCall(tools, "app_operate", "{}",
            "操作一下")
        assertTrue(ask.argFailed)
        assertFalse("要处理的内容" in ask.askText)
        assertTrue("哪个应用" in ask.askText)
        assertFalse("要处理的内容" in ArgGapFill.askForOneGap(
            "操作接入应用", listOf("text"), "app_operate"))
        assertTrue("上滑抖音" in ArgGapFill.oneRetryHint(
            "app_operate", listOf("text")))
    }

    @Test fun directLabelNeverOnWakeWindowOrSpeech() {
        // 唤醒窗上屏：成功/失败/队列标注全剥，只说人话
        assertEquals("已打开 微信", WakeAnswerLogic.displayText(
            "【直达执行·开应用】已打开 微信"))
        assertEquals("没找到应用「微信」",
            WakeAnswerLogic.displayText(
                "【直达执行失败·开应用】没找到应用「微信」"))
        val queue = WakeAnswerLogic.displayText(
            "【直达执行·有失败·手电筒、开应用】" +
                "（成功 1 件，失败 1 件）" +
                "1. 「手电筒」手电筒打开了\n" +
                "2. 「开应用」失败：没找到")
        assertFalse("直达执行" in queue)
        assertTrue("手电筒打开了" in queue)
        // 朗读：失败标注旧正则漏剥，现全不念
        assertEquals("没找到应用「微信」",
            WakeAnswerLogic.speechText(
                "【直达执行失败·开应用】没找到应用「微信」"))
        assertEquals("手电筒打开了",
            WakeAnswerLogic.speechText(
                "【直达执行·手电筒】手电筒打开了"))
        // 通知标签剥标注
        assertEquals("正在打开微信",
            FloatingTaskNotification.labelFor(true,
                "【直达执行·开应用】正在打开微信", false))
        // 主气泡口径不变
        assertEquals("已打开 微信", ResultAudience.forScreen(
            "【直达执行·开应用】已打开 微信"))
    }

    @Test fun operateVsScreenQuestionSplit() {
        assertEquals(ScreenShareLogic.Kind.OPERATE,
            ScreenShareLogic.classify("上滑抖音"))
        assertEquals(ScreenShareLogic.Kind.OPERATE,
            ScreenShareLogic.classify("上滑抖音看看"))
        assertEquals(ScreenShareLogic.Kind.OPERATE,
            ScreenShareLogic.classify("帮我看看抖音上滑"))
        assertEquals("在抖音里上滑",
            ScreenShareLogic.operateCanonical("上滑抖音看看"))
        assertEquals(ScreenShareLogic.Kind.SCREEN_QUESTION,
            ScreenShareLogic.classify("这个页面是什么"))
        assertEquals(ScreenShareLogic.Kind.SCREEN_QUESTION,
            ScreenShareLogic.classify("这个按钮在哪"))
        assertEquals(ScreenShareLogic.Kind.SCREEN_QUESTION,
            ScreenShareLogic.classify(
                "抖音上滑不了，这个页面怎么回事"))
        assertEquals(ScreenShareLogic.Kind.CHAT,
            ScreenShareLogic.classify("今天天气怎么样"))
        // 问页面自动带屏；用户主动关了不偷偷截
        val q = ScreenShareLogic.Kind.SCREEN_QUESTION
        assertTrue(ScreenShareLogic.shouldCapture(q,
            screenOn = false, userTurnedOff = false))
        assertTrue(ScreenShareLogic.shouldAutoEnable(q,
            screenOn = false, userTurnedOff = false))
        assertFalse(ScreenShareLogic.shouldCapture(q,
            screenOn = false, userTurnedOff = true))
        assertTrue(ScreenShareLogic.shouldCapture(q,
            screenOn = true, userTurnedOff = false))
        assertFalse(ScreenShareLogic.shouldCapture(
            ScreenShareLogic.Kind.OPERATE,
            screenOn = true, userTurnedOff = false))
    }

    @Test fun wakeOutsideAppUsesBottomPanelNotMain() {
        // 有悬浮窗权限：底部窗→重试→通知重试，永不拉主界面
        assertEquals(WakeLaunchLogic.Route.BOTTOM_PANEL,
            WakeLaunchLogic.route(true, 0))
        assertEquals(WakeLaunchLogic.Route.RETRY_PANEL,
            WakeLaunchLogic.route(true, 1))
        assertEquals(WakeLaunchLogic.Route.RETRY_PANEL,
            WakeLaunchLogic.route(true, 2))
        assertEquals(WakeLaunchLogic.Route.NOTIFY_RETRY,
            WakeLaunchLogic.route(true, 3))
        assertFalse(WakeLaunchLogic.shouldPullMain(true))
        // 没权限才主界面，且明说原因和开启路
        assertEquals(WakeLaunchLogic.Route.MAIN_NO_PERMISSION,
            WakeLaunchLogic.route(false, 0))
        assertEquals(WakeLaunchLogic.Route.MAIN_NO_PERMISSION,
            WakeLaunchLogic.route(false, 3))
        assertTrue(WakeLaunchLogic.shouldPullMain(false))
        assertTrue("没开悬浮窗权限" in
            WakeLaunchLogic.mainFallbackText())
        assertTrue("不拉主界面" in
            WakeLaunchLogic.mainFallbackText())
        assertTrue("没拉主界面" in
            WakeLaunchLogic.panelFailedText())
        assertTrue(WakeLaunchLogic.retryDelayMs(0) <
            WakeLaunchLogic.retryDelayMs(1))
    }

    @Test fun virtualScreenTouchAndSwipeLogic() {
        // 视图 720x840、截图 1080x2400：FIT_CENTER 两侧黑边
        // 显示宽=720*(840/2400*1080/720)...按高缩放：
        // scale=0.35，显示 378x840，左黑边 171
        assertNull(VirtualScreenLogic.mapTouch(
            10f, 420f, 720, 840, 1080, 2400))
        val center = VirtualScreenLogic.mapTouch(
            360f, 420f, 720, 840, 1080, 2400)!!
        assertEquals(540f, center.first, 1f)
        assertEquals(1200f, center.second, 1f)
        assertTrue(VirtualScreenLogic.isSwipe(0f, 80f))
        assertFalse(VirtualScreenLogic.isSwipe(10f, 10f))
        assertEquals("input swipe 540 1920 540 480 260",
            VirtualScreenLogic.swipeCommand("上滑", 1080, 2400))
        assertEquals("input swipe 540 480 540 1920 260",
            VirtualScreenLogic.swipeCommand("下滑", 1080, 2400))
        assertNull(VirtualScreenLogic.swipeCommand(
            "返回", 1080, 2400))
    }
}
