package com.xlm.aperiolite

import com.xlm.aperiolite.ui.StepProgress
import com.xlm.aperiolite.voice.BargeInDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-23 体验攒批：首字打断/简洁进展/卡住只问关键选择。 */
class ExperienceBatchTest {

    @Test
    fun strongSpeechStopsInThreeFramesMidPlayback() {
        val d = BargeInDetector(echoCancelled = true)
        // 播报中途开口：强人声 3 帧（60ms）即停，不等整句
        assertFalse(d.feed(2000, 0.9, 900.0, 300.0))
        assertFalse(d.feed(2020, 0.9, 900.0, 300.0))
        assertTrue(d.feed(2040, 0.9, 900.0, 300.0))
    }

    @Test
    fun onsetEchoDoesNotPreloadFrames() {
        val d = BargeInDetector(echoCancelled = true)
        // 起音保护期内强回声不计数，保护过后还要真持续
        repeat(10) { assertFalse(d.feed(it * 8L, 0.95, 1200.0, 300.0)) }
        assertFalse(d.feed(100, 0.9, 900.0, 300.0))
        assertFalse(d.feed(120, 0.9, 900.0, 300.0))
        assertTrue(d.feed(140, 0.9, 900.0, 300.0))
    }

    @Test
    fun normalSpeechNeedsEightFramesCoughDoesNot() {
        val d = BargeInDetector(echoCancelled = true)
        // 普通音量：8 帧（160ms）停；中间断一帧重新数
        repeat(7) { assertFalse(d.feed(1000 + it * 20L, 0.6, 400.0, 300.0)) }
        assertTrue(d.feed(1200, 0.6, 400.0, 300.0))
        val cough = BargeInDetector(echoCancelled = true)
        assertFalse(cough.feed(1000, 0.9, 900.0, 300.0))
        assertFalse(cough.feed(1020, 0.1, 100.0, 300.0))
        assertFalse(cough.feed(1040, 0.9, 900.0, 300.0))
    }

    @Test
    fun micFallbackNeverUsesStrongPath() {
        val d = BargeInDetector(echoCancelled = false)
        // 无回声消除严档：起音保护900ms+12帧，防朗读
        // 回声说两字就停；900ms内回声只学峰值不计数，
        // 保护期后插话须明显高过回声峰值才触发
        repeat(10) { assertFalse(d.feed(100 + it * 20L, 0.95, 900.0, 300.0)) }
        repeat(11) { assertFalse(d.feed(1000 + it * 20L, 0.95, 1500.0, 300.0)) }
        assertTrue(d.feed(1240, 0.95, 1500.0, 300.0))
        // 概率不够严门限不算
        val quiet = BargeInDetector(echoCancelled = false)
        repeat(20) { assertFalse(quiet.feed(1000 + it * 20L, 0.55, 500.0, 300.0)) }
    }

    @Test
    fun conciseCurrentDropsParamsAndEnglish() {
        assertEquals("（2/5）正在搜索",
            StepProgress.conciseCurrent(
                "（2/5）正在搜索（web_search），参数：很长的查询词…"))
        assertTrue(StepProgress.conciseCurrent(
            "调用模型生成回复".repeat(10)).length <= 48)
    }

    @Test
    fun stuckHintOnlyAfterLongStep() {
        assertEquals("", StepProgress.stuckHint(10_000))
        assertTrue(StepProgress.stuckHint(30_000).contains("继续等"))
    }
}
