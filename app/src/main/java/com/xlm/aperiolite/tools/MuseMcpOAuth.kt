package com.xlm.aperiolite.tools

import android.content.Context
import android.util.Base64
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.SecretStore
import com.xlm.aperiolite.data.Store
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * User-configurable OAuth 2.0 Authorization Code + PKCE client for the optional Muse MCP server.
 *
 * This is deliberately separate from the legacy Muse relay/pairing-code transport. No legacy
 * secret, queue, endpoint, or pairing payload is read or upgraded here.
 */
object MuseMcpOAuth {
    const val SERVER_NAME = "Muse任务代理"
    const val REDIRECT_URI = "com.xlm.aperiolite://oauth2redirect/mcp"
    private const val CONFIG_KEY = "ap1_muse_mcp_oauth_config"
    private const val PENDING_KEY = "ap1_muse_mcp_oauth_pending"
    private const val REFRESH_KEY = "ap1_muse_mcp_refresh_enc"
    private const val EXPIRY_KEY = "ap1_muse_mcp_expires_at"
    private const val TTL_MS = 10 * 60 * 1000L
    private const val TOKEN_SKEW_MS = 90_000L

    data class Config(
        val serverUrl: String,
        val authorizationEndpoint: String,
        val tokenEndpoint: String,
        val clientId: String,
        val scopes: String,
        val redirectUri: String = REDIRECT_URI,
        /** Optional RFC 8707 resource indicator for MCP servers that require audience binding. */
        val resource: String = ""
    )

    data class Result(val ok: Boolean, val message: String)

    private fun invalidateLegacyPairing(ctx: Context) {
        if (Store.liteBool(ctx, "ap1_muse_legacy_pairing_invalidated", false)) return
        val store = Store(ctx)
        // Legacy pairing material is never migrated into OAuth. Remove old secrets and queue
        // identifiers so the retired relay cannot silently continue as the new authorization.
        store.museRelaySecret = ""
        store.museRelayEndpoint = ""
        store.museRelayQueue = ""
        store.museRelayUser = ""
        store.museRelayToken = ""
        store.museRelayLastSync = 0L
        store.museRelayLastProbe = 0L
        store.museRelayStatus = "旧版配对已作废"
        Store.editSync(ctx) { it.putBoolean("ap1_muse_legacy_pairing_invalidated", true) }
    }

    fun loadConfig(ctx: Context): Config? {
        invalidateLegacyPairing(ctx)
        return runCatching {
        val o = JSONObject(Store.liteString(ctx, CONFIG_KEY, "{}").orEmpty())
        Config(
            serverUrl = o.optString("serverUrl"),
            authorizationEndpoint = o.optString("authorizationEndpoint"),
            tokenEndpoint = o.optString("tokenEndpoint"),
            clientId = o.optString("clientId"),
            scopes = o.optString("scopes"),
            redirectUri = o.optString("redirectUri").ifBlank { REDIRECT_URI },
            resource = o.optString("resource")
        )
        }.getOrNull()
    }

    @Synchronized
    fun saveConfig(ctx: Context, c: Config): Result {
        validate(c)?.let { return Result(false, it) }
        val previous = loadConfig(ctx)
        val changed = previous != null && configFingerprint(previous) != configFingerprint(c)
        if (changed) {
            // 地址/授权端点/Client ID/Scope 任一变化都使旧令牌失去可信上下文。
            // 先移除旧 MCP 会话，再清理刷新令牌和未完成 PKCE，绝不拿旧令牌连新服务器。
            if (McpManager.listServers(ctx).any { it.name == SERVER_NAME }) {
                val removed = McpManager.removeServer(ctx, SERVER_NAME)
                if (!removed.ok) return Result(false,
                    "配置已变化，但旧 Muse 会话无法安全断开；请先手动断开后再保存")
            }
            Store.editSync(ctx) {
                it.remove(REFRESH_KEY)
                it.remove(EXPIRY_KEY)
                it.putString(PENDING_KEY, "{}")
            }
        }
        val saved = Store.putStringSync(ctx, CONFIG_KEY, JSONObject()
            .put("serverUrl", c.serverUrl.trim())
            .put("authorizationEndpoint", c.authorizationEndpoint.trim())
            .put("tokenEndpoint", c.tokenEndpoint.trim())
            .put("clientId", c.clientId.trim())
            .put("scopes", c.scopes.trim())
            .put("redirectUri", REDIRECT_URI)
            .put("resource", c.resource.trim()).toString())
        return Result(saved, if (saved) {
            if (changed) "配置已更新；旧授权已失效，请重新连接 Muse"
            else "OAuth/MCP 配置已保存；尚未授权、尚未连接"
        } else "配置保存失败")
    }

    private fun validate(c: Config): String? {
        if (c.serverUrl.isBlank()) return "请填写远程 MCP 地址"
        McpManager.validateUrl(c.serverUrl, true)?.let { return it }
        for ((label, raw) in listOf("OAuth 授权端点" to c.authorizationEndpoint,
                "OAuth 令牌端点" to c.tokenEndpoint)) {
            val u = runCatching { URI(raw.trim()) }.getOrNull()
                ?: return "请填写有效的$label"
            if (u.scheme != "https" || u.host.isNullOrBlank() || u.userInfo != null)
                return "$label 必须是无用户名密码的 HTTPS 地址"
            if (HostGuard.isPrivateOrLocalHost(u.host) || HostGuard.resolvesToPrivate(u.host))
                return "$label 指向本机或内网地址，已拦截"
        }
        if (c.clientId.isBlank()) return "请填写 OAuth Client ID"
        if (c.scopes.isBlank()) return "请填写至少一个 OAuth Scope"
        if (c.resource.isNotBlank()) {
            val resource = runCatching { URI(c.resource.trim()) }.getOrNull()
                ?: return "Resource/Audience 必须是有效 HTTPS URL"
            if (resource.scheme != "https" || resource.host.isNullOrBlank() ||
                resource.userInfo != null || resource.fragment != null ||
                HostGuard.isPrivateOrLocalHost(resource.host) ||
                HostGuard.resolvesToPrivate(resource.host))
                return "Resource/Audience 必须是公网 HTTPS 地址"
        }
        if (c.redirectUri != REDIRECT_URI) return "回调地址必须为 $REDIRECT_URI"
        return null
    }

    @Synchronized
    fun beginAuthorization(ctx: Context): Result {
        val c = loadConfig(ctx) ?: return Result(false, "请先保存 OAuth/MCP 配置")
        validate(c)?.let { return Result(false, it) }
        val random = SecureRandom()
        val verifierBytes = ByteArray(32).also(random::nextBytes)
        val verifier = b64(verifierBytes)
        val challenge = b64(MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII)))
        val state = b64(ByteArray(24).also(random::nextBytes))
        val pending = JSONObject().put("state", state).put("verifier", verifier)
            .put("createdAt", System.currentTimeMillis())
            .put("configFingerprint", configFingerprint(c))
        val encryptedPending = SecretStore.encrypt(pending.toString())
            ?: return Result(false, "OAuth PKCE 状态加密失败")
        if (!Store.putStringSync(ctx, PENDING_KEY, encryptedPending))
            return Result(false, "无法安全保存 OAuth 授权状态")
        val params = linkedMapOf(
            "client_id" to c.clientId.trim(),
            "response_type" to "code",
            "redirect_uri" to REDIRECT_URI,
            "scope" to c.scopes.trim(),
            "state" to state,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256"
        )
        if (c.resource.isNotBlank()) params["resource"] = c.resource.trim()
        val authorizationEndpoint = c.authorizationEndpoint.trim()
        val separator = if ("?" in authorizationEndpoint) "&" else "?"
        val url = authorizationEndpoint + separator +
            params.entries.joinToString("&") { enc(it.key) + "=" + enc(it.value) }
        return Result(true, url)
    }

    @Synchronized
    fun completeAuthorization(ctx: Context, code: String, returnedState: String): Result {
        if (code.isBlank() || returnedState.isBlank()) return Result(false, "OAuth 回调缺少 code/state")
        val pending = runCatching {
            val encrypted = Store.liteString(ctx, PENDING_KEY, "").orEmpty()
            JSONObject(SecretStore.decrypt(encrypted).orEmpty())
        }.getOrDefault(JSONObject())
        val state = pending.optString("state")
        val verifier = pending.optString("verifier")
        val created = pending.optLong("createdAt", 0L)
        val fresh = created > 0L && System.currentTimeMillis() >= created &&
            System.currentTimeMillis() - created <= TTL_MS && verifier.isNotBlank()
        if (!fresh) {
            Store.putStringSync(ctx, PENDING_KEY, "{}")
            return Result(false, "OAuth state 已过期或无效，请重新授权")
        }
        val stateMatches = state.isNotBlank() &&
            MessageDigest.isEqual(state.toByteArray(), returnedState.toByteArray())
        // A forged/wrong state must not cancel a legitimate in-flight authorization.
        if (!stateMatches) return Result(false, "OAuth state 不匹配；原授权仍有效，请等待正确回调")
        // Consume before network exchange: callback replay cannot exchange the same code twice.
        Store.putStringSync(ctx, PENDING_KEY, "{}")
        val c = loadConfig(ctx) ?: return Result(false, "OAuth 配置已不存在，请重新配置")
        if (pending.optString("configFingerprint") != configFingerprint(c))
            return Result(false, "授权期间 OAuth/MCP 配置发生变化，请重新发起授权")
        validate(c)?.let { return Result(false, it) }
        return exchangeAndConnect(ctx, c, "authorization_code", code, verifier)
    }

    private fun exchangeAndConnect(
        ctx: Context, c: Config, grantType: String, credential: String, verifier: String = ""
    ): Result = try {
        val form = FormBody.Builder()
            .add("grant_type", grantType)
            .add("client_id", c.clientId.trim())
            .apply {
                if (c.resource.isNotBlank()) add("resource", c.resource.trim())
                if (grantType == "authorization_code") {
                    add("code", credential)
                    add("redirect_uri", REDIRECT_URI)
                    add("code_verifier", verifier)
                } else add("refresh_token", credential)
            }.build()
        val request = Request.Builder().url(c.tokenEndpoint.trim())
            .header("Accept", "application/json").post(form).build()
        SharedHttp.client(connectSec = 15, readSec = 30, writeSec = 15, callSec = 45)
            .newCall(request).execute().use { response ->
                val raw = SharedHttp.limitedTruncate(response, 128 * 1024)
                if (!response.isSuccessful) return Result(false,
                    "OAuth 令牌交换失败（HTTP ${response.code}）；请检查端点、Client ID、Scope 与服务端日志")
                val json = JSONObject(raw)
                val access = json.optString("access_token").trim()
                if (access.isBlank()) return Result(false, "OAuth 响应没有 access_token")
                val encryptedRefresh = json.optString("refresh_token").trim().takeIf { it.isNotBlank() }
                    ?.let { SecretStore.encrypt(it) ?: return Result(false, "刷新令牌加密失败") }
                if (encryptedRefresh != null) Store.putStringSync(ctx, REFRESH_KEY, encryptedRefresh)
                else Store.removeAsync(ctx, REFRESH_KEY)
                val expiry = System.currentTimeMillis() +
                    (json.optLong("expires_in", 3600L).coerceAtLeast(60L) * 1000L)
                Store.putStringSync(ctx, EXPIRY_KEY, expiry.toString())
                val existing = McpManager.listServers(ctx).any { it.name == SERVER_NAME }
                if (existing) {
                    val removed = McpManager.removeServer(ctx, SERVER_NAME)
                    if (!removed.ok) return Result(false, "新 OAuth 令牌已取得，但旧 MCP 配置无法安全替换：" + removed.message)
                }
                // addServer persists the encrypted credential even when the first remote handshake
                // fails, leaving a visible retryable MCP entry instead of silently losing the token.
                val saved = McpManager.addServer(ctx, SERVER_NAME, c.serverUrl, access,
                    enabled = true, verifyConnection = true)
                if (!saved.ok) return Result(false, "OAuth 已获令牌，但 MCP 接入尚未验证成功：" + saved.message)
                Result(true, saved.message + "。普通聊天和光点仍使用 AP 自身模型。")
            }
    } catch (e: Exception) {
        Result(false, "OAuth/MCP 连接失败：" + (e.message ?: e.javaClass.simpleName).take(180))
    }

    /** Called by McpManager before each Muse MCP operation; refresh is transparent and isolated. */
    @Synchronized
    fun refreshIfNeeded(ctx: Context) {
        val expiry = Store.liteString(ctx, EXPIRY_KEY, "0")?.toLongOrNull() ?: 0L
        if (expiry == 0L || System.currentTimeMillis() < expiry - TOKEN_SKEW_MS) return
        val encrypted = Store.liteString(ctx, REFRESH_KEY, "").orEmpty()
        val refresh = runCatching { SecretStore.decrypt(encrypted).orEmpty() }.getOrDefault("")
        if (refresh.isBlank()) throw IllegalStateException("Muse OAuth 令牌已过期，请重新授权")
        val c = loadConfig(ctx) ?: throw IllegalStateException("Muse OAuth 配置缺失，请重新配置")
        val form = FormBody.Builder().add("grant_type", "refresh_token")
            .add("client_id", c.clientId.trim()).add("refresh_token", refresh)
            .apply { if (c.resource.isNotBlank()) add("resource", c.resource.trim()) }
            .build()
        val req = Request.Builder().url(c.tokenEndpoint.trim())
            .header("Accept", "application/json").post(form).build()
        SharedHttp.client(connectSec = 15, readSec = 30, writeSec = 15, callSec = 45)
            .newCall(req).execute().use { response ->
                val raw = SharedHttp.limitedTruncate(response, 128 * 1024)
                if (!response.isSuccessful) throw IllegalStateException("Muse OAuth 自动续期失败（HTTP ${response.code}）")
                val json = JSONObject(raw)
                val access = json.optString("access_token").trim()
                if (access.isBlank()) throw IllegalStateException("OAuth 刷新响应缺少 access_token")
                json.optString("refresh_token").trim().takeIf { it.isNotBlank() }?.let {
                    val enc = SecretStore.encrypt(it) ?: throw IllegalStateException("刷新令牌加密失败")
                    Store.putStringSync(ctx, REFRESH_KEY, enc)
                }
                val nextExpiry = System.currentTimeMillis() +
                    (json.optLong("expires_in", 3600L).coerceAtLeast(60L) * 1000L)
                val updated = McpManager.updateServer(ctx, SERVER_NAME, SERVER_NAME,
                    c.serverUrl, newToken = access, enabled = true, verifyConnection = false)
                if (!updated.ok) throw IllegalStateException(updated.message)
                Store.putStringSync(ctx, EXPIRY_KEY, nextExpiry.toString())
                val verified = McpManager.testConnection(ctx, SERVER_NAME)
                if (!verified.ok) throw IllegalStateException("令牌已续期，但 MCP 工具目录刷新失败：" + verified.error)
            }
    }

    /** Drop a pending PKCE transaction when the authorization server returns an OAuth error. */
    fun cancelPendingAuthorization(ctx: Context) {
        Store.putStringSync(ctx, PENDING_KEY, "{}")
    }

    fun disconnect(ctx: Context): Result {
        val result = McpManager.removeServer(ctx, SERVER_NAME)
        Store.removeAsync(ctx, REFRESH_KEY)
        Store.removeAsync(ctx, EXPIRY_KEY)
        Store.removeAsync(ctx, PENDING_KEY)
        return Result(result.ok, if (result.ok) "Muse MCP 已断开；AP 模型、普通聊天和光点不受影响" else result.message)
    }

    /** Retry a real tools/list handshake without asking the user to authorize again. */
    fun retryVerification(ctx: Context): Result {
        val server = McpManager.listServers(ctx).firstOrNull { it.name == SERVER_NAME }
            ?: return Result(false, "Muse 尚未取得 OAuth 令牌，请先完成浏览器授权")
        runCatching { refreshIfNeeded(ctx) }.getOrElse {
            return Result(false, "Muse 令牌续期失败：${it.message ?: "请重新授权"}")
        }
        val result = McpManager.testConnection(ctx, server.name)
        return Result(result.ok, if (result.ok) {
            "Muse 已重新验证，发现 ${result.toolCount} 个工具"
        } else "Muse 验证失败：${result.error}")
    }

    fun status(ctx: Context): String {
        val c = loadConfig(ctx)
        val server = McpManager.listServers(ctx).firstOrNull { it.name == SERVER_NAME }
        return when {
            server?.enabled == true && server.lastCheckedAtMs > 0 && server.lastError.isBlank() ->
                "已连接 · 已验证 ${server.lastToolCount} 个工具"
            server != null -> "已配置但未验证/连接异常：" + server.lastError.take(100)
            c != null -> "配置已保存 · 尚未授权连接"
            else -> "未配置 · AP 正常使用自身模型"
        }
    }

    private fun configFingerprint(c: Config): String {
        val raw = listOf(c.serverUrl.trim(), c.authorizationEndpoint.trim(),
            c.tokenEndpoint.trim(), c.clientId.trim(), c.scopes.trim(),
            c.resource.trim(), REDIRECT_URI)
            .joinToString("\u0000")
        return Base64.encodeToString(MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8)),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun b64(bytes: ByteArray) = Base64.encodeToString(
        bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
