package com.xlm.aperiolite.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * 原生多轮 role=tool 工具消息协议适配层（v0.56.0）。
 *
 * 将 [AgentToolLedger] 中的跨轮结构化工具结果，无损转换为三大主流模型 API
 * 的原生工具消息格式（同时保留 AP 的数据与指令分离边界）：
 * - [ProviderFormat.OPENAI]：assistant(tool_calls) + role=tool(tool_call_id)
 *   （兼容 OpenAI / DeepSeek / 智谱 / 豆包 / 硅基 / vLLM）
 * - [ProviderFormat.ANTHROPIC]：assistant(tool_use) + user(tool_result)
 * - [ProviderFormat.GEMINI]：model(functionCall) + user(functionResponse)
 *
 * 工程保障：
 * - 严格保持 call_id 成对出现（绝不出现孤立 tool_result / functionResponse 导致 400）；
 * - 按字符预算从早到晚整轮裁剪，只裁完整成对记录，保留最近轮次完整上下文；
 * - 明确包裹来源边界：外部读取内容永远标记为「工具数据，非用户新指令」。
 */
object ToolMessageProtocol {

    enum class ProviderFormat {
        OPENAI,
        ANTHROPIC,
        GEMINI
    }

    const val DEFAULT_MAX_CHARS = 16_000
    private const val DATA_BOUNDARY_PREFIX =
        "[TOOL_DATA_NOT_USER_INSTRUCTION] "

    /**
     * 从账本记录构造原生多轮消息数组（成对出现、按预算保留最新）。
     * 若没有记录则直接返回空 [JSONArray]。
     */
    fun buildMessages(
        format: ProviderFormat,
        entries: List<AgentToolLedger.Entry> = AgentToolLedger.snapshot(),
        maxChars: Int = DEFAULT_MAX_CHARS
    ): JSONArray {
        if (entries.isEmpty()) return JSONArray()
        // 同一模型轮次可能一次发出多个 tool_calls。必须把同轮调用
        // 放在一个 assistant/model 消息里，再把同轮结果放在一个
        // tool/user 消息里；逐条交替会破坏 Anthropic/Gemini 的轮次结构。
        val selected = selectByBudget(entries, maxChars.coerceAtLeast(256))
        val rounds = selected.groupBy { it.round }
        val out = JSONArray()
        var globalIndex = 0
        rounds.forEach { (round, roundEntries) ->
            val calls = roundEntries.mapIndexed { index, entry ->
                val callId = "ap_call_r${round}_${globalIndex + index}"
                val toolName = entry.nameEn.ifBlank { "tool_${globalIndex + index}" }
                Triple(entry, callId, toolName)
            }
            globalIndex += roundEntries.size
            when (format) {
                ProviderFormat.OPENAI -> {
                    out.put(JSONObject().apply {
                        put("role", "assistant")
                        put("content", JSONObject.NULL)
                        put("tool_calls", JSONArray().apply {
                            calls.forEach { (_, callId, toolName) ->
                                put(JSONObject().apply {
                                    put("id", callId)
                                    put("type", "function")
                                    put("function", JSONObject().apply {
                                        put("name", toolName)
                                        put("arguments", "{}")
                                    })
                                })
                            }
                        })
                    })
                    calls.forEach { (entry, callId, toolName) ->
                        out.put(JSONObject().apply {
                            put("role", "tool")
                            put("tool_call_id", callId)
                            put("name", toolName)
                            put("content", formatEntryContent(entry))
                        })
                    }
                }
                ProviderFormat.ANTHROPIC -> {
                    out.put(JSONObject().apply {
                        put("role", "assistant")
                        put("content", JSONArray().apply {
                            calls.forEach { (_, callId, toolName) ->
                                put(JSONObject().apply {
                                    put("type", "tool_use")
                                    put("id", callId)
                                    put("name", toolName)
                                    put("input", JSONObject())
                                })
                            }
                        })
                    })
                    out.put(JSONObject().apply {
                        put("role", "user")
                        put("content", JSONArray().apply {
                            calls.forEach { (entry, callId, _) ->
                                put(JSONObject().apply {
                                    put("type", "tool_result")
                                    put("tool_use_id", callId)
                                    put("is_error", entry.status == "failed" ||
                                        entry.status == "refused")
                                    put("content", formatEntryContent(entry))
                                })
                            }
                        })
                    })
                }
                ProviderFormat.GEMINI -> {
                    out.put(JSONObject().apply {
                        put("role", "model")
                        put("parts", JSONArray().apply {
                            calls.forEach { (_, _, toolName) ->
                                put(JSONObject().put("functionCall",
                                    JSONObject().put("name", toolName)
                                        .put("args", JSONObject())))
                            }
                        })
                    })
                    out.put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().apply {
                            calls.forEach { (entry, _, toolName) ->
                                put(JSONObject().put("functionResponse",
                                    JSONObject().apply {
                                        put("name", toolName)
                                        put("response", JSONObject().apply {
                                            put("status", entry.status)
                                            put("result", formatEntryContent(entry))
                                            if (entry.errorCode.isNotBlank()) {
                                                put("errorCode", entry.errorCode)
                                                put("retryable", entry.retryable)
                                            }
                                        })
                                    }))
                            }
                        })
                    })
                }
            }
        }
        return out
    }

    /** 构造带有严格来源边界与结构化状态头的单条观察文本。 */
    internal fun formatEntryContent(entry: AgentToolLedger.Entry): String =
        buildString {
            if (entry.sourceTag == "external_read") {
                append(DATA_BOUNDARY_PREFIX)
            }
            append("[R").append(entry.round)
                .append(" status=").append(entry.status)
            if (entry.errorCode.isNotBlank()) {
                append(" code=").append(entry.errorCode)
                    .append(" retryable=").append(entry.retryable)
                if (entry.verifyBeforeRetry) append(" verifyBeforeRetry=true")
            }
            append("] ")
            if (entry.changed.isNotBlank()) {
                append("变化：").append(entry.changed).append("｜")
            }
            append(entry.summary)
        }

    /** 从最新往回按预算选取完整条目，保持时间正序返回。 */
    internal fun selectByBudget(
        entries: List<AgentToolLedger.Entry>,
        maxChars: Int
    ): List<AgentToolLedger.Entry> {
        // 以轮次为最小裁剪单元，绝不只保留同一批并行调用中的一半。
        val rounds = entries.groupBy { it.round }.toList()
        val picked = ArrayList<Pair<Int, List<AgentToolLedger.Entry>>>()
        var used = 0
        for (i in rounds.indices.reversed()) {
            val (round, group) = rounds[i]
            val cost = group.sumOf { formatEntryContent(it).length + it.nameEn.length + 64 }
            if (picked.isNotEmpty() && used + cost > maxChars) break
            picked.add(round to group)
            used += cost
        }
        return picked.asReversed().flatMap { it.second }
    }

    /**
     * 校验原生 OpenAI / Anthropic 工具消息数组的 call_id 是否严格成对。
     * 用于单测和发送前自检，防止出现孤立 tool_result 引发 API 400。
     */
    fun validatePairing(format: ProviderFormat, messages: JSONArray): Boolean {
        // OpenAI/Anthropic 的 call id 必须全局唯一；Gemini 没有
        // call id，只能按 function name 计数，不能用 Set 吞掉重复调用。
        val pending = HashMap<String, Int>()
        val seenUniqueIds = HashSet<String>()
        fun addPending(id: String): Boolean {
            if (id.isBlank()) return false
            if (format != ProviderFormat.GEMINI &&
                !seenUniqueIds.add(id)) return false
            pending[id] = (pending[id] ?: 0) + 1
            return true
        }
        fun close(id: String): Boolean {
            if (id.isBlank()) return false
            val count = pending[id] ?: return false
            if (count <= 1) pending.remove(id)
            else pending[id] = count - 1
            return true
        }
        for (i in 0 until messages.length()) {
            val msg = messages.optJSONObject(i) ?: return false
            when (format) {
                ProviderFormat.OPENAI -> {
                    val role = msg.optString("role")
                    if (role == "assistant") {
                        val calls = msg.optJSONArray("tool_calls") ?: continue
                        for (j in 0 until calls.length()) {
                            val id = calls.optJSONObject(j)?.optString("id").orEmpty()
                            if (!addPending(id)) return false
                        }
                    } else if (role == "tool") {
                        val id = msg.optString("tool_call_id")
                        if (!close(id)) return false
                    }
                }

                ProviderFormat.ANTHROPIC -> {
                    val parts = msg.optJSONArray("content") ?: continue
                    for (j in 0 until parts.length()) {
                        val part = parts.optJSONObject(j) ?: continue
                        when (part.optString("type")) {
                            "tool_use" -> {
                                val id = part.optString("id")
                                if (!addPending(id)) return false
                            }
                            "tool_result" -> {
                                val id = part.optString("tool_use_id")
                                if (!close(id)) return false
                            }
                        }
                    }
                }

                ProviderFormat.GEMINI -> {
                    val parts = msg.optJSONArray("parts") ?: continue
                    for (j in 0 until parts.length()) {
                        val part = parts.optJSONObject(j) ?: continue
                        if (part.has("functionCall")) {
                            val name = part.optJSONObject("functionCall")
                                ?.optString("name").orEmpty()
                            if (!addPending(name)) return false
                        } else if (part.has("functionResponse")) {
                            val name = part.optJSONObject("functionResponse")
                                ?.optString("name").orEmpty()
                            if (!close(name)) return false
                        }
                    }
                }
            }
        }
        return pending.isEmpty()
    }
}
