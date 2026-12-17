package com.xlm.aperiolite.voice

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
 * 通话打断（barge-in），套成熟语音通话产品（LiveKit / Pipecat /
 * Home Assistant Assist）的轮次做法：AI 播报时麦克风不关，走
 * VOICE_COMMUNICATION 通路 + 硬件回声消除（AEC）/降噪/自动增益，
 * 本机 VAD 持续判到真人声就立刻停播，通话循环随即转入聆听。
 *
 * 以前通话是半双工：播报期间用户说话没人听，必须等念完或点
 * 「打断」，这正是「通话不太行」的一大半。另一半是回声：外放
 * 播报被麦克风录回去，识别会把自己的话当用户指令。AEC 通路
 * 先把扬声器回声消掉，判定再要求持续约 260ms 像人声且明显
 * 高过自适应底噪，单声咳嗽/敲击/残余回声不误打断。
 *
 * 只在播报中录音（聆听阶段识别器占麦，不抢）；没权限/通路
 * 起不来就静默关掉打断，通话退回原来的半双工，不拖垮通话。
 */
object CallBargeIn {
    private val gate = BargeInSessionGate()
    // 音频模式的保存/恢复与 start/stop 共用一把锁：多线程同时
    // start/stop 时不会出现「恢复了新一轮刚切的模式」或保存值串轮
    private val audioLock = Any()
    @Volatile private var thread: Thread? = null
    @Volatile private var record: AudioRecord? = null
    @Volatile private var speaker: SentenceSpeaker? = null
    @Volatile private var lastBargeAt = 0L
    // 以下三项只在 audioLock 内读写，@Volatile 让锁外窥视也可见
    @Volatile private var savedAudioMode = AudioManager.MODE_NORMAL
    @Volatile private var savedSpeakerphone = false
    @Volatile private var audioModeApplied = false
    // 失败日志节流：同事件 60 秒最多一条，只记事件名/异常类名，
    // 不记识别正文、不记音频内容
    private val logLock = Any()
    private val lastLogAt = HashMap<String, Long>()

    private fun logFailure(event: String, error: Throwable? = null) {
        val now = System.currentTimeMillis()
        synchronized(logLock) {
            if (now - (lastLogAt[event] ?: 0L) < 60_000L) return
            lastLogAt[event] = now
        }
        AppLog.log("通话打断", "event=" + event +
            (error?.let { " error=" + it.javaClass.simpleName } ?: ""))
    }

    /** 播报器注册自己：打断判定命中时停它的播报。 */
    fun registerSpeaker(s: SentenceSpeaker?) {
        speaker = s
    }

    /**
     * 通话开始：切到通话音频模式（回声消除通路的前提）+ 开扬声器，
     * 并启动打断监听线程。重复调用不叠线程。
     */
    fun start(ctx: Context) {
        if (gate.isRunning()) return
        val app = ctx.applicationContext
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            logFailure("start_no_record_permission")
            return
        }
        // 开轮、切音频模式、起线程在同一把锁内原子完成，
        // 并发的 stop 不会插进来恢复掉刚切好的模式
        synchronized(audioLock) {
            val gen = gate.tryStart() ?: return
            applyCallAudioMode(app)
            thread = Thread { monitorLoop(app, gen) }.apply {
                isDaemon = true
                name = "ap2-call-barge-in"
                start()
            }
        }
    }

    /** 通话结束：停监听、恢复原音频模式/扬声器状态。 */
    fun stop(ctx: Context) {
        synchronized(audioLock) {
            // 先作废代次：旧线程被 interrupt 唤醒后对不上号，
            // 不会误清随后新一轮的 running
            gate.stop()
            runCatching { record?.stop() }
            thread?.interrupt()
            thread = null
            restoreAudioMode(ctx.applicationContext)
        }
    }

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
    // 失败时保留保存值，下次 stop 还能重试，不把模式留在通话态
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

    private fun monitorLoop(ctx: Context, gen: Long) {
        val rate = 16000
        while (gate.isCurrent(gen)) {
            // 只在播报中占麦：聆听阶段让给识别器，思考阶段没必要录
            val sp = speaker
            if (sp == null || !sp.isSpeaking()) {
                if (sleepInterrupted(120L)) {
                    onInterrupted(ctx, gen); return
                }
                continue
            }
            listenWhileSpeaking(ctx, rate, gen)
        }
    }

    /** 一段播报期间的监听：播报结束/打断命中/通话结束就退出。 */
    private fun listenWhileSpeaking(ctx: Context, rate: Int, gen: Long) {
        val minBuf = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            logFailure("record_min_buffer_invalid")
            if (sleepInterrupted(500L)) onInterrupted(ctx, gen)
            return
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
                            runCatching { it.release() }
                    }.takeIf {
                        it.state == AudioRecord.STATE_INITIALIZED
                    }?.also { usedCommSource =
                        src == MediaRecorder.AudioSource
                            .VOICE_COMMUNICATION }
                } catch (_: Exception) { null }
            } ?: run {
                logFailure("record_create_failed")
                if (sleepInterrupted(500L)) onInterrupted(ctx, gen)
                return
            }
        // 创建期间通话可能已停/已换新一轮：别占麦、别覆盖新轮 record
        if (!gate.isCurrent(gen)) {
            runCatching { rec.release() }
            return
        }
        record = rec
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
        try {
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                logFailure("record_start_failed")
                return
            }
            val buf = ShortArray(320) // 20ms 一帧
            var noiseFloor = 140.0
            var speechFrames = 0
            // 播报刚开始的 350ms 不判：扬声器起音/AEC 收敛期最容易
            // 把自己的声音当用户打断
            val graceUntil = System.currentTimeMillis() + 350L
            while (gate.isCurrent(gen) && speaker?.isSpeaking() == true) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) break
                val frame = WakeVad.analyze(buf, n, rate)
                val rms = frame.rms
                // 底噪自适应：播报回声残余会抬底噪，门限跟着走；
                // 明显高过门限的真人声几乎不许抬底噪
                val threshold = maxOf(260.0, noiseFloor * 2.4)
                    .coerceAtMost(1400.0)
                noiseFloor = when {
                    rms < noiseFloor -> noiseFloor * 0.94 + rms * 0.06
                    rms < threshold * 1.5 ->
                        noiseFloor * 0.995 + rms * 0.005
                    else -> noiseFloor * 0.999 + rms * 0.001
                }.coerceIn(50.0, 600.0)
                if (System.currentTimeMillis() < graceUntil) continue
                val p = WakeVad.speechProbability(frame, threshold)
                // MIC 兜底通路没有回声消除，门限再抬一截防自打断
                val needP = if (usedCommSource) 0.50 else 0.65
                speechFrames = if (p >= needP &&
                    rms > threshold * 1.15) speechFrames + 1 else 0
                // 持续约 260ms 像人声才算打断：咳嗽/敲击/回声尖峰
                // 撑不满，正常开口说话第一句就够
                if (speechFrames >= 13) {
                    val now = System.currentTimeMillis()
                    if (now - lastBargeAt > 1500L) {
                        lastBargeAt = now
                        // 停播后通话循环发现不再播报，自动转入聆听，
                        // 用户不用点「打断」、不用等念完
                        speaker?.stop()
                    }
                    break
                }
            }
        } catch (e: Exception) {
            // 监听失败只关打断，通话本身照常半双工
            logFailure("listen_failed", e)
            if (sleepInterrupted(500L)) onInterrupted(ctx, gen)
        } finally {
            effects.forEach { runCatching { it.release() } }
            runCatching { rec.stop() }
            runCatching { rec.release() }
            if (record === rec) record = null
        }
    }
}
