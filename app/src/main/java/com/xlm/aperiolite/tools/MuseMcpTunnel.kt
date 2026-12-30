package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.core.NodeServer
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.Store
import okhttp3.Request
import java.net.URI

/**
 * Tailscale Funnel / HTTPS tunnel helper for AP's standalone MCP server.
 *
 * Android's official Tailscale app does not expose a public CLI to third-party
 * apps, so this module manages the validated public HTTPS endpoint, generates
 * the exact Funnel forwarding command restricted to the standalone MCP port
 * (18790 — never NodeServer's 8765), and probes local/public liveness without
 * following redirects.
 */
object MuseMcpTunnel {
    private const val PUBLIC_URL_KEY = "ap2_muse_mcp_public_url"
    const val LOCAL_HOST = "127.0.0.1"
    const val LOCAL_PORT = MuseMcpTokenStore.DEFAULT_PORT
    const val MCP_PATH = "/mcp"
    const val HEALTH_PATH = "/health"

    data class Status(
        val publicBaseUrl: String,
        val mcpUrl: String,
        val localRunning: Boolean,
        val tunnelConfigured: Boolean,
        val summary: String
    )

    data class ProbeResult(
        val localOk: Boolean,
        val publicOk: Boolean?,
        val summary: String
    )

    fun localBaseUrl(): String = "http://$LOCAL_HOST:$LOCAL_PORT"

    fun localMcpUrl(): String = "${localBaseUrl()}$MCP_PATH"

    /** Funnel command exposing ONLY the standalone MCP loopback listener, never port 8765. */
    fun funnelCommand(): String = "tailscale funnel --https=443 http://$LOCAL_HOST:$LOCAL_PORT"

    fun loadPublicUrl(context: Context): String =
        Store.liteString(context, PUBLIC_URL_KEY, "").orEmpty().trim()

    fun savePublicUrl(context: Context, rawUrl: String): Pair<Boolean, String> {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) {
            val cleared = Store.editSync(context) { it.remove(PUBLIC_URL_KEY) }
            return cleared to if (cleared) "已清空公网 MCP 地址" else "清空公网 MCP 地址失败"
        }
        val err = validatePublicUrl(trimmed)
        if (err != null) return false to err
        val saved = Store.putStringSync(context, PUBLIC_URL_KEY, normalizePublicBaseUrl(trimmed))
        return saved to if (saved) "公网 HTTPS MCP 地址已保存" else "保存公网 MCP 地址失败"
    }

    /** Validates that the public endpoint is HTTPS, non-private, and never points to NodeServer 8765. */
    fun validatePublicUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return "请填写公网 HTTPS MCP 地址"
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return "公网 MCP 地址格式无效"
        if (!HostGuard.isHttpsUrl(trimmed) || uri.host.isNullOrBlank()) {
            return "公网 MCP 地址必须使用 HTTPS"
        }
        if (uri.userInfo != null || uri.fragment != null) {
            return "公网 MCP 地址不得包含用户名密码或片段"
        }
        val port = uri.port
        if (port == NodeServer.PORT) {
            return "禁止将现有 NodeServer 端口 ${NodeServer.PORT} 暴露到公网"
        }
        if (HostGuard.isPrivateOrLocalHost(uri.host)) {
            return "公网 MCP 地址不能是本机或局域网地址"
        }
        return null
    }

    fun normalizePublicBaseUrl(rawUrl: String): String {
        val cleaned = rawUrl.trim().trimEnd('/')
        return if (cleaned.endsWith(MCP_PATH)) cleaned.removeSuffix(MCP_PATH) else cleaned
    }

    fun mcpUrlFor(baseUrl: String): String {
        val normalized = normalizePublicBaseUrl(baseUrl)
        return if (normalized.isBlank()) "" else "$normalized$MCP_PATH"
    }

    fun probeLocalHealth(): Boolean = runCatching {
        val client = SharedHttp.client(connectSec = 2, readSec = 3, writeSec = 2, callSec = 4)
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val req = Request.Builder()
            .url("${localBaseUrl()}$HEALTH_PATH")
            .get()
            .build()
        client.newCall(req).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    /** Disables redirects so HTTPS->HTTP or internal-host redirects fail loudly instead of passing. */
    fun probePublicReachability(baseUrl: String): Boolean {
        val url = normalizePublicBaseUrl(baseUrl)
        if (url.isBlank() || validatePublicUrl(url) != null) return false
        return runCatching {
            val client = SharedHttp.client(connectSec = 4, readSec = 5, writeSec = 4, callSec = 6)
                .newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val req = Request.Builder()
                .url("$url$HEALTH_PATH")
                .get()
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    fun probeBoth(rawPublicUrl: String): ProbeResult {
        val localOk = probeLocalHealth()
        val trimmed = rawPublicUrl.trim()
        if (trimmed.isEmpty()) {
            return ProbeResult(
                localOk = localOk,
                publicOk = null,
                summary = if (localOk) {
                    "本地 MCP（$LOCAL_HOST:$LOCAL_PORT）连通正常；尚未填写公网 HTTPS 地址"
                } else {
                    "本地 MCP（$LOCAL_HOST:$LOCAL_PORT）未响应，请先开启服务"
                }
            )
        }
        val err = validatePublicUrl(trimmed)
        if (err != null) {
            return ProbeResult(localOk = localOk, publicOk = false, summary = err)
        }
        val publicOk = probePublicReachability(trimmed)
        val summary = when {
            !localOk -> "本地 MCP（$LOCAL_HOST:$LOCAL_PORT）未响应，公网隧道也无法正常工作"
            publicOk -> "检测通过 · 本地与公网 HTTPS 入口均连通正常"
            else -> "本地 MCP 正常，但公网 HTTPS 入口暂不可达（请检查 Tailscale Funnel）"
        }
        return ProbeResult(localOk = localOk, publicOk = publicOk, summary = summary)
    }

    fun status(context: Context, localRunning: Boolean): Status {
        val base = normalizePublicBaseUrl(loadPublicUrl(context))
        val valid = base.isNotBlank() && validatePublicUrl(base) == null
        val mcpUrl = if (valid) mcpUrlFor(base) else ""
        val summary = when {
            !localRunning -> "服务已关闭 · 公网 MCP 不可访问"
            !valid -> "本地 MCP 已启动（$LOCAL_HOST:$LOCAL_PORT）· 待配置 Tailscale Funnel HTTPS 地址"
            else -> "运行中 · 公网 HTTPS 入口已配置（仅转发到 $LOCAL_PORT）"
        }
        return Status(
            publicBaseUrl = if (valid) base else "",
            mcpUrl = mcpUrl,
            localRunning = localRunning,
            tunnelConfigured = valid,
            summary = summary
        )
    }
}
