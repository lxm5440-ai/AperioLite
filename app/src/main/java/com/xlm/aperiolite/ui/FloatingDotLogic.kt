package com.xlm.aperiolite.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import kotlin.math.max

// 从 FloatingDot.kt 顶部拆出（AP 瘦身本地攒批）：顶层缓存正则 + 六个纯逻辑对象
// （CircleDrop/WakeFollowUp/WakeAnswer/WakeAck/PanelVoicePreview/TaskStop）。
// 同包；正则原为文件 private，跨文件改 internal，调用处不改名、表达式原文未动。

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
internal val cachedRegexFloatingDot1 by lazy { Regex("[\\s，。！？、,.!?~～]") }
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
        "没事了谢谢", "谢谢没事了",
        // 真机变体（2026-12-23 截图：说「没事啦」会话没结束、
        // 还显示正在听）：语气词/儿化/同义说法都要真结束，
        // 只在连续对话续听语境判定，不误伤正常指令
        "没事啦", "没事了啦", "没事儿", "没事的", "没事啦谢谢",
        "不用啦", "不用了谢谢", "谢谢不用了", "好了没事了",
        "好啦没事了", "好了", "好啦", "就这样", "先这样吧",
        "结束啦", "停下", "停了吧", "别听了", "不用听了",
        "退下吧", "拜拜", "再见")
    fun isStopWord(text: String): Boolean {
        var clean = text.replace(
            cachedRegexFloatingDot1, "")
        // 连唤醒词一起说（「小欧小欧没事了」）也算结束
        clean = clean.replace(cachedRegexFloatingDot5, "")
        if (clean in STOP_WORDS) return true
        // 尾巴带谢谢/啦/吧的组合（「没事了谢谢啦」）剥掉再判，
        // 只剥尾巴不剥中间，正常长句不会被误判成结束
        val trimmed = clean.removeSuffix("谢谢啦")
            .removeSuffix("谢谢").removeSuffix("啦")
            .removeSuffix("吧")
        return trimmed in STOP_WORDS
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
    /** 只剥直达标注（进度/状态行用，不动正文其余部分）。 */
    fun stripLabels(text: String): String =
        com.xlm.aperiolite.data.FakeToolCallGuard
            .stripDirectLabels(text).trim()
    /**
     * 唤醒窗上屏文本（2026-12-23 真机直达开应用前缀仍
     * 上屏）：主气泡已剥、唤醒窗 finishWake 原样显示是
     * 漏网处。标注是内部标记（存盘/防仿冒照旧认它），
     * 窗里只说人话；生成标记换成回对话看的提示。
     */
    fun displayText(answer: String): String =
        com.xlm.aperiolite.core.ResultAudience
            .forScreen(answer)
            .replace(cachedRegexFloatingDot3,
                "\n（回 Aperio 对话里可直接看）")
            .trim()
    /** 朗读文本：成功/失败/有失败标注一律不念（旧正则
     *  只认【直达执行·，失败标注会念出来）。 */
    fun speechText(answer: String): String =
        stripLabels(answer)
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

/**
 * 边操作边问小欧的分类（屏幕共享/通话看屏/唤醒窗共用）：
 * 操作指令（上滑抖音/刷抖音/抖音刷下一个）真操作，
 * 问当前页面（这个页面是什么/按钮在哪）带屏幕内容答，
 * 其余闲聊。操作与提问分开：带「看看」的上滑仍是操作，
 * 「上滑不了，这个页面怎么回事」是提问不乱滑。
 */
object ScreenShareLogic {
    enum class Kind { OPERATE, SCREEN_QUESTION, CHAT }

    /** 操作指令核心：剥掉看看尾巴/前缀后能解析成
     *  操作接入应用指令的，返回规范指令；在X里动作形。 */
    fun operateCanonical(text: String): String? {
        var s = text.trim().trim('。', '！', '!', ' ')
        for (tail in listOf("看看这个页面", "看一下这个页面",
                "看看", "看一下", "给我看看", "给我看一下")) {
            if (s.length > tail.length && s.endsWith(tail)) {
                s = s.removeSuffix(tail).trim(); break
            }
        }
        for (head in listOf("帮我看看", "帮我看一下",
                "看看", "看一下")) {
            if (s.length > head.length && s.startsWith(head)) {
                s = s.removePrefix(head).trim(); break
            }
        }
        val parsed = com.xlm.aperiolite.tools
            .parseAppOperateText(s) ?: return null
        return "在" + parsed.first + "里" + parsed.second
    }

    fun classify(text: String): Kind = when {
        operateCanonical(text) != null -> Kind.OPERATE
        isCallScreenQuestion(text) -> Kind.SCREEN_QUESTION
        else -> Kind.CHAT
    }

    /** 问当前页面就带屏：看屏开着照带；没开但用户没
     *  主动关过，问页面本身就是让看，自动带；用户
     *  主动关了看屏就不偷偷截，按没屏答并明说。 */
    fun shouldCapture(kind: Kind, screenOn: Boolean,
                      userTurnedOff: Boolean): Boolean =
        kind == Kind.SCREEN_QUESTION &&
            (screenOn || !userTurnedOff)

    fun shouldAutoEnable(kind: Kind, screenOn: Boolean,
                         userTurnedOff: Boolean): Boolean =
        kind == Kind.SCREEN_QUESTION && !screenOn &&
            !userTurnedOff
}

/**
 * 界面外呼叫小欧的拉起判定：有悬浮窗权限必走底部窗，
 * 拉起失败重试底部窗、通知重试，绝不直接拉主界面；
 * 只有没悬浮窗权限才进主界面，并明说原因和开启路。
 */
object WakeLaunchLogic {
    const val MAX_PANEL_ATTEMPTS = 3
    enum class Route {
        BOTTOM_PANEL, RETRY_PANEL,
        MAIN_NO_PERMISSION, NOTIFY_RETRY
    }
    /** attempt=已尝试底部窗次数（0=还没试）。 */
    fun route(hasOverlayPermission: Boolean,
              attempt: Int): Route = when {
        !hasOverlayPermission -> Route.MAIN_NO_PERMISSION
        attempt <= 0 -> Route.BOTTOM_PANEL
        attempt < MAX_PANEL_ATTEMPTS -> Route.RETRY_PANEL
        else -> Route.NOTIFY_RETRY
    }
    fun shouldPullMain(hasOverlayPermission: Boolean): Boolean =
        !hasOverlayPermission
    fun retryDelayMs(attempt: Int): Long = when (attempt) {
        0 -> 350L
        1 -> 900L
        else -> 1_800L
    }
    fun mainFallbackText(): String =
        "没开悬浮窗权限，底部窗弹不出来，才进主界面。" +
            "去设置→权限开启悬浮窗后，喊小欧只出底部窗、" +
            "不拉主界面。"
    fun panelFailedText(): String =
        "底部窗没弹出来，没拉主界面。点通知重试，" +
            "或再喊一次「小欧小欧」。"
}
