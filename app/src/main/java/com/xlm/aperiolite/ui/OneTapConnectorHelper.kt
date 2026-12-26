package com.xlm.aperiolite.ui

import org.json.JSONObject
import java.net.URI

/**
 * Pure helper for one-tap connector UX:
 * - Recognizes common credentials/endpoints pasted from the clipboard
 * - Builds canonical OAuth redirect URIs and readable MCP server names
 *
 * Never fabricates tokens or OAuth Client IDs.
 */
object OneTapConnectorHelper {

    sealed interface DetectedCredential {
        data class GithubToken(val token: String) : DetectedCredential
        data class GithubClientId(val clientId: String) : DetectedCredential
        data class GmailClientId(val clientId: String) : DetectedCredential
        data class McpEndpoint(
            val name: String,
            val url: String,
            val token: String = ""
        ) : DetectedCredential
    }

    private val GITHUB_TOKEN_REGEX = Regex(
        """^(ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|gho_[A-Za-z0-9]{20,}|ghu_[A-Za-z0-9]{20,})$"""
    )
    private val GITHUB_CLIENT_ID_REGEX = Regex(
        """^(Iv1\.[A-Fa-f0-9]{16}|Ov23li[A-Za-z0-9]{14,})$"""
    )
    private val GOOGLE_CLIENT_ID_REGEX = Regex(
        """^[0-9]+-[A-Za-z0-9_-]+\.apps\.googleusercontent\.com$"""
    )

    fun defaultRedirectUri(providerId: String): String =
        "com.xlm.aperiolite://oauth2redirect/${providerId.trim().lowercase()}"

    fun parseClipboardCredential(raw: String): DetectedCredential? {
        val text = raw.trim()
        if (text.isEmpty() || text.length > 8192) return null

        // 1. GitHub Personal Access Token / OAuth token
        if (GITHUB_TOKEN_REGEX.matches(text)) {
            return DetectedCredential.GithubToken(text)
        }

        // 2. GitHub OAuth App Client ID
        if (GITHUB_CLIENT_ID_REGEX.matches(text)) {
            return DetectedCredential.GithubClientId(text)
        }

        // 3. Google OAuth Client ID
        if (GOOGLE_CLIENT_ID_REGEX.matches(text)) {
            return DetectedCredential.GmailClientId(text)
        }

        // 4. JSON snippet (e.g. {"mcpServers": {"name": {"url": "...", "headers": ...}}} or {"url": "..."})
        if (text.startsWith("{") && text.endsWith("}")) {
            parseMcpJson(text)?.let { return it }
        }

        // 5. Direct HTTP(S) MCP URL
        if (isValidMcpUrl(text)) {
            return DetectedCredential.McpEndpoint(
                name = suggestedMcpName(text),
                url = text
            )
        }

        return null
    }

    private fun parseMcpJson(raw: String): DetectedCredential.McpEndpoint? {
        return runCatching {
            val root = JSONObject(raw)
            val servers = root.optJSONObject("mcpServers")
            if (servers != null) {
                val keys = servers.keys()
                while (keys.hasNext()) {
                    val key = keys.next().trim()
                    val obj = servers.optJSONObject(key) ?: continue
                    val url = obj.optString("url").trim()
                    if (isValidMcpUrl(url)) {
                        val token = extractBearerToken(obj)
                        return DetectedCredential.McpEndpoint(
                            name = key.ifBlank { suggestedMcpName(url) }.take(40),
                            url = url,
                            token = token
                        )
                    }
                }
            }
            val directUrl = root.optString("url").trim()
            if (isValidMcpUrl(directUrl)) {
                val name = root.optString("name").trim()
                    .ifBlank { suggestedMcpName(directUrl) }.take(40)
                return DetectedCredential.McpEndpoint(
                    name = name,
                    url = directUrl,
                    token = extractBearerToken(root)
                )
            }
            null
        }.getOrNull()
    }

    private fun extractBearerToken(obj: JSONObject): String {
        val direct = obj.optString("token").trim()
        if (direct.isNotBlank()) return direct
        val headers = obj.optJSONObject("headers") ?: return ""
        val auth = headers.optString("Authorization")
            .ifBlank { headers.optString("authorization") }
            .trim()
        return if (auth.startsWith("Bearer ", ignoreCase = true)) {
            auth.substring(7).trim()
        } else ""
    }

    fun isValidMcpUrl(raw: String): Boolean {
        val url = raw.trim()
        if (!url.startsWith("https://") && !url.startsWith("http://")) return false
        if (url.contains(" ") || url.contains("\n")) return false
        return runCatching {
            val uri = URI(url)
            val host = uri.host?.lowercase().orEmpty()
            if (host.isBlank()) return false
            if (url.startsWith("https://")) return true
            // Plain HTTP allowed only for local / LAN addresses
            host == "localhost" ||
                host == "127.0.0.1" ||
                host.startsWith("192.168.") ||
                host.startsWith("10.") ||
                host.endsWith(".local")
        }.getOrDefault(false)
    }

    fun suggestedMcpName(url: String): String {
        return runCatching {
            val uri = URI(url.trim())
            val host = uri.host?.lowercase().orEmpty()
                .removePrefix("www.")
                .removePrefix("mcp.")
                .removePrefix("api.")
            if (host.isBlank()) return "MCP Server"
            val base = host.substringBefore('.').ifBlank { host }
            base.replace(Regex("[^a-z0-9_-]"), "-").trim('-').take(24)
                .ifBlank { "MCP Server" }
        }.getOrDefault("MCP Server")
    }
}
