package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolPipeline
import com.xlm.aperiolite.tools.ToolQueueItem
import com.xlm.aperiolite.tools.ToolQueueOutcome
import com.xlm.aperiolite.tools.ToolQueueResult
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.ui.MainStateContract
import com.xlm.aperiolite.ui.MainZone
import com.xlm.aperiolite.ui.PendingConfirmReason
import com.xlm.aperiolite.ui.StreamingState
import com.xlm.aperiolite.ui.SupplementRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 重构第二三步回归：状态契约与旧字符串判定等价、ToolPipeline
 * 只原样转发不加工。管道不选工具不加确认——这里锁死的是
 * 「转发不改参数/结果/异常」，闸门本体仍由既有工具测试覆盖。
 */
class RefactorContractPipelineTest {

    private class FakeTool(
        override val nameEn: String = "fake_tool"
    ) : Tool {
        override val name: String = "假工具"
        override val description: String = "说明"
        override val paramsSchema: String = "{}"
        override val risk: Risk = Risk.SAFE
        override fun match(text: String): Boolean = true
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            ToolResult(true, "ok")
    }

    // ---- MainZone ----

    @Test fun zoneStorageRoundTripKeepsSavedFormat() {
        assertEquals("chat", MainZone.CHAT.storage)
        assertEquals("work", MainZone.WORK.storage)
        assertEquals(MainZone.CHAT, MainZone.fromSaved("chat"))
        assertEquals(MainZone.WORK, MainZone.fromSaved("work"))
    }

    @Test fun zoneFromSavedRejectsUnknownWithoutJumping() {
        assertNull(MainZone.fromSaved(null))
        assertNull(MainZone.fromSaved(""))
        assertNull(MainZone.fromSaved("settings"))
        assertEquals(MainZone.CHAT, MainZone.fromStorageOrChat("x"))
        assertEquals(MainZone.WORK, MainZone.fromStorageOrChat("work"))
    }

    // ---- PendingConfirmReason ----

    @Test fun pendingReasonOnlyInjectionIsInjection() {
        assertEquals(PendingConfirmReason.INJECTION,
            PendingConfirmReason.fromStorage("injection"))
        assertEquals(PendingConfirmReason.PAYMENT,
            PendingConfirmReason.fromStorage("payment"))
        // 与旧判定一致：认不出的按付款类，不新增确认种类
        assertEquals(PendingConfirmReason.PAYMENT,
            PendingConfirmReason.fromStorage(null))
        assertEquals(PendingConfirmReason.PAYMENT,
            PendingConfirmReason.fromStorage("whatever"))
    }

    // ---- StreamingState ----

    @Test fun streamingBeginAndClearMatchOldFields() {
        val idle = StreamingState()
        assertFalse(idle.active)
        assertFalse(idle.isAssistantReply)
        val reply = idle.begin("assistant", "半截")
        assertTrue(reply.active)
        assertTrue(reply.isAssistantReply)
        val cleared = reply.cleared()
        assertNull(cleared.text)
        assertFalse(cleared.toolProgress)
        // 旧 clearStreaming 不动角色
        assertEquals("assistant", cleared.role)
    }

    @Test fun streamingToolProgressAndUserDraftAreNotReply() {
        assertFalse(StreamingState("", "assistant", true)
            .isAssistantReply)
        assertFalse(StreamingState("🎤 正在听…", "user", false)
            .isAssistantReply)
        assertTrue(StreamingState("", "assistant", true).active)
    }

    // ---- 忙时补充路由 ----

    @Test fun supplementInterruptsStreamingReply() {
        assertEquals(SupplementRoute.INTERRUPT_AND_MERGE,
            MainStateContract.supplementRoute(
                StreamingState("半截", "assistant", false), "正在回复"))
    }

    @Test fun supplementInterruptsThinkingOnly() {
        for (activity in listOf("正在想…", "正在自动选工具…",
            "正在汇总结果…")) {
            assertEquals(activity, SupplementRoute.INTERRUPT_AND_MERGE,
                MainStateContract.supplementRoute(
                    StreamingState(), activity))
        }
    }

    @Test fun supplementQueuesDuringToolProgress() {
        // 工具进度气泡不是回复正文：当前步做完再合并，不打断工具
        assertEquals(SupplementRoute.QUEUE_MERGE,
            MainStateContract.supplementRoute(
                StreamingState("", "assistant", true), "正在删除文件…"))
        assertEquals(SupplementRoute.QUEUE_MERGE,
            MainStateContract.supplementRoute(
                StreamingState(), "正在分析文件…"))
    }

    // ---- 状态文案优先级 ----

    @Test fun statusTextPriorityUnchanged() {
        fun s(call: Boolean = false, callStatus: String = "",
              pending: Boolean = false, busy: Boolean = false,
              cloud: Boolean = false, acct: Boolean = false) =
            MainStateContract.statusText(call, callStatus, pending,
                busy, "正在做事", cloud, acct)
        assertEquals("就绪", s())
        assertEquals("正在验证账号…", s(acct = true))
        assertEquals("正在备份/恢复…", s(cloud = true, acct = true))
        assertEquals("正在做事", s(busy = true, cloud = true))
        assertEquals("正在做事", s(pending = true, cloud = true))
        assertEquals("通话中", s(call = true, busy = true))
        assertEquals("对方说话中",
            s(call = true, callStatus = "对方说话中", busy = true))
    }

    // ---- ToolPipeline 计划/计数/定性 ----

    private fun items(n: Int): List<ToolQueueItem> =
        (1..n).map { ToolQueueItem.Run(FakeTool("t$it"), "参数$it") }

    @Test fun pipelinePlanCapsCountingPriorResults() {
        val plan = ToolPipeline.planQueue(items(10), priorRealCount = 3)
        assertEquals(5, plan.capped.size)
        assertEquals(5, plan.overCap)
        // total 含超额，进度「第几/共几」与旧算法一致
        assertEquals(13, plan.total)
    }

    @Test fun pipelinePlanEmptyAndExhausted() {
        val empty = ToolPipeline.planQueue(emptyList(), 0)
        assertEquals(0, empty.capped.size)
        assertEquals(0, empty.overCap)
        assertEquals(0, empty.total)
        val done = ToolPipeline.planQueue(items(2), priorRealCount = 8)
        assertEquals(0, done.capped.size)
        assertEquals(2, done.overCap)
        assertEquals(10, done.total)
        // 防御：负数已跑数按 0，不放大上限
        assertEquals(8, ToolPipeline.planQueue(items(9), -5)
            .capped.size)
    }

    @Test fun pipelineCountsExcludeNoteLines() {
        val counts = ToolPipeline.counts(listOf(
            Triple("删文件", true, "已删"),
            Triple("发消息", false, "没发成"),
            Triple("", false, "剩余 2 个未执行")))
        assertEquals(1, counts.ok)
        assertEquals(1, counts.failed)
        assertEquals(1, counts.notes)
        assertEquals(ToolPipeline.Counts(0, 0, 0),
            ToolPipeline.counts(emptyList()))
    }

    @Test fun pipelineClassifyPriority() {
        val fail = listOf(Triple("删文件", false, "没删成"))
        assertEquals(ToolPipeline.OutcomeKind.PAUSED_FOR_CONFIRM,
            ToolPipeline.classify(ToolQueueOutcome(fail,
                paused = true, aborted = true)))
        assertEquals(ToolPipeline.OutcomeKind.ABORTED,
            ToolPipeline.classify(ToolQueueOutcome(fail,
                aborted = true)))
        assertEquals(
            ToolPipeline.OutcomeKind.COMPLETED_WITH_FAILURES,
            ToolPipeline.classify(ToolQueueOutcome(fail)))
        assertEquals(ToolPipeline.OutcomeKind.COMPLETED,
            ToolPipeline.classify(ToolQueueOutcome(
                listOf(Triple("删文件", true, "已删"),
                    Triple("", false, "说明行")))))
    }

    // ---- ToolPipeline 转发不加工 ----

    @Test fun pipelineRunSingleForwardsVerbatim() {
        val tool = FakeTool()
        var seen: Triple<Tool, String, Long>? = null
        val expected = ToolResult(false, "没办成：原因")
        val got = ToolPipeline.runSingle(tool, "原参数 不改", 42L) {
                t, arg, token ->
            seen = Triple(t, arg, token); expected
        }
        assertSame(tool, seen!!.first)
        assertEquals("原参数 不改", seen!!.second)
        assertEquals(42L, seen!!.third)
        assertSame(expected, got)
    }

    @Test fun pipelineRunSingleDoesNotSwallowException() {
        try {
            ToolPipeline.runSingle(FakeTool(), "x", 1L) { _, _, _ ->
                throw IllegalStateException("执行层异常")
            }
            fail("管道不该吞异常改文案")
        } catch (e: IllegalStateException) {
            assertEquals("执行层异常", e.message)
        }
    }

    @Test fun pipelineRunQueueForwardsEveryParameter() {
        val queueItems = items(2)
        val prior = listOf(Triple("先前", true, "已办"))
        val aborted: () -> Boolean = { true }
        val progress: (Tool, String, Int, Int) -> Unit =
            { _, _, _, _ -> }
        val each: (Tool, String, ToolResult) -> Unit =
            { _, _, _ -> }
        val confirm: (ToolQueueItem.Run, List<ToolQueueItem>,
                      List<ToolQueueResult>, String) -> Unit =
            { _, _, _, _ -> }
        val expected = ToolQueueOutcome(prior, runId = 7L)
        var captured: List<Any?> = emptyList()
        val got = ToolPipeline.runQueue(queueItems, 7L, true,
            "用户原话", prior, aborted, progress, each, confirm) {
                its, token, cf, ut, pr, ab, pg, ea, cn ->
            captured = listOf(its, token, cf, ut, pr, ab, pg, ea, cn)
            expected
        }
        assertSame(expected, got)
        assertSame(queueItems, captured[0])
        assertEquals(7L, captured[1])
        assertEquals(true, captured[2])
        assertEquals("用户原话", captured[3])
        assertSame(prior, captured[4])
        assertSame(aborted, captured[5])
        assertSame(progress, captured[6])
        assertSame(each, captured[7])
        assertSame(confirm, captured[8])
    }
}
