package com.xlm.aperiolite.core

/**
 * 统一的 Agent 循环决策控制器（v0.56.0）。
 *
 * 将原本散落在 MainActivity 主循环、通话循环、FloatingDot 唤醒循环里的
 * 无进展判定 / 震荡警告 / 停机决策抽离为纯 Kotlin 状态机，便于单测和复用。
 */
class AgentLoopController {
    companion object { const val MAX_CONSECUTIVE_NO_PROGRESS = 8 }

    enum class Action {
        CONTINUE,
        WARN_REPEAT,
        WARN_ABA,
        STOP
    }

    data class Decision(
        val action: Action,
        val hint: String = "",
        val round: Int = 1
    )

    private var round: Int = 0
    private var lastSignature: String = ""
    private var lastObservation: String = ""
    private val warnedSignatures = LinkedHashSet<String>()
    private var consecutiveNoProgress = 0

    fun currentRound(): Int = round

    fun nextRound(): Int {
        round += 1
        return round
    }

    fun reset() {
        round = 0
        lastSignature = ""
        lastObservation = ""
        warnedSignatures.clear()
        consecutiveNoProgress = 0
        LoopProgressTracker.clear()
    }

    /**
     * 综合相邻重复（A→A）与滑动窗口震荡（A→B→A）给出统一决策：
     * - 第一次检测到空转 → WARN_REPEAT 或 WARN_ABA，附带精确提示停止重复和自动换方法；
     * - 警告后仍原样重复 → STOP，交由界面保留真结果并停下。
     */
    fun evaluate(
        signature: String,
        normalizedObservation: String,
        madeProgress: Boolean,
        adjacentRepeat: Boolean = false
    ): Decision {
        if (signature.isBlank() || normalizedObservation.isBlank()) {
            return Decision(Action.CONTINUE, round = round)
        }
        if (madeProgress) {
            consecutiveNoProgress = 0
            warnedSignatures.clear()
        } else {
            consecutiveNoProgress += 1
            if (consecutiveNoProgress >= MAX_CONSECUTIVE_NO_PROGRESS) {
                return Decision(Action.STOP, hint = "连续无进展已达到安全上限，已停止重复执行。", round = round)
            }
        }
        val windowVerdict = LoopProgressTracker.recordAndCheck(
            signature = signature,
            normalizedObservation = normalizedObservation,
            madeProgress = madeProgress
        )
        val sameAsLast = adjacentRepeat ||
            (!madeProgress &&
                signature == lastSignature &&
                normalizedObservation == lastObservation)
        val stuck = !madeProgress &&
            (sameAsLast || windowVerdict != LoopProgressTracker.LoopVerdict.OK)

        if (stuck) {
            val warningKey = "$signature\u0000$normalizedObservation"
            if (!warnedSignatures.add(warningKey)) return Decision(Action.STOP, round = round)
            lastSignature = signature
            lastObservation = normalizedObservation
            return if (windowVerdict == LoopProgressTracker.LoopVerdict.OSCILLATION_ABA) {
                Decision(
                    Action.WARN_ABA,
                    hint = AgentHarness.TOOL_LOOP_ABA_HINT,
                    round = round
                )
            } else {
                Decision(
                    Action.WARN_REPEAT,
                    hint = "\n注意：刚才与上一轮是完全相同的工具调用、结果也完全相同，" +
                        "原样重复没有进展。停止重复调用，不要自动换用其他工具或方法；" +
                        "向用户说明当前结果和卡点，等待下一步指示。",
                    round = round
                )
            }
        }

        lastSignature = signature
        lastObservation = normalizedObservation
        return Decision(Action.CONTINUE, round = round)
    }

    /** 直接从当前跨轮账本导出原生多轮 tool 消息数组。 */
    fun buildNativeToolMessages(
        format: ToolMessageProtocol.ProviderFormat,
        maxChars: Int = ToolMessageProtocol.DEFAULT_MAX_CHARS
    ) = ToolMessageProtocol.buildMessages(format, AgentToolLedger.snapshot(), maxChars)
}
