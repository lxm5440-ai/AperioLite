package com.xlm.aperiolite

import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.ui.auditBackLayer
import com.xlm.aperiolite.ui.auditToolArgTooLong
import com.xlm.aperiolite.ui.auditToolCallsExecutable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 审计高优先修复纯逻辑回归：返回分层、tool_calls 闸门、参数上限、主机精确匹配。 */
class AuditFixTest {

    @Test fun backLayerClosesTopFirst() {
        assertEquals("sidebar", auditBackLayer(true, "pc", true,
            "device", true, "work", 1L))
        assertEquals("peer", auditBackLayer(false, "pc", true,
            "device", false, "chat", null))
        assertEquals("settingsSection", auditBackLayer(false, null,
            true, "model", false, "chat", null))
        assertEquals("settings", auditBackLayer(false, null, true,
            "settings", false, "chat", null))
        assertEquals("call", auditBackLayer(false, null, false,
            "settings", true, "work", 1L))
        assertEquals("workPage", auditBackLayer(false, null, false,
            "settings", false, "work", 1L))
        assertEquals("workZone", auditBackLayer(false, null, false,
            "settings", false, "work", null))
        assertEquals("", auditBackLayer(false, null, false,
            "settings", false, "chat", null))
    }

    @Test fun toolCallsWithoutToolsNeverExecute() {
        assertFalse(auditToolCallsExecutable(false, 1))
        assertFalse(auditToolCallsExecutable(true, 0))
        assertTrue(auditToolCallsExecutable(true, 2))
    }

    @Test fun toolArgLimitIsExplicit() {
        assertFalse(auditToolArgTooLong("x".repeat(200_000)))
        assertTrue(auditToolArgTooLong("x".repeat(200_001)))
    }

    @Test fun zhipuHostExactAndHttpsGate() {
        assertTrue(HostGuard.isZhipu("https://open.bigmodel.cn/api/paas/v4"))
        assertFalse(HostGuard.isZhipu("https://evil.example/bigmodel.cn"))
        assertFalse(HostGuard.isZhipu(
            "https://open.bigmodel.cn.evil.example/"))
        assertFalse(HostGuard.requireHttpsForKey(
            "https://open.bigmodel.cn@evil.example/", "k"))
        assertFalse(HostGuard.requireHttpsForKey(
            "http://open.bigmodel.cn/", "k"))
        assertTrue(HostGuard.requireHttpsForKey(
            "https://open.bigmodel.cn/", "k"))
    }
}
