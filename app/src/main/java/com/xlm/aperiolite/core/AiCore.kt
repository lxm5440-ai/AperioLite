package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.ModelPresets
import com.xlm.aperiolite.data.ModelProfile
import com.xlm.aperiolite.data.ModelRole
import com.xlm.aperiolite.data.Store

/**
 * Aperio AI Core：模型与 API 的统一调度门面。
 *
 * 供应商是可替换的传输适配器；会话、记忆、工具权限和任务状态归 AP。
 * 当前协议适配包括 Chat Completions 兼容格式、Gemini 原生和 Anthropic 原生；
 * 兼容格式只表示请求格式，不要求注册或调用 OpenAI 服务。
 */
object AiCore {
    enum class Protocol { CHAT_COMPLETIONS_COMPATIBLE, GEMINI_NATIVE, ANTHROPIC_NATIVE }

    enum class Task(val role: ModelRole?) {
        CHAT(null),
        TOOL_SELECTION(ModelRole.TOOL_PICK),
        VISION(ModelRole.VISION),
        TRANSLATE(ModelRole.TRANSLATE),
        SUMMARY(ModelRole.SUMMARY)
    }

    data class Route(
        val task: Task,
        val profile: ModelProfile,
        val provider: String,
        val protocol: Protocol
    )

    /** 统一解析任务模型；绑定失效时沿用 Store 的自动回退规则。 */
    fun resolve(store: Store, task: Task = Task.CHAT): Route? {
        val profiles = store.profiles()
        val profile = if (task.role == null) {
            store.currentProfile()
        } else {
            val selectedId = store.resolveModelRole(task.role).candidate?.id
            profiles.firstOrNull { it.id == selectedId } ?: store.currentProfile()
        }
        if (profile.baseUrl.isBlank() || profile.model.isBlank()) return null
        val protocol = when {
            HostGuard.isGemini(profile.baseUrl) -> Protocol.GEMINI_NATIVE
            HostGuard.isAnthropic(profile.baseUrl) -> Protocol.ANTHROPIC_NATIVE
            else -> Protocol.CHAT_COMPLETIONS_COMPATIBLE
        }
        return Route(task, profile,
            ModelPresets.providerOf(profile.name, profile.baseUrl), protocol)
    }

    /** 自动聊天模型 + 工具选择模型的统一入口。 */
    fun resolveToolRoute(store: Store): AutoToolRouter.Route? =
        AutoToolRouter.resolve(store)
}
