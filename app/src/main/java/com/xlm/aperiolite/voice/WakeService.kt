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
    companion object { @Volatile var running = false }

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var checking = false
    @Volatile private var checkGen = 0
    @Volatile private var wokeThisCheck = false
    private var wakeCard: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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

    private fun startStandby() {
        if (!running || checking || thread?.isAlive == true) return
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
            try {
                rec.startRecording()
                val buf = ShortArray(1600) // 100ms
                var loudFrames = 0
                var noiseFloor = 300.0
                while (running && !checking) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) break
                    var sum = 0.0
                    for (i in 0 until n) sum += buf[i].toDouble() * buf[i]
                    val rms = sqrt(sum / n)
                    // 环境噪声自适应：歌声/环境声慢慢抬高门限，人声突发才触发
                    if (rms < noiseFloor * 2) {
                        noiseFloor = noiseFloor * 0.95 + rms * 0.05
                    }
                    val threshold = maxOf(900.0, noiseFloor * 3.5)
                    if (rms > threshold) {
                        if (++loudFrames >= 2) {
                            checking = true
                            main.post { checkWakeWord() }
                            break
                        }
                    } else loudFrames = 0
                }
            } catch (_: Exception) {
            } finally {
                runCatching { rec.stop() }
                runCatching { rec.release() }
                if (record === rec) record = null
            }
        }.apply { isDaemon = true; start() }
    }

    /** 有人说话才短暂识别一次，完事释放、恢复音乐路由和待命。 */
    private fun checkWakeWord() {
        if (!running) { checking = false; return }
        wokeThisCheck = false
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            checking = false
            main.postDelayed({ startStandby() }, 5000L)
            return
        }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val heard = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.joinToString(" ").orEmpty()
                    val hit = "小欧" in heard
                    finishCheck()
                    if (hit) wakeUp()
                }
                override fun onError(error: Int) { finishCheck() }
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {
                    // 不等整句识别完：中途听到「小欧」立刻弹画面，
                    // 免得只有识别提示音、半天没画面
                    val heard = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.joinToString(" ").orEmpty()
                    if ("小欧" in heard && !wokeThisCheck) {
                        wokeThisCheck = true
                        finishCheck()
                        wakeUp()
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            })
        }
        // 识别卡住也释放，不长期占耳机
        val gen = ++checkGen
        main.postDelayed({ if (checking && gen == checkGen) finishCheck() }, 6000L)
    }

    /** 锁屏唤醒：亮屏 + 先弹悬浮唤醒卡（保证有画面），再拉起主界面听一句。
     *  后台服务直接 startActivity 在新系统上常被拦（只有响动没画面就是这个），
     *  所以三路一起上：悬浮卡（有悬浮窗权限时必显）+ 全屏通知 + 拉起界面。
     *  有锁屏密码时系统仍要解锁，这是系统规则，不绕过。 */
    private fun wakeUp() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            @Suppress("DEPRECATION")
            pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP, "aperio:wake")
                .acquire(10000L)
        }
        showWakeCard()
        postWakeNotification()
        runCatching {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_WAKE_LISTEN, true))
        }
    }

    private fun wakeIntent(): PendingIntent = PendingIntent.getActivity(
        this, 71,
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_WAKE_LISTEN, true),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** 全屏通知：锁屏/后台拉不起界面时，系统靠它把界面顶到前面。 */
    private fun postWakeNotification() {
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
                .setContentText("说吧，听完自动发")
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(wakeIntent())
                .setFullScreenIntent(wakeIntent(), true)
                .setAutoCancel(true)
                .setTimeoutAfter(15000L)
                .build()
            nm.notify(71, notice)
        }
    }

    /** 悬浮唤醒卡：云朵流光玻璃小胶囊，贴顶部居中，不抢焦点，
     *  点它进主界面；8 秒自动消失。没悬浮窗权限就跳过（靠全屏通知）。 */
    private fun showWakeCard() {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) return
        hideWakeCard()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val card = TextView(this).apply {
            text = "☁  小欧在听…说吧"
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
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(56)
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

    private fun finishCheck() {
        if (!checking) return
        checking = false
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        keepMusicRoute()
        if (running) main.postDelayed({ startStandby() }, 800L)
    }

    override fun onDestroy() {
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
