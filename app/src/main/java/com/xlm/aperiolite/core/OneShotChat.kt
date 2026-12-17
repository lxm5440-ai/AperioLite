package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.RestoreGate
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.data.chatCompletionsUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** 一次性模型调用失败：message 是给人看的中文，可直接显示。 */
class OneShotException(message: String) : Exception(message)

/**
 * 一次性（one-shot）模型调用：不带工具、不流式、同步等整段回复。
 * 主界面的 streamChat 是单飞的（streamGen/currentCall 全局一份），
 * 大文件分段并发 2-3 段不能拿它并发调，会互相顶掉；
 * 分段汇总这类「发一段、等一段」的活走这里，每段一个独立请求，
 * 共享连接池。合并/聊天仍走 streamChat 流式出字。
 * 必须在后台线程调用；[token] 是任务开始时领的停止令牌，
 * 点停止立刻取消在飞请求，回来也复查作废。
 */
object OneShotChat {

    fun chat(
        store: Store,
        prompt: String,
        token: Long,
        system: String = "你是 Aperio。用中文简洁回答，只依据给定的内容，" +
            "不要编造，没完成就明说。",
        maxTokens: Int = 0
    ): String {
        if (Stop.isStopped(token)) throw OneShotException("已停止")
        if (RestoreGate.isRestoring)
            throw OneShotException(RestoreGate.BLOCKED_TEXT)
        if (store.useLocalModel) throw OneShotException(
            "本地模型不能并发分段分析，换云端模型再试，或逐段分析")
        val base = store.baseUrl
        val key = store.apiKey
        val model = store.model
        if (key.isBlank()) throw OneShotException(
            "请先在模型配置填 API 密钥")
        if (model.isBlank()) throw OneShotException(
            "请先在模型配置填模型名")
        if (!HostGuard.requireHttpsForKey(
                chatCompletionsUrl(base), key))
            throw OneShotException(HostGuard.KEY_NOT_SENT_TEXT)

        val body = JSONObject()
            .put("model", model)
            .put("stream", false)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system")
                    .put("content", system))
                .put(JSONObject().put("role", "user")
                    .put("content", prompt)))
        if (maxTokens > 0) body.put("max_tokens", maxTokens)

        val nativeGemini = GeminiNative.isNative(base, key, model)
        val nativeAnthropic = !nativeGemini &&
            AnthropicNative.isNative(base, key, model)
        val req = if (nativeGemini) GeminiNative.request(base, key, body)
        else if (nativeAnthropic)
            AnthropicNative.request(base, key, body)
        else Request.Builder()
            .url(chatCompletionsUrl(base))
            .header("Authorization", "Bearer " + key.trim())
            .post(body.toString()
                .toRequestBody("application/json".toMediaType()))
            .build()

        val http = SharedHttp.client(connectSec = 15, readSec = 120,
            writeSec = 30)
        val call = http.newCall(req)
        // 点停止立刻取消在飞请求，不等读超时
        val unlisten = Stop.addListener { runCatching { call.cancel() } }
        try {
            val text = call.execute().use { r ->
                if (!r.isSuccessful) {
                    runCatching { SharedHttp.limitedTruncate(r, 8192) }
                    throw OneShotException(
                        ErrorText.http(r.code, "模型接口"))
                }
                val raw = SharedHttp.limitedTruncate(r, 2 * 1024 * 1024)
                if (nativeGemini || nativeAnthropic) {
                    val json = runCatching { JSONObject(raw) }
                        .getOrNull()
                    val (nativeText, nativeError) = if (nativeAnthropic)
                        AnthropicNative.parseResponse(json)
                            .let { it.text to it.error }
                    else GeminiNative.parseResponse(json)
                        .let { it.text to it.error }
                    nativeText.ifBlank {
                        throw OneShotException(nativeError
                            .takeIf { it.isNotBlank() }
                            ?: "模型没返回内容，换个说法或检查模型配置")
                    }
                } else {
                    val message = runCatching {
                        JSONObject(raw).getJSONArray("choices")
                            .getJSONObject(0).getJSONObject("message")
                    }.getOrNull()
                    val content = when (val c = message?.opt("content")) {
                        is String -> c
                        is JSONArray -> buildString {
                            for (i in 0 until c.length()) {
                                append(c.optJSONObject(i)
                                    ?.optString("text").orEmpty())
                            }
                        }
                        else -> ""
                    }
                    content.ifBlank {
                        throw OneShotException(
                            "模型没返回内容，换个说法或检查模型配置")
                    }
                }
            }
            if (Stop.isStopped(token)) throw OneShotException("已停止")
            return text.trim()
        } catch (e: OneShotException) {
            throw e
        } catch (e: Exception) {
            if (Stop.isStopped(token) || call.isCanceled())
                throw OneShotException("已停止")
            throw OneShotException(
                ErrorText.of(e, "连不上模型接口，检查网络或接口地址"))
        } finally {
            unlisten()
        }
    }
}
