package com.xlm.aperiolite.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.media.MediaPlayer
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.ServiceGuard
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.CustomVoiceProfile
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexVoice1 by lazy { Regex("\\[生成(图片|视频)：[^\\]]+\\]") }
private val cachedRegexVoice2 by lazy { Regex("\\[([^\\]]+)\\]\\([^)]*\\)") }
private val cachedRegexVoice3 by lazy { Regex("https?://\\S+") }
private val cachedRegexVoice4 by lazy { Regex("[*#`~]") }
private val cachedRegexVoice5 by lazy { Regex("\\s+") }

/**
 * 语音关键失败的低频结构化日志节流：同一事件+错误码+引擎
 * 1 分钟最多记一条，识别连环报错时不刷爆日志。只记事件名/
 * 错误码/引擎包名这类结构化字段，绝不记识别或播报正文。
 */
class VoiceLogThrottle(private val intervalMs: Long = 60_000L) {
    private val lastAt = mutableMapOf<String, Long>()

    @Synchronized
    fun shouldLog(key: String, now: Long): Boolean {
        val last = lastAt[key]
        if (last != null && now - last in 0 until intervalMs)
            return false
        lastAt[key] = now
        return true
    }
}

private val voiceLogThrottle = VoiceLogThrottle()

/**
 * 播报声音设置（纯逻辑，单测覆盖）：默认语速比系统默认
 * 快一截（用户真机反馈说话慢），没调过的人直接受益；
 * 调过的人保留自己的值。语速/音调/音量都夹在听得清的
 * 范围里，坏值（NaN/无穷）回默认，不把引擎调哑。
 */
object TtsVoiceSettings {
    const val DEFAULT_RATE = 1.15f
    const val DEFAULT_PITCH = 1.0f
    const val DEFAULT_VOLUME = 1.0f
    const val MIN_RATE = 0.7f
    const val MAX_RATE = 1.8f
    const val MIN_PITCH = 0.7f
    const val MAX_PITCH = 1.4f
    const val MIN_VOLUME = 0.2f
    const val MAX_VOLUME = 1.0f

    fun rate(v: Float): Float =
        if (v.isNaN() || v.isInfinite()) DEFAULT_RATE
        else v.coerceIn(MIN_RATE, MAX_RATE)

    fun pitch(v: Float): Float =
        if (v.isNaN() || v.isInfinite()) DEFAULT_PITCH
        else v.coerceIn(MIN_PITCH, MAX_PITCH)

    fun volume(v: Float): Float =
        if (v.isNaN() || v.isInfinite()) DEFAULT_VOLUME
        else v.coerceIn(MIN_VOLUME, MAX_VOLUME)
}

/** 可选声音的一项：name 是引擎内部名（落盘用），
 *  label 是给人看的（语言+本地/联网）。 */
data class TtsVoiceOption(
    val name: String,
    val label: String,
    val network: Boolean
)

/** detail 只许放 reason=/retry= 这类结构化短字段，不放正文。 */
private fun voiceFailureLog(
    event: String, code: Int?, enginePkg: String?,
    detail: String = ""
) {
    val key = event + "|" + (code ?: "-") + "|" + (enginePkg ?: "-")
    if (!voiceLogThrottle.shouldLog(key, System.currentTimeMillis()))
        return
    AppLog.log("语音", "event=" + event + " code=" + (code ?: "-") +
        " engine=" + (enginePkg ?: "-") +
        if (detail.isEmpty()) "" else " " + detail)
}

/**
 * 流式文本按句切分（纯逻辑，单测覆盖）：有句末标点按句切，
 * 一直没标点又太长就在逗号/空格处切段，余下残句留给下个片段。
 * 返回（切出的整句，剩余残句）。
 */
object SentenceChunker {
    fun drain(buf: String, maxSentence: Int): Pair<List<String>, String> {
        var rest = buf
        val out = mutableListOf<String>()
        while (true) {
            val i = rest.indexOfFirst { it in "。！？；…\n" }
            if (i >= 0 && i < maxSentence) {
                val s = rest.substring(0, i + 1).trim()
                rest = rest.substring(i + 1)
                if (s.isNotEmpty()) out += s
                continue
            }
            // 一直没句号又太长：在逗号/空格处切一刀先读，
            // 别整段被系统丢弃
            if (rest.length > maxSentence) {
                val window = rest.substring(0, maxSentence)
                var cut = window.lastIndexOfAny(
                    charArrayOf('，', '、', '：', ' '))
                if (cut < maxSentence / 3) cut = maxSentence - 1
                val s = rest.substring(0, cut + 1).trim()
                rest = rest.substring(cut + 1)
                if (s.isNotEmpty()) out += s
                continue
            }
            break
        }
        return out to rest
    }
}

/** 聆听静音闸纯逻辑：置位后 30 秒内丢弃喂入，超时自动
 *  恢复（主人忘解除不哑到底）；没置位永不静音。 */
internal object SpeakerMuteLogic {
    const val MAX_MUTE_MS = 30_000L
    fun isMuted(mutedSince: Long, now: Long): Boolean =
        mutedSince > 0L && now - mutedSince < MAX_MUTE_MS
}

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
    // 状态锁：buf/ttsStarted/initRetries 的检查与修改都在它里面
    // 一步完成（feed/flush/stop/初始化失败/关闭共用同一把），
    // 锁内只做状态读写和快照，TTS/回调一律锁外执行防死锁
    private val stateLock = Any()
    private val decisionSpeechFilter = com.xlm.aperiolite.core.AssistantDecision.SpeechFilter()
    @Volatile private var tts: TextToSpeech? = null
    private var ttsStarted = false // stateLock 保护
    private var buf = "" // stateLock 保护
    // 播报引擎还没就绪时先排队，别把开头几句吞掉；封顶防无限堆，
    // 超上限/失败丢弃的句数明说（statusText），不静默吞句
    private val pending = mutableListOf<String>()
    // 多线程同时丢句时计数不丢更新
    private val droppedPending = AtomicInteger(0)
    @Volatile private var ready = false
    @Volatile private var failed = false
    @Volatile private var closed = false
    private var initRetries = 0 // stateLock 保护，检查+自增同锁
    private val utteranceSeq = AtomicInteger(0)
    private val mainHandler = Handler(Looper.getMainLooper())
    // 还没念完的句子：id -> (原文, 已重试次数, 是否已开始播放)。
    // 通话靠它判断真念完了再开听。看门狗从 onStart（真开始
    // 播放）起算，不从入队起算——排队靠后的句子以前入队就
    // 倒计时，还没轮到念就被清掉，通话提前开听录进自己声音。
    // 没开始的只给队首一个启动看门狗。
    private data class Utterance(
        val text: String, var retries: Int = 0,
        var started: Boolean = false,
        // 入队时的停止代次：stop() 后迟到的失败回调靠它识别，
        // 不把用户已停掉的句子重试念回来
        val gen: Int = 0
    )
    private val speaking = linkedMapOf<String, Utterance>()
    // 用户自加在线声音：串行队列逐句合成播放，保序；
    // 没选自定义声音时完全不走这里，系统声兜底不变
    private val onlineExec = AppExecutors.newSerial("ap2-voice-online")
    private val onlinePending = AtomicInteger(0)
    @Volatile private var onlinePlayer: MediaPlayer? = null
    @Volatile private var onlineLatch:
        java.util.concurrent.CountDownLatch? = null
    @Volatile private var lastCustomProblem: String = ""
    private val watchdogs = mutableMapOf<String, Runnable>()
    private val speakGen = AtomicInteger(0)
    // 聆听期间静音闸：用户插话/点麦克风开始听时置位，生成中
    // 迟到的流式片喂进来也不开口，不把自己的朗读录进识别器、
    // 不在打断停播后又被下一片喂回来接着念。主人转回播报
    // 前显式解除；忘了解除最多静音 30 秒自动恢复，不哑到底
    @Volatile private var mutedSince = 0L

    fun setMuted(muted: Boolean) {
        mutedSince = if (muted) System.currentTimeMillis() else 0L
    }

    private fun mutedNow(): Boolean =
        SpeakerMuteLogic.isMuted(mutedSince,
            System.currentTimeMillis())

    // 与 core 停止代次打通：任何入口点停止（主界面/通话/唤醒窗）
    // 都立刻停播报清队列，不靠各调用方记得再调一次 stop()；
    // feed/flush 的 Stop.stopped 检查管停后残句不读，这条管
    // 正在念的和已排队的。shutdown 时注销，不留监听泄漏
    private val unlistenStop = Stop.addListener { stop() }

    init {
        // 通话打断监听靠注册表找到当前播报器，命中真人声停播转听
        CallBargeIn.registerSpeaker(this)
    }

    fun isSpeaking(): Boolean = synchronized(speaking) {
        speaking.isNotEmpty()
    } || synchronized(pending) { pending.isNotEmpty() } ||
        onlinePending.get() > 0

    // 引擎懒初始化：打开应用不绑定 TTS（启动少一截等待），
    // 第一次真要播报/查状态时才建；stop() 不触发初始化。
    // 初始化失败自动重试（最多 2 次），重试期间 pending 保留；
    // 耗尽才明说不可用并清队列（丢句数计入明说）。
    private fun ensureTts() {
        synchronized(stateLock) {
            if (ttsStarted || closed || failed) return
            ttsStarted = true
        }
        val engine = try {
            TextToSpeech(appCtx) { status ->
                ServiceGuard.guardUnit("Voice") { onTtsInit(status) }
            }
        } catch (_: Exception) {
            voiceFailureLog("tts_create_failed", null, null)
            onInitFailed("create", -1)
            return
        }
        // 构造期间被 shutdown() 关闭：新引擎没人接管，
        // 锁内判定、锁外关掉，不留绑定泄漏
        val discard = synchronized(stateLock) {
            if (closed) true else { tts = engine; false }
        }
        if (discard) runCatching { engine.shutdown() }.onFailure { AppLog.swallowed("Voice", it) }
    }

    private fun onTtsInit(status: Int) {
        if (closed) return
        if (status != TextToSpeech.SUCCESS) {
            onInitFailed("init_status", status)
            return
        }
        val engine = tts
        if (engine == null) {
            onInitFailed("init_no_engine", status)
            return
        }
        val lang = try {
            engine.setLanguage(Locale.CHINA)
        } catch (_: Exception) { TextToSpeech.LANG_NOT_SUPPORTED }
        // 朗读语速/音调/声音：初始化先套一次，每句开念前
        // 还会现读再套（applyVoiceSettings），设置页/工具
        // 改完下一句就生效，不用重启应用等引擎重建
        applyVoiceSettings(engine)
        // 本机没有中文语音包就不假装能读，界面只看文字
        if (lang == TextToSpeech.LANG_MISSING_DATA ||
            lang == TextToSpeech.LANG_NOT_SUPPORTED) {
            onInitFailed("lang", lang)
            return
        }
        synchronized(stateLock) {
            if (closed) return
            failed = false
            initRetries = 0
        }
        engine.setOnUtteranceProgressListener(
            object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(id: String?) {
                    ServiceGuard.guardUnit("Voice") { onStartInner(id) }
                }
                private fun onStartInner(id: String?) {
                    if (id == null) return
                    val startedText = synchronized(speaking) {
                        speaking[id]?.started = true
                        speaking[id]?.text.orEmpty()
                    }
                    val len = startedText.length
                    // 真开始念才记进播报磁带（回声过滤/重念用）：
                    // 排队没轮到的不算已念，用户抢话说中它不误杀
                    if (len > 0) SpokenTape.noteStarted(
                        startedText, System.currentTimeMillis())
                    // 真开始播放才起看门狗（按句长给足），
                    // 引擎死掉不回 onDone 时回收，
                    // 通话不会永久不开听
                    if (len > 0) armWatchdog(id,
                        (len * 350L + 20_000L)
                            .coerceAtMost(180_000L))
                }
                override fun onDone(id: String?) {
                    ServiceGuard.guardUnit("Voice") {
                        finishUtterance(id, retry = false)
                    }
                }
                @Deprecated("旧回调")
                override fun onError(id: String?) {
                    ServiceGuard.guardUnit("Voice") {
                        finishUtterance(id, retry = true)
                    }
                }
                override fun onError(id: String?, code: Int) {
                    ServiceGuard.guardUnit("Voice") {
                        finishUtterance(id, retry = true, code = code)
                    }
                }
            })
        // ready 在 pending 锁内与排空快照一起置：speak() 的
        // 「直读还是排队」判定也在同一把锁里，不会出现句子
        // 排进已排空的队列再没人读；真正开读在锁外
        val queued = synchronized(pending) {
            val q = pending.toList()
            pending.clear()
            ready = true
            q
        }
        queued.forEach { s -> speakNow(s) }
    }

    /**
     * 初始化失败记账：重试次数的检查与自增、状态重置都在
     * stateLock 内与 shutdown() 串行（谁先拿到锁谁定状态，
     * 引擎快照归谁谁关）；关引擎/排重试/清队列都在锁外。
     */
    private fun onInitFailed(reason: String, code: Int) {
        var engineToClose: TextToSpeech? = null
        var willRetry = false
        var willFail = false
        var retryNo = 0
        synchronized(stateLock) {
            ready = false
            when {
                // 已关闭：引擎归 shutdown() 关，这里只把
                // started 复位，不抢快照、不排重试
                closed -> ttsStarted = false
                initRetries < 2 -> {
                    initRetries++
                    retryNo = initRetries
                    ttsStarted = false
                    engineToClose = tts
                    tts = null
                    willRetry = true
                }
                else -> {
                    failed = true
                    ttsStarted = false
                    engineToClose = tts
                    tts = null
                    willFail = true
                }
            }
        }
        voiceFailureLog("tts_init_failed", code, null,
            "reason=" + reason + " retry=" + retryNo +
                " final=" + willFail)
        engineToClose?.let { runCatching { it.shutdown() }.onFailure { AppLog.swallowed("Voice", it) } }
        if (willRetry) {
            mainHandler.postDelayed({ ensureTts() }, 1000L)
        } else if (willFail) {
            val dropped = synchronized(pending) {
                val n = pending.size
                pending.clear()
                n
            }
            if (dropped > 0) droppedPending.addAndGet(dropped)
        }
    }

    private fun armWatchdog(id: String, delayMs: Long) {
        val gen = speakGen.get()
        // 身份校验：并发重装看门狗时旧任务可能已摘不掉，
        // 它醒来发现表里不是自己就作废，不误杀还在念的句子
        lateinit var r: Runnable
        r = Runnable {
            val current = synchronized(watchdogs) { watchdogs[id] }
            if (current === r && gen == speakGen.get())
                finishUtterance(id, retry = true,
                    reason = "watchdog")
        }
        // 锁内只换表，摘旧回调/排新回调都在锁外
        val old = synchronized(watchdogs) { watchdogs.put(id, r) }
        if (old != null) mainHandler.removeCallbacks(old)
        mainHandler.postDelayed(r, delayMs)
    }

    private fun disarmWatchdog(id: String) {
        val old = synchronized(watchdogs) { watchdogs.remove(id) }
        if (old != null) mainHandler.removeCallbacks(old)
    }

    /** 队首未开始句的启动看门狗：引擎卡住不开始时回收，
     *  后面的句子不提前倒计时。 */
    private fun armHeadStartWatchdog() {
        val head = synchronized(speaking) {
            speaking.entries.firstOrNull { !it.value.started }?.key
        } ?: return
        armWatchdog(head, 25_000L)
    }

    private fun finishUtterance(
        id: String?, retry: Boolean, code: Int? = null,
        reason: String = "utterance"
    ) {
        if (id == null) return
        disarmWatchdog(id)
        val utt = synchronized(speaking) { speaking.remove(id) }
            ?: return
        // 念完/被停都记结束时刻：尾音回声窗口从这里算
        if (utt.started) SpokenTape.noteEnded(
            utt.text, System.currentTimeMillis())
        // stop() 之后迟到的失败回调不重试、不计丢句：
        // 那是用户主动停的，不是引擎丢的
        if (utt.gen != speakGen.get()) return
        if (retry && !closed && !Stop.stopped && utt.retries < 1) {
            // 播放失败重试一次，不静默丢句
            speakNow(utt.text, utt.retries + 1, utt.gen)
        } else if (retry) {
            droppedPending.incrementAndGet()
            voiceFailureLog("tts_utterance_failed", code, null,
                "reason=" + reason)
        }
        armHeadStartWatchdog()
    }

    /**
     * 预热播报引擎（学 voiceloop prewarm）：通话/唤醒一开始
     * 就把 TTS 绑好，第一句应答不用等引擎初始化那一截。
     * 只绑定不出声，失败照常走重试/明说，不假装就绪。
     */
    fun prewarm() { ensureTts() }

    /**
     * 重念最近一轮（播报磁带）：用户说「再说一遍」时原样
     * 再念，不绕模型重新生成。磁带空/太久以前返回 false，
     * 调用方明说没得重念，不假装念了。
     */
    fun replayLast(): Boolean {
        val round = SpokenTape.lastRound(
            System.currentTimeMillis())
        if (round.isEmpty()) return false
        if (closed) return false
        if (CustomVoiceClient.selected(appCtx) == null) {
            ensureTts()
            if (failed) return false
        }
        Stop.reset()
        stop()
        round.forEach { speak(it) }
        return true
    }

    /** 界面层可据此明说播报状态，不让用户对着哑巴开关猜。 */
    fun isReady(): Boolean = ready && !closed
    fun isFailed(): Boolean = failed || closed
    fun statusText(): String {
        val custom = CustomVoiceClient.selected(appCtx)
        if (custom != null && !closed) return "自定义声音「" +
            custom.name + "」" +
            if (lastCustomProblem.isEmpty()) "可用"
            else "上次失败：" + lastCustomProblem +
                "（失败句已改用系统声音）"
        ensureTts(); return when {
        closed -> "语音播报已关闭"
        failed -> "本机语音播报不可用（缺中文语音包或引擎失败），只看文字" +
            (if (droppedPending.get() > 0)
                "；有 " + droppedPending.get() + " 句没能播报" else "")
        ready -> "语音播报可用" + (if (droppedPending.get() > 0)
            "（有 " + droppedPending.get() + " 句排队超限/失败未播报）" else "")
        else -> "语音播报准备中"
    } }

    /**
     * 把落盘的语速/音调/声音套到引擎上。声音名对不上
     * （换了引擎/声音包被卸）就退回中文默认声，不哑掉；
     * 选的声音还在就只在真变了时切换，不每句重设。
     */
    private fun applyVoiceSettings(engine: TextToSpeech) {
        runCatching {
            val sp = appCtx.getSharedPreferences(
                "lite", Context.MODE_PRIVATE)
            engine.setSpeechRate(TtsVoiceSettings.rate(
                sp.getFloat("ap1_tts_rate",
                    TtsVoiceSettings.DEFAULT_RATE)))
            engine.setPitch(TtsVoiceSettings.pitch(
                sp.getFloat("ap1_tts_pitch",
                    TtsVoiceSettings.DEFAULT_PITCH)))
            val wantVoice = sp.getString("ap1_tts_voice", "")
                .orEmpty()
            if (wantVoice.isNotBlank() &&
                engine.voice?.name != wantVoice) {
                val match = runCatching { engine.voices }
                    .getOrNull()
                    ?.firstOrNull { it.name == wantVoice }
                if (match != null) engine.voice = match
                else engine.setLanguage(Locale.CHINA)
            }
        }.onFailure { AppLog.swallowed("Voice", it) }
    }

    private fun currentVolume(): Float = runCatching {
        val sp = appCtx.getSharedPreferences(
            "lite", Context.MODE_PRIVATE)
        TtsVoiceSettings.volume(sp.getFloat("ap1_tts_volume",
            TtsVoiceSettings.DEFAULT_VOLUME))
    }.getOrDefault(TtsVoiceSettings.DEFAULT_VOLUME)

    /**
     * 本机可选声音（中文优先，本地声排联网声前面——
     * 联网声断网可能念不出来）。引擎还没就绪时返回空，
     * 界面明说准备中，不编造声音名单。
     */
    fun availableVoices(): List<TtsVoiceOption> {
        ensureTts()
        val engine = tts ?: return emptyList()
        if (!ready) return emptyList()
        return runCatching {
            engine.voices.orEmpty()
                .filter { it.locale?.language == "zh" }
                .sortedWith(compareBy(
                    { it.isNetworkConnectionRequired },
                    { it.name }))
                .map { v ->
                    val lang = v.locale?.getDisplayName(
                        Locale.CHINA).orEmpty()
                        .ifBlank { "中文" }
                    TtsVoiceOption(
                        name = v.name,
                        label = lang + (if (
                            v.isNetworkConnectionRequired)
                            " · 联网声" else " · 本地声") +
                            " · " + v.name.substringAfterLast('-')
                                .take(12),
                        network = v.isNetworkConnectionRequired)
                }
                .distinctBy { it.name }
                .take(24)
        }.getOrDefault(emptyList())
    }

    /**
     * 试听当前声音设置：停掉正在念的，用新语速/音调/
     * 音量/声音念一句。返回给界面明说的话，引擎没就绪
     * 就排队等就绪念，不假装已经出声。
     */
    fun previewVoice(): String {
        val custom = CustomVoiceClient.selected(appCtx)
        if (custom != null) {
            Stop.reset(); stop()
            speak("你好，我是小欧。以后就用这个声音跟你说话。")
            return "正在用自定义声音「" + custom.name +
                "」试听，接口慢会等几秒"
        }
        ensureTts()
        if (failed) return "本机语音播报不可用，" +
            "缺中文语音包或引擎失败，试听不了"
        Stop.reset()
        stop()
        speak("你好，我是小欧。以后就用这个声音跟你说话。")
        return if (ready) "正在试听，听听语速和声音合不合适"
        else "语音引擎准备中，好了会自动试听一句"
    }

    private fun speakNow(
        s: String, retries: Int = 0, gen: Int = speakGen.get()
    ) {
        if (closed || gen != speakGen.get()) return
        // 每句给唯一编号，重复句子也不会互相顶掉
        val id = "ap2-" + utteranceSeq.incrementAndGet()
        synchronized(speaking) {
            speaking[id] = Utterance(s, retries, gen = gen)
        }
        val engine = tts
        if (engine == null || closed || gen != speakGen.get()) {
            synchronized(speaking) { speaking.remove(id) }
            // 引擎还没发布/刚被关：没停就回队首等就绪排空，
            // 已失败/已关闭就计丢句明说，不塞进没人排的队列
            if (!closed && gen == speakGen.get()) {
                synchronized(pending) {
                    when {
                        closed || failed ->
                            droppedPending.incrementAndGet()
                        pending.size < MAX_PENDING ->
                            pending.add(0, s)
                        else -> droppedPending.incrementAndGet()
                    }
                }
            }
            return
        }
        try {
            // 每句开念前现读设置：通话里刚调完语速/声音，
            // 下一句就按新的念，不等引擎重建
            applyVoiceSettings(engine)
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME,
                    currentVolume())
            }
            val r = engine.speak(
                s, TextToSpeech.QUEUE_ADD, params, id)
            if (r == TextToSpeech.ERROR) {
                finishUtterance(id, retry = true, code = r,
                    reason = "speak_error")
                return
            }
            armHeadStartWatchdog()
        } catch (_: Exception) {
            finishUtterance(id, retry = true,
                reason = "speak_exception")
        }
    }

    private fun speak(s: String) {
        val clean = cleanForSpeech(s)
        if (clean.isEmpty()) return
        val custom = CustomVoiceClient.selected(appCtx)
        if (custom != null) {
            speakOnline(custom, clean)
            return
        }
        speakSystem(clean)
    }

    /** 在线声音逐句：合成失败明说并回退系统声念这一句。 */
    private fun speakOnline(
        profile: CustomVoiceProfile, clean: String
    ) {
        if (closed) return
        val gen = speakGen.get()
        onlinePending.incrementAndGet()
        // 队列满主线程拒绝时任务根本没跑：明说并回退系统声，
        // 不在主线程自跑合成；started 防后台自跑抛错时双减计数
        val started = java.util.concurrent.atomic.AtomicBoolean(false)
        runCatching {
            onlineExec.execute {
                started.set(true)
                try {
                    if (closed || gen != speakGen.get() ||
                        Stop.stopped) return@execute
                    val sp = appCtx.getSharedPreferences(
                        "lite", Context.MODE_PRIVATE)
                    val rate = TtsVoiceSettings.rate(sp.getFloat(
                        "ap1_tts_rate", TtsVoiceSettings.DEFAULT_RATE))
                    val r = CustomVoiceClient.synthesizeSelected(
                        appCtx, profile, clean, rate)
                    if (closed || gen != speakGen.get() ||
                        Stop.stopped) return@execute
                    if (!r.ok) {
                        lastCustomProblem = r.problem
                        CustomVoiceNotice.show(r.problem +
                            "，已改用系统声音念这一句")
                        speakSystem(clean)
                        return@execute
                    }
                    lastCustomProblem = ""
                    val latch =
                        java.util.concurrent.CountDownLatch(1)
                    onlineLatch = latch
                    val player = CustomVoiceClient.playBytes(
                        appCtx, r.audio!!, currentVolume(),
                        onStart = {
                            SpokenTape.noteStarted(clean,
                                System.currentTimeMillis())
                        },
                        onDone = {
                            SpokenTape.noteEnded(clean,
                                System.currentTimeMillis())
                            latch.countDown()
                        },
                        onError = { err ->
                            lastCustomProblem = err
                            CustomVoiceNotice.show(err +
                                "，已改用系统声音念这一句")
                            if (gen == speakGen.get() &&
                                !Stop.stopped) speakSystem(clean)
                            latch.countDown()
                        })
                    onlinePlayer = player
                    if (player == null) latch.countDown()
                    // 播放上限按句长给足，卡住不堵死队列
                    latch.await(
                        (clean.length * 600L + 30_000L)
                            .coerceAtMost(180_000L),
                        java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (onlinePlayer === player) onlinePlayer = null
                } catch (e: Exception) {
                    // 合成/播放抛异常：明说并回退系统声念这一句，
                    // 不让异常冒泡到池线程、更不静默丢句
                    AppLog.swallowed("Voice", e)
                    if (!closed && gen == speakGen.get() &&
                        !Stop.stopped) {
                        lastCustomProblem = "在线声音异常"
                        ServiceGuard.guardUnit("Voice") {
                            CustomVoiceNotice.show(
                                "在线声音异常，已改用系统声音念这一句")
                        }
                        speakSystem(clean)
                    }
                } finally {
                    onlinePending.decrementAndGet()
                }
            }
        }.onFailure {
            if (!started.get()) {
                onlinePending.decrementAndGet()
                if (!closed && gen == speakGen.get() && !Stop.stopped) {
                    CustomVoiceNotice.show(
                        "在线声音队列满，这一句改用系统声音念")
                    speakSystem(clean)
                }
            }
        }
    }

    private fun speakSystem(clean: String) {
        ensureTts()
        // 直读/排队/丢弃的判定在 pending 锁内一次定完，
        // 与就绪排空、失败清队列串行，不丢句不卡队；
        // 真正调用 TTS 在锁外
        var speakDirect = false
        synchronized(pending) {
            when {
                closed -> Unit
                failed -> droppedPending.incrementAndGet()
                ready -> speakDirect = true
                pending.size < MAX_PENDING -> pending += clean
                else -> droppedPending.incrementAndGet()
            }
        }
        if (speakDirect) speakNow(clean)
    }

    /** 念之前洗一遍：链接念成「链接」，标记符号不念，多余空白压掉。 */
    private fun cleanForSpeech(s: String): String = s
        // 生成结果的相册 URI 标记不念出来
        .replace(cachedRegexVoice1, "")
        .replace(cachedRegexVoice2, "$1")
        .replace(cachedRegexVoice3, "链接")
        .replace(cachedRegexVoice4, "")
        .replace(cachedRegexVoice5, " ")
        .trim()

    fun feed(chunk: String) {
        ServiceGuard.guardUnit("Voice") { feedInner(chunk) }
    }

    private fun feedInner(chunk: String) {
        if (closed || Stop.stopped || mutedNow()) return
        val gen = speakGen.get()
        // buf 拼接与切句在 stateLock 内，整句快照拿出来
        // 锁外再念：流式片段多线程喂进来不串句、不丢字
        val sentences = synchronized(stateLock) {
            if (closed) return
            val safeChunk = decisionSpeechFilter.feed(chunk)
            if (safeChunk.isNotEmpty()) buf += safeChunk
            val (out, rest) = SentenceChunker.drain(buf, MAX_SENTENCE)
            buf = rest
            out
        }
        for (s in sentences) {
            // 切句后被 stop() 抢先：剩下的整句不许再开口
            if (closed || Stop.stopped || gen != speakGen.get())
                break
            speak(s)
        }
    }

    /** 回复结束把残句读完；已停止/已关闭就不读残句。 */
    fun flush() {
        ServiceGuard.guardUnit("Voice") { flushInner() }
    }

    private fun flushInner() {
        if (mutedNow()) return
        val gen = speakGen.get()
        val s = synchronized(stateLock) {
            decisionSpeechFilter.finish()
            val t = buf.trim()
            buf = ""
            t
        }
        if (s.isNotEmpty() && !closed && !Stop.stopped &&
            gen == speakGen.get()) speak(s)
    }

    fun stop() {
        ServiceGuard.guardUnit("Voice") { stopInner() }
    }

    private fun stopInner() {
        // 先递增代次作废在飞的句子/看门狗/迟到回调，
        // 再清各队列，最后锁外停引擎
        speakGen.incrementAndGet()
        synchronized(stateLock) {
            buf = ""
            decisionSpeechFilter.reset()
        }
        synchronized(pending) { pending.clear() }
        synchronized(speaking) { speaking.clear() }
        val wds = synchronized(watchdogs) {
            val v = watchdogs.values.toList()
            watchdogs.clear()
            v
        }
        wds.forEach { mainHandler.removeCallbacks(it) }
        try { onlinePlayer?.stop() } catch (e: Exception) { AppLog.swallowed("Voice", e) }
        try { onlinePlayer?.release() } catch (e: Exception) { AppLog.swallowed("Voice", e) }
        onlinePlayer = null
        onlineLatch?.countDown()
        try { tts?.stop() } catch (e: Exception) { AppLog.swallowed("Voice", e) }
    }

    fun shutdown() {
        ServiceGuard.guardUnit("Voice") { shutdownInner() }
    }

    private fun shutdownInner() {
        // 与 onInitFailed 同一把 stateLock 定状态、抢引擎
        // 快照：谁抢到谁关，不重复关、不漏关
        val engine = synchronized(stateLock) {
            closed = true
            ready = false
            val e = tts
            tts = null
            ttsStarted = false
            e
        }
        // ready 的置位在 pending 锁内（onTtsInit），
        // 复位也在同一把锁里串行，关后不许再变回可用
        synchronized(pending) {
            pending.clear()
            ready = false
        }
        unlistenStop()
        // 销毁注销打断注册表，不留已关播报器被打断判定停播
        CallBargeIn.unregisterSpeaker(this)
        stop()
        runCatching { onlineExec.shutdownNow() }.onFailure { AppLog.swallowed("Voice", it) }
        engine?.let {
            runCatching { it.stop() }.onFailure { AppLog.swallowed("Voice", it) }
            runCatching { it.shutdown() }.onFailure { AppLog.swallowed("Voice", it) }
        }
    }

    private companion object {
        const val MAX_SENTENCE = 160
        const val MAX_PENDING = 20
    }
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

    /**
     * 在线识别（唤醒待命已改离线模型，听指令/通话/语音输入仍在线）：
     * 断网时根本别启动识别器——启动了也只会报错响提示音、白等。
     * 只看有没有带 INTERNET 能力的网络，不要求 VALIDATED：
     * 代理/Clash 环境下系统验证常不通过，要求验证会误判没网。
     * 查不到状态按有网处理，宁可试一次也不装聋。
     */
    fun online(ctx: Context): Boolean = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val net = cm?.activeNetwork
        if (net == null) false
        else cm.getNetworkCapabilities(net)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            ?: true
    } catch (_: Exception) { true }

    /** 联网类识别错误（网络/超时/服务端断开/限流）：不是用户没喊对，
     *  不许记误触发惩罚，退避也要拉长，别高频重试连环响。
     *  10/11 是 API 31 的 TOO_MANY_REQUESTS/SERVER_DISCONNECTED，
     *  用字面量兼容低版本。 */
    fun isOnlineError(error: Int): Boolean = error in setOf(
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        SpeechRecognizer.ERROR_SERVER, 10, 11)

    /** 语言类识别错误：12=这家引擎不支持所请求的语言，
     *  13=语言包不可用（API 33 字面量兼容低版本）。是引擎的
     *  问题不是用户没喊对：不许记误触发惩罚（旧版不认识 12，
     *  按噪声误触发连环罚，通知「歇一会儿」越喊越歇），
     *  要记引擎失败账换一家，并放宽语言参数重试。 */
    fun isLanguageError(error: Int): Boolean = error in setOf(12, 13)

    /** 通话里识别失败后隔多久再听：联网/语言类 3→6→10 秒封顶
     *  （下一轮已换引擎/放宽参数，不高频连环失败），
     *  没听清保持短退避，答话节奏不被拖慢。 */
    fun callRelistenDelayMs(error: Int, streak: Int): Long =
        if (isOnlineError(error) || isLanguageError(error))
            (3000L * streak.coerceAtLeast(1)).coerceAtMost(10_000L)
        else (700L * streak.coerceAtLeast(1)).coerceAtMost(8000L)

    fun unavailableText(): String =
        "本机没有可用的语音识别服务（系统语音组件缺失或被禁用），先打字吧"

    // ---- 按网络自动选识别引擎（用户 2026-12-17 定：先谷歌，
    // 后面能加别的，根据网络自动选）----
    // 候选 = 本机已装的全部 RecognitionService（谷歌/讯飞/百度/
    // 三星等输入法或系统语音组件自带的），不新注册、不下模型；
    // 以后装了新的中文识别服务会自动进候选，不用改代码。
    // 选法：开着 VPN（Clash）优先谷歌（外网通，中文识别准）；
    // 直连优先国内引擎（谷歌直连多半连不上），没有国内引擎
    // 才退回谷歌。刚联网失败过的引擎 10 分钟内排最后，
    // 重试自动换另一家，不在同一家连环失败。断网不选，
    // 调用方按没网明说（online() 已先挡）。
    data class SpeechEngine(
        val pkg: String, val cls: String, val label: String
    )

    enum class EngineKind { GOOGLE, DOMESTIC, OTHER }

    fun engineKind(pkg: String): EngineKind = when {
        pkg.startsWith("com.google.") -> EngineKind.GOOGLE
        DOMESTIC_MARKERS.any { pkg.contains(it) } ->
            EngineKind.DOMESTIC
        else -> EngineKind.OTHER
    }

    private val DOMESTIC_MARKERS = listOf(
        "iflytek", "baidu", "sogou", "tencent", "samsung",
        "com.sec.", "xiaomi", "huawei", "honor", "oppo",
        "vivo", "realme", "oneplus", "meizu", "coolpad")

    // 国内引擎内部排序：讯飞/百度中文最稳，三星自带兜底
    private fun domesticRank(pkg: String): Int = when {
        pkg.contains("iflytek") -> 0
        pkg.contains("baidu") -> 1
        pkg.contains("sogou") -> 2
        pkg.contains("tencent") -> 3
        pkg.contains("samsung") || pkg.contains("com.sec.") -> 4
        else -> 5
    }

    /** 纯选引擎逻辑（单测覆盖）：ownPkg 是自己注册的识别服务，
     *  必须排除，选了它会自己调自己。 */
    fun pickEngine(
        candidates: List<SpeechEngine>, ownPkg: String,
        online: Boolean, vpn: Boolean,
        failedPkg: String?, failedAt: Long, now: Long
    ): SpeechEngine? {
        if (!online) return null
        val pool = candidates.filter { it.pkg != ownPkg }
            .distinctBy { it.pkg + "/" + it.cls }
        if (pool.isEmpty()) return null
        val kindOrder = if (vpn) listOf(
            EngineKind.GOOGLE, EngineKind.DOMESTIC, EngineKind.OTHER)
        else listOf(
            EngineKind.DOMESTIC, EngineKind.GOOGLE, EngineKind.OTHER)
        val failedFresh = failedPkg != null &&
            now - failedAt in 0 until FAILED_COOLDOWN_MS &&
            pool.size > 1
        return pool.sortedWith(compareBy(
            { if (failedFresh && it.pkg == failedPkg) 1 else 0 },
            { kindOrder.indexOf(engineKind(it.pkg)) },
            { domesticRank(it.pkg) },
            { it.pkg })).first()
    }

    private const val FAILED_COOLDOWN_MS = 10 * 60_000L

    /** 本机已装的识别服务清单（不含自己的）。 */
    fun engines(ctx: Context): List<SpeechEngine> = try {
        ctx.packageManager.queryIntentServices(
            Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .mapNotNull { ri ->
                val si = ri.serviceInfo ?: return@mapNotNull null
                if (si.packageName == ctx.packageName)
                    return@mapNotNull null
                SpeechEngine(si.packageName, si.name,
                    ri.loadLabel(ctx.packageManager)
                        ?.toString()?.ifBlank { si.packageName }
                        ?: si.packageName)
            }
    } catch (_: Exception) { emptyList() }

    /** 有没有开着 VPN（Clash 的 TUN 也算）：任一带 INTERNET
     *  能力的网络带 VPN 通道即算，不只看默认网络——默认网络
     *  有时报 WiFi、VPN 是并行网络，只看默认会误判直连。 */
    fun vpnOn(ctx: Context): Boolean = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm?.allNetworks?.any { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } ?: false
    } catch (_: Exception) { false }

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("speech_engine", Context.MODE_PRIVATE)

    /** 当前网络下该用哪家；查不到候选返回 null，调用方走
     *  系统默认识别（清单 queries 已声明，一般查得到）。 */
    fun choose(ctx: Context): SpeechEngine? {
        val p = prefs(ctx)
        return pickEngine(
            engines(ctx), ctx.packageName,
            online(ctx), vpnOn(ctx),
            p.getString("failed_pkg", null),
            p.getLong("failed_at", 0L),
            System.currentTimeMillis())
    }

    // 最近一次创建的引擎显示名（仅界面展示参考）。
    // 失败记账/成功清账不再认全局「最近引擎」：唤醒/通话/光点
    // 多个识别器并存时，后创建的会顶掉先创建的，失败会记到
    // 别人头上；记账一律由调用方传自己实例的 recognizerEngine
    @Volatile private var lastEngineLabel: String? = null

    fun lastEngineLabel(): String? = lastEngineLabel

    /**
     * 按当前网络创建识别器：选中的引擎优先，创建失败退回
     * 系统默认，不因为指定引擎抽风就整轮没识别。
     * 返回识别器 + 引擎包名（"default"=系统默认），
     * 调用方必须把包名存进自己实例的 recognizerEngine，
     * 复用比对和失败记账都认它。
     */
    fun createRecognizer(ctx: Context): Pair<SpeechRecognizer, String> {
        val choice = choose(ctx)
        if (choice != null) {
            try {
                val sr = SpeechRecognizer.createSpeechRecognizer(
                    ctx, ComponentName(choice.pkg, choice.cls))
                lastEngineLabel = choice.label
                return sr to choice.pkg
            } catch (_: Exception) {
                // 指定引擎建不起来：记失败冷却，退回系统默认
                voiceFailureLog("asr_create_failed", null, choice.pkg)
                noteEngineFailure(ctx, choice.pkg)
            }
        }
        val sr = try {
            SpeechRecognizer.createSpeechRecognizer(ctx)
        } catch (e: Exception) {
            voiceFailureLog("asr_create_failed", null, DEFAULT_ENGINE)
            throw e
        }
        lastEngineLabel = "系统默认识别"
        return sr to DEFAULT_ENGINE
    }

    const val DEFAULT_ENGINE = "default"

    /** 当前选择对应的引擎包名（复用实例比对用）；断网返回
     *  null，调用方本就不该启动识别。 */
    fun chosenEnginePkg(ctx: Context): String? =
        if (!online(ctx)) null
        else choose(ctx)?.pkg ?: DEFAULT_ENGINE

    /** 纯记账判定（单测覆盖）：联网类/语言类错误、且是具体
     *  引擎（非系统默认、非未知）才记失败冷却——语言不支持
     *  的那家 10 分钟内排最后，下一轮自动换支持中文的。 */
    fun shouldNoteFailure(error: Int, enginePkg: String?): Boolean =
        (isOnlineError(error) || isLanguageError(error)) &&
            !enginePkg.isNullOrBlank() &&
            enginePkg != DEFAULT_ENGINE

    /** 纯清账判定（单测覆盖）：只有成功的那家正是记了账的
     *  那家才清，别家成功不许替它销账。 */
    fun shouldClearFailure(
        failedPkg: String?, enginePkg: String?
    ): Boolean = !enginePkg.isNullOrBlank() &&
        enginePkg != DEFAULT_ENGINE && failedPkg == enginePkg

    /**
     * 联网类/语言类失败记账：10 分钟内这家排最后，重试自动换家。
     * enginePkg 必须传调用方自己实例的 recognizerEngine
     * （本轮开始时快照），不许再靠全局最近引擎猜。
     * 没听清/没权限不是引擎的锅，不记。
     */
    fun noteFailure(ctx: Context, error: Int, enginePkg: String?) {
        if (!shouldNoteFailure(error, enginePkg)) return
        voiceFailureLog("asr_failure", error, enginePkg)
        noteEngineFailure(ctx, enginePkg!!)
    }

    private fun noteEngineFailure(ctx: Context, pkg: String) {
        try {
            prefs(ctx).edit().putString("failed_pkg", pkg)
                .putLong("failed_at", System.currentTimeMillis())
                .apply()
        } catch (e: Exception) { AppLog.swallowed("Voice", e) }
    }

    /** 识别成功清失败账：enginePkg 传自己实例的
     *  recognizerEngine，网络恢复后这家立刻恢复优先。 */
    fun noteSuccess(ctx: Context, enginePkg: String?) {
        if (enginePkg.isNullOrBlank() ||
            enginePkg == DEFAULT_ENGINE) return
        try {
            val p = prefs(ctx)
            if (shouldClearFailure(
                    p.getString("failed_pkg", null), enginePkg)) {
                p.edit().remove("failed_pkg")
                    .remove("failed_at").apply()
            }
        } catch (e: Exception) { AppLog.swallowed("Voice", e) }
    }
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
    // 识别错误码（通话退避分类用）：文字版 onError 之前先给码，
    // 不靠子串猜是联网失败还是没听清
    private val onErrorCode: (Int) -> Unit = {},
    // 通话静默计时用：真听到声音/开始说话就回调（节流），
    // 长时间没声音才自动挂断，不靠识别报错次数猜。
    private val onSound: () -> Unit = {}
) {
    private var recognizer: SpeechRecognizer? = null
    // 当前实例绑的识别引擎包名：网络变了（VPN 开/关、某家刚
    // 联网失败进冷却）选择结果会变，复用旧实例等于没切换
    private var recognizerEngine: String? = null
    // 引擎报过语言不支持（12/13）后放宽：只给语言偏好、
    // 不再硬指定 EXTRA_LANGUAGE，有些引擎认偏好不认硬指定，
    // 硬指定每轮必报 12。记住不复位，后续轮次直接放宽。
    private var languageRelaxed = false
    private var gen = 0
    private var lastPartial = ""
    private var lastSoundAt = 0L
    @Volatile var listening = false
        private set
    // finish() 超时收尾的延时任务：成员 Handler + 成员 Runnable，
    // 取消/销毁/出结果时 removeCallbacks 摘掉，不用临时 Handler
    // 闭包把整个识别器（连同界面回调）钉在消息队列里等超时
    private val mainHandler = Handler(Looper.getMainLooper())
    private var finishTimeoutRunnable: Runnable? = null
    // 听一句看门狗：引擎不回结果也不报错时强制收尾释放
    private var listenStartedAt = 0L
    private var listenLastActivityAt = 0L
    private var watchdogRunnable: Runnable? = null

    private fun cancelWatchdog() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
    }

    private fun scheduleWatchdog(myGen: Int) {
        cancelWatchdog()
        lateinit var r: Runnable
        r = Runnable {
            if (watchdogRunnable === r) watchdogRunnable = null
            if (myGen != gen || !listening) return@Runnable
            if (!MicListenWatchdogLogic.shouldForceStop(
                    listenStartedAt, listenLastActivityAt,
                    System.currentTimeMillis())) {
                scheduleWatchdog(myGen)
                return@Runnable
            }
            listening = false
            gen++
            voiceFailureLog("asr_listen_watchdog", null,
                recognizerEngine)
            destroyRecognizer()
            safeErrorCode(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
            safeError("没听清，再说一次")
        }
        watchdogRunnable = r
        mainHandler.postDelayed(r, 5_000L)
    }

    /** SpeechRecognizer 必须主线程创建/调用：非主线程进来
     *  转投主线程，不在调用线程直接碰识别器崩进程。 */
    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ServiceGuard.guardUnit("Voice", block)
        } else {
            mainHandler.post {
                ServiceGuard.guardUnit("Voice", block)
            }
        }
    }

    private fun safePartial(text: String) =
        ServiceGuard.guardUnit("Voice") { onPartial(text) }
    private fun safeFinal(text: String) =
        ServiceGuard.guardUnit("Voice") { onFinal(text) }
    private fun safeError(msg: String) =
        ServiceGuard.guardUnit("Voice") { onError(msg) }
    private fun safeErrorCode(code: Int) =
        ServiceGuard.guardUnit("Voice") { onErrorCode(code) }

    private fun cancelFinishTimeout() {
        finishTimeoutRunnable?.let {
            mainHandler.removeCallbacks(it)
        }
        finishTimeoutRunnable = null
    }

    /**
     * 开始听一句。识别器实例复用（每轮销毁重建是点麦克风后迟迟没反应的
     * 主要等待）；上一轮还没结束先 cancel 作废，迟到回调按代次丢弃。
     * 只有 destroy()/识别忙报错才真销毁，下轮重建。
     */
    fun start() = onMain { startInner() }

    private fun startInner() {
        cancelFinishTimeout()
        cancelWatchdog()
        val myGen = ++gen
        lastPartial = ""
        // 在线识别断网不启动：直接报联网错误，通话按联网退避等网络回来，
        // 不响提示音、不白占麦克风。上一轮还在听先真销毁，
        // 旧版只翻 listening=false，旧识别器还在录、回调被
        // 代次丢弃，麦克风一直占用没人收尾
        if (!VoiceInput.online(ctx)) {
            if (listening) destroyRecognizer()
            listening = false
            safeErrorCode(SpeechRecognizer.ERROR_NETWORK)
            safeError(errorText(SpeechRecognizer.ERROR_NETWORK))
            return
        }
        // 上一轮还在听就销毁重建（cancel 后立刻复用个别机型报识别忙）；
        // 上一轮正常结束/已取消的实例直接复用，省重建等待；
        // 但网络变了选择引擎不同（VPN 开关/失败冷却）必须换实例，
        // 不然通话里一直绑着连不上的那家
        if (listening) destroyRecognizer()
        if (recognizer != null &&
            recognizerEngine != VoiceInput.chosenEnginePkg(ctx)) {
            destroyRecognizer()
        }
        val sr = recognizer ?: try {
            VoiceInput.createRecognizer(ctx).also {
                recognizer = it.first; recognizerEngine = it.second
            }.first
        } catch (_: Exception) {
            voiceFailureLog("asr_start_failed", null, recognizerEngine,
                "reason=create")
            safeError(VoiceInput.unavailableText()); return
        }
        // 本轮引擎快照：记账认它。识别忙销毁实例会把
        // recognizerEngine 清空，回调里现读会记丢/记错
        val roundEngine = recognizerEngine
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {
                if (myGen == gen) {
                    listenLastActivityAt = System.currentTimeMillis()
                    noteSound()
                }
            }
            override fun onRmsChanged(rmsdB: Float) {
                // RMS 各引擎标尺不一，只把明显有声当活动；
                // 临时文字回调还会再兜底刷新静默计时。
                if (myGen == gen && rmsdB > 4f) {
                    listenLastActivityAt = System.currentTimeMillis()
                    noteSound()
                }
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {
                if (myGen != gen) return
                listenLastActivityAt = System.currentTimeMillis()
                val text = bestText(partialResults)
                // 临时文字没变不重复回调，免得界面无谓重组
                if (text.isNotEmpty() && text != lastPartial) {
                    lastPartial = text
                    safePartial(text)
                }
            }
            override fun onResults(results: Bundle?) {
                if (myGen != gen) return
                cancelFinishTimeout()
                cancelWatchdog()
                listening = false
                VoiceInput.noteSuccess(ctx, roundEngine)
                // 最终结果为空但临时文字已有，就用临时文字，不白说
                val text = bestText(results).ifEmpty { lastPartial }
                if (text.isEmpty()) safeError("没听清，再说一次")
                else safeFinal(text)
            }
            override fun onError(error: Int) {
                if (myGen != gen) return
                cancelFinishTimeout()
                cancelWatchdog()
                listening = false
                // 联网/语言失败记账（认本轮引擎）：下一轮自动换一家
                VoiceInput.noteFailure(ctx, error, roundEngine)
                // 语言不支持：放宽语言参数并销毁实例，下一轮
                // 换引擎+放宽参数，不原样连环报 12
                if (VoiceInput.isLanguageError(error)) {
                    languageRelaxed = true
                    destroyRecognizer()
                }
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
                    safeFinal(lastPartial)
                } else {
                    safeErrorCode(error)
                    safeError(errorText(error))
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        listening = true
        listenStartedAt = System.currentTimeMillis()
        listenLastActivityAt = listenStartedAt
        scheduleWatchdog(myGen)
        try {
            sr.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    if (!languageRelaxed)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE,
                        "zh-CN")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    // 静默收尾与底部窗统一（SpeechSilence）：
                    // 停顿想词不截断；个别引擎不认会自动忽略
                    putExtra(
                        RecognizerIntent
                            .EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                        SpeechSilence.COMPLETE_MS)
                    putExtra(
                        RecognizerIntent
                            .EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                        SpeechSilence.POSSIBLY_COMPLETE_MS)
                    putExtra(
                        RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName
                    )
                }
            )
        } catch (_: Exception) {
            listening = false
            cancelWatchdog()
            // 启动抛错实例状态不明：真销毁，不留半启动占麦
            destroyRecognizer()
            voiceFailureLog("asr_start_failed", null, roundEngine,
                "reason=start_listening")
            if (myGen == gen) safeError(VoiceInput.unavailableText())
        }
    }

    private fun noteSound() {
        val now = System.currentTimeMillis()
        if (now - lastSoundAt < 1000L) return
        lastSoundAt = now
        runCatching { onSound() }.onFailure { AppLog.swallowed("Voice", it) }
    }

    /** 说完了：停听并把最终结果交回来（走 onFinal/onError）。 */
    fun finish() = onMain { finishInner() }

    private fun finishInner() {
        if (!listening) return
        val myGen = gen
        val roundEngine = recognizerEngine
        try { recognizer?.stopListening() } catch (e: Exception) { AppLog.swallowed("Voice", e) }
        // 个别机型停听后不回结果：超时用临时文字收尾，不卡在听状态。
        // 成员 Runnable 排队，重复 finish 先摘旧的只留一个；
        // 出结果/报错/取消/销毁都会摘掉它，不留闭包持有
        cancelFinishTimeout()
        lateinit var timeout: Runnable
        timeout = Runnable {
            if (finishTimeoutRunnable === timeout)
                finishTimeoutRunnable = null
            if (myGen == gen && listening) {
                listening = false
                cancelWatchdog()
                voiceFailureLog("asr_finish_timeout", null,
                    roundEngine)
                destroyRecognizer()
                if (lastPartial.isNotEmpty()) safeFinal(lastPartial)
                else safeError("没听清，再说一次")
            }
        }
        finishTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 1800L)
    }

    /**
     * 取消这一轮并销毁识别器真释放麦克风：不交结果，迟到
     * 回调一律丢弃。旧版只 cancel 留实例复用，个别引擎
     * cancel 后麦克风会话还挂着（指示灯不灭、待命抢不到麦），
     * 结束会话/停止/说「没事了」后必须真释放；下轮重建
     * 多等一截绑定，换麦克风真放手。
     */
    fun cancel() = onMain { cancelInner() }

    private fun cancelInner() {
        cancelFinishTimeout()
        cancelWatchdog()
        gen++
        listening = false
        try { recognizer?.cancel() } catch (e: Exception) { AppLog.swallowed("Voice", e) }
        destroyRecognizer()
    }

    fun destroy() = onMain { destroyInner() }

    private fun destroyInner() {
        cancelFinishTimeout()
        cancelWatchdog()
        gen++
        listening = false
        destroyRecognizer()
    }

    private fun destroyRecognizer() {
        val sr = recognizer
        recognizer = null
        recognizerEngine = null
        // 先摘监听再 cancel/destroy：迟到回调不进门，
        // 引擎侧麦克风会话真释放，不留绑定占麦
        runCatching { sr?.setRecognitionListener(null) }
            .onFailure { AppLog.swallowed("Voice", it) }
        runCatching { sr?.cancel() }
            .onFailure { AppLog.swallowed("Voice", it) }
        runCatching { sr?.destroy() }
            .onFailure { AppLog.swallowed("Voice", it) }
    }

    /**
     * 多候选选最像人话指令的一条并保守纠同音错字（HeardText）：
     * 以前只按置信度/第一条选，威信/斗音这类错字直接发给模型，
     * 听不懂多半出在这里。
     */
    private fun bestText(bundle: Bundle?): String {
        val results = bundle
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?: return ""
        val scores = bundle
            .getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
        return HeardText.pickBest(results, scores)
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
        SpeechRecognizer.ERROR_SERVER, 10, 11 ->
            "语音识别服务忙或连不上，稍等再说"
        12, 13 -> "本机识别不支持中文语音包，先打字吧"
        SpeechRecognizer.ERROR_AUDIO -> "麦克风没声音，检查一下再说"
        SpeechRecognizer.ERROR_CLIENT -> "语音识别被打断了，再说一次"
        else -> "语音识别没成功，再说一次"
    }
}
