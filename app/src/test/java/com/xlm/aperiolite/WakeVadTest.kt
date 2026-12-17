package com.xlm.aperiolite

import com.xlm.aperiolite.voice.WakeVad
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 待命 VAD 窗口：稳态环境声不许连环启动确认识别，
 * 真人声仍要快触发（不能把唤醒改聋）。
 */
class WakeVadTest {
    @Test fun steadyAmbientBelowThresholdNeverTriggers() {
        // 风扇/街道稳态声：p≈0.52 凑得出像人声、但 rms 没响过
        // 门限（loud=false）。旧版每帧算强帧 60ms 就触发一轮
        // 联网识别，失败回来再触发，麦克风/提示音连环响。
        val w = WakeVad.Window()
        repeat(200) { assertFalse(w.feed(0.52, loud = false)) }
    }

    @Test fun weakAmbientScoreIsCapped() {
        val w = WakeVad.Window()
        repeat(200) { w.feed(0.52, loud = false) }
        assertTrue(w.score <= 5.0)
    }

    @Test fun realSpeechTriggersFast() {
        // 真人声：p 高且真响过门限，约 2 帧（40ms）触发
        val w = WakeVad.Window()
        assertFalse(w.feed(0.84, loud = true))
        assertTrue(w.feed(0.84, loud = true))
    }

    @Test fun quieterSpeechStillTriggers() {
        // 音量小一点：p=0.60 但真响过门限，3 帧触发
        val w = WakeVad.Window()
        assertFalse(w.feed(0.60, loud = true))
        assertFalse(w.feed(0.60, loud = true))
        assertTrue(w.feed(0.60, loud = true))
    }

    @Test fun featurePoorLoudSpeechTriggersOnWeakLine() {
        // 特征偏科（p=0.40）但持续真响：弱线约 200ms 兜底触发，
        // 不装聋
        val w = WakeVad.Window()
        var triggered = false
        repeat(12) { if (w.feed(0.40, loud = true)) triggered = true }
        assertTrue(triggered)
    }

    @Test fun hangoverKeepsScoreAcrossSyllableGap() {
        // 「小欧」字间停顿约 100ms：攒的分不散，第二个字
        // 一到就触发；停顿太久（>hangover+衰减）照样散光
        val w = WakeVad.Window()
        assertFalse(w.feed(0.84, loud = true))
        repeat(5) { assertFalse(w.feed(0.0, loud = false)) }
        assertTrue(w.feed(0.84, loud = true))
        val w2 = WakeVad.Window()
        w2.feed(0.60, loud = true)
        repeat(20) { w2.feed(0.0, loud = false) }
        assertTrue(w2.score == 0.0)
    }

    @Test fun silenceDecaysScore() {
        val w = WakeVad.Window()
        w.feed(0.60, loud = true)
        repeat(10) { assertFalse(w.feed(0.0, loud = false)) }
        assertTrue(w.score == 0.0)
    }
}
