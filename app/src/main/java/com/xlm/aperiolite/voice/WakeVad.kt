package com.xlm.aperiolite.voice

import kotlin.math.cos
import kotlin.math.sqrt

/**
 * 待命第一级门控：本机 DSP 版语音活动检测（VAD），纯逻辑可单测。
 *
 * 借鉴前沿唤醒的级联结构（microWakeWord / openWakeWord / sherpa-onnx
 * 都是「便宜的本机模型先筛、贵识别后确认」）：以前 AP2 只看音量+
 * 过零率，敲击、电流声、音乐鼓点够响就启动联网确认识别（提示音
 * 连环响、隐私/流量都吃亏）。现在每 20ms 帧多算三个便宜特征，
 * 给出 0..1 的「像人声」概率，滑动窗口攒够才进第二级确认：
 * - 人声频带能量占比（Goertzel 算 250/500/1000/2000/3000Hz 五个
 *   频点 vs 100Hz 低频隆隆声 + 6000Hz 高频嘶声）：人声能量集中在
 *   300~3400Hz，低频轰鸣和高频电流声占比高的一看就不是人声；
 * - 峰值因数（peak/rms）：敲击/爆点峰值极高但不持续，因数过大降分；
 * - 过零率：人声在中间段，纯低音太低、嘶声太高。
 * 这不是神经网络 VAD（Silero 那种要带模型+运行时），是零依赖近似；
 * 真离线关键词识别的路线见 docs/wake-word-research.md。
 */
object WakeVad {
    data class Frame(
        val rms: Double,
        val peak: Int,
        val zcr: Double,
        val bandRatio: Double,
        val crest: Double,
    )

    private val speechFreqs = doubleArrayOf(250.0, 500.0, 1000.0, 2000.0, 3000.0)
    private val noiseFreqs = doubleArrayOf(100.0, 6000.0)

    /** Goertzel 单频点能量：O(n) 一频点，7 个频点对 320 采样帧很便宜。 */
    private fun goertzelEnergy(buf: ShortArray, n: Int, freq: Double, rate: Int): Double {
        val w = 2.0 * Math.PI * freq / rate
        val coeff = 2.0 * cos(w)
        var s0 = 0.0
        var s1 = 0.0
        var s2 = 0.0
        for (i in 0 until n) {
            s0 = buf[i].toDouble() + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        val power = s1 * s1 + s2 * s2 - coeff * s1 * s2
        return if (power > 0) power else 0.0
    }

    fun analyze(buf: ShortArray, n: Int, rate: Int = 16000): Frame {
        var sum = 0.0
        var peak = 0
        var crossings = 0
        var prev = 0
        for (i in 0 until n) {
            val v = buf[i].toInt()
            sum += v.toDouble() * v
            val av = if (v < 0) -v else v
            if (av > peak) peak = av
            if (i > 0 && ((prev < 0 && v >= 0) || (prev >= 0 && v < 0))) crossings++
            prev = v
        }
        val rms = if (n > 0) sqrt(sum / n) else 0.0
        val zcr = if (n > 0) crossings.toDouble() / n else 0.0
        // 频带占比只在够响时算，静默帧省 CPU（待命绝大多数时间是静默）
        val bandRatio = if (rms < 60.0) 0.0 else {
            var speech = 0.0
            for (f in speechFreqs) speech += goertzelEnergy(buf, n, f, rate)
            var noise = 0.0
            for (f in noiseFreqs) noise += goertzelEnergy(buf, n, f, rate)
            val total = speech + noise
            if (total > 0) speech / total else 0.0
        }
        val crest = if (rms > 1.0) peak / rms else 0.0
        return Frame(rms, peak, zcr, bandRatio, crest)
    }

    /**
     * 像人声的概率 0..1。threshold 是当前自适应门限（已含灵敏度/惩罚）。
     * 软评分而不是硬门：特征差一点只少攒分，不一票否决真人声。
     */
    fun speechProbability(frame: Frame, threshold: Double): Double {
        if (frame.rms <= threshold * 0.8) return 0.0
        var p = 0.0
        // 响度：刚过门限给一半，明显高过给满
        p += when {
            frame.rms > threshold * 1.7 -> 0.40
            frame.rms > threshold -> 0.28
            else -> 0.12
        }
        // 人声频带占比
        p += when {
            frame.bandRatio >= 0.72 -> 0.32
            frame.bandRatio >= 0.55 -> 0.24
            frame.bandRatio >= 0.40 -> 0.12
            else -> 0.0
        }
        // 过零率在人声段
        p += when {
            frame.zcr in 0.02..0.32 -> 0.18
            frame.zcr in 0.01..0.50 -> 0.08
            else -> 0.0
        }
        // 峰值因数：人声约 3~8，敲击爆点常 >12
        p += when {
            frame.crest in 2.0..9.0 -> 0.10
            frame.crest <= 12.0 -> 0.04
            else -> -0.15
        }
        // 硬上限：单个特征明显不像人声时封顶，防纯高频音靠频带
        // 泄漏凑满分、敲击靠响度凑满分（合成信号验证过这两种）
        if (frame.zcr > 0.50) p = minOf(p, 0.35)
        if (frame.crest > 12.0) p = minOf(p, 0.35)
        if (frame.bandRatio < 0.25) p = minOf(p, 0.45)
        return p.coerceIn(0.0, 1.0)
    }

    /**
     * 滑动窗口攒分（借 microWakeWord 的 probability_cutoff +
     * sliding_window 思路）：单帧概率不触发，窗口内持续像人声才触发；
     * 静默帧快速衰减，敲一下攒的分马上散掉。
     * 返回是否达到触发线。triggerScore 与旧版一致（约 60ms 人声）。
     */
    class Window(private val triggerScore: Double = 3.0) {
        var score = 0.0
            private set

        fun feed(probability: Double, loud: Boolean): Boolean {
            score = when {
                probability >= 0.75 -> score + if (loud) 2.0 else 1.4
                probability >= 0.55 -> score + 1.0
                probability >= 0.40 -> score + 0.5
                else -> maxOf(0.0, score - 0.7)
            }
            return score >= triggerScore
        }

        fun reset() { score = 0.0 }
    }

    /** 调试/日志用：特征压成一行，不含音频内容。 */
    fun describe(frame: Frame): String =
        "rms=${frame.rms.toInt()} peak=${frame.peak} " +
            "zcr=${"%.2f".format(frame.zcr)} band=${"%.2f".format(frame.bandRatio)} " +
            "crest=${"%.1f".format(frame.crest)}"
}
