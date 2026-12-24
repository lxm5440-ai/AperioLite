package com.xlm.aperiolite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2026-12-24 融合版四路并行后残留收口（攒批未构建）：
 * 底部窗单件确认记批准记忆、关窗丢弃待确认记取消、
 * 助手面板工具循环走 ASSIST 分槽、底部窗单模型全
 * 回退重复认刹车终局。源码锁形状，防以后改回旧接法
 * （单件自拼付款标记不记批准/关窗静默丢弃/面板与
 * 底部窗同 WAKE 槽串账/全回退空转回模型）。
 */
class ResidualCloseout20261224Test {

    private fun mainSrc(): File = listOf(
        File("src/main"), File("app/src/main"))
        .firstOrNull { it.isDirectory }
        ?: error("src/main not found")

    private fun src(rel: String): String =
        File(mainSrc(), "java/com/xlm/aperiolite/$rel")
            .readText()

    private fun segment(s: String, from: String,
                        to: String): String {
        val a = s.indexOf(from)
        assertTrue("missing: $from", a >= 0)
        val b = s.indexOf(to, a + from.length)
        assertTrue("missing: $to", b > a)
        return s.substring(a, b)
    }

    @Test fun wakeSingleConfirmRecordsApproval() {
        val s = src("ui/FloatingDot.kt")
        val seg = segment(s, "internal fun confirmWakePending",
            "internal fun cancelWakePending")
        // 单件确认走统一助手：记批准记忆+付款件带标记
        assertTrue(seg.contains(
            "confirmedArgAfterUserConfirm(" +
                "pending.first.nameEn, pending.second)"))
        // 不再各拼标记（拼标记不记批准，模型重试再弹）
        assertFalse(s.contains("PAYMENT_CONFIRMED_MARKER"))
    }

    @Test fun closeWakeSheetDeclinesPendingOnce() {
        val s = src("ui/FloatingDot.kt")
        val seg = segment(s, "internal fun closeWakeSheet()",
            "internal fun pauseWake()")
        // 两条丢弃分支（模式被顶掉/正常收窗）都记取消；
        // pending 记完即清空，暂停已记时这里为空不重复
        assertEquals(2, seg.split(
            "ExternalTaint.declineTool(it.first.nameEn," +
                " it.second)").size - 1)
    }

    @Test fun assistPanelUsesAssistEntrySlot() {
        val s = src("ui/AssistPanel.kt")
        // reset/pick/plan 回退/plan 下一步/runQueue/
        // 两处无进展判定共 7 个调用点全传 ASSIST 分槽
        assertTrue(s.split("ToolLoopEntry.ASSIST").size - 1 >= 7)
        assertTrue(s.contains(
            "resetToolLoopLedger(ToolLoopEntry.ASSIST)"))
        assertFalse(s.contains("resetToolLoopLedger()"))
        assertTrue(s.split("entry = ToolLoopEntry.ASSIST")
            .size - 1 >= 2)
    }

    @Test fun wakeSingleModelFallbackBrakeTerminal() {
        val s = src("ui/FloatingDot.kt")
        val seg = segment(s, "底部窗没有合适工具",
            "runWakeToolQueue(")
        // 全回退重复刹车：终局明说收尾，不再回模型空转
        assertTrue(seg.contains("if (fbPlan.brakeTerminal)"))
        assertTrue(seg.contains(
            "连续相同调用没有进展，已停下"))
        assertTrue(seg.indexOf("brakeTerminal") <
            seg.indexOf("modelWakeChat(clean, gen,"))
    }
}
