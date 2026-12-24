package com.xlm.aperiolite

import com.xlm.aperiolite.voice.MicListenWatchdogLogic
import com.xlm.aperiolite.voice.StandbyHoldOwners
import com.xlm.aperiolite.voice.WakeStandbyLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 麦克风一直占用审计单测：会话持有待命让开（不靠 15 秒
 * 租约）、听一句卡死看门狗、待命/会话/插话状态明示。
 * 接线（各结束路径真调用释放）靠代码审查+真机验收。
 */
class MicReleaseAuditTest {

    @Test fun standbyReturnsOnlyAfterAllSessionsRelease() {
        val holds = StandbyHoldOwners()
        val floating = Any(); val main = Any(); val assist = Any()
        val t = 100_000L
        assertTrue(holds.acquire(floating, t))
        assertFalse(holds.acquire(main, t))
        // 同令牌重复持有只续期不叠计数：释放一次就真放
        assertFalse(holds.acquire(floating, t + 60_000L))
        assertEquals(2, holds.count())
        // 底部窗结束释放自己的，主界面会话还在：待命不回来
        assertFalse(holds.release(floating))
        assertTrue(holds.isHeld())
        // 释放没持有过的令牌不动别人的持有
        assertFalse(holds.release(assist))
        assertTrue(holds.contains(main))
        // 最后一个释放：待命可以回来，二次唤醒有着落
        assertTrue(holds.release(main))
        assertFalse(holds.isHeld())
    }

    @Test fun staleHoldPrunedButFreshHoldKept() {
        val holds = StandbyHoldOwners()
        val leaked = Any(); val alive = Any()
        val t = 1_000_000L
        holds.acquire(leaked, t)
        holds.acquire(alive, t + 14 * 60_000L)
        // 漏释放的残留超过 15 分钟清掉，还在续期的保留
        assertEquals(1, holds.pruneStale(
            t + 16 * 60_000L, 15 * 60_000L))
        assertFalse(holds.contains(leaked))
        assertTrue(holds.contains(alive))
        assertEquals(0, holds.pruneStale(
            t + 16 * 60_000L, 15 * 60_000L))
    }

    @Test fun canStandbyBlockedBySessionAndBarge() {
        val t = 100_000L
        // 全放行才待命（低功耗听唤醒词）
        assertTrue(WakeStandbyLogic.canStandby(
            true, false, false, 0L, bargeBlocked = false,
            sessionHeld = false, now = t))
        // 会话听/答/等确认中：待命让开不双开
        assertFalse(WakeStandbyLogic.canStandby(
            true, false, false, 0L, bargeBlocked = false,
            sessionHeld = true, now = t))
        // 插话监听录音中：待命让开
        assertFalse(WakeStandbyLogic.canStandby(
            true, false, false, 0L, bargeBlocked = true,
            sessionHeld = false, now = t))
    }

    @Test fun stateLabelDistinguishesStandbySessionBarge() {
        val t = 100_000L
        assertEquals("待命低功耗听唤醒词",
            WakeStandbyLogic.stateLabel(
                true, false, false, 0L, 0L, true, now = t))
        assertEquals("会话听/答中，待命让开",
            WakeStandbyLogic.stateLabel(
                true, false, false, 0L, 0L, true,
                sessionHeld = true, now = t))
        assertEquals("插话监听中，待命让开",
            WakeStandbyLogic.stateLabel(
                true, false, false, 0L, 0L, true,
                bargeBlocked = true, now = t))
        assertEquals("通话占用，待命让开",
            WakeStandbyLogic.stateLabel(
                true, false, true, 0L, 0L, true, now = t))
    }

    @Test fun listenWatchdogOnlyForceStopsWhenStuck() {
        val t = 100_000L
        // 正常听一句几秒：不砍
        assertFalse(MicListenWatchdogLogic.shouldForceStop(
            t, t, t + 5_000L))
        // 整轮很久但刚有活动（持续说话出临时文字）：不砍
        assertFalse(MicListenWatchdogLogic.shouldForceStop(
            t, t + 50_000L, t + 55_000L))
        // 整轮超上限且长时间没活动（引擎卡死不回调）：强制收尾
        assertTrue(MicListenWatchdogLogic.shouldForceStop(
            t, t + 1_000L, t + 60_000L))
        // 没开始听（startedAt=0）：不误判
        assertFalse(MicListenWatchdogLogic.shouldForceStop(
            0L, 0L, t + 600_000L))
    }
}
