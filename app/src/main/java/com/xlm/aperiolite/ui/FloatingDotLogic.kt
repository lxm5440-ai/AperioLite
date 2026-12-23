package com.xlm.aperiolite.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import kotlin.math.max

// 从 FloatingDot.kt 顶部拆出（AP 瘦身本地攒批）：顶层缓存正则 + 六个纯逻辑对象
// （CircleDrop/WakeFollowUp/WakeAnswer/WakeAck/PanelVoicePreview/TaskStop）。
// 同包；正则原为文件 private，跨文件改 internal，调用处不改名、表达式原文未动。

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
internal val cachedRegexFloatingDot1 by lazy { Regex("[\\s，。！？、,.!?~～]") }
internal val cachedRegexFloatingDot2 by lazy { Regex("^【直达执行·[^】]*】\\s*") }
internal val cachedRegexFloatingDot3 by lazy { Regex("\\n?\\[生成(图片|视频)：[^\\]]+\\]") }
internal val cachedRegexFloatingDot4 by lazy { Regex("[\\s，。！？、,.!?]") }
internal val cachedRegexFloatingDot5 by lazy { Regex("^(小欧|小鸥|小偶|小哦|小喔|晓欧|小欧儿|小欧欧)+" +
                    "[，。！？、,.!? ]*") }

/** 光点拖到屏幕中松手自动圈选的区域判定（纯逻辑，可单测）。
 *  横向中间 20%–80%、纵向 15%–80% 才算；贴边挪位置、
 *  底部取消区、顶部状态栏附近都不触发，免得正常拖动误进圈选。 */
object CircleDropLogic {
    fun isInZone(rawX: Float, rawY: Float, screenW: Int, screenH: Int): Boolean {
        if (screenW <= 0 || screenH <= 0) return false
        return rawX >= screenW * 0.20f && rawX <= screenW * 0.80f &&
            rawY >= screenH * 0.15f && rawY <= screenH * 0.80f
    }
}

/** 唤醒窗连续对话判定（纯逻辑，可单测）：答完自动接着听，
 *  不用再点「再说一句」；说结束词或静默两轮就停、恢复待命，
 *  不无限占麦克风。 */
object WakeFollowUpLogic {
    /** 答完自动续听时，没说话最多再续听几轮就停。 */
    const val SILENT_ROUNDS = 2
    /** 答完到自动续听的轮询间隔：还在朗读就等下一轮，
     *  念完最多再等这一截就开麦。120ms（旧 250ms 是念完
     *  后干等的大头）；开麦本身不再另加等麦延迟，上一轮
     *  识别器早已销毁、待命也暂停着。 */
    const val RESTART_DELAY_MS = 120L
    private val STOP_WORDS = setOf(
        "没事了", "没事", "不用了", "算了", "结束", "结束吧",
        "停止", "停", "先这样", "就这样吧", "好了不用了",
        "没事了谢谢", "谢谢没事了")
    fun isStopWord(text: String): Boolean {
        val clean = text.replace(
            cachedRegexFloatingDot1, "")
        return clean in STOP_WORDS
    }
}

/**
 * 唤醒窗回答判定（纯逻辑，可单测）：语音问的要语音答，
 * 打字问的只认自动播报开关；朗读文本剥掉直达标注/生成标记，
 * 不把系统标注念出来。
 */
object WakeAnswerLogic {
    fun shouldSpeak(voiceSession: Boolean, autoRead: Boolean): Boolean =
        voiceSession || autoRead
    fun speechText(answer: String): String = answer
        .replace(cachedRegexFloatingDot2, "")
        .replace(cachedRegexFloatingDot3, "")
        .trim()
}

/**
 * 唤醒应答判定（纯逻辑，可单测）：只喊唤醒词、还没带指令时
 * 先答一句「在的」再听指令，用户知道它真醒了；喊词带指令
 * （「小欧小欧现在几点」）直接办事不插话，免得答「在的」
 * 把指令回答拖慢/叠声。应答轮换说法，不每次一模一样。
 */
object WakeAckLogic {
    // 短应答：念完才开麦，长应答拖慢还吃掉用户紧接着
    // 说的指令开头；两字应答够确认它醒了
    private val PHRASES = listOf(
        "在的", "在呢", "嗯", "在的")
    /** 应答念完才开麦的等待上限：TTS 冷启动/卡住不无限堵着
     *  不听指令，超限停掉应答直接开麦，不录自己的声音。 */
    const val MAX_WAIT_MS = 1800L
    /** 应答念完的轮询间隔：40ms，念完到开麦最多干等这一截
     *  （旧 100ms 轮询+80ms 等麦，固定多等近两百毫秒）。 */
    const val POLL_MS = 40L
    fun phrase(index: Int): String =
        PHRASES[((index % PHRASES.size) + PHRASES.size) % PHRASES.size]
    fun shouldAck(hasCommand: Boolean, enabled: Boolean): Boolean =
        enabled && !hasCommand
}

/**
 * 小窗语音预览/改字判定（学 Mimir 悬浮球预览态，纯逻辑可单测）：
 * 只给小窗点「说话」用，唤醒连续对话不加预览不拖慢。
 * 识别完先预览：发送这句/改字/重说/取消；重识别失败保留原预览。
 */
object PanelVoicePreviewLogic {
    const val RECOGNIZE_HOLD_MS = 300L
    enum class Action { SEND, EDIT, RESPEAK, CANCEL, KEEP_PREVIEW }
    fun onFinal(text: String): Action =
        if (text.isBlank()) Action.KEEP_PREVIEW else Action.EDIT
    fun onRespeakResult(newText: String, oldPreview: String): String =
        newText.trim().ifBlank { oldPreview }
    fun sendText(edited: String, preview: String): String =
        edited.trim().ifBlank { preview.trim() }
    fun isHoldRespeak(heldMs: Long): Boolean = heldMs >= RECOGNIZE_HOLD_MS
}

/**
 * 任务停止常驻钮判定（纯逻辑，可单测）：主界面任务或悬浮窗
 * 自有任务任一在跑、且还没点过停止、AP 不在前台（前台有
 * 主界面停止钮）、不在唤醒窗/通话胶囊（各有暂停/挂断）时
 * 才显示；空闲不显示，不常驻挡屏。
 */
object TaskStopLogic {
    fun shouldShow(externalRunning: Boolean, ownSending: Boolean,
                   stopped: Boolean, appForeground: Boolean,
                   wakeOrCallMode: Boolean): Boolean =
        (externalRunning || ownSending) && !stopped &&
            !appForeground && !wakeOrCallMode
}

// 对话气泡底从 FloatingDotService 拆出（技术点2）：dp 换算以
// 回调传入，不捕获服务。
/** 对话气泡底：左白右蓝粉，一角小圆角当气泡尾。 */
internal fun floatingBubbleBg(mine: Boolean, dp: (Int) -> Int) = GradientDrawable(
    GradientDrawable.Orientation.LEFT_RIGHT,
    if (mine) intArrayOf(Color.argb(235, 190, 226, 255),
        Color.argb(235, 255, 205, 228))
    else intArrayOf(Color.argb(242, 255, 255, 255),
        Color.argb(228, 240, 248, 255))
).apply {
    val r = dp(18).toFloat()
    val tail = dp(5).toFloat()
    cornerRadii = if (mine)
        floatArrayOf(r, r, r, r, tail, tail, r, r)
    else
        floatArrayOf(r, r, r, r, r, r, tail, tail)
    setStroke(max(1, dp(1)), Color.argb(170, 255, 255, 255))
}
