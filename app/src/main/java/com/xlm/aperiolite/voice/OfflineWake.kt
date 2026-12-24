package com.xlm.aperiolite.voice

import com.xlm.aperiolite.core.AppLog

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.xlm.aperiolite.core.AppExecutors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 离线唤醒待命层（sherpa-onnx KWS，用户 2026-12-17 改定装入，
 * 包大小先不管、先稳再优化）。
 *
 * 只替换「待命检测」这一层：待命录音的每一帧直接喂流式
 * Zipformer 关键词模型边听边判，命中「小欧小欧 / 小欧同学 /
 * 小欧」才唤醒；不再像在线路线那样人声一来就启动系统识别
 * 确认——那条路在用户真机上没完没了启动识别又失败（引擎
 * 报错/连不上/不认中文），提示音和麦克风连环响。离线待命
 * 不联网、不起系统识别器、没有提示音，首字也不会被识别器
 * 启动延迟吃掉。唤醒之后听指令仍走原有底部窗在线识别，
 * 通话/语音输入/打断一概不动。
 *
 * 模型直接打包进 assets/wake-kws（不按需下载，装上就能用，
 * 不存在没下载=白费）：官方
 * sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20 的 chunk-16
 * int8 encoder/joiner + fp32 decoder + tokens，约 5.3MB；
 * 原生库走官方 JitPack AAR v2.0.4（arm64 约 37MB，用户已
 * 明说不用在乎包大小）。
 *
 * v0.53.125 继续按免费公开方案的成熟做法改进（清单见
 * docs/wake-word-research.md）：
 * - 每词分级阈值（学 sherpa 关键词文件 #threshold、短词
 *   更难触发）：「小欧」只有两个字、是长形的重叠前缀，
 *   短词误触发/漏触发都更敏感，阈值比长形高 0.15；
 *   三档灵敏度各一份关键词文件，改档仍真生效。
 * - 引擎先建后换：改灵敏度时旧引擎继续听、新引擎后台建，
 *   建好才原子换上，建失败旧引擎照常工作——不再像旧版
 *   先释放旧引擎再建新的，建模那一两秒待命全聋、建失败
 *   连能用的旧引擎一起丢。
 * - 命中防重复（学 openWakeWord refractory）：命中后
 *   0.6 秒内的再次命中压掉，底部窗快速取消/回声尾音
 *   不连环弹窗。
 * - 计数留痕：命中/压掉/引擎失败次数只记数字不记音频
 *   正文，给真机调阈值留数据闭环（以前全靠体感）。
 *
 * 线程规矩：只许待命线程调用 [feed]/[resetStream]；引擎
 * 跨待命重启保留，不每轮重载模型。创建/喂帧抛任何异常
 * （含原生库加载失败的 Error）都记失败并退回在线待命，
 * 绝不崩进程；失败后冷却 [RETRY_AFTER_MS] 再试。
 */
object OfflineWake {

    private const val TAG = "AP2Wake"
    private const val MODEL_DIR = "wake-kws"
    private const val RETRY_AFTER_MS = 10 * 60_000L

    /** 词后空白确认数。三个关键词互相重叠（「小欧」是
     *  「小欧小欧/小欧同学」的前缀），sherpa-onnx 官方
     *  文档说重叠关键词应加大（如 8）等词后空白够多才定
     *  触发。真机反馈唤醒慢，8 的等待太明显，改 3 折中（真机仍嫌慢）：
     *  单个「小欧」阈值本就比长形高 0.15 挡抢先，就算
     *  长形在第一个「小欧」处触发，指令识别听到剩下的
     *  「小欧+指令」也会被剥唤醒词前缀兜住，不串成指令。 */
    internal const val NUM_TRAILING_BLANKS = 3

    /** 退回防死循环：连续失败重试间隔指数退避
     *  10→20→40→60 分钟封顶。引擎真坏了就安心用在线
     *  待命，不每 10 分钟建一次失败一次刷通知/计数；
     *  建成或命中一次清零，用户点重置也清零立刻重试。 */
    internal fun retryDelayMs(consecutiveFailures: Int): Long {
        val shift = (consecutiveFailures - 1).coerceIn(0, 3)
        return minOf(RETRY_AFTER_MS shl shift, 60 * 60_000L)
    }
    private const val REBUILD_RETRY_MS = 60_000L

    /** 灵敏度三档 → 长形唤醒词 trigger threshold：越低越
     *  容易触发。v0.53.182 中档对齐官方默认 0.25 提升命中率；
     *  真机调参就改这里一处（关键词文件同步）。 */
    fun thresholdFor(sensitivity: Int): Float = when (sensitivity) {
        0 -> 0.36f
        2 -> 0.13f
        else -> 0.21f
    }

    /** 单个「小欧」的阈值：短词+重叠前缀，恒比长形难触发
     *  一截，电视/旁人随口一声不轻易弹窗；真喊长形不受影响。 */
    fun singleThresholdFor(sensitivity: Int): Float =
        thresholdFor(sensitivity) + 0.15f

    /** 三档各一份关键词文件（每行带 #每词阈值）。Kotlin API
     *  没有 keywordsBuf、createStream 传词是叠加不是替换，
     *  用文件分档是最稳的真生效路线，不拿未验证 API 赌。 */
    fun keywordsFileFor(sensitivity: Int): String = when (sensitivity) {
        0 -> "$MODEL_DIR/keywords-low.txt"
        2 -> "$MODEL_DIR/keywords-high.txt"
        else -> "$MODEL_DIR/keywords-mid.txt"
    }

    /** 命中防重复窗：纯逻辑可单测。 */
    internal class Refractory(private val windowMs: Long = 600L) {
        private var lastHitAt = 0L
        fun tryHit(nowMs: Long): Boolean {
            if (lastHitAt > 0L && nowMs - lastHitAt < windowMs)
                return false
            lastHitAt = nowMs
            return true
        }
        fun reset() { lastHitAt = 0L }
    }

    @Volatile private var spotter: KeywordSpotter? = null
    @Volatile private var stream: OnlineStream? = null
    @Volatile private var builtSensitivity = -1
    @Volatile private var failedAt = 0L
    @Volatile private var consecutiveFailures = 0
    @Volatile private var rebuildFailedAt = 0L
    @Volatile private var failureNoted = false
    private val building = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private val refractory = Refractory()
    // 20ms 帧的样本缓冲复用：待命每秒 50 帧，不每帧分配
    private val sampleBuffer = FloatArray(320)

    /** 计数（只记数字）：真机调阈值看命中/压掉/失败。 */
    @Volatile var hitCount = 0; private set
    @Volatile var suppressedCount = 0; private set
    @Volatile var failureCount = 0; private set

    /** 离线引擎当前是否可用（已建成）。待命通知/状态用。 */
    val ready: Boolean get() = spotter != null

    /** 上次失败原因类名（只给日志/通知明说，不含正文）。 */
    @Volatile var lastFailure: String = ""
        private set

    /**
     * 确保引擎建成。已建成且灵敏度没变直接返回（不抢锁，
     * 待命每帧调用不和喂帧互等）；灵敏度变了旧引擎继续听、
     * 后台建新引擎换上（见类注释）；从没建成才同步建
     * （预载线程与待命线程谁先到谁建，另一个等它建完）。
     * 返回 true=离线待命可用；false=这轮退回在线待命。
     */
    fun ensure(ctx: Context, sensitivity: Int): Boolean {
        val current = spotter
        if (current != null) {
            if (builtSensitivity == sensitivity) return true
            // 改档：旧阈值先继续听，后台建新引擎，绝不留聋窗
            val now = System.currentTimeMillis()
            if (now - rebuildFailedAt >= REBUILD_RETRY_MS &&
                building.compareAndSet(false, true)) {
                val gen = generation.get()
                val appCtx = ctx.applicationContext
                AppExecutors.launch("offline-wake-rebuild") {
                    try {
                        val built = buildEngine(appCtx, sensitivity)
                        synchronized(this) {
                            if (gen == generation.get()) {
                                releaseLocked()
                                spotter = built.first
                                stream = built.second
                                builtSensitivity = sensitivity
                                refractory.reset()
                                Log.i(TAG, "event=offline_wake_rebuilt " +
                                    "sensitivity=$sensitivity")
                            } else {
                                // 期间用户重置过：新引擎作废不换上
                                runCatching { built.second.release() }.onFailure { AppLog.swallowed("OfflineWake", it) }
                                runCatching { built.first.release() }.onFailure { AppLog.swallowed("OfflineWake", it) }
                            }
                        }
                    } catch (t: Throwable) {
                        // 新引擎建失败：旧引擎照常听，只记账
                        rebuildFailedAt = System.currentTimeMillis()
                        failureCount++
                        lastFailure = t.javaClass.simpleName
                        Log.w(TAG, "event=offline_wake_rebuild_failed " +
                            "error=${t.javaClass.simpleName} " +
                            "keep_old=true")
                    } finally {
                        building.set(false)
                    }
                }
            }
            return true
        }
        return ensureInitial(ctx, sensitivity)
    }

    /** 首次建引擎绝不堵待命线程：旧版 ensureInitial 同步
     *  建模，预载线程建模那几秒待命每帧 ensure 都卡在
     *  同步锁上，录音缓冲溢出丢帧、刚开机喊词必漏。
     *  现在后台建、待命先走在线退回路，建好下一帧自动
     *  切离线；ensure 每帧调用只看标志不等待。 */
    private fun ensureInitial(ctx: Context, sensitivity: Int): Boolean {
        if (spotter != null) return true
        val now = System.currentTimeMillis()
        if (failedAt > 0L &&
            now - failedAt < retryDelayMs(consecutiveFailures))
            return false
        if (!building.compareAndSet(false, true)) return false
        val gen = generation.get()
        val appCtx = ctx.applicationContext
        val started = AppExecutors.launch("offline-wake-build") {
            try {
                val built = buildEngine(appCtx, sensitivity)
                synchronized(this) {
                    if (gen == generation.get() && spotter == null) {
                        spotter = built.first
                        stream = built.second
                        builtSensitivity = sensitivity
                        failedAt = 0L
                        consecutiveFailures = 0
                        failureNoted = false
                        lastFailure = ""
                        Log.i(TAG, "event=offline_wake_ready " +
                            "sensitivity=$sensitivity " +
                            "threshold=${thresholdFor(sensitivity)} " +
                            "single=${singleThresholdFor(sensitivity)}")
                    } else {
                        runCatching { built.second.release() }.onFailure { AppLog.swallowed("OfflineWake", it) }
                        runCatching { built.first.release() }.onFailure { AppLog.swallowed("OfflineWake", it) }
                    }
                }
            } catch (t: Throwable) {
                // 原生库加载失败是 UnsatisfiedLinkError（Error 不是
                // Exception），必须连 Throwable 一起兜，退回在线待命
                synchronized(this) {
                    if (gen == generation.get()) {
                        failedAt = System.currentTimeMillis()
                        consecutiveFailures++
                        failureCount++
                        lastFailure = t.javaClass.simpleName
                        if (!failureNoted) {
                            failureNoted = true
                            Log.w(TAG, "event=offline_wake_failed " +
                                "error=${t.javaClass.simpleName} " +
                                "msg=${t.message?.take(120)}")
                        }
                    }
                }
            } finally {
                building.set(false)
            }
        }
        if (!started) building.set(false)
        return false
    }

    /** 建引擎（不碰共享状态，建好由调用方决定换不换上）。 */
    private fun buildEngine(
        ctx: Context, sensitivity: Int,
    ): Pair<KeywordSpotter, OnlineStream> {
        val config = KeywordSpotterConfig(
            featConfig = FeatureConfig(
                sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "$MODEL_DIR/encoder.int8.onnx",
                    decoder = "$MODEL_DIR/decoder.onnx",
                    joiner = "$MODEL_DIR/joiner.int8.onnx",
                ),
                tokens = "$MODEL_DIR/tokens.txt",
                // 给 2 线程（官方 Python API 默认值）：把关门
                // 开着时才真跑模型，静默不喂；解码快一截，
                // 待命线程不被模型堵住丢帧，先稳再谈耗电
                numThreads = 2,
                debug = false,
                provider = "cpu",
                modelType = "zipformer2",
            ),
            maxActivePaths = 4,
            keywordsFile = keywordsFileFor(sensitivity),
            // Kotlin API 默认 1.5；每词 boosting 在关键词文件
            // 里（长形 2.0/单个 1.2），全局值只作没写每词值
            // 时的兜底，保持官方默认不叠加乱加
            keywordsScore = 1.5f,
            keywordsThreshold = thresholdFor(sensitivity),
            // 词后空白确认：重叠关键词取 3 折中速度，
            // 见 NUM_TRAILING_BLANKS 注释
            numTrailingBlanks = NUM_TRAILING_BLANKS,
        )
        val created = KeywordSpotter(
            assetManager = ctx.assets, config = config)
        return try {
            created to created.createStream()
        } catch (t: Throwable) {
            runCatching { created.release() }.onFailure { AppLog.swallowed("OfflineWake", it) }
            throw t
        }
    }

    /**
     * 喂一帧待命录音（16kHz 单声道 PCM16，待命线程调用）。
     * 命中返回关键词（如「小欧小欧」），没命中返回 null。
     * 命中后立刻 reset stream，同一句不连环触发；1.2 秒内
     * 的再次命中压掉（防重复窗）。喂帧异常按引擎故障处理：
     * 记失败、退回在线待命。
     */
    @Synchronized
    fun feed(buf: ShortArray, n: Int): String? {
        val kws = spotter ?: return null
        val st = stream ?: return null
        if (n <= 0) return null
        return try {
            val samples = if (n == sampleBuffer.size) {
                for (i in 0 until n) sampleBuffer[i] = buf[i] / 32768f
                sampleBuffer
            } else FloatArray(n) { buf[it] / 32768f }
            st.acceptWaveform(samples, 16000)
            var hit: String? = null
            while (kws.isReady(st)) {
                kws.decode(st)
                val keyword = kws.getResult(st).keyword
                if (keyword.isNotEmpty()) {
                    hit = keyword
                    break
                }
            }
            if (hit != null) {
                kws.reset(st)
                if (!refractory.tryHit(System.currentTimeMillis())) {
                    suppressedCount++
                    Log.i(TAG, "event=offline_wake_suppressed " +
                        "keyword=$hit reason=refractory")
                    return null
                }
                hitCount++
                consecutiveFailures = 0
                Log.i(TAG, "event=offline_wake_hit keyword=$hit " +
                    "hits=$hitCount suppressed=$suppressedCount")
            }
            hit
        } catch (t: Throwable) {
            releaseLocked()
            failedAt = System.currentTimeMillis()
            consecutiveFailures++
            failureCount++
            lastFailure = t.javaClass.simpleName
            Log.w(TAG, "event=offline_wake_feed_failed " +
                "error=${t.javaClass.simpleName}")
            null
        }
    }

    /** 用户明确结束上一轮（停止/关窗/挂断）后清命中防重复
     *  窗：紧接着再喊是新意图，不许被 600ms 防重复压掉，
     *  那正是「停止后第二次唤不醒」的一种。 */
    @Synchronized
    fun clearRefractory() {
        refractory.reset()
    }

    /** 待命重启/屏蔽期结束时清流：上一段残音不许拼到下一句
     *  上误触发（答完播报尾音、电视残句同理）。 */
    @Synchronized
    fun resetStream() {
        val kws = spotter ?: return
        val st = stream ?: return
        runCatching { kws.reset(st) }.onFailure { AppLog.swallowed("OfflineWake", it) }
    }

    /** 用户重置唤醒时连引擎一起清：下次待命重新建，
     *  失败冷却也清掉立刻重试（重置就是要它马上好）。
     *  在建的后台引擎靠代次作废，不会重置完又换上旧的。 */
    @Synchronized
    fun resetAll() {
        generation.incrementAndGet()
        releaseLocked()
        builtSensitivity = -1
        failedAt = 0L
        consecutiveFailures = 0
        rebuildFailedAt = 0L
        failureNoted = false
        lastFailure = ""
        refractory.reset()
    }

    private fun releaseLocked() {
        runCatching { stream?.release() }.onFailure { AppLog.swallowed("OfflineWake", it) }
        runCatching { spotter?.release() }.onFailure { AppLog.swallowed("OfflineWake", it) }
        stream = null
        spotter = null
    }
}
