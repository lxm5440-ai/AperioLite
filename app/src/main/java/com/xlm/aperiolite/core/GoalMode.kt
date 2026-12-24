package com.xlm.aperiolite.core

import org.json.JSONArray
import org.json.JSONObject

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexGoalMode1 by lazy { Regex("(\\d+)\\s*轮") }
private val cachedRegexGoalMode2 by lazy { Regex("([\\d,]+)") }
private val cachedRegexGoalMode3 by lazy { Regex("([\\d.]+)\\s*元") }
private val cachedRegexGoalMode4 by lazy { Regex("([\\d.]+)") }
private val cachedRegexGoalMode5 by lazy { Regex("(\\d+)") }
private val cachedRegexGoalMode6 by lazy { Regex("\\s+") }

/**
 * 目标模式（/goal 思路自研精简版，不抄任何外部代码）：
 * 定一个「完成长什么样」的目标，分轮推进，每轮记一句话改动，
 * 由**单独的检查**（检查模型 + 可选检查命令）确认完成。
 *
 * 铁律：执行模型自报完成不算数（[modelClaim] 只记待检查，
 * 永远不把状态改成已达成）；只有 [applyCheck] 在部分全完成、
 * 每部分有证据、且设了检查命令时命令真通过，才进已达成。
 *
 * 本文件纯逻辑无 Android 依赖（org.json 除外，单测有真实现），
 * 状态机/预算/轮数/暂停恢复/额度等待/序列化/文案都在这里，
 * 落盘与调模型、跑命令在 tools/GoalModeRunner.kt。
 *
 * 诚实边界：自动多轮驱动聊天（每轮自动发下一条）的入口没开——
 * 主聊天流水线是单飞的、且正并行改动，硬接会顶掉用户任务。
 * 现在是「每轮正常对话推进 + 模型用 goal_plan 记本轮一句话 +
 * 说『检查目标』单独检查确认」，状态条与记录都真落盘。
 */
object GoalMode {

    const val DEFAULT_MAX_ROUNDS = 20
    const val MAX_ROUNDS_LIMIT = 10000
    const val MIN_PARTS = 1
    const val MAX_PARTS = 64
    private const val MAX_CHECKS_KEPT = 500
    private const val MAX_ROUNDS_KEPT = 1000

    enum class Status(val label: String) {
        RUNNING("进行中"),
        IMPROVING("改进中"),
        NEEDS_USER("需要你"),
        ACHIEVED("已达成"),
        ROUNDS_EXHAUSTED("轮数用完"),
        PAUSED("暂停"),
        STOPPED("已停"),
        QUOTA_WAIT("额度耗尽·等恢复")
    }

    /** 设目标：完成样子必填口径，预算 0=不限。费用单位分，避免浮点。 */
    data class Spec(
        val goal: String,
        val doneLooksLike: String,
        val maxRounds: Int = DEFAULT_MAX_ROUNDS,
        val checkCommand: String = "",
        val budgetTokens: Long = 0,
        val budgetCostFen: Long = 0,
        val budgetMinutes: Int = 0
    )

    data class Part(
        val title: String,
        val done: Boolean = false,
        val evidence: String = ""
    )

    data class RoundRec(
        val round: Int,
        val summary: String,
        val atMs: Long,
        val tokens: Long = 0,
        val costFen: Long = 0
    )

    data class CheckRec(
        val round: Int,
        val atMs: Long,
        val now: String,
        val improved: String,
        val next: String,
        val doneCount: Int,
        val total: Int,
        val commandPassed: Boolean? = null,
        val note: String = ""
    )

    data class State(
        val spec: Spec,
        val status: Status = Status.RUNNING,
        val round: Int = 0,
        val parts: List<Part> = emptyList(),
        val rounds: List<RoundRec> = emptyList(),
        val checks: List<CheckRec> = emptyList(),
        val startedAtMs: Long = 0,
        val activeMs: Long = 0,
        val lastChangeMs: Long = 0,
        val statusNote: String = "",
        val quotaResumeAtMs: Long = 0,
        val awaitingCheck: Boolean = false,
        val modelClaim: String = ""
    ) {
        val usedTokens: Long get() = rounds.sumOf { it.tokens }
        val usedCostFen: Long get() = rounds.sumOf { it.costFen }
        val doneCount: Int get() = parts.count { it.done }
    }

    /** 检查方（单独调用）给出的判定；执行模型无权构造完成结论。 */
    data class Verdict(
        val parts: List<Part>,
        val now: String,
        val improved: String,
        val next: String,
        val needsUser: Boolean = false,
        val commandPassed: Boolean? = null,
        val commandNote: String = ""
    )

    data class Outcome(
        val state: State?,
        val ok: Boolean,
        val message: String
    )

    /* ---------- 设目标 / 解析 ---------- */

    fun create(spec: Spec, nowMs: Long): Outcome {
        val goal = spec.goal.trim()
        if (goal.length < 2) return Outcome(null, false,
            "还差目标，没设定。直接告诉我想达成什么就行，" +
                "比如把唤醒修好、喊小欧小欧能唤醒")
        val maxRounds = spec.maxRounds.coerceIn(1, MAX_ROUNDS_LIMIT)
        val clean = spec.copy(
            goal = goal.take(4000),
            doneLooksLike = spec.doneLooksLike.trim()
                .ifBlank { goal }.take(4000),
            maxRounds = maxRounds,
            checkCommand = spec.checkCommand.trim().take(2000),
            budgetTokens = spec.budgetTokens.coerceAtLeast(0),
            budgetCostFen = spec.budgetCostFen.coerceAtLeast(0),
            budgetMinutes = spec.budgetMinutes.coerceAtLeast(0))
        val st = State(clean, Status.RUNNING, startedAtMs = nowMs,
            lastChangeMs = nowMs)
        val clampNote = if (maxRounds != spec.maxRounds)
            "（轮数上限 " + MAX_ROUNDS_LIMIT + "，已按 " +
                maxRounds + " 轮算）" else ""
        return Outcome(st, true,
            "目标已设定：「" + clean.goal.take(120) + "」完成样子：" +
                clean.doneLooksLike.take(160) + "；最多 " + maxRounds +
                " 轮" + clampNote + budgetText(st) +
                "。每轮推进后记一句话改动；完成不由模型自报，" +
                "说「检查目标」单独检查确认才算达成。")
    }

    /**
     * 解析「设定目标 X；完成样子：Y；最多30轮；检查命令：cmd；
     * 预算词元50000；预算费用5元；预算时间60分钟」。
     * 按标签位置切片，检查命令里带 ; 也不会被切碎（除非后面
     * 又跟别的标签）。认不出的整段都算目标原文，不丢字。
     */
    fun parseSpec(text: String): Spec {
        var t = text.trim()
        listOf("设定目标", "定个目标", "目标模式", "目标是")
            .forEach { t = t.replace(it, " ") }
        t = t.trim().trim('：', ':', ' ')
        val labels = listOf(
            "完成样子", "检查命令", "最多", "上限轮数", "预算词元",
            "预算费用", "预算金额", "预算时间", "预算分钟")
        // 找每个标签首次出现位置，按位置切片
        val hits = labels.mapNotNull { lb ->
            val i = t.indexOf(lb)
            if (i >= 0) lb to i else null
        }.sortedBy { it.second }
        fun seg(lb: String): String {
            val idx = hits.indexOfFirst { it.first == lb }
            if (idx < 0) return ""
            val start = hits[idx].second + lb.length
            val end = if (idx + 1 < hits.size) hits[idx + 1].second
                else t.length
            return t.substring(start, end)
                .trim().trim('：', ':', '；', ';', '，', ',', ' ')
        }
        val goalEnd = if (hits.isEmpty()) t.length else hits[0].second
        val goal = t.substring(0, goalEnd)
            .trim().trim('；', ';', '，', ',', ' ')
        val roundsRaw = seg("最多").ifBlank { seg("上限轮数") }
        val rounds = cachedRegexGoalMode1.find(roundsRaw)
            ?.groupValues?.get(1)?.toIntOrNull()
            ?: cachedRegexGoalMode1.find(t)?.groupValues?.get(1)
                ?.toIntOrNull() ?: DEFAULT_MAX_ROUNDS
        val tokens = cachedRegexGoalMode2.find(seg("预算词元"))
            ?.groupValues?.get(1)?.replace(",", "")?.toLongOrNull() ?: 0
        val costSeg = seg("预算费用").ifBlank { seg("预算金额") }
        val costFen = cachedRegexGoalMode3.find(costSeg)
            ?.groupValues?.get(1)?.toDoubleOrNull()
            ?.let { (it * 100).toLong() }
            ?: cachedRegexGoalMode4.find(costSeg)?.groupValues?.get(1)
                ?.toDoubleOrNull()?.let { (it * 100).toLong() } ?: 0
        val minutes = cachedRegexGoalMode5.find(
            seg("预算时间").ifBlank { seg("预算分钟") })
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return Spec(
            goal = goal,
            doneLooksLike = seg("完成样子").trim('；', ';', ' '),
            maxRounds = rounds,
            checkCommand = seg("检查命令").trim('；', ';', ' '),
            budgetTokens = tokens,
            budgetCostFen = costFen,
            budgetMinutes = minutes)
    }

    /* ---------- 指令分类（工具层按这个分发） ---------- */

    enum class Cmd {
        SET, VIEW, PAUSE, RESUME, STOP, CHECK, HISTORY,
        RECORD, CLAIM, EXTEND, CLEAR, UNKNOWN
    }

    fun classify(text: String): Cmd {
        val t = text.trim()
        return when {
            listOf("清除目标", "取消目标", "删掉目标", "不要目标了")
                .any { it in t } -> Cmd.CLEAR
            listOf("检查记录", "目标记录", "查看检查")
                .any { it in t } -> Cmd.HISTORY
            // 用户说完成也走单独检查，不直接标记达成
            listOf("检查目标", "目标检查", "完成目标", "目标完成",
                "确认目标完成").any { it in t } -> Cmd.CHECK
            listOf("暂停目标", "目标暂停", "先停一下目标")
                .any { it in t } -> Cmd.PAUSE
            listOf("恢复目标", "继续目标", "目标继续", "接着推进目标")
                .any { it in t } -> Cmd.RESUME
            listOf("停掉目标", "停止目标", "目标停掉")
                .any { it in t } -> Cmd.STOP
            listOf("目标加轮", "增加轮数", "加几轮", "延长目标")
                .any { it in t } -> Cmd.EXTEND
            listOf("本轮改动", "目标本轮", "记录本轮", "这轮改了")
                .any { it in t } -> Cmd.RECORD
            listOf("目标已达成", "我已完成目标", "自报完成")
                .any { it in t } -> Cmd.CLAIM
            listOf("查看目标", "当前目标", "目标是什么", "目标进度")
                .any { it in t } -> Cmd.VIEW
            listOf("设定目标", "定个目标", "目标模式", "目标是",
                "目标：", "目标:").any { it in t } -> Cmd.SET
            else -> Cmd.UNKNOWN
        }
    }

    /* ---------- 部分拆分 ---------- */

    /** 检查把目标拆 1-64 部分；同名部分保留已完成与证据。 */
    fun setParts(state: State, titles: List<String>,
                 nowMs: Long): Outcome {
        if (state.status == Status.ACHIEVED) return Outcome(state,
            false, "目标已达成，不再改部分；要定新目标说「设定目标 …」")
        val clean = titles.map { it.trim().take(80) }
            .filter { it.isNotEmpty() }.distinct()
        if (clean.size !in MIN_PARTS..MAX_PARTS) return Outcome(
            state, false, "检查拆分须 " + MIN_PARTS + "-" + MAX_PARTS +
                " 部分，这次 " + clean.size + " 部分，未改动")
        val old = state.parts.associateBy { it.title }
        val parts = clean.map { old[it] ?: Part(it) }
        return Outcome(touch(state.copy(parts = parts), nowMs), true,
            "目标拆成 " + parts.size + " 部分：" +
                parts.joinToString("、") { it.title })
    }

    /* ---------- 轮次 ---------- */

    /** 活跃时长折算：进行中/改进中期间的墙钟计入预算分钟。 */
    private fun foldActive(state: State, nowMs: Long): State {
        if (state.lastChangeMs <= 0 || nowMs <= state.lastChangeMs)
            return state.copy(lastChangeMs = maxOf(state.lastChangeMs, nowMs))
        val add = if (state.status == Status.RUNNING ||
            state.status == Status.IMPROVING)
            nowMs - state.lastChangeMs else 0
        return state.copy(activeMs = state.activeMs + add,
            lastChangeMs = nowMs)
    }

    private fun touch(state: State, nowMs: Long): State =
        foldActive(state, nowMs)

    /** 预算是否耗尽；返回 (状态, 说明)，没耗尽返回 null。 */
    fun budgetBlock(state: State, nowMs: Long): Pair<Status, String>? {
        val s = foldActive(state, nowMs)
        val sp = s.spec
        if (sp.budgetTokens > 0 && s.usedTokens >= sp.budgetTokens)
            return Status.QUOTA_WAIT to
                "词元预算用完（" + s.usedTokens + "/" +
                sp.budgetTokens + "），等额度恢复或说「恢复目标」强行继续"
        if (sp.budgetCostFen > 0 && s.usedCostFen >= sp.budgetCostFen)
            return Status.QUOTA_WAIT to
                "费用预算用完（" + fenText(s.usedCostFen) + "/" +
                fenText(sp.budgetCostFen) + "），等恢复或说「恢复目标」强行继续"
        if (sp.budgetMinutes > 0 &&
            s.activeMs >= sp.budgetMinutes * 60_000L)
            return Status.PAUSED to
                "时间预算用完（" + sp.budgetMinutes +
                " 分钟），已暂停，说「恢复目标」继续"
        return null
    }

    fun beginRound(state: State, nowMs: Long): Outcome {
        var s = foldActive(state, nowMs)
        if (s.status == Status.ACHIEVED) return Outcome(s, false,
            "目标已达成，不再开新轮")
        if (s.status !in listOf(Status.RUNNING, Status.IMPROVING))
            return Outcome(s, false, "目标现在是「" + s.status.label +
                "」，先说「恢复目标」再推进")
        if (s.round >= s.spec.maxRounds) {
            s = s.copy(status = Status.ROUNDS_EXHAUSTED,
                statusNote = "已用完 " + s.spec.maxRounds + " 轮")
            return Outcome(s, false,
                "轮数用完（" + s.round + "/" + s.spec.maxRounds +
                    "），还没达成。说「目标加轮到50轮」再继续，或「清除目标」")
        }
        budgetBlock(s, nowMs)?.let { (st, why) ->
            return Outcome(s.copy(status = st, statusNote = why),
                false, why)
        }
        s = s.copy(round = s.round + 1, status = Status.RUNNING,
            awaitingCheck = false, statusNote = "")
        return Outcome(s, true,
            "目标第 " + s.round + "/" + s.spec.maxRounds + " 轮开始")
    }

    /** 一句话改动摘要：只留第一句，超长截断明说。 */
    fun oneSentence(raw: String): String {
        val t = raw.trim().replace(cachedRegexGoalMode6, " ")
        val cut = t.indexOfFirst { it in "。！？.!?；;\n" }
        val first = if (cut >= 0) t.substring(0, cut + 1) else t
        return if (first.length <= 120) first
            else first.take(120) + "…"
    }

    fun recordRound(state: State, summary: String,
                    tokens: Long = 0, costFen: Long = 0,
                    nowMs: Long): Outcome {
        var s = foldActive(state, nowMs)
        if (s.status !in listOf(Status.RUNNING, Status.IMPROVING))
            return Outcome(s, false, "目标现在是「" + s.status.label +
                "」，不能记本轮改动")
        val clean = oneSentence(summary)
        if (clean.length < 2) return Outcome(s, false,
            "还差这轮改了什么，没记录。告诉我这轮改了什么就行，" +
                "比如修好了唤醒误触发")
        if (s.round < 1) {
            val b = beginRound(s, nowMs)
            if (!b.ok || b.state == null) return b
            s = b.state
        }
        val rec = RoundRec(s.round, clean, nowMs,
            tokens.coerceAtLeast(0), costFen.coerceAtLeast(0))
        val rounds = (s.rounds.filter { it.round != s.round } + rec)
            .sortedBy { it.round }.takeLast(MAX_ROUNDS_KEPT)
        s = s.copy(rounds = rounds, awaitingCheck = true,
            status = if (s.checks.isNotEmpty() &&
                s.doneCount < s.parts.size) Status.IMPROVING
                else Status.RUNNING)
        budgetBlock(s, nowMs)?.let { (st, why) ->
            s = s.copy(status = st, statusNote = why)
            return Outcome(s, true,
                "已记第 " + s.round + " 轮：" + clean + "。" + why)
        }
        return Outcome(s, true,
            "已记第 " + s.round + "/" + s.spec.maxRounds +
                " 轮改动：" + clean + "。说「检查目标」单独检查确认进度")
    }

    /** 模型自报完成：只记待检查，绝不达成。 */
    fun modelClaim(state: State, claim: String, nowMs: Long): Outcome {
        val s = foldActive(state, nowMs)
        if (s.status == Status.ACHIEVED) return Outcome(s, true,
            "目标已经检查确认达成")
        val next = s.copy(awaitingCheck = true,
            modelClaim = oneSentence(claim).take(200),
            status = if (s.status == Status.RUNNING)
                Status.IMPROVING else s.status,
            statusNote = "模型自报完成，未经单独检查不算数")
        return Outcome(next, true,
            "已记下自报完成，但不算达成——说「检查目标」单独检查" +
                "（部分全完成+有证据" +
                (if (s.spec.checkCommand.isNotBlank())
                    "+检查命令通过" else "") + "）才算")
    }

    /* ---------- 单独检查确认 ---------- */

    fun applyCheck(state: State, verdict: Verdict,
                   nowMs: Long): Outcome {
        var s = foldActive(state, nowMs)
        if (s.status == Status.ACHIEVED) return Outcome(s, true,
            "目标已经检查确认达成")
        val parts = verdict.parts
            .map { it.copy(title = it.title.trim().take(80),
                evidence = it.evidence.trim().take(300)) }
            .filter { it.title.isNotEmpty() }
            .distinctBy { it.title }
        if (parts.size !in MIN_PARTS..MAX_PARTS) return Outcome(s,
            false, "检查拆分须 " + MIN_PARTS + "-" + MAX_PARTS +
                " 部分，这次检查给出 " + parts.size +
                " 部分，检查作废、未确认完成")
        val done = parts.count { it.done }
        val missingEvidence = parts.filter {
            it.done && it.evidence.isBlank() }
        val cmdOk = s.spec.checkCommand.isBlank() ||
            verdict.commandPassed == true
        val achieved = done == parts.size &&
            missingEvidence.isEmpty() && cmdOk
        val nextText = when {
            achieved -> "目标达成，不用再推进"
            missingEvidence.isNotEmpty() ->
                "补证据：「" + missingEvidence.joinToString("、") {
                    it.title } + "」说完成但没证据，不算数"
            s.spec.checkCommand.isNotBlank() &&
                verdict.commandPassed != true ->
                "检查命令没通过，先修到命令通过：" +
                    verdict.commandNote.take(160)
            verdict.next.isNotBlank() -> verdict.next.trim().take(300)
            else -> parts.firstOrNull { !it.done }
                ?.let { "先做「" + it.title + "」" } ?: "继续推进"
        }
        val rec = CheckRec(
            round = maxOf(s.round, 1), atMs = nowMs,
            now = verdict.now.trim().take(400)
                .ifBlank { "检查未说明现状" },
            improved = verdict.improved.trim().take(400)
                .ifBlank { "无" },
            next = nextText, doneCount = done, total = parts.size,
            commandPassed = if (s.spec.checkCommand.isBlank()) null
                else verdict.commandPassed,
            note = verdict.commandNote.trim().take(300))
        val status = when {
            achieved -> Status.ACHIEVED
            verdict.needsUser -> Status.NEEDS_USER
            s.round >= s.spec.maxRounds -> Status.ROUNDS_EXHAUSTED
            else -> Status.IMPROVING
        }
        s = s.copy(parts = parts, status = status,
            checks = (s.checks + rec).takeLast(MAX_CHECKS_KEPT),
            awaitingCheck = false,
            statusNote = if (achieved) "单独检查确认完成" else "")
        val head = if (achieved)
            "✅ 检查确认：目标已达成（" + done + "/" + parts.size +
                " 部分全完成且有证据" +
                (if (s.spec.checkCommand.isNotBlank())
                    "，检查命令通过" else "") + "）"
            else "检查结果：完成 " + done + "/" + parts.size +
                " 部分，状态「" + status.label + "」"
        return Outcome(s, true, head + "\n现在：" + rec.now +
            "\n已改进：" + rec.improved +
            "\n下一步：" + rec.next)
    }

    /* ---------- 暂停 / 停 / 恢复 / 额度 ---------- */

    fun pause(state: State, nowMs: Long): Outcome {
        val s = foldActive(state, nowMs)
        if (s.status == Status.ACHIEVED) return Outcome(s, false,
            "目标已达成，不用暂停")
        return Outcome(s.copy(status = Status.PAUSED,
            statusNote = "你暂停的"), true,
            "目标已暂停（第 " + s.round + "/" + s.spec.maxRounds +
                " 轮、完成 " + s.doneCount + "/" + s.parts.size +
                " 部分都保留），说「恢复目标」接着来")
    }

    fun stop(state: State, nowMs: Long): Outcome {
        val s = foldActive(state, nowMs)
        if (s.status == Status.ACHIEVED) return Outcome(s, false,
            "目标已达成，不用停")
        return Outcome(s.copy(status = Status.STOPPED,
            statusNote = "你停掉的"), true,
            "目标已停（轮数、部分、检查记录都保留），" +
                "说「恢复目标」可接着推进，「清除目标」彻底删掉")
    }

    /**
     * 恢复：暂停/已停/额度等待/需要你 都可恢复，保留轮数部分历史。
     * 额度等待未到恢复时刻且非强行（force）时拒绝并报剩余。
     * 轮数用完不能直接恢复，须先加轮。
     */
    fun resume(state: State, nowMs: Long,
               force: Boolean = false): Outcome {
        val s = foldActive(state, nowMs)
        return when (s.status) {
            Status.ACHIEVED -> Outcome(s, false,
                "目标已达成，要定新目标说「设定目标 …」")
            Status.RUNNING, Status.IMPROVING -> Outcome(s, true,
                "目标本来就在推进（第 " + s.round + "/" +
                    s.spec.maxRounds + " 轮）")
            Status.ROUNDS_EXHAUSTED -> Outcome(s, false,
                "轮数用完了，先说「目标加轮到50轮」再恢复")
            Status.QUOTA_WAIT ->
                if (!force && s.quotaResumeAtMs > nowMs) {
                    val mins = (s.quotaResumeAtMs - nowMs + 59_999) /
                        60_000
                    Outcome(s, false,
                        "额度还没恢复，预计还要约 " + mins +
                            " 分钟；你亲口说「恢复目标」可强行继续")
                } else Outcome(s.copy(
                    status = if (s.checks.isEmpty()) Status.RUNNING
                        else Status.IMPROVING,
                    quotaResumeAtMs = 0, statusNote = ""), true,
                    resumeText(s))
            else -> Outcome(s.copy(
                status = if (s.checks.isEmpty()) Status.RUNNING
                    else Status.IMPROVING,
                statusNote = ""), true, resumeText(s))
        }
    }

    private fun resumeText(s: State): String =
        "目标已恢复：第 " + s.round + "/" + s.spec.maxRounds +
            " 轮，完成 " + s.doneCount + "/" + s.parts.size +
            " 部分，历史记录都在" +
            (s.checks.lastOrNull()?.let {
                "。上次检查下一步：" + it.next } ?: "")

    fun extendRounds(state: State, newMax: Int,
                     nowMs: Long): Outcome {
        val s = foldActive(state, nowMs)
        val target = newMax.coerceIn(1, MAX_ROUNDS_LIMIT)
        if (target <= s.round) return Outcome(s, false,
            "已经用了 " + s.round + " 轮，新上限须大于它（最高 " +
                MAX_ROUNDS_LIMIT + "）")
        if (target <= s.spec.maxRounds &&
            s.status != Status.ROUNDS_EXHAUSTED) return Outcome(s,
            false, "现在上限就是 " + s.spec.maxRounds + " 轮，没改动")
        val next = s.copy(spec = s.spec.copy(maxRounds = target),
            status = if (s.status == Status.ROUNDS_EXHAUSTED)
                Status.IMPROVING else s.status, statusNote = "")
        return Outcome(next, true,
            "轮数上限改到 " + target + " 轮（已用 " + s.round +
                " 轮）" + if (s.status == Status.ROUNDS_EXHAUSTED)
                "，已恢复推进" else "")
    }

    fun quotaExhausted(state: State, resumeAtMs: Long,
                       note: String, nowMs: Long): Outcome {
        val s = foldActive(state, nowMs)
        if (s.status == Status.ACHIEVED) return Outcome(s, true,
            "目标已达成")
        val next = s.copy(status = Status.QUOTA_WAIT,
            quotaResumeAtMs = resumeAtMs,
            statusNote = note.trim().take(200)
                .ifBlank { "额度耗尽，等恢复" })
        return Outcome(next, true,
            "额度耗尽，目标暂停等恢复（第 " + s.round + "/" +
                s.spec.maxRounds + " 轮进度保留）" +
                if (resumeAtMs > nowMs) "，预计约 " +
                    ((resumeAtMs - nowMs + 59_999) / 60_000) +
                    " 分钟后可恢复" else "，恢复后说「恢复目标」")
    }

    fun needsUser(state: State, reason: String,
                  nowMs: Long): Outcome {
        val s = foldActive(state, nowMs)
        if (s.status == Status.ACHIEVED) return Outcome(s, false,
            "目标已达成")
        return Outcome(s.copy(status = Status.NEEDS_USER,
            statusNote = reason.trim().take(200)), true,
            "目标需要你：" + reason.trim().take(200) +
                "。处理完说「恢复目标」")
    }

    /* ---------- 文案 ---------- */

    fun fenText(fen: Long): String =
        if (fen % 100 == 0L) (fen / 100).toString() + "元"
        else String.format("%.2f元", fen / 100.0)

    fun budgetText(state: State): String {
        val sp = state.spec
        val bits = mutableListOf<String>()
        if (sp.budgetTokens > 0) bits += "词元预算 " +
            state.usedTokens + "/" + sp.budgetTokens
        if (sp.budgetCostFen > 0) bits += "费用预算 " +
            fenText(state.usedCostFen) + "/" + fenText(sp.budgetCostFen)
        if (sp.budgetMinutes > 0) bits += "时间预算 " +
            (state.activeMs / 60_000) + "/" + sp.budgetMinutes + "分钟"
        if (sp.checkCommand.isNotBlank())
            bits += "检查命令：" + sp.checkCommand.take(80)
        return if (bits.isEmpty()) ""
            else "（" + bits.joinToString("；") + "）"
    }

    /** 状态条一行：状态/轮数/部分/待检查/预算，挤不下先保状态轮数。 */
    fun statusBarText(state: State): String {
        val sb = StringBuilder("🎯 目标·")
        sb.append(state.status.label)
        sb.append(" 第").append(state.round).append("/")
            .append(state.spec.maxRounds).append("轮")
        if (state.parts.isNotEmpty()) sb.append(" · 完成")
            .append(state.doneCount).append("/")
            .append(state.parts.size).append("部分")
        if (state.awaitingCheck &&
            state.status != Status.ACHIEVED) sb.append(" · 待检查")
        sb.append(" · ").append(state.spec.goal.take(40))
        return sb.toString()
    }

    /** 检查记录：最新在前，每条带现在/已改进/完成/下一步。 */
    fun checkHistoryText(state: State, limit: Int = 10): String {
        if (state.checks.isEmpty())
            return "还没有检查记录。说「检查目标」做第一次单独检查" +
                "（会把目标拆 " + MIN_PARTS + "-" + MAX_PARTS + " 部分）"
        val sb = StringBuilder("检查记录（最新在前，共 " +
            state.checks.size + " 次）：")
        state.checks.asReversed().take(limit).forEach { c ->
            sb.append("\n· 第").append(c.round).append("轮检查")
                .append(" 完成 ").append(c.doneCount).append("/")
                .append(c.total)
            if (c.commandPassed != null) sb.append(" 命令")
                .append(if (c.commandPassed) "通过" else "未通过")
            sb.append("\n  现在：").append(c.now)
                .append("\n  已改进：").append(c.improved)
                .append("\n  下一步：").append(c.next)
        }
        if (state.checks.size > limit) sb.append("\n…只列最近 ")
            .append(limit).append(" 次")
        return sb.toString()
    }

    fun detailText(state: State): String {
        val sb = StringBuilder()
        sb.append(statusBarText(state))
        sb.append("\n完成样子：").append(state.spec.doneLooksLike)
        sb.append(budgetText(state))
        if (state.statusNote.isNotBlank())
            sb.append("\n说明：").append(state.statusNote)
        if (state.parts.isNotEmpty()) {
            sb.append("\n部分：")
            state.parts.forEach { p ->
                sb.append("\n").append(if (p.done) "✓ " else "○ ")
                    .append(p.title)
                if (p.evidence.isNotBlank())
                    sb.append("（证据：").append(p.evidence.take(120))
                        .append("）")
            }
        } else sb.append("\n部分：还没拆，第一次「检查目标」时拆 " +
            MIN_PARTS + "-" + MAX_PARTS + " 部分")
        state.rounds.lastOrNull()?.let {
            sb.append("\n最近一轮：第").append(it.round)
                .append("轮 ").append(it.summary)
        }
        sb.append("\n").append(checkHistoryText(state, 3))
        return sb.toString()
    }

    /** 每轮注入执行模型的提醒：推进+记一句话+不许自报完成。 */
    fun hintForModel(state: State): String {
        if (state.status == Status.ACHIEVED) return ""
        val next = state.checks.lastOrNull()?.next.orEmpty()
        return "目标模式「" + state.status.label + "」第 " +
            state.round + "/" + state.spec.maxRounds + " 轮：目标「" +
            state.spec.goal.take(200) + "」，完成样子「" +
            state.spec.doneLooksLike.take(200) + "」" +
            (if (state.parts.isNotEmpty()) "，已完成 " +
                state.doneCount + "/" + state.parts.size + " 部分" else "") +
            (if (next.isNotBlank()) "，检查给的下一步：" +
                next.take(160) else "") +
            "。朝目标推进；这轮做完用 goal_plan 工具记「本轮改动：一句话」；" +
            "不许自报完成，完成由单独检查确认（检查目标）。"
    }

    /* ---------- 检查提示与解析 ---------- */

    /**
     * 单独检查的提示：不带执行模型的自报结论当证据，
     * 轮次摘要只当「声称做过」要核对。无检查命令时检查是
     * 单独模型核对记录，不是真机验证——工具层回执会明说。
     */
    fun checkerPrompt(state: State, commandOutput: String): String {
        val sb = StringBuilder()
        sb.append("你是单独的检查员，只核查目标是否真达成，不替执行者说话。\n")
        sb.append("目标：").append(state.spec.goal).append("\n")
        sb.append("完成样子：").append(state.spec.doneLooksLike)
            .append("\n")
        if (state.parts.isEmpty()) sb.append(
            "先把目标拆成 " + MIN_PARTS + "-" + MAX_PARTS +
                " 个可核查的部分，再逐部分判定。\n")
        else {
            sb.append("已有部分（标题必须原样返回，不要改名增删）：\n")
            state.parts.forEach {
                sb.append("- ").append(it.title).append("\n") }
        }
        if (state.rounds.isNotEmpty()) {
            sb.append("执行者声称的每轮改动（只是声称，不是证据）：\n")
            state.rounds.takeLast(20).forEach {
                sb.append("第").append(it.round).append("轮：")
                    .append(it.summary).append("\n") }
        }
        state.checks.lastOrNull()?.let {
            sb.append("上次检查：完成 ").append(it.doneCount)
                .append("/").append(it.total).append("，现在：")
                .append(it.now).append("，下一步：").append(it.next)
                .append("\n")
        }
        if (commandOutput.isNotBlank()) sb.append(
            "检查命令真实输出：\n").append(commandOutput.take(24000))
            .append("\n")
        sb.append(
            "判定规矩：done=true 必须给具体证据（文件/命令输出/" +
                "可见结果），没证据就 done=false；拿不准算未完成；" +
                "需要用户拍板或提供东西时 needsUser=true。\n" +
                "只输出一个 JSON 对象，不要解释：\n" +
                "{\"parts\":[{\"title\":\"部分名\",\"done\":true," +
                "\"evidence\":\"证据\"}],\"now\":\"现在什么情况\"," +
                "\"improved\":\"比上次改进了什么\",\"next\":\"下一步做什么\"," +
                "\"needsUser\":false}")
        return sb.toString()
    }

    fun parseCheckerReply(text: String): Verdict? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val o = JSONObject(text.substring(start, end + 1))
            val arr = o.optJSONArray("parts") ?: return null
            val parts = mutableListOf<Part>()
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val title = p.optString("title").trim()
                if (title.isEmpty()) continue
                parts += Part(title, p.optBoolean("done", false),
                    p.optString("evidence").trim())
            }
            if (parts.isEmpty()) null else Verdict(
                parts = parts,
                now = o.optString("now").trim(),
                improved = o.optString("improved").trim(),
                next = o.optString("next").trim(),
                needsUser = o.optBoolean("needsUser", false))
        } catch (_: Exception) { null }
    }

    /* ---------- 序列化 ---------- */

    fun toJson(state: State): String {
        val sp = state.spec
        val o = JSONObject()
            .put("v", 1)
            .put("goal", sp.goal)
            .put("doneLooksLike", sp.doneLooksLike)
            .put("maxRounds", sp.maxRounds)
            .put("checkCommand", sp.checkCommand)
            .put("budgetTokens", sp.budgetTokens)
            .put("budgetCostFen", sp.budgetCostFen)
            .put("budgetMinutes", sp.budgetMinutes)
            .put("status", state.status.name)
            .put("round", state.round)
            .put("startedAtMs", state.startedAtMs)
            .put("activeMs", state.activeMs)
            .put("lastChangeMs", state.lastChangeMs)
            .put("statusNote", state.statusNote)
            .put("quotaResumeAtMs", state.quotaResumeAtMs)
            .put("awaitingCheck", state.awaitingCheck)
            .put("modelClaim", state.modelClaim)
        o.put("parts", JSONArray().also { arr ->
            state.parts.forEach { p -> arr.put(JSONObject()
                .put("title", p.title).put("done", p.done)
                .put("evidence", p.evidence)) }
        })
        o.put("rounds", JSONArray().also { arr ->
            state.rounds.forEach { r -> arr.put(JSONObject()
                .put("round", r.round).put("summary", r.summary)
                .put("atMs", r.atMs).put("tokens", r.tokens)
                .put("costFen", r.costFen)) }
        })
        o.put("checks", JSONArray().also { arr ->
            state.checks.forEach { c -> arr.put(JSONObject()
                .put("round", c.round).put("atMs", c.atMs)
                .put("now", c.now).put("improved", c.improved)
                .put("next", c.next).put("doneCount", c.doneCount)
                .put("total", c.total)
                .put("commandPassed",
                    c.commandPassed ?: JSONObject.NULL)
                .put("note", c.note)) }
        })
        return o.toString()
    }

    fun fromJson(raw: String?): State? {
        if (raw.isNullOrBlank()) return null
        return try {
            val o = JSONObject(raw)
            val goal = o.optString("goal").trim()
            if (goal.isEmpty()) return null
            val spec = Spec(
                goal = goal.take(4000),
                doneLooksLike = o.optString("doneLooksLike")
                    .ifBlank { goal }.take(4000),
                maxRounds = o.optInt("maxRounds", DEFAULT_MAX_ROUNDS)
                    .coerceIn(1, MAX_ROUNDS_LIMIT),
                checkCommand = o.optString("checkCommand").take(2000),
                budgetTokens = o.optLong("budgetTokens")
                    .coerceAtLeast(0),
                budgetCostFen = o.optLong("budgetCostFen")
                    .coerceAtLeast(0),
                budgetMinutes = o.optInt("budgetMinutes")
                    .coerceAtLeast(0))
            val status = runCatching {
                Status.valueOf(o.optString("status"))
            }.getOrDefault(Status.PAUSED)
            fun parts(): List<Part> {
                val arr = o.optJSONArray("parts") ?: return emptyList()
                return (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { p ->
                        val t = p.optString("title").trim()
                        if (t.isEmpty()) null else Part(t.take(80),
                            p.optBoolean("done", false),
                            p.optString("evidence").take(300))
                    }
                }.take(MAX_PARTS)
            }
            fun rounds(): List<RoundRec> {
                val arr = o.optJSONArray("rounds") ?: return emptyList()
                return (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { r ->
                        RoundRec(r.optInt("round"),
                            r.optString("summary").take(200),
                            r.optLong("atMs"),
                            r.optLong("tokens").coerceAtLeast(0),
                            r.optLong("costFen").coerceAtLeast(0))
                    }
                }.takeLast(MAX_ROUNDS_KEPT)
            }
            fun checks(): List<CheckRec> {
                val arr = o.optJSONArray("checks") ?: return emptyList()
                return (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { c ->
                        CheckRec(c.optInt("round"), c.optLong("atMs"),
                            c.optString("now").take(400),
                            c.optString("improved").take(400),
                            c.optString("next").take(300),
                            c.optInt("doneCount"), c.optInt("total"),
                            if (c.isNull("commandPassed")) null
                                else c.optBoolean("commandPassed", false),
                            c.optString("note").take(300))
                    }
                }.takeLast(MAX_CHECKS_KEPT)
            }
            State(spec, status,
                round = o.optInt("round").coerceIn(0, MAX_ROUNDS_LIMIT),
                parts = parts(), rounds = rounds(), checks = checks(),
                startedAtMs = o.optLong("startedAtMs"),
                activeMs = o.optLong("activeMs").coerceAtLeast(0),
                lastChangeMs = o.optLong("lastChangeMs"),
                statusNote = o.optString("statusNote").take(200),
                quotaResumeAtMs = o.optLong("quotaResumeAtMs"),
                awaitingCheck = o.optBoolean("awaitingCheck", false),
                modelClaim = o.optString("modelClaim").take(200))
        } catch (_: Exception) { null }
    }
}
