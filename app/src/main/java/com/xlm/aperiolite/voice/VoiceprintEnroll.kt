package com.xlm.aperiolite.voice

import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.xlm.aperiolite.data.Store
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 声纹录入一遍：暂停待命让麦、录约 2.2 秒「小欧小欧」、
 * 提向量并入本机档案、恢复待命。录音只在内存里提特征，
 * 不落盘、不上传；档案只存特征均值（见 WakeVoiceprint）。
 * 任何失败都明说原因并恢复待命，绝不录一半把待命弄死。
 */
object VoiceprintEnroll {
    private val busy = AtomicBoolean(false)
    private val micHoldToken = Any()
    private val main = Handler(Looper.getMainLooper())

    val recording: Boolean get() = busy.get()

    /** 回调在主线程：(成功, 给用户看的一句话)。 */
    fun recordOnce(ctx: Context, done: (Boolean, String) -> Unit) {
        val app = ctx.applicationContext
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            done(false, "先开启麦克风权限，再录声纹")
            return
        }
        if (!busy.compareAndSet(false, true)) {
            done(false, "正在录这一遍，喊完「小欧小欧」等它结束")
            return
        }
        // 单麦仲裁（最严）：通话/会话听一句/生成朗读插话/
        // 唤醒确认任一占麦就不录，明说稍后再录——旧版只让
        // 待命让开，别路正占麦时照样开录音双开、录到空。
        // 放行才按令牌持有，录完释放才恢复待命，
        // 不用 resumeStandby 清掉别的会话的暂停
        if (!WakeService.tryHoldStandbyForSession(
                micHoldToken, MicEntry.VOICEPRINT)) {
            busy.set(false)
            done(false, "正忙着听/答话，麦克风被占用，等这轮" +
                "结束再录声纹（没录上）")
            return
        }
        val launched = AppExecutors.launch("voiceprint-enroll") {
            var ok = false
            var msg = "录音没起来，再试一次"
            var rec: AudioRecord? = null
            try {
                // 等待命录音真停下再开麦，两边同时占麦会录到空
                Thread.sleep(450)
                val rate = 16000
                val minBuf = AudioRecord.getMinBufferSize(
                    rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(
                    MediaRecorder.AudioSource.MIC, rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, 12800))
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    msg = "麦克风被占用，稍等再录"
                } else {
                    rec.startRecording()
                    if (rec.recordingState !=
                        AudioRecord.RECORDSTATE_RECORDING) {
                        msg = "麦克风没录起来，稍等再录"
                    } else {
                        val frames = ArrayList<ShortArray>(115)
                        val buf = ShortArray(320)
                        val until = System.currentTimeMillis() + 2200
                        while (System.currentTimeMillis() < until) {
                            val n = rec.read(buf, 0, buf.size)
                            if (n > 0) frames.add(buf.copyOf(n))
                            else if (n < 0) break
                        }
                        val quality = WakeVoiceprint.quality(frames)
                        val emb = if (quality.ok)
                            WakeVoiceprint.embedding(frames) else null
                        when {
                            !quality.ok -> msg = quality.reason
                            emb == null ->
                                msg = "没提清声音特征，再录一遍"
                            else -> {
                                val store = Store(app)
                                val old = WakeVoiceprint.Profile
                                    .decode(store.wakeVoiceprintProfile)
                                val merged = old?.merged(emb)
                                    ?: WakeVoiceprint.Profile.first(emb)
                                if (merged == null) {
                                    msg = "声纹保存失败，再录一遍"
                                } else {
                                    store.wakeVoiceprintProfile =
                                        merged.encode()
                                    ok = true
                                    msg = if (merged.samples >=
                                        WakeVoiceprint.MIN_SAMPLES)
                                        "声纹已录 " + merged.samples +
                                            " 遍，可以用了"
                                    else
                                        "已录 " + merged.samples +
                                            " 遍，再录 " +
                                            (WakeVoiceprint
                                                .MIN_SAMPLES -
                                                merged.samples) +
                                            " 遍就能用"
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                msg = "录音出错，再试一次"
            } finally {
                runCatching { rec?.stop() }.onFailure { AppLog.swallowed("VoiceprintEnroll", it) }
                runCatching { rec?.release() }.onFailure { AppLog.swallowed("VoiceprintEnroll", it) }
                busy.set(false)
                WakeService.releaseStandbyForSession(micHoldToken, app)
            }
            main.post { done(ok, msg) }
        }
        if (!launched) {
            // 共享池满被拒：标志与待命必须放回去，
            // 不许卡在「正在录」且待命不恢复
            busy.set(false)
            WakeService.releaseStandbyForSession(micHoldToken, app)
            done(false, "现在忙，声纹没录上，稍后再试")
        }
    }
}
