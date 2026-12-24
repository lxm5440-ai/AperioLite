package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.HostGuard
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Anthropic（Claude）原生 Messages 通道。
 *
 * Anthropic 官方接口不是 OpenAI 形状：POST /v1/messages，
 * 鉴权用 x-api-key 头 + 必带 anthropic-version，system 是顶层
 * 字段，content 是块数组，工具调用是 tool_use/tool_result 块，
 * max_tokens 必填。以前预设里没有 Anthropic，用户填官方地址
 * 会被拼成 /chat/completions + Bearer，必然失败。这里照
 * GeminiNative 的模式：把应用内部统一的 OpenAI 形状请求
 * （messages/tools/image_url）转换成 Messages 形状，再把响应
 * （整段或 SSE 流）解析回正文/思考/工具调用，一次性调用、
 * 能力检测共用同一条通路；主聊天流式接线时用 StreamParser
 * 逐行喂 data: 即可。
 *
 * 触发规则（不抢中转的活）：
 * - 地址 host 精确是 api.anthropic.com：走原生；
 * - 或密钥是 sk-ant- 开头且模型是 Claude：走原生形状，但
 *   地址尊重用户填的（官方就官方、自定义代理就发代理，
 *   不静默把密钥和提示词改道官方）；
 * - Claude 模型经中转（OpenAI 兼容、非 sk-ant- 密钥）保持原路。
 *
 * 密钥只进 x-api-key 头，绝不进日志/报错/URL。
 */
object AnthropicNative {

    const val NATIVE_BASE = "https://api.anthropic.com"
    const val API_VERSION = "2023-06-01"

    /** max_tokens 必填且主聊天不带时的兜底（认不出代际时）。 */
    const val DEFAULT_MAX_TOKENS = 8192

    /**
     * 按代际给默认输出上限：max_tokens 只是天花板、不用
     * 不花钱，8192 会把新代模型的长回复/大工具参数截断；
     * 但超模型实际上限整单 400，旧代必须收着。认不出的
     * 别名/中转保持 8192 不冒险。
     */
    internal fun defaultMaxTokens(model: String): Int {
        val m = model.trim().lowercase()
        return when {
            "claude-3-opus" in m || "claude-3-sonnet" in m ||
                "claude-3-haiku" in m -> 4096
            "claude-3-5" in m || "claude-3.5" in m -> 8192
            "claude-3-7" in m || "claude-3.7" in m -> 32768
            Regex("claude-(sonnet-|opus-|haiku-)?[4-9]").containsMatchIn(m) -> 32768
            else -> DEFAULT_MAX_TOKENS
        }
    }

    /** 一次工具调用：id 是 tool_use 块 id，下一轮 tool_result 靠它对上。 */
    data class ToolCall(
        val name: String, val argsJson: String, val id: String = ""
    )

    data class Parsed(
        val text: String = "",
        val reasoning: String = "",
        val calls: List<ToolCall> = emptyList(),
        val error: String = ""
    )

    fun isAnthropicKey(key: String): Boolean =
        key.trim().startsWith("sk-ant-")

    fun isNative(baseUrl: String, key: String, model: String = ""): Boolean {
        if (HostGuard.isAnthropic(baseUrl)) return true
        val m = model.trim().lowercase()
        return isAnthropicKey(key) &&
            (m.startsWith("claude") || "claude" in m)
    }

    /**
     * 原生基础地址：保留用户填的地址（官方/自定义代理都尊重），
     * 去掉 chat/completions、v1/messages、messages、v1 后缀，
     * 请求时统一拼 /v1/messages。只填密钥没填地址才用官方默认。
     * http 升 https（密钥不明文），本机回环代理保留 http。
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
        // 顺序要紧：先长后缀后短后缀，/v1/messages 不能只剥一半
        listOf("/v1/chat/completions", "/chat/completions",
            "/v1/messages", "/messages", "/v1").forEach { suffix ->
            if (clean.lowercase().endsWith(suffix)) {
                clean = clean.dropLast(suffix.length).trimEnd('/')
            }
        }
        return clean.ifEmpty { NATIVE_BASE }
    }

    /**
     * 用 OpenAI 形状请求体发 Messages 请求。
     * stream=true 时响应是带 event: 名的 SSE，data: 行 JSON 里
     * 自带 type，逐行喂 StreamParser。
     */
    fun request(baseUrl: String, key: String, openAiBody: JSONObject): Request {
        val stream = openAiBody.optBoolean("stream", false)
        return Request.Builder()
            .url(nativeBase(baseUrl) + "/v1/messages")
            .header("x-api-key", key.trim())
            .header("anthropic-version", API_VERSION)
            .header("Accept", if (stream) "text/event-stream"
                else "application/json")
            .post(convertBody(openAiBody).toString()
                .toRequestBody("application/json".toMediaType()))
            .build()
    }

    /** 原生模型列表：GET /v1/models，同样 x-api-key + 版本头。 */
    fun modelsRequest(baseUrl: String, key: String): Request =
        Request.Builder()
            .url(nativeBase(baseUrl) + "/v1/models?limit=1000")
            .header("x-api-key", key.trim())
            .header("anthropic-version", API_VERSION)
            .header("Accept", "application/json")
            .build()

    /** 解析原生模型列表（data[].id/display_name）。 */
    fun parseModels(text: String): List<Pair<String, String>> {
        val arr = runCatching { JSONObject(text).optJSONArray("data") }
            .getOrNull() ?: return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            if (id.isEmpty()) continue
            out += id to o.optString("display_name").trim()
        }
        return out.distinctBy { it.first }
            .sortedBy { it.first.lowercase() }
    }

    /** 列表里每个模型的上下文（max_input_tokens，有才给，没有不编）。 */
    fun parseModelContexts(text: String): Map<String, Long> {
        val arr = runCatching { JSONObject(text).optJSONArray("data") }
            .getOrNull() ?: return emptyMap()
        val out = mutableMapOf<String, Long>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val ctx = o.optLong("max_input_tokens", 0L)
            if (id.isNotEmpty() && ctx > 0)
                out[id] = ctx.coerceAtMost(10_000_000L)
        }
        return out
    }

    fun contextTokens(text: String, model: String): Long =
        parseModelContexts(text)[model.trim()] ?: 0L

    /**
     * OpenAI 形状 → Messages 形状（纯转换，可单测）。
     *
     * Anthropic 的硬规矩，逐条对齐，免得整单 400：
     * - system/developer 抽到顶层 system，不留在 messages 里；
     * - messages 只能 user/assistant 交替且首条必须是 user：
     *   连续同角色合并（并行工具的多个 tool_result 必须同在
     *   一条 user 消息里，正好靠合并），开头是 assistant 时
     *   补一条续接标记保住历史，不删内容；
     * - assistant 的 tool_calls → tool_use 块（input 是对象，
     *   id 缺了就按序补一个并记下来给后面的结果对号）；
     * - role=tool 结果 → user 消息里的 tool_result 块
     *   （tool_use_id 靠消息自带或按 name 对回前面的调用；
     *   对不上号的孤儿结果降级成文字，信息不丢、形状合法）；
     * - 结尾只有 tool_calls 没结果（历史截断）：剥掉 tool_use
     *   只留正文，免得接口因缺 tool_result 拒绝；
     * - 空文本块不发（接口拒空 text 块），整条空消息丢弃；
     * - 图片：data: → base64 source（只认 jpeg/png/gif/webp，
     *   其余格式降级成文字说明，不拖垮整单），http(s) → url source；
     * - tools → input_schema（必须 object 型，缺 properties 补空）；
     * - tool_choice：auto/required→any/none/指定工具；
     *   开了思考时强制调用（any/tool）与思考不兼容，降为 auto，
     *   保思考、模型照样能调工具；
     * - 思考：reasoning_effort 或 thinking.type=enabled 转
     *   thinking{type:enabled,budget_tokens}，budget 必须小于
     *   max_tokens，不够就抬 max_tokens；思考开着时
     *   temperature/top_p/top_k 必须默认，直接不传；
     * - temperature 钳到 Anthropic 的 0..1（OpenAI 是 0..2）。
     */
    fun convertBody(openAi: JSONObject): JSONObject {
        val model = openAi.optString("model").trim()
        val system = StringBuilder()
        // 先扫一遍：记 tool_call id 集合，判孤儿结果/结尾悬空调用
        val rawMessages = openAi.optJSONArray("messages") ?: JSONArray()
        val messages = JSONArray()
        val seenCallIds = mutableSetOf<String>()
        val seenCallNames = mutableSetOf<String>()
        var seenAnyCall = false
        for (i in 0 until rawMessages.length()) {
            val m = rawMessages.optJSONObject(i) ?: continue
            val role = m.optString("role").trim().lowercase()
            val isLast = i == rawMessages.length() - 1
            when {
                role == "tool" || role == "function" -> {
                    val id = cleanString(m, "tool_call_id")
                        .ifEmpty { cleanString(m, "id") }
                    if (!seenAnyCall ||
                        (id.isNotEmpty() && id !in seenCallIds &&
                            cleanString(m, "name") !in seenCallNames)) {
                        messages.put(JSONObject().put("role", "user")
                            .put("content", "[工具结果] " +
                                partsText(m.opt("content"))))
                    } else messages.put(m)
                }
                (role == "assistant" || role == "model") &&
                    (m.optJSONArray("tool_calls") != null ||
                        m.optJSONObject("function_call") != null) -> {
                    val calls = m.optJSONArray("tool_calls")
                    if (calls != null) for (j in 0 until calls.length()) {
                        val c = calls.optJSONObject(j) ?: continue
                        val cid = cleanString(c, "id")
                        if (cid.isNotEmpty()) seenCallIds += cid
                        val cname = cleanString(
                            c.optJSONObject("function"), "name")
                            .ifEmpty { cleanString(c, "name") }
                        if (cname.isNotEmpty()) seenCallNames += cname
                    }
                    cleanString(m.optJSONObject("function_call"), "name")
                        .takeIf { it.isNotEmpty() }
                        ?.let { seenCallNames += it }
                    seenAnyCall = true
                    if (isLast) {
                        val copy = JSONObject(m.toString())
                        copy.remove("tool_calls")
                        copy.remove("function_call")
                        if (partsText(copy.opt("content")).isNotBlank())
                            messages.put(copy)
                    } else messages.put(m)
                }
                else -> messages.put(m)
            }
        }

        val outMessages = JSONArray()
        // 工具名 → 还没对上结果的调用 id 队列（结果只带 name 时对号）
        val pendingByName = mutableMapOf<String, ArrayDeque<String>>()
        var synthSeq = 0
        fun appendMessage(role: String, blocks: JSONArray) {
            if (blocks.length() == 0) return
            val last = if (outMessages.length() > 0)
                outMessages.optJSONObject(outMessages.length() - 1)
                else null
            if (last != null && last.optString("role") == role) {
                val lastBlocks = last.optJSONArray("content")
                    ?: JSONArray()
                for (j in 0 until blocks.length())
                    lastBlocks.put(blocks.opt(j))
                last.put("content", lastBlocks)
            } else {
                outMessages.put(JSONObject().put("role", role)
                    .put("content", blocks))
            }
        }
        for (i in 0 until messages.length()) {
            val msg = messages.optJSONObject(i) ?: continue
            when (val role = msg.optString("role").trim().lowercase()) {
                "system", "developer" -> {
                    partsText(msg.opt("content"))
                        .takeIf { it.isNotBlank() }?.let {
                            if (system.isNotEmpty()) system.append("\n")
                            system.append(it)
                        }
                }
                "assistant", "model" -> {
                    val blocks = contentBlocks(msg.opt("content"))
                    val calls = msg.optJSONArray("tool_calls")
                    if (calls != null) {
                        for (j in 0 until calls.length()) {
                            val callObj = calls.optJSONObject(j)
                                ?: continue
                            toolUseBlock(callObj) {
                                synthSeq++; "toolu_ap2_$synthSeq"
                            }?.let { block ->
                                blocks.put(block)
                                val id = block.optString("id")
                                if (id.isNotEmpty()) {
                                    pendingByName.getOrPut(
                                        block.optString("name")) {
                                        ArrayDeque()
                                    }.addLast(id)
                                }
                            }
                        }
                    }
                    // 旧式单调用 function_call:{name,arguments}
                    msg.optJSONObject("function_call")?.let { fc ->
                        toolUseBlock(JSONObject().put("function", fc)) {
                            synthSeq++; "toolu_ap2_$synthSeq"
                        }?.let { block ->
                            blocks.put(block)
                            val id = block.optString("id")
                            if (id.isNotEmpty()) {
                                pendingByName.getOrPut(
                                    block.optString("name")) {
                                    ArrayDeque()
                                }.addLast(id)
                            }
                        }
                    }
                    appendMessage("assistant", blocks)
                }
                "tool", "function" -> {
                    val name = cleanString(msg, "name")
                    var id = cleanString(msg, "tool_call_id")
                        .ifEmpty { cleanString(msg, "id") }
                        .ifEmpty { cleanString(msg, "call_id") }
                    // 调用没带 id 时我们补了号，结果带的旧 id
                    // 对不上就按 name 对到补的号上，不降级
                    val queue = if (name.isNotEmpty())
                        pendingByName[name] else null
                    if (queue != null && queue.isNotEmpty() &&
                        id !in queue) {
                        id = queue.removeFirst()
                    } else if (id.isNotEmpty()) {
                        queue?.remove(id)
                    }
                    val text = toolResultText(msg)
                    val blocks = JSONArray()
                    if (id.isEmpty()) {
                        // 对不上号就不编 tool_result，降级文字
                        blocks.put(textBlock("[工具结果] " + text))
                    } else {
                        blocks.put(JSONObject()
                            .put("type", "tool_result")
                            .put("tool_use_id", id)
                            .put("content", text))
                    }
                    appendMessage("user", blocks)
                }
                else -> appendMessage("user",
                    contentBlocks(msg.opt("content")))
            }
        }
        sanitizeToolPairs(outMessages)
        if (outMessages.length() == 0) {
            outMessages.put(JSONObject().put("role", "user")
                .put("content", JSONArray().put(textBlock("hi"))))
        } else if (outMessages.optJSONObject(0)
                ?.optString("role") == "assistant") {
            // 首条必须是 user：补续接标记，历史原样保留
            val withHead = JSONArray()
            withHead.put(JSONObject().put("role", "user")
                .put("content", JSONArray()
                    .put(textBlock("（上文续）"))))
            for (i in 0 until outMessages.length())
                withHead.put(outMessages.opt(i))
            // JSONArray 无替换整表 API，重建后回填
            while (outMessages.length() > 0)
                outMessages.remove(outMessages.length() - 1)
            for (i in 0 until withHead.length())
                outMessages.put(withHead.opt(i))
        }

        val out = JSONObject()
            .put("model", model)
            .put("messages", outMessages)
        if (system.isNotEmpty()) out.put("system", system.toString())
        if (openAi.optBoolean("stream", false)) out.put("stream", true)

        // 思考与 max_tokens 联动：budget 必须 < max_tokens
        val thinking = thinkingOf(openAi)
        var maxTokens = when {
            openAi.optInt("max_tokens", 0) > 0 ->
                openAi.optInt("max_tokens")
            openAi.optInt("max_completion_tokens", 0) > 0 ->
                openAi.optInt("max_completion_tokens")
            else -> defaultMaxTokens(model)
        }
        if (thinking != null) {
            val budget = thinking.optInt("budget_tokens")
            if (maxTokens <= budget) maxTokens = budget + 2048
            out.put("thinking", thinking)
        }
        out.put("max_tokens", maxTokens)

        convertTools(openAi.optJSONArray("tools"))?.let {
            out.put("tools", it)
        }
        toolChoice(openAi.opt("tool_choice"),
            thinkingOn = thinking != null)?.let {
            out.put("tool_choice", it)
        }
        if (thinking == null) {
            if (openAi.has("temperature")) {
                out.put("temperature",
                    openAi.optDouble("temperature").coerceIn(0.0, 1.0))
            }
            if (openAi.has("top_p"))
                out.put("top_p", openAi.optDouble("top_p"))
            if (openAi.has("top_k"))
                out.put("top_k", openAi.optInt("top_k"))
        }
        stopSequences(openAi.opt("stop"))?.let {
            out.put("stop_sequences", it)
        }
        return out
    }

    /** 整段 Messages 响应 → 正文/思考/工具调用。 */
    fun parseResponse(json: JSONObject?): Parsed {
        if (json == null) return Parsed()
        json.optJSONObject("error")?.let { err ->
            val msg = err.optString("message").trim()
            if (msg.isNotEmpty())
                return Parsed(error = "Anthropic 接口错误：" +
                    msg.take(200))
        }
        if (json.optString("type") == "error") {
            return Parsed(error = "Anthropic 接口错误，请稍后再试")
        }
        val content = json.optJSONArray("content")
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val calls = mutableListOf<ToolCall>()
        if (content != null) {
            for (i in 0 until content.length()) {
                val block = content.optJSONObject(i) ?: continue
                when (block.optString("type")) {
                    "text" -> text.append(block.optString("text"))
                    "thinking" ->
                        reasoning.append(block.optString("thinking"))
                    "tool_use" -> {
                        val name = cleanString(block, "name")
                        if (name.isNotEmpty()) {
                            val input = block.optJSONObject("input")
                                ?: JSONObject()
                            calls += ToolCall(name, input.toString(),
                                cleanString(block, "id"))
                        }
                    }
                }
            }
        }
        return finishParsed(text.toString(), reasoning.toString(),
            calls, json.optString("stop_reason").trim())
    }

    fun contentOf(json: JSONObject?): String = parseResponse(json).text

    fun hasToolCall(json: JSONObject?, name: String): Boolean =
        parseResponse(json).calls.any { it.name == name }

    fun hasReasoning(json: JSONObject?): Boolean =
        parseResponse(json).reasoning.isNotBlank()

    /** 这串 JSON 是不是 Anthropic SSE 事件（流式解析分流用）。 */
    fun isStreamEvent(json: JSONObject?): Boolean =
        json?.optString("type") in STREAM_EVENT_TYPES

    private val STREAM_EVENT_TYPES = setOf(
        "message_start", "content_block_start", "content_block_delta",
        "content_block_stop", "message_delta", "message_stop",
        "ping", "error")

    /**
     * 流式解析器：逐行把 data: 的 JSON 喂进来（event: 行不用管，
     * data 里自带 type）。feed 返回这一片的增量：text/reasoning
     * 是新增文字，calls 在 tool_use 块结束（content_block_stop）
     * 时整条给出（参数是 input_json_delta 碎片拼的，中途不给
     * 半截）。流结束调 finish() 拿收尾判定：stop_reason 是
     * max_tokens/refusal 时 error 明说，调用方据此别执行可能
     * 被截断的工具调用。
     */
    class StreamParser {
        private class ToolBlock(
            val id: String, val name: String,
            val args: StringBuilder = StringBuilder()
        )

        private val toolBlocks = mutableMapOf<Int, ToolBlock>()
        var stopReason: String = ""
            private set
        private var streamError: String = ""

        fun feed(json: JSONObject?): Parsed {
            if (json == null) return Parsed()
            return when (json.optString("type")) {
                "content_block_start" -> {
                    val block = json.optJSONObject("content_block")
                    if (block?.optString("type") == "tool_use") {
                        val name = cleanString(block, "name")
                        if (name.isNotEmpty()) {
                            val tb = ToolBlock(
                                cleanString(block, "id"), name)
                            // start 块里 input 一般是空对象；非空
                            // 时先垫上，后面的碎片接着拼
                            block.optJSONObject("input")
                                ?.takeIf { it.length() > 0 }
                                ?.let { tb.args.append(it.toString()) }
                            toolBlocks[json.optInt("index", -1)] = tb
                        }
                    }
                    Parsed()
                }
                "content_block_delta" -> {
                    val delta = json.optJSONObject("delta")
                        ?: return Parsed()
                    when (delta.optString("type")) {
                        "text_delta" ->
                            Parsed(text = delta.optString("text"))
                        "thinking_delta" -> Parsed(
                            reasoning = delta.optString("thinking"))
                        "input_json_delta" -> {
                            toolBlocks[json.optInt("index", -1)]
                                ?.args?.append(
                                    delta.optString("partial_json"))
                            Parsed()
                        }
                        else -> Parsed() // signature_delta 等不展示
                    }
                }
                "content_block_stop" -> {
                    val tb = toolBlocks.remove(
                        json.optInt("index", -1))
                        ?: return Parsed()
                    val raw = tb.args.toString().trim()
                    val argsJson = when {
                        raw.isEmpty() -> "{}"
                        runCatching { JSONObject(raw) }.isSuccess ->
                            raw
                        // 碎片拼不出合法对象：不编参数，包原文
                        // 让执行层按参数不对处理、明说
                        else -> JSONObject().put("input", raw)
                            .toString()
                    }
                    Parsed(calls = listOf(
                        ToolCall(tb.name, argsJson, tb.id)))
                }
                "message_delta" -> {
                    val reason = json.optJSONObject("delta")
                        ?.optString("stop_reason").orEmpty().trim()
                    if (reason.isNotEmpty()) stopReason = reason
                    Parsed()
                }
                "error" -> {
                    val msg = json.optJSONObject("error")
                        ?.optString("message").orEmpty().trim()
                    streamError = "Anthropic 接口错误：" +
                        msg.ifEmpty { "流式回复中断" }.take(200)
                    Parsed(error = streamError)
                }
                else -> Parsed() // message_start/stop、ping
            }
        }

        /** 流收尾判定；error 非空时已收到的工具调用不要执行。 */
        fun finish(): Parsed = when {
            streamError.isNotEmpty() -> Parsed(error = streamError)
            stopReason == "max_tokens" -> Parsed(error =
                "Anthropic 回复被长度上限截断，未说完；" +
                    "若带工具调用可能不完整，未执行，把任务拆小再试")
            stopReason == "refusal" -> Parsed(error =
                "Anthropic 拒绝了这次请求，稍后再试一次")
            else -> Parsed()
        }
    }

    /**
     * 拼一条带 tool_calls 的 assistant 历史消息（OpenAI 形状），
     * 下一轮 convertBody 还原 tool_use 并带回 id。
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
            arr.put(item)
        }
        return JSONObject().put("role", "assistant")
            .put("content", text).put("tool_calls", arr)
    }

    /** 拼一条 role=tool 结果消息，和上面的调用按 id 对上。 */
    fun toolResultMessage(call: ToolCall, resultText: String): JSONObject {
        val msg = JSONObject().put("role", "tool")
            .put("name", call.name).put("content", resultText)
        if (call.id.isNotEmpty()) msg.put("tool_call_id", call.id)
        return msg
    }

    // ---- 内部转换 ----

    private fun finishParsed(
        text: String, reasoning: String,
        calls: List<ToolCall>, stopReason: String
    ): Parsed {
        var outText = text
        var outCalls = calls
        val error = when {
            stopReason == "refusal" && text.isEmpty() &&
                calls.isEmpty() ->
                "Anthropic 拒绝了这次请求，稍后再试一次"
            stopReason == "max_tokens" && text.isEmpty() &&
                calls.isEmpty() ->
                "Anthropic 回复被长度上限截断，没生成正文；" +
                    "把任务拆小或关小思考档再试"
            stopReason == "max_tokens" && calls.isNotEmpty() -> {
                // 工具调用被截断：参数可能不完整，绝不执行半截调用
                outCalls = emptyList()
                "Anthropic 回复被长度上限截断，工具调用不完整，" +
                    "未执行；把任务拆小再试"
            }
            else -> ""
        }
        if (error.isEmpty() && outText.isNotEmpty()) {
            when (stopReason) {
                "max_tokens" ->
                    outText += "\n（回复被长度上限截断，未说完）"
                "refusal" ->
                    outText += "\n（回复被拒绝截断，未说完）"
            }
        }
        return Parsed(outText, reasoning, outCalls, error)
    }

    /**
     * 工具配对清洗（原地改 outMessages）：Anthropic 要求每个
     * tool_use 的下一条 user 消息里必须有对应 tool_result，
     * tool_result 也必须紧跟在带该 tool_use 的 assistant 后面。
     * 历史截断/中间插话会破坏配对，整单 400；这里把没配上对的
     * tool_use 剥掉、tool_result 降级成文字，内容不丢。
     */
    private fun sanitizeToolPairs(messages: JSONArray) {
        fun blocksOf(i: Int): JSONArray =
            messages.optJSONObject(i)?.optJSONArray("content")
                ?: JSONArray()
        fun idsOf(blocks: JSONArray, type: String, key: String):
            Set<String> {
            val out = mutableSetOf<String>()
            for (j in 0 until blocks.length()) {
                val b = blocks.optJSONObject(j) ?: continue
                if (b.optString("type") == type) {
                    val id = b.optString(key).trim()
                    if (id.isNotEmpty()) out += id
                }
            }
            return out
        }
        var i = 0
        while (i < messages.length()) {
            val msg = messages.optJSONObject(i)
            if (msg == null) { i++; continue }
            val blocks = blocksOf(i)
            if (msg.optString("role") == "assistant") {
                val useIds = idsOf(blocks, "tool_use", "id")
                if (useIds.isNotEmpty()) {
                    val next = messages.optJSONObject(i + 1)
                    val resultIds = if (next?.optString("role") ==
                        "user") idsOf(blocksOf(i + 1),
                        "tool_result", "tool_use_id") else emptySet()
                    val unmatched = useIds - resultIds
                    if (unmatched.isNotEmpty()) {
                        val kept = JSONArray()
                        for (j in 0 until blocks.length()) {
                            val b = blocks.optJSONObject(j) ?: continue
                            if (b.optString("type") == "tool_use" &&
                                b.optString("id") in unmatched) continue
                            kept.put(b)
                        }
                        if (kept.length() == 0) {
                            messages.remove(i)
                            continue // 同下标现在是下一条，重新查
                        }
                        msg.put("content", kept)
                    }
                }
            } else if (msg.optString("role") == "user") {
                val resultIds = idsOf(blocks, "tool_result",
                    "tool_use_id")
                if (resultIds.isNotEmpty()) {
                    val prev = messages.optJSONObject(i - 1)
                    val useIds = if (prev?.optString("role") ==
                        "assistant") idsOf(blocksOf(i - 1),
                        "tool_use", "id") else emptySet()
                    val orphan = resultIds - useIds
                    if (orphan.isNotEmpty()) {
                        val kept = JSONArray()
                        for (j in 0 until blocks.length()) {
                            val b = blocks.optJSONObject(j) ?: continue
                            if (b.optString("type") == "tool_result" &&
                                b.optString("tool_use_id") in orphan) {
                                kept.put(textBlock("[工具结果] " +
                                    b.optString("content")))
                            } else kept.put(b)
                        }
                        msg.put("content", kept)
                    }
                }
            }
            i++
        }
        // 剥空消息后可能出现连续同角色，合并一遍保交替
        var j = 1
        while (j < messages.length()) {
            val prev = messages.optJSONObject(j - 1)
            val cur = messages.optJSONObject(j)
            if (prev != null && cur != null &&
                prev.optString("role") == cur.optString("role")) {
                val merged = blocksOf(j - 1)
                val curBlocks = blocksOf(j)
                for (k in 0 until curBlocks.length())
                    merged.put(curBlocks.opt(k))
                prev.put("content", merged)
                messages.remove(j)
            } else j++
        }
    }

    private fun textBlock(text: String): JSONObject =
        JSONObject().put("type", "text").put("text", text)

    /** 缺失/JSON null/字符串 "null" 都当空（同 Gemini 清洗规矩）。 */
    private fun cleanString(o: JSONObject?, key: String): String {
        if (o == null || o.isNull(key)) return ""
        val v = o.opt(key)
        return if (v is String) v.trim().takeUnless { it == "null" }
            .orEmpty() else ""
    }

    private fun partsText(content: Any?): String = when (content) {
        is String -> content
        is JSONArray -> buildString {
            for (i in 0 until content.length()) {
                val item = content.optJSONObject(i) ?: continue
                append(item.optString("text"))
            }
        }
        else -> ""
    }

    private fun toolResultText(msg: JSONObject): String {
        val raw: Any? = if (msg.has("content") &&
            !msg.isNull("content")) msg.opt("content")
            else msg.opt("output")
        val text = when (raw) {
            is String -> raw
            is JSONArray -> partsText(raw).ifEmpty { raw.toString() }
            is JSONObject -> raw.toString()
            null, JSONObject.NULL -> ""
            else -> raw.toString()
        }
        // 头 6000 + 尾 2000：结论/报错常在尾巴，只留头
        // 会截掉关键信息；总长不变，不多花上下文
        return if (text.length > 8_000)
            text.take(6_000) +
                "\n…（结果太长，中间省略，共 " + text.length +
                " 字）…\n" + text.takeLast(2_000)
        else text
    }

    /** OpenAI content（字符串/parts 数组）→ Anthropic 块数组。 */
    private fun contentBlocks(content: Any?): JSONArray {
        val blocks = JSONArray()
        when (content) {
            is String -> if (content.isNotEmpty())
                blocks.put(textBlock(content))
            is JSONArray -> {
                for (i in 0 until content.length()) {
                    val item = content.optJSONObject(i) ?: continue
                    when (item.optString("type")) {
                        "text", "input_text" -> {
                            val t = item.optString("text")
                            if (t.isNotEmpty()) blocks.put(textBlock(t))
                        }
                        "image_url", "input_image" -> {
                            val url = item.optJSONObject("image_url")
                                ?.optString("url").orEmpty()
                                .ifEmpty { item.optString("image_url") }
                                .ifEmpty { item.optString("url") }
                            imageBlock(url)?.let { blocks.put(it) }
                        }
                        // 历史里已是 Anthropic 原生块形状就原样带回
                        // （thinking/redacted_thinking 含签名，
                        // 多轮工具时接口要求原样回传，剥掉会
                        // 丢思考上下文甚至 400）
                        "tool_use", "tool_result", "image",
                        "thinking", "redacted_thinking" ->
                            blocks.put(JSONObject(item.toString()))
                        else -> {
                            val t = item.optString("text")
                            if (t.isNotEmpty()) blocks.put(textBlock(t))
                        }
                    }
                }
            }
            else -> Unit
        }
        return blocks
    }

    private val IMAGE_MIMES = setOf(
        "image/jpeg", "image/png", "image/gif", "image/webp")

    private fun imageBlock(url: String): JSONObject? {
        val clean = url.trim()
        if (clean.isEmpty()) return null
        if (clean.startsWith("data:")) {
            val comma = clean.indexOf(',')
            if (comma <= 5) return null
            val meta = clean.substring(5, comma)
            val mime = meta.substringBefore(';').trim().lowercase()
                .ifBlank { "image/jpeg" }
            val data = clean.substring(comma + 1)
            if (data.isBlank()) return null
            if (mime !in IMAGE_MIMES) {
                // Anthropic 只认四种图片格式；不支持的明说降级，
                // 不让一张图把整单请求打成 400
                return textBlock("[附了一张 $mime 图片，" +
                    "Anthropic 接口不支持这个格式，未发送]")
            }
            return JSONObject().put("type", "image").put("source",
                JSONObject().put("type", "base64")
                    .put("media_type", mime).put("data", data))
        }
        if (clean.startsWith("https://") || clean.startsWith("http://")) {
            return JSONObject().put("type", "image").put("source",
                JSONObject().put("type", "url").put("url", clean))
        }
        return null
    }

    /** 一条 OpenAI tool_call → tool_use 块；id 缺了用 synthId 补。 */
    private fun toolUseBlock(
        callObj: JSONObject, synthId: (String) -> String
    ): JSONObject? {
        val fn = callObj.optJSONObject("function") ?: callObj
        val name = cleanString(fn, "name")
            .ifEmpty { cleanString(callObj, "name") }
        if (name.isEmpty()) return null
        val id = cleanString(callObj, "id")
            .ifEmpty { cleanString(fn, "id") }
            .ifEmpty { synthId(name) }
        return JSONObject().put("type", "tool_use")
            .put("id", id).put("name", name)
            .put("input", argsObject(fn.opt("arguments")
                ?: fn.opt("args") ?: callObj.opt("arguments")
                ?: callObj.opt("input")))
    }

    /** arguments（对象/JSON 字符串/其他）→ tool_use.input 必须的对象。 */
    private fun argsObject(raw: Any?): JSONObject = when (raw) {
        is JSONObject -> raw
        is String -> {
            val text = raw.trim().take(50_000)
            when {
                text.isEmpty() || text == "null" -> JSONObject()
                else -> runCatching { JSONObject(text) }.getOrElse {
                    JSONObject().put("input", text)
                }
            }
        }
        null, JSONObject.NULL -> JSONObject()
        else -> JSONObject().put("input", raw.toString().take(50_000))
    }

    private fun convertTools(tools: JSONArray?): JSONArray? {
        if (tools == null || tools.length() == 0) return null
        val out = JSONArray()
        for (i in 0 until tools.length()) {
            val tool = tools.optJSONObject(i) ?: continue
            val fn = tool.optJSONObject("function") ?: tool
            val name = fn.optString("name").trim()
            if (name.isEmpty()) continue
            val declaration = JSONObject().put("name", name)
            fn.optString("description").takeIf { it.isNotBlank() }
                ?.let { declaration.put("description", it) }
            val params = fn.optJSONObject("parameters")
                ?: fn.optJSONObject("input_schema")
                ?: fn.optJSONObject("paramsSchema")
            declaration.put("input_schema", inputSchema(params))
            out.put(declaration)
        }
        return if (out.length() == 0) null else out
    }

    /** input_schema 必须是 object 型；原样保留约束，缺啥补啥。 */
    private fun inputSchema(params: JSONObject?): JSONObject {
        if (params == null) return JSONObject()
            .put("type", "object").put("properties", JSONObject())
        val schema = JSONObject(params.toString())
        if (schema.optString("type").isBlank())
            schema.put("type", "object")
        if (schema.optString("type") == "object" &&
            schema.optJSONObject("properties") == null)
            schema.put("properties", JSONObject())
        schema.remove("$schema")
        return schema
    }

    private fun toolChoice(choice: Any?, thinkingOn: Boolean): JSONObject? {
        val parsed = when (choice) {
            is String -> when (choice.trim().lowercase()) {
                "auto" -> JSONObject().put("type", "auto")
                "required" -> JSONObject().put("type", "any")
                "none" -> JSONObject().put("type", "none")
                else -> null
            }
            is JSONObject -> {
                val name = choice.optJSONObject("function")
                    ?.optString("name").orEmpty()
                    .ifEmpty { choice.optString("name") }
                if (name.isBlank()) null else JSONObject()
                    .put("type", "tool").put("name", name)
            }
            else -> null
        } ?: return null
        // 强制调用（any/tool）与扩展思考不兼容，接口直接 400；
        // 降为 auto 保思考，模型照样能调工具
        if (thinkingOn && parsed.optString("type") in
            listOf("any", "tool"))
            return JSONObject().put("type", "auto")
        return parsed
    }

    /**
     * 思考参数翻译：reasoning_effort（low/medium/high）或
     * thinking.type=enabled → thinking{enabled,budget_tokens}；
     * thinking.type=disabled / enable_thinking=false → 不开。
     * 新一代模型若拒 budget 形状，调用方已有「思考参数被拒
     * 就停传重试」兜底（ThinkingSupport 判定含 thinking）。
     */
    private fun thinkingOf(openAi: JSONObject): JSONObject? {
        val effort = openAi.optString("reasoning_effort")
            .trim().lowercase()
        val thinkingType = openAi.optJSONObject("thinking")
            ?.optString("type")?.trim()?.lowercase().orEmpty()
        val enableThinking = if (openAi.has("enable_thinking"))
            openAi.optBoolean("enable_thinking") else null
        val budget = when {
            thinkingType == "disabled" || enableThinking == false ->
                return null
            effort == "low" || effort == "minimal" -> 1024
            effort == "medium" -> 4096
            effort == "high" -> 8192
            effort.isNotEmpty() -> 4096
            thinkingType == "enabled" || enableThinking == true -> 4096
            else -> return null
        }
        // 调用方已给了 budget_tokens 就尊重（钳到接口下限 1024）
        val given = openAi.optJSONObject("thinking")
            ?.optInt("budget_tokens", 0) ?: 0
        return JSONObject().put("type", "enabled")
            .put("budget_tokens",
                if (given > 0) given.coerceAtLeast(1024) else budget)
    }

    private fun stopSequences(stop: Any?): JSONArray? = when (stop) {
        is String -> if (stop.isEmpty()) null
            else JSONArray().put(stop)
        is JSONArray -> if (stop.length() == 0) null else stop
        else -> null
    }

}
