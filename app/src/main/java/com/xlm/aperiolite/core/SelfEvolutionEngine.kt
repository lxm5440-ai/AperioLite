package com.xlm.aperiolite.core

/**
 * 轻量自进化校准器：从真实任务结果形成工具表现画像。
 * 只输出有足够样本支持的建议，不自动改写工具优先级、模型路由或安全策略。
 * 画像可由既有 TaskRecord 重放重建，避免重复持久化造成状态分叉。
 */
object SelfEvolutionEngine {
    private const val MAX_OBSERVATIONS = 300
    private const val WINDOW_PER_TOOL = 20
    private const val MIN_SAMPLES = 5

    enum class Outcome { VERIFIED_SUCCESS, FAILURE, UNVERIFIED }
    enum class Signal { HEALTHY, NEEDS_REVIEW, PROMISING, INSUFFICIENT_DATA }

    data class Observation(
        val toolName: String, val domain: String, val outcome: Outcome, val at: Long,
        val latencyMs: Long = 0L
    )
    data class ToolProfile(
        val toolName: String, val domain: String, val samples: Int,
        val verifiedSuccesses: Int, val failures: Int, val successRate: Int?,
        val signal: Signal,
        val avgLatencyMs: Long = 0L
    )

    private val observations = ArrayDeque<Observation>()

    @Synchronized fun reset() { observations.clear() }

    @Synchronized
    fun observe(
        toolName: String, domain: String, ok: Boolean, verified: Boolean,
        at: Long = System.currentTimeMillis(),
        latencyMs: Long = 0L
    ) {
        val name = toolName.trim().take(60)
        if (name.isEmpty()) return
        val outcome = when {
            ok && verified -> Outcome.VERIFIED_SUCCESS
            !ok -> Outcome.FAILURE
            else -> Outcome.UNVERIFIED
        }
        observations.addLast(
            Observation(name, domain.trim().take(40), outcome, at, latencyMs.coerceAtLeast(0L))
        )
        while (observations.size > MAX_OBSERVATIONS) observations.removeFirst()
    }

    /** 从持久化任务经验重建画像；未验证成功不计入成功样本。 */
    @Synchronized
    fun restore(records: List<TaskRecord>) {
        observations.clear()
        records.takeLast(MAX_OBSERVATIONS).forEach {
            observe(it.toolName, it.domain, it.ok, it.verified, it.at)
        }
    }

    @Synchronized fun snapshot(): List<Observation> = observations.toList()

    @Synchronized
    fun profiles(): List<ToolProfile> =
        observations.groupBy { it.toolName }.map { (name, all) ->
            val recent = all.takeLast(WINDOW_PER_TOOL)
            val measured = recent.filter { it.outcome != Outcome.UNVERIFIED }
            val successes = measured.count { it.outcome == Outcome.VERIFIED_SUCCESS }
            val failures = measured.size - successes
            val rate = if (measured.isEmpty()) null else successes * 100 / measured.size
            val signal = when {
                measured.size < MIN_SAMPLES -> Signal.INSUFFICIENT_DATA
                rate!! < 40 -> Signal.NEEDS_REVIEW
                rate!! >= 85 -> Signal.PROMISING
                else -> Signal.HEALTHY
            }
            val latSamples = recent.map { it.latencyMs }.filter { it > 0L }
            val avgLat = if (latSamples.isEmpty()) 0L else latSamples.sum() / latSamples.size
            ToolProfile(name, recent.lastOrNull()?.domain.orEmpty(),
                measured.size, successes, failures, rate, signal, avgLat)
        }.sortedWith(compareBy<ToolProfile> {
            when (it.signal) {
                Signal.NEEDS_REVIEW -> 0
                Signal.INSUFFICIENT_DATA -> 1
                Signal.HEALTHY -> 2
                Signal.PROMISING -> 3
            }
        }.thenBy { it.toolName })

    /** 供调度排序参考的经验得分（-20..+20；样本不足时返回 0 保持中性）。 */
    @Synchronized
    fun recommendedScore(toolName: String): Double {
        val p = profiles().firstOrNull { it.toolName == toolName } ?: return 0.0
        if (p.samples < MIN_SAMPLES || p.successRate == null) return 0.0
        val rateBonus = (p.successRate - 50) * 0.35
        val latencyPenalty = (p.avgLatencyMs / 4000.0).coerceAtMost(5.0)
        return (rateBonus - latencyPenalty).coerceIn(-20.0, 20.0)
    }

    /** 校准建议仅作评估，不会在样本不足时自动改变生产策略。 */
    @Synchronized
    fun summaryText(): String {
        val all = profiles()
        if (all.isEmpty()) return "自进化：等待真实工具执行样本。"
        val review = all.filter { it.signal == Signal.NEEDS_REVIEW }
        val promising = all.filter { it.signal == Signal.PROMISING }
        val pending = all.count { it.samples < MIN_SAMPLES }
        return buildString {
            append("自进化：已观察 ").append(observations.size)
                .append(" 条工具结果，形成 ").append(all.size)
                .append(" 个工具画像；样本不足 ").append(pending).append(" 个。")
            if (review.isNotEmpty()) append("待复核：").append(
                review.take(5).joinToString("、") { "${it.toolName}（${it.successRate}%）" }
            ).append("。")
            if (promising.isNotEmpty()) append("表现稳定：").append(
                promising.take(5).joinToString("、") { "${it.toolName}（${it.successRate}%）" }
            ).append("。")
            append("校准建议仅供评估，未自动改变工具路由或权限。")
        }
    }
}
