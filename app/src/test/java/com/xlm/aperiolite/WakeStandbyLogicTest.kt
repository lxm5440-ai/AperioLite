package com.xlm.aperiolite

import android.speech.SpeechRecognizer
import com.xlm.aperiolite.voice.WakeStandbyLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 唤醒/通话让开状态：心跳重建、让开残留、状态文案。 */
class WakeStandbyLogicTest {
    @Test fun staleHoldOnlyAfterGraceAndNoCall() {
        val t = 100_000L
        // 刚 hold、保活还没接上：不清
        assertFalse(WakeStandbyLogic.isStaleHold(true, t, false, t + 5_000L))
        // 过了宽限又没真通话：残留，清
        assertTrue(WakeStandbyLogic.isStaleHold(true, t, false, t + 16_000L))
        // 真通话中：永远不清
        assertFalse(WakeStandbyLogic.isStaleHold(true, t, true, t + 600_000L))
        // 没 hold / 没时间戳：不清
        assertFalse(WakeStandbyLogic.isStaleHold(false, t, false, t + 600_000L))
        assertFalse(WakeStandbyLogic.isStaleHold(true, 0L, false, t + 600_000L))
    }

    @Test fun rebuildWhenThreadDeadOrHeartbeatStale() {
        val t = 100_000L
        // 不该待命（通话让开/确认中/暂停）：不重建
        assertFalse(WakeStandbyLogic.shouldRebuild(false, false, 0L, 0L, t))
        // 该待命但线程不在：重建
        assertTrue(WakeStandbyLogic.shouldRebuild(true, false, t, t, t))
        // 线程在、心跳新鲜：不重建
        assertFalse(WakeStandbyLogic.shouldRebuild(
            true, true, t - 1_000L, t - 60_000L, t))
        // 线程在但 10 秒没帧：重建
        assertTrue(WakeStandbyLogic.shouldRebuild(
            true, true, t - 11_000L, t - 60_000L, t))
        // 刚启动还没读到帧：给启动留时间，不误重建
        assertFalse(WakeStandbyLogic.shouldRebuild(
            true, true, 0L, t - 2_000L, t))
        // 启动后一直没帧超过超时：重建
        assertTrue(WakeStandbyLogic.shouldRebuild(
            true, true, 0L, t - 11_000L, t))
    }

    @Test fun stateLabelPriorities() {
        val t = 100_000L
        assertEquals("通话占用，待命让开", WakeStandbyLogic.stateLabel(
            true, true, true, t + 9_000L, 0L, true, t))
        assertEquals("确认中", WakeStandbyLogic.stateLabel(
            true, true, false, 0L, 0L, true, t))
        assertEquals("待命低功耗听唤醒词", WakeStandbyLogic.stateLabel(
            true, false, false, 0L, 0L, true, t))
        assertEquals("待命重建中", WakeStandbyLogic.stateLabel(
            true, false, false, 0L, 0L, false, t))
        assertTrue(WakeStandbyLogic.stateLabel(
            true, false, false, t + 60_000L, 0L, true, t)
            .startsWith("暂停到"))
    }

    @Test fun serviceErrorsNeverCountAsNoisePenalty() {
        // 语言不支持 12/13（真机截图连环「歇一会儿」真因）：
        // 没听到说话也记故障 3，不记噪声误触发 1
        assertEquals(3, WakeStandbyLogic.errorFinishKind(12, false))
        assertEquals(3, WakeStandbyLogic.errorFinishKind(13, false))
        assertEquals(3, WakeStandbyLogic.errorFinishKind(12, true))
        // 联网/权限/未知码同理不惩罚
        assertEquals(3, WakeStandbyLogic.errorFinishKind(
            SpeechRecognizer.ERROR_NETWORK, false))
        assertEquals(3, WakeStandbyLogic.errorFinishKind(
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, false))
        assertEquals(3, WakeStandbyLogic.errorFinishKind(99, false))
        // 只有没匹配/说话超时算没喊对
        assertEquals(1, WakeStandbyLogic.errorFinishKind(
            SpeechRecognizer.ERROR_NO_MATCH, false))
        assertEquals(2, WakeStandbyLogic.errorFinishKind(
            SpeechRecognizer.ERROR_NO_MATCH, true))
        assertEquals(1, WakeStandbyLogic.errorFinishKind(
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT, false))
        assertEquals(2, WakeStandbyLogic.errorFinishKind(
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT, true))
    }

    @Test fun faultBlankEscalatesOnlyOnRepeatedFaults() {
        // 第一次故障只屏蔽 4 秒：网络抖动马上重喊就能进
        assertEquals(4_000L, WakeStandbyLogic.faultBlankMs(1))
        // 连环故障（引擎连不上/不支持中文）逐次拉长停响，
        // 不再每停顿一次就启动一轮报错；30 秒封顶不装聋到底
        assertEquals(10_000L, WakeStandbyLogic.faultBlankMs(2))
        assertEquals(20_000L, WakeStandbyLogic.faultBlankMs(3))
        assertEquals(30_000L, WakeStandbyLogic.faultBlankMs(4))
        assertEquals(30_000L, WakeStandbyLogic.faultBlankMs(99))
    }
}
