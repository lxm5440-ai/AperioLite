package com.xlm.aperiolite

import com.xlm.aperiolite.voice.BargeInDetector
import com.xlm.aperiolite.voice.FollowUpSilenceLogic
import com.xlm.aperiolite.voice.MicEntry
import com.xlm.aperiolite.voice.MicOwner
import com.xlm.aperiolite.voice.MicOwnerStateMachine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 唤醒单麦所有者状态机审计单测：待命/确认/会话/插话/通话
 * 互斥、5 秒无话结束、报读回声不误停插话判定。
 * 接线（各入口真过判定）靠代码审查+真机验收。
 */
class MicOwnerStateMachineTest {

    private fun snap(call: Boolean = false, session: Boolean = false,
                     barge: Boolean = false,
                     checking: Boolean = false,
                     suppressUntil: Long = 0L,
                     now: Long = 100_000L) =
        MicOwnerStateMachine.Snapshot(
            call, session, barge, checking, suppressUntil, now)

    @Test fun ownerPriorityCallBargeSessionCheckingStandby() {
        assertEquals(MicOwner.STANDBY, snap().owner)
        assertEquals(MicOwner.CHECKING, snap(checking = true).owner)
        assertEquals(MicOwner.SESSION, snap(session = true,
            checking = true).owner)
        assertEquals(MicOwner.BARGE, snap(session = true,
            barge = true).owner)
        assertEquals(MicOwner.CALL, snap(call = true,
            session = true, barge = true).owner)
        // 暂停租约期内算会话让开，不算待命
        assertEquals(MicOwner.SESSION,
            snap(suppressUntil = 200_000L).owner)
    }

    @Test fun standbyOnlyWhenEveryGateOpen() {
        assertTrue(MicOwnerStateMachine.canStandby(true, snap()))
        assertFalse(MicOwnerStateMachine.canStandby(false, snap()))
        assertFalse(MicOwnerStateMachine.canStandby(
            true, snap(call = true)))
        assertFalse(MicOwnerStateMachine.canStandby(
            true, snap(session = true)))
        assertFalse(MicOwnerStateMachine.canStandby(
            true, snap(barge = true)))
        assertFalse(MicOwnerStateMachine.canStandby(
            true, snap(checking = true)))
        assertFalse(MicOwnerStateMachine.canStandby(
            true, snap(suppressUntil = 200_000L)))
        // 租约刚到期：待命回来，二次唤醒有着落
        assertTrue(MicOwnerStateMachine.canStandby(
            true, snap(suppressUntil = 100_000L)))
    }

    @Test fun checkingAbortsWhenMicGrabbedDuringTriggerRace() {
        assertTrue(MicOwnerStateMachine.canStartChecking(snap()))
        // 触发帧读完到置位之间任一所有者抢麦：放弃确认轮
        assertFalse(MicOwnerStateMachine.canStartChecking(
            snap(session = true)))
        assertFalse(MicOwnerStateMachine.canStartChecking(
            snap(barge = true)))
        assertFalse(MicOwnerStateMachine.canStartChecking(
            snap(call = true)))
        assertFalse(MicOwnerStateMachine.canStartChecking(
            snap(suppressUntil = 200_000L)))
    }

    @Test fun resumeOnlyAfterLastOwnerReleases() {
        assertTrue(MicOwnerStateMachine.resumeAllowed(snap()))
        assertFalse(MicOwnerStateMachine.resumeAllowed(
            snap(session = true)))
        assertFalse(MicOwnerStateMachine.resumeAllowed(
            snap(barge = true)))
        assertFalse(MicOwnerStateMachine.resumeAllowed(
            snap(call = true)))
        assertFalse(MicOwnerStateMachine.resumeAllowed(
            snap(checking = true)))
    }

    @Test fun callHoldNotReleasedWhileCallReallyActive() {
        // 保活孤儿自停的 release 不许放真通话的让开
        assertFalse(MicOwnerStateMachine.callReleaseAllowed(true))
        // 挂断先清回调再 release：放行，待命回来
        assertTrue(MicOwnerStateMachine.callReleaseAllowed(false))
    }

    @Test fun followUpSilenceEndsAfterFiveQuietSeconds() {
        val t = 100_000L
        // 开麦 4 秒没话：复检等满 5 秒
        assertTrue(FollowUpSilenceLogic.decide(
            t + 4_000L, t, 0L, t)
            is FollowUpSilenceLogic.Decision.Recheck)
        // 开麦满 5 秒、没活动：结束释放
        assertTrue(FollowUpSilenceLogic.decide(
            t + 5_000L, t, 0L, t)
            is FollowUpSilenceLogic.Decision.End)
        // 4.9 秒刚开口（有活动、临时文字没回来）：不误结束
        assertTrue(FollowUpSilenceLogic.decide(
            t + 5_000L, t, 0L, t + 4_900L)
            is FollowUpSilenceLogic.Decision.Recheck)
        // 环境噪声一直刷活动：20 秒硬结束不无限占麦
        assertTrue(FollowUpSilenceLogic.decide(
            t + 20_000L, t, 0L, t + 19_900L)
            is FollowUpSilenceLogic.Decision.End)
    }

    @Test fun followUpSilenceTracksLastPartialNotListenStart() {
        val t = 100_000L
        // 说到第 8 秒出临时文字，之后没更新满 5 秒：不结束
        assertTrue(FollowUpSilenceLogic.decide(
            t + 12_000L, t, t + 8_000L, t + 8_000L)
            is FollowUpSilenceLogic.Decision.Recheck)
        // 临时文字卡住满 5 秒（正常静默 1.2 秒就收尾）：结束
        assertTrue(FollowUpSilenceLogic.decide(
            t + 13_000L, t, t + 8_000L, t + 8_000L)
            is FollowUpSilenceLogic.Decision.End)
        // 朗读等念完超上限：结束，不无限轮询占持有
        assertFalse(FollowUpSilenceLogic.speakWaitExpired(t, 0L))
        assertTrue(FollowUpSilenceLogic.speakWaitExpired(
            t + FollowUpSilenceLogic.MAX_SPEAK_WAIT_MS + 1L, t))
    }

    @Test fun voiceprintRefusedWhileAnyOwnerHoldsMic() {
        // 声纹录入最严：任一所有者占麦都不开第二路录音
        assertTrue(MicOwnerStateMachine.entryAllowed(
            MicEntry.VOICEPRINT, snap()))
        assertFalse(MicOwnerStateMachine.entryAllowed(
            MicEntry.VOICEPRINT, snap(session = true)))
        assertFalse(MicOwnerStateMachine.entryAllowed(
            MicEntry.VOICEPRINT, snap(barge = true)))
        assertFalse(MicOwnerStateMachine.entryAllowed(
            MicEntry.VOICEPRINT, snap(checking = true)))
        assertFalse(MicOwnerStateMachine.entryAllowed(
            MicEntry.VOICEPRINT, snap(call = true)))
    }

    @Test fun sessionListenArbitrationSelfVsOther() {
        // 没人占：手动/面板/小窗听一句放行
        assertTrue(MicOwnerStateMachine.entryAllowed(
            MicEntry.SESSION_LISTEN, snap()))
        // 别人会话持有、自己没持有：拒，不双开
        assertFalse(MicOwnerStateMachine.entryAllowed(
            MicEntry.SESSION_LISTEN, snap(session = true)))
        // 自己会话续听/等确认听/交接中已持有：放行
        assertTrue(MicOwnerStateMachine.entryAllowed(
            MicEntry.SESSION_LISTEN, snap(session = true),
            selfSessionHeld = true))
        // 确认识别/通话占麦：自己持有也不放行
        assertFalse(MicOwnerStateMachine.entryAllowed(
            MicEntry.SESSION_LISTEN,
            snap(session = true, checking = true),
            selfSessionHeld = true))
        assertFalse(MicOwnerStateMachine.entryAllowed(
            MicEntry.SESSION_LISTEN, snap(call = true),
            selfSessionHeld = true))
        // 自己插话录音转听放行，别人的插话录音拒
        assertTrue(MicOwnerStateMachine.entryAllowed(
            MicEntry.SESSION_LISTEN,
            snap(session = true, barge = true),
            selfSessionHeld = true, selfBargeHeld = true))
        assertFalse(MicOwnerStateMachine.entryAllowed(
            MicEntry.SESSION_LISTEN,
            snap(session = true, barge = true),
            selfSessionHeld = true, selfBargeHeld = false))
    }

    @Test fun generatingSpeakingWaitingConfirmHoldAllowed() {
        // 只持有让开不开麦：多会话各持令牌，待命等全释放
        for (e in listOf(MicEntry.GENERATING,
                MicEntry.SPEAKING, MicEntry.WAITING_CONFIRM))
            assertTrue(MicOwnerStateMachine.entryAllowed(
                e, snap(session = true, barge = true)))
    }

    @Test fun bargeListensWhileWaitingConfirm() {
        // 等确认提示念完（不生成不朗读）插话监听仍录，
        // 用户说「确认/取消」能进来；识别器在听时让麦
        assertTrue(MicOwnerStateMachine.bargeInterruptible(
            listening = false, busy = false,
            speaking = false, waitingConfirm = true))
        assertTrue(MicOwnerStateMachine.bargeInterruptible(
            false, busy = true, speaking = false,
            waitingConfirm = false))
        assertTrue(MicOwnerStateMachine.bargeInterruptible(
            false, busy = false, speaking = true,
            waitingConfirm = false))
        assertFalse(MicOwnerStateMachine.bargeInterruptible(
            listening = true, busy = true,
            speaking = true, waitingConfirm = true))
        assertFalse(MicOwnerStateMachine.bargeInterruptible(
            false, busy = false, speaking = false,
            waitingConfirm = false))
    }

    @Test fun followUpChainStartPreservedAcrossSilentRetry() {
        val t = 100_000L
        // 新链起算；静默重试轮共用第一轮时刻不拖长 5 秒
        assertEquals(t, FollowUpSilenceLogic.chainStart(
            0L, t, newChain = true))
        assertEquals(t, FollowUpSilenceLogic.chainStart(
            t, t + 3_000L, newChain = false))
        // 下一轮答完新链重新起算
        assertEquals(t + 30_000L,
            FollowUpSilenceLogic.chainStart(
                t, t + 30_000L, newChain = true))
        // 残留旧链过硬上限：重新起算不一开麦就结束
        assertEquals(t + 25_000L,
            FollowUpSilenceLogic.chainStart(
                t, t + 25_000L, newChain = false))
        // 链时刻算 5 秒：重试到第 5 秒仍结束，不因重试
        // 刷新开麦时刻再等一轮
        assertTrue(FollowUpSilenceLogic.decide(
            t + 5_000L,
            FollowUpSilenceLogic.chainStart(
                t, t + 3_000L, newChain = false),
            0L, t) is FollowUpSilenceLogic.Decision.End)
    }

    @Test fun ownReadingEchoDoesNotStopReading() {
        // 无回声消除外放朗读：回声 rms 900、门限 300，
        // 旧固定 1.8 倍门限（540）回声轻松攒满帧误停；
        // 现在保护期学回声峰值，保护期后同响度不触发
        val d = BargeInDetector(echoCancelled = false)
        var since = 0L
        while (since < 900L) {
            assertFalse(d.feed(since, 0.9, 900.0, 300.0))
            since += 20L
        }
        repeat(50) {
            assertFalse(d.feed(since, 0.9, 900.0, 300.0))
            since += 20L
        }
        // 真插话明显高过回声峰值（900*1.35=1215）：触发
        var fired = false
        repeat(12) {
            if (d.feed(since, 0.9, 1_500.0, 300.0)) fired = true
            since += 20L
        }
        assertTrue(fired)
    }

    @Test fun echoCancelledPathUnchangedByEchoPeak() {
        // 通话有回声消除：不学回声峰值，普通档照常跟手
        val d = BargeInDetector(echoCancelled = true)
        var fired = false
        var since = 0L
        repeat(30) {
            if (d.feed(since, 0.6, 400.0, 300.0)) fired = true
            since += 20L
        }
        assertTrue(fired)
    }
}
