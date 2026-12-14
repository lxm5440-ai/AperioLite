package com.xlm.aperiolite.voice
import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale
/** 流式按句播报：边回复边读，停止立即停并清队列。 */
class SentenceSpeaker(ctx: Context) {
    private var tts: TextToSpeech? = null
    private var buf = ""
    @Volatile private var ready = false
    init {
        tts = TextToSpeech(ctx) {
            if (it == TextToSpeech.SUCCESS) {
                tts?.language = Locale.CHINA
                ready = true
            }
        }
    }
    fun feed(chunk: String) {
        buf += chunk
        while (true) {
            val i = buf.indexOfFirst { it in "。！？\n" }
            if (i < 0) break
            val s = buf.substring(0, i + 1).trim()
            buf = buf.substring(i + 1)
            if (s.isNotEmpty() && ready) {
                tts?.speak(s, TextToSpeech.QUEUE_ADD, null, s.hashCode().toString())
            }
        }
    }
    /** 回复结束把残句读完。 */
    fun flush() {
        val s = buf.trim()
        buf = ""
        if (s.isNotEmpty() && ready) tts?.speak(s, TextToSpeech.QUEUE_ADD, null, "flush")
    }
    fun stop() { tts?.stop(); buf = "" }
    fun shutdown() { stop(); tts?.shutdown(); tts = null; ready = false }
}
