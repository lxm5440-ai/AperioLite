package com.xlm.aperiolite.voice

/**
 * Multi-OEM wake backend registry.
 *
 * This layer only selects/detects a wake provider. It deliberately does not
 * claim that a vendor assistant exposes a public microphone-handoff API:
 * each OEM handoff still needs runtime verification on its ROM/version.
 */
enum class WakeMode { AUTO, OEM_ASSISTANT, ANDROID_DSP, OFFLINE, DISABLED }
enum class WakeBackend { OEM_ASSISTANT_WINDOW, ANDROID_DSP_HOTWORD, OFFLINE_KEYWORD, NONE }

data class OemWakeProfile(
    val brand: String,
    val assistantName: String,
    val wakePhrase: String?,
    val assistantPackages: Set<String>
) {
    val hasVendorAssistant: Boolean get() = assistantPackages.isNotEmpty()
}

object OemWakeBackendRegistry {
    private val profiles = listOf(
        OemWakeProfile("Samsung", "Bixby", "Hi Bixby", setOf(
            "com.samsung.android.bixby.agent",
            "com.samsung.android.bixby.wakeup",
            "com.samsung.android.bixby.service"
        )),
        OemWakeProfile("Xiaomi", "小爱同学", "小爱同学", setOf(
            "com.miui.voiceassist", "com.miui.voicetrigger",
            "com.xiaomi.aiasst.service", "com.xiaomi.voiceassistant"
        )),
        OemWakeProfile("vivo", "Jovi / 蓝心小V", "小V小V", setOf(
            "com.vivo.agent", "com.vivo.ai.copilot",
            "com.vivo.assistant", "com.vivo.voicewakeup"
        )),
        OemWakeProfile("OPPO", "小布", "小布小布", setOf(
            "com.heytap.speechassist", "com.coloros.speechassist",
            "com.oplus.speechassist", "com.oplus.breeno"
        )),
        OemWakeProfile("Huawei", "小艺", "小艺小艺", setOf(
            "com.huawei.vassistant", "com.huawei.hiassistant",
            "com.huawei.voicewakeup"
        )),
        OemWakeProfile("Honor", "YOYO", "你好 YOYO", setOf(
            "com.hihonor.magicvoice", "com.hihonor.voiceassistant",
            "com.hihonor.yoyo"
        )),
        OemWakeProfile("Meizu", "Aicy", "你好 Aicy", setOf(
            "com.meizu.voiceassistant", "com.meizu.ai.assistant"
        ))
    )

    fun detect(manufacturer: String?, brand: String?): OemWakeProfile {
        val m = manufacturer.orEmpty().lowercase()
        val b = brand.orEmpty().lowercase()
        return when {
            "samsung" in m || "samsung" in b -> profiles[0]
            "xiaomi" in m || "xiaomi" in b || "redmi" in b || "poco" in b -> profiles[1]
            "vivo" in m || "vivo" in b || "iqoo" in b -> profiles[2]
            "oppo" in m || "oppo" in b || "oneplus" in b || "realme" in b -> profiles[3]
            "huawei" in m || "huawei" in b -> profiles[4]
            "honor" in m || "honor" in b -> profiles[5]
            "meizu" in m || "meizu" in b -> profiles[6]
            else -> OemWakeProfile(
                brand = brand?.takeIf { it.isNotBlank() } ?: "Android",
                assistantName = "系统语音助手",
                wakePhrase = null,
                assistantPackages = emptySet()
            )
        }
    }

    fun isAssistantPackage(profile: OemWakeProfile, packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        return pkg.isNotEmpty() && profile.assistantPackages.any {
            it.lowercase() == pkg
        }
    }

    fun select(mode: WakeMode, profile: OemWakeProfile, androidDspAvailable: Boolean): WakeBackend =
        when (mode) {
            WakeMode.DISABLED -> WakeBackend.NONE
            WakeMode.OEM_ASSISTANT ->
                if (profile.hasVendorAssistant) WakeBackend.OEM_ASSISTANT_WINDOW
                else if (androidDspAvailable) WakeBackend.ANDROID_DSP_HOTWORD
                else WakeBackend.OFFLINE_KEYWORD
            WakeMode.ANDROID_DSP ->
                if (androidDspAvailable) WakeBackend.ANDROID_DSP_HOTWORD
                else WakeBackend.OFFLINE_KEYWORD
            WakeMode.OFFLINE -> WakeBackend.OFFLINE_KEYWORD
            WakeMode.AUTO -> when {
                profile.hasVendorAssistant -> WakeBackend.OEM_ASSISTANT_WINDOW
                androidDspAvailable -> WakeBackend.ANDROID_DSP_HOTWORD
                else -> WakeBackend.OFFLINE_KEYWORD
            }
        }
}

/** Bounded retry policy for waiting until an OEM assistant has released audio. */
object MicHandoffTiming {
    const val MAX_ATTEMPTS = 6
    const val MAX_WAIT_MS = 2_000L
    private const val INITIAL_DELAY_MS = 120L
    private const val MAX_DELAY_MS = 600L

    fun retryDelayMs(attempt: Int): Long {
        if (attempt <= 0) return 0L
        val shift = (attempt - 1).coerceAtMost(3)
        return minOf(INITIAL_DELAY_MS shl shift, MAX_DELAY_MS)
    }

    fun shouldRetry(attempt: Int, elapsedMs: Long): Boolean =
        attempt in 0 until MAX_ATTEMPTS && elapsedMs < MAX_WAIT_MS
}
