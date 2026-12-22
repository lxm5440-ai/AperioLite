package com.xlm.aperiolite

import com.xlm.aperiolite.bot.BotWebhookBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 机器人 Webhook 桥：验签、时间窗、去重。 */
class BotWebhookBridgeTest {

    private val secret = "test-secret-1234567890"
    private val body = """{"platform":"custom","eventId":"e1",""" +
        """"senderId":"u1","chatId":"c1","text":"你好"}"""

    @Test
    fun validSignatureParses() {
        val bridge = BotWebhookBridge(secret)
        val now = 1_000_000L
        val sig = bridge.signHex(body, now)
        val msg = bridge.verifyAndParse(body, sig, now, now)
            .getOrThrow()
        assertEquals("你好", msg.text)
        assertEquals("c1", msg.chatId)
    }

    @Test
    fun badSignatureAndReplayRejected() {
        val bridge = BotWebhookBridge(secret)
        val now = 1_000_000L
        assertTrue(bridge.verifyAndParse(body, "00", now, now)
            .isFailure)
        val sig = bridge.signHex(body, now)
        assertTrue(bridge.verifyAndParse(body, sig, now, now)
            .isSuccess)
        // 同一 eventId 重放拒绝
        assertTrue(bridge.verifyAndParse(body, sig, now, now)
            .isFailure)
        // 时间窗外拒绝
        val old = now - 10 * 60_000L
        val sig2 = bridge.signHex(body, old)
        assertTrue(BotWebhookBridge(secret)
            .verifyAndParse(body, sig2, old, now).isFailure)
    }

    @Test
    fun shortSecretRejected() {
        val bridge = BotWebhookBridge("short")
        val now = 1_000_000L
        val sig = bridge.signHex(body, now)
        assertTrue(bridge.verifyAndParse(body, sig, now, now)
            .isFailure)
    }
}
