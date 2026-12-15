package com.xlm.aperiolite.voice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import com.xlm.aperiolite.ui.MainActivity

/** 唤醒「小欧小欧」：前台服务循环听，听到拉起 AP2。用户在设置里自己开/关。 */
class WakeService : Service() {
    companion object { @Volatile var running = false }
    private var recognizer: SpeechRecognizer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(
            "ap2_wake", "AP2 唤醒", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notice = NotificationCompat.Builder(this, "ap2_wake")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("AP2 待命")
            .setContentText("说「小欧小欧」唤醒")
            .setContentIntent(open).setOngoing(true).build()
        startForeground(7, notice)
        Companion.running = true
        listen()
        return START_STICKY
    }

    private fun listen() {
        if (!Companion.running) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { stopSelf(); return }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val heard = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.joinToString(" ").orEmpty()
                    if ("小欧" in heard) {
                        startActivity(Intent(this@WakeService, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    listen()
                }
                override fun onError(error: Int) {
                    if (Companion.running) {
                        android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed({ listen() }, 1500L)
                    }
                }
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            })
        }
    }

    override fun onDestroy() {
        Companion.running = false
        recognizer?.destroy(); recognizer = null
        super.onDestroy()
    }
}
