package com.xlm.aperiolite.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

/**
 * Google Gemini 原生通道。
 *
 * 2026 年 AI Studio 新发的 AQ. Auth Key 不能当普通 Bearer 密钥
 * 塞进 OpenAI 兼容入口；原生 generateContent / streamGenerateContent
 * 必须用 x-goog-api-key 头。这里把应用内部统一的 OpenAI 形状请求
 * （messages/tools/image_url）转换成 Gemini 原生形状，再把原生响应
 * 解析回正文/工具调用，聊天、唤醒窗、能力检测共用同一条通路。
 *
 * 触发规则：
 * - 地址是 generativelanguage.googleapis.com 的原生地址（/v1beta 等）；
 * - 或密钥是 AQ. 开头且模型是 Gemini（哪怕用户误填了 /openai
 *   兼容地址或自定义地址，也自动改走 Google 原生地址）。
 * 旧 AIza 密钥填 OpenAI 兼容地址时保持原路，不强行改变。
 */
object GeminiNative {

    const val NATIVE_BASE =
        "https://generativelanguage.googleapis.com/v1beta"

    data class ToolCall(val name: String, val argsJson: String)

    data class Parsed(
        val text: String = "",
        val reasoning: String = "",
        val calls: List<ToolCall> = emptyList(),
        val error: String = ""
    )

    fun isAuthKey(key: String): Boolean =
        key.trim().startsWith("AQ.")

    fun isNative(baseUrl: String, key: String, model: String = ""): Boolean {
        val base = baseUrl.trim().lowercase()
        val m = model.trim().lowercase().removePrefix("models/")
        val googleHost = hostOf(base) == "generativelanguage.googleapis.com"
        if (googleHost) {
            // OpenAI 兼容入口只认 Bearer；AQ. 密钥必须切原生，
            // 旧密钥则尊重用户填的兼容入口。
            return !base.contains("/openai") || isAuthKey(key)
        }
        return isAuthKey(key) &&
            (m.startsWith("gemini") || "gemini" in m ||
                "googleapis.com" in base || "gemini" in base)
    }

    /** 原生基础地址：保留用户填的 v1/v1beta，去掉 openai/chat 后缀。 */
    fun nativeBase(baseUrl: String): String {
        val raw = baseUrl.trim().trimEnd('/')
        if (hostOf(raw.lowercase()) != "generativelanguage.googleapis.com") {
            return NATIVE_BASE
        }
        var clean = raw
        listOf("/chat/completions", "/openai/chat/completions", "/openai")
            .forEach { suffix ->
                if (clean.lowercase().endsWith(suffix)) {
                    clean = clean.dropLast(suffix.length).trimEnd('/')
                }
            }
        // 只填到域名时补 v1beta；已填 v1/v1beta 的原样保留。
        val path = runCatching { URI(clean).path.orEmpty() }
            .getOrDefault("").trimEnd('/')
        return if (path.isEmpty()) clean + "/v1beta" else clean
    }

    /**
     * 用 OpenAI 形状请求体发 Gemini 原生请求。
     * stream=true 走 streamGenerateContent?alt=sse，逐行 data: 是原生 JSON。
     */
    fun request(baseUrl: String, key: String, openAiBody: JSONObject): Request {
        val model = normalizeModel(openAiBody.optString("model"))
        val stream = openAiBody.optBoolean("stream", false)
        val method = if (stream) "streamGenerateContent?alt=sse"
            else "generateContent"
        val url = nativeBase(baseUrl) + "/models/" +
            encodePathSegment(model) + ":" + method
        return Request.Builder()
            .url(url)
            .header("x-goog-api-key", key.trim())
            .header("Accept", if (stream) "text/event-stream"
                else "application/json")
            .post(convertBody(openAiBody).toString()
                .toRequestBody("application/json".toMediaType()))
            .build()
    }

    /** 原生模型列表：GET /v1beta/models，同样只用 x-goog-api-key。 */
    fun modelsRequest(baseUrl: String, key: String): Request =
        Request.Builder()
            .url(nativeBase(baseUrl) + "/models?pageSize=1000")
            .header("x-goog-api-key", key.trim())
            .header("Accept", "application/json")
            .build()

    /** 解析原生模型列表，只留能 generateContent 的聊天/多模态模型。 */
    fun parseModels(text: String): List<Pair<String, String>> {
        val arr = runCatching { JSONObject(text).optJSONArray("models") }
            .getOrNull() ?: return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = normalizeModel(o.optString("name"))
            if (id.isEmpty()) continue
            val methods = o.optJSONArray("supportedGenerationMethods")
            if (methods != null && methods.length() > 0) {
                var canGenerate = false
                for (j in 0 until methods.length()) {
                    if (methods.optString(j) == "generateContent") {
                        canGenerate = true; break
                    }
                }
                if (!canGenerate) continue
            }
            out += id to o.optString("displayName").trim()
        }
        return out.distinctBy { it.first }
            .sortedBy { it.first.lowercase() }
    }

    /** 原生模型列表里的上下文长度（inputTokenLimit），没有就 0 不编。 */
    fun contextTokens(text: String, model: String): Long {
        val arr = runCatching { JSONObject(text).optJSONArray("models") }
            .getOrNull() ?: return 0L
        val want = normalizeModel(model)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (normalizeModel(o.optString("name")) == want) {
                return o.optLong("inputTokenLimit", 0L)
                    .coerceIn(0L, 100_000_000L)
            }
        }
        return 0L
    }

    /** OpenAI 形状 → Gemini 原生形状（纯转换，可单测）。 */
    fun convertBody(openAi: JSONObject): JSONObject {
        val model = normalizeModel(openAi.optString("model"))
        val system = StringBuilder()
        val contents = JSONArray()
        val messages = openAi.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until messages.length()) {
            val msg = messages.optJSONObject(i) ?: continue
            val role = msg.optString("role").trim().lowercase()
            val parts = contentParts(msg.opt("content"))
            if (parts.length() == 0) continue
            if (role == "system" || role == "developer") {
                partsText(parts).takeIf { it.isNotBlank() }?.let {
                    if (system.isNotEmpty()) system.append("\n")
                    system.append(it)
                }
                continue
            }
            val nativeRole = if (role == "assistant" || role == "model")
                "model" else "user"
            // Gemini 对话按 user/model 交替最稳：同角色连续消息合并。
            val last = if (contents.length() > 0)
                contents.optJSONObject(contents.length() - 1) else null
            if (last != null && last.optString("role") == nativeRole) {
                val lastParts = last.optJSONArray("parts") ?: JSONArray()
                for (j in 0 until parts.length()) lastParts.put(parts.opt(j))
                last.put("parts", lastParts)
            } else {
                contents.put(JSONObject().put("role", nativeRole)
                    .put("parts", parts))
            }
        }
        if (contents.length() == 0) {
            contents.put(JSONObject().put("role", "user").put("parts",
                JSONArray().put(JSONObject().put("text", "hi"))))
        }
        val out = JSONObject().put("contents", contents)
        if (system.isNotEmpty()) {
            out.put("systemInstruction", JSONObject().put("parts",
                JSONArray().put(JSONObject().put("text", system.toString()))))
        }
        convertTools(openAi.optJSONArray("tools"))?.let { out.put("tools", it) }
        toolConfig(openAi.opt("tool_choice"))?.let { out.put("toolConfig", it) }
        generationConfig(openAi, model)?.let {
            out.put("generationConfig", it)
        }
        return out
    }

    /** 原生响应（整段或 SSE 一片）→ 正文/思考/工具调用。 */
    fun parseResponse(json: JSONObject?): Parsed {
        if (json == null) return Parsed()
        val candidate = json.optJSONArray("candidates")?.optJSONObject(0)
        val parts = candidate?.optJSONObject("content")
            ?.optJSONArray("parts")
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val calls = mutableListOf<ToolCall>()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val call = part.optJSONObject("functionCall")
                if (call != null) {
                    val name = if (call.isNull("name")) "" else call.optString("name").trim().takeUnless { it == "null" }.orEmpty()
                    if (name.isNotEmpty()) {
                        val args = call.optJSONObject("args")
                            ?: call.optJSONObject("arguments")
                            ?: JSONObject()
                        calls += ToolCall(name, args.toString())
                    }
                    continue
                }
                val t = part.optString("text")
                if (t.isEmpty()) continue
                if (part.optBoolean("thought", false)) reasoning.append(t)
                else text.append(t)
            }
        }
        val block = json.optJSONObject("promptFeedback")
            ?.optString("blockReason").orEmpty()
        val finish = candidate?.optString("finishReason").orEmpty()
        val error = when {
            block.isNotBlank() && block != "BLOCK_REASON_UNSPECIFIED" ->
                "Gemini 拦截了这次请求（$block），换个说法再试"
            finish in listOf("SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST",
                "SPII") && text.isEmpty() && calls.isEmpty() ->
                "Gemini 拦截了这次回复（$finish），换个说法再试"
            else -> ""
        }
        return Parsed(text.toString(), reasoning.toString(), calls, error)
    }

    fun contentOf(json: JSONObject?): String = parseResponse(json).text

    fun hasToolCall(json: JSONObject?, name: String): Boolean =
        parseResponse(json).calls.any { it.name == name }

    fun hasReasoning(json: JSONObject?): Boolean =
        parseResponse(json).reasoning.isNotBlank()

    // ---- 内部转换 ----

    private fun hostOf(url: String): String =
        runCatching { URI(url).host.orEmpty().lowercase() }
            .getOrDefault("")

    private fun normalizeModel(model: String): String =
        model.trim().removePrefix("models/").trim()

    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, "UTF-8")
            .replace("+", "%20").replace("%2F", "/")

    private fun partsText(parts: JSONArray): String = buildString {
        for (i in 0 until parts.length()) {
            append(parts.optJSONObject(i)?.optString("text").orEmpty())
        }
    }

    private fun contentParts(content: Any?): JSONArray {
        val parts = JSONArray()
        when (content) {
            is String -> if (content.isNotEmpty()) {
                parts.put(JSONObject().put("text", content))
            }
            is JSONArray -> {
                for (i in 0 until content.length()) {
                    val item = content.optJSONObject(i) ?: continue
                    when (item.optString("type")) {
                        "text", "input_text" -> {
                            val t = item.optString("text")
                            if (t.isNotEmpty()) {
                                parts.put(JSONObject().put("text", t))
                            }
                        }
                        "image_url", "input_image" -> {
                            val url = item.optJSONObject("image_url")
                                ?.optString("url").orEmpty()
                                .ifEmpty { item.optString("image_url") }
                                .ifEmpty { item.optString("url") }
                            imagePart(url)?.let { parts.put(it) }
                        }
                        else -> {
                            val t = item.optString("text")
                            if (t.isNotEmpty()) {
                                parts.put(JSONObject().put("text", t))
                            }
                        }
                    }
                }
            }
            else -> Unit
        }
        return parts
    }

    private fun imagePart(url: String): JSONObject? {
        val clean = url.trim()
        if (clean.isEmpty()) return null
        if (clean.startsWith("data:")) {
            val comma = clean.indexOf(',')
            if (comma <= 5) return null
            val meta = clean.substring(5, comma)
            val mime = meta.substringBefore(';').ifBlank { "image/jpeg" }
            val data = clean.substring(comma + 1)
            if (data.isBlank()) return null
            return JSONObject().put("inlineData", JSONObject()
                .put("mimeType", mime).put("data", data))
        }
        if (clean.startsWith("https://") || clean.startsWith("http://")) {
            return JSONObject().put("fileData", JSONObject()
                .put("fileUri", clean)
                .put("mimeType", guessImageMime(clean)))
        }
        return null
    }

    private fun guessImageMime(url: String): String {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".png") -> "image/png"
            path.endsWith(".webp") -> "image/webp"
            path.endsWith(".gif") -> "image/gif"
            path.endsWith(".heic") -> "image/heic"
            path.endsWith(".heif") -> "image/heif"
            else -> "image/jpeg"
        }
    }

    private fun convertTools(tools: JSONArray?): JSONArray? {
        if (tools == null || tools.length() == 0) return null
        val declarations = JSONArray()
        for (i in 0 until tools.length()) {
            val tool = tools.optJSONObject(i) ?: continue
            val fn = tool.optJSONObject("function") ?: tool
            val name = fn.optString("name").trim()
            if (name.isEmpty()) continue
            val declaration = JSONObject().put("name", name)
            fn.optString("description").takeIf { it.isNotBlank() }
                ?.let { declaration.put("description", it) }
            val params = fn.optJSONObject("parameters")
                ?: fn.optJSONObject("paramsSchema")
            if (params != null) {
                declaration.put("parameters", sanitizeSchema(params))
            }
            declarations.put(declaration)
        }
        if (declarations.length() == 0) return null
        return JSONArray().put(JSONObject()
            .put("functionDeclarations", declarations))
    }

    /**
     * Gemini Schema 是 OpenAPI 子集：类型大写、去掉 additionalProperties
     * 等它不认的关键字，单个工具参数写坏不拖垮整次请求。
     */
    private fun sanitizeSchema(schema: JSONObject): JSONObject {
        val out = JSONObject()
        val type = schema.optString("type").trim().lowercase()
        val anyOf = schema.optJSONArray("anyOf")
            ?: schema.optJSONArray("oneOf")
        if (type.isEmpty() && anyOf != null && anyOf.length() > 0) {
            val first = anyOf.optJSONObject(0)
            if (first != null) return sanitizeSchema(first)
        }
        out.put("type", when (type) {
            "object" -> "OBJECT"
            "array" -> "ARRAY"
            "string" -> "STRING"
            "number" -> "NUMBER"
            "integer" -> "INTEGER"
            "boolean" -> "BOOLEAN"
            else -> "OBJECT"
        })
        schema.optString("description").takeIf { it.isNotBlank() }
            ?.let { out.put("description", it) }
        schema.optString("format").takeIf { it.isNotBlank() }
            ?.let { out.put("format", it) }
        if (schema.has("nullable")) {
            out.put("nullable", schema.optBoolean("nullable"))
        }
        schema.optJSONArray("enum")?.let { out.put("enum", it) }
        schema.optJSONObject("properties")?.let { props ->
            val cleanProps = JSONObject()
            val keys = props.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = props.optJSONObject(key)
                cleanProps.put(key, if (value != null)
                    sanitizeSchema(value)
                else JSONObject().put("type", "STRING"))
            }
            out.put("properties", cleanProps)
        }
        schema.optJSONArray("required")?.let { out.put("required", it) }
        schema.optJSONObject("items")?.let {
            out.put("items", sanitizeSchema(it))
        }
        listOf("minimum", "maximum", "minLength", "maxLength",
            "minItems", "maxItems", "pattern").forEach { key ->
            if (schema.has(key)) out.put(key, schema.opt(key))
        }
        return out
    }

    private fun toolConfig(choice: Any?): JSONObject? {
        val config = when (choice) {
            is String -> when (choice.trim().lowercase()) {
                "required" -> JSONObject().put("mode", "ANY")
                "none" -> JSONObject().put("mode", "NONE")
                "auto" -> JSONObject().put("mode", "AUTO")
                else -> null
            }
            is JSONObject -> {
                val name = choice.optJSONObject("function")
                    ?.optString("name").orEmpty()
                    .ifEmpty { choice.optString("name") }
                if (name.isBlank()) null else JSONObject()
                    .put("mode", "ANY")
                    .put("allowedFunctionNames", JSONArray().put(name))
            }
            else -> null
        } ?: return null
        return JSONObject().put("functionCallingConfig", config)
    }

    private fun generationConfig(
        openAi: JSONObject, model: String
    ): JSONObject? {
        val config = JSONObject()
        val maxTokens = when {
            openAi.optInt("max_tokens", 0) > 0 ->
                openAi.optInt("max_tokens")
            openAi.optInt("max_completion_tokens", 0) > 0 ->
                openAi.optInt("max_completion_tokens")
            else -> 0
        }
        if (maxTokens > 0) config.put("maxOutputTokens", maxTokens)
        if (openAi.has("temperature")) {
            config.put("temperature", openAi.optDouble("temperature"))
        }
        if (openAi.has("top_p")) config.put("topP", openAi.optDouble("top_p"))
        if (openAi.has("top_k")) config.put("topK", openAi.optInt("top_k"))
        val responseFormat = openAi.optJSONObject("response_format")
        if (responseFormat?.optString("type") == "json_object") {
            config.put("responseMimeType", "application/json")
        }
        thinkingConfig(openAi, model)?.let {
            config.put("thinkingConfig", it)
        }
        return if (config.length() == 0) null else config
    }

    private fun thinkingConfig(
        openAi: JSONObject, model: String
    ): JSONObject? {
        val effort = openAi.optString("reasoning_effort")
            .trim().lowercase()
        val thinking = openAi.optJSONObject("thinking")
        val thinkingType = thinking?.optString("type")
            ?.trim()?.lowercase().orEmpty()
        val enableThinking = if (openAi.has("enable_thinking"))
            openAi.optBoolean("enable_thinking") else null
        val level = when {
            effort.isNotEmpty() -> effort
            thinkingType == "disabled" || enableThinking == false -> "off"
            thinkingType == "enabled" || enableThinking == true -> "medium"
            else -> return null
        }
        val config = JSONObject()
        val is25 = model.lowercase().contains("gemini-2.5")
        when {
            level == "off" -> {
                // Gemini 3 不能完全关思考，用最低档；2.5 可用 0 关。
                if (is25) config.put("thinkingBudget", 0)
                else config.put("thinkingLevel", "minimal")
            }
            is25 -> {
                config.put("thinkingBudget", when (level) {
                    "minimal", "low" -> 1024
                    "high" -> 8192
                    else -> 4096
                })
                config.put("includeThoughts", true)
            }
            else -> {
                config.put("thinkingLevel", when (level) {
                    "minimal", "low", "medium", "high" -> level
                    else -> "medium"
                })
                config.put("includeThoughts", true)
            }
        }
        return config
    }
}
