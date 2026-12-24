package com.xlm.aperiolite

import com.xlm.aperiolite.core.GoalMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 目标模式：设目标/轮数/预算/拆部分/每轮一句话/单独检查确认/
 * 暂停停恢复/额度等待。铁律：模型自报永不达成，只有检查
 * （部分全完成+证据+命令通过）才达成。
 */
class GoalModeTest {

    private fun state(
        maxRounds: Int = 20, checkCommand: String = "",
        budgetTokens: Long = 0, budgetCostFen: Long = 0,
        budgetMinutes: Int = 0
    ): GoalMode.State = GoalMode.create(
        GoalMode.Spec("把唤醒修好", "喊小欧小欧能唤醒", maxRounds,
            checkCommand, budgetTokens, budgetCostFen, budgetMinutes),
        1000L).state!!

    private fun verdict(
        parts: List<GoalMode.Part>, needsUser: Boolean = false,
        commandPassed: Boolean? = null
    ) = GoalMode.Verdict(parts, "现在还差一点", "修了误触发",
        "先做剩下的", needsUser, commandPassed, "")

    private fun doneParts() = listOf(
        GoalMode.Part("能唤醒", true, "真机喊了三次都醒"),
        GoalMode.Part("不误触发", true, "放视频十分钟没醒"))

    @Test
    fun createDefaultsAndClamp() {
        val s = state()
        assertEquals(20, s.spec.maxRounds)
        assertEquals(GoalMode.Status.RUNNING, s.status)
        // 轮数硬上限已放宽到 10000，用户设 500 轮照算
        val over = GoalMode.create(
            GoalMode.Spec("目标x", "", 500), 0L)
        assertTrue(over.ok)
        assertEquals(500, over.state!!.spec.maxRounds)
        // 完成样子没填用目标本身，不编
        assertEquals("目标x", over.state.spec.doneLooksLike)
        assertFalse(GoalMode.create(
            GoalMode.Spec("好", ""), 0L).ok)
    }

    @Test
    fun parseSpecFull() {
        val sp = GoalMode.parseSpec(
            "设定目标 把唤醒修好；完成样子：喊小欧小欧能唤醒；" +
                "最多30轮；检查命令：test -f /sdcard/a.txt && echo ok；" +
                "预算词元50,000；预算费用5元；预算时间60分钟")
        assertEquals("把唤醒修好", sp.goal)
        assertEquals("喊小欧小欧能唤醒", sp.doneLooksLike)
        assertEquals(30, sp.maxRounds)
        assertEquals("test -f /sdcard/a.txt && echo ok",
            sp.checkCommand)
        assertEquals(50000L, sp.budgetTokens)
        assertEquals(500L, sp.budgetCostFen)
        assertEquals(60, sp.budgetMinutes)
        // 没写轮数默认 20
        assertEquals(20, GoalMode.parseSpec("设定目标 修好它")
            .maxRounds)
    }

    @Test
    fun classifyCommands() {
        assertEquals(GoalMode.Cmd.SET,
            GoalMode.classify("设定目标 修好唤醒"))
        assertEquals(GoalMode.Cmd.CHECK,
            GoalMode.classify("检查目标"))
        // 用户说完成也走检查，不直接达成
        assertEquals(GoalMode.Cmd.CHECK,
            GoalMode.classify("完成目标"))
        assertEquals(GoalMode.Cmd.PAUSE,
            GoalMode.classify("暂停目标"))
        assertEquals(GoalMode.Cmd.RESUME,
            GoalMode.classify("恢复目标"))
        assertEquals(GoalMode.Cmd.STOP,
            GoalMode.classify("停掉目标"))
        assertEquals(GoalMode.Cmd.RECORD,
            GoalMode.classify("本轮改动：修了误触发"))
        assertEquals(GoalMode.Cmd.HISTORY,
            GoalMode.classify("检查记录"))
        assertEquals(GoalMode.Cmd.CLEAR,
            GoalMode.classify("清除目标"))
        assertEquals(GoalMode.Cmd.EXTEND,
            GoalMode.classify("目标加轮到50轮"))
    }

    @Test
    fun modelClaimNeverAchieves() {
        var s = state()
        s = GoalMode.recordRound(s, "修了误触发。还顺手改了别的",
            nowMs = 2000L).state!!
        // 一句话：只留第一句
        assertEquals("修了误触发。", s.rounds[0].summary)
        val claim = GoalMode.modelClaim(s, "我已完成目标", 3000L)
        assertTrue(claim.ok)
        assertFalse(claim.state!!.status ==
            GoalMode.Status.ACHIEVED)
        assertTrue(claim.state.awaitingCheck)
        assertTrue(claim.message.contains("不算达成"))
    }

    @Test
    fun checkAchievesOnlyWithEvidenceAndCommand() {
        var s = state(checkCommand = "echo ok")
        s = GoalMode.recordRound(s, "都做完了", nowMs = 2000L).state!!
        // 命令没通过：全完成也不达成
        var out = GoalMode.applyCheck(s,
            verdict(doneParts(), commandPassed = false), 3000L)
        assertEquals(GoalMode.Status.IMPROVING, out.state!!.status)
        assertTrue(out.state.checks.last().next.contains("检查命令"))
        // 没证据：不达成
        out = GoalMode.applyCheck(out.state, verdict(listOf(
            GoalMode.Part("能唤醒", true, ""),
            GoalMode.Part("不误触发", true, "有证据")),
            commandPassed = true), 4000L)
        assertEquals(GoalMode.Status.IMPROVING, out.state!!.status)
        assertTrue(out.state.checks.last().next.contains("补证据"))
        // 全完成+证据+命令通过：达成
        out = GoalMode.applyCheck(out.state,
            verdict(doneParts(), commandPassed = true), 5000L)
        assertEquals(GoalMode.Status.ACHIEVED, out.state!!.status)
        assertTrue(out.message.contains("检查确认"))
        // 达成后不能再开轮/改部分
        assertFalse(GoalMode.beginRound(out.state, 6000L).ok)
    }

    @Test
    fun checkSplitRangeAndNeedsUser() {
        val s = state()
        // 拆分范围已放宽 1-64：0 部分/65 部分作废，
        // 1 部分/9 部分照常算数（旧 2-8 限制已删）
        assertFalse(GoalMode.applyCheck(s, verdict(
            emptyList()), 2000L).ok)
        assertFalse(GoalMode.applyCheck(s, verdict(
            (1..65).map { GoalMode.Part("部分$it") }), 2000L).ok)
        assertTrue(GoalMode.applyCheck(s, verdict(listOf(
            GoalMode.Part("只有一个", true, "证据"))), 2000L).ok)
        assertTrue(GoalMode.applyCheck(s, verdict(
            (1..9).map { GoalMode.Part("部分$it") }), 2000L).ok)
        // 需要你
        val out = GoalMode.applyCheck(s, verdict(listOf(
            GoalMode.Part("能唤醒", true, "证据"),
            GoalMode.Part("不误触发")), needsUser = true), 2000L)
        assertEquals(GoalMode.Status.NEEDS_USER, out.state!!.status)
        // 恢复保留轮数部分
        val back = GoalMode.resume(out.state, 3000L)
        assertTrue(back.ok)
        assertEquals(2, back.state!!.parts.size)
        assertEquals(1, back.state.doneCount)
    }

    @Test
    fun roundsExhaustedThenExtend() {
        var s = state(maxRounds = 2)
        s = GoalMode.recordRound(s, "第一轮", nowMs = 2000L).state!!
        s = GoalMode.beginRound(s, 3000L).state!!
        s = GoalMode.recordRound(s, "第二轮", nowMs = 4000L).state!!
        val check = GoalMode.applyCheck(s, verdict(listOf(
            GoalMode.Part("能唤醒", true, "证据"),
            GoalMode.Part("不误触发"))), 5000L)
        assertEquals(GoalMode.Status.ROUNDS_EXHAUSTED,
            check.state!!.status)
        // 轮数用完不能直接恢复
        assertFalse(GoalMode.resume(check.state, 6000L).ok)
        val ext = GoalMode.extendRounds(check.state, 50, 6000L)
        assertTrue(ext.ok)
        assertEquals(GoalMode.Status.IMPROVING, ext.state!!.status)
        assertEquals(2, ext.state.round)
        assertEquals(2, ext.state.rounds.size)
    }

    @Test
    fun pauseStopResumeKeepsHistory() {
        var s = state()
        s = GoalMode.recordRound(s, "第一轮改动", nowMs = 2000L).state!!
        s = GoalMode.applyCheck(s, verdict(listOf(
            GoalMode.Part("能唤醒", true, "证据"),
            GoalMode.Part("不误触发"))), 3000L).state!!
        val paused = GoalMode.pause(s, 4000L).state!!
        assertEquals(GoalMode.Status.PAUSED, paused.status)
        // 暂停时不能记轮次
        assertFalse(GoalMode.recordRound(paused, "偷跑",
            nowMs = 5000L).ok)
        val stopped = GoalMode.stop(paused, 5000L).state!!
        assertEquals(GoalMode.Status.STOPPED, stopped.status)
        val back = GoalMode.resume(stopped, 6000L)
        assertTrue(back.ok)
        assertEquals(1, back.state!!.round)
        assertEquals(1, back.state.checks.size)
        assertEquals(1, back.state.rounds.size)
        assertTrue(back.message.contains("上次检查下一步"))
    }

    @Test
    fun budgetQuotaWaitAndRecover() {
        var s = state(budgetTokens = 10000)
        val out = GoalMode.recordRound(s, "大改一轮",
            tokens = 12000, nowMs = 2000L)
        assertEquals(GoalMode.Status.QUOTA_WAIT, out.state!!.status)
        assertTrue(out.message.contains("词元预算用完"))
        // 额度等待：未到点非强行不恢复，强行可恢复
        val wait = GoalMode.quotaExhausted(out.state,
            resumeAtMs = 2000L + 30 * 60_000L, "429", 2000L).state!!
        assertFalse(GoalMode.resume(wait, 3000L).ok)
        assertTrue(GoalMode.resume(wait, 3000L, force = true).ok)
        assertTrue(GoalMode.resume(wait,
            2000L + 31 * 60_000L).ok)
        // 费用预算
        s = state(budgetCostFen = 500)
        val cost = GoalMode.recordRound(s, "花钱了",
            costFen = 600, nowMs = 2000L)
        assertEquals(GoalMode.Status.QUOTA_WAIT, cost.state!!.status)
        // 时间预算 -> 暂停
        s = state(budgetMinutes = 1)
        val time = GoalMode.recordRound(s, "慢慢改",
            nowMs = 1000L + 2 * 60_000L)
        assertEquals(GoalMode.Status.PAUSED, time.state!!.status)
    }

    @Test
    fun checkHistoryLatestFirst() {
        var s = state()
        s = GoalMode.recordRound(s, "第一轮", nowMs = 2000L).state!!
        s = GoalMode.applyCheck(s, GoalMode.Verdict(listOf(
            GoalMode.Part("能唤醒"), GoalMode.Part("不误触发")),
            "刚开始", "无", "先修唤醒"), 3000L).state!!
        s = GoalMode.beginRound(s, 4000L).state!!
        s = GoalMode.recordRound(s, "第二轮", nowMs = 5000L).state!!
        s = GoalMode.applyCheck(s, GoalMode.Verdict(listOf(
            GoalMode.Part("能唤醒", true, "证据"),
            GoalMode.Part("不误触发")),
            "醒了", "能唤醒了", "治误触发"), 6000L).state!!
        val hist = GoalMode.checkHistoryText(s)
        assertTrue(hist.indexOf("治误触发") <
            hist.indexOf("先修唤醒"))
        assertTrue(hist.contains("现在：醒了"))
        assertTrue(hist.contains("已改进：能唤醒了"))
        assertTrue(hist.contains("完成 1/2"))
        assertTrue(hist.contains("下一步：治误触发"))
        // 状态条
        val bar = GoalMode.statusBarText(s)
        assertTrue(bar.contains("改进中"))
        assertTrue(bar.contains("第2/20轮"))
        assertTrue(bar.contains("完成1/2部分"))
    }

    @Test
    fun checkerPromptAndParse() {
        var s = state(checkCommand = "echo ok")
        s = GoalMode.modelClaim(s, "我完成了", 2000L).state!!
        val prompt = GoalMode.checkerPrompt(s, "ok")
        assertTrue(prompt.contains("拆成 1-64"))
        assertTrue(prompt.contains("检查命令真实输出"))
        // 自报结论不进检查提示当证据
        assertFalse(prompt.contains("我完成了"))
        val v = GoalMode.parseCheckerReply(
            "```json\n{\"parts\":[{\"title\":\"能唤醒\",\"done\":true," +
                "\"evidence\":\"真机三次\"},{\"title\":\"不误触发\"," +
                "\"done\":false,\"evidence\":\"\"}],\"now\":\"还差误触发\"," +
                "\"improved\":\"能醒了\",\"next\":\"治误触发\"," +
                "\"needsUser\":false}\n```")
        assertNotNull(v)
        assertEquals(2, v!!.parts.size)
        assertTrue(v.parts[0].done)
        assertNull(GoalMode.parseCheckerReply("我觉得完成了"))
        assertNull(GoalMode.parseCheckerReply("{\"parts\":[]}"))
    }

    @Test
    fun serializationRoundTrip() {
        var s = state(checkCommand = "echo ok",
            budgetTokens = 50000, budgetCostFen = 500,
            budgetMinutes = 60)
        s = GoalMode.recordRound(s, "第一轮", tokens = 3000,
            costFen = 50, nowMs = 2000L).state!!
        s = GoalMode.applyCheck(s,
            verdict(doneParts(), commandPassed = true), 3000L).state!!
        val back = GoalMode.fromJson(GoalMode.toJson(s))
        assertNotNull(back)
        assertEquals(GoalMode.Status.ACHIEVED, back!!.status)
        assertEquals(3000L, back.usedTokens)
        assertEquals(50L, back.usedCostFen)
        assertEquals("echo ok", back.spec.checkCommand)
        assertEquals(2, back.parts.size)
        assertEquals(1, back.checks.size)
        assertEquals(true, back.checks[0].commandPassed)
        assertNull(GoalMode.fromJson(""))
        assertNull(GoalMode.fromJson("不是json"))
        assertNull(GoalMode.fromJson("{\"goal\":\"\"}"))
    }

    @Test
    fun hintForModelNoSelfReport() {
        val s = state()
        val hint = GoalMode.hintForModel(s)
        assertTrue(hint.contains("不许自报完成"))
        assertTrue(hint.contains("本轮改动"))
        val achieved = GoalMode.applyCheck(s,
            verdict(doneParts()), 2000L).state!!
        assertEquals("", GoalMode.hintForModel(achieved))
    }
}
