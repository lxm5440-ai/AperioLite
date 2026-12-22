package com.xlm.aperiolite

import com.xlm.aperiolite.voice.WakeVad
import com.xlm.aperiolite.voice.WakeVoiceprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * 声纹软验证 + 两级听第一级便宜筛选：
 * 同一个人远近喊要像、不同音高/音色要不像；
 * 默认不拦、严格只拦明显陌生人、没档案 fail-open。
 */
class WakeVoiceprintTest {

    /** 合成嗓音：基频 + 谐波权重（音色）+ 音量。 */
    private fun voice(
        f0: Double, weights: DoubleArray, amp: Double = 6000.0,
        frames: Int = 60,
    ): List<ShortArray> {
        var phase = 0.0
        return List(frames) {
            ShortArray(320) {
                phase += 2 * PI * f0 / 16000.0
                var v = 0.0
                for (h in weights.indices) {
                    v += weights[h] * sin(phase * (h + 1))
                }
                (v * amp).toInt().coerceIn(-30000, 30000)
                    .toShort()
            }
        }
    }

    private val ownerWeights =
        doubleArrayOf(1.0, 0.6, 0.35, 0.2, 0.12, 0.06)
    private val otherWeights =
        doubleArrayOf(0.5, 1.0, 0.8, 0.5, 0.3, 0.2)

    private fun ownerProfile(): WakeVoiceprint.Profile {
        var p: WakeVoiceprint.Profile? = null
        for (amp in listOf(6000.0, 3000.0, 9000.0)) {
            val emb = WakeVoiceprint.embedding(
                voice(120.0, ownerWeights, amp))!!
            p = p?.merged(emb)
                ?: WakeVoiceprint.Profile.first(emb)
        }
        return p!!
    }

    @Test fun sameSpeakerNearAndFarScoresOwner() {
        val p = ownerProfile()
        for (amp in listOf(2500.0, 6000.0, 10000.0)) {
            val emb = WakeVoiceprint.embedding(
                voice(122.0, ownerWeights, amp))!!
            val d = WakeVoiceprint.decide(p, emb, strict = true)
            assertTrue("amp=$amp score=${d.score}", d.allow)
            assertEquals(WakeVoiceprint.Verdict.OWNER, d.verdict)
        }
    }

    @Test fun differentSpeakerScoresLowerAndStrictBlocks() {
        val p = ownerProfile()
        val emb = WakeVoiceprint.embedding(
            voice(240.0, otherWeights))!!
        val soft = WakeVoiceprint.decide(p, emb, strict = false)
        // 默认只记分不拦：声纹判错不能把主人挡外面
        assertTrue(soft.allow)
        val strict = WakeVoiceprint.decide(p, emb, strict = true)
        assertTrue(
            "score=${strict.score}",
            strict.score < WakeVoiceprint.OWNER_SCORE)
        if (strict.verdict == WakeVoiceprint.Verdict.STRANGER) {
            assertFalse(strict.allow)
        }
    }

    @Test fun noProfileOrShortSampleFailsOpen() {
        val emb = WakeVoiceprint.embedding(
            voice(120.0, ownerWeights))!!
        assertTrue(WakeVoiceprint.decide(null, emb, true).allow)
        assertTrue(WakeVoiceprint.decide(
            ownerProfile(), null, true).allow)
        // 样本不足 3 遍不启用判定
        val one = WakeVoiceprint.Profile.first(emb)!!
        assertTrue(WakeVoiceprint.decide(one, emb, true).allow)
        // 太短/静默提不出向量
        assertNull(WakeVoiceprint.embedding(
            voice(120.0, ownerWeights, frames = 5)))
        assertNull(WakeVoiceprint.embedding(
            List(60) { ShortArray(320) }))
    }

    @Test fun qualityRejectsQuietAndShort() {
        assertFalse(WakeVoiceprint.quality(
            voice(120.0, ownerWeights, amp = 60.0)).ok)
        assertFalse(WakeVoiceprint.quality(
            voice(120.0, ownerWeights, frames = 8)).ok)
        assertTrue(WakeVoiceprint.quality(
            voice(120.0, ownerWeights)).ok)
    }

    @Test fun profileEncodeDecodeRoundTrip() {
        val p = ownerProfile()
        val back = WakeVoiceprint.Profile.decode(p.encode())
        assertNotNull(back)
        assertEquals(p.samples, back!!.samples)
        assertEquals(p.mean.size, back.mean.size)
        for (i in p.mean.indices) {
            assertTrue(kotlin.math.abs(
                p.mean[i] - back.mean[i]) < 0.001)
        }
        assertNull(WakeVoiceprint.Profile.decode("坏数据"))
        assertNull(WakeVoiceprint.Profile.decode(""))
    }

    @Test fun cheapFirstLevelSkipsBandOnSilenceOnly() {
        // 静默帧：跳过频带计算，概率仍为 0（不改变判定）
        val quiet = ShortArray(320) { 30 }
        val q = WakeVad.analyze(quiet, 320, 16000,
            skipBandBelowRms = 200.0)
        assertEquals(0.0, q.bandRatio, 0.0)
        assertEquals(0.0,
            WakeVad.speechProbability(q, 364.0), 0.0)
        // 真人声帧：照常算频带，概率过门
        val loud = voice(150.0, ownerWeights)[10]
        val l = WakeVad.analyze(loud, 320, 16000,
            skipBandBelowRms = 200.0)
        assertTrue(l.bandRatio > 0.0)
        assertTrue(WakeVad.speechProbability(l, 364.0) > 0.35)
    }
}
