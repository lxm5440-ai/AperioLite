package com.xlm.aperiolite

import com.xlm.aperiolite.voice.MicHandoffTiming
import com.xlm.aperiolite.voice.OemWakeBackendRegistry
import com.xlm.aperiolite.voice.WakeBackend
import com.xlm.aperiolite.voice.WakeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OemWakeBackendRegistryTest {
    @Test fun detectsMajorOemFamilies() {
        assertEquals("Samsung", OemWakeBackendRegistry.detect("samsung", "samsung").brand)
        assertEquals("Xiaomi", OemWakeBackendRegistry.detect("Xiaomi", "Redmi").brand)
        assertEquals("vivo", OemWakeBackendRegistry.detect("vivo", "iQOO").brand)
        assertEquals("OPPO", OemWakeBackendRegistry.detect("OnePlus", "OnePlus").brand)
        assertEquals("Huawei", OemWakeBackendRegistry.detect("HUAWEI", "HUAWEI").brand)
        assertEquals("Honor", OemWakeBackendRegistry.detect("HONOR", "HONOR").brand)
        assertEquals("Meizu", OemWakeBackendRegistry.detect("Meizu", "Meizu").brand)
    }

    @Test fun recognizesOnlyKnownAssistantPackagesForProfile() {
        val samsung = OemWakeBackendRegistry.detect("samsung", "samsung")
        assertTrue(OemWakeBackendRegistry.isAssistantPackage(
            samsung, "com.samsung.android.bixby.agent"))
        assertFalse(OemWakeBackendRegistry.isAssistantPackage(
            samsung, "com.miui.voiceassist"))
    }

    @Test fun autoSelectsOemThenDspThenOffline() {
        val samsung = OemWakeBackendRegistry.detect("samsung", "samsung")
        val generic = OemWakeBackendRegistry.detect("Google", "Pixel")
        assertEquals(WakeBackend.OEM_ASSISTANT_WINDOW,
            OemWakeBackendRegistry.select(WakeMode.AUTO, samsung, true))
        assertEquals(WakeBackend.ANDROID_DSP_HOTWORD,
            OemWakeBackendRegistry.select(WakeMode.AUTO, generic, true))
        assertEquals(WakeBackend.OFFLINE_KEYWORD,
            OemWakeBackendRegistry.select(WakeMode.AUTO, generic, false))
        assertEquals(WakeBackend.NONE,
            OemWakeBackendRegistry.select(WakeMode.DISABLED, samsung, true))
    }

    @Test fun explicitModesDegradeSafely() {
        val generic = OemWakeBackendRegistry.detect("Google", "Pixel")
        assertEquals(WakeBackend.OFFLINE_KEYWORD,
            OemWakeBackendRegistry.select(WakeMode.ANDROID_DSP, generic, false))
        assertEquals(WakeBackend.OFFLINE_KEYWORD,
            OemWakeBackendRegistry.select(WakeMode.OEM_ASSISTANT, generic, false))
        assertEquals(WakeBackend.OFFLINE_KEYWORD,
            OemWakeBackendRegistry.select(WakeMode.OFFLINE, generic, true))
    }

    @Test fun micHandoffRetriesAreBounded() {
        assertEquals(0L, MicHandoffTiming.retryDelayMs(0))
        assertEquals(120L, MicHandoffTiming.retryDelayMs(1))
        assertEquals(240L, MicHandoffTiming.retryDelayMs(2))
        assertEquals(480L, MicHandoffTiming.retryDelayMs(3))
        assertEquals(600L, MicHandoffTiming.retryDelayMs(4))
        assertTrue(MicHandoffTiming.shouldRetry(5, 1_900L))
        assertFalse(MicHandoffTiming.shouldRetry(6, 100L))
        assertFalse(MicHandoffTiming.shouldRetry(2, 2_000L))
    }
}
