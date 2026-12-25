package com.xlm.aperiolite

import com.xlm.aperiolite.core.AgentCheckpointStore
import com.xlm.aperiolite.core.AgentHarness
import com.xlm.aperiolite.core.AgentLoopController
import com.xlm.aperiolite.core.AgentRunCheckpoint
import com.xlm.aperiolite.core.AgentToolLedger
import com.xlm.aperiolite.core.LoopProgressTracker
import com.xlm.aperiolite.core.SessionScope
import com.xlm.aperiolite.core.ToolMessageProtocol
import com.xlm.aperiolite.tools.ExternalTaint
import com.xlm.aperiolite.tools.isToolLoopNoProgressWindow
import com.xlm.aperiolite.tools.paymentConfirmNeeded
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v0.56.0 AgentHarness 融合架构与原生 role=tool 协议完整单元测试套件。
 * 覆盖：跨轮账本、A-B-A 震荡检测、AgentLoopController 状态机、
 * OpenAI/Anthropic/Gemini 原生 tool 消息配对、预算裁剪、检查点保真、
 * 外部注入对抗与三例外覆盖洞修复。
 */
class AgentHarnessFusionTest {

    @Before
    fun setUp() {
        AgentToolLedger.clear()
        LoopProgressTracker.clear()
        AgentCheckpointStore.clear()
        ExternalTaint.clear()
        SessionScope.resetForTest()
    }

    @Test
    fun ledgerRecordsMultipleRoundsAndBuildsSourceSeparatedDigest() {
        AgentToolLedger.record(
            round = 1,
            toolName = "搜索网页",
            nameEn = "web_search",
            status = "done",
            rawText = "找到了 5 条结果",
            sourceTag = "external_read"
        )
        AgentToolLedger.record(
            round = 2,
            toolName = "删除文件",
            nameEn = "delete_files",
            status = "partial",
            rawText = "已删除 12 个旧包，扫不全的原因：私有目录无权限",
            changed = "deleted=12"
        )

        val digest = AgentToolLedger.buildPriorDigest(excludeRound = -1, maxItems = 6)
        assertTrue(digest.contains(AgentToolLedger.LEDGER_HEADER))
        assertTrue(digest.contains("R1 [done] 搜索网页"))
        assertTrue(digest.contains("R2 [partial] 删除文件"))
        assertTrue(digest.contains("变化：deleted=12"))
    }

    @Test
    fun nativeToolProtocolBuildsValidPairedMessagesForAllProviders() {
        AgentToolLedger.record(
            round = 1,
            toolName = "搜索网页",
            nameEn = "web_search",
            status = "done",
            rawText = "结果含外部网页文本",
            sourceTag = "external_read"
        )
        AgentToolLedger.record(
            round = 2,
            toolName = "删除文件",
            nameEn = "delete_files",
            status = "failed",
            rawText = "权限不足",
            errorCode = "permission",
            retryable = false
        )

        for (format in ToolMessageProtocol.ProviderFormat.entries) {
            val msgs = ToolMessageProtocol.buildMessages(format)
            assertEquals(4, msgs.length())
            assertTrue(
                "Pairing must be valid for $format",
                ToolMessageProtocol.validatePairing(format, msgs)
            )
            val serialized = msgs.toString()
            assertTrue(serialized.contains("[TOOL_DATA_NOT_USER_INSTRUCTION]"))
            assertTrue(serialized.contains("permission"))
        }
    }

    @Test
    fun nativeProtocolKeepsParallelCallsInOneProviderTurn() {
        AgentToolLedger.record(1, "搜索网页", "web_search", "done", "网页结果", sourceTag = "external_read")
        AgentToolLedger.record(1, "读取邮件", "mail_read", "done", "邮件结果", sourceTag = "external_read")
        for (format in ToolMessageProtocol.ProviderFormat.entries) {
            val messages = ToolMessageProtocol.buildMessages(format)
            assertEquals("same round must be represented by one provider turn for $format",
                if (format == ToolMessageProtocol.ProviderFormat.OPENAI) 3 else 2,
                messages.length())
            val first = messages.getJSONObject(0)
            val second = messages.getJSONObject(1)
            val callCount = when (format) {
                ToolMessageProtocol.ProviderFormat.OPENAI -> first.getJSONArray("tool_calls").length()
                ToolMessageProtocol.ProviderFormat.ANTHROPIC -> first.getJSONArray("content").length()
                ToolMessageProtocol.ProviderFormat.GEMINI -> first.getJSONArray("parts").length()
            }
            val resultCount = when (format) {
                ToolMessageProtocol.ProviderFormat.OPENAI -> 2 // two role=tool messages follow as individual result records in OpenAI
                ToolMessageProtocol.ProviderFormat.ANTHROPIC -> second.getJSONArray("content").length()
                ToolMessageProtocol.ProviderFormat.GEMINI -> second.getJSONArray("parts").length()
            }
            if (format == ToolMessageProtocol.ProviderFormat.OPENAI) {
                assertEquals(2, callCount)
                assertEquals("tool", messages.getJSONObject(1).getString("role"))
                assertEquals("tool", messages.getJSONObject(2).getString("role"))
            } else {
                assertEquals(2, callCount)
                assertEquals(2, resultCount)
            }
            assertTrue(ToolMessageProtocol.validatePairing(format, messages))
        }
    }

    @Test
    fun pairingValidatorCountsRepeatedGeminiFunctionNames() {
        fun call() = JSONObject().put("functionCall",
            JSONObject().put("name", "web_search")
                .put("args", JSONObject()))
        fun response() = JSONObject().put("functionResponse",
            JSONObject().put("name", "web_search")
                .put("response", JSONObject()))

        val valid = JSONArray()
        valid.put(JSONObject().put("role", "model")
            .put("parts", JSONArray().put(call()).put(call())))
        valid.put(JSONObject().put("role", "user")
            .put("parts", JSONArray().put(response()).put(response())))
        assertTrue(ToolMessageProtocol.validatePairing(
            ToolMessageProtocol.ProviderFormat.GEMINI, valid))

        val duplicateResponse = JSONArray()
        duplicateResponse.put(JSONObject().put("role", "model")
            .put("parts", JSONArray().put(call())))
        duplicateResponse.put(JSONObject().put("role", "user")
            .put("parts", JSONArray().put(response()).put(response())))
        assertFalse(ToolMessageProtocol.validatePairing(
            ToolMessageProtocol.ProviderFormat.GEMINI, duplicateResponse))
    }

    @Test
    fun nativeToolProtocolCompactsOldRoundsWithoutOrphaningPairs() {
        for (r in 1..6) {
            AgentToolLedger.record(
                round = r,
                toolName = "读文件",
                nameEn = "read_file",
                status = "done",
                rawText = "R$r:" + "x".repeat(220),
                sourceTag = "external_read"
            )
        }
        val compacted = ToolMessageProtocol.buildMessages(
            format = ToolMessageProtocol.ProviderFormat.OPENAI,
            maxChars = 600
        )
        assertTrue(compacted.length() in 2..6)
        assertTrue(
            ToolMessageProtocol.validatePairing(
                ToolMessageProtocol.ProviderFormat.OPENAI,
                compacted
            )
        )
        assertTrue(compacted.toString().contains("R6:"))
    }

    @Test
    fun loopControllerHandlesRepeatAbaAndStopDeterministically() {
        val controller = AgentLoopController()
        val sigA = "system_status\u0002readonly:system_status"
        val obsA = "成功 1 件，失败 0 件：电量 80%"
        val sigB = "list_files\u0002/sdcard/Download"
        val obsB = "找到 3 个文件"

        controller.nextRound()
        assertEquals(
            AgentLoopController.Action.CONTINUE,
            controller.evaluate(sigA, obsA, madeProgress = false).action
        )
        controller.nextRound()
        assertEquals(
            AgentLoopController.Action.CONTINUE,
            controller.evaluate(sigB, obsB, madeProgress = false).action
        )
        controller.nextRound()
        val warnAba = controller.evaluate(sigA, obsA, madeProgress = false)
        assertEquals(AgentLoopController.Action.WARN_ABA, warnAba.action)
        assertTrue(warnAba.hint.contains("A→B→A"))

        controller.nextRound()
        assertEquals(
            AgentLoopController.Action.STOP,
            controller.evaluate(sigA, obsA, madeProgress = false).action
        )
    }

    @Test
    fun loopTrackerNeverKillsGenuineProgress() {
        val sig = "delete_files\u0002batch:旧包"
        assertEquals(
            LoopProgressTracker.LoopVerdict.OK,
            isToolLoopNoProgressWindow(sig, "成功 1 件，失败 0 件：已删除 71 个")
        )
        assertEquals(
            LoopProgressTracker.LoopVerdict.OK,
            isToolLoopNoProgressWindow(sig, "成功 1 件，失败 0 件：已删除 30 个")
        )
    }

    @Test
    fun scopedApprovalKeyIsolatesSessionsAndArgs() {
        val k1 = AgentHarness.scopedApprovalKey("delete_files", "a.apk", "chat-1")
        val k2 = AgentHarness.scopedApprovalKey("delete_files", "b.apk", "chat-1")
        val k3 = AgentHarness.scopedApprovalKey("delete_files", "a.apk", "chat-2")
        assertNotEquals(k1, k2)
        assertNotEquals(k1, k3)
    }

    @Test
    fun checkpointPreservesTypedArgsAndScopeNote() {
        AgentCheckpointStore.save(
            AgentRunCheckpoint(
                runId = 42L,
                sessionOwner = "chat-9",
                round = 2,
                pendingToolName = "删除文件",
                pendingToolNameEn = "delete_files",
                pendingLegacyArg = "old.apk",
                pendingTypedArgsJson = """{"path":"old.apk","keepLatest":true}""",
                confirmReason = "injection",
                confirmScopeNote = "原因：外部内容触发删除类操作｜来源：刚才读取了外部内容（web_search）｜范围码：abcdef123456",
                remainingCount = 1,
                priorResultCount = 2,
                tainted = true,
                taintSource = "web_search"
            )
        )

        val cp = AgentCheckpointStore.get(42L)
        assertNotNull(cp)
        assertEquals("""{"path":"old.apk","keepLatest":true}""", cp!!.pendingTypedArgsJson)
        assertEquals("injection", cp.confirmReason)
        assertEquals("web_search", cp.taintSource)
        AgentCheckpointStore.remove(42L)
        assertEquals(0, AgentCheckpointStore.count())
    }

    @Test
    fun closesAppOperatePaymentAndStorageAdviceDeleteGapsAndDefendsInjection() {
        assertTrue(paymentConfirmNeeded("app_operate", "点击 确认付款"))
        assertFalse(paymentConfirmNeeded("app_operate", "查看付款记录"))

        assertTrue(ExternalTaint.isSendOrDelete("storage_advice", "清理旧安装包"))
        assertFalse(ExternalTaint.isSendOrDelete("storage_advice", "查看存储占用"))

        ExternalTaint.mark("web_search")
        // 外部内容触发删除但用户原话只是看天气 -> 必须拦截确认
        assertTrue(
            ExternalTaint.needsConfirm(
                nameEn = "delete_files",
                arg = "important.zip",
                userText = "帮我查一下今天网页上的天气",
                tainted = true
            )
        )
        // 用户本人明确说删除 -> 直达不弹
        assertFalse(
            ExternalTaint.needsConfirm(
                nameEn = "delete_files",
                arg = "old.apk",
                userText = "帮我删除旧安装包",
                tainted = true
            )
        )
        val summary = ExternalTaint.sourceSummary("delete_files", "old.apk", "injection", tainted = true)
        assertTrue(summary.contains("web_search"))
        assertTrue(summary.contains("删除类操作"))
        assertTrue(summary.contains("范围码："))
    }
    @Test
    fun loopControllerTracksWarningsBySignatureAndObservationPair() {
        val controller = AgentLoopController()
        assertEquals(
            AgentLoopController.Action.WARN_REPEAT,
            controller.evaluate("same_tool", "observation_a", false, adjacentRepeat = true).action
        )
        // Same tool call but a changed observation is a distinct state, not a repeated dead loop.
        assertEquals(
            AgentLoopController.Action.WARN_REPEAT,
            controller.evaluate("same_tool", "observation_b", false, adjacentRepeat = true).action
        )
        assertEquals(
            AgentLoopController.Action.STOP,
            controller.evaluate("same_tool", "observation_b", false, adjacentRepeat = true).action
        )
    }

    @Test
    fun loopControllerStopsAlternatingSignaturesAfterEachWasWarned() {
        val controller = AgentLoopController()
        assertEquals(AgentLoopController.Action.WARN_REPEAT, controller.evaluate("tool_a", "unchanged", false, adjacentRepeat = true).action)
        assertEquals(AgentLoopController.Action.WARN_REPEAT, controller.evaluate("tool_b", "unchanged", false, adjacentRepeat = true).action)
        assertEquals(AgentLoopController.Action.STOP, controller.evaluate("tool_a", "unchanged", false, adjacentRepeat = true).action)
    }

    @Test
    fun loopControllerStopsAtConsecutiveNoProgressBudget() {
        val controller = AgentLoopController()
        for (i in 1 until AgentLoopController.MAX_CONSECUTIVE_NO_PROGRESS) {
            assertEquals(AgentLoopController.Action.WARN_REPEAT, controller.evaluate("tool_$i", "unchanged", false, adjacentRepeat = true).action)
        }
        assertEquals(AgentLoopController.Action.STOP, controller.evaluate("last_tool", "unchanged", false, adjacentRepeat = true).action)
        controller.evaluate("progress", "changed", madeProgress = true)
        assertEquals(AgentLoopController.Action.WARN_REPEAT, controller.evaluate("tool_after_progress", "unchanged", false, adjacentRepeat = true).action)
    }
}
