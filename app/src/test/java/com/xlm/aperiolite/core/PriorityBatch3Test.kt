package com.xlm.aperiolite.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PriorityBatch3Test {

    @Test
    fun connectorHealthSummaryCountsConnectedAttentionAndTools() {
        val items = listOf(
            ConnectorRegistry.Snapshot(
                id = "github",
                kind = ConnectorRegistry.Kind.GITHUB,
                displayName = "GitHub",
                health = ConnectorRegistry.Health.CONNECTED,
                summary = "已验证账号",
                toolCount = 4
            ),
            ConnectorRegistry.Snapshot(
                id = "gmail",
                kind = ConnectorRegistry.Kind.GMAIL,
                displayName = "Gmail",
                health = ConnectorRegistry.Health.NEEDS_AUTH,
                summary = "需重新登录",
                toolCount = 3
            ),
            ConnectorRegistry.Snapshot(
                id = "mcp:demo",
                kind = ConnectorRegistry.Kind.MCP,
                displayName = "MCP · demo",
                health = ConnectorRegistry.Health.ERROR,
                summary = "连接异常",
                toolCount = 2,
                error = "401 Unauthorized"
            )
        )

        val summary = ConnectorRegistry.summarizeHealth(items)
        assertEquals(3, summary.total)
        assertEquals(1, summary.connected)
        assertEquals(2, summary.needsAttention)
        assertEquals(4, summary.totalTools)
        assertTrue(summary.summaryLine.contains("1/3"))
        assertTrue(summary.summaryLine.contains("2 项需处理"))

        assertFalse(ConnectorRegistry.needsAttention(items[0]))
        assertTrue(ConnectorRegistry.needsAttention(items[1]))
        assertTrue(ConnectorRegistry.needsAttention(items[2]))
        assertTrue(ConnectorRegistry.recoveryHint(items[2]).contains("401 Unauthorized"))
        assertTrue(ConnectorRegistry.recoveryHint(items[1]).contains("重新授权"))
    }

    @Test
    fun connectorHealthSummaryHandlesEmptyList() {
        val summary = ConnectorRegistry.summarizeHealth(emptyList())
        assertEquals(0, summary.total)
        assertEquals(0, summary.connected)
        assertEquals(0, summary.needsAttention)
        assertEquals(0, summary.totalTools)
        assertEquals("暂无已发现连接器", summary.summaryLine)
    }
}
