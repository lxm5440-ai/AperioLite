package com.xlm.aperiolite

import com.xlm.aperiolite.core.EntryToolRouting
import com.xlm.aperiolite.data.ModelCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2026-12-24 融合缺口 D 路回归锁（攒批未构建）：
 * 助手面板接模型工具循环、重新生成/通话纯聊天走
 * 自动路由先选工具。决策纯逻辑 + 三处接线源码锁，
 * 防以后改回「面板只有单件直达/纯聊天工具不下发」。
 */
class EntryToolRouting20261224Test {

    private fun mainSrc(): File = listOf(
        File("src/main"), File("app/src/main"))
        .firstOrNull { it.isDirectory }
        ?: error("src/main not found")

    private fun src(rel: String): String =
        File(mainSrc(), "java/com/xlm/aperiolite/$rel")
            .readText()

    @Test fun screenBoundNeverTools() {
        val d = EntryToolRouting.decide(
            screenBound = true, hasAutoRoute = true,
            speakingToolsCap = ModelCapabilities.YES,
            entryHasNativeTools = true)
        assertEquals(EntryToolRouting.Mode.TEXT_ONLY, d.mode)
        assertTrue(d.reason.contains("不调工具"))
    }

    @Test fun autoRoutePicksFirst() {
        // 纯聊天+toolcall 配对：先选工具再说话
        assertEquals(EntryToolRouting.Mode.PICK_FIRST,
            EntryToolRouting.decide(false, true,
                ModelCapabilities.NO, true).mode)
        // 绑定选工具时说话模型能调也照绑定先选
        assertEquals(EntryToolRouting.Mode.PICK_FIRST,
            EntryToolRouting.decide(false, true,
                ModelCapabilities.YES, true).mode)
    }

    @Test fun nativeEntryUsesOwnTools() {
        assertEquals(EntryToolRouting.Mode.NATIVE_TOOLS,
            EntryToolRouting.decide(false, false,
                ModelCapabilities.YES, true).mode)
        assertEquals(EntryToolRouting.Mode.NATIVE_TOOLS,
            EntryToolRouting.decide(false, false,
                ModelCapabilities.UNKNOWN, true).mode)
    }

    @Test fun panelSelfPicksWithoutNativeChannel() {
        // 面板 OneShotChat 没原生工具通道：说话模型
        // 自己当选工具模型，不再只能聊天
        assertEquals(EntryToolRouting.Mode.PICK_FIRST,
            EntryToolRouting.decide(false, false,
                ModelCapabilities.YES, false).mode)
    }

    @Test fun pureChatNoRouterTextOnlyHonest() {
        val d = EntryToolRouting.decide(false, false,
            ModelCapabilities.NO, true)
        assertEquals(EntryToolRouting.Mode.TEXT_ONLY, d.mode)
        assertTrue(d.reason.contains("没真执行"))
        assertTrue(d.reason.contains("toolcall"))
    }

    @Test fun localModelTextOnly() {
        assertEquals(EntryToolRouting.Mode.TEXT_ONLY,
            EntryToolRouting.decide(false, false,
                ModelCapabilities.YES, true,
                localModel = true).mode)
    }

    @Test fun assistPanelWiredToolLoop() {
        val s = src("ui/AssistPanel.kt")
        assertTrue(s.contains("assistToolLoop"))
        assertTrue(s.contains("AutoToolRouter.pick"))
        assertTrue(s.contains("ToolPipeline.runQueue"))
        assertTrue(s.contains("planToolLoopNext"))
        assertTrue(s.contains("resetToolLoopLedger"))
        assertTrue(s.contains("stripSucceeded"))
        // 确认暂停保留检查点，可从原步骤继续，且允许明确取消。
        assertTrue(s.contains("AssistPendingCheckpoint"))
        assertTrue(s.contains("确认并继续"))
        assertTrue(s.contains("取消这批操作"))
        // 带屏幕只答不调，界面文案明说
        assertTrue(s.contains("带上当前屏幕"))
        assertTrue(s.contains("attachCheck?.isChecked == true"))
        assertTrue(s.contains("EntryToolRouting.decide("))
    }

    @Test fun regenWiredAutoRoute() {
        val s = src("ui/AppDialogsPart2.kt")
        assertTrue(s.contains("regenRoute"))
        assertTrue(s.contains("AutoToolRouter.pick"))
        assertTrue(s.contains("regenLoopReturn"))
        assertTrue(s.contains("chatProfile = regenRoute?.chat"))
        assertTrue(s.contains("EntryToolRouting.decide"))
    }

    @Test fun callWiredAutoRoute() {
        val s = src("ui/MainActivity.kt")
        assertTrue(s.contains("skipRoutePick"))
        assertTrue(s.contains("通话自动工具路由"))
        assertTrue(s.contains("EntryToolRouting.decide"))
        // 选了进通话队列真执行并回模型
        assertTrue(s.contains("returnToModel = true"))
    }
}
