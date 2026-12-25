package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.HostGuard
import java.net.URI

/**
 * 第二轮深度审计沉淀的独立出站安全与上下文治理辅助类。
 * 不修改 MainActivity / MailConnectors / AgentLoopController / ToolPipeline 等核心文件，
 * 可由主开发者直接按需接入。
 */
object OutboundSecurityGuard {

    const val DEFAULT_OAUTH_STATE_TTL_MS = 10 * 60 * 1000L

    private val metadataHosts = setOf(
        "169.254.169.254",
        "metadata.google.internal",
        "metadata.goog",
        "100.100.100.200",
        "0.0.0.0"
    )

    data class RedirectCheck(val allowed: Boolean, val reason: String = "")

    data class HistoryMessage(
        val role: String, // "system" | "user" | "assistant" | "tool"
        val content: String
    )

    /** 校验 HTTP 重定向目标：禁止带密钥降级 HTTP、跨主机带密钥重定向、userInfo 混淆与云元数据 SSRF。 */
    fun checkRedirectTarget(
        originalUrl: String,
        redirectUrl: String,
        hasSecretHeader: Boolean
    ): RedirectCheck {
        val orig = runCatching { URI(originalUrl.trim()) }.getOrNull()
            ?: return RedirectCheck(false, "原始请求地址无效")
        val target = runCatching { URI(redirectUrl.trim()) }.getOrNull()
            ?: return RedirectCheck(false, "重定向目标地址无效")
        if (target.userInfo != null) {
            return RedirectCheck(false, "拒绝含 userInfo 的重定向地址")
        }
        val scheme = target.scheme?.lowercase().orEmpty()
        if (scheme != "https" && scheme != "http") {
            return RedirectCheck(false, "拒绝非 HTTP(S) 重定向协议：$scheme")
        }
        val targetHost = HostGuard.hostOf(redirectUrl)
        if (targetHost.isBlank()) return RedirectCheck(false, "重定向目标缺少主机名")
        if (targetHost in metadataHosts || targetHost.startsWith("169.254.")) {
            return RedirectCheck(false, "拒绝重定向至云元数据/保留地址（防 SSRF）")
        }
        val origScheme = orig.scheme?.lowercase().orEmpty()
        if (hasSecretHeader && origScheme == "https" && scheme != "https") {
            return RedirectCheck(false, "携带凭据时禁止 HTTPS 降级至 HTTP")
        }
        val origHost = HostGuard.hostOf(originalUrl)
        if (hasSecretHeader && origHost != targetHost) {
            return RedirectCheck(false, "携带凭据时禁止跨主机重定向（$origHost -> $targetHost）")
        }
        return RedirectCheck(true)
    }

    /** 防止 MIME 邮件头 CRLF 注入：剔除回车、换行与控制字符。 */
    fun sanitizeEmailHeaderValue(raw: String, maxLen: Int = 256): String =
        raw.replace(Regex("[\\r\\n\\u0000-\\u001F\\u007F]+"), " ")
            .trim()
            .take(maxLen)

    /** 校验 OAuth PKCE state 是否仍在有效 TTL 窗口内。 */
    fun isPkceStateFresh(
        createdAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_OAUTH_STATE_TTL_MS
    ): Boolean {
        if (createdAtMs <= 0L || ttlMs <= 0L) return false
        val age = nowMs - createdAtMs
        return age in 0L..ttlMs
    }

    /** 备用模型切换防数据泄露闸门：含私密记忆或用户敏感数据时，必须经用户同意才可切换至非同源备用供应商。 */
    fun canFallbackToProvider(
        primaryBaseUrl: String,
        fallbackBaseUrl: String,
        containsPrivateContext: Boolean,
        userApprovedFallback: Boolean
    ): Pair<Boolean, String> {
        val primaryHost = HostGuard.hostOf(primaryBaseUrl)
        val fallbackHost = HostGuard.hostOf(fallbackBaseUrl)
        if (fallbackHost.isBlank()) return false to "备用模型地址无效"
        if (!HostGuard.isHttpsUrl(fallbackBaseUrl) && !HostGuard.isPrivateOrLocalHost(fallbackHost)) {
            return false to "备用模型公网地址必须使用 HTTPS"
        }
        if (containsPrivateContext && primaryHost != fallbackHost && !userApprovedFallback) {
            return false to "当前上下文含私密记忆/敏感信息，未获授权禁止自动切换至其他供应商（$fallbackHost）"
        }
        return true to ""
    }

    /** 轻量估算 Token 数（中文约 1 字符 ≈ 1.5 token，英文/ASCII 约 4 字符 ≈ 1 token）。 */
    fun estimateTokenCount(text: String): Int {
        if (text.isEmpty()) return 0
        var nonAscii = 0
        var ascii = 0
        for (ch in text) {
            if (ch.code > 127) nonAscii++ else ascii++
        }
        return ((nonAscii * 1.5) + (ascii / 4.0)).toInt().coerceAtLeast(1)
    }

    /**
     * 按 Token 预算裁剪历史消息：
     * - 始终保留 system 指令；
     * - 从最新消息向前保留，避免截断当前对话焦点与工具配对上下文；
     * - 避免超出模型上下文窗口导致无效请求与重复扣费。
     */
    fun trimHistoryToBudget(
        messages: List<HistoryMessage>,
        maxTokens: Int
    ): List<HistoryMessage> {
        if (messages.isEmpty() || maxTokens <= 0) return emptyList()
        val systems = messages.filter { it.role == "system" }
        val nonSystems = messages.filterNot { it.role == "system" }
        var used = systems.sumOf { estimateTokenCount(it.content) }
        if (used >= maxTokens) return systems

        val keptReversed = ArrayList<HistoryMessage>()
        for (msg in nonSystems.asReversed()) {
            val cost = estimateTokenCount(msg.content)
            if (used + cost > maxTokens && keptReversed.isNotEmpty()) break
            if (used + cost > maxTokens) continue
            keptReversed += msg
            used += cost
        }
        return systems + keptReversed.asReversed()
    }

    /**
     * 修复 AgentLoopController 单签名警告可能被 A→B→A→B 双震荡绕过的问题：
     * 使用 Set 记录所有已警告签名，任意签名第二次触发无进展即建议 STOP。
     */
    class OscillationStopGuard(private val maxTotalStuckEvents: Int = 3) {
        private val warnedSignatures = HashSet<String>()
        private var stuckEvents = 0

        fun shouldStop(signature: String, madeProgress: Boolean): Boolean {
            if (madeProgress || signature.isBlank()) return false
            stuckEvents++
            if (stuckEvents >= maxTotalStuckEvents) return true
            return !warnedSignatures.add(signature)
        }

        fun reset() {
            warnedSignatures.clear()
            stuckEvents = 0
        }
    }
}
