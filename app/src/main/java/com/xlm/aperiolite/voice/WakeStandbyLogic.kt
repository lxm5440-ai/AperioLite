package com.xlm.aperiolite.voice

import android.speech.SpeechRecognizer

// 从 WakeService.kt 拆出（2026-12-24 攒批）：待命纯逻辑，包名与签名不变。
/**
 * 待命状态纯逻辑（可单测）：心跳重建、让开残留、状态文案。
 * 规则来自真机卡住推断：让开标志没跟上、挂断没人拉起、
 * 待命线程死了没人发现。
 */
object WakeStandbyLogic {
    /**
     * 识别报错的收尾分类（finishCheck 的 falseKind）：
     * 只有「没匹配/说话超时」才算没喊对——听到说话记 2（轻罚），
     * 没听到记 1（噪声误触发）。其余一律 3（识别器故障不惩罚）：
     * 联网/服务端/语言不支持（12/13）/权限/麦克风/忙/未知码
     * 都不是用户或环境声的错。旧版未知码落 else 记 1，
     * 引擎连环报 12 就连环惩罚、门限翻倍「歇一会儿」。
     */
    fun errorFinishKind(error: Int, speechHeard: Boolean): Int =
        when (error) {
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                if (speechHeard) 2 else 1
            else -> 3
        }

    /**
     * 识别器故障连环的屏蔽时长：第一次只屏蔽 4 秒（网络抖动
     * 马上重喊就能进，不「歇一会儿」）；连环故障说明引擎真
     * 连不上/不支持中文，逐次拉长到 30 秒封顶，停掉环境声
     * 每停顿一次就启动一轮报错的连环响。只屏蔽不抬门限，
     * 屏蔽过后正常音量喊仍能触发；关开开关/重置清零。
     */
    fun faultBlankMs(consecutiveFaults: Int): Long = when {
        consecutiveFaults <= 1 -> 4_000L
        consecutiveFaults == 2 -> 10_000L
        consecutiveFaults == 3 -> 20_000L
        else -> 30_000L
    }

    /** 现在能不能待命：运行中、没在确认、没通话让开、
     *  抑制期过了、打断监听没占麦，缺一不可。 */
    fun canStandby(running: Boolean, checking: Boolean,
                   heldForCall: Boolean, suppressUntil: Long,
                   bargeBlocked: Boolean, now: Long,
                   sessionHeld: Boolean = false): Boolean =
        running && !checking && !heldForCall && !bargeBlocked &&
            !sessionHeld && now >= suppressUntil

    /** 确认识别卡死：checking 置位超过上限还没收尾。
     *  正常一轮最长约 9 秒（看门狗）/唤醒后听指令 8 秒，
     *  20 秒还没完必是回调全丢或窗销毁没人收尾。 */
    const val CHECKING_STUCK_MS = 20_000L
    fun isCheckingStuck(checking: Boolean, checkingSince: Long,
                        now: Long): Boolean =
        checking && checkingSince > 0L &&
            now - checkingSince > CHECKING_STUCK_MS

    /** 恢复待命时要不要拉起服务：实例不在/没在跑、没通话
     *  让开、且用户开着唤醒开关才拉；用户自己关的不拉。 */
    fun resumeNeedsServiceStart(instancePresent: Boolean,
                                running: Boolean,
                                heldForCall: Boolean,
                                wakeDesired: Boolean): Boolean =
        wakeDesired && !heldForCall && (!instancePresent || !running)

    /** 强制另起待命线程：旧线程活着但心跳超时两倍还没帧
     *  （read 卡死不返回，stop 也逼不出来），且无帧进展的
     *  强制次数没到上限。普通重建（线程已死/心跳刚超时）
     *  不走强制，先等旧线程自己退出。 */
    const val FORCE_REBUILD_AFTER_MS = 20_000L
    const val MAX_FORCE_REBUILDS = 3
    fun shouldForceRebuild(threadAlive: Boolean, lastFrameAt: Long,
                           standbyStartedAt: Long, now: Long,
                           forceCount: Int): Boolean {
        if (!threadAlive || forceCount >= MAX_FORCE_REBUILDS)
            return false
        val reference = maxOf(lastFrameAt, standbyStartedAt)
        return reference > 0L &&
            now - reference > FORCE_REBUILD_AFTER_MS
    }

    /** 让开宽限：hold 后保活服务接上要一小会儿，宽限内不清。 */
    const val STALE_HOLD_GRACE_MS = 15_000L
    /** 心跳超时：该待命却这么久没读到帧，判定线程死/读卡住。 */
    const val HEARTBEAT_TIMEOUT_MS = 10_000L

    /** 让开标志挂着、又没有真通话、且过了宽限 = 卡住的残留。 */
    fun isStaleHold(held: Boolean, heldAt: Long,
                    callActive: Boolean, now: Long): Boolean =
        held && !callActive && heldAt > 0L &&
            now - heldAt > STALE_HOLD_GRACE_MS

    /**
     * 该待命时是否要重建：线程不在了直接重建；线程在但心跳
     * 超时（且待命已启动超过超时窗，给启动留时间）也重建。
     */
    fun shouldRebuild(shouldStandby: Boolean, threadAlive: Boolean,
                      lastFrameAt: Long, standbyStartedAt: Long,
                      now: Long): Boolean {
        if (!shouldStandby) return false
        if (!threadAlive) return true
        val reference = maxOf(lastFrameAt, standbyStartedAt)
        return reference > 0L && now - reference > HEARTBEAT_TIMEOUT_MS
    }

    /** 通知栏状态一句话。 */
    fun stateLabel(running: Boolean, checking: Boolean,
                   heldForCall: Boolean, suppressUntil: Long,
                   penaltyUntil: Long, threadAlive: Boolean,
                   now: Long, sessionHeld: Boolean = false,
                   bargeBlocked: Boolean = false): String = when {
        heldForCall -> "通话占用，待命让开"
        checking -> "确认中"
        !running -> "启动中"
        // 会话/插话占用与待命低功耗监听分清明示：前者是
        // 正在听/答，后者只是听唤醒词，结束自动回待命
        sessionHeld -> "会话听/答中，待命让开"
        bargeBlocked -> "插话监听中，待命让开"
        suppressUntil > now -> "暂停到" + clock(suppressUntil)
        penaltyUntil > now -> "歇一会儿到" + clock(penaltyUntil)
        !threadAlive -> "待命重建中"
        else -> "待命低功耗听唤醒词"
    }

    private fun clock(at: Long): String {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = at
        return "%02d:%02d".format(
            c.get(java.util.Calendar.HOUR_OF_DAY),
            c.get(java.util.Calendar.MINUTE))
    }
}

/** Post-voice restoration and wake-suppression guards (pure, unit-testable). */
object VoiceExitGuard {
    enum class ReturnTarget {
        FLOATING_PANEL,
        PREVIOUS_APP
    }

    /** Prevent background wake detection from silently restarting when the user disabled it. */
    fun shouldAutoStartStandby(
        wakeDesired: Boolean,
        userDisabledWake: Boolean,
        isVoiceSessionActive: Boolean,
        hasMicPermission: Boolean
    ): Boolean = wakeDesired && !userDisabledWake && !isVoiceSessionActive && hasMicPermission

    /** Always return to the floating panel if it was open before voice; otherwise restore previous app. */
    fun returnTargetAfterVoice(wasFloatingPanelOpen: Boolean): ReturnTarget =
        if (wasFloatingPanelOpen) ReturnTarget.FLOATING_PANEL else ReturnTarget.PREVIOUS_APP
}
