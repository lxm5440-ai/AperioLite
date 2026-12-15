package com.xlm.aperiolite.voice

import android.content.Context
import android.content.Intent
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import com.xlm.aperiolite.core.Stop
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * 流式按句播报：边回复边读，停止立即停并清队列。
 * - 停后残句不读：feed/flush 先查全局停止开关，用户点停止后
 *   在飞的流式片段喂进来也不会再开口；新任务开始时界面层
 *   已 Stop.reset()，播报自动恢复，不用额外接线。
 * - 引擎没就绪先排队（封顶），就绪后按序读；引擎失败/无中文
 *   语音包就明说不可用并清队列，不假装能读、不无限堆积。
 * - 没标点的长句按长度切段，单句超 TTS 上限会被系统整句丢弃，
 *   切开才能读完；Markdown（标记语法）符号和链接不念出来。
 */
class SentenceSpeaker(ctx: Context) {
    private var tts: TextToSpeech? = null
    private var buf = ""
    // 播报引擎还没就绪时先排队，别把开头几句吞掉；封顶防无限堆
    private val pending = mutableListOf<String>()
    @Volatile private var ready = false
    @Volatile private var failed = false
    @Volatile private var closed = false
    private val utteranceSeq = AtomicInteger(0)

    init {
        tts = TextToSpeech(ctx) { status ->
            if (!closed && status == TextToSpeech.SUCCESS) {
                val lang = try {
                    tts?.setLanguage(Locale.CHINA)
                } catch (_: Exception) { TextToSpeech.LANG_NOT_SUPPORTED }
                // 本机没有中文语音包就不假装能读，界面只看文字
                ready = lang != TextToSpeech.LANG_MISSING_DATA &&
                    lang != TextToSpeech.LANG_NOT_SUPPORTED && lang != null
                if (ready) {
                    synchronized(pending) {
                        pending.forEach { s -> speakNow(s) }
                        pending.clear()
                    }
                } else {
                    failed = true
                    synchronized(pending) { pending.clear() }
                }
            } else if (!closed) {
                failed = true
                synchronized(pending) { pending.clear() }
            }
        }
    }

    /** 界面层可据此明说播报状态，不让用户对着哑巴开关猜。 */
    fun isReady(): Boolean = ready && !closed
    fun isFailed(): Boolean = failed || closed
    fun statusText(): String = when {
        closed -> "语音播报已关闭"
        failed -> "本机语音播报不可用（缺中文语音包或引擎失败），只看文字"
        ready -> "语音播报可用"
        else -> "语音播报准备中"
    }

    private fun speakNow(s: String) {
        // 每句给唯一编号，重复句子也不会互相顶掉
        try {
            tts?.speak(
                s, TextToSpeech.QUEUE_ADD, null,
                "ap2-" + utteranceSeq.incrementAndGet()
            )
        } catch (_: Exception) { }
    }

    private fun speak(s: String) {
        val clean = cleanForSpeech(s)
        if (clean.isEmpty() || closed || failed) return
        if (ready) speakNow(clean)
        else synchronized(pending) { if (pending.size < 20) pending += clean }
    }

    /** 念之前洗一遍：链接念成「链接」，标记符号不念，多余空白压掉。 */
    private fun cleanForSpeech(s: String): String = s
        .replace(Regex("\\[([^\\]]+)\\]\\([^)]*\\)"), "$1")
        .replace(Regex("https?://\\S+"), "链接")
        .replace(Regex("[*#`~]"), "")
        .replace(Regex("\\s+"), " ")
        .trim()

    fun feed(chunk: String) {
        if (closed || failed || Stop.stopped) return
        buf += chunk
        while (true) {
            val i = buf.indexOfFirst { it in "。！？；…\n" }
            if (i >= 0 && i < MAX_SENTENCE) {
                val s = buf.substring(0, i + 1).trim()
                buf = buf.substring(i + 1)
                if (s.isNotEmpty()) speak(s)
                continue
            }
            // 一直没句号又太长：在逗号/空格处切一刀先读，别整段被系统丢弃
            if (buf.length > MAX_SENTENCE) {
                val window = buf.substring(0, MAX_SENTENCE)
                var cut = window.lastIndexOfAny(charArrayOf('，', '、', '：', ' '))
                if (cut < MAX_SENTENCE / 3) cut = MAX_SENTENCE - 1
                val s = buf.substring(0, cut + 1).trim()
                buf = buf.substring(cut + 1)
                if (s.isNotEmpty()) speak(s)
                continue
            }
            break
        }
    }

    /** 回复结束把残句读完；已停止/已关闭就不读残句。 */
    fun flush() {
        val s = buf.trim()
        buf = ""
        if (s.isNotEmpty() && !closed && !Stop.stopped) speak(s)
    }

    fun stop() {
        try { tts?.stop() } catch (_: Exception) { }
        buf = ""
        synchronized(pending) { pending.clear() }
    }

    fun shutdown() {
        closed = true
        stop()
        try { tts?.shutdown() } catch (_: Exception) { }
        tts = null
        ready = false
    }

    private companion object { const val MAX_SENTENCE = 160 }
}

/**
 * 语音输入：走系统语音识别（不走 API、不下本地数据），
 * 说完把文字填回输入框，用户确认再发，不直接执行。
 */
object VoiceInput {
    fun available(ctx: Context): Boolean = try {
        SpeechRecognizer.isRecognitionAvailable(ctx)
    } catch (_: Exception) { false }

    fun intent(): Intent = buildIntent(null)

    /** 带调用方包名的版本，系统识别服务兼容性更好，界面层可换用。 */
    fun intent(ctx: Context): Intent = buildIntent(ctx.packageName)

    private fun buildIntent(callingPackage: String?): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "说一句话，Aperio 听着")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            if (!callingPackage.isNullOrBlank()) {
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, callingPackage)
            }
        }

    /**
     * 取识别结果：有置信度（可信程度）分数时选最高的那条，
     * 不盲取第一条；没有分数才取第一条非空。
     */
    fun parseResult(data: Intent?): String? {
        val results = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?: return null
        val candidates = results.map { it.trim() }.filter { it.isNotEmpty() }
        if (candidates.isEmpty()) return null
        val scores = data.getFloatArrayExtra(RecognizerIntent.EXTRA_CONFIDENCE_SCORES)
        if (scores != null && scores.isNotEmpty()) {
            var bestIdx = -1
            var bestScore = -1f
            results.forEachIndexed { i, raw ->
                if (raw.isNotBlank() && i < scores.size && scores[i] > bestScore) {
                    bestScore = scores[i]; bestIdx = i
                }
            }
            if (bestIdx >= 0) return results[bestIdx].trim()
        }
        return candidates.first()
    }

    fun unavailableText(): String =
        "本机没有可用的语音识别服务（系统语音组件缺失或被禁用），先打字吧"
}
