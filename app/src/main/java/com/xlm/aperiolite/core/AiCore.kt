package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.ModelCapabilities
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
        // 请求前异步预热同源 TLS 连接；不携带密钥/正文，
        // 与 SharedHttp 共用连接池，紧随其后的模型请求可复用连接。
        Prewarm.warm(profile.baseUrl)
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

    enum class ErrorKind {
        MISSING_CONFIG,
        MISSING_KEY,
        AUTH_FAILED,
        RATE_LIMITED,
        MODEL_NOT_FOUND,
        TIMEOUT,
        NETWORK,
        SERVER_ERROR,
        UNKNOWN
    }

    data class NormalizedError(
        val kind: ErrorKind,
        val userMessage: String,
        val retryable: Boolean,
        val httpCode: Int = 0
    )

    enum class CapabilityFit {
        VERIFIED,
        UNVERIFIED,
        UNSUPPORTED
    }

    /** 统一错误分类与可读提示，供所有模型/连接器调用方复用。 */
    fun classifyError(httpCode: Int, message: String = ""): NormalizedError {
        val lower = message.lowercase()
        return when {
            httpCode == 401 || httpCode == 403 -> NormalizedError(
                ErrorKind.AUTH_FAILED,
                "模型鉴权失败（HTTP $httpCode），请检查 API Key 或权限。",
                retryable = false,
                httpCode = httpCode
            )
            httpCode == 404 -> NormalizedError(
                ErrorKind.MODEL_NOT_FOUND,
                "未找到指定模型或接口地址（HTTP 404），请检查模型名与 Base URL。",
                retryable = false,
                httpCode = httpCode
            )
            httpCode == 429 -> NormalizedError(
                ErrorKind.RATE_LIMITED,
                "请求过于频繁或额度已满（HTTP 429），请稍后重试。",
                retryable = true,
                httpCode = httpCode
            )
            httpCode in 500..599 -> NormalizedError(
                ErrorKind.SERVER_ERROR,
                "模型服务暂时异常（HTTP $httpCode），可稍后重试。",
                retryable = true,
                httpCode = httpCode
            )
            lower.contains("timeout") || lower.contains("timed out") -> NormalizedError(
                ErrorKind.TIMEOUT,
                "请求超时，请检查网络或适当放宽超时时间。",
                retryable = true,
                httpCode = httpCode
            )
            lower.contains("unable to resolve host") || lower.contains("connectexception") ||
                lower.contains("network") -> NormalizedError(
                ErrorKind.NETWORK,
                "网络连接失败，请检查设备网络状态。",
                retryable = true,
                httpCode = httpCode
            )
            else -> NormalizedError(
                ErrorKind.UNKNOWN,
                if (message.isNotBlank()) message else "模型调用失败，请重试。",
                retryable = false,
                httpCode = httpCode
            )
        }
    }

    /** 校验当前选中模型是否已验证具备任务所需能力（绝不猜测未测能力）。 */
    fun checkCapabilityFit(route: Route): CapabilityFit {
        val state = when (route.task) {
            Task.TOOL_SELECTION -> route.profile.caps.tools
            Task.VISION -> route.profile.caps.vision
            Task.CHAT, Task.TRANSLATE, Task.SUMMARY -> route.profile.caps.chat
        }
        return when (state) {
            ModelCapabilities.YES -> CapabilityFit.VERIFIED
            ModelCapabilities.NO -> CapabilityFit.UNSUPPORTED
            else -> CapabilityFit.UNVERIFIED
        }
    }

    /** 自动聊天模型 + 工具选择模型的统一入口。 */
    fun resolveToolRoute(store: Store): AutoToolRouter.Route? =
        AutoToolRouter.resolve(store)
}
