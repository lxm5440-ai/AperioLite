package com.xlm.aperiolite.tools

import com.xlm.aperiolite.data.LogRedact
import org.json.JSONObject

internal data class McpAddInput(
    val name: String,
    val url: String,
    val token: String,
    val error: String = ""
)

internal fun parseMcpAddInput(raw: String): McpAddInput {
    val text = raw.trim()
    val urlMatch = Regex("""https?://[^\s，。；;]+?(?=(?:令牌|密钥|token(?:[:：=\s]|$))|[\s，。；;]|$)""", RegexOption.IGNORE_CASE)
        .find(text) ?: return McpAddInput("", "", "", "缺少 MCP 地址")
    var urlPart = urlMatch.value.trimEnd('。', ',', '，', ';', '；', ')', '）', '】', '」')
    var token = ""
    var markerSeen = false
    val marker = Regex("""(?i)(?:令牌|密钥|token)(?:[:：=\s]*)(.*)$""")
    val inUrl = marker.find(urlPart)
    if (inUrl != null) {
        markerSeen = true
        token = inUrl.groupValues[1].trim().trimEnd('。', ',', '，', ';', '；')
        urlPart = urlPart.substring(0, inUrl.range.first)
    } else {
        val suffix = text.substring(urlMatch.range.last + 1)
        val after = marker.find(suffix)
        if (after != null) {
            markerSeen = true
            token = after.groupValues[1].trim().trimEnd('。', ',', '，', ';', '；')
        }
    }
    if (urlPart.isBlank()) return McpAddInput("", "", "", "MCP 地址为空或格式不完整")
    if (markerSeen && token.isBlank())
        return McpAddInput("", urlPart, "", "令牌标记后缺少令牌内容")
    var name = text.substring(0, urlMatch.range.first)
    listOf("添加MCP", "添加mcp", "新建MCP", "添加", "新建", "地址", "MCP", "mcp")
        .forEach { name = name.replace(it, " ") }
    name = name.trim().trim('「', '」', '：', ':', '，', ',', '；', ';', ' ')
    if (name.isBlank()) name = runCatching {
        java.net.URI(urlPart).host.orEmpty()
    }.getOrDefault("")
    return McpAddInput(name, urlPart, token)
}

internal fun parseMcpResponse(raw: String, expectedId: Int? = null): JSONObject? {
    val s = raw.trim()
    if (s.isEmpty()) return null
    fun matches(o: JSONObject): Boolean {
        if (!o.has("result") && !o.has("error")) return false
        if (expectedId == null) return true
        val id = o.opt("id") ?: return false
        return id.toString() == expectedId.toString()
    }
    runCatching { JSONObject(s) }.getOrNull()?.let {
        return if (matches(it)) it else null
    }
    val dataLines = mutableListOf<String>()
    val events = mutableListOf<String>()
    s.lineSequence().forEach { line ->
        if (line.isEmpty()) {
            if (dataLines.isNotEmpty()) {
                events += dataLines.joinToString("\n")
                dataLines.clear()
            }
        } else if (line.startsWith("data:")) {
            dataLines += line.removePrefix("data:").removePrefix(" ").trimEnd()
        }
    }
    if (dataLines.isNotEmpty()) events += dataLines.joinToString("\n")
    return events.asReversed().firstNotNullOfOrNull { payload ->
        runCatching { JSONObject(payload) }.getOrNull()?.takeIf(::matches)
    }
}

internal fun mcpFailureDetail(error: Throwable): String {
    val chain = generateSequence(error) { it.cause }.take(4).toList()
    val type = chain.firstOrNull()?.javaClass?.simpleName
        ?.takeIf { it.isNotBlank() } ?: "Exception"
    val messages = chain.mapNotNull { it.message?.trim()?.takeIf { m -> m.isNotBlank() } }
        .distinct().joinToString("；")
    val detail = type + if (messages.isNotBlank()) "：" + messages else ""
    return LogRedact.redact(detail).take(420)
}

