package com.xlm.aperiolite.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import com.xlm.aperiolite.core.InternalIntent
import com.xlm.aperiolite.core.PermissionGuard
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.ui.FloatingDotService
import com.xlm.aperiolite.ui.MainActivity

/**
 * 唤醒「小欧小欧」。
 *
 * 待命按 AP1 的做法：AudioRecord(MIC) 本机听，不请求音频焦点、
 * 不切蓝牙通话通道，耳机放歌不受影响。只有听到有人说话
 * （音量门限），才短暂启动系统识别确认是不是唤醒词，
 * 识别完立刻释放并恢复待命。
 */
class WakeService : Service() {
    companion object {
        private const val NOTIFICATION_ID = 7
        private const val RECOVERY_NOTIFICATION_ID = 72
        private const val ACTION_PAUSE = "com.xlm.aperiolite.WAKE_PAUSE"

        @Volatile var running = false
        @Volatile private var instance: WakeService? = null

        /** 底部窗听完/答完/出错后叫待命回来，不等抑制期自然过期
         *  （以前听完拉 AP 又没人叫恢复，15 秒内再喊没反应）。 */
        fun resumeStandby() {
            val inst = instance ?: return
            inst.main.post {
                if (inst.standbyHeldForCall) return@post
                // 答完/听完的播报尾音、识别提示音别被待命当成说话再触发一轮
                inst.triggerBlankUntil =
                    maxOf(inst.triggerBlankUntil, System.currentTimeMillis() + 350L)
                inst.keepMusicRoute()
                inst.standbySuppressUntil = 0L
                if (running && !inst.checking) inst.startStandby()
                // 待命线程可能正在退出（刚被 pause 停录音）：稍后再试一次，
                // 不等它自己 5 秒后重启，答完马上能再喊
                inst.main.postDelayed({
                    if (running && !inst.checking) inst.startStandby()
                }, 700L)
            }
        }

        /** 底部窗自己听一句（再说一句/只喊了词）期间待命录音先停，
         *  不抢麦、不重复触发确认识别；听完由 resumeStandby 叫回。 */
        fun pauseStandby() {
            val inst = instance ?: return
            inst.main.post {
                inst.standbySuppressUntil =
                    System.currentTimeMillis() + 15000L
                if (!inst.checking) runCatching { inst.record?.stop() }
            }
        }

        /** 通话期间待命整段让开：通话一直听，唤醒再抢麦只会互相打断。
         *  挂断时 releaseStandbyForCall 叫回来。 */
        fun holdStandbyForCall() {
            val inst = instance ?: return
            inst.main.post {
                inst.standbyHeldForCall = true
                if (inst.checking) inst.finishCheck()
                runCatching { inst.record?.stop() }
            }
        }

        fun releaseStandbyForCall() {
            val inst = instance ?: return
            inst.main.post {
                inst.standbyHeldForCall = false
                inst.triggerBlankUntil =
                    maxOf(inst.triggerBlankUntil, System.currentTimeMillis() + 450L)
                inst.keepMusicRoute()
                inst.standbySuppressUntil = 0L
                if (running && !inst.checking) inst.startStandby()
                inst.main.postDelayed({
                    if (running && !inst.checking &&
                        !inst.standbyHeldForCall) inst.startStandby()
                }, 700L)
            }
        }

        /** 用户关窗/点暂停时掐掉这一轮确认识别，
         *  不让它听完又把窗弹回来；随后立刻恢复待命。 */
        fun cancelWakeSession() {
            val inst = instance ?: return
            inst.main.post {
                if (inst.checking) inst.finishCheck()
                inst.triggerBlankUntil =
                    maxOf(inst.triggerBlankUntil, System.currentTimeMillis() + 450L)
                inst.keepMusicRoute()
                inst.standbySuppressUntil = 0L
                if (running && !inst.standbyHeldForCall) inst.startStandby()
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var checking = false
    @Volatile private var checkGen = 0
    // 识别器每一轮的代次：旧一轮销毁后迟到的 onError/onResults
    // 不能再作用到新一轮（以前没有代次，迟到回调会把刚开始的
    // 确认识别误杀，表现为喊了没反应）。
    @Volatile private var recognizerRoundGen = 0
    @Volatile private var wokeThisCheck = false
    private var wakeCard: TextView? = null
    // 唤醒后主界面要听一句：这段时间待命录音不许回来抢麦克风
    @Volatile private var standbySuppressUntil = 0L
    @Volatile private var standbyHeldForCall = false
    @Volatile private var lastWakeAt = 0L
    private var lastPartialHeard = ""
    private var checkRetryCount = 0
    private var speechBegan = false
    private var recognizerReady = false
    private var checkStartedAt = 0L
    private var recognizerReadyAt = 0L
    private var lastSpeechActivityAt = 0L
    private var wakePanelShown = false
    // 误触发惩罚：识别提示音连环响多半是环境声反复触发确认识别。
    // 失败后短时间抬高门限（喊大声仍能触发），不装聋、也不连环响
    @Volatile private var falseStreak = 0
    @Volatile private var lastFalseAt = 0L
    @Volatile private var penaltyUntil = 0L
    @Volatile private var penaltyFactor = 1.0
    // 识别提示音/播报尾音屏蔽期：这段时间待命只听不触发。
    // 以前识别结束的提示音从听筒出来又被麦克风听见，立刻再启动一轮
    // 识别、再响一声，自己跟自己连环响，喊唤醒词也挤不进去
    @Volatile private var triggerBlankUntil = 0L
    // 听到真人说话但不是唤醒词的连环次数（电视/旁人聊天）：单独计数，
    // 不和噪声误触发混在一起，免得用户重喊一次就被长惩罚挡住
    @Volatile private var speechFalseStreak = 0
    @Volatile private var lastSpeechFalseAt = 0L
    // 抑制期恢复只排一个延时，防多次调用叠出一串重复恢复
    @Volatile private var suppressScheduledFor = 0L
    // 是否已成功进前台：已在前台时重复 startForeground 失败不杀待命，
    // 没进前台就失败（Android 14 后台重启麦克风前台服务被拒）则停服发恢复通知
    @Volatile private var foregroundStarted = false
    // 差一点触发的峰值分与上次提示时间（待命线程写、通知节流用）
    @Volatile private var nearMissPeak = 0.0
    @Volatile private var lastNearMissNoticeAt = 0L
    // 待命线程还活着时又有人叫 startStandby：记下待重启，旧线程
    // 退出时补拉一次。以前直接 return，旧线程随后退出就没人再拉，
    // 通知还显示待命、实际已经不听了（丢失唤醒）。
    @Volatile private var standbyRestartPending = false
    @Volatile private var standbyRetryScheduled = false
    @Volatile private var standbyFailureStreak = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        // 待命通知「暂停唤醒」：真关掉并记为用户关的，
        // 权限守护不会再把它拉回来（想用去设置→权限重开）
        if (intent?.action == ACTION_PAUSE) {
            PermissionGuard.setWakeDesired(this, false)
            running = false
            checking = false
            checkGen++; recognizerRoundGen++
            wokeThisCheck = false
            runCatching { record?.stop() }
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }; recognizer = null
            unmuteEarcon()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            foregroundStarted = false
            stopSelf()
            return START_NOT_STICKY
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(
            "ap2_wake", "Aperio 唤醒", NotificationManager.IMPORTANCE_LOW))
        // Android 14 起系统重启服务时从后台调麦克风前台服务会被拒并抛异常，
        // 以前没包 try/catch 会直接崩；失败就停服+发一条点开重开的恢复通知
        if (!startForegroundSafely(
                buildStandbyNotice("说「小欧小欧」唤醒"))) {
            running = false
            postRecoveryNotice()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // 上次识别中途被杀可能留下媒体静音，启动时先恢复；
        // 正在确认识别中途被重复启动则别打断本轮静音
        if (!checking) unmuteEarcon()
        // 预建识别器：喊唤醒词那一刻再建要等绑定，尾音都过去了
        ensureRecognizer()
        // 已经在跑也重新拉一次待命：以前 running=true 就直接返回，
        // 待命线程死了/被惩罚挡住时用户再开开关、守护再拉都毫无反应。
        // 显式启动视为用户想用，清掉误触发惩罚和屏蔽期
        running = true
        falseStreak = 0
        speechFalseStreak = 0
        penaltyUntil = 0L
        triggerBlankUntil = 0L
        keepMusicRoute()
        startStandby()
        main.postDelayed({ startStandby() }, 900L)
        return START_STICKY
    }

    /** 待命通知统一构建：状态文案怎么变，「暂停唤醒」按钮都在，
     *  不用进应用就能关（麦克风指示点吓人时一键停）。 */
    private fun buildStandbyNotice(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val pause = PendingIntent.getService(this, 73,
            Intent(this, WakeService::class.java).setAction(ACTION_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, "ap2_wake")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Aperio 待命")
            .setContentText(text)
            .setContentIntent(open).setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause, "暂停唤醒", pause)
            .build()
    }

    /** 进前台失败不崩：已在前台时失败只刷新通知保待命；
     *  没进前台就失败返回 false，由调用方停服+恢复通知。 */
    private fun startForegroundSafely(notice: Notification): Boolean {
        val result = runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notice,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, notice)
            }
        }
        if (result.isSuccess) {
            foregroundStarted = true
            return true
        }
        if (foregroundStarted) {
            runCatching {
                getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIFICATION_ID, notice)
            }
            return true
        }
        return false
    }

    /** 前台服务被系统拒（多半是后台重启）：发一条能点开重开的通知，
     *  不静默死亡、也不反复崩溃重启。 */
    private fun postRecoveryNotice() {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(
                "ap2_wake_call", "Aperio 唤醒界面",
                NotificationManager.IMPORTANCE_HIGH).apply {
                description = "喊「小欧小欧」后弹出 Aperio"
            })
            val open = PendingIntent.getActivity(this, 74,
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
            val notice = NotificationCompat.Builder(this, "ap2_wake_call")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("唤醒没能启动")
                .setContentText("点开 Aperio，在设置→权限重新开启唤醒")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            nm.notify(RECOVERY_NOTIFICATION_ID, notice)
        }
    }

    /** 待命不抢音频：普通模式、不开蓝牙通话通道。 */
    private fun keepMusicRoute() {
        runCatching {
            val am = getSystemService(AudioManager::class.java)
            // 正在打电话时不抢音频模式；其余情况识别留下的
            // 通话模式/蓝牙通话通道要清掉，不然声音一直从听筒出
            if (am.mode == AudioManager.MODE_IN_CALL) return
            if (am.mode != AudioManager.MODE_NORMAL) am.mode = AudioManager.MODE_NORMAL
            @Suppress("DEPRECATION")
            if (am.isBluetoothScoOn) {
                am.stopBluetoothSco()
                am.isBluetoothScoOn = false
            }
        }
    }

    // 识别提示音静音（吸收克劳德版 WakeService 的做法）：系统识别
    // 开始/结束各响一声，环境声反复触发时就「叮叮叮」不停，听筒
    // 一直响也有它一份。识别期间把媒体流临时静音，结束后 0.7 秒
    // 再恢复（盖住结束提示音）。正在放歌/打电话/用户自己已静音时
    // 不动，不打断歌也不抢通话。静音标记落盘：识别中途进程被杀，
    // 下次启动服务会恢复，不会一直静音。注意只静音媒体流：提示音
    // 若走别的流（如通知/通话流）这一招不生效，靠屏蔽期+误触发
    // 退避兜底（triggerBlankUntil / finishCheck 惩罚）。
    private var earconMuted = false
    private val unmuteRunnable = Runnable { unmuteEarcon() }

    private fun muteEarcon() {
        main.removeCallbacks(unmuteRunnable)
        if (earconMuted) return
        runCatching {
            val am = getSystemService(AudioManager::class.java)
            if (am.mode == AudioManager.MODE_IN_CALL ||
                am.mode == AudioManager.MODE_IN_COMMUNICATION) return
            if (am.isMusicActive ||
                am.isStreamMute(AudioManager.STREAM_MUSIC)) return
            am.adjustStreamVolume(
                AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            earconMuted = true
            // commit 同步落盘：apply 异步，刚静音就被杀标记可能没写上，
            // 那样下次启动恢复不了、媒体一直静音
            getSharedPreferences("wake_earcon", MODE_PRIVATE)
                .edit().putBoolean("muted", true).commit()
        }
    }

    private fun unmuteEarcon() {
        main.removeCallbacks(unmuteRunnable)
        val prefs = getSharedPreferences("wake_earcon", MODE_PRIVATE)
        if (!earconMuted && !prefs.getBoolean("muted", false)) return
        earconMuted = false
        runCatching {
            getSystemService(AudioManager::class.java)
                .adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_UNMUTE, 0)
        }
        prefs.edit().putBoolean("muted", false).commit()
    }

    /** 识别器预建（主线程）：每轮确认完销毁，待命期间先建好下一个，
     *  喊词时不用等绑定，也不用复用已取消的旧实例（再喊没反应来源）。 */
    private fun ensureRecognizer() {
        if (recognizer == null) runCatching {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        }
    }

    /** 待命失败退避只排一个延时，防多处调用叠出一串重启。 */
    private fun scheduleStandbyRetry(delayMs: Long) {
        if (standbyRetryScheduled) return
        standbyRetryScheduled = true
        main.postDelayed({
            standbyRetryScheduled = false
            startStandby()
        }, delayMs)
    }

    private fun startStandby() {
        if (!running || checking || standbyHeldForCall) return
        if (thread?.isAlive == true) {
            // 旧线程可能正要退出（暂停/抑制/路由切换）：记下待重启，
            // 它退出时补拉，不让这次恢复请求丢失后待命静默死亡
            standbyRestartPending = true
            return
        }
        standbyRestartPending = false
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            updateStandbyNotice("没给麦克风权限，唤醒用不了；去设置→权限开启")
            scheduleStandbyRetry(5000L)
            return
        }
        ensureRecognizer()
        val suppressMs = standbySuppressUntil - System.currentTimeMillis()
        if (suppressMs > 0) {
            // 刚唤醒、主界面正在听：等它听完再恢复待命，不抢麦。
            // 同一个抑制期只排一个延时，防重复调用叠出一串
            if (suppressScheduledFor != standbySuppressUntil) {
                suppressScheduledFor = standbySuppressUntil
                main.postDelayed({
                    suppressScheduledFor = 0L
                    startStandby()
                }, suppressMs + 300L)
            }
            return
        }
        thread = Thread {
            val rate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // 音频源换回 MIC 优先（v0.53.78）：v0.53.77 改走
            // VOICE_RECOGNITION 后真机「一点反应都没」——该通路在
            // 用户 ROM 上增益明显更低（无 MIC 的自动增益），正常
            // 说话 rms 过不了门限，确认识别从不启动。MIC 是这台
            // 机器上验证过能触发的通路，VOICE_RECOGNITION 只作兜底
            val rec = listOf(
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .firstNotNullOfOrNull { src ->
                try {
                    AudioRecord(src, rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        // 缓冲别太大：旧版 16000 字节=0.5 秒音频，
                        // 线程稍有卡顿就会读到过期声音，触发时唤醒词
                        // 已经说完，确认识别只能听到尾巴。约 200ms 够用
                        maxOf(minBuf, 6400)).also {
                        if (it.state != AudioRecord.STATE_INITIALIZED)
                            runCatching { it.release() }
                    }.takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                } catch (_: Exception) { null }
            }
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { rec?.release() }
                // 麦克风暂时不可用：退避重试并明说，不假装待命
                standbyFailureStreak++
                main.post {
                    updateStandbyNotice(
                        "麦克风暂时不可用，唤醒正在重试")
                    scheduleStandbyRetry(
                        if (standbyFailureStreak >= 3) 10000L else 3000L)
                }
                return@Thread
            }
            record = rec
            var triggered = false
            var readFailed = false
            try {
                rec.startRecording()
                if (rec.recordingState !=
                    AudioRecord.RECORDSTATE_RECORDING) {
                    // 构造成功不等于真在录：麦被占/权限被收时这里会停住，
                    // 以前 read 一直出错静默退避，通知还显示待命
                    readFailed = true
                    throw IllegalStateException("AudioRecord not recording")
                }
                standbyFailureStreak = 0
                val buf = ShortArray(320) // 20ms 一帧，触发反应快一截
                var noiseFloor = 110.0
                // 第一级 VAD 滑动窗口（WakeVad）：持续像人声才进确认识别
                val vadWindow = WakeVad.Window()
                // 灵敏度三档：低=门限抬高少误触发，高=门限降低小声也能喊。
                // 每约 2 秒重读一次，设置里改完不用重启唤醒
                var sensFactor = 1.0
                var sensTick = 0
                while (running && !checking && !standbyHeldForCall &&
                    System.currentTimeMillis() >= standbySuppressUntil) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) {
                        // 主动暂停/抑制/通话让开时 stop() 也会让 read
                        // 返回错误，那不是故障；其余情况记为真失败，
                        // 退出后明说并退避，不静默装待命
                        readFailed = running && !checking &&
                            !standbyHeldForCall &&
                            System.currentTimeMillis() >= standbySuppressUntil
                        break
                    }
                    val frame = WakeVad.analyze(buf, n, rate)
                    val rms = frame.rms
                    // 门限比以前低一截（750→320 起）：正常说话不用喊。
                    // 环境噪声自适应：安静时快降、嘈杂时慢升，不被歌声带跑
                    if (sensTick++ % 100 == 0) {
                        sensFactor = when (runCatching {
                            Store(this@WakeService).wakeSensitivity
                        }.getOrDefault(1)) {
                            0 -> 1.45
                            2 -> 0.68
                            else -> 1.0
                        }
                    }
                    val now = System.currentTimeMillis()
                    // 提示音/尾音屏蔽期：只读帧不计分、不抬底噪，
                    // 识别结束那声响完之前绝不自己触发自己
                    if (now < triggerBlankUntil) {
                        vadWindow.reset()
                        continue
                    }
                    // v0.53.78 门限整体下调（320→200 起、倍数 2.3→2.0、
                    // 上限 1600→1100）：正常说话 rms 约 300 上下，
                    // 旧门限把真人声也挡在外面。防连环响靠屏蔽期+
                    // 惩罚退避+提示音静音，不靠把门限抬到喊不动
                    val baseThreshold = (maxOf(200.0, noiseFloor * 2.0)
                        .coerceAtMost(1100.0)) * sensFactor
                    // 底噪适应：安静时快降、嘈杂时慢升，持续噪声
                    // 几秒内把门限抬到噪声之上自动停响。但明显高过
                    // 门限的是人声不是底噪，几乎不许它抬底噪——
                    // 否则用户连喊几声底噪就爬上去、越喊越没反应
                    noiseFloor = when {
                        rms < noiseFloor -> noiseFloor * 0.92 + rms * 0.08
                        rms < baseThreshold * 1.6 ->
                            noiseFloor * 0.997 + rms * 0.003
                        else -> noiseFloor * 0.9992 + rms * 0.0008
                    }
                    noiseFloor = noiseFloor.coerceIn(40.0, 500.0)
                    val threshold = if (now < penaltyUntil)
                        baseThreshold * penaltyFactor else baseThreshold
                    // 第一级 VAD 概率：响度+人声频带占比+过零率+峰值因数
                    // 软评分。敲击/电流声/低频轰鸣够响也不像人声，
                    // 不再启动联网确认识别（少响提示音、少送音频出去）
                    val probability =
                        WakeVad.speechProbability(frame, threshold)
                    // 惩罚期里贴近大声喊仍能唤醒：明显高过基础门限
                    // 且像人声的直接计满分，不被防误触发挡住；
                    // 环境声/音乐到不了这个量级，停响效果不受影响
                    val loudBypass = now < penaltyUntil &&
                        rms > baseThreshold * 1.8 &&
                        frame.peak > baseThreshold * 2.6 &&
                        WakeVad.speechProbability(frame, baseThreshold) >= 0.35
                    val triggeredNow = if (loudBypass)
                        vadWindow.feed(1.0, loud = true)
                    else vadWindow.feed(
                        probability, loud = rms > threshold * 1.5)
                    // 差一点触发的留痕：攒过分又散掉且没进确认识别时，
                    // 待命通知明说卡在哪（15 秒最多一次），用户喊了
                    // 没反应时不用猜是没听见还是判定没过
                    if (vadWindow.score > nearMissPeak) nearMissPeak = vadWindow.score
                    if (!triggeredNow && vadWindow.score == 0.0 &&
                        nearMissPeak >= 1.3 &&
                        now - lastNearMissNoticeAt > 15000L) {
                        lastNearMissNoticeAt = now
                        main.post {
                            updateStandbyNotice(
                                "听到声音了，没到唤醒线；贴近一点喊「小欧小欧」")
                        }
                    }
                    if (vadWindow.score == 0.0) nearMissPeak = 0.0
                    // 约 60ms 人声就触发（很响时 40ms），不等整句喊完
                    if (triggeredNow) {
                        checking = true
                        triggered = true
                        break
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { rec.stop() }
                runCatching { rec.release() }
                if (record === rec) record = null
            }
            // 必须先释放待命录音、再启动确认识别：
            // 两边同时占麦克风，识别会直接报错/听不到（麦有反应、AP 没反应）
            val restartPending = standbyRestartPending
            standbyRestartPending = false
            if (triggered && running) main.post { checkWakeWord() }
            else if (running && !checking) {
                thread = null
                when {
                    readFailed -> {
                        standbyFailureStreak++
                        main.post {
                            updateStandbyNotice(
                                "麦克风被占用或待命中断，唤醒正在重试")
                            scheduleStandbyRetry(when {
                                standbyFailureStreak >= 4 -> 10000L
                                standbyFailureStreak >= 2 -> 5000L
                                else -> 2000L
                            })
                        }
                    }
                    restartPending -> main.postDelayed({ startStandby() }, 120L)
                    // 主动暂停/抑制退出：恢复由 pause/resume 的延时负责；
                    // 若没人排恢复（抑制期已过），这里补拉一次防静默死亡
                    System.currentTimeMillis() >= standbySuppressUntil &&
                        !standbyHeldForCall ->
                        main.postDelayed({ startStandby() }, 300L)
                }
            }
        }.apply { isDaemon = true; start() }
    }

    /** 有人说话才短暂识别一次，完事释放、恢复音乐路由和待命。 */
    /** 唤醒词判定收紧（WakeWordMatcher）：只认句首、原字一次算、
     *  同音字连说两遍才算；小二/小儿/单个「欧」不再误触发。 */
    private fun isWakeWord(heard: String): Boolean =
        WakeWordMatcher.isWakeWord(heard)

    /** 连着唤醒词一起说（「小欧小欧打开抖音」）时去掉开头唤醒词，只留指令。 */
    private fun stripWakePrefix(heard: String): String =
        WakeWordMatcher.stripWakePrefix(heard)

    private fun heardCandidates(bundle: Bundle?): List<String> =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.filter { it.isNotBlank() } ?: emptyList()

    private fun heardText(bundle: Bundle?): String =
        heardCandidates(bundle).firstOrNull()?.trim().orEmpty()

    /** 多候选里优先取命中唤醒词的那条（同等命中取最长，指令更全）。
     *  以前只看第一条：第一条没认出、第二条认出时虽判唤醒，
     *  交出去的却是第一条，指令被串错或整句当指令发。 */
    private fun bestHeardText(bundle: Bundle?): String {
        val candidates = heardCandidates(bundle).map { it.trim() }
        return candidates.filter { isWakeWord(it) }
            .maxByOrNull { it.length }
            ?: candidates.firstOrNull().orEmpty()
    }

    private fun anyWake(bundle: Bundle?): Boolean =
        heardCandidates(bundle).any { isWakeWord(it) }

    /** 待命通知上留一句上次听到什么：喊了没反应时能看出卡在哪，不靠猜。 */
    private fun updateStandbyNotice(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildStandbyNotice(text))
        }
    }

    private fun checkWakeWord() {
        if (!running) { checking = false; return }
        wokeThisCheck = false
        wakePanelShown = false
        speechBegan = false
        recognizerReady = false
        checkStartedAt = System.currentTimeMillis()
        recognizerReadyAt = 0L
        lastSpeechActivityAt = checkStartedAt
        lastPartialHeard = ""
        checkRetryCount = 0
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            checking = false
            updateStandbyNotice("本机没有语音识别服务，唤醒用不了")
            // 没识别服务就别每句说话都触发一轮空转，歇 20 秒再试
            standbySuppressUntil = System.currentTimeMillis() + 20000L
            main.postDelayed({ startStandby() }, 5000L)
            return
        }
        val gen = ++checkGen
        startCheckRound()
        scheduleCheckWatchdog(gen)
    }

    /**
     * 确认识别看门狗：按识别器真实状态收尾，不再固定 1.8 秒一刀切。
     * 旧版从 startListening 起算 1.8 秒：识别服务绑定/联网慢时，
     * onReadyForSpeech 还没回来就被取消，用户明明喊了却没反应，
     * 还被记成噪声误触发挨惩罚。现在：
     * - 没就绪：最多等 4.2 秒，超时换新识别器重试，不惩罚用户；
     * - 已就绪没说话：就绪后 2.2 秒收（误触发不长期占麦）；
     * - 已开始说话：按最后活动时间收，长指令不被 5 秒硬砍。
     */
    private fun scheduleCheckWatchdog(gen: Int) {
        main.postDelayed({
            if (!checking || gen != checkGen || wokeThisCheck) {
                return@postDelayed
            }
            val now = System.currentTimeMillis()
            when {
                isWakeWord(lastPartialHeard) -> {
                    wokeThisCheck = true
                    finishCheck()
                    wakeUpFinal(lastPartialHeard)
                }
                speechBegan || lastPartialHeard.isNotBlank() -> {
                    if (now - lastSpeechActivityAt > 3500L ||
                        now - checkStartedAt > 9000L) {
                        finishCheck(2)
                        if (lastPartialHeard.isNotBlank()) {
                            updateStandbyNotice(
                                "听到「$lastPartialHeard」，不是唤醒词")
                        }
                    } else scheduleCheckWatchdog(gen)
                }
                recognizerReady -> {
                    if (now - recognizerReadyAt > 2200L) finishCheck(1)
                    else scheduleCheckWatchdog(gen)
                }
                now - checkStartedAt > 4200L -> {
                    if (checkRetryCount < 2 && running) {
                        checkRetryCount++
                        runCatching { recognizer?.cancel() }
                        runCatching { recognizer?.destroy() }
                        recognizer = null
                        recognizerReady = false
                        checkStartedAt = now
                        lastSpeechActivityAt = now
                        startCheckRound()
                        scheduleCheckWatchdog(gen)
                    } else {
                        finishCheck(3)
                        updateStandbyNotice(
                            "语音识别启动太慢，再喊「小欧小欧」试一次")
                    }
                }
                else -> scheduleCheckWatchdog(gen)
            }
        }, 500L)
    }

    private fun startCheckRound() {
        val round = ++recognizerRoundGen
        recognizerReady = false
        // 复用识别器实例：每轮销毁重建要重新绑定识别服务，
        // 喊完唤醒词它还没就绪，听到的只有尾音/静默
        val sr = recognizer ?: try {
            SpeechRecognizer.createSpeechRecognizer(this)
                .also { recognizer = it }
        } catch (_: Exception) {
            finishCheck(3); return
        }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                if (round != recognizerRoundGen) return
                val heard = bestHeardText(results).ifEmpty { lastPartialHeard }
                if (wokeThisCheck) {
                    // 唤醒后同一轮继续听的指令听完了：交底部窗展开回答，
                    // 不再另起一轮识别（少一次提示音、少等一截）
                    if (!checking) return
                    finishCheck()
                    val cmd = HeardText.normalize(stripWakePrefix(heard))
                    if (cmd.isNotBlank())
                        FloatingDotService.wakeCommandFinal(this@WakeService, cmd)
                    else FloatingDotService.startWakeListening(this@WakeService)
                    return
                }
                val hit = anyWake(results) || isWakeWord(heard)
                if (hit) wokeThisCheck = true
                finishCheck(if (hit) 0 else if (heard.isBlank() && !speechBegan) 1 else 2)
                if (hit) wakeUpFinal(heard)
                else if (heard.isNotBlank())
                    updateStandbyNotice("听到「$heard」，不是唤醒词")
            }
            override fun onError(error: Int) {
                if (round != recognizerRoundGen) return
                if (wokeThisCheck) {
                    if (!checking) return
                    finishCheck()
                    val cmd = stripWakePrefix(lastPartialHeard)
                    if (cmd.isNotBlank())
                        FloatingDotService.wakeCommandFinal(this@WakeService, cmd)
                    else FloatingDotService.startWakeListening(this@WakeService)
                    return
                }
                // 临时文字里已有唤醒词就直接唤醒，不因收尾报错白喊
                if (isWakeWord(lastPartialHeard)) {
                    wokeThisCheck = true
                    finishCheck(); wakeUpFinal(lastPartialHeard); return
                }
                // 麦克风刚释放/识别忙/客户端被打断都是时序问题：
                // 销毁旧实例换新识别器再听，用户不用重喊。最多两次，
                // 延时递增，防连环报错占耳机；这类失败不惩罚用户。
                val retryable = error == SpeechRecognizer.ERROR_AUDIO ||
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_CLIENT
                if (retryable && checkRetryCount < 2 && running && checking) {
                    checkRetryCount++
                    runCatching { recognizer?.destroy() }; recognizer = null
                    recognizerReady = false
                    val retryRound = round
                    main.postDelayed({
                        if (running && checking && !wokeThisCheck &&
                            retryRound == recognizerRoundGen) {
                            checkStartedAt = System.currentTimeMillis()
                            lastSpeechActivityAt = checkStartedAt
                            startCheckRound()
                        }
                    }, if (checkRetryCount == 1) 180L else 350L)
                    return
                }
                finishCheck(when {
                    speechBegan || lastPartialHeard.isNotBlank() -> 2
                    retryable -> 3
                    else -> 1
                })
                updateStandbyNotice(when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                        "没听清，再喊「小欧小欧」"
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        "识别要联网，这会儿连不上"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        "没给麦克风权限，唤醒用不了"
                    else -> "识别没成功（$error），再喊一次"
                })
            }
            override fun onReadyForSpeech(params: Bundle?) {
                if (round != recognizerRoundGen) return
                recognizerReady = true
                recognizerReadyAt = System.currentTimeMillis()
            }
            override fun onBeginningOfSpeech() {
                if (round != recognizerRoundGen) return
                speechBegan = true
                lastSpeechActivityAt = System.currentTimeMillis()
            }
            override fun onRmsChanged(rmsdB: Float) {
                if (round != recognizerRoundGen) return
                // 各引擎标尺不一，只把明显有声当活动刷新看门狗，
                // 不拿它判唤醒；以前完全忽略，慢启动时会被误杀
                if (rmsdB > 2f) {
                    speechBegan = true
                    lastSpeechActivityAt = System.currentTimeMillis()
                }
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                if (round != recognizerRoundGen) return
                lastSpeechActivityAt = System.currentTimeMillis()
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (round != recognizerRoundGen) return
                // 不等整句识别完：中途听到「小欧」立刻弹云朵窗，
                // 同一轮识别不掐断，接着听指令并实时刷文字进窗口
                val heard = bestHeardText(partialResults)
                if (heard.isNotBlank()) {
                    lastPartialHeard = heard
                    speechBegan = true
                    lastSpeechActivityAt = System.currentTimeMillis()
                }
                if (!wokeThisCheck && anyWake(partialResults)) {
                    wokeThisCheck = true
                    wakeUpLive()
                } else if (wokeThisCheck && wakePanelShown) {
                    FloatingDotService.updateWakePartial(
                        this@WakeService,
                        stripWakePrefix(heard).ifBlank { "小欧小欧 ✓" })
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        // 先静音再起识别，开始那声提示音也盖住；重试轮再进这里
        // 会取消待恢复的延时，整轮保持静音不闪断
        muteEarcon()
        runCatching {
            sr.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                // 不要 EXTRA_PREFER_OFFLINE：本机没下离线中文包时
                // 识别会直接失败/无结果，且以前是静默失败——
                // 麦克风有反应、AP 一点反应都没有就是这个。
                // 和主界面语音输入走同一条在线识别路。
                // 静默收尾放宽：等第二个「小欧」说完再判定
                putExtra(RecognizerIntent
                    .EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
                putExtra(RecognizerIntent
                    .EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                    700L)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            })
        }.onFailure {
            if (round == recognizerRoundGen) finishCheck(3)
        }
    }

    private fun wakePrepare() {
        lastWakeAt = System.currentTimeMillis()
        falseStreak = 0
        speechFalseStreak = 0
        penaltyUntil = 0L
        // 云朵窗/主界面马上要听：待命录音先不回来抢麦克风，
        // 听完由云朵窗叫 resumeStandby 提前恢复，不傻等
        standbySuppressUntil = lastWakeAt + 15000L
        updateStandbyNotice("小欧在听…说吧")
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            @Suppress("DEPRECATION")
            pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP, "aperio:wake")
                .acquire(10000L)
        }
    }

    /** 唤醒词中途命中：先弹底部倾听胶囊，同一轮识别接着听指令，
     *  实时文字刷进窗口。云朵窗弹不出来才走旧兜底（卡+通知+主界面）。 */
    private fun wakeUpLive() {
        if (wakePanelShown) return
        wakePrepare()
        val cmd = stripWakePrefix(lastPartialHeard)
        wakePanelShown = FloatingDotService.showWakePanel(this, cmd)
        if (!wakePanelShown) {
            finishCheck()
            wakeFallback(cmd)
            return
        }
        // 这一轮最多再听 8 秒：超时把已听到的指令交出去，
        // 没指令就让底部胶囊另听一句，不无限占麦克风
        val gen = ++checkGen
        main.postDelayed({
            if (checking && gen == checkGen && wokeThisCheck) {
                finishCheck()
                val heardCmd = HeardText.normalize(stripWakePrefix(lastPartialHeard))
                if (heardCmd.isNotBlank())
                    FloatingDotService.wakeCommandFinal(this, heardCmd)
                else FloatingDotService.startWakeListening(this)
            }
        }, 8000L)
    }

    /** 一轮识别已结束才确认唤醒：弹底部窗，带指令直接交，
     *  只喊了词就让底部胶囊接着听一句。 */
    private fun wakeUpFinal(heard: String) {
        wakePrepare()
        val cmd = HeardText.normalize(stripWakePrefix(heard))
        wakePanelShown = FloatingDotService.showWakePanel(this, cmd)
        if (!wakePanelShown) {
            wakeFallback(cmd)
            return
        }
        val handed = if (cmd.isNotBlank())
            FloatingDotService.wakeCommandFinal(this, cmd)
        else FloatingDotService.startWakeListening(this)
        if (!handed) wakeFallback(cmd)
    }

    /** 底部窗弹不出来（没悬浮窗权限等）：悬浮卡 + 全屏通知 + 主界面听一句。
     *  有锁屏密码时系统仍要解锁，这是系统规则，不绕过。 */
    private fun wakeFallback(cmd: String = "") {
        // 已听到的指令不丢：带文字进主界面直接发，没指令才让主界面听一句
        showWakeCard()
        postWakeNotification(cmd)
        runCatching {
            startActivity(wakeMainIntent(cmd))
        }
    }

    private fun wakeMainIntent(cmd: String): Intent =
        // 带内部令牌：全屏通知/直达主界面的唤醒指令才会被认
        InternalIntent.attach(this,
            Intent(this, MainActivity::class.java))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply {
                if (cmd.isNotBlank())
                    putExtra(MainActivity.EXTRA_WAKE_TEXT, cmd)
                else putExtra(MainActivity.EXTRA_WAKE_LISTEN, true)
            }

    private fun wakeIntent(cmd: String = ""): PendingIntent =
        PendingIntent.getActivity(
            this, 71, wakeMainIntent(cmd),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)

    /** Android 14 起全屏通知要用户手动授予；没授予时 setFullScreenIntent
     *  只会被系统降级成普通通知、锁屏弹不出来，还看不出原因。 */
    private fun canUseFullScreen(nm: NotificationManager): Boolean =
        Build.VERSION.SDK_INT < 34 ||
            runCatching { nm.canUseFullScreenIntent() }.getOrDefault(false)

    /** 全屏通知：锁屏/后台拉不起界面时，系统靠它把界面顶到前面。
     *  没全屏权限就不硬设，改普通高优先级通知 + 「开启全屏通知」入口，
     *  点了直达系统设置页授予（设置→权限里也有同一入口）。 */
    private fun postWakeNotification(cmd: String = "") {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(
                "ap2_wake_call", "Aperio 唤醒界面",
                NotificationManager.IMPORTANCE_HIGH).apply {
                description = "喊「小欧小欧」后弹出 Aperio"
            })
            val fullScreenOk = canUseFullScreen(nm)
            val builder = NotificationCompat.Builder(this, "ap2_wake_call")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("小欧在听…")
                .setContentText(when {
                    cmd.isNotBlank() ->
                        "听到了「" + cmd.take(30) + "」，点开发送"
                    fullScreenOk -> "说吧，听完自动发"
                    else -> "说吧，听完自动发（全屏通知未开，锁屏可能弹不出来）"
                })
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(wakeIntent(cmd))
                .setAutoCancel(true)
                .setTimeoutAfter(15000L)
            if (fullScreenOk) {
                builder.setFullScreenIntent(wakeIntent(cmd), true)
            } else {
                val grant = PendingIntent.getActivity(this, 75,
                    Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                        Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE)
                builder.addAction(android.R.drawable.ic_dialog_info,
                    "开启全屏通知", grant)
            }
            nm.notify(71, builder.build())
        }
    }

    /** 悬浮唤醒卡：流光玻璃小胶囊，贴底部居中，不抢焦点，
     *  点它进主界面；8 秒自动消失。没悬浮窗权限就跳过（靠全屏通知）。 */
    private fun showWakeCard() {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) return
        hideWakeCard()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val card = TextView(this).apply {
            text = "☁  正在倾听...说吧"
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(36, 52, 71))
            textSize = 16f
            setPadding(dp(22), dp(13), dp(22), dp(13))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    Color.argb(238, 244, 250, 255),
                    Color.argb(228, 196, 228, 255),
                    Color.argb(232, 255, 220, 238)
                )
            ).apply {
                cornerRadius = dp(28).toFloat()
                setStroke(maxOf(1, dp(1)), Color.argb(210, 255, 255, 255))
            }
            elevation = dp(10).toFloat()
            setOnClickListener {
                hideWakeCard()
                runCatching {
                    startActivity(InternalIntent.attach(
                        this@WakeService,
                        Intent(this@WakeService, MainActivity::class.java))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(MainActivity.EXTRA_WAKE_LISTEN, true))
                }
            }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                // 锁屏上也要看得见、亮着屏等用户说话
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            // 没悬浮窗权限时的兜底卡也贴底部胶囊，不贴顶部
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(28)
        }
        val wm = getSystemService(WindowManager::class.java) ?: return
        runCatching { wm.addView(card, lp) }
            .onSuccess {
                wakeCard = card
                main.postDelayed({ hideWakeCard() }, 8000L)
            }
    }

    private fun hideWakeCard() {
        wakeCard?.let { card ->
            runCatching {
                getSystemService(WindowManager::class.java)?.removeView(card)
            }
        }
        wakeCard = null
    }

    /**
     * 一轮确认识别收尾。falseKind：0=唤醒成功/主动取消，
     * 1=噪声误触发（没人说话），2=听到说话但不是唤醒词，
     * 3=识别器自身故障/启动太慢（不惩罚用户）。
     * 以前两种误触发共用 3.5 秒固定惩罚：惩罚一过环境声还在，
     * 立刻再触发、再响提示音，无限连环。现在噪声误触发惩罚
     * 逐次翻倍（4→8→16→32→60 秒封顶）真停响；真人说话没喊对
     * 只轻罚、连环多次（电视/旁人）才拉长，用户重喊不受长挡，
     * 贴近大声喊还能绕过惩罚（见待命 loudBypass）。
     */
    private fun finishCheck(falseKind: Int = 0) {
        if (!checking) return
        checking = false
        wakePanelShown = false
        checkGen++
        recognizerRoundGen++
        recognizerReady = false
        // 取消后销毁：复用已取消的识别器下一轮常报忙/客户端错，
        // 喊了没反应；下一个在待命开始时预建（ensureRecognizer）
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        keepMusicRoute()
        // 0.7 秒后恢复媒体音量（盖住结束提示音）；下一轮确认识别
        // 若更早开始，muteEarcon 会取消这个延时保持静音
        main.removeCallbacks(unmuteRunnable)
        main.postDelayed(unmuteRunnable, 700L)
        // 识别结束提示音屏蔽：待命马上恢复也先不计分，
        // 不让听筒里那声响把下一轮识别自己触发出来
        triggerBlankUntil =
            maxOf(triggerBlankUntil, System.currentTimeMillis() + 500L)
        val now = System.currentTimeMillis()
        when (falseKind) {
            1 -> {
                falseStreak = if (now - lastFalseAt < 120000L)
                    falseStreak + 1 else 1
                lastFalseAt = now
                penaltyFactor = minOf(2.4, 1.5 + falseStreak * 0.25)
                val backoffSec = minOf(60L, 4L shl minOf(4, falseStreak - 1))
                penaltyUntil = now + backoffSec * 1000L
                if (falseStreak >= 3) updateStandbyNotice(
                    "周围太吵，唤醒先歇一会儿；贴近大声喊「小欧小欧」仍可唤醒")
            }
            2 -> {
                speechFalseStreak = if (now - lastSpeechFalseAt < 60000L)
                    speechFalseStreak + 1 else 1
                lastSpeechFalseAt = now
                when {
                    // v0.53.78 惩罚减轻：用户连喊几次没被认出时，
                    // 旧惩罚（3 次起门限翻倍 10 秒）会把人锁在外面，
                    // 表现为「越喊越没反应」
                    speechFalseStreak >= 8 -> {
                        penaltyFactor = 1.7
                        penaltyUntil = now + 15000L
                    }
                    speechFalseStreak >= 5 -> {
                        penaltyFactor = 1.35
                        penaltyUntil = now + 5000L
                    }
                    else -> {
                        // 用户连喊没被认出时不能越罚越聋：前几次
                        // 只留极短屏蔽，马上重喊就能进
                        penaltyFactor = 1.08
                        penaltyUntil = now + 400L
                    }
                }
            }
        }
        // 唤醒成功时 startStandby 会自己等抑制期过（云朵窗听完）再恢复；
        // 再补一个 1 秒后的恢复，防旧待命线程还没退出时那次被吞掉
        if (running) {
            main.postDelayed({ startStandby() }, 250L)
            main.postDelayed({ startStandby() }, 1000L)
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        // 先恢复媒体音量再清回调：延时恢复被 removeCallbacksAndMessages
        // 清掉的话，静音会一直留着
        unmuteEarcon()
        hideWakeCard()
        running = false
        checking = false
        foregroundStarted = false
        main.removeCallbacksAndMessages(null)
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
        runCatching { recognizer?.destroy() }
        recognizer = null
        keepMusicRoute()
        super.onDestroy()
    }
}
