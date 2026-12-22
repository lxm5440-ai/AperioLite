package com.xlm.aperiolite.voice

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 声纹软验证（学三星 Hey ChatGPT / Google Voice Match 的
 * 「先录入本人声音、唤醒时判是不是本人」，但不照搬硬拦）：
 * 零依赖 DSP 声纹——从一段「小欧小欧」里提增益无关的
 * 频带能量分布、基频、过零率、峰值因数组成固定维向量，
 * 录入 3 遍以上取均值当本人档案，唤醒命中时算相似度。
 *
 * 这不是神经说话人模型（那要再塞一个模型+真机调参，
 * 已有框架优化批不加新大框架），区分度有限，所以定位
 * 写死为软验证：
 * - 默认只记录相似度/计数，不拦唤醒——用户的话是最高
 *   指令，声纹判错把主人挡在外面比误唤醒更坏；
 * - 用户自己打开「严格声纹」后，也只拦明显不像本人
 *   （STRANGER）的一档，不确定（UNCERTAIN）照样放行
 *   （感冒、远处、小声时宁可放行）；
 * - 没录入/样本太短/提不出特征一律放行（fail-open），
 *   绝不因为声纹模块故障让唤醒装聋。
 * 档案只存本机特征向量均值，不存录音、不进备份导出
 * （生物特征不外带），设置页可一键清除。
 */
object WakeVoiceprint {

    enum class Verdict { NO_PROFILE, OWNER, UNCERTAIN, STRANGER }

    data class Decision(
        val verdict: Verdict,
        /** 0..1 相似度；没档案/提不出特征为 -1。 */
        val score: Double,
        val allow: Boolean,
    )

    /** 录入质量：不合格明说原因，不拿烂样本污染档案。 */
    data class Quality(
        val ok: Boolean,
        val voicedMs: Int,
        val peak: Int,
        val reason: String,
    )

    const val MIN_SAMPLES = 3
    const val OWNER_SCORE = 0.62
    const val STRANGER_SCORE = 0.42

    // 频带中心：覆盖基频到齿音，分布形状随声道/音色变
    private val bandFreqs =
        doubleArrayOf(150.0, 250.0, 400.0, 650.0, 1000.0,
            1600.0, 2500.0, 3500.0)
    // 向量维：8 频带对数占比 + 基频 + 过零率 + 峰值因数
    const val DIM = 11

    private fun goertzel(
        buf: ShortArray, n: Int, freq: Double, rate: Int,
        mean: Double,
    ): Double {
        val w = 2.0 * Math.PI * freq / rate
        val coeff = 2.0 * cos(w)
        var s0 = 0.0; var s1 = 0.0; var s2 = 0.0
        for (i in 0 until n) {
            s0 = buf[i].toDouble() - mean + coeff * s1 - s2
            s2 = s1; s1 = s0
        }
        val p = s1 * s1 + s2 * s2 - coeff * s1 * s2
        return if (p > 0) p else 0.0
    }

    /** 自相关基频（80~400Hz）：浊音帧才有，相关太低返回 0。 */
    private fun frameF0(
        buf: ShortArray, n: Int, rate: Int, mean: Double,
    ): Double {
        val minLag = rate / 400
        val maxLag = minOf(rate / 80, n - 1)
        if (maxLag <= minLag) return 0.0
        var energy = 0.0
        for (i in 0 until n) {
            val v = buf[i].toDouble() - mean
            energy += v * v
        }
        if (energy <= 0) return 0.0
        var bestLag = 0
        var bestCorr = 0.0
        for (lag in minLag..maxLag) {
            var corr = 0.0
            for (i in 0 until n - lag) {
                corr += (buf[i].toDouble() - mean) *
                    (buf[i + lag].toDouble() - mean)
            }
            corr /= energy
            if (corr > bestCorr) { bestCorr = corr; bestLag = lag }
        }
        return if (bestLag > 0 && bestCorr >= 0.45)
            rate.toDouble() / bestLag else 0.0
    }

    private class Segment(
        val voiced: List<ShortArray>,
        val peak: Int,
        val clipRatio: Double,
    )

    private fun segment(frames: List<ShortArray>): Segment {
        var peak = 0
        var clipped = 0L
        var total = 0L
        val rmsList = ArrayList<Double>(frames.size)
        for (f in frames) {
            var sum = 0.0
            for (v in f) {
                val a = kotlin.math.abs(v.toInt())
                if (a > peak) peak = a
                if (a >= 32000) clipped++
                total++
                sum += v.toDouble() * v.toDouble()
            }
            rmsList.add(if (f.isEmpty()) 0.0
                else sqrt(sum / f.size))
        }
        val peakRms = rmsList.maxOrNull() ?: 0.0
        // 有声帧：够响且不低于本段峰值四分之一（去静默/尾音）
        val floor = maxOf(110.0, peakRms * 0.25)
        val voiced = frames.filterIndexed { i, _ ->
            rmsList[i] >= floor
        }
        return Segment(voiced, peak,
            if (total > 0) clipped.toDouble() / total else 0.0)
    }

    fun quality(frames: List<ShortArray>, rate: Int = 16000): Quality {
        val seg = segment(frames)
        val voicedMs = seg.voiced.sumOf { it.size } * 1000 / rate
        return when {
            seg.peak < 500 -> Quality(false, voicedMs, seg.peak,
                "声音太小，贴近一点再录")
            seg.clipRatio > 0.02 -> Quality(false, voicedMs,
                seg.peak, "声音太响爆音了，离远一点再录")
            voicedMs < 350 -> Quality(false, voicedMs, seg.peak,
                "没听清完整一句，喊完「小欧小欧」再松手")
            else -> Quality(true, voicedMs, seg.peak, "")
        }
    }

    /**
     * 提声纹向量；有声段太短返回 null（调用方 fail-open）。
     * 增益无关：频带只看占比、基频/过零/峰值因数都不随
     * 音量线性变，远近喊的同一个人向量接近。
     */
    fun embedding(
        frames: List<ShortArray>, rate: Int = 16000,
    ): DoubleArray? {
        val seg = segment(frames)
        if (seg.voiced.size < 12) return null
        val bandSum = DoubleArray(bandFreqs.size)
        var zcrSum = 0.0
        var crestSum = 0.0
        val f0s = ArrayList<Double>()
        for (f in seg.voiced) {
            val n = f.size
            var mean = 0.0
            for (v in f) mean += v.toDouble()
            mean /= n
            var sum = 0.0
            var peak = 0
            var crossings = 0
            var prev = 0.0
            for (i in 0 until n) {
                val v = f[i].toDouble() - mean
                sum += v * v
                val a = kotlin.math.abs(v).toInt()
                if (a > peak) peak = a
                if (i > 0 && ((prev < 0 && v >= 0) ||
                        (prev >= 0 && v < 0))) crossings++
                prev = v
            }
            val rms = sqrt(sum / n)
            if (rms <= 1.0) continue
            for (b in bandFreqs.indices) {
                bandSum[b] += goertzel(f, n, bandFreqs[b], rate, mean)
            }
            zcrSum += crossings.toDouble() / n
            crestSum += minOf(peak / rms, 16.0)
            val f0 = frameF0(f, n, rate, mean)
            if (f0 > 0) f0s.add(f0)
        }
        val totalBand = bandSum.sum()
        if (totalBand <= 0) return null
        val framesUsed = seg.voiced.size.toDouble()
        val out = DoubleArray(DIM)
        for (b in bandFreqs.indices) {
            // 占比四次根压缩：近零频带的小波动不许把距离
            // 炸开（对数占比实测本人 120→122Hz 就掉到
            // 陌生人档），形状差异保留、整体增益消掉
            out[b] = Math.pow(bandSum[b] / totalBand, 0.25) *
                2.0 - 0.7
        }
        val f0 = if (f0s.isEmpty()) 0.0 else
            f0s.sorted()[f0s.size / 2]
        // 基频归一到 80~400Hz 对数轴；提不出基频给中值不惩罚
        out[8] = if (f0 > 0)
            (ln(f0 / 80.0) / ln(5.0)).coerceIn(0.0, 1.0) * 2.0 - 1.0
        else 0.0
        out[9] = (zcrSum / framesUsed * 6.0).coerceIn(0.0, 2.0) - 0.6
        out[10] = (crestSum / framesUsed / 8.0).coerceIn(0.0, 2.0) - 0.5
        return out
    }

    /** 本人档案：样本向量均值 + 样本数。 */
    class Profile(val mean: DoubleArray, val samples: Int) {
        fun encode(): String = samples.toString() + ";" +
            mean.joinToString(",") { "%.4f".format(it) }

        /** 并入一遍新样本（增量均值，越录越稳）。 */
        fun merged(emb: DoubleArray): Profile {
            if (emb.size != DIM) return this
            val n = samples + 1
            return Profile(
                DoubleArray(DIM) {
                    (mean[it] * samples + emb[it]) / n
                }, n)
        }

        companion object {
            fun decode(raw: String): Profile? {
                val parts = raw.split(";")
                if (parts.size != 2) return null
                val samples = parts[0].toIntOrNull() ?: return null
                val vals = parts[1].split(",")
                    .map { it.toDoubleOrNull() ?: return null }
                if (samples <= 0 || vals.size != DIM) return null
                return Profile(vals.toDoubleArray(), samples)
            }

            fun first(emb: DoubleArray): Profile? =
                if (emb.size == DIM) Profile(emb.copyOf(), 1)
                else null
        }
    }

    /** 相似度 0..1：加权欧氏距离的软映射，基频权重最高。 */
    fun similarity(profile: Profile, emb: DoubleArray): Double {
        if (emb.size != DIM) return -1.0
        val weights = doubleArrayOf(
            1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 0.8, 0.6,
            2.2, 0.7, 0.4)
        var dist = 0.0
        var wSum = 0.0
        for (i in 0 until DIM) {
            val d = profile.mean[i] - emb[i]
            dist += weights[i] * d * d
            wSum += weights[i]
        }
        val rmsDist = sqrt(dist / wSum)
        // 合成嗓音校准：本人远近 0.98+、异音高/音色
        // 0.10~0.38；真人区分度弱于合成，所以默认不拦
        return exp(-rmsDist * rmsDist / (2 * 0.34 * 0.34))
            .coerceIn(0.0, 1.0)
    }

    fun verdictOf(score: Double): Verdict = when {
        score < 0 -> Verdict.NO_PROFILE
        score >= OWNER_SCORE -> Verdict.OWNER
        score >= STRANGER_SCORE -> Verdict.UNCERTAIN
        else -> Verdict.STRANGER
    }

    /**
     * 唤醒放行判定。strict=用户自己开的严格声纹；
     * 非严格永远放行只记分，严格也只拦 STRANGER，
     * 没档案/样本不足/提不出特征一律放行。
     */
    fun decide(
        profile: Profile?, emb: DoubleArray?, strict: Boolean,
    ): Decision {
        if (profile == null || profile.samples < MIN_SAMPLES ||
            emb == null) {
            return Decision(Verdict.NO_PROFILE, -1.0, true)
        }
        val score = similarity(profile, emb)
        val verdict = verdictOf(score)
        val allow = !strict || verdict != Verdict.STRANGER
        return Decision(verdict, score, allow)
    }
}
