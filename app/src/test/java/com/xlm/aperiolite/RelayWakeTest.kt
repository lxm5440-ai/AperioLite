package com.xlm.aperiolite

import com.xlm.aperiolite.core.RelayWake
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 长连接唤醒纯逻辑单测：主题派生与 Muse 侧 python 同向量。 */
class RelayWakeTest {

    @Test
    fun topicMatchesPythonVector() {
        // tools/ap_command.py wake_topic 同输入向量，防两端派生漂移
        assertEquals("ap2wake-a32f6bd8ad6f97190373775cc15b1605",
            RelayWake.topic("test-secret-123", RelayWake.KIND_COMMAND))
        assertEquals("ap2wake-4221d83b468b5e07bd9ecf7ae967142f",
            RelayWake.topic("test-secret-123", RelayWake.KIND_RECEIPT))
    }

    @Test
    fun topicDiffersBySecretAndKind() {
        assertNotEquals(
            RelayWake.topic("secret-a-123456", RelayWake.KIND_COMMAND),
            RelayWake.topic("secret-b-123456", RelayWake.KIND_COMMAND))
        assertNotEquals(
            RelayWake.topic("secret-a-123456", RelayWake.KIND_COMMAND),
            RelayWake.topic("secret-a-123456", RelayWake.KIND_RECEIPT))
        assertTrue(RelayWake.topic("secret-a-123456",
            RelayWake.KIND_COMMAND).startsWith("ap2wake-"))
    }

    @Test
    fun reconnectBackoffCapsAt60s() {
        assertEquals(0L, RelayWake.reconnectDelayMs(0))
        assertEquals(2_000L, RelayWake.reconnectDelayMs(1))
        assertEquals(4_000L, RelayWake.reconnectDelayMs(2))
        assertEquals(32_000L, RelayWake.reconnectDelayMs(5))
        assertEquals(60_000L, RelayWake.reconnectDelayMs(6))
        assertEquals(60_000L, RelayWake.reconnectDelayMs(99))
    }

    @Test
    fun onlyMessageEventWakes() {
        assertTrue(RelayWake.isWakeLine(
            """{"id":"x","event":"message","topic":"t","message":"w"}"""))
        assertFalse(RelayWake.isWakeLine(
            """{"id":"x","event":"open","topic":"t"}"""))
        assertFalse(RelayWake.isWakeLine(
            """{"id":"x","event":"keepalive","topic":"t"}"""))
        assertFalse(RelayWake.isWakeLine(""))
        assertFalse(RelayWake.isWakeLine("not json"))
        assertFalse(RelayWake.isWakeLine("""{"event":123}"""))
    }

    @Test
    fun urlsWellFormed() {
        val sub = RelayWake.subscribeUrl("test-secret-123",
            RelayWake.KIND_COMMAND)
        assertTrue(sub.startsWith("https://ntfy.sh/ap2wake-"))
        assertTrue(sub.endsWith("/json"))
        val pub = RelayWake.publishUrl("test-secret-123",
            RelayWake.KIND_RECEIPT)
        assertTrue(pub.startsWith("https://ntfy.sh/ap2wake-"))
        assertFalse(pub.endsWith("/json"))
    }
}
