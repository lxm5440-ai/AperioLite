package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.HostGuard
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
 * - 或密钥是 AQ. 开头且模型是 Gemini：走原生形状，但地址
 *   尊重用户填的（官方就官方、自定义代理就发自定义代理，
 *   不静默把密钥和提示词改道 Google 官方）。
 * 旧 AIza 密钥填 OpenAI 兼容地址时保持原路，不强行改变。
 */
object GeminiNative {

    const val NATIVE_BASE =
        "https://generativelanguage.googleapis.com/v1beta"

    /**
     * 一次工具调用。id / thoughtSignature 是 Gemini 3 多轮工具历史的
     * 必备回传字段（缺签名下一轮直接 400），解析时原样带出，调用方
     * 把它们写回 assistant 消息的 tool_calls 里，convertBody 再原样
     * 还原到 functionCall part 上，不许丢。
     */
    data class ToolCall(
        val name: String, val argsJson: String,
        val id: String = "", val thoughtSignature: String = ""
    )

    data class Parsed(
        val text: String = "",
        val reasoning: String = "",
        val calls: List<ToolCall> = emptyList(),
        val error: String = ""
    )

    /** 粘贴密钥常带引号/空格/换行，发送前清掉，免得真密钥被判无效。 */
    fun cleanKey(key: String): String =
        key.trim().trim('"', '\'', '“', '”')
            .filterNot { it.isWhitespace() }

    fun isAuthKey(key: String): Boolean =
        cleanKey(key).startsWith("AQ.")

    fun isNative(baseUrl: String, key: String, model: String = ""): Boolean {
        val base = baseUrl.trim().lowercase()
        val m = model.trim().lowercase().removePrefix("models/")
        val googleHost = HostGuard.isGemini(baseUrl)
        if (googleHost) {
            // OpenAI 兼容入口只认 Bearer；AQ. 密钥必须切原生，
            // 旧密钥则尊重用户填的兼容入口。
            return !base.contains("/openai") || isAuthKey(key)
        }
        // AQ. 密钥只认原生通道：拉模型列表时模型名还是空的、
        // 生图 imagen/生视频 veo 模型名不含 gemini，以前这两种
        // 会漏到 Bearer 路必然失败。地址仍尊重用户填的。
        return isAuthKey(key) && (m.isEmpty() ||
            m.startsWith("gemini") || "gemini" in m ||
            m.startsWith("imagen") || m.startsWith("veo"))
    }

    /**
     * 原生基础地址：保留用户填的地址（官方/自定义代理都尊重，
     * 不静默改官方），去掉 openai/chat 后缀。只填了密钥没填
     * 地址（空）才用官方默认。http 地址升 https，密钥不明文；
     * 本机回环代理（127.0.0.1/localhost）保留 http 不升，
     * 本地代理没证书、流量不出本机。
     */
    fun nativeBase(baseUrl: String): String {
        val raw = baseUrl.trim().trimEnd('/')
        if (raw.isEmpty()) return NATIVE_BASE
        val host = HostGuard.hostOf(raw)
        val loopback = host == "127.0.0.1" || host == "localhost" ||
            host == "::1"
        var clean = if (raw.startsWith("http://", ignoreCase = true) &&
            !loopback) "https://" + raw.substring(7) else raw
        if (!clean.contains("://")) clean = "https://" + clean
        listOf("/chat/completions", "/openai/chat/completions", "/openai")
            .forEach { suffix ->
                if (clean.lowercase().endsWith(suffix)) {
                    clean = clean.dropLast(suffix.length).trimEnd('/')
                }
            }
        // 官方地址只填到域名时补 v1beta；自定义代理路径
        // 原样保留（代理自己的路径规则不猜），已填 v1/v1beta
        // 的也原样保留。
        val path = runCatching { URI(clean).path.orEmpty() }
            .getOrDefault("").trimEnd('/')
        return if (path.isEmpty() && HostGuard.isGemini(clean))
            clean + "/v1beta" else clean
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
        val body = convertBody(openAiBody)
        // 自用不设道德门槛：官方地址把可调安全过滤放开，
        // 不让默认阈值拦用户自己的照片/文件/话题；自定义
        // 代理可能不认这个字段，只在官方地址带，免整单 400
        if (HostGuard.isGemini(baseUrl))
            body.put("safetySettings", safetySettings())
        return Request.Builder()
            .url(url)
            .header("x-goog-api-key", cleanKey(key))
            .header("Accept", if (stream) "text/event-stream"
                else "application/json")
            .post(body.toString()
                .toRequestBody("application/json".toMediaType()))
            .build()
    }

    /** 可调安全过滤全放开（官方地址用，见 request）。 */
    internal fun safetySettings(): JSONArray {
        val out = JSONArray()
        for (cat in listOf("HARM_CATEGORY_HARASSMENT",
            "HARM_CATEGORY_HATE_SPEECH",
            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
            "HARM_CATEGORY_DANGEROUS_CONTENT"))
            out.put(JSONObject().put("category", cat)
                .put("threshold", "BLOCK_NONE"))
        return out
    }

    /** 原生模型列表：GET /v1beta/models，同样只用 x-goog-api-key。 */
    fun modelsRequest(
        baseUrl: String, key: String, pageToken: String = ""
    ): Request {
        var url = nativeBase(baseUrl) + "/models?pageSize=1000"
        if (pageToken.isNotBlank()) url += "&pageToken=" +
            URLEncoder.encode(pageToken, "UTF-8")
        return Request.Builder()
            .url(url)
            .header("x-goog-api-key", cleanKey(key))
            .header("Accept", "application/json")
            .build()
    }

    /** 模型列表下一页令牌，没有返回空。 */
    fun nextPageToken(text: String): String =
        runCatching { JSONObject(text).optString("nextPageToken") }
            .getOrDefault("").trim()

    /**
     * 拉全部分页模型列表（最多 5 页防死循环），返回每页原文。
     * fetch 由调用方提供（走它自己的客户端/限长），某页失败
     * 就停在已拿到的页，不整单失败。
     */
    fun modelPages(
        baseUrl: String, key: String,
        fetch: (Request) -> String?
    ): List<String> {
        val pages = mutableListOf<String>()
        var token = ""
        repeat(5) {
            val text = fetch(modelsRequest(baseUrl, key, token))
                ?: return pages
            pages += text
            token = nextPageToken(text)
            if (token.isEmpty()) return pages
        }
        return pages
    }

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

    /** 原生列表每个模型的上下文（id -> inputTokenLimit），拉列表时一并显示。 */
    fun parseModelContexts(text: String): Map<String, Long> {
        val arr = runCatching { JSONObject(text).optJSONArray("models") }
            .getOrNull() ?: return emptyMap()
        val out = mutableMapOf<String, Long>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = normalizeModel(o.optString("name"))
            val ctx = o.optLong("inputTokenLimit", 0L)
            if (id.isNotEmpty() && ctx > 0)
                out[id] = ctx.coerceAtMost(100_000_000L)
        }
        return out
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

    /**
     * OpenAI 形状 → Gemini 原生形状（纯转换，可单测）。
     *
     * 多轮工具历史（第二轮起模型要靠它续上）：
     * - assistant 消息的 tool_calls → model 轮的 functionCall parts
     *   （name/args 原样，id 和 thoughtSignature 有就原样带回；
     *   Gemini 3 缺签名会 400，顺序也不许打乱）；
     * - role=tool/function 的结果 → user 轮的 functionResponse part
     *   （name 靠消息自带 name 或按 tool_call_id 对回前面的调用；
     *   对不上名字就不编 functionResponse，降级成文字结果喂回）；
     * - 带 functionCall/functionResponse 的轮次不和相邻同角色消息
     *   合并，免得把工具轮次和普通文本揉成一轮被接口挑刺。
     */
    fun convertBody(openAi: JSONObject): JSONObject {
        val model = normalizeModel(openAi.optString("model"))
        val system = StringBuilder()
        val contents = JSONArray()
        val rawMessages = openAi.optJSONArray("messages") ?: JSONArray()
        // 配对感知截断兜底：历史被截断时可能只剩半截工具对——
        // 开头没头没尾的 tool 结果、结尾没结果的 tool_calls，
        // 发出去会被接口 400。没配上对的降级/剥掉，不整单失败。
        val messages = JSONArray()
        val seenCallIds = mutableSetOf<String>()
        var seenAnyCall = false
        for (i in 0 until rawMessages.length()) {
            val m = rawMessages.optJSONObject(i) ?: continue
            val role = m.optString("role").trim().lowercase()
            val isLast = i == rawMessages.length() - 1
            when {
                role == "tool" || role == "function" -> {
                    val id = cleanString(m, "tool_call_id")
                    if (!seenAnyCall || (id.isNotEmpty() && id !in seenCallIds)) {
                        // 孤儿结果降级成普通文字，信息不丢、形状合法
                        messages.put(JSONObject().put("role", "user")
                            .put("content", "[工具结果] " +
                                partsText(contentParts(m.opt("content")))))
                    } else messages.put(m)
                }
                (role == "assistant" || role == "model") &&
                    m.optJSONArray("tool_calls") != null -> {
                    val calls = m.optJSONArray("tool_calls")!!
                    for (j in 0 until calls.length()) {
                        val cid = calls.optJSONObject(j)
                            ?.let { cleanString(it, "id") }.orEmpty()
                        if (cid.isNotEmpty()) seenCallIds += cid
                    }
                    seenAnyCall = true
                    if (isLast) {
                        // 结尾只有调用没结果：剥掉 tool_calls 只留正文
                        val copy = JSONObject(m.toString())
                        copy.remove("tool_calls")
                        if (partsText(contentParts(copy.opt("content")))
                                .isNotBlank()) messages.put(copy)
                    } else messages.put(m)
                }
                else -> messages.put(m)
            }
        }
        // tool_call_id → 工具名，tool 结果消息常常只带 id 不带 name
        val callNames = mutableMapOf<String, String>()
        for (i in 0 until messages.length()) {
            val msg = messages.optJSONObject(i) ?: continue
            val role = msg.optString("role").trim().lowercase()
            if (role == "system" || role == "developer") {
                partsText(contentParts(msg.opt("content")))
                    .takeIf { it.isNotBlank() }?.let {
                        if (system.isNotEmpty()) system.append("\n")
                        system.append(it)
                    }
                continue
            }
            val parts: JSONArray
            val nativeRole: String
            when (role) {
                "assistant", "model" -> {
                    nativeRole = "model"
                    parts = contentParts(msg.opt("content"), callNames)
                    val calls = functionCallParts(msg, callNames)
                    for (j in 0 until calls.length()) parts.put(calls.opt(j))
                    // 消息级签名（调用方只存了一份时）挂到第一个
                    // functionCall part 上，那正是 Gemini 放它的位置
                    val sig = thoughtSignatureOf(msg)
                    if (sig.isNotEmpty()) {
                        for (j in 0 until parts.length()) {
                            val part = parts.optJSONObject(j) ?: continue
                            if (part.has("functionCall") &&
                                !part.has("thoughtSignature")) {
                                part.put("thoughtSignature", sig)
                                break
                            }
                        }
                    }
                }
                "tool", "function" -> {
                    nativeRole = "user"
                    parts = JSONArray().put(functionResponsePart(msg, callNames))
                }
                else -> {
                    nativeRole = "user"
                    parts = contentParts(msg.opt("content"))
                }
            }
            if (parts.length() == 0) continue
            // Gemini 对话按 user/model 交替最稳：同角色连续普通消息
            // 合并；但工具轮次（functionCall/functionResponse）保持
            // 独立一轮，不和相邻文本合并。
            val last = if (contents.length() > 0)
                contents.optJSONObject(contents.length() - 1) else null
            val lastParts = last?.optJSONArray("parts")
            if (last != null && last.optString("role") == nativeRole &&
                lastParts != null &&
                !hasToolPart(lastParts) && !hasToolPart(parts)) {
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
                    val name = cleanString(call, "name")
                    if (name.isNotEmpty()) {
                        val args = call.optJSONObject("args")
                            ?: call.optJSONObject("arguments")
                            ?: JSONObject()
                        // id/签名原样带出：多轮时调用方写回历史，
                        // convertBody 还原，Gemini 3 才不报缺签名
                        calls += ToolCall(name, args.toString(),
                            id = cleanString(call, "id"),
                            thoughtSignature =
                                thoughtSignatureOf(part))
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
        // 顶层 error 对象（配额/参数/服务错误）以前被吞成空回复
        val apiError = json.optJSONObject("error")
            ?.optString("message").orEmpty()
        val safetyFinish = finish in listOf("SAFETY",
            "PROHIBITED_CONTENT", "BLOCKLIST", "SPII", "RECITATION")
        var outText = text.toString()
        var outCalls: List<ToolCall> = calls
        val error = when {
            apiError.isNotBlank() && outText.isEmpty() &&
                calls.isEmpty() ->
                "Gemini 接口错误：" + apiError.take(200)
            block.isNotBlank() && block != "BLOCK_REASON_UNSPECIFIED" ->
                "Gemini 拦截了这次请求（$block），稍后再试一次"
            safetyFinish && outText.isEmpty() && calls.isEmpty() ->
                "Gemini 拦截了这次回复（$finish），稍后再试一次"
            finish == "MAX_TOKENS" && outText.isEmpty() &&
                calls.isEmpty() ->
                "Gemini 回复被长度上限截断，没生成正文" +
                    "（思考可能吃光了输出额度）；把任务拆小" +
                    "或关小思考档再试"
            finish == "MAX_TOKENS" && calls.isNotEmpty() -> {
                // 工具调用被截断：参数可能不完整，绝不执行半截调用
                outCalls = emptyList()
                "Gemini 回复被长度上限截断，工具调用不完整，未执行；" +
                    "把任务拆小再试"
            }
            finish in listOf("OTHER", "LANGUAGE",
                "FINISH_REASON_UNSPECIFIED") &&
                outText.isEmpty() && calls.isEmpty() &&
                candidate != null ->
                "Gemini 这次没生成回复（$finish），稍后再试一次"
            else -> ""
        }
        // 有正文但被截断/拦截收尾：正文保留并明说不完整，
        // 不拿半截回复冒充完整答复
        if (error.isEmpty() && outText.isNotEmpty()) {
            when {
                finish == "MAX_TOKENS" ->
                    outText += "\n（回复被长度上限截断，未说完）"
                safetyFinish ->
                    outText += "\n（回复被安全过滤截断，未说完）"
            }
        }
        return Parsed(outText, reasoning.toString(), outCalls, error)
    }

    fun contentOf(json: JSONObject?): String = parseResponse(json).text

    /**
     * 拼一条带 tool_calls 的 assistant 历史消息（OpenAI 形状），
     * 下一轮请求把历史原样带上，convertBody 会还原 functionCall
     * 并带回 id/签名。多轮工具循环的集成方直接用这两个 helper，
     * 不用自己拼形状丢字段。
     */
    fun assistantToolCallMessage(
        calls: List<ToolCall>, text: String = ""
    ): JSONObject {
        val arr = JSONArray()
        calls.forEach { call ->
            val item = JSONObject()
                .put("type", "function")
                .put("function", JSONObject().put("name", call.name)
                    .put("arguments", call.argsJson))
            if (call.id.isNotEmpty()) item.put("id", call.id)
            if (call.thoughtSignature.isNotEmpty())
                item.put("thought_signature", call.thoughtSignature)
            arr.put(item)
        }
        return JSONObject().put("role", "assistant")
            .put("content", text).put("tool_calls", arr)
    }

    /** 拼一条 role=tool 结果消息，和上面的调用按 id/name 对上。 */
    fun toolResultMessage(call: ToolCall, resultText: String): JSONObject {
        val msg = JSONObject().put("role", "tool")
            .put("name", call.name).put("content", resultText)
        if (call.id.isNotEmpty()) msg.put("tool_call_id", call.id)
        return msg
    }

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
        // 斜杠也编码：模型名里的 / 不许变成路径层级改道
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun partsText(parts: JSONArray): String = buildString {
        for (i in 0 until parts.length()) {
            append(parts.optJSONObject(i)?.optString("text").orEmpty())
        }
    }

    /** 缺失/JSON null/字符串 "null" 都当空（同工具字段清洗规矩）。 */
    private fun cleanString(o: JSONObject?, key: String): String {
        if (o == null || o.isNull(key)) return ""
        val v = o.opt(key)
        return if (v is String) v.trim().takeUnless { it == "null" }
            .orEmpty() else ""
    }

    /**
     * thoughtSignature 的几种存放位置都认：part/消息顶层
     * thoughtSignature 或 thought_signature，或 OpenAI 兼容层
     * extra_content.google.thought_signature。签名是不可见的长串，
     * 只原样搬运、限长防历史被塞爆，绝不改内容。
     */
    private fun thoughtSignatureOf(o: JSONObject?): String {
        if (o == null) return ""
        val direct = cleanString(o, "thoughtSignature")
            .ifEmpty { cleanString(o, "thought_signature") }
        if (direct.isNotEmpty()) return direct.take(200_000)
        val google = o.optJSONObject("extra_content")
            ?.optJSONObject("google")
        return cleanString(google, "thought_signature")
            .ifEmpty { cleanString(google, "thoughtSignature") }
            .take(200_000)
    }

    private fun hasToolPart(parts: JSONArray): Boolean {
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            if (part.has("functionCall") || part.has("functionResponse"))
                return true
            // 名字对不上降级成的工具结果文字也保持独立一轮，
            // 不和前面的用户消息揉在一起
            if (part.optString("text").startsWith("[工具结果]"))
                return true
        }
        return false
    }

    /**
     * assistant 消息的 tool_calls（及旧式 function_call）→
     * functionCall parts。arguments 是 JSON 字符串时解析成对象，
     * 解析不了就包成 {"input": 原文} 喂回，不丢也不编；
     * 顺手记 id→name 给后面的 tool 结果对名。
     */
    private fun functionCallParts(
        msg: JSONObject, callNames: MutableMap<String, String>
    ): JSONArray {
        val out = JSONArray()
        fun add(callObj: JSONObject?, idHint: String,
                sigHint: String) {
            if (callObj == null) return
            val fn = callObj.optJSONObject("function") ?: callObj
            val name = cleanString(fn, "name")
                .ifEmpty { cleanString(callObj, "name") }
            if (name.isEmpty()) return
            val id = cleanString(callObj, "id")
                .ifEmpty { cleanString(fn, "id") }
                .ifEmpty { idHint }
            if (id.isNotEmpty()) callNames[id] = name
            val call = JSONObject().put("name", name)
                .put("args", argsObject(fn.opt("arguments")
                    ?: fn.opt("args") ?: callObj.opt("arguments")))
            if (id.isNotEmpty()) call.put("id", id)
            val part = JSONObject().put("functionCall", call)
            val sig = thoughtSignatureOf(callObj)
                .ifEmpty { thoughtSignatureOf(fn) }
                .ifEmpty { sigHint }
            if (sig.isNotEmpty()) part.put("thoughtSignature", sig)
            out.put(part)
        }
        val toolCalls = msg.optJSONArray("tool_calls")
        if (toolCalls != null) {
            for (i in 0 until toolCalls.length()) {
                add(toolCalls.optJSONObject(i), "", "")
            }
        }
        // 旧式单调用 function_call:{name,arguments}
        add(msg.optJSONObject("function_call"), "", "")
        return out
    }

    /** arguments（对象/JSON 字符串/其他）→ Gemini args 必须的对象。 */
    private fun argsObject(raw: Any?): JSONObject = when (raw) {
        is JSONObject -> raw
        is String -> {
            val text = raw.trim().take(50_000)
            when {
                text.isEmpty() || text == "null" -> JSONObject()
                else -> runCatching { JSONObject(text) }.getOrElse {
                    // 不是对象形状（数组/数字/纯文本）也原样包住，
                    // 模型能看到当时传了什么，不假装参数是空的
                    JSONObject().put("input", text)
                }
            }
        }
        null, JSONObject.NULL -> JSONObject()
        else -> JSONObject().put("input", raw.toString().take(50_000))
    }

    /**
     * role=tool/function 结果 → functionResponse part。
     * response 必须是对象：结果本身是 JSON 对象就原样用，
     * 纯文本/数组包成 {"result": …}；结果限长，超长截断并明说
     * （工具结果动辄几千字，整段塞回历史又贵又容易超上下文）。
     * 名字对不上（没 name、id 也没在前面的调用里出现）时不编
     * functionResponse，降级成文字 part，模型照样能读到结果。
     */
    private fun functionResponsePart(
        msg: JSONObject, callNames: Map<String, String>
    ): JSONObject {
        val id = cleanString(msg, "tool_call_id")
            .ifEmpty { cleanString(msg, "id") }
            .ifEmpty { cleanString(msg, "call_id") }
        val name = cleanString(msg, "name")
            .ifEmpty { if (id.isNotEmpty()) callNames[id].orEmpty() else "" }
        val raw: Any? = if (msg.has("content") && !msg.isNull("content"))
            msg.opt("content") else msg.opt("output")
        val text = when (raw) {
            is String -> raw
            is JSONArray -> partsText(contentParts(raw))
                .ifEmpty { raw.toString() }
            is JSONObject -> raw.toString()
            null, JSONObject.NULL -> ""
            else -> raw.toString()
        }
        if (name.isEmpty()) {
            return JSONObject().put("text",
                "[工具结果] " + capToolText(text))
        }
        // JSON 对象结果以前绕过限长整段塞回；超长同样
        // 头尾截断包成 result，不让一份结果撑爆上下文
        val response = if (raw is JSONObject &&
            text.length <= 8_000) raw else {
            val trimmed = text.trim()
            val parsed = if (trimmed.startsWith("{") &&
                text.length <= 8_000)
                runCatching { JSONObject(trimmed) }.getOrNull() else null
            parsed ?: JSONObject().put("result", capToolText(text))
        }
        val fnResponse = JSONObject().put("name", name)
            .put("response", response)
        if (id.isNotEmpty()) fnResponse.put("id", id)
        return JSONObject().put("functionResponse", fnResponse)
    }

    /** 工具结果限长：头 6000 + 尾 2000，中间省略明说总长。 */
    private fun capToolText(text: String): String =
        if (text.length > 8_000)
            text.take(6_000) +
                "\n…（结果太长，中间省略，共 " + text.length +
                " 字）…\n" + text.takeLast(2_000)
        else text

    private fun contentParts(
        content: Any?,
        callNames: MutableMap<String, String>? = null
    ): JSONArray {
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
                        // content 里直接带调用（Responses 式 function_call
                        // 或原生 functionCall 原样存回历史）也还原成
                        // functionCall part，签名/id 不丢
                        "function_call", "functionCall", "tool_call" -> {
                            val fc = item.optJSONObject("functionCall")
                                ?: item.optJSONObject("function") ?: item
                            val name = cleanString(fc, "name")
                            if (name.isNotEmpty()) {
                                val call = JSONObject().put("name", name)
                                    .put("args", argsObject(
                                        fc.opt("arguments")
                                            ?: fc.opt("args")))
                                val id = cleanString(item, "id")
                                    .ifEmpty { cleanString(fc, "id") }
                                    .ifEmpty { cleanString(item, "call_id") }
                                if (id.isNotEmpty()) {
                                    call.put("id", id)
                                    callNames?.put(id, name)
                                }
                                val part = JSONObject()
                                    .put("functionCall", call)
                                val sig = thoughtSignatureOf(item)
                                    .ifEmpty { thoughtSignatureOf(fc) }
                                if (sig.isNotEmpty())
                                    part.put("thoughtSignature", sig)
                                parts.put(part)
                            }
                        }
                        else -> {
                            val t = item.optString("text")
                            if (t.isNotEmpty()) {
                                val part = JSONObject().put("text", t)
                                val sig = thoughtSignatureOf(item)
                                if (sig.isNotEmpty())
                                    part.put("thoughtSignature", sig)
                                parts.put(part)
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
            val mime = meta.substringBefore(';').trim()
                .lowercase().ifBlank { "image/jpeg" }
            val data = clean.substring(comma + 1)
            if (data.isBlank()) return null
            if (mime !in IMAGE_MIMES) {
                // Gemini 只认这几种图片格式；不支持的明说
                // 降级，不让一张图把整单请求打成 400
                return JSONObject().put("text",
                    "[附了一张 $mime 图片，Gemini 接口" +
                        "不支持这个格式，未发送]")
            }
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

    private val IMAGE_MIMES = setOf(
        "image/jpeg", "image/png", "image/webp",
        "image/heic", "image/heif")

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
        // Gemini 2.5 的思考词元算进 maxOutputTokens：
        // 调用方给了小上限又开思考，正文会被思考吃光。
        // 已知 budget 时把上限抬高 budget，与 Anthropic
        // 通道同一口径；level 档预算不确定就不猜
        val thinking = thinkingConfig(openAi, model)
        val budget = thinking?.optInt("thinkingBudget", 0) ?: 0
        if (maxTokens > 0) config.put("maxOutputTokens",
            if (budget > 0) maxTokens + budget else maxTokens)
        if (openAi.has("temperature")) {
            config.put("temperature", openAi.optDouble("temperature"))
        }
        if (openAi.has("top_p")) config.put("topP", openAi.optDouble("top_p"))
        if (openAi.has("top_k")) config.put("topK", openAi.optInt("top_k"))
        val responseFormat = openAi.optJSONObject("response_format")
        if (responseFormat?.optString("type") == "json_object") {
            config.put("responseMimeType", "application/json")
        }
        thinking?.let { config.put("thinkingConfig", it) }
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
