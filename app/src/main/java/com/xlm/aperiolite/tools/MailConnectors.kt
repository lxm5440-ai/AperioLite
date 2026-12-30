package com.xlm.aperiolite.tools

import android.content.Context
import android.util.Base64
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.ErrorText
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.SecretStore
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Gmail（Google OAuth 2.0）与 Outlook（Microsoft Entra / Graph）连接器。
 *
 * 设计约束：
 * 1. 绝不伪造连接成功：没有外部应用 Client ID 时明确报告 NEEDS_CLIENT_CONFIG；
 *    有配置但未完成授权时报告 NEEDS_SIGN_IN；令牌过期报告 EXPIRED。
 * 2. Access Token / Refresh Token 一律通过 SecretStore（Android Keystore AES-GCM）加密存储。
 * 3. 先实现只读邮件查询与读取；发送邮件等写操作必须显式确认（confirmed = true）。
 */
object MailConnectorFacade {

    enum class Provider(
        val id: String,
        val displayName: String,
        val authEndpoint: String,
        val tokenEndpoint: String,
        val defaultScopes: List<String>
    ) {
        GMAIL(
            id = "gmail",
            displayName = "Gmail",
            authEndpoint = "https://accounts.google.com/o/oauth2/v2/auth",
            tokenEndpoint = "https://oauth2.googleapis.com/token",
            defaultScopes = listOf(
                "openid",
                "email",
                "https://www.googleapis.com/auth/gmail.readonly"
            )
        ),
        OUTLOOK(
            id = "outlook",
            displayName = "Outlook",
            authEndpoint = "https://login.microsoftonline.com/common/oauth2/v2.0/authorize",
            tokenEndpoint = "https://login.microsoftonline.com/common/oauth2/v2.0/token",
            defaultScopes = listOf(
                "openid",
                "email",
                "offline_access",
                "https://graph.microsoft.com/Mail.Read"
            )
        )
    }

    enum class HealthState {
        NEEDS_CLIENT_CONFIG,
        NEEDS_SIGN_IN,
        CONNECTED,
        EXPIRED,
        TOKEN_UNREADABLE,
        ERROR
    }

    data class OAuthConfig(
        val provider: Provider,
        val clientId: String,
        val redirectUri: String = "com.xlm.aperiolite://oauth2redirect/${provider.id}",
        val tenantId: String = "common",
        val scopes: List<String> = provider.defaultScopes
    )

    data class PkcePair(val verifier: String, val challenge: String, val state: String)

    data class Status(
        val provider: Provider,
        val state: HealthState,
        val clientConfigured: Boolean,
        val accountEmail: String = "",
        val expiresAtMs: Long = 0L,
        val lastError: String = "",
        val summary: String = "",
        val onlineCheckedAtMs: Long = 0L
    )

    data class MailSummary(
        val id: String,
        val subject: String,
        val from: String,
        val date: String,
        val snippet: String
    )

    data class MailMessage(
        val id: String,
        val subject: String,
        val from: String,
        val to: String,
        val date: String,
        val bodyText: String
    )

    private const val STORE_KEY = "ap1_mail_oauth_records"
    private const val TOKEN_SKEW_MS = 60_000L
    private const val PROACTIVE_REFRESH_SKEW_MS = 30L * 60L * 1000L
    private const val PENDING_AUTH_TTL_MS = 10 * 60 * 1000L

    data class PendingAuthorization(val config: OAuthConfig, val codeVerifier: String)

    /** Persist a one-time PKCE transaction before opening the system browser. */
    @Synchronized
    fun beginAuthorization(ctx: Context, provider: Provider, nowMs: Long = System.currentTimeMillis()): String? {
        val config = getConfig(ctx, provider) ?: return null
        val pkce = generatePkce()
        val url = buildAuthorizeUrl(config, pkce) ?: return null
        val record = loadRecord(ctx, provider)
            .put("pendingState", pkce.state)
            .put("pendingVerifier", pkce.verifier)
            .put("pendingCreatedAtMs", nowMs)
        return if (saveRecord(ctx, provider, record)) url else null
    }

    /**
     * Validate state and TTL, then consume the transaction before token exchange.
     * Synchronization plus persisted removal makes concurrent/replayed callbacks one-shot.
     */
    @Synchronized
    fun consumePendingAuthorization(
        ctx: Context,
        provider: Provider,
        returnedState: String,
        nowMs: Long = System.currentTimeMillis()
    ): PendingAuthorization? {
        val record = loadRecord(ctx, provider)
        val expectedState = record.optString("pendingState")
        val verifier = record.optString("pendingVerifier")
        val createdAt = record.optLong("pendingCreatedAtMs", 0L)
        val fresh = createdAt > 0L && nowMs >= createdAt &&
            nowMs - createdAt <= PENDING_AUTH_TTL_MS
        val stateMatches = expectedState.isNotBlank() && returnedState.isNotBlank() &&
            MessageDigest.isEqual(
                expectedState.toByteArray(Charsets.UTF_8),
                returnedState.toByteArray(Charsets.UTF_8)
            )
        if (!fresh || verifier.isBlank()) {
            // Expired or corrupt transactions are cleared; a wrong state must not
            // invalidate a legitimate in-flight browser authorization.
            record.remove("pendingState")
            record.remove("pendingVerifier")
            record.remove("pendingCreatedAtMs")
            saveRecord(ctx, provider, record)
            return null
        }
        if (!stateMatches) return null
        val config = getConfig(ctx, provider) ?: return null
        record.remove("pendingState")
        record.remove("pendingVerifier")
        record.remove("pendingCreatedAtMs")
        if (!saveRecord(ctx, provider, record)) return null
        return PendingAuthorization(config, verifier)
    }

    fun generatePkce(): PkcePair {
        val rng = SecureRandom()
        val verifierBytes = ByteArray(32)
        rng.nextBytes(verifierBytes)
        val verifier = base64Url(verifierBytes)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = base64Url(digest)
        val stateBytes = ByteArray(16)
        rng.nextBytes(stateBytes)
        return PkcePair(verifier, challenge, base64Url(stateBytes))
    }

    private fun base64Url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun buildAuthorizeUrl(config: OAuthConfig, pkce: PkcePair): String? {
        val clientId = config.clientId.trim()
        if (clientId.isBlank()) return null
        val endpoint = if (config.provider == Provider.OUTLOOK) {
            val tenant = config.tenantId.trim().ifBlank { "common" }
            "https://login.microsoftonline.com/${encode(tenant)}/oauth2/v2.0/authorize"
        } else {
            config.provider.authEndpoint
        }
        val params = linkedMapOf(
            "client_id" to clientId,
            "response_type" to "code",
            "redirect_uri" to config.redirectUri.trim(),
            "scope" to config.scopes.joinToString(" "),
            "state" to pkce.state,
            "code_challenge" to pkce.challenge,
            "code_challenge_method" to "S256"
        )
        if (config.provider == Provider.GMAIL) {
            params["access_type"] = "offline"
            params["prompt"] = "consent"
        }
        return endpoint + "?" + params.entries.joinToString("&") {
            "${encode(it.key)}=${encode(it.value)}"
        }
    }

    private fun encode(v: String): String = URLEncoder.encode(v, "UTF-8")

    internal fun expectedRedirectUri(provider: Provider): String =
        "com.xlm.aperiolite://oauth2redirect/${provider.id}"

    internal fun isValidRedirectUri(provider: Provider, raw: String): Boolean =
        raw.trim() == expectedRedirectUri(provider)

    fun saveConfig(ctx: Context, config: OAuthConfig): Pair<Boolean, String> {
        val clientId = config.clientId.trim()
        if (clientId.isBlank()) return false to "请先填写 ${config.provider.displayName} 应用 Client ID"
        val redirect = config.redirectUri.trim()
        if (!isValidRedirectUri(config.provider, redirect)) return false to "Redirect URI 必须与应用内已注册回调地址一致：${expectedRedirectUri(config.provider)}"
        val obj = loadRecord(ctx, config.provider)
        obj.put("provider", config.provider.id)
            .put("clientId", clientId)
            .put("redirectUri", redirect)
            .put("tenantId", config.tenantId.trim().ifBlank { "common" })
            .put("scopes", JSONArray(config.scopes))
        return if (saveRecord(ctx, config.provider, obj)) {
            true to "已保存 ${config.provider.displayName} OAuth 应用配置（尚待完成浏览器授权）"
        } else {
            false to "保存 ${config.provider.displayName} OAuth 配置失败"
        }
    }

    fun getConfig(ctx: Context, provider: Provider): OAuthConfig? {
        val obj = loadRecord(ctx, provider)
        val clientId = obj.optString("clientId").trim()
        if (clientId.isBlank()) return null
        val scopesArr = obj.optJSONArray("scopes")
        val scopes = if (scopesArr == null || scopesArr.length() == 0) {
            provider.defaultScopes
        } else {
            (0 until scopesArr.length()).mapNotNull {
                scopesArr.optString(it).takeIf { s -> s.isNotBlank() }
            }
        }
        return OAuthConfig(
            provider = provider,
            clientId = clientId,
            redirectUri = obj.optString("redirectUri")
                .ifBlank { expectedRedirectUri(provider) },
            tenantId = obj.optString("tenantId").ifBlank { "common" },
            scopes = scopes
        )
    }

    /** 保存授权后获取的令牌（必须经过 SecretStore 加密）。 */
    fun saveTokens(
        ctx: Context,
        provider: Provider,
        accessToken: String,
        refreshToken: String = "",
        expiresInSec: Long = 3600L,
        accountEmail: String = ""
    ): Boolean {
        val accessClean = accessToken.trim()
        if (accessClean.isBlank()) return false
        val encAccess = SecretStore.encrypt(accessClean)?.takeIf { it.isNotBlank() } ?: return false
        val encRefresh = if (refreshToken.isBlank()) "" else {
            SecretStore.encrypt(refreshToken.trim())?.takeIf { it.isNotBlank() } ?: return false
        }
        val obj = loadRecord(ctx, provider)
        obj.put("accessTokenEnc", encAccess)
        if (encRefresh.isNotBlank()) obj.put("refreshTokenEnc", encRefresh)
        obj.put("expiresAtMs", System.currentTimeMillis() + (expiresInSec.coerceAtLeast(60L) * 1000L))
        if (accountEmail.isNotBlank()) obj.put("accountEmail", accountEmail.trim())
        obj.put("lastError", "")
        obj.put("lastOnlineError", "")
        obj.remove("silentRefreshError")
        obj.remove("refreshRetryAfterMs")
        obj.remove("lastOnlineCheckAtMs")
        return saveRecord(ctx, provider, obj)
    }

    fun disconnect(ctx: Context, provider: Provider, clearClientConfig: Boolean = false): Boolean {
        val obj = if (clearClientConfig) {
            JSONObject().put("provider", provider.id)
        } else {
            loadRecord(ctx, provider).apply {
                remove("accessTokenEnc")
                remove("refreshTokenEnc")
                remove("expiresAtMs")
                remove("accountEmail")
                put("lastError", "")
            }
        }
        return saveRecord(ctx, provider, obj)
    }

    fun status(ctx: Context, provider: Provider, nowMs: Long = System.currentTimeMillis()): Status {
        val obj = loadRecord(ctx, provider)
        val clientId = obj.optString("clientId").trim()
        val email = obj.optString("accountEmail").trim()
        val accessEnc = obj.optString("accessTokenEnc").trim()
        val expiresAt = obj.optLong("expiresAtMs", 0L)
        val lastErr = obj.optString("lastError").trim()
        val onlineCheckedAt = obj.optLong("lastOnlineCheckAtMs", 0L)
        val onlineError = obj.optString("lastOnlineError").trim()

        if (clientId.isBlank() && accessEnc.isBlank()) {
            return Status(
                provider = provider,
                state = HealthState.NEEDS_CLIENT_CONFIG,
                clientConfigured = false,
                summary = "待配置外部 OAuth 应用凭据"
            )
        }
        if (accessEnc.isBlank()) {
            return Status(
                provider = provider,
                state = HealthState.NEEDS_SIGN_IN,
                clientConfigured = true,
                summary = "已配置 Client ID，待完成 OAuth 授权"
            )
        }
        val readable = runCatching { !SecretStore.decrypt(accessEnc).isNullOrBlank() }
            .getOrDefault(false)
        if (!readable) {
            return Status(
                provider = provider,
                state = HealthState.TOKEN_UNREADABLE,
                clientConfigured = clientId.isNotBlank(),
                accountEmail = email,
                lastError = "本地令牌无法解密，请重新授权",
                summary = "令牌不可读，需重新授权"
            )
        }
        if (expiresAt > 0L && nowMs >= expiresAt - TOKEN_SKEW_MS) {
            return Status(
                provider = provider,
                state = HealthState.EXPIRED,
                clientConfigured = clientId.isNotBlank(),
                accountEmail = email,
                expiresAtMs = expiresAt,
                lastError = onlineError.ifBlank { lastErr },
                summary = if (provider == Provider.GMAIL)
                    "Gmail 访问令牌即将到期；AP 会在后台提前静默续期，只有授权被撤销或要求交互时才需要重新授权"
                else "令牌已过期，需要刷新或重新授权"
            )
        }
        return Status(
            provider = provider,
            state = HealthState.CONNECTED,
            clientConfigured = clientId.isNotBlank(),
            accountEmail = email,
            expiresAtMs = expiresAt,
            lastError = onlineError.ifBlank { lastErr },
            summary = when {
                onlineError.isNotBlank() -> "在线检测失败：$onlineError"
                onlineCheckedAt > 0L && email.isNotBlank() -> "连接正常：$email"
                onlineCheckedAt > 0L -> "连接正常（只读）"
                email.isNotBlank() -> "已授权：$email · 待在线检测"
                else -> "已授权 · 待在线检测"
            },
            onlineCheckedAtMs = onlineCheckedAt
        )
    }

    /** 对 Gmail API 执行真实在线检测；本地令牌存在不等于服务端连接正常。 */
    fun checkConnection(ctx: Context, provider: Provider): ToolResult {
        val token = readValidAccessToken(ctx, provider)
            ?: run {
                val record = loadRecord(ctx, provider)
                val silentFailure = if (provider == Provider.GMAIL)
                    record.optString("silentRefreshError").trim() else ""
                val reason = silentFailure.ifBlank {
                    "${provider.displayName} 当前没有可用访问令牌；请检查授权状态并在必要时重新连接。"
                }
                record.put("lastOnlineCheckAtMs", System.currentTimeMillis())
                    .put("lastOnlineError", reason)
                saveRecord(ctx, provider, record)
                return ToolResult(false, reason)
            }

        val url = when (provider) {
            Provider.GMAIL -> "https://gmail.googleapis.com/gmail/v1/users/me/profile"
            Provider.OUTLOOK -> "https://graph.microsoft.com/v1.0/me?\$select=id,mail,userPrincipalName"
        }
        if (!HostGuard.requireHttpsForKey(url, token)) {
            return ToolResult(false, "${provider.displayName} API 地址安全校验失败。")
        }
        return try {
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .get().build()
            val response = if (provider == Provider.GMAIL) {
                executeGmailRequest(ctx, token, req)
            } else {
                SharedHttp.client(connectSec = 15, readSec = 30, writeSec = 15, callSec = 45)
                    .newCall(req).execute()
            }
            response.use { resp ->
                val raw = SharedHttp.limitedTruncate(resp, 64 * 1024)
                val record = loadRecord(ctx, provider)
                if (!resp.isSuccessful) {
                    val reason = when (provider) {
                        Provider.GMAIL -> when (resp.code) {
                            401 -> "Gmail 访问令牌无效或已撤销，请重新授权"
                            403 -> "Gmail API 未启用或授权范围不足"
                            404 -> "Gmail 用户资料不可用"
                            429 -> "Google API 请求过于频繁，请稍后重试"
                            in 500..599 -> "Google 服务暂时异常（HTTP ${resp.code}）"
                            else -> "Gmail API 返回 HTTP ${resp.code}"
                        }
                        Provider.OUTLOOK -> when (resp.code) {
                            401 -> "Outlook 访问令牌无效或已撤销，请重新连接"
                            403 -> "Microsoft Graph 权限不足，请检查 Mail.Read / User.Read 授权范围及管理员许可"
                            429 -> "Microsoft Graph 请求过于频繁，请稍后重试"
                            in 500..599 -> "Microsoft Graph 服务暂时异常（HTTP ${resp.code}）"
                            else -> "Outlook API 返回 HTTP ${resp.code}"
                        }
                    }
                    record.put("lastOnlineCheckAtMs", System.currentTimeMillis())
                        .put("lastOnlineError", reason)
                    saveRecord(ctx, provider, record)
                    return ToolResult(false, reason)
                }
                val profile = JSONObject(raw)
                val email = when (provider) {
                    Provider.GMAIL -> profile.optString("emailAddress").trim()
                    Provider.OUTLOOK -> profile.optString("mail").trim()
                        .ifBlank { profile.optString("userPrincipalName").trim() }
                }
                if (email.isNotBlank()) record.put("accountEmail", email)
                record.put("lastOnlineCheckAtMs", System.currentTimeMillis())
                    .put("lastOnlineError", "")
                    .put("lastError", "")
                saveRecord(ctx, provider, record)
                ToolResult(true, "${provider.displayName} API 在线检测通过" +
                    if (email.isNotBlank()) "：$email" else "。")
            }
        } catch (e: Exception) {
            val reason = ErrorText.of(e, "网络异常")
            val record = loadRecord(ctx, provider)
            record.put("lastOnlineCheckAtMs", System.currentTimeMillis())
                .put("lastOnlineError", reason)
            saveRecord(ctx, provider, record)
            ToolResult(false, "${provider.displayName} 在线检测失败：$reason")
        }
    }

    /** 使用授权码交换 OAuth Token（真实 HTTP POST）。 */
    fun exchangeAuthorizationCode(
        ctx: Context,
        config: OAuthConfig,
        code: String,
        codeVerifier: String
    ): Pair<Boolean, String> {
        if (config.clientId.isBlank() || code.isBlank() || codeVerifier.isBlank()) {
            return false to "缺少授权码、Client ID 或 PKCE 校验值"
        }
        val endpoint = if (config.provider == Provider.OUTLOOK) {
            val tenant = config.tenantId.trim().ifBlank { "common" }
            "https://login.microsoftonline.com/${encode(tenant)}/oauth2/v2.0/token"
        } else {
            config.provider.tokenEndpoint
        }
        if (!HostGuard.isHttpsUrl(endpoint)) {
            return false to "${config.provider.displayName} 令牌端点不是合法 HTTPS 地址，未发送授权码"
        }
        return try {
            val form = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("client_id", config.clientId.trim())
                .add("code", code.trim())
                .add("redirect_uri", config.redirectUri.trim())
                .add("code_verifier", codeVerifier.trim())
                .build()
            val req = Request.Builder().url(endpoint).post(form).build()
            SharedHttp.client(connectSec = 15, readSec = 30, writeSec = 15, callSec = 45)
                .newCall(req).execute().use { resp ->
                    val raw = SharedHttp.limitedTruncate(resp, 128 * 1024)
                    val json = runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject()
                    if (!resp.isSuccessful) {
                        val msg = json.optString("error_description")
                            .ifBlank { json.optString("error") }
                            .ifBlank { "HTTP ${resp.code}" }
                        return false to "${config.provider.displayName} 令牌交换失败：${msg.take(180)}"
                    }
                    val access = json.optString("access_token")
                    val refresh = json.optString("refresh_token")
                    val expires = json.optLong("expires_in", 3600L)
                    if (!saveTokens(ctx, config.provider, access, refresh, expires)) {
                        return false to "令牌加密保存失败"
                    }
                    true to "${config.provider.displayName} 授权成功，令牌已加密保存"
                }
        } catch (e: Exception) {
            false to "${config.provider.displayName} 授权交换异常：${ErrorText.of(e, "网络异常")}"
        }
    }

    /** 只读：列出最近邮件（需要已保存有效 OAuth Access Token）。 */
    fun listMessages(ctx: Context, provider: Provider, maxResults: Int = 10): ToolResult {
        val token = readValidAccessToken(ctx, provider)
            ?: return ToolResult(
                false,
                "${provider.displayName} 尚未连接或令牌无效：请先在「账号与连接器」配置 OAuth 并完成授权。"
            )
        val limit = maxResults.coerceIn(1, 25)
        return when (provider) {
            Provider.GMAIL -> listGmailMessages(ctx, token, limit)
            Provider.OUTLOOK -> listOutlookMessages(token, limit)
        }
    }

    /** 只读：读取单封邮件正文。 */
    fun readMessage(ctx: Context, provider: Provider, messageId: String): ToolResult {
        val cleanId = messageId.trim()
        if (cleanId.isBlank()) return ToolResult(false, "请提供邮件 ID")
        val token = readValidAccessToken(ctx, provider)
            ?: return ToolResult(
                false,
                "${provider.displayName} 尚未连接或令牌无效：请先在「账号与连接器」配置 OAuth 并完成授权。"
            )
        return when (provider) {
            Provider.GMAIL -> readGmailMessage(ctx, token, cleanId)
            Provider.OUTLOOK -> readOutlookMessage(token, cleanId)
        }
    }

    internal fun sanitizeEmailHeaderValue(value: String): String =
        value.replace('\r', ' ').replace('\n', ' ')
            .replace(Regex("[\\t ]+"), " ").trim()

    internal fun isValidRecipientAddress(value: String): Boolean {
        val clean = sanitizeEmailHeaderValue(value)
        if (clean.isBlank() || clean.length > 254 || clean.any { it.isWhitespace() }) return false
        return Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+[.][A-Za-z]{2,}$").matches(clean)
    }

    /** Count only mail actions currently authorized by the saved OAuth configuration. */
    fun availableToolCount(ctx: Context, provider: Provider): Int {
        if (status(ctx, provider).state != HealthState.CONNECTED) return 0
        val config = getConfig(ctx, provider) ?: return 0
        return if (hasSendPermission(config)) 3 else 2
    }

    /** 判断当前 OAuth 配置是否包含显式授予的邮件发送权限。 */
    internal fun hasSendPermission(config: OAuthConfig): Boolean {
        val required = if (config.provider == Provider.GMAIL)
            "https://www.googleapis.com/auth/gmail.send"
        else "https://graph.microsoft.com/Mail.Send"
        return required in config.scopes
    }

    /** 写操作闸门：发送邮件必须显式传入 confirmed = true，避免静默外发。 */
    fun sendMessage(
        ctx: Context,
        provider: Provider,
        to: String,
        subject: String,
        body: String,
        confirmed: Boolean
    ): ToolResult {
        val recipient = sanitizeEmailHeaderValue(to)
        val cleanSubject = sanitizeEmailHeaderValue(subject)
        if (!isValidRecipientAddress(recipient)) {
            return ToolResult(false, "收件人邮箱格式不正确，未发送")
        }
        if (cleanSubject.isBlank()) return ToolResult(false, "邮件主题不能为空，未发送")
        if (!confirmed) {
            return ToolResult(
                false,
                "待确认操作：将通过 ${provider.displayName} 发送邮件至 $recipient，主题「$cleanSubject」。请用户确认后再执行。"
            )
        }
        val config = getConfig(ctx, provider)
            ?: return ToolResult(false, "${provider.displayName} OAuth 配置不存在，未发送。")
        if (!hasSendPermission(config)) {
            return ToolResult(false, "当前授权没有邮件发送权限。请在连接器配置中启用发送权限并重新授权，未发送。")
        }
        val token = readValidAccessToken(ctx, provider)
            ?: return ToolResult(false, "${provider.displayName} 尚未连接或令牌已过期，未发送。")
        return when (provider) {
            Provider.GMAIL -> sendGmailMessage(ctx, token, recipient, cleanSubject, body)
            Provider.OUTLOOK -> sendOutlookMessage(token, recipient, cleanSubject, body)
        }
    }

    private fun listGmailMessages(ctx: Context, token: String, limit: Int): ToolResult {
        val url = "https://gmail.googleapis.com/gmail/v1/users/me/messages?maxResults=$limit"
        if (!HostGuard.requireHttpsForKey(url, token)) {
            return ToolResult(false, "Gmail 请求地址安全校验失败")
        }
        return try {
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .get().build()
            executeGmailRequest(ctx, token, req).use { resp ->
                    val raw = SharedHttp.limitedTruncate(resp, 256 * 1024)
                    if (!resp.isSuccessful) return ToolResult(false, "Gmail 返回 HTTP ${resp.code}")
                    val json = JSONObject(raw)
                    val arr = json.optJSONArray("messages") ?: JSONArray()
                    if (arr.length() == 0) return ToolResult(true, "Gmail 收件箱暂无邮件。")
                    val ids = (0 until arr.length()).mapNotNull {
                        arr.optJSONObject(it)?.optString("id")?.takeIf { id -> id.isNotBlank() }
                    }
                    ToolResult(
                        true,
                        "Gmail 最近 ${ids.size} 封邮件 ID：\n" + ids.joinToString("\n") { "• $it" }
                    )
                }
        } catch (e: Exception) {
            ToolResult(false, "Gmail 查询失败：${ErrorText.of(e, "网络异常")}")
        }
    }

    private fun readGmailMessage(ctx: Context, token: String, messageId: String): ToolResult {
        val url = "https://gmail.googleapis.com/gmail/v1/users/me/messages/${encode(messageId)}?format=metadata"
        if (!HostGuard.requireHttpsForKey(url, token)) {
            return ToolResult(false, "Gmail 请求地址安全校验失败")
        }
        return try {
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .get().build()
            executeGmailRequest(ctx, token, req).use { resp ->
                    val raw = SharedHttp.limitedTruncate(resp, 256 * 1024)
                    if (!resp.isSuccessful) return ToolResult(false, "Gmail 读取失败：HTTP ${resp.code}")
                    val json = JSONObject(raw)
                    val headers = json.optJSONObject("payload")?.optJSONArray("headers") ?: JSONArray()
                    fun hdr(name: String): String {
                        for (i in 0 until headers.length()) {
                            val h = headers.optJSONObject(i) ?: continue
                            if (h.optString("name").equals(name, ignoreCase = true)) {
                                return h.optString("value")
                            }
                        }
                        return ""
                    }
                    val subject = hdr("Subject").ifBlank { "（无主题）" }
                    val from = hdr("From")
                    val date = hdr("Date")
                    val snippet = json.optString("snippet")
                    ToolResult(true, "主题：$subject\n发件人：$from\n时间：$date\n摘要：$snippet")
                }
        } catch (e: Exception) {
            ToolResult(false, "Gmail 读取失败：${ErrorText.of(e, "网络异常")}")
        }
    }

    private fun listOutlookMessages(token: String, limit: Int): ToolResult {
        val url = "https://graph.microsoft.com/v1.0/me/messages?\$top=$limit&\$select=id,subject,from,receivedDateTime,bodyPreview"
        if (!HostGuard.requireHttpsForKey(url, token)) {
            return ToolResult(false, "Outlook 请求地址安全校验失败")
        }
        return try {
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .get().build()
            SharedHttp.client(connectSec = 15, readSec = 25, writeSec = 15, callSec = 35)
                .newCall(req).execute().use { resp ->
                    val raw = SharedHttp.limitedTruncate(resp, 256 * 1024)
                    if (!resp.isSuccessful) return ToolResult(false, "Outlook 返回 HTTP ${resp.code}")
                    val arr = JSONObject(raw).optJSONArray("value") ?: JSONArray()
                    if (arr.length() == 0) return ToolResult(true, "Outlook 收件箱暂无邮件。")
                    val lines = (0 until arr.length()).mapNotNull { i ->
                        val m = arr.optJSONObject(i) ?: return@mapNotNull null
                        val subj = m.optString("subject").ifBlank { "（无主题）" }
                        val from = m.optJSONObject("from")?.optJSONObject("emailAddress")
                            ?.optString("address").orEmpty()
                        val id = m.optString("id").take(32)
                        "• $subj（$from）[$id]"
                    }
                    ToolResult(true, "Outlook 最近 ${lines.size} 封邮件：\n" + lines.joinToString("\n"))
                }
        } catch (e: Exception) {
            ToolResult(false, "Outlook 查询失败：${ErrorText.of(e, "网络异常")}")
        }
    }

    private fun readOutlookMessage(token: String, messageId: String): ToolResult {
        val url = "https://graph.microsoft.com/v1.0/me/messages/${encode(messageId)}?\$select=subject,from,toRecipients,receivedDateTime,bodyPreview"
        if (!HostGuard.requireHttpsForKey(url, token)) {
            return ToolResult(false, "Outlook 请求地址安全校验失败")
        }
        return try {
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .get().build()
            SharedHttp.client(connectSec = 15, readSec = 25, writeSec = 15, callSec = 35)
                .newCall(req).execute().use { resp ->
                    val raw = SharedHttp.limitedTruncate(resp, 256 * 1024)
                    if (!resp.isSuccessful) return ToolResult(false, "Outlook 读取失败：HTTP ${resp.code}")
                    val m = JSONObject(raw)
                    val subject = m.optString("subject").ifBlank { "（无主题）" }
                    val from = m.optJSONObject("from")?.optJSONObject("emailAddress")
                        ?.optString("address").orEmpty()
                    val date = m.optString("receivedDateTime")
                    val preview = m.optString("bodyPreview")
                    ToolResult(true, "主题：$subject\n发件人：$from\n时间：$date\n内容预览：$preview")
                }
        } catch (e: Exception) {
            ToolResult(false, "Outlook 读取失败：${ErrorText.of(e, "网络异常")}")
        }
    }

    private fun sendGmailMessage(ctx: Context, token: String, to: String, subject: String, body: String): ToolResult {
        val recipient = sanitizeEmailHeaderValue(to)
        val cleanSubject = sanitizeEmailHeaderValue(subject)
        if (!isValidRecipientAddress(recipient)) return ToolResult(false, "收件人邮箱格式不正确，未发送")
        if (cleanSubject.isBlank()) return ToolResult(false, "邮件主题不能为空，未发送")
        val url = "https://gmail.googleapis.com/gmail/v1/users/me/messages/send"
        if (!HostGuard.requireHttpsForKey(url, token)) return ToolResult(false, "Gmail 请求地址安全校验失败，令牌未发送")
        val mime = "To: $recipient\r\nSubject: $cleanSubject\r\nContent-Type: text/plain; charset=utf-8\r\n\r\n$body"
        val encoded = Base64.encodeToString(
            mime.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        val payload = JSONObject().put("raw", encoded).toString()
        return try {
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            executeGmailRequest(ctx, token, req).use { resp ->
                if (!resp.isSuccessful) return ToolResult(false, "Gmail 发送失败：HTTP ${resp.code}")
                ToolResult(true, "已通过 Gmail 发送邮件至 $recipient")
            }
        } catch (e: Exception) {
            ToolResult(false, "Gmail 发送失败：${ErrorText.of(e, "网络异常")}")
        }
    }

    private fun sendOutlookMessage(token: String, to: String, subject: String, body: String): ToolResult {
        val recipient = sanitizeEmailHeaderValue(to)
        val cleanSubject = sanitizeEmailHeaderValue(subject)
        if (!isValidRecipientAddress(recipient)) return ToolResult(false, "收件人邮箱格式不正确，未发送")
        if (cleanSubject.isBlank()) return ToolResult(false, "邮件主题不能为空，未发送")
        val url = "https://graph.microsoft.com/v1.0/me/sendMail"
        if (!HostGuard.requireHttpsForKey(url, token)) return ToolResult(false, "Outlook 请求地址安全校验失败，令牌未发送")
        val payload = JSONObject().put(
            "message",
            JSONObject()
                .put("subject", cleanSubject)
                .put("body", JSONObject().put("contentType", "Text").put("content", body))
                .put(
                    "toRecipients",
                    JSONArray().put(
                        JSONObject().put("emailAddress", JSONObject().put("address", recipient))
                    )
                )
        ).toString()
        return try {
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            SharedHttp.client(connectSec = 15, readSec = 30, writeSec = 20, callSec = 45)
                .newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return ToolResult(false, "Outlook 发送失败：HTTP ${resp.code}")
                    ToolResult(true, "已通过 Outlook 发送邮件至 $recipient")
                }
        } catch (e: Exception) {
            ToolResult(false, "Outlook 发送失败：${ErrorText.of(e, "网络异常")}")
        }
    }

    /** 使用已加密保存的 refresh_token 向 OAuth 端点刷新 Access Token（真实 HTTP POST）。 */
    @Synchronized
    fun refreshAccessToken(ctx: Context, provider: Provider): Pair<Boolean, String> {
        val record = loadRecord(ctx, provider)
        fun requireReauthorization(message: String): Pair<Boolean, String> {
            record.put("lastError", message)
                .remove("refreshRetryAfterMs")
            saveRecord(ctx, provider, record)
            return false to message
        }
        val config = getConfig(ctx, provider)
            ?: return requireReauthorization(
                "${provider.displayName} 未配置 OAuth Client ID，请重新配置并授权"
            )
        val now = System.currentTimeMillis()
        val retryAfter = record.optLong("refreshRetryAfterMs", 0L)
        if (retryAfter > now) {
            return false to "${provider.displayName} 刚刚刷新失败，暂缓重复请求；请稍后重试"
        }
        val refreshEnc = record.optString("refreshTokenEnc").trim()
        if (refreshEnc.isBlank()) {
            return requireReauthorization(
                "${provider.displayName} 未保存 Refresh Token，请重新授权"
            )
        }
        val refreshToken = SecretStore.decrypt(refreshEnc)?.takeIf { it.isNotBlank() }
            ?: return requireReauthorization(
                "${provider.displayName} Refresh Token 解密失败，请重新授权"
            )
        val endpoint = if (provider == Provider.OUTLOOK) {
            val tenant = config.tenantId.trim().ifBlank { "common" }
            "https://login.microsoftonline.com/${encode(tenant)}/oauth2/v2.0/token"
        } else {
            provider.tokenEndpoint
        }
        if (!HostGuard.requireHttpsForKey(endpoint, refreshToken)) {
            return false to "${provider.displayName} 刷新端点安全校验失败，令牌未发送"
        }
        return try {
            val form = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("client_id", config.clientId.trim())
                .add("refresh_token", refreshToken)
                .build()
            val req = Request.Builder().url(endpoint).post(form).build()
            SharedHttp.client(connectSec = 15, readSec = 30, writeSec = 15, callSec = 45)
                .newCall(req).execute().use { resp ->
                    val raw = SharedHttp.limitedTruncate(resp, 128 * 1024)
                    val json = runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject()
                    if (!resp.isSuccessful) {
                        val msg = json.optString("error_description")
                            .ifBlank { json.optString("error") }
                            .ifBlank { "HTTP ${resp.code}" }
                        record.put("lastError", "刷新失败：${msg.take(120)}")
                            .put("refreshRetryAfterMs", System.currentTimeMillis() + 120_000L)
                        if (json.optString("error") in setOf("invalid_grant", "invalid_token")) {
                            record.remove("refreshTokenEnc")
                        }
                        saveRecord(ctx, provider, record)
                        return false to "${provider.displayName} 令牌刷新失败：${msg.take(180)}"
                    }
                    val newAccess = json.optString("access_token")
                    val newRefresh = json.optString("refresh_token").ifBlank { refreshToken }
                    val expires = json.optLong("expires_in", 3600L)
                    if (!saveTokens(ctx, provider, newAccess, newRefresh, expires, record.optString("accountEmail"))) {
                        return false to "${provider.displayName} 新令牌加密保存失败"
                    }
                    true to "${provider.displayName} 令牌已自动刷新"
                }
        } catch (e: Exception) {
            AppLog.swallowed("MailConnectorTokenRefresh", e)
            record.put("lastError", "刷新异常：${ErrorText.of(e, "网络异常").take(100)}")
                .put("refreshRetryAfterMs", System.currentTimeMillis() + 60_000L)
            saveRecord(ctx, provider, record)
            false to "${provider.displayName} 令牌刷新异常：${ErrorText.of(e, "网络异常")}"
        }
    }

    /**
     * Gmail 原生授权由 Google Play 服务维护授权会话。
     * 用户已授予权限且未撤销时，重复 authorize() 可静默返回新 Access Token；
     * 不需要用户手动刷新页面，也不要求把长期 Refresh Token 留在设备上。
     * 仅在邮件工具的后台执行线程调用，最多等待 35 秒；若 Google 要求交互，
     * 这里不擅自弹窗，交由连接器界面提供重新授权入口。
     */
    @Synchronized
    private fun refreshGmailAccessTokenSilently(ctx: Context, force: Boolean = false): Boolean {
        val record = loadRecord(ctx, Provider.GMAIL)
        val now = System.currentTimeMillis()
        val expiresAt = record.optLong("expiresAtMs", 0L)
        if (!force && expiresAt > now + PROACTIVE_REFRESH_SKEW_MS) return true
        val config = getConfig(ctx, Provider.GMAIL) ?: return false
        val scopes = config.scopes
            .filter { it.startsWith("https://www.googleapis.com/auth/gmail.") }
            .ifEmpty { listOf("https://www.googleapis.com/auth/gmail.readonly") }
            .map(::Scope)
        return try {
            val request = AuthorizationRequest.builder()
                .setRequestedScopes(scopes)
                .build()
            val result = Tasks.await(
                Identity.getAuthorizationClient(ctx.applicationContext).authorize(request),
                35L, TimeUnit.SECONDS
            )
            val token = result.accessToken.orEmpty().trim()
            if (result.hasResolution()) {
                record.put("silentRefreshError", "Google 授权需要用户交互，请在连接器中重新授权")
                saveRecord(ctx, Provider.GMAIL, record)
                return false
            }
            if (token.isBlank()) {
                record.put("silentRefreshError", "Google 静默授权没有返回访问令牌，需要重新授权")
                saveRecord(ctx, Provider.GMAIL, record)
                return false
            }
            saveTokens(
                ctx, Provider.GMAIL, accessToken = token,
                refreshToken = "", expiresInSec = 3600L,
                accountEmail = record.optString("accountEmail")
            )
        } catch (e: Exception) {
            val reason = "Google 静默续期暂时失败：${ErrorText.of(e, "网络异常").take(140)}"
            record.put("silentRefreshError", reason)
            saveRecord(ctx, Provider.GMAIL, record)
            AppLog.swallowed("GmailSilentAuthorization", e)
            false
        }
    }

    /**
     * Gmail API 明确返回 401 时，强制静默续期并重试原请求一次。
     * 仅在服务端明确拒绝旧令牌时重试；403/429/5xx/网络异常不重试。
     * 邮件发送请求也只会在收到明确 401（请求未获授权）后重放一次。
     */
    private fun executeGmailRequest(
        ctx: Context,
        token: String,
        request: Request
    ): okhttp3.Response {
        val client = SharedHttp.client(
            connectSec = 15, readSec = 30, writeSec = 20, callSec = 45
        )
        val first = client.newCall(request).execute()
        if (first.code != 401) return first

        // 若系统授权被撤销/需要交互，保留原始 401 供上层准确报错。
        if (!refreshGmailAccessTokenSilently(ctx, force = true)) return first
        val freshToken = loadRecord(ctx, Provider.GMAIL)
            .optString("accessTokenEnc").trim()
            .let { SecretStore.decrypt(it) }
            ?.takeIf { it.isNotBlank() }
            ?: return first

        first.close()
        val retryRequest = request.newBuilder()
            .header("Authorization", "Bearer $freshToken")
            .build()
        return client.newCall(retryRequest).execute()
    }

    private fun readValidAccessToken(ctx: Context, provider: Provider): String? {
        var st = status(ctx, provider)
        val proactiveGmailRefresh = provider == Provider.GMAIL &&
            st.expiresAtMs > 0L &&
            st.expiresAtMs <= System.currentTimeMillis() + PROACTIVE_REFRESH_SKEW_MS
        if (st.state == HealthState.EXPIRED || proactiveGmailRefresh) {
            val (refreshed, _) = refreshAccessToken(ctx, provider)
            val recovered = refreshed ||
                (provider == Provider.GMAIL && refreshGmailAccessTokenSilently(ctx))
            if (!recovered) return null
            st = status(ctx, provider)
        }
        if (st.state != HealthState.CONNECTED) return null
        val enc = loadRecord(ctx, provider).optString("accessTokenEnc").trim()
        if (enc.isBlank()) return null
        return SecretStore.decrypt(enc)?.takeIf { it.isNotBlank() }
    }

    private fun loadRecord(ctx: Context, provider: Provider): JSONObject {
        val arr = Ap1State.jsonArray(ctx, STORE_KEY)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("provider") == provider.id) return o
        }
        return JSONObject().put("provider", provider.id)
    }

    private fun saveRecord(ctx: Context, provider: Provider, record: JSONObject): Boolean {
        val arr = Ap1State.jsonArray(ctx, STORE_KEY)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("provider") != provider.id) out.put(o)
        }
        out.put(record)
        return runCatching { Ap1State.saveJsonArray(ctx, STORE_KEY, out) }
            .onFailure { AppLog.swallowed("MailConnectorFacade", it) }
            .getOrDefault(false)
    }
}
