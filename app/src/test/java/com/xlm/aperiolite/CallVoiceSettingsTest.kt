package com.xlm.aperiolite

import com.xlm.aperiolite.voice.TtsVoiceSettings
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 通话声音设置纯逻辑：默认语速比系统默认快一截，
 * 调节范围夹在听得清的区间，坏值回默认不调哑。
 */
class CallVoiceSettingsTest {

    @Test fun defaultRateIsFasterThanSystemDefault() {
        assertEquals(1.15f, TtsVoiceSettings.DEFAULT_RATE, 0.001f)
        assertEquals(1.0f, TtsVoiceSettings.DEFAULT_PITCH, 0.001f)
        assertEquals(1.0f, TtsVoiceSettings.DEFAULT_VOLUME, 0.001f)
    }

    @Test fun valuesClampToAudibleRange() {
        assertEquals(0.7f, TtsVoiceSettings.rate(0.1f), 0.001f)
        assertEquals(1.8f, TtsVoiceSettings.rate(3f), 0.001f)
        assertEquals(1.3f, TtsVoiceSettings.rate(1.3f), 0.001f)
        assertEquals(0.7f, TtsVoiceSettings.pitch(0.2f), 0.001f)
        assertEquals(1.4f, TtsVoiceSettings.pitch(2f), 0.001f)
        assertEquals(0.2f, TtsVoiceSettings.volume(0f), 0.001f)
        assertEquals(1.0f, TtsVoiceSettings.volume(2f), 0.001f)
    }

    @Test fun badValuesFallBackToDefaults() {
        assertEquals(TtsVoiceSettings.DEFAULT_RATE,
            TtsVoiceSettings.rate(Float.NaN), 0.001f)
        assertEquals(TtsVoiceSettings.DEFAULT_PITCH,
            TtsVoiceSettings.pitch(Float.POSITIVE_INFINITY), 0.001f)
        assertEquals(TtsVoiceSettings.DEFAULT_VOLUME,
            TtsVoiceSettings.volume(Float.NaN), 0.001f)
    }
}
