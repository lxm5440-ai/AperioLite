package com.xlm.aperiolite.ui

import com.xlm.aperiolite.voice.VoiceExitGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PriorityBatch6Test {

    @Test
    fun orbPresetsAndClampBoundsStayUsable() {
        assertEquals(4, OrbAppearancePresets.ALL.size)
        assertEquals("obsidian", OrbAppearancePresets.byId("OBSIDIAN").id)
        assertEquals("aurora", OrbAppearancePresets.byId("unknown").id)

        assertEquals(38, OrbAppearancePresets.clampSizeDp(10))
        assertEquals(72, OrbAppearancePresets.clampSizeDp(200))
        assertEquals(0.45f, OrbAppearancePresets.clampOpacity(0.1f), 0.001f)
        assertEquals(1.0f, OrbAppearancePresets.clampOpacity(2.0f), 0.001f)
        assertEquals(0.0f, OrbAppearancePresets.clampGlow(-0.5f), 0.001f)
        assertEquals(1.8f, OrbAppearancePresets.clampMotion(5.0f), 0.001f)
    }

    @Test
    fun chatReadabilityDetectsFailureRetryAndLongMessages() {
        val steps = listOf(1L to "收到你的话", 2L to "调用工具执行失败：超时")
        assertTrue(ChatReadabilityLogic.shouldOfferRetry(steps))
        assertFalse(ChatReadabilityLogic.shouldOfferRetry(listOf(1L to "生成完成")))

        val longText = "A".repeat(1200)
        assertTrue(ChatReadabilityLogic.isLongMessage(longText))
        val preview = ChatReadabilityLogic.collapsedPreview(longText, maxChars = 100)
        assertTrue(preview.endsWith("…"))
        assertEquals(101, preview.length)
    }

    @Test
    fun voiceExitGuardBlocksUnwantedWakeAndRestoresTarget() {
        assertTrue(
            VoiceExitGuard.shouldAutoStartStandby(
                wakeDesired = true,
                userDisabledWake = false,
                isVoiceSessionActive = false,
                hasMicPermission = true
            )
        )
        assertFalse(
            VoiceExitGuard.shouldAutoStartStandby(
                wakeDesired = true,
                userDisabledWake = true,
                isVoiceSessionActive = false,
                hasMicPermission = true
            )
        )
        assertFalse(
            VoiceExitGuard.shouldAutoStartStandby(
                wakeDesired = true,
                userDisabledWake = false,
                isVoiceSessionActive = true,
                hasMicPermission = true
            )
        )
        assertEquals(
            VoiceExitGuard.ReturnTarget.FLOATING_PANEL,
            VoiceExitGuard.returnTargetAfterVoice(wasFloatingPanelOpen = true)
        )
        assertEquals(
            VoiceExitGuard.ReturnTarget.PREVIOUS_APP,
            VoiceExitGuard.returnTargetAfterVoice(wasFloatingPanelOpen = false)
        )
    }
}
