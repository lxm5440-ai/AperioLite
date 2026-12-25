package com.xlm.aperiolite.part3.voice

/**
 * 语音交互会话协调器（第三部分 · 模块三）：
 * - 协作现有 voice/Voice.kt、CallBargeIn.kt 与 device/BluetoothHub.kt；
 * - 管理完整状态机（IDLE / LISTENING / TRANSCRIBING / SPEAKING / INTERRUPTED / ERROR）；
 * - 支持用户打断（barge-in）立刻停播并切回聆听、连续对话轮次管理；
 * - 蓝牙/有线耳机/扬声器/听筒音频路由优先级与断连自动回落；
 * - 音频焦点生命周期与实时动画强度包络计算。
 */
enum class VoiceSessionState {
    IDLE,
    LISTENING,
    TRANSCRIBING,
    SPEAKING,
    INTERRUPTED,
    ERROR
}

enum class AudioRoute {
    BLUETOOTH_SCO,
    BLUETOOTH_A2DP,
    WIRED_HEADSET,
    SPEAKER,
    EARPIECE
}

data class VoiceUiSnapshot(
    val state: VoiceSessionState,
    val activeRoute: AudioRoute,
    val hasAudioFocus: Boolean,
    val continuousMode: Boolean,
    val turnCount: Int,
    val animationLevel: Float, // 0.0 ~ 1.0
    val partialTranscript: String = "",
    val lastError: String = ""
)

interface VoiceHardwareBridge {
    fun requestAudioFocus(): Boolean
    fun abandonAudioFocus()
    fun startListening()
    fun stopListening()
    fun stopPlaybackImmediately()
    fun switchAudioRoute(route: AudioRoute): Boolean
}

class VoiceSessionCoordinator(
    private val bridge: VoiceHardwareBridge
) {
    private var state: VoiceSessionState = VoiceSessionState.IDLE
    private var hasFocus: Boolean = false
    private var continuousMode: Boolean = false
    private var turnCount: Int = 0
    private var animationLevel: Float = 0f
    private var partialTranscript: String = ""
    private var lastError: String = ""
    private val availableRoutes = LinkedHashSet<AudioRoute>(setOf(AudioRoute.SPEAKER, AudioRoute.EARPIECE))
    private var preferredRoute: AudioRoute? = null
    private var activeRoute: AudioRoute = AudioRoute.SPEAKER

    fun snapshot(): VoiceUiSnapshot = VoiceUiSnapshot(
        state = state,
        activeRoute = activeRoute,
        hasAudioFocus = hasFocus,
        continuousMode = continuousMode,
        turnCount = turnCount,
        animationLevel = animationLevel,
        partialTranscript = partialTranscript,
        lastError = lastError
    )

    fun startSession(continuous: Boolean = true): Boolean {
        if (!bridge.requestAudioFocus()) {
            state = VoiceSessionState.ERROR
            lastError = "无法获取音频焦点"
            return false
        }
        hasFocus = true
        continuousMode = continuous
        lastError = ""
        partialTranscript = ""
        selectBestRoute()
        bridge.startListening()
        state = VoiceSessionState.LISTENING
        animationLevel = 0.25f
        return true
    }

    fun onPartialTranscript(text: String, micRmsNormalized: Float = 0.5f) {
        if (state == VoiceSessionState.LISTENING) {
            partialTranscript = text
            animationLevel = micRmsNormalized.coerceIn(0.05f, 1.0f)
        }
    }

    fun onSpeechEnded() {
        if (state == VoiceSessionState.LISTENING) {
            bridge.stopListening()
            state = VoiceSessionState.TRANSCRIBING
            animationLevel = 0.35f
        }
    }

    fun onPlaybackStarted() {
        state = VoiceSessionState.SPEAKING
        turnCount++
        animationLevel = 0.7f
    }

    /** 用户在播报期间打断（barge-in）：立刻停止播报并切回聆听。 */
    fun onUserBargeIn(): Boolean {
        if (state != VoiceSessionState.SPEAKING) return false
        bridge.stopPlaybackImmediately()
        state = VoiceSessionState.INTERRUPTED
        partialTranscript = ""
        bridge.startListening()
        state = VoiceSessionState.LISTENING
        animationLevel = 0.4f
        return true
    }

    fun onPlaybackFinished() {
        if (continuousMode && hasFocus) {
            partialTranscript = ""
            bridge.startListening()
            state = VoiceSessionState.LISTENING
            animationLevel = 0.2f
        } else {
            endSession()
        }
    }

    fun onAudioFocusLost(permanent: Boolean) {
        hasFocus = false
        bridge.stopPlaybackImmediately()
        bridge.stopListening()
        if (permanent) {
            continuousMode = false
            state = VoiceSessionState.IDLE
            animationLevel = 0f
        } else {
            state = VoiceSessionState.INTERRUPTED
            animationLevel = 0.1f
        }
    }

    fun endSession() {
        continuousMode = false
        bridge.stopPlaybackImmediately()
        bridge.stopListening()
        if (hasFocus) {
            bridge.abandonAudioFocus()
            hasFocus = false
        }
        state = VoiceSessionState.IDLE
        animationLevel = 0f
        partialTranscript = ""
    }

    fun onRouteAvailabilityChanged(route: AudioRoute, connected: Boolean) {
        if (connected) {
            availableRoutes += route
        } else {
            availableRoutes -= route
            if (preferredRoute == route) preferredRoute = null
        }
        selectBestRoute()
    }

    fun setManualRoute(route: AudioRoute): Boolean {
        if (route !in availableRoutes) return false
        preferredRoute = route
        if (bridge.switchAudioRoute(route)) {
            activeRoute = route
            return true
        }
        return false
    }

    private fun selectBestRoute() {
        val priority = listOf(
            AudioRoute.BLUETOOTH_SCO,
            AudioRoute.BLUETOOTH_A2DP,
            AudioRoute.WIRED_HEADSET,
            AudioRoute.SPEAKER,
            AudioRoute.EARPIECE
        )
        val chosen = preferredRoute?.takeIf { it in availableRoutes }
            ?: priority.firstOrNull { it in availableRoutes }
            ?: AudioRoute.SPEAKER
        if (bridge.switchAudioRoute(chosen)) {
            activeRoute = chosen
        }
    }
}
