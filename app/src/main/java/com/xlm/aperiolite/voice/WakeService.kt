package com.xlm.aperiolite.voice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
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
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.ui.FloatingDotService
import com.xlm.aperiolite.ui.MainActivity
import kotlin.math.sqrt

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
        @Volatile var running = false
        @Volatile private var instance: WakeService? = null

        /** 底部窗听完/答完/出错后叫待命回来，不等抑制期自然过期
         *  （以前听完拉 AP 又没人叫恢复，15 秒内再喊没反应）。 */
        fun resumeStandby() {
            val inst = instance ?: return
            inst.main.post {
                if (inst.standbyHeldForCall) return@post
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
    @Volatile private var wokeThisCheck = false
    private var wakeCard: TextView? = null
    // 唤醒后主界面要听一句：这段时间待命录音不许回来抢麦克风
    @Volatile private var standbySuppressUntil = 0L
    @Volatile private var standbyHeldForCall = false
    @Volatile private var lastWakeAt = 0L
    private var lastPartialHeard = ""
    private var checkRetried = false
    private var speechBegan = false
    private var wakePanelShown = false
    // 误触发惩罚：识别提示音连环响多半是环境声反复触发确认识别。
    // 失败后短时间抬高门限（喊大声仍能触发），不装聋、也不连环响
    @Volatile private var falseStreak = 0
    @Volatile private var lastFalseAt = 0L
    @Volatile private var penaltyUntil = 0L
    @Volatile private var penaltyFactor = 1.0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(
            "ap2_wake", "Aperio 唤醒", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notice = NotificationCompat.Builder(this, "ap2_wake")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Aperio 待命")
            .setContentText("说「小欧小欧」唤醒")
            .setContentIntent(open).setOngoing(true).build()
        startForeground(7, notice)
        // 预建识别器：喊唤醒词那一刻再建要等绑定，尾音都过去了
        ensureRecognizer()
        if (!running) {
            running = true
            keepMusicRoute()
            startStandby()
        }
        return START_STICKY
    }

    /** 待命不抢音频：普通模式、不开蓝牙通话通道。 */
    private fun keepMusicRoute() {
        runCatching {
            val am = getSystemService(AudioManager::class.java)
            if (am.mode != AudioManager.MODE_NORMAL) am.mode = AudioManager.MODE_NORMAL
            @Suppress("DEPRECATION")
            if (am.isBluetoothScoOn) {
                am.stopBluetoothSco()
                am.isBluetoothScoOn = false
            }
        }
    }

    /** 识别器预建（主线程）：每轮确认完销毁，待命期间先建好下一个，
     *  喊词时不用等绑定，也不用复用已取消的旧实例（再喊没反应来源）。 */
    private fun ensureRecognizer() {
        if (recognizer == null) runCatching {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        }
    }

    private fun startStandby() {
        if (!running || checking || standbyHeldForCall ||
            thread?.isAlive == true) return
        ensureRecognizer()
        val suppressMs = standbySuppressUntil - System.currentTimeMillis()
        if (suppressMs > 0) {
            // 刚唤醒、主界面正在听：等它听完再恢复待命，不抢麦
            main.postDelayed({ startStandby() }, suppressMs + 300L)
            return
        }
        thread = Thread {
            val rate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, rate))
            } catch (_: Exception) { null }
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { rec?.release() }
                // 麦克风暂时不可用：退避重试，不连环抢
                main.postDelayed({ startStandby() }, 5000L)
                return@Thread
            }
            record = rec
            var triggered = false
            try {
                rec.startRecording()
                val buf = ShortArray(320) // 20ms 一帧，触发反应快一截
                var noiseFloor = 110.0
                var score = 0.0
                // 灵敏度三档：低=门限抬高少误触发，高=门限降低小声也能喊。
                // 每约 2 秒重读一次，设置里改完不用重启唤醒
                var sensFactor = 1.0
                var sensTick = 0
                while (running && !checking && !standbyHeldForCall &&
                    System.currentTimeMillis() >= standbySuppressUntil) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) break
                    var sum = 0.0
                    var peak = 0
                    var crossings = 0
                    var prev = 0
                    for (i in 0 until n) {
                        val v = buf[i].toInt()
                        sum += v.toDouble() * v
                        val av = if (v < 0) -v else v
                        if (av > peak) peak = av
                        if (i > 0 && ((prev < 0 && v >= 0) ||
                                (prev >= 0 && v < 0))) crossings++
                        prev = v
                    }
                    val rms = sqrt(sum / n)
                    val zcr = crossings.toDouble() / n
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
                    val baseThreshold = (maxOf(320.0, noiseFloor * 2.3)
                        .coerceAtMost(1600.0)) * sensFactor
                    if (rms < baseThreshold * 0.7) {
                        noiseFloor = if (rms < noiseFloor)
                            noiseFloor * 0.90 + rms * 0.10
                        else noiseFloor * 0.98 + rms * 0.02
                    }
                    val now = System.currentTimeMillis()
                    val threshold = if (now < penaltyUntil)
                        baseThreshold * penaltyFactor else baseThreshold
                    // 人声像：够响 + 峰值够 + 过零率在人声范围。
                    // 单个敲击/电流声峰值高但不持续，攒不够分不触发，
                    // 少启动确认识别就少响提示音
                    val speechLike = rms > threshold &&
                        peak > threshold * 2.0 && zcr in 0.015..0.45
                    score = when {
                        speechLike && rms > threshold * 1.7 -> score + 2.0
                        speechLike -> score + 1.0
                        else -> maxOf(0.0, score - 0.6)
                    }
                    // 约 60ms 人声就触发（很响时 40ms），不等整句喊完
                    if (score >= 3.0) {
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
            if (triggered && running) main.post { checkWakeWord() }
            else if (running && !checking) {
                // 录音出错（麦被占/路由切换）以前静默死亡：通知还显示
                // 待命、实际喊破喉咙没反应。退避 5 秒自恢复
                thread = null
                main.postDelayed({ startStandby() }, 5000L)
            }
        }.apply { isDaemon = true; start() }
    }

    /** 有人说话才短暂识别一次，完事释放、恢复音乐路由和待命。 */
    /** 唤醒词容错：识别常把「小欧」写成同音字，只认原字会喊了没反应。 */
    private val wakeVariants = listOf(
        "小欧", "小鸥", "小偶", "小哦", "小喔", "晓欧", "晓鸥",
        "小欧儿", "小欧欧", "小优", "小由")

    private fun isWakeWord(heard: String): Boolean {
        val clean = heard.replace(Regex("[\\s，。！？、,.!?]"), "")
        return wakeVariants.any { it in clean }
    }

    /** 连着唤醒词一起说（「小欧小欧打开抖音」）时去掉开头唤醒词，只留指令。 */
    private fun stripWakePrefix(heard: String): String {
        var text = heard.trim()
        var changed = true
        while (changed) {
            changed = false
            for (v in wakeVariants) {
                if (text.startsWith(v)) {
                    text = text.removePrefix(v)
                        .trimStart(' ', '，', '。', '！', '？', '、', ',', '.', '!', '?')
                    changed = true
                    break
                }
            }
        }
        return text.trim()
    }

    private fun heardCandidates(bundle: Bundle?): List<String> =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.filter { it.isNotBlank() } ?: emptyList()

    private fun heardText(bundle: Bundle?): String =
        heardCandidates(bundle).firstOrNull()?.trim().orEmpty()

    private fun anyWake(bundle: Bundle?): Boolean =
        heardCandidates(bundle).any { isWakeWord(it) }

    /** 待命通知上留一句上次听到什么：喊了没反应时能看出卡在哪，不靠猜。 */
    private fun updateStandbyNotice(text: String) {
        runCatching {
            val open = PendingIntent.getActivity(this, 0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val notice = NotificationCompat.Builder(this, "ap2_wake")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Aperio 待命")
                .setContentText(text)
                .setContentIntent(open).setOngoing(true).build()
            getSystemService(NotificationManager::class.java).notify(7, notice)
        }
    }

    private fun checkWakeWord() {
        if (!running) { checking = false; return }
        wokeThisCheck = false
        wakePanelShown = false
        speechBegan = false
        lastPartialHeard = ""
        checkRetried = false
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            checking = false
            updateStandbyNotice("本机没有语音识别服务，唤醒用不了")
            main.postDelayed({ startStandby() }, 5000L)
            return
        }
        startCheckRound()
        val gen = ++checkGen
        // 误触发多半没人说话：1.8 秒还没开始说话就收，不占着麦克风
        // 等系统长静默（提示音/麦克风图标一直挂着就是这个）
        main.postDelayed({
            if (checking && gen == checkGen && !wokeThisCheck &&
                !speechBegan && lastPartialHeard.isBlank()) {
                finishCheck(falseTrigger = true)
            }
        }, 1800L)
        // 识别卡住也释放，不长期占耳机
        main.postDelayed({
            if (checking && gen == checkGen && !wokeThisCheck) {
                if (isWakeWord(lastPartialHeard)) {
                    wokeThisCheck = true
                    finishCheck()
                    wakeUpFinal(lastPartialHeard)
                } else finishCheck(falseTrigger = true)
            }
        }, 5000L)
    }

    private fun startCheckRound() {
        // 复用识别器实例：每轮销毁重建要重新绑定识别服务，
        // 喊完唤醒词它还没就绪，听到的只有尾音/静默
        val sr = recognizer ?: try {
            SpeechRecognizer.createSpeechRecognizer(this)
                .also { recognizer = it }
        } catch (_: Exception) {
            finishCheck(); return
        }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val heard = heardText(results).ifEmpty { lastPartialHeard }
                if (wokeThisCheck) {
                    // 唤醒后同一轮继续听的指令听完了：交底部窗展开回答，
                    // 不再另起一轮识别（少一次提示音、少等一截）
                    if (!checking) return
                    finishCheck()
                    val cmd = stripWakePrefix(heard)
                    if (cmd.isNotBlank())
                        FloatingDotService.wakeCommandFinal(this@WakeService, cmd)
                    else FloatingDotService.startWakeListening(this@WakeService)
                    return
                }
                val hit = anyWake(results) || isWakeWord(heard)
                if (hit) wokeThisCheck = true
                finishCheck(falseTrigger = !hit)
                if (hit) wakeUpFinal(heard)
                else if (heard.isNotBlank())
                    updateStandbyNotice("听到「$heard」，不是唤醒词")
            }
            override fun onError(error: Int) {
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
                // 麦克风刚释放/识别忙这类是时序问题，立刻再听一轮，
                // 用户不用重喊；只重试一次，防连环报错占耳机
                val retryable = error == SpeechRecognizer.ERROR_AUDIO ||
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_CLIENT
                if (retryable && !checkRetried && running && checking) {
                    checkRetried = true
                    if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                        runCatching { recognizer?.destroy() }; recognizer = null
                    }
                    main.postDelayed({
                        if (running && checking && !wokeThisCheck) startCheckRound()
                    }, 250L)
                    return
                }
                finishCheck(falseTrigger = true)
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
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() { speechBegan = true }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {
                // 不等整句识别完：中途听到「小欧」立刻弹云朵窗，
                // 同一轮识别不掐断，接着听指令并实时刷文字进窗口
                val heard = heardText(partialResults)
                if (heard.isNotBlank()) {
                    lastPartialHeard = heard
                    speechBegan = true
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
        }.onFailure { finishCheck() }
    }

    private fun wakePrepare() {
        lastWakeAt = System.currentTimeMillis()
        falseStreak = 0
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
                val heardCmd = stripWakePrefix(lastPartialHeard)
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
        val cmd = stripWakePrefix(heard)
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
        Intent(this, MainActivity::class.java)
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

    /** 全屏通知：锁屏/后台拉不起界面时，系统靠它把界面顶到前面。 */
    private fun postWakeNotification(cmd: String = "") {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(
                "ap2_wake_call", "Aperio 唤醒界面",
                NotificationManager.IMPORTANCE_HIGH).apply {
                description = "喊「小欧小欧」后弹出 Aperio"
            })
            val notice = NotificationCompat.Builder(this, "ap2_wake_call")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("小欧在听…")
                .setContentText(if (cmd.isNotBlank())
                    "听到了「" + cmd.take(30) + "」，点开发送"
                    else "说吧，听完自动发")
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(wakeIntent(cmd))
                .setFullScreenIntent(wakeIntent(cmd), true)
                .setAutoCancel(true)
                .setTimeoutAfter(15000L)
                .build()
            nm.notify(71, notice)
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
                    startActivity(Intent(this@WakeService, MainActivity::class.java)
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

    private fun finishCheck(falseTrigger: Boolean = false) {
        if (!checking) return
        checking = false
        wakePanelShown = false
        checkGen++
        // 取消后销毁：复用已取消的识别器下一轮常报忙/客户端错，
        // 喊了没反应；下一个在待命开始时预建（ensureRecognizer）
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        keepMusicRoute()
        if (falseTrigger) {
            val now = System.currentTimeMillis()
            falseStreak = if (now - lastFalseAt < 20000L) falseStreak + 1 else 1
            lastFalseAt = now
            penaltyFactor = minOf(2.25, 1.45 + falseStreak * 0.25)
            penaltyUntil = now + 3500L
        }
        // 唤醒成功时 startStandby 会自己等抑制期过（云朵窗听完）再恢复
        if (running) main.postDelayed({ startStandby() }, 250L)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        hideWakeCard()
        running = false
        checking = false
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
