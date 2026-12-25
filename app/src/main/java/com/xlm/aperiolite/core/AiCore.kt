package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.ModelPresets
import com.xlm.aperiolite.data.ModelProfile
import com.xlm.aperiolite.data.ModelRole
import com.xlm.aperiolite.data.Store
import okhttp3.Request
import org.json.JSONObject

/**
 * Aperio AI Core：任务模型解析与传输协议之间的统一门面。
 *
 * AiCore 决定“这项任务使用哪份用户配置”；AICore 是底层协议适配器，
 * 决定“该配置如何安全地发请求”。两者不再各自猜测供应商/协议。
 * 凭据始终来自所选配置，绝不因失败而隐式转发给其他供应商。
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

    /**
     * 传输协议的唯一判定来源是 AICore，避免任务层仅按 host 猜协议、
     * 而真正请求层又按 endpoint/key/model 得出不同结果。
     */
    fun protocolFor(baseUrl: String, apiKey: String, model: String): Protocol =
        when (AICore.route(baseUrl, apiKey, model).provider) {
            AICore.Provider.GEMINI_NATIVE -> Protocol.GEMINI_NATIVE
            AICore.Provider.ANTHROPIC_NATIVE -> Protocol.ANTHROPIC_NATIVE
            AICore.Provider.COMPATIBLE -> Protocol.CHAT_COMPLETIONS_COMPATIBLE
        }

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
        val apiKey = runCatching { store.profileApiKey(profile.id) }
            .getOrDefault("")
        return Route(
            task = task,
            profile = profile,
            provider = ModelPresets.providerOf(profile.name, profile.baseUrl),
            protocol = protocolFor(profile.baseUrl, apiKey, profile.model)
        )
    }

    /**
     * 通过任务路由发请求。返回 null 表示没有可用模型/密钥；
     * 调用方应明确提示配置问题，不应悄悄换到另一家供应商。
     * 请求体会补齐所选配置的 model，但保留调用方的其他参数。
     */
    fun request(
        store: Store,
        task: Task,
        body: JSONObject
    ): Request? {
        val route = resolve(store, task) ?: return null
        val key = runCatching { store.profileApiKey(route.profile.id).trim() }
            .getOrDefault("")
        if (key.isEmpty()) return null
        val payload = JSONObject(body.toString())
        if (payload.optString("model").isBlank()) {
            payload.put("model", route.profile.model)
        }
        return AICore.request(route.profile.baseUrl, key, payload)
    }

    /** 自动聊天模型 + 工具选择模型的统一入口。 */
    fun resolveToolRoute(store: Store): AutoToolRouter.Route? =
        AutoToolRouter.resolve(store)
}
