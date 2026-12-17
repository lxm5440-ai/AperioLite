package com.xlm.aperiolite

import com.xlm.aperiolite.tools.AgentMode
import com.xlm.aperiolite.tools.FreefallLogic
import com.xlm.aperiolite.tools.ToolTiming
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FreefallPackTest {
    @Test fun modeParseAndGate() {
        assertEquals(AgentMode.DRY_RUN,
            FreefallLogic.parseMode("开启演练模式"))
        assertEquals(AgentMode.GUIDE,
            FreefallLogic.parseMode("指导模式，别代点"))
        assertEquals(AgentMode.DRIVE,
            FreefallLogic.parseMode("退出演练，直接模式"))
        assertNull(FreefallLogic.parseMode("今天天气怎么样"))
        val ro = setOf("screen", "web_search")
        // 演练/指导拦写工具、放只读与模式开关；直接模式全放
        assertTrue(FreefallLogic.modeRefusal(
            AgentMode.DRY_RUN, "delete_files", ro) != null)
        assertTrue(FreefallLogic.modeRefusal(
            AgentMode.GUIDE, "app_operate", ro) != null)
        assertNull(FreefallLogic.modeRefusal(
            AgentMode.DRY_RUN, "screen", ro))
        assertNull(FreefallLogic.modeRefusal(
            AgentMode.GUIDE, "agent_mode", ro))
        assertNull(FreefallLogic.modeRefusal(
            AgentMode.DRIVE, "delete_files", ro))
    }

    @Test fun noteParseAndCaptureExclude() {
        assertEquals("微信" to "回复前先问我",
            FreefallLogic.parseNoteSet("设置应用说明 微信：回复前先问我"))
        assertNull(FreefallLogic.parseNoteSet("应用说明"))
        val entries = listOf("微信" to "com.tencent.mm")
        assertTrue(FreefallLogic.captureExcluded(
            entries, "com.tencent.mm"))
        assertFalse(FreefallLogic.captureExcluded(
            entries, "com.tencent.mobileqq"))
        assertFalse(FreefallLogic.captureExcluded(entries, ""))
    }

    @Test fun elementStaleCheckAndIndexParse() {
        val now = listOf(
            Triple("发送", 500, 2000), Triple("返回", 80, 120))
        assertTrue(FreefallLogic.elementStillThere(
            "发送", 510, 1990, now))
        // 挪远了/没了都算过期，不盲点
        assertFalse(FreefallLogic.elementStillThere(
            "发送", 100, 300, now))
        assertFalse(FreefallLogic.elementStillThere(
            "删除", 500, 2000, now))
        assertEquals(3, FreefallLogic.parseElementIndex("点第3个"))
        assertEquals(12, FreefallLogic.parseElementIndex("点#12"))
        assertNull(FreefallLogic.parseElementIndex("3"))
        assertNull(FreefallLogic.parseElementIndex("编号看屏"))
    }

    @Test fun timingRingAndFormat() {
        ToolTiming.clear()
        ToolTiming.record("删文件", 120, 880, true)
        assertEquals(listOf("删文件：成，排队 120ms，执行 880ms，总 1000ms"),
            ToolTiming.snapshot())
        repeat(40) { ToolTiming.record("工具$it", 0, 1, false) }
        assertEquals(30, ToolTiming.snapshot().size)
        ToolTiming.clear()
    }
}
