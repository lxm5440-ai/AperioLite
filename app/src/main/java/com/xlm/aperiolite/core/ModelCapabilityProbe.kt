package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.MediaGenSupport
import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.ModelToolSupport
import com.xlm.aperiolite.data.ThinkingSupport
import com.xlm.aperiolite.data.chatCompletionsUrl
import com.xlm.aperiolite.data.normalizeModelBaseUrl
import com.xlm.aperiolite.tools.toolCallParts
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * AP1 式 API 能力检测：不靠模型名猜，逐项真发小请求实测。
 *
 * 顺序：聊天+流式（一次测两项）→ 工具调用 → 看图 → 原生思考。
 * 另外顺手读 /models 元数据拿上下文长度（有才显示，没有不编）。
 * 例外：只回工具选择的专用模型（如 ScaleDown toolcall）请求必须带 tools，
 * 纯聊天请求会被 400 拒——这类直接带 tools 测工具+流式，聊天/看图/思考
 * 标✕并明说不能当聊天模型，不能在第一步就判整份配置失败。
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
        /** 这份配置可用不可用：聊天通，或工具专用模型带 tools 测通。 */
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
        SharedHttp.client(SharedHttp.Timeouts.PROBE)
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
        // 只回工具选择的专用模型：已知的不发注定被拒的纯聊天请求，
        // 未知的等接口明说「必须带 tools」再转这条路，不直接判失败
        var toolOnly = ModelToolSupport.isToolOnlyModel(b, m)
        if (toolOnly) {
            chat = ModelCapabilities.NO
            notes += "只回工具选择、不能聊天，适合测插件路由，别当聊天模型"
        } else {
            onProgress("检测中 1/6：聊天和流式…")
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
            } else if (ModelToolSupport.looksLikeToolsRequired(
                    chatResp.code, chatResp.detail)) {
                toolOnly = true
                chat = ModelCapabilities.NO
                notes += "只回工具选择、不能聊天，适合测插件路由，别当聊天模型"
            } else if (looksStreamUnsupported(chatResp)) {
                // 流式被拒不等于不能聊：关流式再测一次，分开判定
                stream = ModelCapabilities.NO
                val retry = post(b, k, JSONObject().put("model", m)
                    .put("messages", JSONArray()
                        .put(msg("user", "只回复一个字：好")))
                    .put("stream", false).put("max_tokens", 128))
                if (retry.ok && contentOf(retry.json).isNotBlank()) {
                    chat = ModelCapabilities.YES
                } else if (ModelToolSupport.looksLikeToolsRequired(
                        retry.code, retry.detail)) {
                    toolOnly = true
                    chat = ModelCapabilities.NO
                    stream = ModelCapabilities.UNKNOWN
                    notes += "只回工具选择、不能聊天，适合测插件路由，别当聊天模型"
                } else {
                    return fail(b, m, chat, stream, retry, notes)
                }
            } else {
                return fail(b, m, chat, stream, chatResp, notes)
            }
        }

        onProgress("检测中 2/6：工具调用（带 tools）…")
        tools = probeTools(b, k, m, notes)

        if (toolOnly) {
            // 看图/思考都要靠文字回答，这类模型只回工具选择，直接标✕不白发请求；
            // 流式单独带 tools 测，测不出就标未证实
            vision = ModelCapabilities.NO
            thinking = ModelCapabilities.NO
            onProgress("检测中 3/6：流式（带 tools）…")
            stream = if (tools == ModelCapabilities.YES)
                probeToolStream(b, k, m, notes) else ModelCapabilities.UNKNOWN
            onProgress("检测中 4/6：看图和思考（工具专用模型跳过）…")
        } else {
            onProgress("检测中 3/6：看图…")
            vision = probeVision(b, k, m, notes)

            onProgress("检测中 4/6：原生思考…")
            thinking = probeThinking(b, k, m, notes)
        }

        onProgress("检测中 5/6：上下文长度…")
        contextTokens = probeContext(b, k, m)
        if (contextTokens <= 0) notes += "上下文接口没给"

        onProgress("检测中 6/6：生图和生视频…")
        // 不真生成（防扣费/耗额度）：按模型族和供应商默认生成模型判定，
        // △ 表示账号可调、首次真生成再实证回写 ✓/✕
        val imageGen = MediaGenSupport.guess(b, m, false)
        val videoGen = MediaGenSupport.guess(b, m, true)
        if (imageGen == ModelCapabilities.PARTIAL ||
            videoGen == ModelCapabilities.PARTIAL)
            notes += "生图/生视频检测没真生成，首次生成实证"

        val caps = ModelCapabilities(
            chat = chat, tools = tools, vision = vision,
            thinking = thinking, stream = stream,
            contextTokens = contextTokens,
            checkedAt = System.currentTimeMillis(),
            note = notes.joinToString("；").take(220),
            imageGen = imageGen, videoGen = videoGen
        )
        val message = (if (toolOnly) "工具专用模型（不能聊天）：" else "") +
            caps.summary() +
            if (caps.note.isNotEmpty()) "（" + caps.note + "）" else ""
        // 工具专用模型带 tools 真测通 = 地址/密钥/模型可用，结果要存回配置卡；
        // 带 tools 都测不通才算这份配置不可用
        return Result(caps,
            chatOk = !toolOnly || tools == ModelCapabilities.YES,
            message = message)
    }

    private fun fail(
        b: String, m: String, chat: String, stream: String,
        resp: Resp, notes: List<String>
    ): Result {
        val reason = when {
            resp.networkError.isNotEmpty() -> resp.networkError
            resp.code == 401 || resp.code == 403 -> "密钥不对或没权限"
            resp.code == 404 -> "地址或模型不对"
            resp.code == 429 -> "额度用完或太频繁，稍后再测"
            resp.code >= 500 -> "服务暂时出问题"
            else -> "请求失败（" + resp.code + "）"
        }
        // 生成专用模型（cogview/cogvideo 等）聊天测不过是正常的，
        // 生图/生视频判定照样带上，生成路由按它走
        val imageGen = MediaGenSupport.guess(b, m, false)
        val videoGen = MediaGenSupport.guess(b, m, true)
        // guess 最高只给 △，生成专用模型按模型名形状判断
        val genOnly = MediaGenSupport.isImageModel(m) ||
            MediaGenSupport.isVideoModel(m)
        val caps = ModelCapabilities(
            chat = if (resp.code == 429 || resp.code >= 500 || resp.code == 0)
                ModelCapabilities.UNKNOWN else ModelCapabilities.NO,
            stream = stream,
            checkedAt = System.currentTimeMillis(),
            note = (notes + reason).joinToString("；").take(220),
            imageGen = imageGen, videoGen = videoGen
        )
        return Result(caps, chatOk = false,
            message = if (genOnly)
                "这是生成专用模型，不能聊天；" +
                    (if (MediaGenSupport.isImageModel(m)) "生图△ " else "") +
                    (if (MediaGenSupport.isVideoModel(m)) "生视频△" else "") +
                    "（首次生成成功才实证✓），说「生成图片…」就能用"
            else reason + "，其余能力没测")
    }

    // ---- 工具：真返回 tool_calls 才算 ----

    /** 带 tools 的检测请求体（工具/流式共用，toolcall 专用模型必须带）。 */
    private fun toolProbeBody(
        m: String, toolChoice: Any?, stream: Boolean = false
    ): JSONObject {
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
            .put("stream", stream).put("max_tokens", 256)
        if (toolChoice != null) o.put("tool_choice", toolChoice)
        return o
    }

    private fun probeTools(
        b: String, k: String, m: String, notes: MutableList<String>
    ): String {
        fun body(toolChoice: Any?): JSONObject =
            toolProbeBody(m, toolChoice)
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
        if (GeminiNative.hasToolCall(json, "capability_probe")) return true
        if (AnthropicNative.hasToolCall(json, "capability_probe"))
            return true
        val message = json?.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message") ?: return false
        val calls = message.optJSONArray("tool_calls") ?: return false
        for (i in 0 until calls.length()) {
            val name = calls.optJSONObject(i).toolCallParts().first
            if (name == "capability_probe") return true
        }
        return false
    }

    /** 工具专用模型的流式：带 tools 发 stream=true，真收到 SSE 分片才算。 */
    private fun probeToolStream(
        b: String, k: String, m: String, notes: MutableList<String>
    ): String {
        var resp = post(b, k, toolProbeBody(m, "required", stream = true))
        if (!resp.ok && "tool_choice" in resp.detail)
            resp = post(b, k, toolProbeBody(m, "auto", stream = true))
        if (resp.ok) {
            val parsed = parseStreamOrJson(resp.text)
            if (parsed.second) return ModelCapabilities.YES
            notes += "带 tools 也没按流式返回"
            return ModelCapabilities.PARTIAL
        }
        if (looksStreamUnsupported(resp)) {
            notes += "接口不支持流式"
            return ModelCapabilities.NO
        }
        return classifyError(resp, notes, "流式")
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
            // Gemini 原生：reasoning_effort 会被适配层转成
            // thinkingLevel/thinkingBudget + includeThoughts
            ThinkingSupport.Kind.GEMINI -> listOf(
                "reasoning_effort" to JSONObject()
                    .put("reasoning_effort", "low"))
            // Anthropic 原生：reasoning_effort 转 thinking budget，
            // 返回 thinking 块才算真思考
            ThinkingSupport.Kind.ANTHROPIC -> listOf(
                "reasoning_effort" to JSONObject()
                    .put("reasoning_effort", "low"))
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
        if (GeminiNative.hasReasoning(json)) return true
        if (AnthropicNative.hasReasoning(json)) return true
        val message = json?.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message") ?: return false
        return listOf("reasoning_content", "reasoning", "thinking")
            .any { message.optString(it).isNotBlank() }
    }

    // ---- 上下文：/models 元数据有才报 ----

    private fun probeContext(b: String, k: String, m: String): Long {
        fun fetch(req: Request): String? = try {
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) null
                else SharedHttp.limitedTruncate(r, 2 * 1024 * 1024)
            }
        } catch (_: Exception) { null }
        return try {
            if (AnthropicNative.isNative(b, k, m)) {
                val text = fetch(AnthropicNative.modelsRequest(b, k))
                    ?: return 0L
                return AnthropicNative.contextTokens(text, m)
            }
            val nativeGemini = GeminiNative.isNative(b, k, m)
            if (nativeGemini) {
                // 分页拉全：模型不在第一页时以前查不到上下文
                for (page in GeminiNative.modelPages(b, k) { fetch(it) }) {
                    val ctx = GeminiNative.contextTokens(page, m)
                    if (ctx > 0) return ctx
                }
                return 0L
            }
            val base = normalizeModelBaseUrl(b)
            if (!HostGuard.requireHttpsForKey(base + "/models", k)) {
                return 0L
            }
            fun req(url: String) = Request.Builder().url(url)
                .header("Authorization", "Bearer " + k)
                .header("Accept", "application/json").build()
            // 先读列表元数据（各家字段名不一，统一解析）
            fetch(req(base + "/models"))?.let { text ->
                val data = runCatching {
                    JSONObject(text).optJSONArray("data") }.getOrNull()
                if (data != null) {
                    for (i in 0 until data.length()) {
                        val o = data.optJSONObject(i) ?: continue
                        if (o.optString("id") != m) continue
                        val ctx = ModelCapabilities.contextFromJson(o)
                        if (ctx > 0) return ctx
                    }
                }
            }
            // 列表没给就问单个模型详情（不少中转只在详情里给上下文）
            val encoded = java.net.URLEncoder.encode(m, "UTF-8")
                .replace("+", "%20")
            fetch(req(base + "/models/" + encoded))?.let { text ->
                val o = runCatching { JSONObject(text) }.getOrNull()
                val ctx = ModelCapabilities.contextFromJson(
                    o?.optJSONObject("data") ?: o)
                if (ctx > 0) return ctx
            }
            0L
        } catch (_: Exception) { 0L }
    }

    // ---- 基础请求/解析 ----

    private fun msg(role: String, content: String): JSONObject =
        JSONObject().put("role", role).put("content", content)

    private fun post(b: String, k: String, body: JSONObject): Resp {
        val model = body.optString("model")
        val nativeGemini = GeminiNative.isNative(b, k, model)
        val nativeAnthropic = !nativeGemini &&
            AnthropicNative.isNative(b, k, model)
        // 带密钥发送统一过 https 闸门（原生地址已强制 https）
        if (!nativeGemini && !nativeAnthropic &&
            !HostGuard.requireHttpsForKey(chatCompletionsUrl(b), k)) {
            return Resp(0, "", null, HostGuard.KEY_NOT_SENT_TEXT)
        }
        return try {
            val req = if (nativeGemini) {
                GeminiNative.request(b, k, body)
            } else if (nativeAnthropic) {
                AnthropicNative.request(b, k, body)
            } else {
                Request.Builder().url(chatCompletionsUrl(b))
                    .header("Authorization", "Bearer " + k)
                    .post(body.toString()
                        .toRequestBody("application/json".toMediaType()))
                    .build()
            }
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
        val nativeText = GeminiNative.contentOf(json)
        if (nativeText.isNotEmpty()) return nativeText
        val anthropicText = AnthropicNative.contentOf(json)
        if (anthropicText.isNotEmpty()) return anthropicText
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
            val nativeParsed = GeminiNative.parseResponse(json)
            if (nativeParsed.text.isNotEmpty() ||
                nativeParsed.reasoning.isNotEmpty() ||
                nativeParsed.calls.isNotEmpty()) {
                return (nativeParsed.text + nativeParsed.reasoning) to false
            }
            val anthropicParsed = AnthropicNative.parseResponse(json)
            if (anthropicParsed.text.isNotEmpty() ||
                anthropicParsed.reasoning.isNotEmpty() ||
                anthropicParsed.calls.isNotEmpty()) {
                return (anthropicParsed.text +
                    anthropicParsed.reasoning) to false
            }
            val reasoning = json?.optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("reasoning_content").orEmpty()
            return (contentOf(json) + reasoning) to false
        }
        val sb = StringBuilder()
        var sawChunk = false
        val anthropicStream = AnthropicNative.StreamParser()
        trimmed.lineSequence().forEach { line ->
            val data = line.trim().removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") return@forEach
            val chunkJson = runCatching { JSONObject(data) }.getOrNull()
                ?: return@forEach
            if (AnthropicNative.isStreamEvent(chunkJson)) {
                val piece = anthropicStream.feed(chunkJson)
                if (piece.text.isNotEmpty() ||
                    piece.reasoning.isNotEmpty() ||
                    piece.calls.isNotEmpty()) {
                    sawChunk = true
                    sb.append(piece.text)
                    sb.append(piece.reasoning)
                }
                return@forEach
            }
            val nativeParsed = GeminiNative.parseResponse(chunkJson)
            if (nativeParsed.text.isNotEmpty() ||
                nativeParsed.reasoning.isNotEmpty() ||
                nativeParsed.calls.isNotEmpty()) {
                sawChunk = true
                sb.append(nativeParsed.text)
                sb.append(nativeParsed.reasoning)
                return@forEach
            }
            val delta = chunkJson.optJSONArray("choices")
                ?.optJSONObject(0)?.optJSONObject("delta")
                ?: return@forEach
            sawChunk = true
            sb.append(delta.optString("content"))
            sb.append(delta.optString("reasoning_content"))
        }
        return sb.toString() to sawChunk
    }

    private fun looksStreamUnsupported(resp: Resp): Boolean =
        ModelToolSupport.looksLikeStreamUnsupported(resp.code, resp.detail)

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
