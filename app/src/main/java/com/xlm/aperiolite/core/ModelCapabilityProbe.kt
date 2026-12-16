package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.ThinkingSupport
import com.xlm.aperiolite.data.chatCompletionsUrl
import com.xlm.aperiolite.data.normalizeModelBaseUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * AP1 式 API 能力检测：不靠模型名猜，逐项真发小请求实测。
 *
 * 顺序：聊天+流式（一次测两项）→ 工具调用 → 看图 → 原生思考。
 * 另外顺手读 /models 元数据拿上下文长度（有才显示，没有不编）。
 *
 * 判定原则（宁可标「未证实」，不假装支持）：
 * - 工具：真返回 tool_calls 才算支持；只把调用写成文字 = 不可靠，标不支持，
 *   这样聊天时就不会再带工具、也不会出现假调用。
 * - 看图：发一张纯红图问颜色，答对红色才算支持；接口拒绝图片参数 = 不支持。
 * - 思考：带原生参数且返回 reasoning 内容 = 支持；参数被接受但没见思考内容
 *   = 部分（△，照常传参数）；参数被明确拒绝 = 不支持（以后不乱传）。
 * - 限流/超时/网络问题标「未证实」，不误判成不支持。
 */
object ModelCapabilityProbe {

    data class Result(
        val caps: ModelCapabilities,
        /** 聊天本身通不通（地址/密钥/模型名对不对）。 */
        val chatOk: Boolean,
        /** 给用户看的一句结论（不含密钥）。 */
        val message: String
    )

    private data class Resp(
        val code: Int, val text: String, val json: JSONObject?,
        val networkError: String = ""
    ) {
        val ok: Boolean get() = code in 200..299 && networkError.isEmpty()
        val detail: String get() = (json?.optJSONObject("error")
            ?.optString("message")?.takeIf { it.isNotBlank() }
            ?: json?.optString("message")?.takeIf { it.isNotBlank() }
            ?: text).lowercase()
    }

    private val client: OkHttpClient by lazy {
        SharedHttp.base.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    // 64×64 纯红 PNG（132 字节），看图检测用，不上传用户照片
    private const val RED_PNG_DATA_URI =
        "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAEAAAABACAIAAAAlC+aJ" +
            "AAAAS0lEQVR42u3PQQkAAAgAsetfWiP4FgYrsKZeS0BAQEBAQEBAQEBAQEBAQEBA" +
            "QEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEDgsqnc8OJg6Ln3AAAAAElFTkSuQmCC"

    fun probe(
        base: String, key: String, model: String,
        onProgress: (String) -> Unit = {}
    ): Result {
        val b = base.trim(); val k = key.trim(); val m = model.trim()
        var chat = ModelCapabilities.UNKNOWN
        var tools = ModelCapabilities.UNKNOWN
        var vision = ModelCapabilities.UNKNOWN
        var thinking = ModelCapabilities.UNKNOWN
        var stream = ModelCapabilities.UNKNOWN
        var contextTokens = 0L
        val notes = mutableListOf<String>()

        onProgress("检测中 1/5：聊天和流式…")
        val chatResp = post(b, k, JSONObject().put("model", m)
            .put("messages", JSONArray().put(msg("user", "只回复一个字：好")))
            .put("stream", true).put("max_tokens", 128))
        if (chatResp.ok) {
            val parsed = parseStreamOrJson(chatResp.text)
            chat = if (parsed.first.isNotBlank() || parsed.second)
                ModelCapabilities.YES else ModelCapabilities.PARTIAL
            stream = if (parsed.second) ModelCapabilities.YES
                else ModelCapabilities.PARTIAL
            if (chat == ModelCapabilities.PARTIAL)
                notes += "聊天有响应但没返回内容"
            if (stream == ModelCapabilities.PARTIAL)
                notes += "接口没按流式返回"
        } else if (looksStreamUnsupported(chatResp)) {
            // 流式被拒不等于不能聊：关流式再测一次，分开判定
            stream = ModelCapabilities.NO
            val retry = post(b, k, JSONObject().put("model", m)
                .put("messages", JSONArray().put(msg("user", "只回复一个字：好")))
                .put("stream", false).put("max_tokens", 128))
            if (retry.ok && contentOf(retry.json).isNotBlank()) {
                chat = ModelCapabilities.YES
            } else {
                return fail(chat, stream, retry, notes)
            }
        } else {
            return fail(chat, stream, chatResp, notes)
        }

        onProgress("检测中 2/5：工具调用…")
        tools = probeTools(b, k, m, notes)

        onProgress("检测中 3/5：看图…")
        vision = probeVision(b, k, m, notes)

        onProgress("检测中 4/5：原生思考…")
        thinking = probeThinking(b, k, m, notes)

        onProgress("检测中 5/5：上下文长度…")
        contextTokens = probeContext(b, k, m)

        val caps = ModelCapabilities(
            chat = chat, tools = tools, vision = vision,
            thinking = thinking, stream = stream,
            contextTokens = contextTokens,
            checkedAt = System.currentTimeMillis(),
            note = notes.joinToString("；").take(220)
        )
        val message = caps.summary() +
            if (caps.note.isNotEmpty()) "（" + caps.note + "）" else ""
        return Result(caps, chatOk = true, message = message)
    }

    private fun fail(
        chat: String, stream: String, resp: Resp, notes: List<String>
    ): Result {
        val reason = when {
            resp.networkError.isNotEmpty() -> resp.networkError
            resp.code == 401 || resp.code == 403 -> "密钥不对或没权限"
            resp.code == 404 -> "地址或模型不对"
            resp.code == 429 -> "额度用完或太频繁，稍后再测"
            resp.code >= 500 -> "服务暂时出问题"
            else -> "请求失败（" + resp.code + "）"
        }
        val caps = ModelCapabilities(
            chat = if (resp.code == 429) ModelCapabilities.UNKNOWN
                else ModelCapabilities.NO,
            stream = stream,
            checkedAt = System.currentTimeMillis(),
            note = (notes + reason).joinToString("；").take(220)
        )
        return Result(caps, chatOk = false,
            message = reason + "，其余能力没测")
    }

    // ---- 工具：真返回 tool_calls 才算 ----

    private fun probeTools(
        b: String, k: String, m: String, notes: MutableList<String>
    ): String {
        fun body(toolChoice: Any?): JSONObject {
            val o = JSONObject().put("model", m)
                .put("messages", JSONArray()
                    .put(msg("system", "这是能力检测。必须调用工具，不要用文字回答。"))
                    .put(msg("user", "调用 capability_probe，参数 ok 为 true。")))
                .put("tools", JSONArray().put(JSONObject()
                    .put("type", "function")
                    .put("function", JSONObject()
                        .put("name", "capability_probe")
                        .put("description", "能力检测探针")
                        .put("parameters", JSONObject()
                            .put("type", "object")
                            .put("properties", JSONObject().put("ok",
                                JSONObject().put("type", "boolean")))
                            .put("required", JSONArray().put("ok"))))))
                .put("stream", false).put("max_tokens", 256)
            if (toolChoice != null) o.put("tool_choice", toolChoice)
            return o
        }
        var resp = post(b, k, body("required"))
        if (!resp.ok && "tool_choice" in resp.detail) {
            // 有的接口只认 auto / 不认 required，换 auto 再测，不直接判死
            resp = post(b, k, body("auto"))
        }
        if (resp.ok && hasProbeCall(resp.json)) return ModelCapabilities.YES
        if (resp.ok) {
            // 强制调用还只回文字：再用指定函数逼一次，还不调用就是不可靠
            val forced = post(b, k, body(JSONObject()
                .put("type", "function")
                .put("function", JSONObject().put("name", "capability_probe"))))
            if (forced.ok && hasProbeCall(forced.json))
                return ModelCapabilities.YES
            if (forced.ok || "tool_choice" in forced.detail) {
                notes += "工具只写成文字、没真调用"
                return ModelCapabilities.NO
            }
            return classifyError(forced, notes, "工具")
        }
        return classifyError(resp, notes, "工具")
    }

    private fun hasProbeCall(json: JSONObject?): Boolean {
        val message = json?.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message") ?: return false
        val calls = message.optJSONArray("tool_calls") ?: return false
        for (i in 0 until calls.length()) {
            val name = calls.optJSONObject(i)?.optJSONObject("function")
                ?.optString("name").orEmpty()
            if (name == "capability_probe") return true
        }
        return false
    }

    // ---- 看图：纯红图问颜色，答对才算 ----

    private fun probeVision(
        b: String, k: String, m: String, notes: MutableList<String>
    ): String {
        val parts = JSONArray()
            .put(JSONObject().put("type", "text")
                .put("text", "这张图片是什么颜色？只回答颜色名。"))
            .put(JSONObject().put("type", "image_url")
                .put("image_url", JSONObject().put("url", RED_PNG_DATA_URI)))
        val resp = post(b, k, JSONObject().put("model", m)
            .put("messages", JSONArray().put(JSONObject()
                .put("role", "user").put("content", parts)))
            .put("stream", false).put("max_tokens", 128))
        if (resp.ok) {
            val answer = contentOf(resp.json).lowercase()
            return when {
                "红" in answer || "red" in answer -> ModelCapabilities.YES
                answer.isBlank() -> {
                    notes += "看图没返回内容"
                    ModelCapabilities.UNKNOWN
                }
                else -> {
                    notes += "看图答错颜色（" + answer.take(20) + "）"
                    ModelCapabilities.NO
                }
            }
        }
        return classifyError(resp, notes, "看图")
    }

    // ---- 思考：原生参数 + reasoning 内容 ----

    private fun probeThinking(
        b: String, k: String, m: String, notes: MutableList<String>
    ): String {
        val kind = ThinkingSupport.kind(b, m)
        if (kind == ThinkingSupport.Kind.NONE) {
            notes += "这个模型没有原生思考"
            return ModelCapabilities.NO
        }
        // 已知模型族用它自己的参数；未知模型依次试通用参数，
        // 只有明确说不支持才换下一种，不盲试。
        val attempts: List<Pair<String, JSONObject>> = when (kind) {
            ThinkingSupport.Kind.EFFORT -> listOf(
                "reasoning_effort" to JSONObject().put("reasoning_effort", "low"))
            ThinkingSupport.Kind.THINKING_TYPE -> listOf(
                "thinking" to JSONObject().put("thinking",
                    JSONObject().put("type", "enabled")))
            ThinkingSupport.Kind.ENABLE_BUDGET -> listOf(
                "enable_thinking" to JSONObject()
                    .put("enable_thinking", true).put("thinking_budget", 1024))
            else -> listOf(
                "reasoning_effort" to JSONObject().put("reasoning_effort", "low"),
                "thinking" to JSONObject().put("thinking",
                    JSONObject().put("type", "enabled")),
                "enable_thinking" to JSONObject()
                    .put("enable_thinking", true).put("thinking_budget", 1024))
        }
        var last: Resp? = null
        for ((param, extra) in attempts) {
            val body = JSONObject().put("model", m)
                .put("messages", JSONArray().put(msg("user",
                    "17 加 25 等于多少？只回答数字。")))
                .put("stream", false).put("max_tokens", 1024)
            val keys = extra.keys()
            while (keys.hasNext()) {
                val key = keys.next(); body.put(key, extra.opt(key))
            }
            val resp = post(b, k, body)
            last = resp
            if (resp.ok) {
                return if (hasReasoning(resp.json)) ModelCapabilities.YES
                else {
                    notes += "思考参数可用、没见思考内容"
                    ModelCapabilities.PARTIAL
                }
            }
            if (!ThinkingSupport.looksLikeThinkingUnsupported(
                    resp.code, resp.detail) && param !in resp.detail) {
                return classifyError(resp, notes, "思考")
            }
            // 明确不支持这个参数：已知模型族直接判不支持，未知模型换下一种试
            if (kind != ThinkingSupport.Kind.UNKNOWN) {
                notes += "思考参数被接口拒绝"
                return ModelCapabilities.NO
            }
        }
        if (last != null) notes += "思考参数都被接口拒绝"
        return ModelCapabilities.NO
    }

    private fun hasReasoning(json: JSONObject?): Boolean {
        val message = json?.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message") ?: return false
        return listOf("reasoning_content", "reasoning", "thinking")
            .any { message.optString(it).isNotBlank() }
    }

    // ---- 上下文：/models 元数据有才报 ----

    private fun probeContext(b: String, k: String, m: String): Long {
        return try {
            val req = Request.Builder()
                .url(normalizeModelBaseUrl(b) + "/models")
                .header("Authorization", "Bearer " + k)
                .header("Accept", "application/json").build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return 0L
                val text = SharedHttp.limitedTruncate(r, 2 * 1024 * 1024)
                val data = JSONObject(text).optJSONArray("data")
                    ?: return 0L
                for (i in 0 until data.length()) {
                    val o = data.optJSONObject(i) ?: continue
                    if (o.optString("id") != m) continue
                    val direct = listOf("context_length", "max_model_len",
                        "context_window", "max_context_length")
                        .map { o.optLong(it, 0L) }.firstOrNull { it > 0 } ?: 0L
                    if (direct > 0) return direct
                    val top = o.optJSONObject("top_provider")
                    return top?.optLong("context_length", 0L) ?: 0L
                }
                0L
            }
        } catch (_: Exception) { 0L }
    }

    // ---- 基础请求/解析 ----

    private fun msg(role: String, content: String): JSONObject =
        JSONObject().put("role", role).put("content", content)

    private fun post(b: String, k: String, body: JSONObject): Resp {
        return try {
            val req = Request.Builder().url(chatCompletionsUrl(b))
                .header("Authorization", "Bearer " + k)
                .post(body.toString()
                    .toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(req).execute().use { r ->
                val text = SharedHttp.limitedTruncate(r, 512 * 1024)
                Resp(r.code, text,
                    runCatching { JSONObject(text) }.getOrNull())
            }
        } catch (_: java.net.SocketTimeoutException) {
            Resp(0, "", null, "检测超时")
        } catch (_: Exception) {
            Resp(0, "", null, "网络不通")
        }
    }

    private fun contentOf(json: JSONObject?): String {
        val message = json?.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message") ?: return ""
        val content = message.opt("content")
        return when (content) {
            is String -> content
            is JSONArray -> buildString {
                for (i in 0 until content.length()) {
                    append(content.optJSONObject(i)?.optString("text").orEmpty())
                }
            }
            else -> ""
        }
    }

    /** 返回 (正文+思考内容, 是否真流式)。 */
    private fun parseStreamOrJson(text: String): Pair<String, Boolean> {
        val trimmed = text.trim()
        if (!trimmed.startsWith("data:")) {
            val json = runCatching { JSONObject(trimmed) }.getOrNull()
            val reasoning = json?.optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("reasoning_content").orEmpty()
            return (contentOf(json) + reasoning) to false
        }
        val sb = StringBuilder()
        var sawChunk = false
        trimmed.lineSequence().forEach { line ->
            val data = line.trim().removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") return@forEach
            val delta = runCatching { JSONObject(data) }.getOrNull()
                ?.optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("delta") ?: return@forEach
            sawChunk = true
            sb.append(delta.optString("content"))
            sb.append(delta.optString("reasoning_content"))
        }
        return sb.toString() to sawChunk
    }

    private fun looksStreamUnsupported(resp: Resp): Boolean {
        if (resp.code !in listOf(400, 404, 422)) return false
        val d = resp.detail
        return "stream" in d && listOf("not supported", "unsupported",
            "unknown", "unrecognized", "unexpected", "invalid",
            "not allowed", "不支持").any { it in d }
    }

    /** 错误分类：明确不支持 = NO；限流/超时/网络/鉴权 = 未证实，不误判。 */
    private fun classifyError(
        resp: Resp, notes: MutableList<String>, label: String
    ): String {
        if (resp.networkError.isNotEmpty() || resp.code == 429 ||
            resp.code == 401 || resp.code == 403 || resp.code >= 500) {
            notes += label + "没测成（" +
                resp.networkError.ifEmpty { "HTTP " + resp.code } + "）"
            return ModelCapabilities.UNKNOWN
        }
        val d = resp.detail
        val unsupported = listOf("not supported", "unsupported", "unknown",
            "unrecognized", "unexpected", "invalid", "not allowed",
            "does not support", "不支持", "not a multimodal",
            "only text").any { it in d }
        return if (resp.code in listOf(400, 404, 422) && unsupported) {
            notes += label + "被接口拒绝"
            ModelCapabilities.NO
        } else {
            notes += label + "没测成（HTTP " + resp.code + "）"
            ModelCapabilities.UNKNOWN
        }
    }
}
