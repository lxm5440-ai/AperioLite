package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.data.HostGuard
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject

/** GitHub OAuth App Device Flow. Uses public Client ID only; never embeds a client secret. */
internal object GithubOAuthDeviceFlow {
    private const val DEVICE_URL = "https://github.com/login/device/code"
    private const val TOKEN_URL = "https://github.com/login/oauth/access_token"
    private const val GRANT = "urn:ietf:params:oauth:grant-type:device_code"

    data class DeviceCode(
        val deviceCode: String,
        val userCode: String,
        val verificationUri: String,
        val expiresInSeconds: Int,
        val intervalSeconds: Int
    )

    sealed interface PollResult {
        data class Authorized(
            val accessToken: String,
            val scope: String,
            val refreshToken: String = "",
            val expiresInSeconds: Long = 0L,
            val refreshTokenExpiresInSeconds: Long = 0L
        ) : PollResult
        data object Pending : PollResult
        data class SlowDown(val nextIntervalSeconds: Int) : PollResult
        data object Expired : PollResult
        data object Denied : PollResult
        data class Failed(val message: String) : PollResult
    }

    internal fun isValidClientId(raw: String): Boolean =
        raw.trim().matches(Regex("[A-Za-z0-9_.-]{1,200}"))

    fun requestDeviceCode(clientId: String): Result<DeviceCode> {
        val id = clientId.trim()
        if (!isValidClientId(id)) {
            return Result.failure(IllegalArgumentException("GitHub OAuth Client ID 格式不正确"))
        }
        return runCatching {
            val raw = post(DEVICE_URL, FormBody.Builder()
                .add("client_id", id)
                .add("scope", "repo read:user user:email offline_access")
                .build())
            val json = JSONObject(raw)
            val device = json.optString("device_code")
            val user = json.optString("user_code")
            val uri = json.optString("verification_uri")
            require(device.isNotBlank() && device.length <= 2048 &&
                user.isNotBlank() && user.length <= 64 && uri.length <= 2048) {
                "GitHub 未返回有效的设备授权码"
            }
            require(uri.startsWith("https://github.com/") &&
                HostGuard.hostMatches(uri, "github.com")) {
                "GitHub 返回的授权地址未通过安全校验"
            }
            DeviceCode(
                device, user, uri,
                json.optInt("expires_in", 0).coerceIn(60, 1800),
                json.optInt("interval", 5).coerceIn(1, 30)
            )
        }
    }

    fun poll(
        clientId: String, deviceCode: String,
        currentIntervalSeconds: Int = 5
    ): PollResult {
        val id = clientId.trim()
        if (id.isBlank() || deviceCode.isBlank() ||
            deviceCode.length > 1024) return PollResult.Failed("设备授权参数无效")
        return try {
            val raw = post(TOKEN_URL, FormBody.Builder()
                .add("client_id", id)
                .add("device_code", deviceCode)
                .add("grant_type", GRANT)
                .build())
            parsePollResponse(raw, currentIntervalSeconds)
        } catch (e: Exception) {
            PollResult.Failed("GitHub 授权轮询失败：" +
                com.xlm.aperiolite.core.ErrorText.of(e, "网络异常").take(180))
        }
    }


    /** Refresh a rotating GitHub OAuth token. Device-flow refresh does not require a client secret. */
    fun refreshAccessToken(clientId: String, refreshToken: String): PollResult {
        val id = clientId.trim()
        val refresh = refreshToken.trim()
        if (!isValidClientId(id) || refresh.isBlank() || refresh.length > 4096)
            return PollResult.Failed("GitHub 刷新授权参数无效")
        return try {
            val raw = post(TOKEN_URL, FormBody.Builder()
                .add("client_id", id)
                .add("grant_type", "refresh_token")
                .add("refresh_token", refresh)
                .build())
            parsePollResponse(raw)
        } catch (e: Exception) {
            PollResult.Failed("GitHub 令牌刷新失败：" +
                com.xlm.aperiolite.core.ErrorText.of(e, "网络异常").take(180))
        }
    }

    internal fun parsePollResponse(
        raw: String, currentIntervalSeconds: Int = 5
    ): PollResult {
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: return PollResult.Failed("GitHub 授权响应格式无效")
        val token = json.optString("access_token")
        if (token.isNotBlank() && token.length <= 4096)
            return PollResult.Authorized(
                accessToken = token,
                scope = json.optString("scope").take(500),
                refreshToken = json.optString("refresh_token").takeIf { it.length <= 4096 }.orEmpty(),
                expiresInSeconds = json.optLong("expires_in", 0L).coerceIn(0L, 31_536_000L),
                refreshTokenExpiresInSeconds = json.optLong("refresh_token_expires_in", 0L)
                    .coerceIn(0L, 31_536_000L)
            )
        if (token.isNotBlank()) return PollResult.Failed("GitHub 返回的访问令牌长度异常")
        return when (json.optString("error")) {
            "authorization_pending" -> PollResult.Pending
            "slow_down" -> PollResult.SlowDown(
                (currentIntervalSeconds.coerceAtLeast(1) + 5).coerceAtMost(60))
            "expired_token" -> PollResult.Expired
            "access_denied" -> PollResult.Denied
            "incorrect_device_code" -> PollResult.Failed("设备授权码无效")
            "unsupported_grant_type" -> PollResult.Failed("OAuth App 未启用 Device Flow")
            else -> PollResult.Failed(
                json.optString("error_description").ifBlank {
                    json.optString("error").ifBlank { "GitHub 未返回访问令牌" }
                }.take(180))
        }
    }

    private fun post(url: String, body: okhttp3.RequestBody): String {
        if (!HostGuard.requireHttpsForKey(url, "github-oauth") ||
            !HostGuard.hostMatches(url, "github.com")) {
            throw SecurityException("GitHub OAuth 请求地址安全校验失败")
        }
        val request = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "AperioLite")
            .post(body).build()
        return SharedHttp.client(
            connectSec = 15, readSec = 20, writeSec = 15, callSec = 30
        ).newCall(request).execute().use { response ->
            val raw = SharedHttp.limitedTruncate(response, 64 * 1024)
            if (!response.isSuccessful) throw IllegalStateException(
                "GitHub OAuth HTTP ${response.code}")
            raw
        }
    }
}
