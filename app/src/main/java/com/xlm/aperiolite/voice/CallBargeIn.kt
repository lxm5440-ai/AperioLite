package com.xlm.aperiolite.voice

import com.xlm.aperiolite.core.AppExecutors

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import com.xlm.aperiolite.core.AppLog

/**
 * 一轮打断监听的代次闸门：start/stop/中断清理都走这里原子判定。
 * 旧线程被 interrupt 或迟到退出时只能清自己那一代，清不掉
 * 新一轮已经置好的 running（以前直接写 running=false 会误清）。
 */
internal class BargeInSessionGate {
    @Volatile private var running = false
    @Volatile private var generation = 0L

    /** 没在跑才开新一轮，返回本轮代次；已在跑返回 null。 */
    @Synchronized fun tryStart(): Long? {
        if (running) return null
        running = true
        return ++generation
    }

    /** 停当前轮并作废其代次，旧线程之后任何清理都对不上号。 */
    @Synchronized fun stop() {
        running = false
        generation++
    }

    fun isRunning(): Boolean = running

    fun isCurrent(gen: Long): Boolean = running && generation == gen

    /** 只清自己那一代；已是新一轮时返回 false 且不动 running。 */
    @Synchronized fun clearIfCurrent(gen: Long): Boolean {
        if (!running || generation != gen) return false
        running = false
        generation++
        return true
    }
}

/**
 * 语音打断（barge-in），套成熟语音通话产品（LiveKit / Pipecat /
 * Home Assistant Assist）的轮次做法：AI 生成/播报时麦克风不关，
 * 走 VOICE_COMMUNICATION 通路 + 硬件回声消除（AEC）/降噪/自动
 * 增益，本机 VAD 持续判到真人声就立刻停播并通知会话主人转听。
 *
 * 2026-12-23 真机两问题复查后推广：以前只有通话保活服务启动
 * 这条监听，底部唤醒窗朗读、主界面唤醒会话生成/朗读期间没人
 * 监听，用户插话没记录只能等念完；通话里也只停播、不停生成，
 * 下一片流式文字喂回播报器又接着念。现在通话/唤醒窗/主界面
 * 语音会话都按令牌持有监听（acquire/release），主人提供
 * 「可打断」判定（生成中或朗读中、且识别器没在听）和打断回调
 * （停生成+转听），命中先停全部播报器再回调主人。
 * 播报器注册表也改多实例：主界面/唤醒窗/助手面板各有播报器，
 * 旧版单槽后建的顶掉先建的，通话监听盯着没在念的那个，
 * 真机表现为打断完全不生效。
 *
 * 回声防误触发：通话模式（切通话音频模式+AEC）才走强人声
 * 快速通道；唤醒窗/主界面不切音频模式，判定按无回声消除的
 * 严门限走普通档。只在可打断时录音（聆听阶段识别器占麦，
 * 不抢）；录音期间待命让开（WakeService.setBargeBlocked），
 * 不和待命录音同时占麦。没权限/通路起不来就关掉打断退回
 * 半双工并明说，不拖垮会话。
 */
/**
 * 打断监听失败退避：500ms 起翻倍封顶 5s；连续失败到上限
 * 本通停用打断（退回半双工）并明说，不再忙循环反复建
 * AudioRecord 烧电/抢麦。成功监听一段就清零计数。
 */
internal object BargeInBackoff {
    const val MAX_FAILURES = 8
    fun delayMs(consecutiveFailures: Int): Long {
        var d = 500L
        repeat((consecutiveFailures - 1).coerceIn(0, 10)) {
            d = minOf(d * 2, 5_000L)
        }
        return d
    }
}

/**
 * 打断判定（纯逻辑可单测）：20ms 一帧喂进来，返回 true 即停播。
 * 两档：强人声（概率高且明显高过门限、且有回声消除通路）
 * 连续 3 帧就停，起音保护只留 80ms；普通人声连续 8 帧
 * （160ms），起音保护 180ms。咳嗽/敲击的单帧尖峰两档都
 * 撑不满；MIC 兜底无回声消除，强档禁用、概率门限更高。
 */
internal class BargeInDetector(private val echoCancelled: Boolean) {
    private var strongFrames = 0
    private var speechFrames = 0
    // 无回声消除时本段朗读的回声峰值：起音保护期内学，
    // 保护期后插话响度必须明显高过自己朗读的回声峰值，
    // 只高过底噪门限不够——外放朗读回声本身就高过门限
    // 好几倍，旧判定靠固定 1.8 倍门限，大声朗读照样
    // 攒满帧把自己停掉（报读说两字就停的残余根源）。
    // 峰值每帧慢衰减：朗读变轻后真插话不用喊破嗓子；
    // 用户在保护期内就开口会把峰值抬高，衰减+持续帧
    // 要求下稍晚停播，不误停朗读优先。
    private var echoPeak = 0.0

    /** [sinceSpeakMs] 本段播报已持续多久；[p] 人声概率。 */
    fun feed(sinceSpeakMs: Long, p: Double, rms: Double,
             threshold: Double): Boolean {
        // 起音保护期内不计数：扬声器起音/AEC 收敛的回声
        // 不能先攒满帧数、保护一过立刻误停
        val strong = echoCancelled && p >= 0.80 &&
            rms > threshold * 2.2
        strongFrames = if (strong &&
            sinceSpeakMs >= STRONG_GRACE_MS)
            strongFrames + 1 else 0
        if (strongFrames >= STRONG_FRAMES) return true
        // 无回声消除（唤醒窗/主界面外放）严档：真机报读
        // 说两字就停——自己朗读回声被当插话。起音保护
        // 900ms、概率0.75、响度1.8倍、持续12帧(240ms)，
        // 回声撑不满；真插话稍晚停播但不误停朗读。
        // 通话有AEC走原普通档，插话跟手不变
        val needP = if (echoCancelled) 0.50 else 0.75
        val needRms = if (echoCancelled) 1.05 else 1.8
        val grace = if (echoCancelled) GRACE_MS
            else NO_AEC_GRACE_MS
        val needFrames = if (echoCancelled) SPEECH_FRAMES
            else NO_AEC_SPEECH_FRAMES
        if (!echoCancelled) {
            if (sinceSpeakMs < grace) {
                // 保护期内像人声的帧多半是自己朗读回声，
                // 记下它的峰值当这段朗读的回声水位
                if (p >= needP && rms > echoPeak) echoPeak = rms
            } else echoPeak *= ECHO_PEAK_DECAY
        }
        val echoFloor = if (echoCancelled) 0.0
            else echoPeak * ECHO_BARGE_RATIO
        speechFrames = if (p >= needP &&
            rms > threshold * needRms && rms > echoFloor &&
            sinceSpeakMs >= grace) speechFrames + 1 else 0
        return speechFrames >= needFrames
    }

    companion object {
        const val STRONG_GRACE_MS = 80L
        const val STRONG_FRAMES = 3
        const val GRACE_MS = 180L
        const val SPEECH_FRAMES = 8
        const val NO_AEC_GRACE_MS = 900L
        const val NO_AEC_SPEECH_FRAMES = 12
        /** 插话响度须高过本段朗读回声峰值的倍数。 */
        const val ECHO_BARGE_RATIO = 1.35
        /** 回声峰值每帧（20ms）衰减，约 7 秒减半。 */
        const val ECHO_PEAK_DECAY = 0.998
    }
}

/**
 * 多播报器注册表（纯逻辑可单测）：主界面/唤醒窗/助手面板
 * 各有 SentenceSpeaker，旧版单槽后建的顶掉先建的，打断监听
 * 盯着没在念的那个就永远不触发。注册/注销按实例增删，
 * 判定看任意一个在念，命中停全部在念的。
 */
internal class SpeakerRegistry<T>(
    private val isSpeaking: (T) -> Boolean
) {
    private val speakers = LinkedHashSet<T>()
    @Synchronized fun register(s: T) { speakers += s }
    @Synchronized fun unregister(s: T) { speakers -= s }
    @Synchronized fun snapshot(): List<T> = speakers.toList()
    fun anySpeaking(): Boolean = snapshot().any { isSpeaking(it) }
    fun speaking(): List<T> = snapshot().filter { isSpeaking(it) }
}

/**
 * 打断监听持有者（纯逻辑可单测）：通话保活/主界面/唤醒窗
 * 各拿令牌 acquire，全部 release 才停监听；任一持有者是
 * 通话模式就切通话音频模式。旧版无令牌 start/stop，任一
 * 会话结束 stop 就把别人还在用的监听一起掐掉。
 */
internal class BargeSessionOwners {
    private val owners = LinkedHashMap<Any, Boolean>()
    /** 返回是否第一个持有者（需要启动监听线程）。 */
    @Synchronized fun acquire(token: Any, callMode: Boolean): Boolean {
        val first = owners.isEmpty()
        owners[token] = (owners[token] ?: false) || callMode
        return first
    }
    /** 返回释放后是否已无人持有（需要停监听线程）。 */
    @Synchronized fun release(token: Any): Boolean {
        owners.remove(token)
        return owners.isEmpty()
    }
    @Synchronized fun anyCall(): Boolean = owners.values.any { it }
    @Synchronized fun isEmpty(): Boolean = owners.isEmpty()
    @Synchronized fun contains(token: Any): Boolean =
        owners.containsKey(token)
}

object CallBargeIn {
    private val gate = BargeInSessionGate()
    private val owners = BargeSessionOwners()
    // 会话主人的可打断判定与打断回调，按令牌登记；命中时优先
    // 回调当前真可打断的那个主人，没有就回调最近登记的
    private val providers = LinkedHashMap<Any, () -> Boolean>()
    private val handlers = LinkedHashMap<Any, () -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())
    // 音频模式的保存/恢复与 acquire/release 共用一把锁：多线程
    // 同时操作时不会出现「恢复了新一轮刚切的模式」或保存值串轮
    private val audioLock = Any()
    @Volatile private var thread: Thread? = null
    @Volatile private var record: AudioRecord? = null
    private val speakers = SpeakerRegistry<SentenceSpeaker> {
        it.isSpeaking()
    }
    @Volatile private var lastBargeAt = 0L
    // 以下三项只在 audioLock 内读写，@Volatile 让锁外窥视也可见
    @Volatile private var savedAudioMode = AudioManager.MODE_NORMAL
    @Volatile private var savedSpeakerphone = false
    @Volatile private var audioModeApplied = false
    // 失败日志节流：同事件 60 秒最多一条，只记事件名/异常类名，
    // 不记识别正文、不记音频内容
    private val logLock = Any()
    private val lastLogAt = HashMap<String, Long>()
    private val legacyToken = Any()

    private fun logFailure(event: String, error: Throwable? = null) {
        val now = System.currentTimeMillis()
        synchronized(logLock) {
            if (now - (lastLogAt[event] ?: 0L) < 60_000L) return
            lastLogAt[event] = now
        }
        AppLog.log("语音打断", "event=" + event +
            (error?.let { " error=" + it.javaClass.simpleName } ?: ""))
    }

    // 本轮打断已因连续失败停用的人话原因，空=没停用；
    // 界面/日志靠它明说，不静默退回半双工装没事
    @Volatile private var disabledReason: String = ""

    fun statusText(): String = disabledReason

    /** 这个令牌是否已持有插话监听（单麦仲裁认自己子状态）。 */
    fun contains(token: Any): Boolean = owners.contains(token)

    /** 播报器注册自己：打断判定命中时停全部在念的播报器。 */
    fun registerSpeaker(s: SentenceSpeaker?) {
        if (s != null) speakers.register(s)
    }

    /**
     * 播报器销毁时注销自己：只清自己那份，不误清别的播报器。
     * 会话 release 不清——播报器跨会话存活、只在构造时注册，
     * 清了下一轮打断就找不到人停播。
     */
    fun unregisterSpeaker(s: SentenceSpeaker) {
        speakers.unregister(s)
    }

    /**
     * 会话开始持有打断监听。[callMode]=true 才切通话音频模式
     * +开扬声器（回声消除前提）；唤醒窗/主界面语音会话传 false，
     * 不动音频路由、判定走严门限。[provider] 报当前是否可打断
     * （生成中/朗读中且识别器没在听），[handler] 在主线程执行
     * 停生成+转听。重复 acquire 同令牌只更新登记不叠线程；
     * 监听因连续失败停用后新会话 acquire 会重新拉起。
     */
    fun acquire(ctx: Context, token: Any, callMode: Boolean,
                provider: (() -> Boolean)? = null,
                handler: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            logFailure("start_no_record_permission")
            disabledReason = "没给麦克风权限，语音打断监听没开，" +
                "生成/朗读时点「打断/暂停」按钮"
            return
        }
        synchronized(audioLock) {
            owners.acquire(token, callMode)
            if (provider != null) providers[token] = provider
            if (handler != null) handlers[token] = handler
            if (owners.anyCall()) applyCallAudioMode(app)
            ensureMonitorLocked(app)
        }
    }

    /** 会话结束释放持有：无人持有才停监听、恢复音频模式。 */
    fun release(ctx: Context, token: Any) {
        synchronized(audioLock) {
            providers.remove(token)
            handlers.remove(token)
            if (!owners.release(token)) {
                // 还有别人在用：通话持有者走了就恢复音频模式，
                // 监听继续给剩下的会话用
                if (!owners.anyCall())
                    restoreAudioMode(ctx.applicationContext)
                return
            }
            // 先作废代次：旧线程被 interrupt 唤醒后对不上号，
            // 不会误清随后新一轮的 running
            gate.stop()
            disabledReason = ""
            runCatching { record?.stop() }.onFailure { AppLog.swallowed("CallBargeIn", it) }
            thread?.interrupt()
            thread = null
            restoreAudioMode(ctx.applicationContext)
        }
    }

    // 调用方必须持有 audioLock。监听没在跑（首个持有者/失败
    // 停用后新会话）就开一轮；已在跑不叠线程
    private fun ensureMonitorLocked(app: Context) {
        if (gate.isRunning() || owners.isEmpty()) return
        val gen = gate.tryStart() ?: return
        disabledReason = ""
        thread = AppExecutors.newDaemonThread(
            "ap2-call-barge-in") { monitorLoop(app, gen) }
            .apply { start() }
    }

    /** 旧入口兼容：无令牌通话模式持有，配对 stop 释放。 */
    fun start(ctx: Context) = acquire(ctx, legacyToken, callMode = true)

    /** 旧入口兼容：只释放旧入口那份持有，不掐别人的监听。 */
    fun stop(ctx: Context) = release(ctx, legacyToken)

    /**
     * 监听线程被 interrupt：状态要可察觉（记日志），且只清理
     * 自己那一代；若已是新一轮在跑，什么都不动直接退出。
     */
    private fun onInterrupted(ctx: Context, gen: Long) {
        logFailure("monitor_interrupted")
        if (!gate.clearIfCurrent(gen)) return
        synchronized(audioLock) {
            // 清理期间新一轮可能已开：它在跑就别恢复它的音频模式
            if (!gate.isRunning()) restoreAudioMode(ctx)
        }
    }

    /** 睡眠被 interrupt 返回 true，调用方走 [onInterrupted] 退出。 */
    private fun sleepInterrupted(ms: Long): Boolean = try {
        Thread.sleep(ms); false
    } catch (_: InterruptedException) {
        true
    }

    // 调用方必须持有 audioLock（start/stop/onInterrupted 均已持有）
    private fun applyCallAudioMode(ctx: Context) {
        runCatching {
            val am = ctx.getSystemService(AudioManager::class.java)
                ?: error("no AudioManager")
            if (!audioModeApplied) {
                savedAudioMode = am.mode
                @Suppress("DEPRECATION")
                savedSpeakerphone = am.isSpeakerphoneOn
                audioModeApplied = true
            }
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = true
        }.onFailure { logFailure("audio_mode_apply_failed", it) }
    }

    // 调用方必须持有 audioLock。恢复成功才清 audioModeApplied：
    // 失败时保留保存值，下次 release 还能重试，不把模式留在通话态
    private fun restoreAudioMode(ctx: Context) {
        if (!audioModeApplied) return
        runCatching {
            val am = ctx.getSystemService(AudioManager::class.java)
                ?: error("no AudioManager")
            am.mode = savedAudioMode
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = savedSpeakerphone
        }.onSuccess {
            audioModeApplied = false
        }.onFailure { logFailure("audio_mode_restore_failed", it) }
    }

    // listenWhileSpeaking 的结局：正常结束清零失败计数，
    // 失败走统一退避，停用/被打断直接退出监听线程
    private enum class ListenOutcome { NORMAL, FAILURE, EXIT }

    /**
     * 当前是否可打断：主人登记了 provider 就以它为准（生成中
     * 还没出声也要听插话，聆听阶段主人报 false 让麦给识别器）；
     * 没人登记 provider（旧入口）才退回看任意播报器在念。
     * provider 是界面层 lambda，抛错只当不可打断，不拖垮监听。
     */
    private fun interruptibleNow(): Boolean {
        // 唤醒确认识别占麦时不录音：底部窗打字发送进生成
        // 而确认轮还没收尾时，两路同开必有一路被系统静音；
        // 确认轮最长几秒，收尾后插话监听自动接上
        if (WakeService.isChecking()) return false
        val ps = synchronized(audioLock) { providers.values.toList() }
        if (ps.isEmpty()) return speakers.anySpeaking()
        return ps.any {
            runCatching { it() }.getOrDefault(false)
        }
    }

    /** 打断命中：停全部在念的播报器，再回调会话主人停生成转听。 */
    private fun fireBargeIn() {
        speakers.speaking().forEach {
            runCatching { it.stop() }
                .onFailure { e -> AppLog.swallowed("CallBargeIn", e) }
        }
        val handler = synchronized(audioLock) {
            // 优先回调当前真可打断的主人；都报不可打断（刚转听）
            // 就回调最近登记的，主人自己再核状态
            val ready = providers.entries.firstOrNull { (_, p) ->
                runCatching { p() }.getOrDefault(false)
            }?.key
            handlers[ready] ?: handlers.values.lastOrNull()
        }
        if (handler != null) mainHandler.post {
            runCatching { handler() }
                .onFailure { logFailure("barge_handler_failed", it) }
        }
    }

    private fun monitorLoop(ctx: Context, gen: Long) {
        val rate = 16000
        var failures = 0
        while (gate.isCurrent(gen)) {
            // 只在可打断时占麦（生成中/朗读中）：聆听阶段让给
            // 识别器，空闲不录音不亮麦克风指示
            if (!interruptibleNow()) {
                // 40ms 一查：生成/播报一开始就尽快占麦监听，
                // 不让首字打断先等一轮轮询（旧 120ms）
                if (sleepInterrupted(40L)) {
                    onInterrupted(ctx, gen); return
                }
                continue
            }
            when (listenWhileSpeaking(ctx, rate, gen)) {
                ListenOutcome.NORMAL -> failures = 0
                ListenOutcome.EXIT -> return
                ListenOutcome.FAILURE -> {
                    failures++
                    if (failures >= BargeInBackoff.MAX_FAILURES) {
                        // 连续失败停用本通打断并明说：退回半双工，
                        // 用户点「打断」按钮照常，不忙循环抢麦烧电
                        disabledReason = "语音打断监听连续失败 " +
                            failures + " 次，本轮已停用打断，" +
                            "退回半双工（点「打断/暂停」按钮照常）"
                        AppLog.log("语音打断", disabledReason)
                        if (gate.clearIfCurrent(gen)) {
                            synchronized(audioLock) {
                                if (!gate.isRunning())
                                    restoreAudioMode(ctx)
                            }
                        }
                        return
                    }
                    if (sleepInterrupted(
                            BargeInBackoff.delayMs(failures))) {
                        onInterrupted(ctx, gen); return
                    }
                }
            }
        }
    }

    /** 一段可打断期间的监听：不可打断/打断命中/会话结束就退出。 */
    private fun listenWhileSpeaking(
        ctx: Context, rate: Int, gen: Long
    ): ListenOutcome {
        val minBuf = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            logFailure("record_min_buffer_invalid")
            return ListenOutcome.FAILURE
        }
        // VOICE_COMMUNICATION 是回声消除通路；个别 ROM 起不来退 MIC，
        // 判定门限会相应更严（见 sustainedSpeech 的底噪倍数）
        var usedCommSource = true
        val rec = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC)
            .firstNotNullOfOrNull { src ->
                try {
                    AudioRecord(src, rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf, 6400)).also {
                        if (it.state != AudioRecord.STATE_INITIALIZED)
                            runCatching { it.release() }.onFailure { AppLog.swallowed("CallBargeIn", it) }
                    }.takeIf {
                        it.state == AudioRecord.STATE_INITIALIZED
                    }?.also { usedCommSource =
                        src == MediaRecorder.AudioSource
                            .VOICE_COMMUNICATION }
                } catch (_: Exception) { null }
            } ?: run {
                logFailure("record_create_failed")
                return ListenOutcome.FAILURE
            }
        // 创建期间通话可能已停/已换新一轮：别占麦、别覆盖新轮 record
        if (!gate.isCurrent(gen)) {
            runCatching { rec.release() }.onFailure { AppLog.swallowed("CallBargeIn", it) }
            return ListenOutcome.EXIT
        }
        record = rec
        // 开麦前等待命录音线程真退出（最多 300ms）：只置
        // 让开标志就立刻录，两路 AudioRecord 重叠那截待命
        // 那路被系统静音甚至卡死，答完二次唤不醒有它一份
        WakeService.setBargeBlocked(true)
        var waitedMs = 0L
        while (WakeService.isStandbyRecording() &&
            gate.isCurrent(gen) && waitedMs < 300L) {
            if (sleepInterrupted(20L)) {
                WakeService.setBargeBlocked(false)
                runCatching { rec.release() }
                    .onFailure { AppLog.swallowed("CallBargeIn", it) }
                if (record === rec) record = null
                onInterrupted(ctx, gen)
                return ListenOutcome.EXIT
            }
            waitedMs += 20L
        }
        // 让开只挡待命，录完 finally 放行（会话自己的暂停/
        // 通话让开另算，WakeService 里分开记，不误恢复抢麦）
        // 硬件音效：回声消除是打断不误触发的关键，降噪/增益辅助
        val effects = mutableListOf<android.media.audiofx.AudioEffect>()
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(rec.audioSessionId)
                    ?.also { it.enabled = true; effects += it }
            }
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(rec.audioSessionId)
                    ?.also { it.enabled = true; effects += it }
            }
            if (AutomaticGainControl.isAvailable()) {
                AutomaticGainControl.create(rec.audioSessionId)
                    ?.also { it.enabled = true; effects += it }
            }
        }.onFailure { logFailure("audio_effects_failed", it) }
        var readFailed = false
        try {
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                // 以前这里直接 return，外层立刻重建 AudioRecord
                // 忙循环；现在算失败走统一退避
                logFailure("record_start_failed")
                return ListenOutcome.FAILURE
            }
            val buf = ShortArray(320) // 20ms 一帧
            var noiseFloor = 140.0
            // 首字即停判定在 BargeInDetector（强/普通两档）；
            // 只有通话模式（切了通话音频模式）+通信通路才算真
            // 回声消除走强档；唤醒窗/主界面没切模式，通信通路
            // 也按无消除严门限走，防把自己的朗读当插话
            var detector = BargeInDetector(
                usedCommSource && owners.anyCall())
            var speakStartAt = System.currentTimeMillis()
            var wasSpeaking = speakers.anySpeaking()
            while (gate.isCurrent(gen) && interruptibleNow()) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) {
                    // 还可打断却读不到：算失败退避，不立刻重建忙循环
                    readFailed = interruptibleNow() &&
                        gate.isCurrent(gen)
                    break
                }
                // 朗读刚开始才起算起音保护：监听可能在生成
                // 阶段就开着，旧版从监听起算，TTS一出声
                // 保护早过期、回声立刻攒满帧误停（说两字就停）
                val speakingNow = speakers.anySpeaking()
                if (speakingNow && !wasSpeaking) {
                    speakStartAt = System.currentTimeMillis()
                    detector = BargeInDetector(
                        usedCommSource && owners.anyCall())
                }
                wasSpeaking = speakingNow
                val frame = WakeVad.analyze(buf, n, rate)
                val rms = frame.rms
                // 底噪自适应：播报回声残余会抬底噪，门限跟着走；
                // 明显高过门限的真人声几乎不许抬底噪。门限封顶
                // 1400→1000、底噪封顶 600→420：外放朗读回声大时
                // 旧封顶把门限抬到正常说话够不着，插话永远不触发
                val threshold = maxOf(240.0, noiseFloor * 2.2)
                    .coerceAtMost(1000.0)
                noiseFloor = when {
                    rms < noiseFloor -> noiseFloor * 0.94 + rms * 0.06
                    rms < threshold * 1.5 ->
                        noiseFloor * 0.995 + rms * 0.005
                    else -> noiseFloor * 0.999 + rms * 0.001
                }.coerceIn(50.0, 420.0)
                val p = WakeVad.speechProbability(frame, threshold)
                if (detector.feed(
                        System.currentTimeMillis() - speakStartAt,
                        p, rms, threshold)) {
                    val now = System.currentTimeMillis()
                    if (now - lastBargeAt > 1500L) {
                        lastBargeAt = now
                        // 停全部播报+回调主人停生成转听：只停播
                        // 不够，生成中的下一片文字会把朗读喂回来，
                        // 用户的话还是没记录
                        fireBargeIn()
                    }
                    break
                }
            }
            return if (readFailed) ListenOutcome.FAILURE
                else ListenOutcome.NORMAL
        } catch (e: Exception) {
            // 监听失败只关打断，通话本身照常半双工；退避在外层统一走
            if (Thread.currentThread().isInterrupted) {
                onInterrupted(ctx, gen)
                return ListenOutcome.EXIT
            }
            logFailure("listen_failed", e)
            return ListenOutcome.FAILURE
        } finally {
            effects.forEach { runCatching { it.release() }.onFailure { AppLog.swallowed("CallBargeIn", it) } }
            runCatching { rec.stop() }.onFailure { AppLog.swallowed("CallBargeIn", it) }
            runCatching { rec.release() }.onFailure { AppLog.swallowed("CallBargeIn", it) }
            if (record === rec) record = null
            // 录音真释放了才放待命回来，不和识别器/待命抢麦
            WakeService.setBargeBlocked(false)
        }
    }
}
