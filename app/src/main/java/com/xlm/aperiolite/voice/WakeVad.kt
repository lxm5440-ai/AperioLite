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

    // 150Hz 是人声基频的一部分，不能再把 100Hz 一律当噪声：男声基频
    // 能量很强时，旧频点会把真人声的 bandRatio 压到封顶线以下。
    private val speechFreqs =
        doubleArrayOf(150.0, 250.0, 500.0, 1000.0, 2000.0, 3000.0)
    private val noiseFreqs = doubleArrayOf(60.0, 6000.0)

    /** Goertzel 单频点能量：O(n) 一频点，8 个频点对 320 采样帧很便宜。 */
    private fun goertzelEnergy(
        buf: ShortArray, n: Int, freq: Double, rate: Int, mean: Double
    ): Double {
        val w = 2.0 * Math.PI * freq / rate
        val coeff = 2.0 * cos(w)
        var s0 = 0.0
        var s1 = 0.0
        var s2 = 0.0
        for (i in 0 until n) {
            s0 = buf[i].toDouble() - mean + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        val power = s1 * s1 + s2 * s2 - coeff * s1 * s2
        return if (power > 0) power else 0.0
    }

    fun analyze(buf: ShortArray, n: Int, rate: Int = 16000): Frame {
        if (n <= 0) return Frame(0.0, 0, 0.0, 0.0, 0.0)
        // 先去直流偏置：个别 ROM/麦克风通路有 DC offset，不去掉会把
        // rms 抬高、过零率压低、频带占比算歪，VAD 特征整组失真。
        var mean = 0.0
        for (i in 0 until n) mean += buf[i].toDouble()
        mean /= n
        var sum = 0.0
        var peak = 0
        var crossings = 0
        var prev = 0.0
        for (i in 0 until n) {
            val v = buf[i].toDouble() - mean
            sum += v * v
            val av = kotlin.math.abs(v).toInt()
            if (av > peak) peak = av
            if (i > 0 && ((prev < 0 && v >= 0) || (prev >= 0 && v < 0))) crossings++
            prev = v
        }
        val rms = sqrt(sum / n)
        val zcr = crossings.toDouble() / n
        // 频带占比只在够响时算，静默帧省 CPU（待命绝大多数时间是静默）
        val bandRatio = if (rms < 60.0) 0.0 else {
            var speech = 0.0
            for (f in speechFreqs) {
                speech += goertzelEnergy(buf, n, f, rate, mean)
            }
            var noise = 0.0
            for (f in noiseFreqs) {
                noise += goertzelEnergy(buf, n, f, rate, mean)
            }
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
        // v0.53.78 放宽：真机反馈「一点反应都没」——正常说话峰值约
        // 900 时 rms 只有约 310（人声峰值因数约 3），旧版 rms 低于
        // 门限八成直接 0 分，确认识别根本没启动。合成谐波信号测出
        // p=1.0 是假象，真人声帧间起伏大得多，门要留余量
        if (frame.rms <= threshold * 0.55) return 0.0
        var p = 0.0
        // 响度：接近门限就给大半，明显高过给满
        p += when {
            frame.rms > threshold * 1.5 -> 0.40
            frame.rms > threshold * 0.9 -> 0.32
            else -> 0.20
        }
        // 人声频带占比（真人声基频能量落在 100Hz 噪声频点上，
        // 占比没合成信号那么高，档位整体下调）
        p += when {
            frame.bandRatio >= 0.65 -> 0.32
            frame.bandRatio >= 0.45 -> 0.24
            frame.bandRatio >= 0.30 -> 0.14
            else -> 0.04
        }
        // 过零率在人声段（浊音偏低、「小」的擦音偏高，范围放宽）
        p += when {
            frame.zcr in 0.01..0.40 -> 0.18
            frame.zcr in 0.005..0.60 -> 0.08
            else -> 0.0
        }
        // 峰值因数：人声约 3~8，敲击爆点常 >14
        p += when {
            frame.crest in 1.8..10.0 -> 0.10
            frame.crest <= 14.0 -> 0.04
            else -> -0.10
        }
        // 特征封顶不能再封到窗口计分线以下：旧版 cap=0.34，而窗口
        // p<0.35 只衰减不攒分。真人声只要频带占比持续偏低（基频强、
        // 麦克风频响偏），每帧都被封顶，喊多久都进不了确认识别，
        // 这正是「不响也没反应」的一条死路。现在单个特征差只封到
        // 0.45（慢攒分、且不算高质量帧）；两个以上特征同时明显不像
        // 人声才封到 0.34（更慢攒）。持续轰鸣/纯音仍要攒满弱信号
        // 长线才进确认，确认失败后由惩罚退避停响，不连环。
        var severe = 0
        if (frame.zcr > 0.60) severe++
        if (frame.crest > 14.0) severe++
        if (frame.bandRatio < 0.18) severe++
        p = when {
            severe >= 2 -> minOf(p, 0.34)
            severe == 1 -> minOf(p, 0.45)
            else -> p
        }
        return p.coerceIn(0.0, 1.0)
    }

    /**
     * 滑动窗口攒分（借 microWakeWord 的 probability_cutoff +
     * sliding_window 思路）：单帧概率不触发，窗口内持续像人声才触发；
     * 静默帧快速衰减，敲一下攒的分马上散掉。
     * 返回是否达到触发线。v0.53.78 触发线 3.0→2.2、衰减放慢：
     * 「小欧」两字之间有停顿和擦音帧，旧版攒的分在字间就散完了。
     */
    class Window(private val triggerScore: Double = 2.2) {
        var score = 0.0
            private set
        // 本轮攒分里出现过的高质量人声帧（p>=0.50）。快触发要求至少
        // 一帧真像人声；全是被封顶的弱帧则走长线，避免持续轰鸣
        // 100ms 就启动确认识别，也避免真人声特征偏科时永远不触发。
        private var strongFrames = 0

        fun feed(probability: Double, loud: Boolean): Boolean {
            score = when {
                probability >= 0.70 -> {
                    strongFrames++
                    score + if (loud) 1.6 else 1.2
                }
                probability >= 0.50 -> {
                    strongFrames++
                    score + 0.9
                }
                probability >= 0.35 -> score + 0.5
                probability >= 0.20 -> score + 0.18
                else -> maxOf(0.0, score - 0.35)
            }
            if (score == 0.0) strongFrames = 0
            // 快线：约 40~80ms 像人声就进确认，赶在「小欧」说完前
            // 启动识别；弱线：持续够响约 200ms 也进确认兜底，
            // 宁可让第二级识别判一次，也不能待命层直接装聋。
            return (score >= triggerScore && strongFrames >= 1) ||
                score >= WEAK_TRIGGER_SCORE
        }

        fun reset() {
            score = 0.0
            strongFrames = 0
        }

        private companion object {
            const val WEAK_TRIGGER_SCORE = 5.0
        }
    }

    /** 调试/日志用：特征压成一行，不含音频内容。 */
    fun describe(frame: Frame): String =
        "rms=${frame.rms.toInt()} peak=${frame.peak} " +
            "zcr=${"%.2f".format(frame.zcr)} band=${"%.2f".format(frame.bandRatio)} " +
            "crest=${"%.1f".format(frame.crest)}"
}
