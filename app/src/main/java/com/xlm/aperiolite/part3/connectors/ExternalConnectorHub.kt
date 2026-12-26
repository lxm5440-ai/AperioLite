package com.xlm.aperiolite.part3.connectors

import java.net.InetAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CompletableFuture
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 外部服务连接器生态中心（第三部分 · 模块五）：
 * - 统一登记 Gmail / Outlook / Google Calendar / Microsoft Calendar / Google Drive /
 *   OneDrive / Dropbox / GitHub / Webhook / 通用 REST 10 类连接器；
 * - 复用并兼容现有 tools/MailConnectors.kt、GithubConnector.kt 与 bot/BotWebhookBridge.kt；
 * - 真实 OAuth PKCE 状态校验 + 过期提醒、HTTPS/SSRF 安全校验、CRLF 头注入拦截、
 *   Webhook HMAC-SHA256 验签。
 */
enum class ConnectorType(val displayName: String, val requiresOAuth: Boolean) {
    GMAIL("Gmail", true),
    OUTLOOK("Outlook", true),
    GOOGLE_CALENDAR("Google Calendar", true),
    MICROSOFT_CALENDAR("Microsoft Calendar", true),
    GOOGLE_DRIVE("Google Drive", true),
    ONEDRIVE("OneDrive", true),
    DROPBOX("Dropbox", true),
    GITHUB("GitHub", true),
    WEBHOOK("Webhook", false),
    GENERIC_REST("通用 REST API", false)
}

enum class ConnectorAuthState { DISCONNECTED, CONNECTED, EXPIRING_SOON, EXPIRED, ERROR }

data class ConnectedAccount(
    val accountId: String = UUID.randomUUID().toString(),
    val connector: ConnectorType,
    val accountLabel: String,
    val scopes: Set<String> = emptySet(),
    val baseUrl: String = "",
    val expiresAtMs: Long = 0L,
    val lastError: String = "",
    val connectedAtMs: Long = System.currentTimeMillis()
)

data class PendingOAuthSession(
    val state: String,
    val codeVerifier: String,
    val codeChallengeS256: String,
    val connector: ConnectorType,
    val createdAtMs: Long,
    val ttlMs: Long = 10 * 60 * 1000L
)

class ExternalConnectorHub(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val accounts = ConcurrentHashMap<String, ConnectedAccount>()
    private val pendingOAuth = ConcurrentHashMap<String, PendingOAuthSession>()

    companion object {
        private const val EXPIRING_SOON_WINDOW_MS = 24L * 60 * 60 * 1000L

        private const val MAX_PENDING_OAUTH_SESSIONS = 64

        internal fun isOAuthSessionExpired(
            createdAtMs: Long, ttlMs: Long, nowMs: Long
        ): Boolean = ttlMs <= 0L || nowMs < createdAtMs ||
            (nowMs - createdAtMs) >= ttlMs

        /** 校验外部请求 URL：强制 HTTPS，并阻断指向环回/内网/链路本地地址的 SSRF 风险（显式 allowLocal除外）。 */
        fun validateOutboundUrl(rawUrl: String, allowLocal: Boolean = false): Result<URI> {
            val uri = runCatching { URI(rawUrl.trim()) }
                .getOrElse { return Result.failure(IllegalArgumentException("URL 格式非法")) }
            val scheme = uri.scheme?.lowercase().orEmpty()
            val host = uri.host?.lowercase().orEmpty()
            if (host.isBlank()) return Result.failure(IllegalArgumentException("URL 缺少主机名"))
            if (scheme != "https" && !(allowLocal && scheme == "http")) {
                return Result.failure(SecurityException("外部连接器仅允许 HTTPS 协议: $scheme"))
            }
            if (!allowLocal && isObviouslyPrivateHost(host)) {
                return Result.failure(SecurityException("出于 SSRF 防护，禁止访问内网或环回主机: $host"))
            }
            return Result.success(uri)
        }

        /**
         * DNS-backed SSRF validation. Name resolution is deliberately performed only
         * on the CompletableFuture worker, never on the caller/UI thread. Call this
         * immediately before opening an outbound connection and use the returned URI.
         */
        fun validateOutboundUrlAsync(
            rawUrl: String,
            allowLocal: Boolean = false
        ): CompletableFuture<Result<URI>> {
            val parsed = validateOutboundUrl(rawUrl, allowLocal)
            if (parsed.isFailure || allowLocal) return CompletableFuture.completedFuture(parsed)
            return CompletableFuture.supplyAsync {
                val uri = parsed.getOrThrow()
                val host = uri.host
                val privateAddress = runCatching {
                    InetAddress.getAllByName(host).any { addr ->
                        addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                            addr.isSiteLocalAddress || addr.isAnyLocalAddress
                    }
                }.getOrElse { true } // DNS failure is fail-closed.
                if (privateAddress) {
                    Result.failure(SecurityException("出于 SSRF 防护，DNS 解析指向内网、环回或不可达主机: $host"))
                } else {
                    Result.success(uri)
                }
            }
        }

        private fun isObviouslyPrivateHost(host: String): Boolean {
            val normalized = host.removePrefix("[").removeSuffix("]").lowercase()
            if (normalized == "localhost" || normalized.endsWith(".localhost") ||
                normalized.endsWith(".local") || normalized == "0.0.0.0" ||
                normalized == "::1" || normalized == "::" ||
                normalized.startsWith("fc") || normalized.startsWith("fd") ||
                normalized.startsWith("fe80:")
            ) return true
            val octets = normalized.split('.')
            if (octets.size != 4 || octets.any { it.isEmpty() || it.any { ch -> !ch.isDigit() } }) {
                // IPv6 literals are checked by the async DNS/IP validator.
                return false
            }
            val ip = octets.map { it.toIntOrNull() ?: return true }
            if (ip.any { it !in 0..255 }) return true
            return ip[0] == 10 ||
                ip[0] == 127 ||
                (ip[0] == 169 && ip[1] == 254) ||
                (ip[0] == 172 && ip[1] in 16..31) ||
                (ip[0] == 192 && ip[1] == 168) ||
                (ip[0] == 100 && ip[1] in 64..127) ||
                ip[0] >= 224
        }

        /** 清洗 HTTP 请求头，阻断 CRLF 注入风险。 */
        fun sanitizeHeaders(rawHeaders: Map<String, String>): Result<Map<String, String>> {
            val out = LinkedHashMap<String, String>()
            for ((k, v) in rawHeaders) {
                if (k.contains('\r') || k.contains('\n') || v.contains('\r') || v.contains('\n')) {
                    return Result.failure(SecurityException("检测到非法 CRLF 请求头注入: $k"))
                }
                val ck = k.trim()
                if (ck.isNotEmpty()) out[ck] = v.trim()
            }
            return Result.success(out)
        }

        /** 校验 Webhook HMAC-SHA256 签名（恒定时间比对）。 */
        fun verifyWebhookSignature(secret: String, body: String, providedHexSignature: String): Boolean {
            if (secret.isBlank() || providedHexSignature.isBlank()) return false
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
            val expectedHex = mac.doFinal(body.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val normalized = providedHexSignature.trim().removePrefix("sha256=").lowercase()
            return MessageDigest.isEqual(
                expectedHex.toByteArray(StandardCharsets.UTF_8),
                normalized.toByteArray(StandardCharsets.UTF_8)
            )
        }
    }

    /** 发起 OAuth 2.0 PKCE 授权会话（生成加密随机 state 与 S256 challenge）。 */
    fun startOAuthSession(connector: ConnectorType): PendingOAuthSession {
        val now = clockMs()
        // Abandoned login attempts must not accumulate indefinitely in memory.
        pendingOAuth.values.filter {
            isOAuthSessionExpired(it.createdAtMs, it.ttlMs, now)
        }.forEach { pendingOAuth.remove(it.state, it) }
        while (pendingOAuth.size >= MAX_PENDING_OAUTH_SESSIONS) {
            val oldest = pendingOAuth.values.minByOrNull { it.createdAtMs } ?: break
            pendingOAuth.remove(oldest.state, oldest)
        }
        val rng = SecureRandom()
        val stateBytes = ByteArray(16).also { rng.nextBytes(it) }
        val verifierBytes = ByteArray(32).also { rng.nextBytes(it) }
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val state = encoder.encodeToString(stateBytes)
        val verifier = encoder.encodeToString(verifierBytes)
        val challenge = encoder.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.US_ASCII))
        )
        val session = PendingOAuthSession(state, verifier, challenge, connector, now)
        pendingOAuth[state] = session
        return session
    }

    /** 完成 OAuth 回调校验：先消费并移除 state（防重放），再校验 TTL。 */
    fun consumeOAuthState(state: String): Result<PendingOAuthSession> {
        val session = pendingOAuth.remove(state)
            ?: return Result.failure(SecurityException("OAuth state 无效或已被使用"))
        if (isOAuthSessionExpired(session.createdAtMs, session.ttlMs, clockMs())) {
            return Result.failure(SecurityException("OAuth 授权会话已过期，请重新发起"))
        }
        return Result.success(session)
    }

    fun bindAccount(account: ConnectedAccount): Result<ConnectedAccount> {
        if (account.baseUrl.isNotBlank()) {
            return Result.failure(
                IllegalStateException("带外部 URL 的账号必须使用 bindAccountAsync 完成后台 DNS/SSRF 校验")
            )
        }
        accounts[account.accountId] = account
        return Result.success(account)
    }

    /** DNS-resolved validation variant for UI and network workflows; never blocks the caller. */
    fun bindAccountAsync(account: ConnectedAccount): CompletableFuture<Result<ConnectedAccount>> {
        if (account.baseUrl.isBlank()) {
            return CompletableFuture.completedFuture(bindAccount(account))
        }
        return validateOutboundUrlAsync(account.baseUrl).thenApply { validation ->
            validation.fold(
                onSuccess = {
                    accounts[account.accountId] = account
                    Result.success(account)
                },
                onFailure = { Result.failure(it) }
            )
        }
    }

    fun unbindAccount(accountId: String): Boolean =
        accounts.remove(accountId) != null

    fun listAccounts(connector: ConnectorType? = null): List<ConnectedAccount> =
        accounts.values.filter { connector == null || it.connector == connector }
            .sortedByDescending { it.connectedAtMs }

    fun getAuthState(account: ConnectedAccount, nowMs: Long = clockMs()): ConnectorAuthState {
        if (account.lastError.isNotBlank()) return ConnectorAuthState.ERROR
        if (account.expiresAtMs <= 0L) return ConnectorAuthState.CONNECTED
        return when {
            nowMs >= account.expiresAtMs -> ConnectorAuthState.EXPIRED
            (account.expiresAtMs - nowMs) <= EXPIRING_SOON_WINDOW_MS -> ConnectorAuthState.EXPIRING_SOON
            else -> ConnectorAuthState.CONNECTED
        }
    }

    /** 返回所有已过期或 24 小时内即将过期的账号，用于发起提醒。 */
    fun findExpiringOrExpiredAccounts(nowMs: Long = clockMs()): List<Pair<ConnectedAccount, ConnectorAuthState>> =
        accounts.values.mapNotNull { acc ->
            val st = getAuthState(acc, nowMs)
            if (st == ConnectorAuthState.EXPIRED || st == ConnectorAuthState.EXPIRING_SOON) acc to st else null
        }

    fun supportedConnectors(): List<ConnectorType> = ConnectorType.values().toList()
}
