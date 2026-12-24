package com.xlm.aperiolite.voice

import kotlin.math.cos
import kotlin.math.sqrt

/**
 * 待命第一级门控：本机 DSP 版语音活动检测（VAD），纯逻辑可单测。
 *
 * 级联结构「便宜的本机筛选先行、贵识别后确认」：以前 AP2 只看音量+
 * 过零率，敲击、电流声、音乐鼓点够响就启动联网确认识别（提示音
 * 连环响、隐私/流量都吃亏）。现在每 20ms 帧多算三个便宜特征，
 * 给出 0..1 的「像人声」概率，滑动窗口攒够才进第二级确认：
 * - 人声频带能量占比（Goertzel 算 250/500/1000/2000/3000Hz 五个
 *   频点 vs 100Hz 低频隆隆声 + 6000Hz 高频嘶声）：人声能量集中在
 *   300~3400Hz，低频轰鸣和高频电流声占比高的一看就不是人声；
 * - 峰值因数（peak/rms）：敲击/爆点峰值极高但不持续，因数过大降分；
 * - 过零率：人声在中间段，纯低音太低、嘶声太高。
 * 这不是神经网络 VAD，是零依赖近似。待命主路是离线
 * sherpa-onnx 关键词模型（OfflineWake），本 VAD 两处用：
 * ①离线待命的把关门（Gate）——静默/稳态噪声不喂模型
 * 省电少误触发，有人声才开门并补喂前置缓冲不吃首字；
 * ②离线引擎故障时退回待命的第一级。路线见
 * docs/wake-word-research.md。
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

    /**
     * 两级听的第一级（便宜筛选）：先只算 rms/过零率，
     * rms 低于 [skipBandBelowRms] 时连 8 个频点的 Goertzel
     * 都不算——待命绝大多数帧是静默，speechProbability
     * 对这种帧本来就直接给 0 分，算频带纯浪费电。
     * 调用方传门限的 0.55 倍（与 speechProbability 的
     * 零分线对齐），真人声帧照常算全特征，不装聋。
     */
    fun analyze(
        buf: ShortArray, n: Int, rate: Int = 16000,
        skipBandBelowRms: Double = 60.0,
    ): Frame {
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
        val bandRatio = if (rms < skipBandBelowRms) 0.0 else {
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
        /** 本轮攒分峰值（差一点触发的留痕/计数用）：分散到
         *  0 后峰值仍保留，调用方读完 [clearPeak] 或 [reset]
         *  才清——不然「攒过分又散掉」永远读不到峰值。
         *  原先峰值存在 WakeService 字段里，现收回窗口自己
         *  管，待命线程重建窗口即清，不带上一轮残峰。 */
        var peakScore = 0.0
            private set
        // 本轮攒分里出现过的高质量人声帧。快触发要求至少一帧真像
        // 人声；全是被封顶的弱帧则走长线，避免持续轰鸣 100ms 就
        // 启动确认识别，也避免真人声特征偏科时永远不触发。
        // p 在 0.50~0.70 的帧只有真响过门限（loud）才算高质量：
        // 环境稳态噪声（风扇/街道/电流声）rms 没到门限、特征又
        // 凑得出 p≈0.52 时，旧版每帧都算强帧，60ms 就启动一轮
        // 联网确认识别，失败回来再启动——麦克风/提示音连环响。
        private var strongFrames = 0
        // 本轮真响过门限的帧数：弱线触发也要求至少两帧真响过，
        // 没响过门限的稳态环境声攒再久也不进确认识别；
        // 真人声 rms 帧间起伏大，喊唤醒词总有几帧过门限。
        private var loudFrames = 0
        // Hangover（学 Silero/TEN VAD 后处理：起始门限高、结束
        // 门限低，语音帧后留一段不衰减的尾巴）：「小欧」两字间
        // 的停顿/擦音帧概率掉下去时，旧版攒的分立刻开始散，
        // 第二个字还没到分就散光。像人声的帧把 hangover 补满，
        // 静默帧先消耗 hangover 再衰减；敲击单帧攒的分小，
        // hangover 过后照样散掉，不给环境声开后门。
        private var hangoverFrames = 0

        fun feed(probability: Double, loud: Boolean): Boolean {
            if (loud && probability >= 0.20) loudFrames++
            if (probability >= 0.35) hangoverFrames = HANGOVER_FRAMES
            score = when {
                probability >= 0.70 -> {
                    strongFrames++
                    score + if (loud) 1.6 else 1.2
                }
                probability >= 0.50 -> {
                    if (loud) strongFrames++
                    score + 0.9
                }
                probability >= 0.35 -> score + 0.5
                probability >= 0.20 -> score + 0.18
                hangoverFrames > 0 -> {
                    hangoverFrames--
                    score
                }
                else -> maxOf(0.0, score - 0.35)
            }
            // 分数封顶：环境声攒一晚上也不能攒出天文数字，
            // 后面一个响动就瞬间触发；封顶后真喊仍是快触发。
            if (score > WEAK_TRIGGER_SCORE) score = WEAK_TRIGGER_SCORE
            if (score > peakScore) peakScore = score
            if (score == 0.0) {
                strongFrames = 0
                loudFrames = 0
                hangoverFrames = 0
            }
            // 快线：约 40~80ms 像人声就进确认，赶在「小欧」说完前
            // 启动识别；弱线：持续够响约 200ms 也进确认兜底，
            // 宁可让第二级识别判一次，也不能待命层直接装聋。
            return (score >= triggerScore && strongFrames >= 1) ||
                (score >= WEAK_TRIGGER_SCORE && loudFrames >= 2)
        }

        fun reset() {
            score = 0.0
            peakScore = 0.0
            strongFrames = 0
            loudFrames = 0
            hangoverFrames = 0
        }

        /** 只清峰值不清当前分：差一点提示/计数读完峰值后
         *  调用，下一轮攒分从新峰值算。 */
        fun clearPeak() {
            peakScore = 0.0
        }

        private companion object {
            const val WEAK_TRIGGER_SCORE = 5.0
            // 6 帧 × 20ms = 120ms 字间停顿不散分
            const val HANGOVER_FRAMES = 6
        }
    }


    /**
     * 离线 KWS 把关门（学 openWakeWord 的 VAD 并行门控 +
     * 成熟唤醒的前置缓冲）：模型不必每帧都跑——静默和稳态
     * 噪声帧不喂（省电、少误触发），判定有人声才开门，
     * 调用方把开门前缓冲的约 600ms 音频先补喂进去，首字
     * 不被门控吃掉；人声停后留 900ms 尾巴继续喂真帧，
     * 给模型词后空白确认的时间（连喊指令也不截断）；
     * 尾巴过完关门并清流，远隔的两段声音不拼成唤醒词。
     * 门槛故意放宽且跟灵敏度走：把关只挡静默，真假唤醒词
     * 仍由模型判，宁可多喂不可装聋。另有 fail-open（故障
     * 放行）：持续约 100ms 够响、特征又不完全不像人声时，
     * 就算概率没过线也开门补喂——手写 DSP 特征在某些
     * 麦克风/ROM 上会系统性偏科，不能让它一票否决模型，
     * 把真喊挡在模型外面（这正是「喊了没反应」最难查的
     * 一类）。电视/音乐持续声会因此多喂模型，误唤醒仍由
     * KWS 阈值把关，代价只是多耗一点电。
     */
    /** 把关门门限（纯逻辑）：底噪学得再高也封顶 420。
     *  旧封顶 900 时 speechProbability 零分线到 495，
     *  正常说话 rms 约 300 整句被挡在模型外（电视/音乐
     *  把底噪抬上去后越喊越没反应）。封顶后零分线 231，
     *  正常说话能进门，真假仍由 KWS 模型判。 */
    fun gateThresholdFor(noiseFloor: Double, sensitivity: Int): Double {
        val sensFactor = when (sensitivity) {
            0 -> 1.45
            2 -> 0.68
            else -> 1.0
        }
        return maxOf(140.0, noiseFloor * 1.6)
            .coerceAtMost(420.0) * sensFactor
    }

    class Gate {
        enum class Decision { SKIP, OPEN_FLUSH, FEED, CLOSE_RESET }
        private var open = false
        private var lastSpeechAt = 0L
        private var loudishFrames = 0
        val isOpen: Boolean get() = open

        fun feed(probability: Double, rms: Double,
                 nowMs: Long, sensitivity: Int = 1,
                 gateThreshold: Double = 160.0): Decision {
            val probabilityNeed = when (sensitivity) {
                0 -> 0.45
                2 -> 0.25
                else -> 0.35
            }
            val rmsNeed = when (sensitivity) {
                0 -> 110.0
                2 -> 60.0
                else -> 90.0
            }
            val speech = probability >= probabilityNeed &&
                rms >= rmsNeed
            // fail-open：够响且持续、特征没差到离谱，就放行
            // 给模型判。单帧敲击撑不满 5 帧，不会因此常开门。
            // 概率被门限零分线压成 0 时也要放行：持续够响
            // 本身就是人声证据，特征偏科不许一票否决
            val loudish = !speech &&
                ((probability >= 0.18 &&
                    rms >= maxOf(rmsNeed * 1.8,
                        gateThreshold * 0.75)) ||
                    rms >= gateThreshold * 0.85)
            loudishFrames = if (loudish) loudishFrames + 1 else 0
            if (speech || loudishFrames >= FAIL_OPEN_FRAMES) {
                loudishFrames = 0
                lastSpeechAt = nowMs
                if (!open) {
                    open = true
                    return Decision.OPEN_FLUSH
                }
                return Decision.FEED
            }
            if (open) {
                if (nowMs - lastSpeechAt < HANGOVER_MS)
                    return Decision.FEED
                open = false
                return Decision.CLOSE_RESET
            }
            return Decision.SKIP
        }

        fun reset() {
            open = false
            lastSpeechAt = 0L
            loudishFrames = 0
        }

        private companion object {
            const val HANGOVER_MS = 900L
            // 5 帧 × 20ms = 100ms 持续够响才 fail-open
            const val FAIL_OPEN_FRAMES = 5
        }
    }


    /**
     * 前置缓冲环形队列：固定容量帧环，满了覆盖最旧。
     * 把关门开门时 drain 出开门前约 600ms 音频补喂模型，
     * 首字不丢；不用 ArrayDeque 无界增长/逐帧分配节点。
     * push 存副本（调用方帧缓冲会被下一帧覆写）。
     */
    class PreRollRing(private val capacityFrames: Int = 30) {
        private val ring = arrayOfNulls<ShortArray>(capacityFrames)
        private var head = 0
        private var size = 0
        val frameCount: Int get() = size

        fun push(frame: ShortArray, n: Int) {
            ring[head] = frame.copyOf(n)
            head = (head + 1) % capacityFrames
            if (size < capacityFrames) size++
        }

        /** 按时间顺序取出全部并清空。 */
        fun drain(): List<ShortArray> {
            if (size == 0) return emptyList()
            val out = ArrayList<ShortArray>(size)
            val start = (head - size + capacityFrames) % capacityFrames
            for (i in 0 until size) {
                ring[(start + i) % capacityFrames]?.let { out.add(it) }
            }
            clear()
            return out
        }

        fun clear() {
            ring.fill(null)
            head = 0
            size = 0
        }
    }

    /** 调试/日志用：特征压成一行，不含音频内容。 */
    fun describe(frame: Frame): String =
        "rms=${frame.rms.toInt()} peak=${frame.peak} " +
            "zcr=${"%.2f".format(frame.zcr)} band=${"%.2f".format(frame.bandRatio)} " +
            "crest=${"%.1f".format(frame.crest)}"
}
