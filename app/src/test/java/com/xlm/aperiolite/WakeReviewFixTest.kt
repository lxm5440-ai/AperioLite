package com.xlm.aperiolite

import com.xlm.aperiolite.voice.WakeEarconMuteManager
import com.xlm.aperiolite.voice.WakeWordMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 语音审查修复：同音字单次不唤醒、剥前缀先剥句首标点、
 *  提示音静音在 curVol==0 时也能恢复。 */
class WakeReviewFixTest {
    @Test fun homophoneOnceDoesNotWake() {
        // 整句只有同音字单次：人名/日常词，不唤醒
        assertFalse(WakeWordMatcher.isWakeWord("小优"))
        assertFalse(WakeWordMatcher.isWakeWord("小鸥"))
        assertFalse(WakeWordMatcher.isWakeWord("小优来了"))
        // 连说两遍才算
        assertTrue(WakeWordMatcher.isWakeWord("小优小优"))
        assertTrue(WakeWordMatcher.isWakeWord("小优小优打开微信"))
        // 原字单次按现有意图可唤醒（可连着指令说）
        assertTrue(WakeWordMatcher.isWakeWord("小欧"))
        assertTrue(WakeWordMatcher.isWakeWord("小欧打开微信"))
        assertTrue(WakeWordMatcher.isWakeWord("小欧小欧"))
    }

    @Test fun stripWakePrefixStripsLeadingPunctuation() {
        assertEquals("打开微信",
            WakeWordMatcher.stripWakePrefix("，小欧打开微信"))
        assertEquals("打开微信",
            WakeWordMatcher.stripWakePrefix("。 小欧小欧，打开微信"))
        assertEquals("打开微信",
            WakeWordMatcher.stripWakePrefix("嗯，小欧打开微信"))
        // 无唤醒词的指令不误删正文（只剥句首标点）
        assertEquals("打开微信",
            WakeWordMatcher.stripWakePrefix("，打开微信"))
        assertEquals("打开微信",
            WakeWordMatcher.stripWakePrefix("小欧小欧打开微信"))
    }

    @Test fun longFormAndQuotedWakeWord() {
        // 外部方案可取点：「小欧同学」长形整段认、整段剥，
        // 不把「同学打开微信」当指令；仍只认句首，不学句中子串命中
        assertTrue(WakeWordMatcher.isWakeWord("小欧同学"))
        assertTrue(WakeWordMatcher.isWakeWord("小欧同学打开微信"))
        assertEquals("打开微信",
            WakeWordMatcher.stripWakePrefix("小欧同学，打开微信"))
        assertEquals("",
            WakeWordMatcher.stripWakePrefix("小欧同学"))
        assertFalse(WakeWordMatcher.isWakeWord("我想小欧打开微信"))
        assertFalse(WakeWordMatcher.isWakeWord("我想小欧同学打开微信"))
        // 识别带引号/分号冒号标点也认、也剥干净
        assertTrue(WakeWordMatcher.isWakeWord("“小欧”，打开微信"))
        assertEquals("打开微信",
            WakeWordMatcher.stripWakePrefix("“小欧”；打开微信"))
        assertEquals("打开微信",
            WakeWordMatcher.stripWakePrefix("小欧：打开微信"))
    }

    @Test fun wakeScoreTiersAndWeakHitGate() {
        // 强命中：原字/连说两遍/尾音带指令，临时文字即唤醒
        assertTrue(WakeWordMatcher.score("小欧打开微信") >=
            WakeWordMatcher.STRONG_SCORE)
        assertTrue(WakeWordMatcher.score("小优小优") >=
            WakeWordMatcher.STRONG_SCORE)
        assertTrue(WakeWordMatcher.score("欧小欧打开微信") >=
            WakeWordMatcher.STRONG_SCORE)
        // 弱命中：只剩尾音；不命中：同音单次/句中
        assertTrue(WakeWordMatcher.score("欧") in 0.01..0.79)
        assertTrue(WakeWordMatcher.score("小优") == 0.0)
        assertTrue(WakeWordMatcher.score("我想小欧") == 0.0)
        // 弱命中复核：闪一次不唤醒，连续两次唤醒，
        // 中间断掉重数，最终结果弱命中直接唤醒
        val gate = WakeWordMatcher.WakeHitGate()
        assertFalse(gate.feed(0.55))
        assertFalse(gate.feed(0.0))
        assertFalse(gate.feed(0.55))
        assertTrue(gate.feed(0.55))
        assertTrue(gate.feed(1.0))
        assertTrue(gate.feed(0.55, isFinal = true))
        gate.reset()
        assertFalse(gate.feed(0.55))
    }

    @Test fun bestCandidatePicksHighestScoreThenLongest() {
        // 多候选按命中分取胜，不只看第一条
        assertEquals("小欧打开微信", WakeWordMatcher.bestCandidate(
            listOf("小优打开微信", "欧", "小欧打开微信")))
        // 分同取更长的（指令更全）
        assertEquals("小欧打开微信", WakeWordMatcher.bestCandidate(
            listOf("小欧", "小欧打开微信")))
        // 全没命中退回第一条
        assertEquals("今天天气", WakeWordMatcher.bestCandidate(
            listOf("今天天气", "明天天气")))
        assertEquals("", WakeWordMatcher.bestCandidate(emptyList()))
    }

    @Test fun unmuteWhenStreamVolumeReadsZeroAfterMute() {
        // ADJUST_MUTE 后 getStreamVolume 返回 0 的机型：必须能恢复
        assertTrue(WakeEarconMuteManager.shouldRestoreMute(
            fresh = true, isMuted = true, volumeBefore = 10, curVol = 0))
        // 音量读数保持静音前值的机型：照常恢复
        assertTrue(WakeEarconMuteManager.shouldRestoreMute(
            fresh = true, isMuted = true, volumeBefore = 10, curVol = 10))
        // 旧标记没记音量：新鲜且仍静音就恢复
        assertTrue(WakeEarconMuteManager.shouldRestoreMute(
            fresh = true, isMuted = true, volumeBefore = -1, curVol = 0))
        // 用户中途改了音量（非零且不是原值）：不误恢复
        assertFalse(WakeEarconMuteManager.shouldRestoreMute(
            fresh = true, isMuted = true, volumeBefore = 10, curVol = 5))
        // 标记过期（多半是用户后来自己静的音）：不解
        assertFalse(WakeEarconMuteManager.shouldRestoreMute(
            fresh = false, isMuted = true, volumeBefore = 10, curVol = 0))
        // 已经不是静音状态：不动
        assertFalse(WakeEarconMuteManager.shouldRestoreMute(
            fresh = true, isMuted = false, volumeBefore = 10, curVol = 0))
    }
}
