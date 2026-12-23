package com.xlm.aperiolite

import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.BackgroundSnapshot
import com.xlm.aperiolite.core.SessionScope
import com.xlm.aperiolite.core.Stop
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * 稳定性5步回归锁（2026-12-23 本地攒批不构建）：
 * 后台快照同刻一致且不漏归属原文、唯一出口残留
 * 不回潮（源码级，与 tools/check_stability.py 同口径，
 * CI 先跑脚本门禁、单测再锁关键三条防脚本被绕）。
 */
class StabilityGateTest {

    @Before fun setUp() {
        AppLog.clear()
        SessionScope.resetForTest()
    }

    @After fun tearDown() {
        AppLog.clear()
        SessionScope.resetForTest()
        Stop.reset()
    }

    @Test fun snapshotConsistentAndNoOwnerLeak() {
        SessionScope.register("测试清场") { }
        assertFalse(SessionScope.bind("chat-secret-1"))
        val s = BackgroundSnapshot.capture()
        assertTrue(s.sessionHasOwner)
        assertEquals(0L, s.sessionGeneration)
        assertTrue("测试清场" in s.sessionClearers)
        assertEquals(Stop.state.value.generation,
            s.stopGeneration)
        val text = BackgroundSnapshot.exportText()
        assertFalse("归属原文不许进诊断包",
            "chat-secret-1" in text)
        assertTrue("已绑定" in text)
        // 真切换后代次推进，快照跟上不读旧拼凑
        assertTrue(SessionScope.bind("chat-secret-2"))
        assertEquals(1L,
            BackgroundSnapshot.capture().sessionGeneration)
    }

    @Test fun snapshotUnboundSaysNotEffective() {
        val text = BackgroundSnapshot.exportText()
        assertTrue("未绑定" in text)
        assertTrue("未生效" in text)
    }

    private fun mainFile(rel: String): String {
        val roots = listOf(
            File("src/main/java/com/xlm/aperiolite"),
            File("app/src/main/java/com/xlm/aperiolite"))
        val f = roots.map { File(it, rel) }
            .firstOrNull { it.isFile }
        assertTrue("找不到源码 $rel", f != null)
        return f!!.readText()
    }

    @Test fun uniqueExitResidualsStayClosed() {
        // SafeTool 是内层唯一出口：其 catch 必须留痕
        val tools = mainFile("tools/Tools.kt")
        val safeBody = tools.substring(
            tools.indexOf("class SafeTool"),
            tools.indexOf("fun Tool.safe()"))
        assertFalse("SafeTool 不许再有静默 catch",
            "catch (_: Throwable)" in safeBody)
        // 内层直调必须经 .safe()
        assertTrue("delegate.safe().run" in
            mainFile("core/RecordEntry.kt"))
        val plugins = mainFile("tools/CodePlugins.kt")
        assertTrue("OpenAppTool().safe().run" in plugins)
        assertTrue("ReminderTool().safe().run" in plugins)
        // 诊断包带状态快照且回读核实含 state.txt
        val dsh = mainFile("tools/DshPackTools.kt")
        assertTrue("BackgroundSnapshot.exportText()" in dsh)
        assertTrue("\"state.txt\"" in dsh)
    }
}
