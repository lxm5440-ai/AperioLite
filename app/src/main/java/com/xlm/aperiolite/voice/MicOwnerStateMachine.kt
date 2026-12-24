package com.xlm.aperiolite.voice

/**
 * 唤醒单麦所有者状态机（纯逻辑可单测，2026-12-24 融合重写
 * 外壳攒批）：全进程同一时刻只有一个麦克风所有者。
 *
 * 以前互斥靠散落标志各判各的（通话布尔/会话令牌/插话计数/
 * 15 秒暂停租约/checking 原子位），每条路只查自己记得的那
 * 几项，漏查一项就是双开占麦或二次唤不醒：
 * - 待命触发 CAS 置位后只复核通话，会话/插话刚抢麦的竞态
 *   窗里照样启动确认识别/弹底部窗，和会话识别器双开；
 * - resumeStandby 无条件清暂停租约+误触发惩罚，会话中途
 *   谁顺手调一次，别人的让开租约就没了；
 * - 通话让开是布尔，保活服务孤儿自停的 release 能把真
 *   通话的让开一起放掉，待命回来抢通话的麦。
 * 现在所有「能不能待命/能不能进确认/能不能恢复」都先组
 * 快照过这里一处判定，接线处只执行判定结果。
 */
enum class MicOwner { NONE, STANDBY, CHECKING, SESSION, BARGE, CALL }

/** 要进单麦仲裁的入口：真开麦的（听一句/声纹录入/确认
 *  识别/待命）和只持有让开+插话监听的（生成/朗读/等
 *  确认——本身不开麦，但待命不许回来、插话要能进来）。 */
enum class MicEntry {
    STANDBY, CHECKING, SESSION_LISTEN, VOICEPRINT,
    GENERATING, SPEAKING, WAITING_CONFIRM, CALL
}

object MicOwnerStateMachine {

    /** 一瞬间各所有者的占用快照。[suppressUntil] 是暂停租约
     *  （打字/唤醒交接的短让开），[checking] 是唤醒确认识别。 */
    data class Snapshot(
        val call: Boolean,
        val session: Boolean,
        val barge: Boolean,
        val checking: Boolean,
        val suppressUntil: Long = 0L,
        val now: Long = 0L,
        // 持有会话让开的令牌数：区分「自己会话续听」和
        // 「别人会话占着、新入口又来开麦」
        val sessionOwnerCount: Int = if (session) 1 else 0
    ) {
        /** 当前所有者：通话最高；插话录音是会话的子状态，
         *  录音中报 BARGE（真占麦的是它），没录音报 SESSION；
         *  确认识别只在没人抢时才是所有者。 */
        val owner: MicOwner
            get() = when {
                call -> MicOwner.CALL
                barge -> MicOwner.BARGE
                session -> MicOwner.SESSION
                checking -> MicOwner.CHECKING
                now < suppressUntil -> MicOwner.SESSION
                else -> MicOwner.STANDBY
            }
    }

    /** 待命能不能录音听唤醒词：五门全开才行。 */
    fun canStandby(running: Boolean, s: Snapshot): Boolean =
        running && !s.call && !s.session && !s.barge &&
            !s.checking && s.now >= s.suppressUntil

    /**
     * 待命触发后能不能进确认识别/弹底部窗：触发帧读完到
     * CAS 置位之间，会话/插话/通话可能刚抢麦（用户点再说
     * 一句、生成开始插话监听、来电进通话），租约也可能刚
     * 被打字暂停续上。任一成立就放弃这一轮唤醒，不双开、
     * 不把正在用的会话顶掉；用户真想唤醒，当前会话结束
     * 待命回来再喊即可。
     */
    fun canStartChecking(s: Snapshot): Boolean =
        !s.call && !s.session && !s.barge &&
            s.now >= s.suppressUntil

    /**
     * resumeStandby 能不能真清状态（暂停租约/惩罚/防重复窗）
     * 并拉待命回来：还有所有者占麦时 resume 只能是空转，
     * 清了别人的租约就是给双开开门。最后一个所有者释放
     * 的那次 resume 才放行，二次唤醒靠它。
     */
    fun resumeAllowed(s: Snapshot): Boolean =
        !s.call && !s.session && !s.barge && !s.checking

    /**
     * 通话让开能不能放：真通话还在（保活挂断回调还在）时，
     * 任何 release 都不许放——保活服务被系统单杀/孤儿自停
     * 的收尾 release 不能把主界面真通话的让开放掉。挂断
     * 路径先清挂断回调再 release，不受影响。
     */
    fun callReleaseAllowed(callReallyActive: Boolean): Boolean =
        !callReallyActive

    /**
     * 全入口仲裁（2026-12-24 缺口修）：手动语音/打字朗读、
     * 声纹录入、助手面板以前在状态机外各开各的——声纹录
     * 入只让待命让开，底部窗/主界面会话正听/生成时照样
     * 开录音双开；手动语音不查确认识别/别人会话就开识别
     * 器。现在开麦/持有前先过这里：
     * - 声纹录入最严：通话/会话/插话/确认任一占麦就拒，
     *   明说稍后再录，不双开录到空；
     * - 听一句（手动/面板/小窗）：通话/确认识别占麦拒；
     *   别人会话持有且自己没持有拒（自己会话续听/交接
     *   中自己已持有放行）；插话录音是自己会话的子状态，
     *   自己持有插话令牌时转听放行，别人的插话录音拒；
     * - 生成/朗读/等确认只持有让开不开麦：永远放行持有
     *   （多会话各持各的令牌，待命等全部释放），插话
     *   录音另由 bargeInterruptible 判定同一时刻一路；
     * - 通话最高：进通话由通话路整段让开+掐确认轮，
     *   这里不拦。
     * [selfSessionHeld] 自己令牌已持有会话让开；
     * [selfBargeHeld] 自己令牌已持有插话监听。
     */
    fun entryAllowed(entry: MicEntry, s: Snapshot,
                     selfSessionHeld: Boolean = false,
                     selfBargeHeld: Boolean = false): Boolean =
        when (entry) {
            MicEntry.STANDBY -> canStandby(true, s)
            MicEntry.CHECKING -> canStartChecking(s)
            MicEntry.VOICEPRINT ->
                !s.call && !s.session && !s.barge && !s.checking
            MicEntry.SESSION_LISTEN ->
                !s.call && !s.checking &&
                    (!s.session || selfSessionHeld) &&
                    (!s.barge || selfBargeHeld)
            MicEntry.GENERATING, MicEntry.SPEAKING,
            MicEntry.WAITING_CONFIRM, MicEntry.CALL -> true
        }

    /**
     * 插话监听能不能录音听插话：生成/朗读/等确认任一
     * 进行且识别器没在听才录。旧判定只认生成/朗读，
     * 等确认时确认提示念完监听就停，用户说「确认」
     * 没人听（确认听一轮报错后更是断档），只能点按钮。
     */
    fun bargeInterruptible(listening: Boolean, busy: Boolean,
                           speaking: Boolean,
                           waitingConfirm: Boolean): Boolean =
        !listening && (busy || speaking || waitingConfirm)
}

/**
 * 答完续听 5 秒无话结束判定（纯逻辑可单测，用户定死）：
 * 旧版开麦时排一个 5 秒一次性计时，到点只看临时文字空不
 * 空——用户 4.9 秒开口、临时文字还没回来就被结束；临时
 * 文字有了又永远不结束（计时已消费、没人重排），识别器
 * 卡住时会话无限占麦。现在按最后真说话活动算：
 * - 没出过临时文字：开麦满 5 秒且最近 1.5 秒没说话活动
 *   （开始说话/音量）才结束；刚开口就复检等临时文字，
 *   环境噪声刷活动最多拖到开麦后 20 秒硬结束；
 * - 出过临时文字：最后一次临时文字更新满 5 秒还没说完
 *   （正常静默 1.2 秒识别器就收尾了）判定卡住，结束释放。
 */
object FollowUpSilenceLogic {
    const val SILENCE_MS = 5_000L
    const val ACTIVITY_GRACE_MS = 1_500L
    const val HARD_CAP_MS = 20_000L
    /** 朗读等念完再续听的上限：TTS 卡住 isSpeaking 永远
     *  为真时不无限轮询占着会话持有，超限结束恢复待命。 */
    const val MAX_SPEAK_WAIT_MS = 600_000L

    sealed class Decision {
        object End : Decision()
        data class Recheck(val delayMs: Long) : Decision()
    }

    fun decide(now: Long, listenStartedAt: Long,
               lastPartialAt: Long, lastActivityAt: Long): Decision {
        if (listenStartedAt <= 0L) return Decision.End
        if (lastPartialAt > 0L) {
            val idle = now - lastPartialAt
            return if (idle >= SILENCE_MS) Decision.End
            else Decision.Recheck(SILENCE_MS - idle)
        }
        val listened = now - listenStartedAt
        if (listened >= HARD_CAP_MS) return Decision.End
        if (listened < SILENCE_MS)
            return Decision.Recheck(SILENCE_MS - listened)
        val sinceActivity = now - maxOf(lastActivityAt, listenStartedAt)
        return if (sinceActivity >= ACTIVITY_GRACE_MS) Decision.End
        else Decision.Recheck(
            minOf(ACTIVITY_GRACE_MS - sinceActivity,
                HARD_CAP_MS - listened).coerceAtLeast(100L))
    }

    /**
     * 续听链开麦时刻：答完第一轮续听定死，静默报错/回声
     * 丢弃的重试轮共用同一时刻，不被重试刷新把 5 秒拖成
     * 两三轮识别超时。[newChain]=true 是新一轮答完续听/
     * 插话转听，重新起算；旧链时刻已过硬上限是残留，
     * 也重新起算，不一开麦就误结束。
     */
    fun chainStart(existingStartAt: Long, now: Long,
                   newChain: Boolean): Long =
        if (newChain || existingStartAt <= 0L ||
            now - existingStartAt >= HARD_CAP_MS) now
        else existingStartAt

    /** 等朗读念完是否已超上限（speakWaitSince=0 还没开始等）。 */
    fun speakWaitExpired(now: Long, speakWaitSince: Long): Boolean =
        speakWaitSince > 0L && now - speakWaitSince > MAX_SPEAK_WAIT_MS
}
