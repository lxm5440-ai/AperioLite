package com.xlm.aperiolite

import android.speech.SpeechRecognizer
import com.xlm.aperiolite.voice.VoiceInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 在线唤醒/通话（离线已取消）：联网错误分类与通话退避。 */
class OnlineSpeechTest {

    @Test fun onlineErrorsAreNotUserFault() {
        assertTrue(VoiceInput.isOnlineError(
            SpeechRecognizer.ERROR_NETWORK))
        assertTrue(VoiceInput.isOnlineError(
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT))
        assertTrue(VoiceInput.isOnlineError(
            SpeechRecognizer.ERROR_SERVER))
        // API 31 限流/服务端断开（字面量兼容低版本）
        assertTrue(VoiceInput.isOnlineError(10))
        assertTrue(VoiceInput.isOnlineError(11))
        assertFalse(VoiceInput.isOnlineError(
            SpeechRecognizer.ERROR_NO_MATCH))
        assertFalse(VoiceInput.isOnlineError(
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT))
        assertFalse(VoiceInput.isOnlineError(
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS))
    }

    @Test fun languageErrorsAreEngineFaultNotUserFault() {
        // 12=语言不支持、13=语言包不可用
        assertTrue(VoiceInput.isLanguageError(12))
        assertTrue(VoiceInput.isLanguageError(13))
        assertFalse(VoiceInput.isLanguageError(
            SpeechRecognizer.ERROR_NO_MATCH))
        assertFalse(VoiceInput.isOnlineError(12))
        // 通话退避与联网类同档，下一轮已换引擎不连环失败
        assertEquals(3000L, VoiceInput.callRelistenDelayMs(12, 1))
        assertEquals(10_000L, VoiceInput.callRelistenDelayMs(13, 9))
    }

    @Test fun callRelistenBackoffLongerForOnlineErrors() {
        val net = SpeechRecognizer.ERROR_NETWORK
        assertEquals(3000L, VoiceInput.callRelistenDelayMs(net, 1))
        assertEquals(6000L, VoiceInput.callRelistenDelayMs(net, 2))
        assertEquals(10_000L, VoiceInput.callRelistenDelayMs(net, 9))
        val noMatch = SpeechRecognizer.ERROR_NO_MATCH
        assertEquals(700L, VoiceInput.callRelistenDelayMs(noMatch, 1))
        assertEquals(8000L, VoiceInput.callRelistenDelayMs(noMatch, 99))
    }

    // ---- 按网络自动选识别引擎 ----
    private val google = VoiceInput.SpeechEngine(
        "com.google.android.googlequicksearchbox", "G", "谷歌")
    private val iflytek = VoiceInput.SpeechEngine(
        "com.iflytek.speechcloud", "I", "讯飞")
    private val samsung = VoiceInput.SpeechEngine(
        "com.samsung.android.bixby.agent", "S", "三星")
    private val own = VoiceInput.SpeechEngine(
        "com.xlm.aperiolite", "Circle", "自己")
    private val all = listOf(samsung, own, google, iflytek)
    private val now = 1_000_000L

    @Test fun vpnPrefersGoogleDirectPrefersDomestic() {
        assertEquals(google, VoiceInput.pickEngine(
            all, own.pkg, online = true, vpn = true,
            failedPkg = null, failedAt = 0, now = now))
        // 直连优先国内，讯飞排三星前
        assertEquals(iflytek, VoiceInput.pickEngine(
            all, own.pkg, online = true, vpn = false,
            failedPkg = null, failedAt = 0, now = now))
        // 没有国内引擎时直连退回谷歌，不装聋
        assertEquals(google, VoiceInput.pickEngine(
            listOf(google, own), own.pkg, online = true,
            vpn = false, failedPkg = null, failedAt = 0, now = now))
    }

    @Test fun offlineAndOwnOnlyPickNothing() {
        assertNull(VoiceInput.pickEngine(
            all, own.pkg, online = false, vpn = true,
            failedPkg = null, failedAt = 0, now = now))
        // 只剩自己注册的识别服务：选了会自己调自己，不选
        assertNull(VoiceInput.pickEngine(
            listOf(own), own.pkg, online = true, vpn = true,
            failedPkg = null, failedAt = 0, now = now))
    }

    @Test fun freshFailureDemotesEngineForRetry() {
        // 谷歌刚联网失败：开着 VPN 重试也先换讯飞
        assertEquals(iflytek, VoiceInput.pickEngine(
            all, own.pkg, online = true, vpn = true,
            failedPkg = google.pkg, failedAt = now - 60_000,
            now = now))
        // 冷却过了（10 分钟）恢复谷歌优先
        assertEquals(google, VoiceInput.pickEngine(
            all, own.pkg, online = true, vpn = true,
            failedPkg = google.pkg, failedAt = now - 11 * 60_000,
            now = now))
        // 只有一家时失败也不换（没得换），照常用它
        assertEquals(google, VoiceInput.pickEngine(
            listOf(google), own.pkg, online = true, vpn = true,
            failedPkg = google.pkg, failedAt = now - 60_000,
            now = now))
    }
}
