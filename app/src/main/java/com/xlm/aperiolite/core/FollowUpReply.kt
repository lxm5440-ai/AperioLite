package com.xlm.aperiolite.core

/**
 * 上一件事没办成，用户短句追问时怎么答。
 *
 * 真机病灶：「？」「？？接入app」被当新指令去查同名
 * 应用、失败文案原样复读、还教用户换说法。规矩：
 * 追问绑定上一件任务，先说清卡在哪再重试/给下一步，
 * 禁止复读上一条原话，禁止教换说法；隔太久不强绑
 * 旧上下文，按新话处理。
 *
 * 和 FollowUpLogic 的分工：它管「重试哪条原话」
 * （直达重试），本文件管「直达重试不了时，追问怎么
 * 答、怎么把上一件的摘要喂给模型」，不重复造轮子。
 */
data class PrevTask(
    /** 上一件事的用户原话。 */
    val taskText: String,
    /** 上一轮助手回复（判复读、比对失败原因用）。 */
    val prevReply: String = "",
    /** 上一件事卡在哪（明确的失败原因）。 */
    val stuckReason: String? = null,
    val toolName: String? = null,
    /** 卡在哪个系统权限没开，有就直达说明出路。 */
    val missingPermission: String? = null,
    val atMs: Long = 0L)

object FollowUpReply {
    /** 超过这个时长，追问不再绑旧任务。 */
    const val STALE_AFTER_MS = 30 * 60_000L
    private val ONLY_PUNCT_RE = Regex("^[?？!！。…\\s]+$")

    sealed class Plan {
        /** 本地直接答（权限卡点/纯问号+明确失败原因），
         *  不上模型，省一轮也少一层跑偏。 */
        data class AnswerHere(val text: String) : Plan()
        /** 给模型的承接提示（内部，不上屏）。 */
        data class HintForModel(val prompt: String) : Plan()
        /** 不绑旧上下文，按新话处理。 */
        object TreatAsNew : Plan()
    }

    fun plan(followUpText: String, prev: PrevTask?,
             nowMs: Long = System.currentTimeMillis()): Plan {
        if (prev == null || prev.taskText.isBlank())
            return Plan.TreatAsNew
        if (prev.atMs > 0 &&
            nowMs - prev.atMs > STALE_AFTER_MS)
            return Plan.TreatAsNew
        if (!RoutePriority.looksLikeFollowUp(followUpText))
            return Plan.TreatAsNew
        // 明确缺权限：直达说明+出路，不复读长文案
        if (!prev.missingPermission.isNullOrBlank())
            return Plan.AnswerHere(
                "上一步卡在系统权限「" + prev.missingPermission +
                    "」没开。打开后把原话再发一次，我直接接着办。")
        // 纯问号+有明确失败原因：原因+下一步，禁止原样复读
        val stuck = prev.stuckReason?.trim().orEmpty()
        if (ONLY_PUNCT_RE.matches(followUpText.trim()) &&
            stuck.isNotEmpty() && stuck != prev.prevReply.trim())
            return Plan.AnswerHere(
                "刚才没办成，卡点是：" + stuck.take(160) +
                    "。我可以换一种方法继续试，或者你把缺的条件补给我。")
        // 其余追问：上一件的摘要喂给模型，不当孤立新命令。
        // 摘要标记是内部提示，上屏前由 ResultAudience 剥掉
        val prompt = buildString {
            append("【上一轮摘要】用户说：")
            append(prev.taskText.take(160))
            if (stuck.isNotEmpty())
                append("；卡点：").append(stuck.take(160))
            if (!prev.toolName.isNullOrBlank())
                append("；涉及工具：").append(prev.toolName)
            append("\n【本轮追问】").append(followUpText.trim())
            append("\n要求：承接上一轮，先通俗说明卡在哪，再用正确" +
                "工具重试办成；不要把追问当新指令查同名应用，" +
                "不要列能力清单，不要复读上一轮原话，" +
                "不要教用户换说法，内部排查过程不要写给用户看。")
        }
        return Plan.HintForModel(prompt)
    }

    /**
     * 防复读收口：新回复和上一条助手回复实质相同
     * （去直达标注后全等，或新回复被旧回复包住且长度
     * 接近）时，换成升级说法：已重试自救、仍卡同一步、
     * 给一步出路。长度差得多不算复读（新回复可能只是
     * 引用了旧话的一部分），比 FollowUpLogic 的宽判更
     * 保守，免得把真新结果误换成失败话术。不同则原样。
     */
    fun avoidVerbatimRepeat(prevReply: String?,
                            newText: String): String {
        val prev = prevReply.orEmpty().trim()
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
