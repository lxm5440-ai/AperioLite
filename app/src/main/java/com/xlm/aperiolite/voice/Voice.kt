package com.xlm.aperiolite.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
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
    private val appCtx = ctx.applicationContext
    private var tts: TextToSpeech? = null
    @Volatile private var ttsStarted = false
    private var buf = ""
    // 播报引擎还没就绪时先排队，别把开头几句吞掉；封顶防无限堆
    private val pending = mutableListOf<String>()
    @Volatile private var ready = false
    @Volatile private var failed = false
    @Volatile private var closed = false
    private val utteranceSeq = AtomicInteger(0)
    // 还没念完的句子编号：通话靠它判断真念完了再开听，
    // 不再按字数猜时长（猜短了录进自己的声音，猜长了像停了）
    private val speakingIds = mutableSetOf<String>()

    fun isSpeaking(): Boolean = synchronized(speakingIds) {
        speakingIds.isNotEmpty()
    } || synchronized(pending) { pending.isNotEmpty() }

    // 引擎懒初始化：打开应用不绑定 TTS（启动少一截等待），
    // 第一次真要播报/查状态时才建；stop() 不触发初始化。
    private fun ensureTts() {
        if (ttsStarted || closed) return
        synchronized(this) {
            if (ttsStarted || closed) return
            ttsStarted = true
        }
        tts = TextToSpeech(appCtx) { status ->
            if (!closed && status == TextToSpeech.SUCCESS) {
                val lang = try {
                    tts?.setLanguage(Locale.CHINA)
                } catch (_: Exception) { TextToSpeech.LANG_NOT_SUPPORTED }
                // 本机没有中文语音包就不假装能读，界面只看文字
                ready = lang != TextToSpeech.LANG_MISSING_DATA &&
                    lang != TextToSpeech.LANG_NOT_SUPPORTED && lang != null
                if (ready) {
                    tts?.setOnUtteranceProgressListener(
                        object : android.speech.tts.UtteranceProgressListener() {
                            override fun onStart(id: String?) {}
                            override fun onDone(id: String?) {
                                synchronized(speakingIds) {
                                    speakingIds.remove(id)
                                }
                            }
                            @Deprecated("旧回调")
                            override fun onError(id: String?) {
                                synchronized(speakingIds) {
                                    speakingIds.remove(id)
                                }
                            }
                            override fun onError(id: String?, code: Int) {
                                synchronized(speakingIds) {
                                    speakingIds.remove(id)
                                }
                            }
                        })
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
    fun statusText(): String { ensureTts(); return when {
        closed -> "语音播报已关闭"
        failed -> "本机语音播报不可用（缺中文语音包或引擎失败），只看文字"
        ready -> "语音播报可用"
        else -> "语音播报准备中"
    } }

    private fun speakNow(s: String) {
        // 每句给唯一编号，重复句子也不会互相顶掉
        val id = "ap2-" + utteranceSeq.incrementAndGet()
        synchronized(speakingIds) { speakingIds += id }
        try {
            val engine = tts
            if (engine == null || closed) {
                synchronized(speakingIds) { speakingIds.remove(id) }; return
            }
            val r = engine.speak(s, TextToSpeech.QUEUE_ADD, null, id)
            // 引擎死掉不回 onDone 时看门狗回收，通话不会永久不开听
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                synchronized(speakingIds) { speakingIds.remove(id) }
            }, (s.length * 350L + 30_000L).coerceAtMost(180_000L))
            if (r == TextToSpeech.ERROR) {
                synchronized(speakingIds) { speakingIds.remove(id) }
            }
        } catch (_: Exception) {
            synchronized(speakingIds) { speakingIds.remove(id) }
        }
    }

    private fun speak(s: String) {
        ensureTts()
        val clean = cleanForSpeech(s)
        if (clean.isEmpty() || closed || failed) return
        if (ready) speakNow(clean)
        else synchronized(pending) { if (pending.size < 20) pending += clean }
    }

    /** 念之前洗一遍：链接念成「链接」，标记符号不念，多余空白压掉。 */
    private fun cleanForSpeech(s: String): String = s
        // 生成结果的相册 URI 标记不念出来
        .replace(Regex("\\[生成(图片|视频)：[^\\]]+\\]"), "")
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
        synchronized(speakingIds) { speakingIds.clear() }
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
 * 语音输入可用性：走系统语音识别服务（不走 API、不下本地数据），
 * 但不再拉起系统识别界面（大白框），听写走下面的 InAppRecognizer，
 * 界面只用小胶囊浮层显示识别文字。
 */
object VoiceInput {
    fun available(ctx: Context): Boolean = try {
        SpeechRecognizer.isRecognitionAvailable(ctx)
    } catch (_: Exception) { false }

    fun unavailableText(): String =
        "本机没有可用的语音识别服务（系统语音组件缺失或被禁用），先打字吧"
}

/**
 * 应用内语音识别：直接用 SpeechRecognizer（系统识别服务）听，
 * 不拉起系统识别界面（那个 Google 大白框），识别过程只回文字给
 * 界面层，界面自己用小胶囊浮层显示。必须在主线程创建和调用。
 * - onPartial：边说边出的临时文字，实时显示用；
 * - onFinal：一句说完的最终文字；
 * - onError：中文原因（没听清/没权限/识别忙等），不抛英文码。
 * 取消/重开后旧一轮的迟到回调按代次丢弃，不会串话。
 */
class InAppRecognizer(
    private val ctx: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onError: (String) -> Unit,
    // 通话静默计时用：真听到声音/开始说话就回调（节流），
    // 长时间没声音才自动挂断，不靠识别报错次数猜。
    private val onSound: () -> Unit = {}
) {
    private var recognizer: SpeechRecognizer? = null
    private var gen = 0
    private var lastPartial = ""
    private var lastSoundAt = 0L
    @Volatile var listening = false
        private set

    /**
     * 开始听一句。识别器实例复用（每轮销毁重建是点麦克风后迟迟没反应的
     * 主要等待）；上一轮还没结束先 cancel 作废，迟到回调按代次丢弃。
     * 只有 destroy()/识别忙报错才真销毁，下轮重建。
     */
    fun start() {
        val myGen = ++gen
        lastPartial = ""
        // 上一轮还在听就销毁重建（cancel 后立刻复用个别机型报识别忙）；
        // 上一轮正常结束/已取消的实例直接复用，省重建等待
        if (listening) destroyRecognizer()
        val sr = recognizer ?: try {
            SpeechRecognizer.createSpeechRecognizer(ctx)
                .also { recognizer = it }
        } catch (_: Exception) {
            onError(VoiceInput.unavailableText()); return
        }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {
                if (myGen == gen) noteSound()
            }
            override fun onRmsChanged(rmsdB: Float) {
                // RMS 各引擎标尺不一，只把明显有声当活动；
                // 临时文字回调还会再兜底刷新静默计时。
                if (myGen == gen && rmsdB > 4f) noteSound()
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {
                if (myGen != gen) return
                val text = bestText(partialResults)
                // 临时文字没变不重复回调，免得界面无谓重组
                if (text.isNotEmpty() && text != lastPartial) {
                    lastPartial = text
                    onPartial(text)
                }
            }
            override fun onResults(results: Bundle?) {
                if (myGen != gen) return
                listening = false
                // 最终结果为空但临时文字已有，就用临时文字，不白说
                val text = bestText(results).ifEmpty { lastPartial }
                if (text.isEmpty()) onError("没听清，再说一次")
                else onFinal(text)
            }
            override fun onError(error: Int) {
                if (myGen != gen) return
                listening = false
                // 识别忙说明实例状态卡住，销毁重建，下一轮不带着病复用
                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                    destroyRecognizer()
                }
                // 有些机型说完报没匹配/被打断，但临时文字已经有了，
                // 直接当结果交回，不让用户重说一遍
                if (lastPartial.isNotEmpty() && error in setOf(
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                        SpeechRecognizer.ERROR_CLIENT)) {
                    onFinal(lastPartial)
                } else onError(errorText(error))
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        listening = true
        try {
            sr.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    // 说完停顿约0.9秒就收尾出结果，不等系统默认的长静默；
                    // 个别引擎不认这几个参数会自动忽略，不影响识别
                    putExtra(
                        RecognizerIntent
                            .EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                        900L)
                    putExtra(
                        RecognizerIntent
                            .EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                        600L)
                    putExtra(
                        RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName
                    )
                }
            )
        } catch (_: Exception) {
            listening = false
            if (myGen == gen) onError(VoiceInput.unavailableText())
        }
    }

    private fun noteSound() {
        val now = System.currentTimeMillis()
        if (now - lastSoundAt < 1000L) return
        lastSoundAt = now
        runCatching { onSound() }
    }

    /** 说完了：停听并把最终结果交回来（走 onFinal/onError）。 */
    fun finish() {
        if (!listening) return
        val myGen = gen
        try { recognizer?.stopListening() } catch (_: Exception) { }
        // 个别机型停听后不回结果：超时用临时文字收尾，不卡在听状态
        android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed({
                if (myGen == gen && listening) {
                    listening = false
                    runCatching { recognizer?.cancel() }
                    if (lastPartial.isNotEmpty()) onFinal(lastPartial)
                    else onError("没听清，再说一次")
                }
            }, 1800L)
    }

    /** 取消这一轮：不交结果，迟到回调一律丢弃；实例留着下轮复用。 */
    fun cancel() {
        gen++
        listening = false
        try { recognizer?.cancel() } catch (_: Exception) { }
    }

    fun destroy() {
        gen++
        listening = false
        destroyRecognizer()
    }

    private fun destroyRecognizer() {
        try { recognizer?.destroy() } catch (_: Exception) { }
        recognizer = null
    }

    /** 有置信度分数选最高的，没有就取第一条非空，和 VoiceInput 一致。 */
    private fun bestText(bundle: Bundle?): String {
        val results = bundle
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?: return ""
        val scores = bundle
            .getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
        if (scores != null && scores.isNotEmpty()) {
            var bestIdx = -1
            var bestScore = -1f
            results.forEachIndexed { i, raw ->
                if (raw.isNotBlank() && i < scores.size &&
                    scores[i] > bestScore) {
                    bestScore = scores[i]; bestIdx = i
                }
            }
            if (bestIdx >= 0) return results[bestIdx].trim()
        }
        return results.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }

    private fun errorText(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH,
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没听清，再说一次"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "没给麦克风权限，语音用不了，去设置→权限引导开启"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            "语音识别正忙，等一下再说"
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "语音识别要联网，这会儿连不上，先打字吧"
        SpeechRecognizer.ERROR_AUDIO -> "麦克风没声音，检查一下再说"
        SpeechRecognizer.ERROR_CLIENT -> "语音识别被打断了，再说一次"
        else -> "语音识别没成功，再说一次"
    }
}
