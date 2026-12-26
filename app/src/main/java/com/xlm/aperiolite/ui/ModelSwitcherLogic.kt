package com.xlm.aperiolite.ui

import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.ModelPresets
import com.xlm.aperiolite.data.ModelProfile
import com.xlm.aperiolite.data.ModelProfileDelete

/**
 * Pure, unit-testable helpers for the redesigned model switcher UI.
 * Keeps model capability badges distinct from external connector capabilities.
 */
object ModelSwitcherLogic {

    enum class ConnectionState {
        CONNECTED,
        FAILED,
        UNTESTED,
        UNCONFIGURED
    }

    fun providerLabel(profile: ModelProfile): String {
        val label = ModelPresets.providerOf(profile.name, profile.baseUrl).trim()
        return label.ifBlank { "自定义" }
    }

    fun connectionState(profile: ModelProfile): ConnectionState = when {
        ModelProfileDelete.isUnconfigured(profile) -> ConnectionState.UNCONFIGURED
        profile.testState == "ok" -> ConnectionState.CONNECTED
        profile.testState == "fail" -> ConnectionState.FAILED
        else -> ConnectionState.UNTESTED
    }

    fun connectionStatusLabel(profile: ModelProfile): String = when (connectionState(profile)) {
        ConnectionState.CONNECTED -> "已连通"
        ConnectionState.FAILED -> "连接异常"
        ConnectionState.UNTESTED -> "待测试"
        ConnectionState.UNCONFIGURED -> "未配置"
    }

    fun filterProfiles(profiles: List<ModelProfile>, query: String): List<ModelProfile> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return profiles
        return profiles.filter { profile ->
            profile.name.lowercase().contains(q) ||
                profile.model.lowercase().contains(q) ||
                profile.baseUrl.lowercase().contains(q) ||
                providerLabel(profile).lowercase().contains(q)
        }
    }

    fun capabilityTags(caps: ModelCapabilities): List<String> = buildList {
        if (caps.tools == ModelCapabilities.YES) add("工具")
        if (caps.vision == ModelCapabilities.YES) add("视觉")
        if (caps.thinking == ModelCapabilities.YES) add("思考")
        if (caps.stream == ModelCapabilities.YES) add("流式")
        if (caps.imageGen == ModelCapabilities.YES) add("生图")
        if (caps.videoGen == ModelCapabilities.YES) add("视频")
    }
}
