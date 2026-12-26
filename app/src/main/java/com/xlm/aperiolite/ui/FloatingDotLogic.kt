package com.xlm.aperiolite.ui

import com.xlm.aperiolite.core.AppLog

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.WindowManager
import kotlin.math.max


/** Toggle IME focus only while an overlay editor is active. */
internal fun updateFloatingDotImeFocus(
    manager: WindowManager?, view: View?, params: WindowManager.LayoutParams?,
    enabled: Boolean
) {
    val lp = params ?: return; val target = view ?: return
    val flag = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
    val flags = if (enabled) lp.flags and flag.inv() else lp.flags or flag
    if (lp.flags == flags) return
    lp.flags = flags
    lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
        WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
    runCatching { manager?.updateViewLayout(target, lp) }
        .onFailure { AppLog.swallowed("FloatingDotIme", it) }
}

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
    /** 用户定死（2026-12-24）：AI语音回复结束（朗读念完）
     *  后5秒没下一条，自动结束会话恢复待命，不无限续听。 */
    const val FOLLOW_UP_SILENCE_MS = 5_000L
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
        "退下吧", "拜拜", "再见", "挂断", "挂断吧", "挂了吧",
        "结束通话")
    // 说完类结束信号（2026-12-24 补口子）：连续对话里
    // 整句只说「说完了/讲完了/就这些/没了」是说完收尾，
    // 以前不在结束词表里，被当新指令发给模型找工具。
    // 只认整句全等（见 matchesWhole）：「说完了吗」是
    // 提问、「他说完了你再…」「说完了就打开微信」带
    // 内容，都不吞；「完了」单说可能是出事了，不收。
    private val DONE_WORDS = setOf(
        "说完了", "说完啦", "说完了啦", "我说完了", "我说完啦",
        "讲完了", "讲完啦", "讲完了啦", "我讲完了",
        "就这些", "就这些吧", "就这些啦", "没了", "没啦")
    // 窄口径会话结束：打字发进底部窗/通话里说的结束信号
    // 只认没事类+说完类+挂断类。「好了/算了/就这样」
    // 打字或通话里多半是应答/取消确认，不许顺手关窗挂断；
    // 语音连续对话仍走 isStopWord 的宽口径。
    private val SESSION_END_WORDS = DONE_WORDS + setOf(
        "没事了", "没事", "没事啦", "没事了啦", "没事儿",
        "没事的", "挂断", "挂断吧", "挂了吧", "结束通话")
    private fun cleanWord(text: String): String {
        var clean = text.replace(cachedRegexFloatingDot1, "")
        // 连唤醒词一起说（「小欧小欧没事了」）也算结束
        clean = clean.replace(cachedRegexFloatingDot5, "")
        return clean
    }
    private fun matchesWhole(text: String,
                             words: Set<String>): Boolean {
        val clean = cleanWord(text)
        if (clean in words) return true
        // 尾巴带谢谢/啦/吧的组合（「没事了谢谢啦」）剥掉再判，
        // 只剥尾巴不剥中间，正常长句不会被误判成结束
        val trimmed = clean.removeSuffix("谢谢啦")
            .removeSuffix("谢谢").removeSuffix("啦")
            .removeSuffix("吧")
        return trimmed in words
    }
    fun isStopWord(text: String): Boolean =
        matchesWhole(text, STOP_WORDS) ||
            matchesWhole(text, DONE_WORDS)
    /** 整句是说完信号（说完了/讲完了/就这些/没了）。 */
    fun isDoneSpeaking(text: String): Boolean =
        matchesWhole(text, DONE_WORDS)
    /** 窄口径：打字/通话里明确结束会话才算（见上）。 */
    fun isSessionEndWord(text: String): Boolean =
        matchesWhole(text, SESSION_END_WORDS)
    /** 续听提示黑条文案（主界面顶部 notice）：会话已结束
     *  还挂着这类文案就是迟到回调复活的残留，TTL 兜底清掉；
     *  其他提示（报错/已停止等）不许顺手清。 */
    fun isFollowUpNotice(text: String): Boolean =
        "接着说" in text || "在的，请说" in text ||
            "先到这。再喊" in text || "还在听，接着说" in text
}

/**
 * 胶囊/底部窗销毁 TTL 判定（纯逻辑，可单测）：明确说
 * 结束词（没事啦/说完了）后限时内必收窗，不无限挂着
 * 占屏；旧路只靠 25 秒闲置收窗，闲置计时到点时若在
 * 打字/忙就直接返回且不再排下一次，窗就永远挂着。
 * 代次对不上=已进新一轮唤醒/新指令，旧 TTL 不许把
 * 新会话的窗收掉；用户已在输入框打了草稿也不 yank，
 * 交闲置收窗（带复检）兜底，仍有界。
 */
object WakeCapsuleTtlLogic {
    /** 说完结束词后多久销毁胶囊：留一截看「好，先到这」。 */
    const val DESTROY_AFTER_END_MS = 1_800L
    /** 闲置收窗到点但忙/打字中：隔多久复检，不许计时死掉。 */
    const val IDLE_RECHECK_MS = 5_000L
    /** 明确结束后的硬 TTL 兜底：1.8 秒销毁被打字草稿等
     *  挡下、闲置复检又因输入框聚焦无限续时，最迟 60 秒
     *  必收窗，不无限挂着占屏/占麦。期间用户点输入框、
     *  发新一句、暂停都会取消这条 TTL（还要用窗）。 */
    const val HARD_TTL_MS = 60_000L
    fun shouldDestroy(genAtEnd: Int, currentGen: Int,
                      modeIsWake: Boolean, listening: Boolean,
                      sending: Boolean, continuous: Boolean,
                      pendingConfirm: Boolean,
                      userTypingDraft: Boolean): Boolean =
        modeIsWake && genAtEnd == currentGen && !listening &&
            !sending && !continuous && !pendingConfirm &&
            !userTypingDraft
    /** 硬 TTL 到点要不要强制收窗：同代次、还在唤醒窗、
     *  没在听/答/续听/等确认就收，打字草稿不再挡（挡了
     *  就是无限挂的根源；真还要打字点输入框已取消 TTL）。
     *  在听/答说明用户已接着用，不 yank，交闲置复检。 */
    fun shouldHardDestroy(genAtEnd: Int, currentGen: Int,
                          modeIsWake: Boolean, listening: Boolean,
                          sending: Boolean, continuous: Boolean,
                          pendingConfirm: Boolean): Boolean =
        modeIsWake && genAtEnd == currentGen && !listening &&
            !sending && !continuous && !pendingConfirm
    /** 闲置到点还不能收（忙/等确认/打字）时要不要复检。 */
    fun idleShouldRecheck(listening: Boolean, sending: Boolean,
                          pendingConfirm: Boolean,
                          userTyping: Boolean): Boolean =
        listening || sending || pendingConfirm || userTyping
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
internal fun floatingBubbleBg(
    mine: Boolean,
    dp: (Int) -> Int,
    fillColorHex: String? = null,
    opacity: Float = 1f,
    style: String = "rounded"
) = GradientDrawable().apply {
    val defaultFill = if (mine) Color.rgb(245, 247, 250) else Color.WHITE
    val base = if (!fillColorHex.isNullOrBlank()) {
        runCatching { Color.parseColor(fillColorHex) }.getOrDefault(defaultFill)
    } else defaultFill
    val effectiveAlpha = when (style) {
        "minimal" -> (opacity * 0.42f).coerceIn(0.18f, 0.55f)
        "glass" -> (opacity * 0.72f).coerceIn(0.35f, 0.85f)
        "outline" -> (opacity * 0.62f).coerceIn(0.30f, 0.78f)
        else -> opacity.coerceIn(0.38f, 1f)
    }
    setColor(Color.argb(
        (effectiveAlpha * 255).toInt().coerceIn(0, 255),
        Color.red(base), Color.green(base), Color.blue(base)
    ))
    val r = dp(when (style) {
        "capsule" -> 24
        "minimal" -> 12
        "glass" -> 20
        else -> 18
    }).toFloat()
    val tail = dp(if (style == "capsule") 8 else 5).toFloat()
    cornerRadii = if (mine)
        floatArrayOf(r, r, r, r, tail, tail, r, r)
    else
        floatArrayOf(r, r, r, r, r, r, tail, tail)
    if (style != "minimal") {
        val strokeAlpha = if (style == "outline") 200 else (effectiveAlpha * 220).toInt().coerceIn(60, 235)
        setStroke(max(1, dp(1)), Color.argb(strokeAlpha, 224, 232, 242))
    }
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


/** 悬浮窗键盘避让几何（纯逻辑，可单测）。屏幕坐标只向上避让，
 *  键盘收起时由调用方恢复保存的 originY，避免反复 Insets 累积漂移。 */
object FloatingImeLayoutLogic {
    fun fitAboveIme(originY: Int, screenHeight: Int, imeBottomInset: Int,
                    windowHeight: Int, gap: Int): Int {
        if (imeBottomInset <= 0 || screenHeight <= 0 || windowHeight <= 0)
            return originY
        val minY = gap.coerceAtLeast(0)
        val maxY = (screenHeight - imeBottomInset - windowHeight -
            gap.coerceAtLeast(0)).coerceAtLeast(minY)
        return originY.coerceIn(minY, maxY)
    }
}


/** 悬浮光点任务状态映射：让用户一眼分辨 AP 正在听、思考、执行还是等确认。 */
enum class OrbActivityState(val orbitSpeed: Float, val active: Boolean) {
    IDLE(0.42f, false), LISTENING(0.78f, true), THINKING(1.85f, true),
    EXECUTING(2.45f, true), WAITING_CONFIRMATION(0.22f, true),
    SPEAKING(1.12f, true), ERROR(0.18f, true)
}

object OrbActivityStateLogic {
    fun fromStatus(status: String): OrbActivityState {
        val s = status.trim().lowercase()
        return when {
            s.isEmpty() -> OrbActivityState.IDLE
            listOf("等你确认", "等待确认", "请确认", "待授权").any { it in s } -> OrbActivityState.WAITING_CONFIRMATION
            listOf("倾听", "聆听", "正在听", "在听", "识别语音").any { it in s } -> OrbActivityState.LISTENING
            listOf("朗读", "正在说", "语音回复", "播报中").any { it in s } -> OrbActivityState.SPEAKING
            listOf("失败", "出错", "错误", "异常").any { it in s } -> OrbActivityState.ERROR
            listOf("执行", "操作中", "正在打开", "正在点击", "任务运行").any { it in s } -> OrbActivityState.EXECUTING
            listOf("处理中", "思考", "生成中", "正在生成").any { it in s } -> OrbActivityState.THINKING
            else -> OrbActivityState.IDLE
        }
    }
}

/**
 * Floating dot panel state retention rules (pure, unit-testable):
 * When the user sends a message from PANEL mode, the overlay must stay in PANEL
 * mode with its canonical size, position, header, voice/send/expand/close controls
 * intact instead of switching to WAKE mode and hiding the panel layout.
 */
object FloatingPanelStateLogic {
    fun shouldStayInPanelOnSend(originModeName: String, keepPanelGeometry: Boolean): Boolean =
        keepPanelGeometry || originModeName == "PANEL"

    fun resolvePostSendModeName(originModeName: String, keepPanelGeometry: Boolean): String =
        if (shouldStayInPanelOnSend(originModeName, keepPanelGeometry)) "PANEL" else "WAKE"

    fun shouldSyncReplyToPanel(currentModeName: String, keepPanelGeometry: Boolean): Boolean =
        currentModeName == "PANEL" || keepPanelGeometry
}
