package com.xlm.aperiolite

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.xlm.aperiolite.core.AutoToolRouter
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.tools.ReadOnlySuccessClosure
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolLoopEntry
import com.xlm.aperiolite.tools.ToolObservationLedger
import com.xlm.aperiolite.tools.ToolQueueItem
import com.xlm.aperiolite.tools.ToolQueueOutcome
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.isToolLoopNoProgress
import com.xlm.aperiolite.tools.planToolLoopFallback
import com.xlm.aperiolite.tools.planToolLoopNext
import com.xlm.aperiolite.tools.planToolQueueFallback
import com.xlm.aperiolite.tools.resetToolLoopLedger
import com.xlm.aperiolite.tools.runToolQueueSequential
import com.xlm.aperiolite.tools.toolLoopObservation
import com.xlm.aperiolite.tools.toolLoopSignature
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * B 路循环刹车+账本+只读收口（2026-12-24 夜攒批）：
 * A-B-A-B 交替累计警告刹车、混合批逐件记账、只读
 * 名单补齐、screen 按参数判、入口隔离、账本总量
 * 封顶明说截断、全回退重复刹车、dropLast 补账本。
 * 模型是主、不设轮数顶，只刹无进展空转。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ToolLoopBrakeLedger20261224Test {

    private val ctx: Context get() =
        ApplicationProvider.getApplicationContext()

    @Before fun clearBefore() {
        Stop.reset()
        ToolLoopEntry.values().forEach { resetToolLoopLedger(it) }
    }

    @After fun clearAfter() {
        Stop.reset()
        ToolLoopEntry.values().forEach { resetToolLoopLedger(it) }
    }

    private class FakeTool(
        override val name: String,
        override val nameEn: String
    ) : Tool {
        var runs = 0
        override val description = "说明"
        override val paramsSchema =
            """{"type":"object","properties":{"text":{"type":"string"}}}"""
        override val risk: Risk = Risk.SAFE
        override fun match(text: String) = false
        override fun describe(text: String) = name
        override fun run(ctx: Context, text: String): ToolResult {
            runs++
            return ToolResult(true, "结果$text")
        }
    }

    private fun runBatch(
        tool: FakeTool, arg: String, round: Int,
        prevSig: String, prevObs: String
    ): Pair<String, String> {
        val sig = toolLoopSignature(listOf(tool.nameEn to arg))
        val outcome = runToolQueueSequential(
            ctx, listOf(ToolQueueItem.Run(tool, arg)),
            token = Stop.token(), userText = arg,
            entry = ToolLoopEntry.MAIN,
            onNeedConfirm = { _, _, _, _ -> })
        val plan = planToolLoopNext(
            outcome, round = round, signature = sig,
            entry = ToolLoopEntry.MAIN)
        isToolLoopNoProgress(
            prevSig, prevObs, sig, plan.observation,
            ToolLoopEntry.MAIN)
        return sig to plan.observation
    }

    @Test fun ababAlternatingBrakesAtExecution() {
        // 指纹窗口能检测 A-B-A，但接线方只记一个警告
        // 签名每轮覆盖，交替调两件以前每轮真执行永不
        // 停；累计警告集合+队列逐件刹车停得住
        val a = FakeTool("联网搜索", "web_search")
        val b = FakeTool("联网搜索", "web_search")
        var (sig, obs) = runBatch(a, "甲", 1, "", "")
        val sigA = sig; val obsA = obs
        val r2 = runBatch(b, "乙", 2, sig, obs)
        sig = r2.first; obs = r2.second
        val sigB = sig; val obsB = obs
        // A 第二次真执行（先明说警告），B 第二次同理
        val r3 = runBatch(a, "甲", 3, sig, obs)
        sig = r3.first; obs = r3.second
        assertEquals(2, a.runs)
        val r4 = runBatch(b, "乙", 4, sig, obs)
        assertEquals(2, b.runs)
        // A 第三次：队列逐件刹车不再真执行，整批终局
        val outcome = runToolQueueSequential(
            ctx, listOf(ToolQueueItem.Run(a, "甲")),
            token = Stop.token(), userText = "甲",
            entry = ToolLoopEntry.MAIN,
            onNeedConfirm = { _, _, _, _ -> })
        assertEquals("已警告件不许再真执行", 2, a.runs)
        assertTrue(outcome.aborted)
        assertTrue(outcome.results.any {
            "没有进展" in it.third && "未执行" in it.third })
        // 换参数是新调用，照常真执行不误刹
        val fresh = runToolQueueSequential(
            ctx, listOf(ToolQueueItem.Run(a, "丙")),
            token = Stop.token(), userText = "丙",
            entry = ToolLoopEntry.MAIN,
            onNeedConfirm = { _, _, _, _ -> })
        assertEquals(3, a.runs)
        assertFalse(fresh.aborted)
        assertTrue(sigA != sigB && obsA != obsB)
    }

    @Test fun mixedBatchReadOnlyRecordedPerItem() {
        val weather = FakeTool("天气查询", "weather_query")
        val open = FakeTool("打开应用", "open_app")
        val sig = toolLoopSignature(listOf(
            "weather_query" to "北京天气",
            "open_app" to "微信"))
        val outcome = runToolQueueSequential(
            ctx, listOf(
                ToolQueueItem.Run(weather, "北京天气"),
                ToolQueueItem.Run(open, "微信")),
            token = Stop.token(), userText = "查天气开微信",
            entry = ToolLoopEntry.MAIN,
            onNeedConfirm = { _, _, _, _ -> })
        val plan = planToolLoopNext(
            outcome, round = 1, signature = sig,
            entry = ToolLoopEntry.MAIN)
        // 混合批成功只读逐件记账：账本清单带 weather，
        // 下一轮清单摘 weather、留 open_app
        assertTrue("weather_query" in plan.summary)
        val stripped = ReadOnlySuccessClosure.stripSucceeded(
            listOf(weather, open), sig, plan.observation)
        assertEquals(listOf("open_app"),
            stripped.map { it.nameEn })
        // 混合批原样重复同结果 = 无进展（以前整批成功
        // 算真进展永不刹）
        assertTrue(isToolLoopNoProgress(
            sig, plan.observation, sig, plan.observation,
            ToolLoopEntry.MAIN))
    }

    @Test fun sameReadOnlyToolDifferentArgNotWarned() {
        val weather = FakeTool("天气查询", "weather_query")
        fun round(city: String, r: Int) {
            val sig = toolLoopSignature(
                listOf("weather_query" to city))
            val outcome = runToolQueueSequential(
                ctx, listOf(ToolQueueItem.Run(weather, city)),
                token = Stop.token(), userText = city,
                entry = ToolLoopEntry.MAIN,
                onNeedConfirm = { _, _, _, _ -> })
            assertFalse(outcome.aborted)
            planToolLoopNext(outcome, round = r,
                signature = sig, entry = ToolLoopEntry.MAIN)
        }
        round("北京天气", 1)
        // 同工具换城市是新查询，照常真执行不误刹
        round("上海天气", 2)
        round("上海天气", 3)
        assertEquals(3, weather.runs)
        // 上海原样第三次才刹
        val outcome = runToolQueueSequential(
            ctx, listOf(ToolQueueItem.Run(weather, "上海天气")),
            token = Stop.token(), userText = "上海天气",
            entry = ToolLoopEntry.MAIN,
            onNeedConfirm = { _, _, _, _ -> })
        assertEquals(3, weather.runs)
        assertTrue(outcome.aborted)
    }

    @Test fun readOnlyListCompletedAndScreenByArg() {
        // 核查漏的 20+ 件真只读补齐
        for (name in listOf(
                "weather_query", "device_info", "wifi_info",
                "pc_status", "pc_window_list", "pc_processes",
                "pc_files", "public_ip", "sensor_read",
                "device_location", "office_read",
                "search_sources", "crossref_search",
                "browser_console", "browser_wait",
                "action_timing", "self_manage", "train_12306",
                "stock_query", "qr_decode", "word_count",
                "translate_text"))
            assertTrue(name, ReadOnlySuccessClosure
                .isReadOnly(name))
        // 重复有新结果/动作不进只读名单
        for (name in listOf("random_number", "random_decide",
                "resume_video", "delete_files", "open_app"))
            assertFalse(name, ReadOnlySuccessClosure
                .isReadOnly(name))
        // 无参子集仍是只读集子集
        assertTrue(ReadOnlySuccessClosure.tools.containsAll(
            ReadOnlySuccessClosure.noArgTools))
        // screen 按参数判：读屏只读，点击/返回是动作
        assertTrue(ReadOnlySuccessClosure
            .isReadOnly("screen", "读当前屏幕"))
        assertFalse(ReadOnlySuccessClosure
            .isReadOnly("screen", "点击确定"))
        assertFalse(ReadOnlySuccessClosure
            .isReadOnly("screen", "返回上一页"))
        val clickSig = toolLoopSignature(
            listOf("screen" to """{"text":"点击确定"}"""))
        val clickObs = toolLoopObservation(listOf(
            Triple("当前屏幕", true, "已点击确定")))
        assertTrue(ReadOnlySuccessClosure
            .succeededTools(clickSig, clickObs).isEmpty())
        val readSig = toolLoopSignature(
            listOf("screen" to """{"text":"读当前屏幕"}"""))
        val readObs = toolLoopObservation(listOf(
            Triple("当前屏幕", true, "当前屏幕：确定")))
        assertEquals(listOf("screen"),
            ReadOnlySuccessClosure
                .succeededTools(readSig, readObs))
    }

    @Test fun entryIsolationMainSurvivesWakeReset() {
        val sig = toolLoopSignature(
            listOf("system_status" to "设备信息"))
        val mainPlan = planToolLoopNext(
            ToolQueueOutcome(listOf(
                Triple("系统状态", true, "电量 34%"))),
            round = 1, signature = sig,
            entry = ToolLoopEntry.MAIN)
        assertEquals(1, mainPlan.historyMessages.size)
        // 底部窗新一句只清自己槽，不清主聊天账本
        resetToolLoopLedger(ToolLoopEntry.WAKE)
        val wakeFb = planToolLoopFallback(
            planToolQueueFallback(listOf(
                ToolQueueItem.Failed("闲聊", "没工具",
                    fallbackToModel = true))),
            round = 1, entry = ToolLoopEntry.WAKE)
        assertTrue(wakeFb.historyMessages.isEmpty())
        val mainFb = planToolLoopFallback(
            planToolQueueFallback(listOf(
                ToolQueueItem.Failed("闲聊", "没工具",
                    fallbackToModel = true))),
            round = 2, entry = ToolLoopEntry.MAIN)
        assertEquals(1, mainFb.historyMessages.size)
        assertTrue("电量 34%" in
            mainFb.historyMessages[0].second)
        assertTrue("系统状态" in mainFb.summary)
    }

    @Test fun ledgerHistoryCapSaysTruncationKeepsCompleted() {
        val ledger = ToolObservationLedger(
            maxEntries = 32, maxHistoryChars = 1000)
        for (i in 1..3) {
            ledger.append(i, toolLoopSignature(
                listOf("web_search" to "题$i")),
                listOf(Triple("工具$i", true,
                    "x".repeat(800))))
        }
        val history = ledger.historyMessages()
        // 总量封顶（截断说明另计），不达数十万字
        assertTrue(history.sumOf { it.second.length } < 1400)
        assertTrue("账本截断" in history[0].second)
        assertTrue("省略" in history[0].second)
        // 已完成清单不截断：三件都在
        val summary = ledger.renderSummary()
        for (i in 1..3) assertTrue("工具$i" in summary)
    }

    @Test fun ledgerCompletedOverflowSaysCount() {
        val ledger = ToolObservationLedger()
        val results = (1..70).map {
            Triple("工具$it", true, "办成$it") }
        ledger.append(1, "", results)
        assertTrue("另有 6 件已完成未逐一列出" in
            ledger.completedSummary())
    }

    @Test fun fallbackRepeatBrakesTerminal() {
        val fb = planToolQueueFallback(listOf(
            ToolQueueItem.Failed("闲聊", "没工具",
                fallbackToModel = true)))
        val first = planToolLoopFallback(
            fb, round = 1, entry = ToolLoopEntry.MAIN)
        assertFalse(first.brakeTerminal)
        val second = planToolLoopFallback(
            fb, round = 2, entry = ToolLoopEntry.MAIN)
        assertFalse(second.brakeTerminal)
        assertTrue("没有进展" in second.observation)
        val third = planToolLoopFallback(
            fb, round = 3, entry = ToolLoopEntry.MAIN)
        assertTrue(third.brakeTerminal)
    }

    @Test fun mergeLedgerHistoryRestoresDropLast() {
        val ledger = listOf(
            "tool" to "观察一", "tool" to "观察二")
        // 底部窗 history.dropLast(1) 后只剩观察一
        val dropped = listOf(
            Msg("user", "旧句"), Msg("user", "本句"),
            Msg("tool", "观察一"))
        val merged = AutoToolRouter.mergeLedgerHistory(
            dropped, ledger)
        assertEquals(
            listOf("旧句", "本句", "观察一", "观察二"),
            merged.map { it.text })
        // 对不上不猜、不串账
        val alien = listOf(Msg("tool", "别人的观察"))
        assertEquals(alien, AutoToolRouter
            .mergeLedgerHistory(alien, ledger))
        // 已完整不重复补
        val full = dropped + Msg("tool", "观察二")
        assertEquals(full, AutoToolRouter
            .mergeLedgerHistory(full, ledger))
    }

    @Test fun routerBodyDedupesUserBeforeLedger() {
        val history = listOf(
            Msg("user", "查电量"),
            Msg("tool", "[工具观察·真结果] 电量 34%"))
        val body = AutoToolRouter.buildRequestBody(
            "router-model", emptyList(), history, "查电量")
        val msgs = body.getJSONArray("messages")
        // system + 账本降级 user + 本句 user，本句只一份
        assertEquals(3, msgs.length())
        assertEquals("查电量",
            msgs.getJSONObject(2).getString("content"))
        assertTrue("电量 34%" in
            msgs.getJSONObject(1).getString("content"))
    }
}
