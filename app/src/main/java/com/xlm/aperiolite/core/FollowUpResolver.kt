package com.xlm.aperiolite.core

/**
 * Top2 追问承接（2026-12-22 Gemini+克劳德评审落地）。
 * 真机病灶：「？」「？？接入app」被当新指令查同名应用、
 * 失败文案原样复读。规矩：短追问绑定上一轮任务状态，
 * 先诊断卡点再重试/换下一步，禁止复读上一条原话，
 * 禁止教用户换说法。超过时效不强绑旧上下文。
 * 与既有 FollowUpLogic 分工：它管「重试哪条原话」，
 * 本文件管「追问怎么答/怎么注入模型」，不重复造轮子。
 */
data class LastTurnSummary(
    val userText: String,
    val assistantText: String = "",
    val lastErrorReason: String? = null,
    val lastToolName: String? = null,
    val neededPermission: String? = null,
    val timestampMs: Long = 0L)

object FollowUpResolver {
    const val BIND_WINDOW_MS = 30 * 60_000L
    private val PURE_QUESTION_RE = Regex("^[?？!！。…\\s]+$")

    sealed class Resolution {
        /** 本地直答（权限卡点/纯问号+明确失败原因），不上模型。 */
        data class DirectReply(val text: String) : Resolution()
        /** 注入模型的承接提示（内部，不上屏）。 */
        data class ModelPrompt(val prompt: String) : Resolution()
        /** 不绑定旧上下文，按新话处理。 */
        object NotFollowUp : Resolution()
    }

    fun resolve(followUpText: String, last: LastTurnSummary?,
                nowMs: Long = System.currentTimeMillis()): Resolution {
        if (last == null || last.userText.isBlank())
            return Resolution.NotFollowUp
        if (last.timestampMs > 0 &&
            nowMs - last.timestampMs > BIND_WINDOW_MS)
            return Resolution.NotFollowUp
        if (!GuardArbitrator.isFollowUpShape(followUpText))
            return Resolution.NotFollowUp
        // 明确缺权限：直达说明+出路，不复读长文案
        if (!last.neededPermission.isNullOrBlank())
            return Resolution.DirectReply(
                "上一步卡在系统权限「" + last.neededPermission +
                    "」没开。打开后把原话再发一次，我直接接着办。")
        // 纯问号+有明确失败原因：原因+下一步，禁止原样复读
        val err = last.lastErrorReason?.trim().orEmpty()
        if (PURE_QUESTION_RE.matches(followUpText.trim()) &&
            err.isNotEmpty() && err != last.assistantText.trim())
            return Resolution.DirectReply(
                "刚才没办成，卡点是：" + err.take(160) +
                    "。我可以换一种方法继续试，或者你把缺的条件补给我。")
        // 其余追问：摘要注入模型，不当孤立新命令
        val prompt = buildString {
            append("【上一轮摘要】用户说：")
            append(last.userText.take(160))
            if (err.isNotEmpty()) append("；卡点：").append(err.take(160))
            if (!last.lastToolName.isNullOrBlank())
                append("；涉及工具：").append(last.lastToolName)
            append("\n【本轮追问】").append(followUpText.trim())
            append("\n要求：承接上一轮，先通俗说明卡在哪，再用正确" +
                "工具重试办成；不要把追问当新指令查同名应用，" +
                "不要列能力清单，不要复读上一轮原话，" +
                "不要教用户换说法，内部排查过程不要写给用户看。")
        }
        return Resolution.ModelPrompt(prompt)
    }

    /**
     * 防复读收口：新回复与上一条助手回复实质相同（去标注后
     * 全等或互含且长度接近）时，换成升级说法：说明已重试、
     * 仍卡同一步、给出一步出路。不同则原样返回。
     */
    fun ensureNotRepeated(prevAssistant: String?,
                          newText: String): String {
        val prev = prevAssistant.orEmpty().trim()
        val core = newText.trim()
        if (prev.isEmpty() || core.isEmpty()) return newText
        val prevCore = prev.replace(Regex("^【[^】]*】"), "").trim()
        val repeated = prevCore == core ||
            (core in prevCore && core.length >= 12 &&
                prevCore.length - core.length <= 30)
        if (!repeated) return newText
        return "刚才那件我已经自动重试并自救过一遍，还是卡在" +
            "同一步，没办成。卡点是：" + core.take(200) +
            "\n按这一步处理完，把原话再发一次就直接办，不用换说法。"
    }
}
