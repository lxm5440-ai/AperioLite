package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.core.GoalMode
import com.xlm.aperiolite.core.OneShotChat
import com.xlm.aperiolite.data.Store
import java.io.File

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexGoalModeRunner1 by lazy { Regex("(\\d+)\\s*轮") }
private val cachedRegexGoalModeRunner2 by lazy { Regex("词元\\s*([\\d,]+)") }
private val cachedRegexGoalModeRunner3 by lazy { Regex("费用\\s*([\\d.]+)\\s*元") }

/**
 * 目标模式落盘 + 单独检查执行（状态机在 core/GoalMode.kt）。
 *
 * 检查是单独一次模型调用（检查员提示，不带执行者自报结论），
 * 设了检查命令时先真跑命令：只自动跑终端判 SAFE 的命令，
 * 需确认/毁灭性的不自动跑、转「需要你」明说；命令没通过，
 * 检查模型说全完成也不算达成（GoalMode.applyCheck 硬拦）。
 * 无检查命令时检查只是单独模型核对记录，不是真机验证，
 * 回执明说，不冒充。
 *
 * 自动多轮驱动聊天的入口没开（主流水线单飞+并行改动），
 * 这里只做设目标/记轮次/检查/暂停恢复的真入口。
 */
object GoalModeRunner {

    private const val KEY = "goal_mode_state"
    const val AUTO_LOOP_NOTE =
        "（自动多轮连跑的入口还没开：现在是每轮正常对话推进，" +
            "说「检查目标」单独检查确认；状态条和记录都真保存）"

    private fun sp(ctx: Context) = ctx.applicationContext
        .getSharedPreferences("lite", Context.MODE_PRIVATE)

    fun load(ctx: Context): GoalMode.State? =
        GoalMode.fromJson(sp(ctx).getString(KEY, null))

    /** 保存并同步旧 ap1_goal（其它地方读它注入/显示）。 */
    fun save(ctx: Context, state: GoalMode.State?): Boolean {
        val e = sp(ctx).edit()
        if (state == null) {
            e.remove(KEY).putString("ap1_goal", "")
        } else {
            e.putString(KEY, GoalMode.toJson(state))
            e.putString("ap1_goal",
                if (state.status == GoalMode.Status.ACHIEVED) ""
                else state.spec.goal)
        }
        return e.commit()
    }

    private fun persist(ctx: Context,
                        out: GoalMode.Outcome): ToolResult {
        val st = out.state
        if (st != null && !save(ctx, st))
            return ToolResult(false, "目标状态保存失败，未改动")
        return ToolResult(out.ok, out.message)
    }

    private fun noGoal(ctx: Context): ToolResult {
        val legacy = Ap1State.goal(ctx)
        return ToolResult(true, if (legacy.isBlank())
            "当前没有设定目标。例：「设定目标 把唤醒修好；" +
                "完成样子：喊小欧小欧能唤醒；最多20轮」"
            else "旧目标「" + legacy.take(160) +
                "」还没进目标模式（无轮数/检查记录）。" +
                "重新说「设定目标 …；完成样子：…」启用检查确认")
    }

    /** goal_plan 工具的目标部分入口；计划模式仍在原工具里。 */
    fun handle(ctx: Context, text: String): ToolResult {
        val now = System.currentTimeMillis()
        val cmd = GoalMode.classify(text)
        if (cmd == GoalMode.Cmd.SET) {
            val out = GoalMode.create(GoalMode.parseSpec(text), now)
            if (!out.ok || out.state == null)
                return ToolResult(false, out.message)
            val r = persist(ctx, out)
            return if (r.ok) ToolResult(true,
                r.text + "\n" + AUTO_LOOP_NOTE) else r
        }
        val state = load(ctx) ?: return noGoal(ctx)
        return when (cmd) {
            GoalMode.Cmd.VIEW -> ToolResult(true,
                GoalMode.detailText(state) + "\n" + AUTO_LOOP_NOTE)
            GoalMode.Cmd.HISTORY -> ToolResult(true,
                GoalMode.checkHistoryText(state))
            GoalMode.Cmd.PAUSE ->
                persist(ctx, GoalMode.pause(state, now))
            GoalMode.Cmd.STOP ->
                persist(ctx, GoalMode.stop(state, now))
            // 用户亲口恢复=强行（额度未到点也继续，责任明说在回执）
            GoalMode.Cmd.RESUME -> {
                val out = GoalMode.resume(state, now, force = true)
                val r = persist(ctx, out)
                if (r.ok && state.status ==
                    GoalMode.Status.QUOTA_WAIT &&
                    state.quotaResumeAtMs > now)
                    ToolResult(true, r.text +
                        "（额度预计还没恢复，你要求强行继续，" +
                        "再撞额度会再停等恢复）")
                else r
            }
            GoalMode.Cmd.EXTEND -> {
                val n = cachedRegexGoalModeRunner1.find(text)
                    ?.groupValues?.get(1)?.toIntOrNull()
                if (n == null) ToolResult(false,
                    "没说清加到几轮。例：「目标加轮到50轮」")
                else persist(ctx, GoalMode.extendRounds(state, n, now))
            }
            GoalMode.Cmd.RECORD -> {
                var summary = text
                listOf("本轮改动", "目标本轮", "记录本轮", "这轮改了")
                    .forEach { summary = summary.replace(it, " ") }
                summary = summary.trim().trim('：', ':', ' ')
                // 可选记账：「…（词元12000，费用0.5元）」认得出才记
                val tokens = cachedRegexGoalModeRunner2.find(text)
                    ?.groupValues?.get(1)?.replace(",", "")
                    ?.toLongOrNull() ?: 0
                val costFen = cachedRegexGoalModeRunner3
                    .find(text)?.groupValues?.get(1)?.toDoubleOrNull()
                    ?.let { (it * 100).toLong() } ?: 0
                persist(ctx, GoalMode.recordRound(
                    state, summary, tokens, costFen, now))
            }
            GoalMode.Cmd.CLAIM ->
                persist(ctx, GoalMode.modelClaim(state, text, now))
            GoalMode.Cmd.CHECK -> runCheck(ctx, state)
            GoalMode.Cmd.CLEAR ->
                if (save(ctx, null)) ToolResult(true,
                    "目标已清除（轮数/部分/检查记录一并删掉）")
                else ToolResult(false, "目标清除保存失败")
            else -> ToolResult(false,
                "没看懂要对目标做什么，未改动。例：「设定目标 …」" +
                    "「查看目标」「本轮改动：…」「检查目标」" +
                    "「暂停目标」「恢复目标」「停掉目标」「清除目标」")
        }
    }

    /**
     * 单独检查：先跑检查命令（若有），再单独调检查模型，
     * 最后 GoalMode.applyCheck 硬判定。任一步失败都明说
     * 未确认完成，绝不假报达成。阻塞调用，放后台线程。
     */
    fun runCheck(ctx: Context, state: GoalMode.State): ToolResult {
        val now = System.currentTimeMillis()
        if (state.status == GoalMode.Status.ACHIEVED)
            return ToolResult(true, "目标已经检查确认达成")
        var commandPassed: Boolean? = null
        var commandNote = ""
        var commandOutput = ""
        val cmd = state.spec.checkCommand
        if (cmd.isNotBlank()) {
            val (danger, reason) = TerminalEngine.dangerOf(cmd)
            if (danger != TerminalEngine.Danger.SAFE) {
                val out = GoalMode.needsUser(state,
                    "检查命令「" + cmd.take(80) + "」" +
                        if (danger == TerminalEngine.Danger.BLOCKED)
                            "是毁灭性命令（" + reason + "），不自动跑，换一条检查命令"
                        else "会改动东西（" + reason +
                            "），不自动跑；你确认安全就手动跑完再说检查目标，或换只读命令",
                    now)
                persist(ctx, out)
                return ToolResult(false, out.message +
                    "。未确认完成")
            }
            val r = TerminalEngine.run(ctx, cmd,
                ctx.filesDir ?: File("/"), 60)
            commandPassed = r.ok
            commandOutput = r.text.take(4000)
            commandNote = if (r.ok) "命令通过"
                else "命令未通过：" + r.text.take(200)
        }
        val reply = try {
            OneShotChat.chat(
                Store(ctx),
                GoalMode.checkerPrompt(state, commandOutput),
                token = null,
                system = "你是单独的检查员，只核查证据，不替执行者" +
                    "说话；拿不准算未完成。只输出要求的 JSON。",
                maxTokens = 1500, temperature = 0.1,
                callTimeoutSec = 120)
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            if (listOf("额度", "限流", "429", "quota", "rate")
                    .any { it in msg.lowercase() }) {
                val out = GoalMode.quotaExhausted(state, 0,
                    "检查时额度耗尽：" + msg.take(120), now)
                persist(ctx, out)
                return ToolResult(false, out.message +
                    "。这次检查没做成，未确认完成")
            }
            return ToolResult(false,
                "检查没做成（" + msg.take(160) +
                    "），未确认完成，状态没改")
        }
        val verdict = GoalMode.parseCheckerReply(reply)
            ?: return ToolResult(false,
                "检查模型没按格式回（拆部分/证据缺失），" +
                    "检查作废，未确认完成")
        val out = GoalMode.applyCheck(state, verdict.copy(
            commandPassed = commandPassed,
            commandNote = commandNote), System.currentTimeMillis())
        val r = persist(ctx, out)
        if (!r.ok) return r
        val honesty = if (cmd.isBlank())
            "\n（没设检查命令：这次是单独模型核对记录，" +
                "不是真机验证；要硬确认，设目标时加「检查命令：…」）"
            else ""
        return ToolResult(true, r.text + honesty)
    }
}
