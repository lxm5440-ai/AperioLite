package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.core.SharedHttp
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * First-party bridge to Agent-VScreen running on the same Android device.
 *
 * The VScreen API is loopback-only by default. AP connects through its existing
 * Streamable HTTP MCP client; credentials are encrypted by McpManager and the
 * remote tool catalogue is discovered through the normal dynamic-tool pipeline.
 */
internal object AgentVScreenIntegration {
    const val SERVER_NAME = "Agent-VScreen"
    const val DEFAULT_MCP_URL = "http://127.0.0.1:18765/mcp"
    private const val PING_PATH = "/v2/ping"

    data class Probe(
        val ok: Boolean,
        val version: String = "",
        val detail: String = ""
    )

    /** Unauthenticated, read-only loopback probe. It never sends or guesses a token. */
    fun probe(url: String = DEFAULT_MCP_URL): Probe {
        return try {
            val request = Request.Builder()
                .url(pingUrl(url))
                .header("Accept", "application/json")
                .header("User-Agent", "AperioLite-AgentVScreen-Bridge")
                .get()
                .build()
            SharedHttp.client(connectSec = 2, readSec = 3, writeSec = 2, callSec = 4)
                .newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return Probe(false, detail = "本机副屏服务返回 HTTP ${response.code}")
                    }
                    val raw = SharedHttp.limitedTruncate(response, 64 * 1024)
                    if (raw.length > 64 * 1024) {
                        return Probe(false, detail = "本机副屏服务状态响应异常（内容过大）")
                    }
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                        ?: return Probe(false, detail = "本机 ${endpointPortLabel(url)} 端口有响应，但不是 Agent-VScreen API")
                    val endpoints = json.optJSONArray("endpoints")
                    val hasMcp = endpoints != null &&
                        (0 until endpoints.length()).any { endpoints.optString(it) == "/mcp" }
                    val version = json.optString("version").take(40)
                    if (json.optString("app") != "agent-vscreen" || !hasMcp) Probe(false, version, "端口有响应，但未确认提供 Agent-VScreen MCP 接口")
                    else Probe(true, version, "Agent-VScreen 本机 API 在线")
                }
        } catch (e: Exception) {
            Probe(false, detail = "未检测到本机副屏服务：${e.message?.take(180).orEmpty()}")
        }
    }

    /** Add/update the dedicated MCP entry, then let McpManager handshake and discover tools. */
    fun connect(ctx: Context, token: String, url: String = DEFAULT_MCP_URL): McpManager.McpOpResult {
        val cleanToken = token.trim()
        if (cleanToken.isBlank()) {
            return McpManager.McpOpResult(false, "缺少 Agent-VScreen 接入令牌；请从副屏 App 的「接入」创建本机 Agent 令牌。")
        }
        var cleanUrl = url.trim().ifBlank { DEFAULT_MCP_URL }
        val urlError = McpManager.validateUrl(cleanUrl, hasToken = true)
        if (urlError != null || !isLoopbackMcpUrl(cleanUrl)) {
            return McpManager.McpOpResult(false,
                urlError ?: "副屏适配仅接受本机回环地址（127.0.0.1/localhost），未发送令牌。")
        }
        var state = verifyInstance(cleanUrl, cleanToken)
        // 默认端口被占时副屏会顺延到 18766..18774；逐个用令牌挑战确认身份
        if (!state.ok && cleanUrl == DEFAULT_MCP_URL) {
            for (port in 18766..18774) {
                val candidate = "http://127.0.0.1:$port/mcp"
                val next = verifyInstance(candidate, cleanToken)
                if (next.ok) {
                    cleanUrl = candidate
                    state = next
                    break
                }
            }
        }
        if (!state.ok) return McpManager.McpOpResult(
            false,
            state.detail + "。已在发送 MCP Bearer 令牌前停止连接。"
        )

        val existing = McpManager.listServers(ctx).firstOrNull {
            it.name.equals(SERVER_NAME, ignoreCase = true)
        }
        return if (existing == null) {
            McpManager.addServer(
                ctx, SERVER_NAME, cleanUrl, cleanToken,
                enabled = true, verifyConnection = true
            )
        } else {
            McpManager.updateServer(
                ctx, existing.name, SERVER_NAME, cleanUrl,
                newToken = cleanToken, clearToken = false,
                enabled = true, verifyConnection = true
            )
        }
    }
    /** Prove the exact local process owns this token before ever sending it as a Bearer credential. */
    private fun verifyInstance(mcpUrl: String, token: String): Probe {
        val match = Regex("^avs_([a-z0-9]{4,12})_([A-Za-z0-9]{16,64})$").matchEntire(token)
            ?: return Probe(false, detail = "令牌格式不正确；请复制 Agent-VScreen 的长期 Agent 令牌（avs_…），不要使用一次性配对码")
        val id = match.groupValues[1]
        val secret = match.groupValues[2]
        val key = sha256(secret)
        val nonceChars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val nonce = buildString(16) {
            repeat(16) { append(nonceChars[SecureRandom().nextInt(nonceChars.length)]) }
        }
        val expected = sha256("$key\n$nonce\nping\n$key")
        return try {
            val request = Request.Builder()
                .url(pingUrl(mcpUrl) + "?me=" + id + "&n=" + nonce)
                .header("Accept", "application/json")
                .header("User-Agent", "AperioLite-AgentVScreen-Bridge")
                .get().build()
            SharedHttp.client(connectSec = 2, readSec = 3, writeSec = 2, callSec = 4)
                .newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return Probe(false, detail = "副屏身份验证返回 HTTP ${response.code}")
                    val raw = SharedHttp.limitedTruncate(response, 64 * 1024)
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                        ?: return Probe(false, detail = "副屏身份验证响应不是有效 JSON")
                    val actual = json.optString("you")
                    val valid = MessageDigest.isEqual(
                        expected.toByteArray(Charsets.UTF_8),
                        actual.toByteArray(Charsets.UTF_8)
                    )
                    val endpoints = json.optJSONArray("endpoints")
                    val hasMcp = endpoints != null &&
                        (0 until endpoints.length()).any { endpoints.optString(it) == "/mcp" }
                    if (json.optString("app") != "agent-vscreen" || !hasMcp || !valid) {
                        Probe(false, json.optString("version").take(40),
                            "本机服务未能用该令牌证明 Agent-VScreen 身份（令牌错误、已撤销或端口不匹配）")
                    } else Probe(true, json.optString("version").take(40),
                        "已通过令牌挑战验证本机 Agent-VScreen 身份")
                }
        } catch (e: Exception) {
            Probe(false, detail = "副屏身份验证失败：${e.message?.take(160).orEmpty()}")
        }
    }

    private fun isLoopbackMcpUrl(raw: String): Boolean = runCatching {
        val uri = java.net.URI(raw)
        uri.scheme == "http" &&
            uri.host?.lowercase()?.let { it in setOf("127.0.0.1", "localhost", "::1") } == true &&
            uri.path.trimEnd('/') == "/mcp" &&
            uri.userInfo == null && uri.query == null && uri.fragment == null
    }.getOrDefault(false)

    private fun pingUrl(mcpUrl: String): String =
        mcpUrl.trim().substringBefore('?').substringBefore('#')
            .removeSuffix("/mcp").trimEnd('/') + PING_PATH

    private fun endpointPortLabel(mcpUrl: String): String = runCatching {
        val uri = java.net.URI(mcpUrl.trim())
        if (uri.port > 0) uri.port.toString() else "18765"
    }.getOrDefault("18765")

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

}
