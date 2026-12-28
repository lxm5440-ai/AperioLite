package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.core.SharedHttp
import okhttp3.Request
import org.json.JSONObject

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
    private const val PING_URL = "http://127.0.0.1:18765/v2/ping"

    data class Probe(
        val ok: Boolean,
        val version: String = "",
        val detail: String = ""
    )

    /** Unauthenticated, read-only loopback probe. It never sends or guesses a token. */
    fun probe(): Probe {
        return try {
            val request = Request.Builder()
                .url(PING_URL)
                .header("Accept", "application/json")
                .header("User-Agent", "AperioLite-AgentVScreen-Bridge")
                .get()
                .build()
            SharedHttp.client(connectSec = 2, readSec = 3, writeSec = 2, callSec = 4)
                .newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return Probe(false, detail = "本机副屏服务返回 HTTP ${response.code}")
                    }
                    val raw = response.body?.string().orEmpty()
                    if (raw.length > 64 * 1024) {
                        return Probe(false, detail = "本机副屏服务状态响应异常（内容过大）")
                    }
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                        ?: return Probe(false, detail = "本机 18765 端口有响应，但不是 Agent-VScreen API")
                    val endpoints = json.optJSONArray("endpoints")
                    val hasMcp = endpoints != null &&
                        (0 until endpoints.length()).any { endpoints.optString(it) == "/mcp" }
                    val version = json.optString("version").take(40)
                    if (!hasMcp) Probe(false, version, "端口有响应，但未确认提供 Agent-VScreen MCP 接口")
                    else Probe(true, version, "Agent-VScreen 本机 API 在线")
                }
        } catch (e: Exception) {
            Probe(false, detail = "未检测到本机副屏服务：${e.message?.take(180).orEmpty()}")
        }
    }

    /** Add/update the dedicated MCP entry, then let McpManager handshake and discover tools. */
    fun connect(ctx: Context, token: String): McpManager.McpOpResult {
        val cleanToken = token.trim()
        if (cleanToken.isBlank()) {
            return McpManager.McpOpResult(false, "缺少 Agent-VScreen 接入令牌；请从副屏 App 的「接入」创建本机 Agent 令牌。")
        }
        val state = probe()
        if (!state.ok) return McpManager.McpOpResult(
            false,
            state.detail + "。请先在 Agent-VScreen 中开启本机 API，再重试。"
        )

        val existing = McpManager.listServers(ctx).firstOrNull {
            it.name.equals(SERVER_NAME, ignoreCase = true)
        }
        return if (existing == null) {
            McpManager.addServer(
                ctx, SERVER_NAME, DEFAULT_MCP_URL, cleanToken,
                enabled = true, verifyConnection = true
            )
        } else {
            McpManager.updateServer(
                ctx, existing.name, SERVER_NAME, DEFAULT_MCP_URL,
                newToken = cleanToken, clearToken = false,
                enabled = true, verifyConnection = true
            )
        }
    }
}
