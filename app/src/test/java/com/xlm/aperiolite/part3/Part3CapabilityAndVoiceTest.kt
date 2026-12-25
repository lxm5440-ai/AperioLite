package com.xlm.aperiolite.part3

import com.xlm.aperiolite.part3.capability.CapabilityGrantState
import com.xlm.aperiolite.part3.capability.ClipboardReadRequest
import com.xlm.aperiolite.part3.capability.DeviceCapabilityManager
import com.xlm.aperiolite.part3.capability.DeviceCapabilityType
import com.xlm.aperiolite.part3.capability.SharePayload
import com.xlm.aperiolite.part3.voice.AudioRoute
import com.xlm.aperiolite.part3.voice.VoiceHardwareBridge
import com.xlm.aperiolite.part3.voice.VoiceSessionCoordinator
import com.xlm.aperiolite.part3.voice.VoiceSessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Part3CapabilityAndVoiceTest {

    @Test
    fun deviceCapabilityManagerEnforcesClipboardDownloadAndShareSecurity() {
        val mgr = DeviceCapabilityManager()

        // 运行时敏感权限默认未授权
        assertFalse(mgr.canUse(DeviceCapabilityType.NOTIFICATION_LISTENER))
        mgr.updatePermission(DeviceCapabilityType.CAMERA, CapabilityGrantState.GRANTED)
        assertTrue(mgr.canUse(DeviceCapabilityType.CAMERA))
        mgr.revoke(DeviceCapabilityType.CAMERA)
        assertFalse(mgr.canUse(DeviceCapabilityType.CAMERA))

        // 剪贴板前台+用户触发限制
        assertTrue(mgr.checkClipboardReadAllowed(ClipboardReadRequest(isAppInForeground = false, userInitiated = true)).isFailure)
        assertTrue(mgr.checkClipboardReadAllowed(ClipboardReadRequest(isAppInForeground = true, userInitiated = false)).isFailure)
        assertTrue(mgr.checkClipboardReadAllowed(ClipboardReadRequest(isAppInForeground = true, userInitiated = true)).isSuccess)

        // 下载文件名防路径穿越与危险后缀
        assertEquals("report_2026.pdf", DeviceCapabilityManager.sanitizeDownloadFileName("../../report_2026.pdf").getOrThrow())
        assertTrue(DeviceCapabilityManager.sanitizeDownloadFileName("malware.apk").isFailure)
        assertTrue(DeviceCapabilityManager.sanitizeDownloadFileName("script.sh").isFailure)

        // 分享载荷校验（禁止 file://）
        assertTrue(mgr.validateSharePayload(SharePayload("text/plain", text = "hello")).isSuccess)
        assertTrue(mgr.validateSharePayload(SharePayload("image/png", uriStrings = listOf("file:///data/secret.png"))).isFailure)
    }

    @Test
    fun voiceCoordinatorHandlesBargeInAudioFocusAndBluetoothFallback() {
        var playbackStops = 0
        var listenStarts = 0
        var abandonedFocus = false
        val bridge = object : VoiceHardwareBridge {
            override fun requestAudioFocus() = true
            override fun abandonAudioFocus() { abandonedFocus = true }
            override fun startListening() { listenStarts++ }
            override fun stopListening() {}
            override fun stopPlaybackImmediately() { playbackStops++ }
            override fun switchAudioRoute(route: AudioRoute) = true
        }
        val voice = VoiceSessionCoordinator(bridge)

        // 蓝牙连接后自动优先切换至 BLUETOOTH_SCO
        voice.onRouteAvailabilityChanged(AudioRoute.BLUETOOTH_SCO, true)
        assertTrue(voice.startSession(continuous = true))
        assertEquals(VoiceSessionState.LISTENING, voice.snapshot().state)
        assertEquals(AudioRoute.BLUETOOTH_SCO, voice.snapshot().activeRoute)

        voice.onPartialTranscript("今天天气", micRmsNormalized = 0.8f)
        assertEquals("今天天气", voice.snapshot().partialTranscript)
        voice.onSpeechEnded()
        assertEquals(VoiceSessionState.TRANSCRIBING, voice.snapshot().state)

        // 播报过程中用户打断 -> 立刻停播并切回聆听
        voice.onPlaybackStarted()
        assertEquals(VoiceSessionState.SPEAKING, voice.snapshot().state)
        assertTrue(voice.onUserBargeIn())
        assertEquals(1, playbackStops)
        assertEquals(VoiceSessionState.LISTENING, voice.snapshot().state)
        assertEquals(2, listenStarts)

        // 蓝牙断开自动回落至扬声器
        voice.onRouteAvailabilityChanged(AudioRoute.BLUETOOTH_SCO, false)
        assertEquals(AudioRoute.SPEAKER, voice.snapshot().activeRoute)

        // 结束会话释放音频焦点
        voice.endSession()
        assertTrue(abandonedFocus)
        assertEquals(VoiceSessionState.IDLE, voice.snapshot().state)
    }
}
