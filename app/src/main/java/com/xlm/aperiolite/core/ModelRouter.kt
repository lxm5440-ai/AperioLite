package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.ModelProfile
import java.util.concurrent.ConcurrentHashMap

/**
 * 轻量模型路由、冷却（Cooldown）与安全回退决策器（参考 LiteLLM Router 思路）。
 *
 * 原则：
 * 1. 纯 Kotlin、零外部依赖、线程安全，便于单测和跨端复用。
 * 2. 冷却期采用指数退避（30s → 60s → 120s，封顶 5 分钟），
 *    任一次成功立即清零。
 * 3. 流式安全铁律：只有尚未向界面输出任何文本（emittedChunk=false）
 *    且尚未产生工具调用（hasToolCalls=false）时，才允许自动切到备用模型。
 *    已经输出半段回答时绝不重发备用模型拼接第二份完整答案。
 * 4. 跨供应商回退强制经过 [OutboundSecurityGuard.canFallbackToProvider]，
 *    含私密记忆/敏感上下文且未获用户授权时禁止外发至其他供应商。
 */
object ModelRouter {

    private const val BASE_COOLDOWN_MS = 30_000L
    private const val MAX_COOLDOWN_MS = 5 * 60_000L
    private const val MAX_TRACKED_KEYS = 64

    private data class HealthState(
        val consecutiveFailures: Int = 0,
        val cooldownUntilMs: Long = 0L,
        val lastFailureReason: String = "",
        val lastUpdatedMs: Long = 0L
    )

    private val states = ConcurrentHashMap<String, HealthState>()

    /** 构造模型唯一健康键（按来源主机 + 模型名隔离，不携带密钥）。 */
    fun keyOf(baseUrl: String, model: String): String {
        val origin = Prewarm.originOf(baseUrl) ?: baseUrl.trim().lowercase().take(120)
        return "$origin|${model.trim().lowercase()}"
    }

    /** 判断 HTTP 状态码或异常是否属于应触发模型冷却/可切换的故障。 */
    fun isRetryableStatus(httpCode: Int): Boolean =
        httpCode == 408 || httpCode == 429 || httpCode in 500..599

    /** 记录一次模型请求成功，立即解除冷却。 */
    fun recordSuccess(baseUrl: String, model: String, nowMs: Long = System.currentTimeMillis()) {
        val key = keyOf(baseUrl, model)
        states.remove(key)
    }

    /** 记录一次模型失败（429/408/5xx/超时），进入指数退避冷却。 */
    fun recordFailure(
        baseUrl: String,
        model: String,
        reason: String,
        cooldownHintMs: Long? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val key = keyOf(baseUrl, model)
        val prev = states[key]
        val nextFailures = (prev?.consecutiveFailures ?: 0) + 1
        val backoff = (BASE_COOLDOWN_MS shl (nextFailures - 1).coerceAtMost(4))
            .coerceAtMost(MAX_COOLDOWN_MS)
        val waitMs = maxOf(backoff, (cooldownHintMs ?: 0L).coerceIn(0L, MAX_COOLDOWN_MS))
        val until = nowMs + waitMs
        states[key] = HealthState(
            consecutiveFailures = nextFailures,
            cooldownUntilMs = until,
            lastFailureReason = reason.take(80),
            lastUpdatedMs = nowMs
        )
        trimTrackedStates(nowMs)
        AppLog.log(
            "ModelRouter",
            "模型进入冷却 ${waitMs / 1000}s（第 $nextFailures 次失败）：$reason"
        )
        return waitMs
    }

    /** 判断指定模型当前是否仍在冷却期内。 */
    fun isCoolingDown(
        baseUrl: String,
        model: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val key = keyOf(baseUrl, model)
        val s = states[key] ?: return false
        if (nowMs >= s.cooldownUntilMs) return false
        return true
    }

    /** 剩余冷却毫秒数（0 表示健康可用）。 */
    fun remainingCooldownMs(
        baseUrl: String,
        model: String,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val s = states[keyOf(baseUrl, model)] ?: return 0L
        return (s.cooldownUntilMs - nowMs).coerceAtLeast(0L)
    }

    /**
     * 流式安全回退判定：
     * 只有尚未上屏任何文本且没有工具调用时才允许自动换模型重发。
     */
    fun canSafeFallback(emittedChunk: Boolean, hasToolCalls: Boolean): Boolean =
        !emittedChunk && !hasToolCalls

    /**
     * 从候选模型配置列表中挑选一个健康、已配置、且通过隐私边界校验的备用模型。
     * 排除主模型本身与正在冷却的候选；若主模型与备用不同源且含私密上下文未获授权，则跳过。
     */
    fun pickHealthyFallback(
        primaryBaseUrl: String,
        primaryModel: String,
        candidates: List<ModelProfile>,
        hasApiKey: (ModelProfile) -> Boolean,
        containsPrivateContext: Boolean = false,
        userApprovedFallback: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): ModelProfile? {
        val primaryKey = keyOf(primaryBaseUrl, primaryModel)
        for (p in candidates) {
            if (p.baseUrl.isBlank() || p.model.isBlank()) continue
            if (!hasApiKey(p)) continue
            val candKey = keyOf(p.baseUrl, p.model)
            if (candKey == primaryKey) continue
            if (isCoolingDown(p.baseUrl, p.model, nowMs)) continue
            val (allowed, _) = OutboundSecurityGuard.canFallbackToProvider(
                primaryBaseUrl = primaryBaseUrl,
                fallbackBaseUrl = p.baseUrl,
                containsPrivateContext = containsPrivateContext,
                userApprovedFallback = userApprovedFallback
            )
            if (allowed) return p
        }
        return null
    }

    private fun pruneExpired(nowMs: Long) {
        val it = states.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs >= e.value.cooldownUntilMs + 60_000L) {
                it.remove()
            }
        }
    }

    /**
     * 健康状态只是短期路由缓存。高基数动态端点不能无限占用内存：
     * 先清理过期项，仍超限时淘汰最近最久未更新的状态。
     */
    private fun trimTrackedStates(nowMs: Long) {
        if (states.size <= MAX_TRACKED_KEYS) return
        pruneExpired(nowMs)
        val overflow = states.size - MAX_TRACKED_KEYS
        if (overflow <= 0) return
        states.entries
            .sortedBy { it.value.lastUpdatedMs }
            .take(overflow)
            .forEach { entry -> states.remove(entry.key, entry.value) }
    }

    /** 仅用于单测验证缓存容量。 */
    internal fun trackedStateCountForTest(): Int = states.size

    /** 仅用于单测重置。 */
    internal fun resetForTest() {
        states.clear()
    }
}
