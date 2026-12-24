package com.xlm.aperiolite

import com.xlm.aperiolite.voice.WakeEventKind
import com.xlm.aperiolite.voice.WakeStatsLogic
import com.xlm.aperiolite.voice.WakeVad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 唤醒分数/误唤醒计数纯逻辑（2026-12-24 修复批4）：
 * 分桶对齐 WakeWordMatcher 分级、误唤醒口径、差一点
 * 峰值、摘要只报真数。存储层（WakeStatsStore）只存
 * 数字与类别名，不存音频/正文，此处不测 Android 存储。
 */
class WakeStatsTest {

    @Test fun scoreBucketsAlignMatcherGrades() {
        // 无分：离线命中/声纹无档案/异常值不编分
        assertEquals(-1, WakeStatsLogic.scoreBucket(null))
        assertEquals(-1, WakeStatsLogic.scoreBucket(-1.0))
        assertEquals(-1, WakeStatsLogic.scoreBucket(Double.NaN))
        assertEquals(0, WakeStatsLogic.scoreBucket(0.30))
        // 弱命中 0.55 / 强命中 0.80 / 连说 0.95 / 原字 1.00
        assertEquals(1, WakeStatsLogic.scoreBucket(0.55))
        assertEquals(1, WakeStatsLogic.scoreBucket(0.79))
        assertEquals(2, WakeStatsLogic.scoreBucket(0.80))
        assertEquals(2, WakeStatsLogic.scoreBucket(0.94))
        assertEquals(3, WakeStatsLogic.scoreBucket(0.95))
        assertEquals(3, WakeStatsLogic.scoreBucket(1.00))
    }

    @Test fun foldCountsHitsAndFalseWakes() {
        var s = WakeStatsLogic.Snapshot()
        s = WakeStatsLogic.fold(s, WakeEventKind.OFFLINE_HIT,
            nowMs = 1_000L)
        s = WakeStatsLogic.fold(s, WakeEventKind.ONLINE_HIT,
            score = 1.00, nowMs = 2_000L)
        s = WakeStatsLogic.fold(s, WakeEventKind.ONLINE_HIT,
            score = 0.55, nowMs = 3_000L)
        s = WakeStatsLogic.fold(s, WakeEventKind.FALSE_NOISE,
            nowMs = 4_000L)
        s = WakeStatsLogic.fold(s, WakeEventKind.FALSE_SPEECH,
            nowMs = 5_000L)
        s = WakeStatsLogic.fold(s, WakeEventKind.VOICEPRINT_BLOCKED,
            score = 0.30, nowMs = 6_000L)
        s = WakeStatsLogic.fold(s, WakeEventKind.FAULT,
            nowMs = 7_000L)
        s = WakeStatsLogic.fold(s, WakeEventKind.NEAR_MISS,
            nowMs = 8_000L, nearMissPeak = 1.85)
        s = WakeStatsLogic.fold(s, WakeEventKind.NEAR_MISS,
            nowMs = 9_000L, nearMissPeak = 1.40)

        assertEquals(3, s.hits)
        // 误唤醒=噪声+说话非唤醒+声纹拦；故障/差一点不算
        assertEquals(3, s.falseWakes)
        assertEquals(1, s.count(WakeEventKind.FAULT))
        assertEquals(2, s.count(WakeEventKind.NEAR_MISS))
        // 分数桶：0.30→0，0.55→1，1.00→3；其余无分
        assertEquals(listOf(1, 1, 0, 1), s.buckets)
        assertEquals(6, s.unknownScore)
        assertEquals("NEAR_MISS", s.lastKind)
        assertEquals(-1, s.lastScoreX100)
        assertEquals(9_000L, s.lastAtMs)
        // 差一点峰值：上次 1.40、历史最大 1.85（×100 存）
        assertEquals(140, s.nearMissLastPeakX100)
        assertEquals(185, s.nearMissMaxPeakX100)
    }

    @Test fun summaryReportsRealNumbersOnly() {
        assertEquals("唤醒计数还没记过",
            WakeStatsLogic.summary(WakeStatsLogic.Snapshot()))
        var s = WakeStatsLogic.Snapshot()
        s = WakeStatsLogic.fold(s, WakeEventKind.OFFLINE_HIT,
            nowMs = 1_000L)
        s = WakeStatsLogic.fold(s, WakeEventKind.FALSE_NOISE,
            nowMs = 2_000L)
        val text = WakeStatsLogic.summary(s)
        assertTrue(text, "已唤醒 1 次" in text)
        assertTrue(text, "误唤醒 1 次" in text)
        assertTrue(text, "差一点 0 次" in text)
        // 没带分事件就不报分数分布，不编
        assertTrue(text, "命中分" !in text)
    }

    @Test fun vadWindowPeakSurvivesScoreDrain() {
        val w = WakeVad.Window()
        // 攒过差一点线（1.3）但没到触发线 2.2
        assertTrue(!w.feed(0.50, loud = true))
        assertTrue(!w.feed(0.50, loud = true))
        assertTrue("峰值应攒过 1.3，实际 ${w.peakScore}",
            w.peakScore >= 1.3)
        val peak = w.peakScore
        // 静默把分散到 0，峰值仍读得到（差一点留痕靠它）
        repeat(20) { w.feed(0.0, loud = false) }
        assertEquals(0.0, w.score, 0.0)
        assertEquals(peak, w.peakScore, 0.0)
        // 读完清峰值，下一轮从新峰值算
        w.clearPeak()
        assertEquals(0.0, w.peakScore, 0.0)
        // reset 连峰值一起清
        w.feed(0.50, loud = true)
        assertTrue(w.peakScore > 0.0)
        w.reset()
        assertEquals(0.0, w.peakScore, 0.0)
        assertEquals(0.0, w.score, 0.0)
    }
}
