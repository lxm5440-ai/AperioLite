package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.data.SecretStore
import com.xlm.aperiolite.BuildConfig
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.core.AppLog
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** GitHub connector actions. Credentials are read from the encrypted account vault only. */
internal object GithubConnector {
    private const val API = "https://api.github.com/"
    private val repoPattern = Regex(
        "(?<![A-Za-z0-9_.-])([A-Za-z0-9_.-]{1,100})/([A-Za-z0-9_.-]{1,100})(?![A-Za-z0-9_.-])"
    )

    data class IssueInput(val owner: String, val repo: String,
        val title: String, val body: String)

    data class ConnectionStatus(
        val ok: Boolean,
        val login: String = "",
        val displayName: String = "",
        val tokenType: String = "",
        val scopes: List<String> = emptyList(),
        val rateLimitRemaining: Int? = null,
        val rateLimitTotal: Int? = null,
        val error: String = "",
        val checkedAtMs: Long = System.currentTimeMillis()
    )

    /** GET 请求最多重试两次；仅重试网络瞬断、429 与 5xx，不重放任何写操作。 */
    private fun executeGetWithRetry(request: Request): Response {
        var lastError: IOException? = null
        repeat(3) { attempt ->
            try {
                val response = SharedHttp.client(
                    connectSec = 12, readSec = 25, writeSec = 15, callSec = 35
                ).newCall(request).execute()
                val retryable = response.code == 429 || response.code in 500..599
                if (!retryable || attempt == 2) return response
                val retryAfter = response.header("Retry-After")?.toLongOrNull()
                    ?.coerceIn(1L, 3L) ?: (attempt + 1L)
                response.close()
                Thread.sleep(retryAfter * 1000L)
            } catch (e: IOException) {
                lastError = e
                if (attempt == 2) throw e
                Thread.sleep((attempt + 1L) * 350L)
            }
        }
        throw lastError ?: IOException("GitHub GET 请求失败")
    }

    /** 校验并更新 GitHub 账号与访问令牌（令牌仅经 Store 加密保存）。 */
    fun updateCredential(
        ctx: Context,
        username: String,
        token: String,
        refreshToken: String = "",
        expiresInSeconds: Long = 0L,
        refreshTokenExpiresInSeconds: Long = 0L
    ): Pair<Boolean, String> {
        val cleanUser = username.trim()
        val cleanToken = token.trim()
        if (cleanUser.isEmpty()) return false to "请先填写 GitHub 用户名"
        if ("@" in cleanUser) return false to "请填 GitHub 用户名，不是邮箱"
        if (!cleanUser.matches(Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?"))) {
            return false to "GitHub 用户名格式不正确"
        }
        val store = Store(ctx)
        if (cleanToken.isEmpty() && !store.accountConfigured("github")) {
            return false to "请先填写访问令牌"
        }
        val saved = store.saveAccount("github", cleanUser, "", cleanToken.takeIf { it.isNotEmpty() })
        if (!saved) return false to "账号格式校验失败，未保存"
        if (cleanToken.isNotEmpty() && store.accountSecret("github") != cleanToken) {
            return false to "令牌加密保存失败，请稍后重试"
        }
        // 用户未输入新 token 时只更新用户名，不清除现有 OAuth 自动续期凭据。
        if (cleanToken.isNotEmpty() || refreshToken.isNotBlank()) {
            val encryptedRefresh = if (refreshToken.isNotBlank())
                SecretStore.encrypt(refreshToken.trim())?.takeIf { it.isNotBlank() }
                    ?: return false to "GitHub Refresh Token 加密保存失败"
            else ""
            val expiry = if (encryptedRefresh.isNotBlank() && expiresInSeconds > 0L)
                (System.currentTimeMillis() + expiresInSeconds * 1000L).toString() else ""
            val refreshExpiry = if (encryptedRefresh.isNotBlank() && refreshTokenExpiresInSeconds > 0L)
                (System.currentTimeMillis() + refreshTokenExpiresInSeconds * 1000L).toString() else ""
            if (!Store.putStringSync(ctx, "github_oauth_refresh_token_enc", encryptedRefresh) ||
                !Store.putStringSync(ctx, "github_oauth_access_expires_at", expiry) ||
                !Store.putStringSync(ctx, "github_oauth_refresh_expires_at", refreshExpiry)) {
                return false to "GitHub 令牌已保存，但自动续期信息保存失败，请重新连接"
            }
            Store.putStringSync(ctx, "github_oauth_refresh_retry_after", "")
        }
        return true to "GitHub 凭据已加密保存"
    }

    /** 断开 GitHub 连接并清除本地加密凭据。 */
    fun disconnect(ctx: Context): Boolean {
        return runCatching {
            Store(ctx).clearAccount("github")
            Store.putStringSync(ctx, "github_oauth_refresh_token_enc", "")
            Store.putStringSync(ctx, "github_oauth_access_expires_at", "")
            Store.putStringSync(ctx, "github_oauth_refresh_expires_at", "")
            Store.putStringSync(ctx, "github_oauth_refresh_retry_after", "")
            true
        }.onFailure { AppLog.swallowed("GithubConnector", it) }.getOrDefault(false)
    }

    /** 真实调用 GitHub /user 验证连接状态、令牌类型、权限范围及剩余额度。 */
    fun verifyConnection(
        ctx: Context,
        tokenOverride: String? = null,
        allowRefreshOnUnauthorized: Boolean = true
    ): ConnectionStatus {
        val tk = tokenOverride?.trim().takeUnless { it.isNullOrBlank() } ?: token(ctx)
        if (tk.isBlank()) {
            return ConnectionStatus(ok = false, error = "未配置 GitHub 访问令牌")
        }
        val url = API + "user"
        if (!HostGuard.requireHttpsForKey(url, tk) || !HostGuard.hostMatches(url, "api.github.com")) {
            return ConnectionStatus(ok = false, error = "GitHub 请求地址安全校验失败")
        }
        return try {
            val req = Request.Builder().url(url)
                .header("User-Agent", "AperioLite")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("Authorization", "Bearer $tk")
                .get().build()
            var response = executeGetWithRetry(req)
            if (response.code == 401 && allowRefreshOnUnauthorized && tokenOverride == null) {
                response.close()
                val refreshConfigured = Store.liteString(
                    ctx, "github_oauth_refresh_token_enc", ""
                ).orEmpty().isNotBlank()
                if (!refreshConfigured) {
                    return ConnectionStatus(
                        ok = false,
                        error = "GitHub 令牌已失效。当前凭据没有 OAuth Refresh Token（例如 PAT），无法自动续期；请更换令牌或改用 OAuth Device Flow。"
                    )
                }
                // A server-rejected OAuth access token may be invalidated before
                // its local expiry timestamp. Force one refresh attempt, then retry
                // this read-only identity request once with the rotated token.
                val refreshedToken = refreshOAuthTokenIfNeeded(ctx, tk, force = true)
                if (refreshedToken.isBlank() || refreshedToken == tk) {
                    return ConnectionStatus(
                        ok = false,
                        error = "GitHub OAuth 令牌已失效，后台自动续期未能恢复；请重新授权"
                    )
                }
                val retryRequest = req.newBuilder()
                    .header("Authorization", "Bearer $refreshedToken")
                    .build()
                response = executeGetWithRetry(retryRequest)
            }
            response.use { resp ->
                    val raw = SharedHttp.limitedTruncate(resp, 128 * 1024)
                    val remain = resp.header("X-RateLimit-Remaining")?.toIntOrNull()
                    val total = resp.header("X-RateLimit-Limit")?.toIntOrNull()
                    val scopeHeader = resp.header("X-OAuth-Scopes").orEmpty()
                    val scopes = scopeHeader.split(',').map { it.trim() }.filter { it.isNotBlank() }
                    val tokenType = when {
                        tk.startsWith("github_pat_") -> "Fine-grained PAT"
                        tk.startsWith("ghp_") -> "Classic PAT"
                        scopes.isNotEmpty() -> "OAuth / Classic"
                        else -> "Token"
                    }
                    if (!resp.isSuccessful) {
                        val msg = runCatching { JSONObject(raw).optString("message") }
                            .getOrDefault("").take(160)
                        val reason = when (resp.code) {
                            401 -> "令牌无效或已过期"
                            403 -> "拒绝访问或触发额度限制"
                            else -> "HTTP ${resp.code}"
                        }
                        return ConnectionStatus(
                            ok = false,
                            tokenType = tokenType,
                            scopes = scopes,
                            rateLimitRemaining = remain,
                            rateLimitTotal = total,
                            error = if (msg.isBlank()) reason else "$reason：$msg"
                        )
                    }
                    val o = JSONObject(raw)
                    ConnectionStatus(
                        ok = true,
                        login = o.optString("login"),
                        displayName = o.optString("name"),
                        tokenType = tokenType,
                        scopes = scopes,
                        rateLimitRemaining = remain,
                        rateLimitTotal = total
                    )
                }
        } catch (e: Exception) {
            ConnectionStatus(
                ok = false,
                error = "连接失败：${com.xlm.aperiolite.core.ErrorText.of(e, "网络异常")}"
            )
        }
    }

    /** 检查当前令牌的可用权限与仓库访问能力。 */
    fun checkPermissions(ctx: Context): ConnectionStatus {
        val status = verifyConnection(ctx)
        if (!status.ok) return status
        if (status.scopes.isNotEmpty()) return status
        val repoCheck = request(ctx, "GET", "user/repos?per_page=1")
        val derived = buildList {
            if (repoCheck.ok) add("repositories:read")
        }
        return status.copy(scopes = derived)
    }

    fun parseRepository(text: String): Pair<String, String>? {
        val raw = text.trim()
        if (raw.startsWith("{")) {
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            val combined = obj?.optString("repository").orEmpty()
                .ifBlank { obj?.optString("repo").orEmpty() }
            val owner = obj?.optString("owner").orEmpty()
            if (combined.contains("/")) {
                val parts = combined.trim('/').split('/')
                if (parts.size == 2) return cleanRepo(parts[0], parts[1])
            }
            if (owner.isNotBlank() && combined.isNotBlank())
                return cleanRepo(owner, combined)
        }
        val normalized = raw
            .replace(Regex("(?i)https?://(?:www\\.)?github\\.com/"), "")
            .replace(Regex("(?i)^www\\.github\\.com/"), "")
            .replace(Regex("(?i)^github\\.com/"), "")
        val match = repoPattern.find(normalized) ?: return null
        return cleanRepo(match.groupValues[1], match.groupValues[2])
    }

    private fun cleanRepo(owner: String, repo: String): Pair<String, String>? {
        val o = owner.trim()
        val r = repo.trim().removeSuffix(".git")
        if (o.isEmpty() || r.isEmpty()) return null
        if (o.any { !(it.isLetterOrDigit() || it in "-_.") } ||
            r.any { !(it.isLetterOrDigit() || it in "-_.") }) return null
        return o to r
    }

    fun parseIssueInput(text: String): IssueInput? {
        val raw = text.trim()
        if (raw.startsWith("{")) {
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val repoValue = obj.optString("repository").ifBlank {
                obj.optString("repo")
            }
            val pair = parseRepository(JSONObject().put("repository", repoValue)
                .put("owner", obj.optString("owner")).toString()) ?: return null
            val title = obj.optString("title").trim().take(200)
            if (title.isBlank()) return null
            return IssueInput(pair.first, pair.second, title,
                obj.optString("body").take(20_000))
        }
        fun field(vararg names: String): String {
            for (name in names) {
                val m = Regex("(?im)^\\s*" + Regex.escape(name) +
                    "\\s*[:：]\\s*(.*)$").find(raw)
                if (m != null) return m.groupValues[1].trim()
            }
            return ""
        }
        val pair = parseRepository(field("仓库", "repository", "repo")
            .ifBlank { raw }) ?: return null
        val title = field("标题", "title").take(200)
        if (title.isBlank()) return null
        val body = field("内容", "正文", "body").take(20_000)
        return IssueInput(pair.first, pair.second, title, body)
    }

    private fun token(ctx: Context): String {
        val current = Store(ctx).accountSecret("github").trim()
        if (current.isBlank()) return ""
        val expiresAt = Store.liteString(ctx, "github_oauth_access_expires_at", "")
            ?.toLongOrNull() ?: 0L
        // PAT / 旧版不带过期时间的 OAuth 凭据不触碰；新 OAuth token 提前 30 分钟续期。
        if (expiresAt <= 0L || expiresAt > System.currentTimeMillis() + 30L * 60L * 1000L)
            return current
        return refreshOAuthTokenIfNeeded(ctx, current).ifBlank { current }
    }

    @Synchronized
    private fun refreshOAuthTokenIfNeeded(
        ctx: Context,
        currentToken: String,
        force: Boolean = false
    ): String {
        val expiresAt = Store.liteString(ctx, "github_oauth_access_expires_at", "")
            ?.toLongOrNull() ?: return currentToken
        if (!force && expiresAt > System.currentTimeMillis() + 30L * 60L * 1000L) return currentToken
        val retryAfter = Store.liteString(ctx, "github_oauth_refresh_retry_after", "")
            ?.toLongOrNull() ?: 0L
        if (retryAfter > System.currentTimeMillis()) return currentToken
        val clientId = Store.liteString(ctx, "github_oauth_client_id", "").orEmpty()
            .ifBlank { BuildConfig.GITHUB_OAUTH_CLIENT_ID.trim() }
        val refreshEnc = Store.liteString(ctx, "github_oauth_refresh_token_enc", "").orEmpty()
        val refreshExpiry = Store.liteString(ctx, "github_oauth_refresh_expires_at", "")
            ?.toLongOrNull() ?: 0L
        val refresh = SecretStore.decrypt(refreshEnc)?.takeIf { it.isNotBlank() }
        if (clientId.isBlank() || refresh == null ||
            (refreshExpiry > 0L && refreshExpiry <= System.currentTimeMillis())) return currentToken
        return when (val result = GithubOAuthDeviceFlow.refreshAccessToken(clientId, refresh)) {
            is GithubOAuthDeviceFlow.PollResult.Authorized -> {
                // GitHub refresh tokens rotate: persist the replacement before further network calls.
                val nextRefresh = result.refreshToken.ifBlank { refresh }
                val encrypted = SecretStore.encrypt(nextRefresh)?.takeIf { it.isNotBlank() }
                if (encrypted == null || !Store.putStringSync(ctx,
                        "github_oauth_refresh_token_enc", encrypted)) {
                    AppLog.swallowed("GithubOAuthRefresh", IllegalStateException(
                        "Rotated GitHub refresh token could not be persisted"))
                    return currentToken
                }
                val checked = verifyConnection(
                    ctx, result.accessToken, allowRefreshOnUnauthorized = false
                )
                if (!checked.ok || checked.login.isBlank()) {
                    Store.putStringSync(ctx, "github_oauth_refresh_retry_after",
                        (System.currentTimeMillis() + 60_000L).toString())
                    return currentToken
                }
                val saved = updateCredential(ctx, checked.login, result.accessToken,
                    nextRefresh, result.expiresInSeconds, result.refreshTokenExpiresInSeconds)
                if (saved.first) {
                    Store.putStringSync(ctx, "github_oauth_refresh_retry_after", "")
                    result.accessToken
                } else {
                    AppLog.swallowed("GithubOAuthRefresh", IllegalStateException(saved.second))
                    currentToken
                }
            }
            else -> {
                Store.putStringSync(ctx, "github_oauth_refresh_retry_after",
                    (System.currentTimeMillis() + 60_000L).toString())
                AppLog.swallowed("GithubOAuthRefresh", IllegalStateException(
                    (result as? GithubOAuthDeviceFlow.PollResult.Failed)?.message
                        ?: "GitHub refresh token expired or unavailable"))
                currentToken
            }
        }
    }

    /** Shared token accessor so every GitHub tool path uses the same rotation logic. */
    internal fun currentAccessToken(ctx: Context): String = token(ctx)

    private fun request(ctx: Context, method: String, path: String,
        body: JSONObject? = null): ToolResult {
        val token = token(ctx)
        val cleanPath = path.trimStart('/')
        // 公开仓库 GET 不依赖个人令牌；账号信息、仓库私有列表和写操作仍需授权。
        val publicRead = method == "GET" && cleanPath.startsWith("repos/")
        if (token.isBlank() && !publicRead) return ToolResult(false,
            "GitHub 账号尚未连接：此操作需要账号授权；公开仓库只读查询无需令牌。")
        val url = API + cleanPath
        if (!HostGuard.isHttpsUrl(url) || !HostGuard.hostMatches(url, "api.github.com") ||
            (token.isNotBlank() && !HostGuard.requireHttpsForKey(url, token)))
            return ToolResult(false, "GitHub 请求地址安全校验失败，未发送令牌。")
        return try {
            fun buildRequest(auth: String): Request {
                val builder = Request.Builder().url(url)
                    .header("User-Agent", "AperioLite")
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                if (auth.isNotBlank()) builder.header("Authorization", "Bearer $auth")
                when (method) {
                    "GET" -> builder.get()
                    "POST" -> builder.post((body ?: JSONObject()).toString()
                        .toRequestBody("application/json; charset=utf-8".toMediaType()))
                }
                return builder.build()
            }
            if (method !in setOf("GET", "POST"))
                return ToolResult(false, "不支持的 GitHub 操作，未发送请求。")
            var response = if (method == "GET") executeGetWithRetry(buildRequest(token))
                else SharedHttp.client(connectSec = 15, readSec = 30, writeSec = 30, callSec = 45)
                    .newCall(buildRequest(token)).execute()
            // 401 表示保存的令牌失效。公开 GET 立即匿名回退一次，不循环重试；
            // 私有资源和任何写操作绝不匿名重放。
            if (response.code == 401 && token.isNotBlank() && publicRead) {
                response.close()
                response = executeGetWithRetry(buildRequest(""))
            }
            response.use { current ->
                val raw = SharedHttp.limitedTruncate(current, 256 * 1024)
                if (!current.isSuccessful) {
                    val message = runCatching {
                        JSONObject(raw).optString("message")
                    }.getOrDefault("").take(180)
                    val reason = when (current.code) {
                        401 -> "GitHub 令牌无效或已过期；公开匿名回退也未成功，请重新连接账号"
                        403 -> "GitHub 拒绝访问或触发额度限制（请检查令牌权限/额度）"
                        404 -> "仓库或资源不存在，或令牌没有相应权限"
                        422 -> "GitHub 不接受这些参数，可能是标题重复或内容格式不正确"
                        in 500..599 -> "GitHub 服务暂时异常"
                        else -> "GitHub 返回 HTTP ${current.code}"
                    }
                    ToolResult(false, reason +
                        if (message.isBlank()) "；操作未完成。" else "：$message；操作未完成。")
                } else ToolResult(true, raw)
            }
        } catch (e: Exception) {
            ToolResult(false, "GitHub 连接失败：${com.xlm.aperiolite.core.ErrorText.of(e, "网络或服务异常")}；未确认操作完成。")
        }
    }

    fun listRepositories(ctx: Context): ToolResult {
        val result = request(ctx, "GET",
            "user/repos?sort=updated&per_page=30&visibility=all")
        if (!result.ok) return result
        return try {
            val array = JSONArray(result.text)
            if (array.length() == 0) return ToolResult(true,
                "GitHub 账号可访问的仓库列表为空。")
            val lines = (0 until array.length()).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("full_name")
                if (name.isBlank()) return@mapNotNull null
                val visibility = if (o.optBoolean("private")) "私有" else "公开"
                val branch = o.optString("default_branch")
                "• $name（$visibility）" +
                    if (branch.isBlank()) "" else "，默认分支 $branch"
            }
            ToolResult(true, "GitHub 仓库（最近更新，最多30个）：\n" +
                lines.joinToString("\n"))
        } catch (e: Exception) {
            AppLog.swallowed("GithubConnector", e)
            ToolResult(false, "GitHub 仓库响应格式无法识别，未能列出仓库。")
        }
    }

    fun listIssues(ctx: Context, text: String): ToolResult {
        val pair = parseRepository(text) ?: return ToolResult(false,
            "没识别出仓库。请提供 owner/repo，例如：列出 GitHub 问题 openai/whisper")
        val (owner, repo) = pair
        val result = request(ctx, "GET",
            "repos/$owner/$repo/issues?state=open&per_page=30")
        if (!result.ok) return result
        return try {
            val array = JSONArray(result.text)
            val lines = (0 until array.length()).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                // GitHub 的 issue 列表也会包含 PR，明确标记并过滤掉。
                if (o.has("pull_request")) return@mapNotNull null
                "#${o.optInt("number")} ${o.optString("title").take(160)}"
            }
            ToolResult(true, if (lines.isEmpty())
                "$owner/$repo 没有未关闭的问题。"
            else "$owner/$repo 未关闭问题：\n" + lines.joinToString("\n"))
        } catch (e: Exception) {
            AppLog.swallowed("GithubConnector", e)
            ToolResult(false, "GitHub 问题列表响应格式无法识别。")
        }
    }

    fun listPullRequests(ctx: Context, text: String): ToolResult {
        val pair = parseRepository(text) ?: return ToolResult(false,
            "没识别出仓库。请提供 owner/repo，例如：列出 GitHub PR openai/whisper")
        val (owner, repo) = pair
        val result = request(ctx, "GET",
            "repos/$owner/$repo/pulls?state=open&per_page=30")
        if (!result.ok) return result
        return try {
            val array = JSONArray(result.text)
            val lines = (0 until array.length()).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                val number = o.optInt("number")
                val title = o.optString("title").take(140)
                if (number <= 0 || title.isBlank()) return@mapNotNull null
                val head = o.optJSONObject("head")?.optString("ref").orEmpty()
                val base = o.optJSONObject("base")?.optString("ref").orEmpty()
                val draft = if (o.optBoolean("draft")) "（草稿）" else ""
                "#$number $title$draft" +
                    if (head.isBlank() || base.isBlank()) "" else " [$head → $base]"
            }
            ToolResult(true, if (lines.isEmpty())
                "$owner/$repo 没有未关闭的 Pull Request。"
            else "$owner/$repo 未关闭 Pull Request（最多30个）：\n" +
                lines.joinToString("\n"))
        } catch (e: Exception) {
            AppLog.swallowed("GithubConnector", e)
            ToolResult(false, "GitHub Pull Request 列表响应格式无法识别。")
        }
    }

    /** 列出仓库指定分支/目录的文件树（支持私有仓库，经加密令牌鉴权）。 */
    fun listContents(ctx: Context, owner: String, repo: String, path: String = "", ref: String = ""): ToolResult {
        val cleanPath = path.trim('/')
        val encodedPath = if (cleanPath.isEmpty()) "" else "/" + cleanPath.split('/').joinToString("/") {
            java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
        val query = if (ref.isBlank()) "" else "?ref=" + java.net.URLEncoder.encode(ref.trim(), "UTF-8").replace("+", "%20")
        val result = request(ctx, "GET", "repos/$owner/$repo/contents$encodedPath$query")
        if (!result.ok) return result
        return try {
            val trimmed = result.text.trim()
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                if (arr.length() == 0) return ToolResult(true, "$owner/$repo/$cleanPath 为空目录。")
                val lines = (0 until minOf(arr.length(), 40)).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val kind = if (o.optString("type") == "dir") "[目录]" else "[文件]"
                    val sz = if (o.optString("type") == "file") " (${o.optLong("size", 0L)} B)" else ""
                    "$kind ${o.optString("name")}$sz"
                }
                ToolResult(true, "$owner/$repo${if (cleanPath.isEmpty()) "" else "/$cleanPath"}（共 ${arr.length()} 项）：\n" +
                    lines.joinToString("\n"))
            } else {
                val o = JSONObject(trimmed)
                ToolResult(true, "[文件] ${o.optString("path")}（${o.optLong("size", 0L)} B）\n${o.optString("html_url")}")
            }
        } catch (e: Exception) {
            AppLog.swallowed("GithubConnector", e)
            ToolResult(false, "GitHub 目录响应格式无法识别。")
        }
    }

    /** 查询仓库最近 GitHub Actions 运行记录（支持私有仓库，经加密令牌鉴权）。 */
    fun listWorkflowRuns(ctx: Context, owner: String, repo: String, perPage: Int = 8): ToolResult {
        val result = request(ctx, "GET", "repos/$owner/$repo/actions/runs?per_page=${perPage.coerceIn(1, 20)}")
        if (!result.ok) return result
        return try {
            val runs = JSONObject(result.text).optJSONArray("workflow_runs") ?: JSONArray()
            if (runs.length() == 0) return ToolResult(true, "$owner/$repo 暂无 Actions 运行记录。")
            val lines = (0 until runs.length()).mapNotNull { i ->
                val r = runs.optJSONObject(i) ?: return@mapNotNull null
                val concl = r.optString("conclusion")
                val status = r.optString("status")
                val badge = when {
                    concl == "success" -> "✓ 成功"
                    concl == "failure" -> "✗ 失败"
                    concl == "cancelled" -> "○ 已取消"
                    else -> concl.ifBlank { status }.ifBlank { "未知" }
                }
                "• ${r.optString("name").ifBlank { "Workflow" }} [$badge] · run #${r.optLong("id")} · ${r.optString("head_branch")}@${r.optString("head_sha").take(7)}\n  ${r.optString("html_url")}"
            }
            ToolResult(true, "$owner/$repo 最近 Actions 记录：\n" + lines.joinToString("\n"))
        } catch (e: Exception) {
            AppLog.swallowed("GithubConnector", e)
            ToolResult(false, "GitHub Actions 响应格式无法识别。")
        }
    }

    /** 下载并解压指定 GitHub Actions 运行的失败日志尾部（runId<=0 时自动找最近一次失败构建）。 */
    fun getWorkflowRunFailureLog(ctx: Context, owner: String, repo: String, runId: Long = 0L): ToolResult {
        val tk = token(ctx)
        val targetRunId = if (runId > 0L) runId else {
            // 默认只判断最新一次运行，避免最新构建仍在跑时误抓更早的失败记录。
            val runsRes = request(ctx, "GET", "repos/$owner/$repo/actions/runs?per_page=5")
            if (!runsRes.ok) return runsRes
            val arr = runCatching { JSONObject(runsRes.text).optJSONArray("workflow_runs") }.getOrNull()
            val latest = arr?.optJSONObject(0)
                ?: return ToolResult(true, "$owner/$repo 暂无 Actions 构建记录。")
            val latestId = latest.optLong("id", 0L)
            val latestStatus = latest.optString("status")
            val latestConclusion = latest.optString("conclusion")
            val html = latest.optString("html_url")
            if (latestStatus == "queued" || latestStatus == "in_progress")
                return ToolResult(true, "最新构建 #$latestId 仍在${if (latestStatus == "queued") "排队" else "运行"}，目前没有失败日志。\n$html")
            if (latestConclusion != "failure")
                return ToolResult(true, "最新构建 #$latestId 状态为${latestConclusion.ifBlank { latestStatus }}，不是失败构建；未改查更旧的失败记录。\n$html")
            latestId
        }
        if (targetRunId <= 0L) return ToolResult(false, "未找到有效的 Actions run_id。")
        val url = "${API}repos/$owner/$repo/actions/runs/$targetRunId/logs"
        if (!HostGuard.isHttpsUrl(url) || !HostGuard.hostMatches(url, "api.github.com") ||
            (tk.isNotBlank() && !HostGuard.requireHttpsForKey(url, tk))) {
            return ToolResult(false, "GitHub 日志地址安全校验失败。")
        }
        return try {
            fun logRequest(auth: String): Request {
                val builder = Request.Builder().url(url)
                    .header("User-Agent", "AperioLite")
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                if (auth.isNotBlank()) builder.header("Authorization", "Bearer $auth")
                return builder.get().build()
            }
            var logResponse = SharedHttp.client(connectSec = 15, readSec = 35, writeSec = 15, callSec = 50)
                .newCall(logRequest(tk)).execute()
            if (logResponse.code == 401 && tk.isNotBlank()) {
                logResponse.close()
                logResponse = SharedHttp.client(connectSec = 15, readSec = 35, writeSec = 15, callSec = 50)
                    .newCall(logRequest("")).execute()
            }
            logResponse.use { resp ->
                    if (!resp.isSuccessful) {
                        val hint = when (resp.code) {
                            401 -> "令牌无效或已过期，请重新连接 GitHub"
                            403 -> "缺少 actions:read 权限或触发限流"
                            404 -> "该运行日志不存在或已过期（可能被清理）"
                            else -> "HTTP ${resp.code}"
                        }
                        return ToolResult(false, "拉取 Actions 日志失败：$hint")
                    }
                    val bodyStream = resp.body?.byteStream()
                        ?: return ToolResult(false, "Actions 日志响应为空。")
                    val errorLines = mutableListOf<String>()
                    val tailLines = ArrayDeque<String>()
                    var filesRead = 0
                    java.util.zip.ZipInputStream(bodyStream).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null && filesRead < 12) {
                            if (!entry.isDirectory && entry.name.endsWith(".txt")) {
                                filesRead++
                                val fileLabel = entry.name.substringAfterLast('/')
                                val lines = zis.bufferedReader(Charsets.UTF_8).readLines()
                                val selected = sortedSetOf<Int>()
                                lines.forEachIndexed { index, line ->
                                    val lower = line.lowercase()
                                    val isFailure = lower.startsWith("e: ") ||
                                        lower.contains("error:") || lower.contains("exception") ||
                                        lower.contains("failed:") || lower.contains("##[error]") ||
                                        lower.contains("assertionerror") ||
                                        lower.contains("> task ") && lower.contains(" failed") ||
                                        lower.startsWith("failures:")
                                    if (isFailure) {
                                        for (near in (index - 3).coerceAtLeast(0)..(index + 3).coerceAtMost(lines.lastIndex))
                                            selected += near
                                    }
                                    val clean = line.trim()
                                    if (clean.isNotEmpty()) {
                                        tailLines.addLast("[$fileLabel] $clean")
                                        if (tailLines.size > 40) tailLines.removeFirst()
                                    }
                                }
                                selected.take(100).forEach { index ->
                                    val clean = lines[index].trim()
                                    if (clean.isNotEmpty() && errorLines.size < 100)
                                        errorLines += "[$fileLabel] " + (if (lines[index].lowercase().contains("error") ||
                                            lines[index].lowercase().contains("failed") ||
                                            lines[index].lowercase().contains("exception") ||
                                            lines[index].lowercase().contains("assertion")) ">> " else "   ") + clean
                                }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                    val outLines = if (errorLines.isNotEmpty()) errorLines else tailLines.toList()
                    if (outLines.isEmpty()) ToolResult(true, "已拉取 run #$targetRunId 日志，但未提取到可读文本。")
                    else ToolResult(
                        true,
                        "$owner/$repo Actions run #$targetRunId 报错摘要：\n" +
                            outLines.joinToString("\n").take(5200)
                    )
                }
        } catch (e: Exception) {
            AppLog.swallowed("GithubConnector", e)
            ToolResult(false, "拉取或解压 Actions 日志失败：${com.xlm.aperiolite.core.ErrorText.of(e, "网络或解析异常")}")
        }
    }

    fun createIssue(ctx: Context, text: String): ToolResult {
        val input = parseIssueInput(text) ?: return ToolResult(false,
            "创建问题需要仓库、标题和可选内容。请按 JSON 提供 repository、title、body，或写「仓库：owner/repo；标题：…；内容：…」。")
        val body = JSONObject().put("title", input.title)
            .put("body", input.body)
        val result = request(ctx, "POST",
            "repos/${input.owner}/${input.repo}/issues", body)
        if (!result.ok) return result
        return try {
            val o = JSONObject(result.text)
            val number = o.optInt("number")
            val url = o.optString("html_url")
            if (number <= 0 || !url.startsWith("https://github.com/"))
                ToolResult(false, "GitHub 返回了创建响应，但无法核实问题编号；请到仓库确认，避免重复创建。")
            else ToolResult(true,
                "已在 ${input.owner}/${input.repo} 创建问题 #$number：${input.title}\n$url")
        } catch (e: Exception) {
            AppLog.swallowed("GithubConnector", e)
            ToolResult(false, "GitHub 已响应，但创建结果无法核实；请检查仓库，避免重复提交。")
        }
    }
}
