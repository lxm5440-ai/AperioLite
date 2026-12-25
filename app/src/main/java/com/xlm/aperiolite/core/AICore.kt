package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.chatCompletionsUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Aperio AI Core: all chat providers enter through one routing contract.
 *
 * A provider adapter owns its native authentication, endpoint and wire format.
 * Unknown/custom providers remain user-configured compatible endpoints; AP never
 * silently redirects credentials or prompts to another vendor.
 */
object AICore {
    enum class Provider {
        COMPATIBLE,
        GEMINI_NATIVE,
        ANTHROPIC_NATIVE
    }

    data class Route(
        val provider: Provider,
        val toolFormat: ToolMessageProtocol.ProviderFormat
    ) {
        val label: String
            get() = when (provider) {
                Provider.COMPATIBLE -> "兼容接口"
                Provider.GEMINI_NATIVE -> "Gemini 原生接口"
                Provider.ANTHROPIC_NATIVE -> "Anthropic 原生接口"
            }
    }

    /** Resolve by explicit endpoint/key/model evidence; compatible is the safe default. */
    fun route(baseUrl: String, apiKey: String, model: String): Route {
        if (GeminiNative.isNative(baseUrl, apiKey, model)) {
            return Route(Provider.GEMINI_NATIVE,
                ToolMessageProtocol.ProviderFormat.GEMINI)
        }
        if (AnthropicNative.isNative(baseUrl, apiKey, model)) {
            return Route(Provider.ANTHROPIC_NATIVE,
                ToolMessageProtocol.ProviderFormat.ANTHROPIC)
        }
        return Route(Provider.COMPATIBLE,
            ToolMessageProtocol.ProviderFormat.OPENAI)
    }

    /** Build the authenticated request through the selected provider adapter. */
    fun request(baseUrl: String, apiKey: String, body: JSONObject): Request {
        val key = apiKey.trim()
        return when (route(baseUrl, key, body.optString("model")).provider) {
            Provider.GEMINI_NATIVE -> GeminiNative.request(baseUrl, key, body)
            Provider.ANTHROPIC_NATIVE -> AnthropicNative.request(baseUrl, key, body)
            Provider.COMPATIBLE -> Request.Builder()
                .url(chatCompletionsUrl(baseUrl))
                .header("Authorization", "Bearer $key")
                .post(body.toString().toRequestBody(
                    "application/json".toMediaType()))
                .build()
        }
    }

    /** Same route contract for components that need to serialize tool history. */
    fun toolFormat(baseUrl: String, apiKey: String, model: String) =
        route(baseUrl, apiKey, model).toolFormat
}
