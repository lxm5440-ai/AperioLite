package com.xlm.aperiolite

import com.xlm.aperiolite.core.NodeServer
import com.xlm.aperiolite.tools.MuseMcpServer
import com.xlm.aperiolite.tools.findBridgeMethod
import com.xlm.aperiolite.tools.MuseMcpTsnetBridge
import com.xlm.aperiolite.tools.MuseMcpTunnel
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MuseMcpServerTest {

    private class UppercaseTsnetBridgeFixture {
        companion object {
            @JvmStatic fun Start(port: Long, hostname: String, stateDir: String): String = "ok"
            @JvmStatic fun Stop() = Unit
        }
    }

    @Test fun tsnetReflectionFindsExportedStartStopRegardlessOfCapitalization() {
        val bridge = UppercaseTsnetBridgeFixture::class.java
        assertNotNull(
            findBridgeMethod(
                bridge,
                "start",
                arrayOf(Long::class.javaPrimitiveType!!, String::class.java, String::class.java)
            )
        )
        assertNotNull(findBridgeMethod(bridge, "stop", emptyArray()))
    }

    private fun stubTool(nameEn: String, name: String, risk: Risk) = object : Tool {
        override val name = name
        override val nameEn = nameEn
        override val description = ""
        override val paramsSchema = """{"type":"object","properties":{}}"""
        override val risk = risk
        override fun match(text: String) = false
        override fun describe(text: String) = name
        override fun run(ctx: Context, text: String) = ToolResult(true, "ok")
    }

    @Test fun bearerHeaderParserExtractsValidTokenOnly() {
        assertEquals("abc123", MuseMcpServer.extractBearerToken("Bearer abc123"))
        assertEquals("abc123", MuseMcpServer.extractBearerToken("bearer   abc123  "))
        assertNull(MuseMcpServer.extractBearerToken(null))
        assertNull(MuseMcpServer.extractBearerToken(""))
        assertNull(MuseMcpServer.extractBearerToken("Basic abc123"))
        assertNull(MuseMcpServer.extractBearerToken("Bearer "))
    }

    @Test fun tunnelRejectsHttpPrivateHostsAndPort8765() {
        assertNotNull(MuseMcpTunnel.validatePublicUrl("http://example.ts.net"))
        assertNotNull(MuseMcpTunnel.validatePublicUrl("https://127.0.0.1:18790"))
        assertNotNull(MuseMcpTunnel.validatePublicUrl("https://192.168.1.10:18790"))
        assertNotNull(MuseMcpTunnel.validatePublicUrl("https://example.ts.net:${NodeServer.PORT}"))
        assertNull(MuseMcpTunnel.validatePublicUrl("https://phone.tail1234.ts.net"))
        assertEquals(
            "https://phone.tail1234.ts.net/mcp",
            MuseMcpTunnel.mcpUrlFor("https://phone.tail1234.ts.net/")
        )
        assertTrue(MuseMcpTunnel.funnelCommand().contains("127.0.0.1:${MuseMcpServer.PORT}"))
        assertFalse(MuseMcpTunnel.funnelCommand().contains("${NodeServer.PORT}"))
    }

    @Test fun writeAndDangerousToolsRequireLocalConfirmation() {
        val confirmTool = stubTool("file_delete", "删除文件", Risk.CONFIRM)
        val safeReadTool = stubTool("device_battery", "查看电量", Risk.SAFE)
        val safeNameWithPayArg = stubTool("browser_open", "打开网页", Risk.SAFE)

        assertTrue(MuseMcpServer.requiresLocalConfirmation(confirmTool, ""))
        assertFalse(MuseMcpServer.requiresLocalConfirmation(safeReadTool, ""))
        assertTrue(MuseMcpServer.requiresLocalConfirmation(safeNameWithPayArg, "确认付款 99 元"))
        assertTrue(MuseMcpServer.requiresLocalConfirmation(safeReadTool, "删除文件 /sdcard/test"))
    }

    @Test fun authFailureRateLimitTriggersAndExpires() {
        MuseMcpServer.resetAuthRateLimit()
        val base = 1_000_000L
        repeat(14) {
            MuseMcpServer.recordAuthFailure(base + it * 100L)
            assertFalse(MuseMcpServer.isAuthRateLimited(base + it * 100L))
        }
        MuseMcpServer.recordAuthFailure(base + 2_000L)
        assertTrue(MuseMcpServer.isAuthRateLimited(base + 2_000L))
        assertFalse(MuseMcpServer.isAuthRateLimited(base + 65_000L))
        MuseMcpServer.resetAuthRateLimit()
    }

    @Test fun toolOutputsRedactActiveBearerToken() {
        val secret = "tok_1234567890abcdefghijklmnopqrstuvwxyz"
        assertEquals(
            "header=[REDACTED] done",
            MuseMcpServer.redactSecret("header=$secret done", secret)
        )
        assertEquals("short=abc", MuseMcpServer.redactSecret("short=abc", "abc"))
    }

    @Test fun tsnetBridgeUsesBoundedExponentialBackoffAndResetsOnStop() {
        assertEquals(5, MuseMcpTsnetBridge.MAX_RETRIES)
        assertEquals(6, MuseMcpTsnetBridge.MAX_ATTEMPTS)
        assertEquals(2L, MuseMcpTsnetBridge.backoffSecondsForAttempt(0))
        assertEquals(4L, MuseMcpTsnetBridge.backoffSecondsForAttempt(1))
        assertEquals(8L, MuseMcpTsnetBridge.backoffSecondsForAttempt(2))
        assertEquals(16L, MuseMcpTsnetBridge.backoffSecondsForAttempt(3))
        assertEquals(30L, MuseMcpTsnetBridge.backoffSecondsForAttempt(4))
        assertEquals(30L, MuseMcpTsnetBridge.backoffSecondsForAttempt(99))

        MuseMcpTsnetBridge.registerBackend(null)
        MuseMcpTsnetBridge.stop()
        assertEquals(MuseMcpTsnetBridge.Phase.OFF, MuseMcpTsnetBridge.currentState().phase)
        assertFalse(MuseMcpTsnetBridge.currentState().isPublicReady)
    }
}
