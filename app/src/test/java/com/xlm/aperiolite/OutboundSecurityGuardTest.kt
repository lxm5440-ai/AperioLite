package com.xlm.aperiolite

import com.xlm.aperiolite.core.OutboundSecurityGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboundSecurityGuardTest {

    @Test fun blocksUnsafeRedirectsWithSecretsAndMetadataSsrf() {
        assertFalse(
            OutboundSecurityGuard.checkRedirectTarget(
                "https://api.github.com/user",
                "http://api.github.com/user",
                hasSecretHeader = true
            ).allowed
        )
        assertFalse(
            OutboundSecurityGuard.checkRedirectTarget(
                "https://api.github.com/user",
                "https://evil.example/steal",
                hasSecretHeader = true
            ).allowed
        )
        assertFalse(
            OutboundSecurityGuard.checkRedirectTarget(
                "https://example.com/a",
                "http://169.254.169.254/latest/meta-data",
                hasSecretHeader = false
            ).allowed
        )
        assertTrue(
            OutboundSecurityGuard.checkRedirectTarget(
                "https://api.github.com/repos/a/b",
                "https://api.github.com/repositories/123",
                hasSecretHeader = true
            ).allowed
        )
    }

    @Test fun sanitizesEmailHeaderCrlfInjection() {
        val clean = OutboundSecurityGuard.sanitizeEmailHeaderValue("Hello\r\nBcc: attacker@evil.com")
        assertFalse("\r" in clean || "\n" in clean)
    }

    @Test fun checksPkceStateExpirationWindow() {
        val t0 = 1_000_000L
        assertTrue(OutboundSecurityGuard.isPkceStateFresh(t0, nowMs = t0 + 60_000L))
        assertFalse(OutboundSecurityGuard.isPkceStateFresh(t0, nowMs = t0 + 11 * 60_000L))
        assertFalse(OutboundSecurityGuard.isPkceStateFresh(t0, nowMs = t0 - 1_000L))
    }

    @Test fun gatesCrossProviderFallbackWithPrivateContext() {
        val blocked = OutboundSecurityGuard.canFallbackToProvider(
            primaryBaseUrl = "https://api.openai.com/v1",
            fallbackBaseUrl = "https://api.deepseek.com/v1",
            containsPrivateContext = true,
            userApprovedFallback = false
        )
        assertFalse(blocked.first)

        val approved = OutboundSecurityGuard.canFallbackToProvider(
            primaryBaseUrl = "https://api.openai.com/v1",
            fallbackBaseUrl = "https://api.deepseek.com/v1",
            containsPrivateContext = true,
            userApprovedFallback = true
        )
        assertTrue(approved.first)
    }

    @Test fun trimsHistoryWhileKeepingSystemAndLatestMessages() {
        val msgs = listOf(
            OutboundSecurityGuard.HistoryMessage("system", "你是助手"),
            OutboundSecurityGuard.HistoryMessage("user", "很早之前的长消息".repeat(40)),
            OutboundSecurityGuard.HistoryMessage("assistant", "很早之前的长回复".repeat(40)),
            OutboundSecurityGuard.HistoryMessage("user", "最新问题")
        )
        val trimmed = OutboundSecurityGuard.trimHistoryToBudget(msgs, maxTokens = 80)
        assertEquals("system", trimmed.first().role)
        assertEquals("最新问题", trimmed.last().content)
        assertTrue(trimmed.size < msgs.size)
    }

    @Test fun oscillationGuardStopsAbabLoop() {
        val g = OutboundSecurityGuard.OscillationStopGuard(maxTotalStuckEvents = 5)
        assertFalse(g.shouldStop("A", madeProgress = false))
        assertFalse(g.shouldStop("B", madeProgress = false))
        assertTrue(g.shouldStop("A", madeProgress = false))
    }
}
