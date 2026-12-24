package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.tools.ReadOnlySuccessClosure
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.TOOL_LEDGER_MARKER
import com.xlm.aperiolite.tools.TOOL_LOOP_NO_PROGRESS_HINT
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolLoopFingerprintWindow
import com.xlm.aperiolite.tools.ToolObservationLedger
import com.xlm.aperiolite.tools.ToolQueueOutcome
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.isToolLoopNoProgress
import com.xlm.aperiolite.core.SessionScope
import com.xlm.aperiolite.tools.ToolQueueItem
import com.xlm.aperiolite.tools.planToolLoopFallback
import com.xlm.aperiolite.tools.planToolLoopNext
import com.xlm.aperiolite.tools.planToolQueueFallback
import com.xlm.aperiolite.tools.resetToolLoopLedger
import com.xlm.aperiolite.tools.toolLoopObservation
import com.xlm.aperiolite.tools.toolLoopSignature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 融合外壳攒批（2026-12-24，未构建）：工具观察账本 +
 * 累计指纹 A-B-A 刹车 + 只读成功收口单一真源。
 * 模型是主、工具辅助：账本/指纹只记真结果与空转，
 * 不选工具、不设轮数上限，三例外确认不在本文件。
 */
class ToolLedgerFingerprint20261224Test {

    private class FakeTool(
        override val name: String,
        override val nameEn: String
    ) : Tool {
        override val description = "说明"
        override val paramsSchema =
            """{"type":"object","properties":{"text":{"type":"string"}}}"""
        override val risk: Risk = Risk.SAFE
        override fun match(text: String) = false
        override fun describe(text: String) = name
        override fun run(ctx: Context, text: String) =
            ToolResult(true, "ok")
    }

    private fun obs(name: String, ok: Boolean, text: String) =
        toolLoopObservation(listOf(Triple(name, ok, text)))

    @Test fun fingerprintWindowBrakesABA() {
        val window = ToolLoopFingerprintWindow()
        val sigA = toolLoopSignature(
            listOf("web_search" to "{\"q\":\"账本甲\"}"))
        val sigB = toolLoopSignature(
            listOf("web_search" to "{\"q\":\"账本乙\"}"))
        val obsA = obs("联网搜索", false, "网络没通甲")
        val obsB = obs("联网搜索", false, "网络没通乙")
        // A-B-A：只比上一轮时第三轮绕过，累计窗口刹得住
        assertFalse(window.checkAndRecord(sigA, obsA))
        assertFalse(window.checkAndRecord(sigB, obsB))
        assertTrue(window.checkAndRecord(sigA, obsA))
        // 结果真变了指纹就变，不误拦换方法/改参数
        assertFalse(window.checkAndRecord(
            sigA, obs("联网搜索", false, "这次是超时")))
    }

    @Test fun fingerprintWindowReadOnlySuccessABA() {
        val window = ToolLoopFingerprintWindow()
        val sigA = toolLoopSignature(
            listOf("system_status" to "查看我的设备信息"))
        val sigB = toolLoopSignature(
            listOf("datetime" to "现在几点"))
        // 只读成功收口：电量翻转不算新信息，A-B-A 也刹
        assertFalse(window.checkAndRecord(sigA,
            obs("系统状态", true, "电量 34%")))
        assertFalse(window.checkAndRecord(sigB,
            obs("时间日期", true, "20:41")))
        assertTrue(window.checkAndRecord(sigA,
            obs("系统状态", true, "电量 33%")))
    }

    @Test fun fingerprintWindowProgressNeverBrakes() {
        val window = ToolLoopFingerprintWindow()
        val sig = toolLoopSignature(
            listOf("media_next" to "下一首"))
        val done = obs("下一首", true, "已切歌")
        // 真动作成功重复是用户要的重复，不进窗口不刹车
        assertFalse(window.checkAndRecord(sig, done))
        assertFalse(window.checkAndRecord(sig, done))
        assertEquals(0, window.size)
    }

    @Test fun fingerprintWindowBoundedEvictsOldest() {
        val window = ToolLoopFingerprintWindow(maxEntries = 2)
        fun sig(q: String) = toolLoopSignature(
            listOf("web_search" to "{\"q\":\"$q\"}"))
        val fail = obs("联网搜索", false, "网络没通")
        assertFalse(window.checkAndRecord(sig("一"), fail))
        assertFalse(window.checkAndRecord(sig("二"), fail))
        assertFalse(window.checkAndRecord(sig("三"), fail))
        assertEquals(2, window.size)
        // 最旧的已被淘汰，再来不刹（窗口有界不无限记账）
        assertFalse(window.checkAndRecord(sig("一"), fail))
        assertTrue(window.checkAndRecord(sig("三"), fail))
    }

    @Test fun noProgressABAThroughCallerChaining() {
        // 接线方口径：每轮传上一轮签名/观察，第一轮传空
        val sigA = toolLoopSignature(
            listOf("web_search" to "{\"q\":\"链式甲\"}"))
        val sigB = toolLoopSignature(
            listOf("web_search" to "{\"q\":\"链式乙\"}"))
        val obsA = obs("联网搜索", false, "链式失败甲")
        val obsB = obs("联网搜索", false, "链式失败乙")
        assertFalse(isToolLoopNoProgress("", "", sigA, obsA))
        assertFalse(isToolLoopNoProgress(sigA, obsA, sigB, obsB))
        // A-B-A 第三轮刹车（以前只比上一轮放行）
        assertTrue(isToolLoopNoProgress(sigB, obsB, sigA, obsA))
        // 新任务第一轮传空上一轮：清旧账，不刹新任务
        assertFalse(isToolLoopNoProgress("", "", sigA, obsA))
        assertFalse(isToolLoopNoProgress(sigA, obsA, sigB, obsB))
    }

    @Test fun ledgerAccumulatesCompletedAndHistory() {
        val ledger = ToolObservationLedger()
        val sigA = toolLoopSignature(
            listOf("system_status" to "设备信息"))
        val e1 = ledger.append(1, sigA, listOf(
            Triple("系统状态", true, "电量 34%")))
        val e2 = ledger.append(2, toolLoopSignature(
            listOf("find_file" to "报告")), listOf(
            Triple("查找文件", true, "找到 报告.pdf"),
            Triple("联网搜索", false, "网络没通")))
        // role=tool 累计进历史，不再只塞 system 提示
        assertEquals("tool", e1.role)
        assertEquals(listOf("tool", "tool"),
            ledger.historyMessages().map { it.first })
        assertTrue("电量 34%" in
            ledger.historyMessages()[0].second)
        // 已完成累计只记真办成的，失败不冒充已完成
        assertEquals("系统状态、查找文件",
            ledger.completedSummary())
        assertEquals(listOf("查找文件"), e2.completed)
        // 成功只读收口名单累计，清单段明说不要再调
        assertEquals(listOf("system_status"),
            ledger.readOnlySucceededTools())
        val summary = ledger.renderSummary()
        assertTrue(summary.startsWith(TOOL_LEDGER_MARKER))
        assertTrue("本任务已完成：系统状态、查找文件" in summary)
        assertTrue("system_status" in summary)
    }

    @Test fun ledgerWouldBrakeABAAndTrimKeepsTotals() {
        val ledger = ToolObservationLedger(maxEntries = 2)
        val sigA = toolLoopSignature(
            listOf("web_search" to "{\"q\":\"账本预判甲\"}"))
        val sigB = toolLoopSignature(
            listOf("web_search" to "{\"q\":\"账本预判乙\"}"))
        val failA = listOf(Triple("联网搜索", false, "失败甲"))
        val failB = listOf(Triple("联网搜索", false, "失败乙"))
        ledger.append(1, sigA, failA)
        ledger.append(2, sigB, failB)
        // 入账前预判 A-B-A
        assertTrue(ledger.wouldBrake(
            sigA, toolLoopObservation(failA)))
        assertFalse(ledger.wouldBrake(sigA,
            toolLoopObservation(listOf(
                Triple("联网搜索", false, "换了个失败")))))
        // 条目淘汰不清已完成累计
        ledger.append(3, toolLoopSignature(
            listOf("find_file" to "甲")), listOf(
            Triple("查找文件", true, "找到甲")))
        ledger.append(4, toolLoopSignature(
            listOf("find_file" to "乙")), listOf(
            Triple("查找文件", true, "找到乙")))
        assertEquals(2, ledger.entries.size)
        assertEquals("查找文件×2", ledger.completedSummary())
    }

    @Test fun readOnlyClosureSingleSource() {
        // 无参子集必须是只读集子集，防两份名单漂移
        assertTrue(ReadOnlySuccessClosure.tools
            .containsAll(ReadOnlySuccessClosure.noArgTools))
        assertTrue(ReadOnlySuccessClosure
            .isReadOnly("系统状态"))
        assertTrue(ReadOnlySuccessClosure
            .isNoArg("system_status"))
        assertFalse(ReadOnlySuccessClosure
            .isReadOnly("delete_files"))
        // 无参换说法同签名走同一真源
        assertEquals(
            toolLoopSignature(listOf(
                "system_status" to "查看我的设备信息")),
            toolLoopSignature(listOf(
                "system_status" to "设备信息")))
        // 观察尾巴收口文案与真源同一句
        assertTrue(ReadOnlySuccessClosure.CLOSURE_HINT in
            obs("系统状态", true, "电量 34%"))
    }

    @Test fun stripSucceededOnlyReadOnlySuccess() {
        val tools = listOf(
            FakeTool("系统状态", "system_status"),
            FakeTool("删文件", "delete_files"),
            FakeTool("联网搜索", "web_search"))
        val sig = toolLoopSignature(
            listOf("system_status" to "设备信息"))
        // 成功收口才摘，动作工具与其余只读保留
        val stripped = ReadOnlySuccessClosure.stripSucceeded(
            tools, sig, obs("系统状态", true, "电量 34%"))
        assertEquals(listOf("delete_files", "web_search"),
            stripped.map { it.nameEn })
        // 失败只读不摘，模型可换方法重试
        val kept = ReadOnlySuccessClosure.stripSucceeded(
            tools, sig, obs("系统状态", false, "读不到"))
        assertEquals(3, kept.size)
        // 混合批（只读+动作）逐件记账：成功的只读照摘，
        // 动作与其余只读保留（2026-12-24 B 路修整批
        // 不收口、成功只读原样重调永不刹）
        val mixed = toolLoopSignature(listOf(
            "system_status" to "设备信息",
            "delete_files" to "删除旧包"))
        val mixedObs = toolLoopObservation(listOf(
            Triple("系统状态", true, "电量 34%"),
            Triple("删文件", true, "已删除 2 个")))
        assertEquals(listOf("delete_files", "web_search"),
            ReadOnlySuccessClosure.stripSucceeded(
                tools, mixed, mixedObs).map { it.nameEn })
        // 状态行与签名对不上不猜对齐：不摘
        assertEquals(3, ReadOnlySuccessClosure.stripSucceeded(
            tools, mixed, obs("系统状态", true, "电量 34%"))
            .size)
    }

    @Test fun planObservationCarriesLedgerSummary() {
        val sig = toolLoopSignature(
            listOf("system_status" to "设备信息"))
        val outcome = ToolQueueOutcome(listOf(
            Triple("系统状态", true, "电量 34%")))
        val first = planToolLoopNext(outcome, round = 1,
            signature = sig)
        assertTrue(TOOL_LEDGER_MARKER in first.observation)
        assertTrue("本任务已完成：系统状态" in first.observation)
        assertTrue("不要再调：system_status" in
            first.observation)
        // 第二轮同调用同结果：清单件数变了，指纹仍对得上
        val second = planToolLoopNext(outcome, round = 2,
            signature = sig)
        assertTrue("系统状态×2" in second.observation)
        assertTrue(isToolLoopNoProgress(
            sig, first.observation, sig, second.observation))
        // 失败批无进展明说不被指纹归一剥掉：明说后回
        // 模型那一步不判无进展，模型有机会换方法
        // （接线方递归口径；只读收口指纹不认观察原文，
        // 明说后直接停下、真结果兜底，是既有收口行为）
        val failSig = toolLoopSignature(
            listOf("web_search" to "{\"q\":\"明说甲\"}"))
        val failOutcome = ToolQueueOutcome(listOf(
            Triple("联网搜索", false, "明说失败")))
        val failFirst = planToolLoopNext(failOutcome,
            round = 1, signature = failSig)
        val failSecond = planToolLoopNext(failOutcome,
            round = 2, signature = failSig)
        assertTrue(isToolLoopNoProgress(failSig,
            failFirst.observation, failSig,
            failSecond.observation))
        assertFalse(isToolLoopNoProgress(failSig,
            failSecond.observation, failSig,
            failSecond.observation +
                TOOL_LOOP_NO_PROGRESS_HINT))
        // 新任务第 1 轮清账，清单不带上个任务
        val fresh = planToolLoopNext(ToolQueueOutcome(listOf(
            Triple("查找文件", true, "找到甲"))), round = 1)
        assertFalse("系统状态" in fresh.observation
            .substringAfter(TOOL_LEDGER_MARKER))
    }

    @Test fun planCarriesHistorySummaryAndResetClears() {
        // 接线口径：plan 带账本历史+清单，接线方拼历史、
        // 提示只带清单；signature 必传才有摘工具名单
        resetToolLoopLedger()
        val sig = toolLoopSignature(
            listOf("system_status" to "设备信息"))
        val plan = planToolLoopNext(ToolQueueOutcome(listOf(
            Triple("系统状态", true, "电量 34%"))),
            round = 5, signature = sig)
        assertEquals(listOf("tool"),
            plan.historyMessages.map { it.first })
        assertTrue("电量 34%" in plan.historyMessages[0].second)
        assertTrue(plan.summary.startsWith(TOOL_LEDGER_MARKER))
        assertTrue("不要再调：system_status" in plan.summary)
        // 回退轮不入账但带前面账本历史/清单
        val fb = planToolLoopFallback(planToolQueueFallback(
            listOf(ToolQueueItem.Failed("闲聊", "没工具",
                fallbackToModel = true))), round = 6)
        assertEquals(plan.historyMessages, fb.historyMessages)
        assertEquals(plan.summary, fb.summary)
        // 新任务重置清账：历史/清单不串下一句
        resetToolLoopLedger()
        val fresh = planToolLoopFallback(
            planToolQueueFallback(listOf(
                ToolQueueItem.Failed("闲聊", "没工具",
                    fallbackToModel = true))), round = 1)
        assertTrue(fresh.historyMessages.isEmpty())
        assertEquals("", fresh.summary)
    }

    @Test fun sessionSwitchClearsLedger() {
        // 切对话清账本（任务级观察状态已注册清场）：
        // 上一对话已完成不串到新对话
        SessionScope.resetForTest()
        resetToolLoopLedger()
        try {
            planToolLoopNext(ToolQueueOutcome(listOf(
                Triple("系统状态", true, "电量 34%"))),
                round = 1, signature = toolLoopSignature(
                    listOf("system_status" to "设备信息")))
            assertFalse(SessionScope.bind("ledger-chat-a"))
            assertTrue(SessionScope.bind("ledger-chat-b"))
            val fb = planToolLoopFallback(
                planToolQueueFallback(listOf(
                    ToolQueueItem.Failed("闲聊", "没工具",
                        fallbackToModel = true))), round = 1)
            assertTrue(fb.historyMessages.isEmpty())
            assertEquals("", fb.summary)
        } finally {
            SessionScope.resetForTest()
            resetToolLoopLedger()
        }
    }

    @Test fun planPausedOrAbortedNotLedgered() {
        // 三例外确认暂停/已停止不入账、不回模型绕过
        val paused = planToolLoopNext(ToolQueueOutcome(
            listOf(Triple("付款", true, "待确认")),
            paused = true), round = 1)
        assertEquals("", paused.observation)
        val aborted = planToolLoopNext(ToolQueueOutcome(
            listOf(Triple("付款", true, "待确认")),
            aborted = true), round = 1)
        assertEquals("", aborted.observation)
        // 随后第 1 轮清单不含暂停件
        val next = planToolLoopNext(ToolQueueOutcome(listOf(
            Triple("查找文件", true, "找到乙"))), round = 1)
        assertFalse("付款" in next.observation
            .substringAfter(TOOL_LEDGER_MARKER))
    }
}
