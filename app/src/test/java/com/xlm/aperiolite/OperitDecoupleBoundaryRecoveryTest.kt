package com.xlm.aperiolite

import com.xlm.aperiolite.core.BoundaryDecision
import com.xlm.aperiolite.core.BoundaryFacts
import com.xlm.aperiolite.core.FinalGate
import com.xlm.aperiolite.core.ModelFirstGate
import com.xlm.aperiolite.core.PermissionBoundary
import com.xlm.aperiolite.core.RequestSource
import com.xlm.aperiolite.core.TaskRecovery
import com.xlm.aperiolite.core.UiBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 借 Operit2 思路三件套回归（本地攒批未构建）：
 * 核心/界面解耦契约、统一权限边界、跨设备任务
 * 恢复状态机。锁的是与旧判定逐项等价——新入口
 * 不许悄悄加门槛、改协议词、改终局口径。
 */
class OperitDecoupleBoundaryRecoveryTest {

    // ---- UiBridge 契约：取值与旧代码逐字相同 ----

    @Test fun uiBridgeConstantsKeepOldValues() {
        assertEquals("wake_listen", UiBridge.EXTRA_WAKE_LISTEN)
        assertEquals("wake_text", UiBridge.EXTRA_WAKE_TEXT)
        assertEquals("foreground", UiBridge.EXTRA_FOREGROUND)
        assertEquals("com.xlm.aperiolite.DOT_WAKE_FINAL",
            UiBridge.ACTION_DOT_WAKE_FINAL)
        assertEquals("com.xlm.aperiolite.DOT_WAKE_LISTEN",
            UiBridge.ACTION_DOT_WAKE_LISTEN)
        assertEquals("com.xlm.aperiolite.ui.MainActivity",
            UiBridge.MAIN_ACTIVITY_CLASS)
        assertEquals("com.xlm.aperiolite.ui.FloatingDotService",
            UiBridge.FLOATING_SERVICE_CLASS)
        assertEquals("com.xlm.aperiolite.voice.WakeService",
            UiBridge.WAKE_SERVICE_CLASS)
    }

    @Test fun uiBridgeHooksRegisterAndClear() {
        var hidden = 0
        UiBridge.registerHooks(UiBridge.Hooks(
            floatingRunning = { true },
            withOverlayHidden = { block ->
                hidden++; block {} },
            wakeCommandFinal = { _, _ -> true },
            startWakeListening = { true },
            showWakePanel = { _, _ -> true },
            updateWakePartial = { _, _ -> }))
        try {
            assertTrue(UiBridge.hooksRegistered())
            var ran = false
            UiBridge.withOverlayHidden { ran = true }
            assertTrue(ran)
            assertEquals(1, hidden)
        } finally {
            UiBridge.clearHooks()
        }
        assertFalse(UiBridge.hooksRegistered())
        // 没钩子兜底：不藏窗但照常执行，不假装藏了
        var ran2 = false
        UiBridge.withOverlayHidden { ran2 = true }
        assertTrue(ran2)
    }

    // ---- PermissionBoundary：与 ModelFirstGate 等价 ----

    @Test fun boundaryMatchesModelFirstGateForModelSource() {
        for (pay in listOf(false, true))
        for (destroy in listOf(false, true))
        for (send in listOf(false, true)) {
            val gate = ModelFirstGate.gate(
                isPaymentFinalStep = pay,
                destroysSystem = destroy,
                fromExternalContent = false,
                isSendOrDelete = send)
            val d = PermissionBoundary.decide(
                RequestSource.MODEL,
                BoundaryFacts(destroysSystem = destroy,
                    paymentFinalStep = pay,
                    sendOrDelete = send))
            val expected = when (gate) {
                FinalGate.DESTROY_SYSTEM ->
                    BoundaryDecision.Refuse(
                        PermissionBoundary.REASON_DESTROY)
                FinalGate.PAYMENT_FINAL_CLICK ->
                    BoundaryDecision.Confirm(
                        PermissionBoundary.REASON_PAYMENT)
                FinalGate.EXTERNAL_SEND_OR_DELETE ->
                    BoundaryDecision.Confirm(
                        PermissionBoundary.REASON_INJECTION)
                FinalGate.NONE -> BoundaryDecision.Allow
            }
            assertEquals("pay=$pay destroy=$destroy send=$send",
                expected, d)
        }
    }

    @Test fun userDirectSendDeleteNeverGated() {
        // 用户自己的发送/删除一律直达，不设门槛
        assertEquals(BoundaryDecision.Allow,
            PermissionBoundary.decide(
                RequestSource.USER_DIRECT,
                BoundaryFacts(sendOrDelete = true)))
        assertEquals(BoundaryDecision.Allow,
            PermissionBoundary.decide(
                RequestSource.REMOTE_DEVICE,
                BoundaryFacts(sendOrDelete = true)))
    }

    @Test fun externalSendDeleteConfirmsUnlessUserAsked() {
        assertEquals(
            BoundaryDecision.Confirm(
                PermissionBoundary.REASON_INJECTION),
            PermissionBoundary.decide(
                RequestSource.EXTERNAL_CONTENT,
                BoundaryFacts(sendOrDelete = true)))
        assertEquals(BoundaryDecision.Allow,
            PermissionBoundary.decide(
                RequestSource.EXTERNAL_CONTENT,
                BoundaryFacts(sendOrDelete = true,
                    userAskedSendOrDelete = true)))
    }

    @Test fun remotePaymentConfirmsAndConfirmOnlyFromLocal() {
        assertEquals(
            BoundaryDecision.Confirm(
                PermissionBoundary.REASON_PAYMENT),
            PermissionBoundary.decide(
                RequestSource.REMOTE_DEVICE,
                BoundaryFacts(paymentFinalStep = true)))
        // 本机用户点过确认才放行；毁系统确认也免不了
        assertEquals(BoundaryDecision.Allow,
            PermissionBoundary.decide(
                RequestSource.REMOTE_DEVICE,
                BoundaryFacts(paymentFinalStep = true,
                    userConfirmed = true)))
        assertEquals(
            BoundaryDecision.Refuse(
                PermissionBoundary.REASON_DESTROY),
            PermissionBoundary.decide(
                RequestSource.REMOTE_DEVICE,
                BoundaryFacts(destroysSystem = true,
                    paymentFinalStep = true,
                    userConfirmed = true)))
    }

    @Test fun unattendedOnlyHarmlessRuns() {
        assertEquals(BoundaryDecision.Allow,
            PermissionBoundary.decide(
                RequestSource.UNATTENDED,
                BoundaryFacts(harmless = true)))
        for (facts in listOf(
            BoundaryFacts(harmless = true,
                paymentFinalStep = true),
            BoundaryFacts(harmless = true,
                costBearing = true),
            BoundaryFacts(harmless = true,
                sendOrDelete = true),
            BoundaryFacts(),
            BoundaryFacts(harmless = true,
                destroysSystem = true))) {
            assertTrue(PermissionBoundary.decide(
                RequestSource.UNATTENDED, facts)
                is BoundaryDecision.Refuse)
        }
    }

    // ---- TaskRecovery：协议词与口径不变 ----

    @Test fun taskLabelsKeepProtocolValues() {
        assertEquals("待 AP 执行", TaskRecovery.PENDING_AP)
        assertEquals("已收到", TaskRecovery.RECEIVED)
        assertEquals("已执行", TaskRecovery.DONE)
        assertEquals("执行失败", TaskRecovery.FAILED)
        assertEquals("需确认", TaskRecovery.NEED_CONFIRM)
        assertEquals("已拒绝", TaskRecovery.REFUSED)
        assertEquals("已过期", TaskRecovery.EXPIRED)
        assertEquals("已回传", TaskRecovery.RETURNED)
    }

    @Test fun terminalAndAckedDifferByReceivedOnly() {
        // 旧口径：终局不含已收到、已确认含——差一位有意
        assertFalse(TaskRecovery.isTerminal(
            TaskRecovery.RECEIVED))
        assertTrue(TaskRecovery.isAcked(
            TaskRecovery.RECEIVED))
        for (s in TaskRecovery.TERMINAL_LABELS) {
            assertTrue(TaskRecovery.isTerminal(s))
            assertTrue(TaskRecovery.isAcked(s))
        }
        assertFalse(TaskRecovery.isAcked(
            TaskRecovery.PENDING_AP))
        assertTrue(TaskRecovery.isTerminal(TaskRecovery.STOPPED))
        assertTrue(TaskRecovery.isAcked(TaskRecovery.STOPPED))
        assertTrue(TaskRecovery.isPending(
            TaskRecovery.PENDING_PC))
        assertTrue(TaskRecovery.isPending(
            TaskRecovery.PENDING_NODE))
    }

    @Test fun mergeScoreMatchesOldWeights() {
        assertEquals(0, TaskRecovery.mergeScore(
            TaskRecovery.PENDING_AP, false, false))
        assertEquals(1, TaskRecovery.mergeScore(
            TaskRecovery.DONE, false, false))
        // 已收到不算终局：合并打分不加分（旧清单同）
        assertEquals(0, TaskRecovery.mergeScore(
            TaskRecovery.RECEIVED, false, false))
        assertEquals(5, TaskRecovery.mergeScore(
            TaskRecovery.DONE, true, true))
        assertEquals(2, TaskRecovery.mergeScore(
            TaskRecovery.PENDING_AP, true, false))
    }

    @Test fun recoveryDecisionsNeverRerunUnknown() {
        val now = 1_000_000L
        val stale = 600_000L
        // 终局不动
        assertEquals(TaskRecovery.Recovery.LEAVE,
            TaskRecovery.recoveryOf(TaskRecovery.DONE,
                now, now - 1, 0, stale))
        // 已收到超时：结果未知，永不重跑
        assertEquals(
            TaskRecovery.Recovery.UNKNOWN_NO_RERUN,
            TaskRecovery.recoveryOf(TaskRecovery.RECEIVED,
                now, now + stale, now - stale - 1, stale))
        // 刚收到/没记时刻：先不动防并发重跑
        assertEquals(TaskRecovery.Recovery.LEAVE,
            TaskRecovery.recoveryOf(TaskRecovery.RECEIVED,
                now, now + stale, now - 1, stale))
        assertEquals(TaskRecovery.Recovery.LEAVE,
            TaskRecovery.recoveryOf(TaskRecovery.RECEIVED,
                now, now + stale, 0, stale))
        // 待执行过期不跑、未过期续跑
        assertEquals(TaskRecovery.Recovery.EXPIRE,
            TaskRecovery.recoveryOf(TaskRecovery.PENDING_AP,
                now, now - 1, 0, stale))
        assertEquals(TaskRecovery.Recovery.RESUME,
            TaskRecovery.recoveryOf(TaskRecovery.PENDING_AP,
                now, now + stale, 0, stale))
        // 已收到先于过期判定（旧 classify 同序）
        assertEquals(TaskRecovery.Recovery.LEAVE,
            TaskRecovery.recoveryOf(TaskRecovery.RECEIVED,
                now, now - 1, now - 1, stale))
    }
}
