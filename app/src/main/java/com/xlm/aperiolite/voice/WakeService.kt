package com.xlm.aperiolite.voice

import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.ServiceGuard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import androidx.core.app.NotificationCompat
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AudioSourceMemory
import com.xlm.aperiolite.core.InternalIntent
import com.xlm.aperiolite.core.PermissionGuard
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.ui.DisplayRefresh
import com.xlm.aperiolite.ui.FloatingDotService
import com.xlm.aperiolite.ui.showWakePanel
import com.xlm.aperiolite.ui.startWakeListening
import com.xlm.aperiolite.ui.updateWakePartial
import com.xlm.aperiolite.ui.wakeCommandFinal
import com.xlm.aperiolite.ui.WakeLaunchLogic
// 主界面引用走 core.UiBridge 契约，不 import 界面类
import com.xlm.aperiolite.core.UiBridge

/**
 * 唤醒「小欧小欧」。
 *
 * 离线唤醒待命（用户 2026-12-17 改定装入 sherpa-onnx，
 * 包大小先不管、先稳再优化）：待命录音每帧喂本机流式
 * 关键词模型（OfflineWake）边听边判，命中才唤醒——待命
 * 阶段不联网、不启动系统识别器、没有提示音，根治在线
 * 路线在真机上没完没了启动识别又失败的连环响。离线引擎
 * 建不起来才退回旧待命（本机 VAD 筛人声+系统在线确认
 * 识别，断网明说不启动识别器）。唤醒后听指令仍走底部窗
 * 在线识别，通话/语音输入不动。
 * 待命按 AP1 的做法：AudioRecord(MIC) 本机听，不请求音频焦点、
 * 不切蓝牙通话通道，耳机放歌不受影响。只有听到有人说话
 * （音量门限），才短暂启动系统识别确认是不是唤醒词，
 * 识别完立刻释放并恢复待命。
 */
class WakeService : Service() {
    companion object {
        private const val NOTIFICATION_ID = 7
        private const val RECOVERY_NOTIFICATION_ID = 72
        internal const val ACTION_PAUSE = "com.xlm.aperiolite.WAKE_PAUSE"
        internal const val ACTION_RESET = "com.xlm.aperiolite.WAKE_RESET"
        private const val ACTION_WAKE_RETRY =
            "com.xlm.aperiolite.WAKE_RETRY_PANEL"
        private const val EXTRA_RETRY_CMD = "retry_cmd"

        @Volatile var running = false
        @Volatile private var instance: WakeService? = null

        /**
         * 「通话中，待命让开」是进程级状态，不再存在服务实例里：
         * 通话开始时服务还没起来、或通话中途服务被系统重启，
         * 新实例一启动就先看它，绝不回来抢通话的麦。
         * 以前标志在实例里，服务没起来时 hold 直接什么都不做，
         * 服务重启后标志变回「没让开」，待命抢麦、通话卡在一直听。
         */
        @Volatile var standbyHeldForCall = false
            private set
        @Volatile private var standbyHeldAt = 0L

        /** 待命心跳：待命线程每读到一帧音频就更新（进程级，
         *  实例重启也不丢）。看门狗靠它发现线程死了/读卡住。 */
        @Volatile var lastStandbyFrameAt = 0L
            private set

        /** 两级听计数（本进程）：第一级 VAD 门挡掉的静默帧
         *  vs 放行喂第二级离线模型的帧，设置页明示省电
         *  效果，不假装系统 DSP 唤醒。 */
        @Volatile var gateSkippedFrames = 0L
            private set
        @Volatile var gateFedFrames = 0L
            private set
        @Volatile private var standbyStartedAt = 0L

        /**
         * 会话暂停截止（进程级）：底部窗/主界面听一句、生成、
         * 朗读期间待命让麦。以前只存服务实例字段，服务在会话
         * 中途被系统杀掉再重启，新实例抑制期是 0，待命立刻
         * 回来抢识别器/朗读的麦；resume 时实例不在又直接
         * return 没人拉起服务，停止后第二次唤不醒。暂停/恢复
         * 都先落进程级状态，实例在不在都算数（同通话让开）。
         */
        @Volatile private var sessionPausedUntil = 0L
        private const val SESSION_HOLD_STALE_MS = 15 * 60_000L

        /**
         * 打断监听录音中（进程级）：生成/朗读期间打断监听占麦
         * 听插话，待命必须让开，两路 AudioRecord 同时录待命
         * 那路会被系统静音/卡死。只挡待命、不清会话暂停，
         * 录完放行时会话暂停还在就不恢复，不抢识别器的麦。
         */
        // 插话录音让开按计数：旧一轮录音线程迟到收尾时
        // setBargeBlocked(false) 不能清掉新一轮刚置的让开，
        // 否则待命在插话录音中途回来双开占麦
        private var bargeBlockCount = 0
        @Volatile internal var bargeBlocked = false
            private set

        fun setBargeBlocked(blocked: Boolean) {
            synchronized(this) {
                bargeBlockCount = if (blocked)
                    bargeBlockCount + 1
                else maxOf(0, bargeBlockCount - 1)
                val nowBlocked = bargeBlockCount > 0
                if (bargeBlocked == nowBlocked) return
                bargeBlocked = nowBlocked
            }
            if (!bargeBlocked &&
                MicOwnerStateMachine.resumeAllowed(micSnapshot())) {
                // 插话录音是最后一个所有者：会话释放时
                // resume 被它挡下没清租约，这里补清，待命
                // 马上回来不傻等 15 秒租约（二次唤醒）
                sessionPausedUntil = 0L
                OfflineWake.clearRefractory()
            }
            val inst = instance ?: return
            inst.main.post {
                if (bargeBlocked) {
                    if (!inst.checking.get())
                        runCatching { inst.record?.stop() }
                            .onFailure { AppLog.swallowed("WakeService", it) }
                } else if (running && !inst.checking.get() &&
                    !standbyHeldForCall) {
                    inst.startStandby()
                }
            }
        }

        /**
         * 会话持有待命让开（按令牌计数，见 StandbyHoldOwners）：
         * 底部窗/主界面/助手面板听一句、生成、朗读、等确认
         * 整段持有，结束释放。旧版只有 15 秒暂停租约，长生成/
         * 长朗读/等确认 120 秒时租约到期待命自己回来双开。
         * 持有期间 resumeStandby 也拉不回待命（startStandby
         * 先查持有），最后一个释放才真恢复、马上能再喊。
         */
        private val sessionHolds = StandbyHoldOwners()
        // 单麦仲裁锁：判定+持有原子，防两入口同时双开
        private val micArbiterLock = Any()

        fun holdStandbyForSession(owner: Any) {
            synchronized(micArbiterLock) {
                sessionHolds.acquire(owner, System.currentTimeMillis())
            }
            val inst = instance ?: return
            inst.main.post {
                if (!inst.checking.get())
                    runCatching { inst.record?.stop() }
                        .onFailure { AppLog.swallowed("WakeService", it) }
            }
        }

        fun releaseStandbyForSession(owner: Any, ctx: Context? = null) {
            if (sessionHolds.release(owner)) resumeStandby(ctx)
        }

        /**
         * 会话持有周期续期：只续已持有的令牌（刷新残留
         * 清理的计时），没持有不无中生有新持有——打字
         * 聊天/已结束会话不该被续期路把待命挡住。底部窗
         * 靠 500ms 轮询续期；主界面/助手面板周期调这里，
         * 长生成/长朗读/长听超过 15 分钟不被残留清理
         * 误放待命回来双开占麦。返回是否真续上。
         */
        fun renewStandbyForSession(owner: Any): Boolean {
            if (!sessionHolds.contains(owner)) return false
            sessionHolds.acquire(owner,
                System.currentTimeMillis())
            return true
        }

        fun sessionHeld(): Boolean = sessionHolds.isHeld()

        fun sessionHeldBy(owner: Any) = sessionHolds.contains(owner)

        /** 全入口仲裁后持有：放行才持有，拒绝明说不开麦。 */
        fun tryHoldStandbyForSession(owner: Any, entry: MicEntry,
                                     bargeToken: Any? = null): Boolean {
            val allowed = synchronized(micArbiterLock) {
                val ok = MicOwnerStateMachine.entryAllowed(
                    entry, micSnapshot(),
                    selfSessionHeld = sessionHolds.contains(owner),
                    selfBargeHeld = bargeToken != null &&
                        CallBargeIn.contains(bargeToken))
                if (ok) sessionHolds.acquire(owner, System.currentTimeMillis())
                ok
            }
            if (!allowed) return false
            val inst = instance ?: return true
            inst.main.post {
                if (!inst.checking.get())
                    runCatching { inst.record?.stop() }
                        .onFailure { AppLog.swallowed("WakeService", it) }
            }
            return true
        }

        /** 单麦所有者快照（判定见 MicOwnerStateMachine）：
         *  进程级标志组装，服务实例不在也算数。 */
        internal fun micSnapshot(
            suppressUntil: Long = sessionPausedUntil
        ): MicOwnerStateMachine.Snapshot =
            MicOwnerStateMachine.Snapshot(
                call = standbyHeldForCall,
                session = sessionHolds.isHeld(),
                barge = bargeBlocked,
                checking = instance?.checking?.get() == true,
                suppressUntil = suppressUntil,
                now = System.currentTimeMillis(),
                sessionOwnerCount = sessionHolds.count())

        /** 唤醒确认识别正在听：底部窗/插话监听不许再开
         *  第二路识别/录音和它双开占麦。 */
        fun isChecking(): Boolean =
            instance?.checking?.get() == true

        /** 待命录音线程还活着：插话录音开麦前等它退出，
         *  两路 AudioRecord 不重叠（重叠那路被系统静音）。 */
        fun isStandbyRecording(): Boolean =
            instance?.thread?.isAlive == true && !isChecking()

        /** 底部窗听完/答完/停止/出错后叫待命回来，不等抑制期
         *  自然过期。服务实例不在/没在跑时用 [ctx] 把它拉回来
         *  （唤醒开关开着才拉，用户自己关的不拉），不再静默
         *  放弃——停止后第二次唤不醒的主因之一就是这里。 */
        fun resumeStandby(ctx: Context? = null) {
            // 单麦所有者判定：还有会话/插话/通话/确认占麦时
            // 不许清别人的暂停租约/防重复窗给双开开门，最后
            // 一个所有者释放的那次才真清；但服务实例不在时
            // 拉起服务的路照走（待命启动自己会查所有者让开），
            // 不然插话录音最后退时没人再拉服务、二次唤不醒
            val allowed = MicOwnerStateMachine
                .resumeAllowed(micSnapshot())
            if (allowed) {
                sessionPausedUntil = 0L
                // 用户明确结束上一轮：离线命中防重复窗清掉，
                // 紧接着再喊是新意图，不被 600ms 防重复压掉
                OfflineWake.clearRefractory()
            }
            val inst = instance
            if (inst == null || !running) {
                if (ctx != null && WakeStandbyLogic
                        .resumeNeedsServiceStart(
                            inst != null, running, standbyHeldForCall,
                            PermissionGuard.wakeDesired(ctx)))
                    ensureWakeServiceRunning(ctx.applicationContext)
                // 3 秒复核：服务还没起来再拉一次（同挂断恢复）
                if (ctx != null) Handler(Looper.getMainLooper())
                    .postDelayed({
                        if (!standbyHeldForCall) {
                            ensureWakeServiceRunning(
                                ctx.applicationContext)
                            val cur = instance
                            if (cur != null && running &&
                                !cur.checking.get())
                                cur.main.post { cur.startStandby() }
                        }
                    }, 3000L)
                return
            }
            // 还没轮到待命：不清抑制/惩罚，最后释放者再来
            if (!allowed) return
            inst.main.post {
                if (standbyHeldForCall) return@post
                // 答完/听完的播报尾音、识别提示音别被待命当成说话再触发一轮
                inst.triggerBlankUntil =
                    maxOf(inst.triggerBlankUntil, System.currentTimeMillis() + 150L)
                inst.keepMusicRoute()
                inst.standbySuppressUntil = 0L
                // 答完恢复待命：上一轮失败留下的停顿门控和误触发
                // 惩罚不许挡住用户马上再喊（既定体验）
                inst.awaitingQuietDip = false
                inst.penaltyUntil = 0L
                if (running && !inst.checking.get()) inst.startStandby()
                // 待命线程可能正在退出（刚被 pause 停录音）：稍后再试一次，
                // 不等它自己 5 秒后重启，答完马上能再喊
                inst.main.postDelayed({
                    if (running && !inst.checking.get()) inst.startStandby()
                }, 700L)
            }
        }

        /** 底部窗自己听一句（再说一句/只喊了词）期间待命录音先停，
         *  不抢麦、不重复触发确认识别；听完由 resumeStandby 叫回。
         *  进程级截止先落，实例不在也算数。 */
        fun pauseStandby() {
            sessionPausedUntil = System.currentTimeMillis() + 15000L
            val inst = instance ?: return
            inst.main.post {
                inst.standbySuppressUntil = sessionPausedUntil
                if (!inst.checking.get()) runCatching { inst.record?.stop() }.onFailure { AppLog.swallowed("WakeService", it) }
            }
        }

        /** 通话期间待命整段让开：通话一直听，唤醒再抢麦只会互相打断。
         *  进程级标志先落，实例在不在都算数；挂断时
         *  releaseStandbyForCall 叫回来。 */
        fun holdStandbyForCall() {
            standbyHeldForCall = true
            standbyHeldAt = System.currentTimeMillis()
            val inst = instance ?: return
            inst.main.post {
                if (inst.checking.get()) inst.finishCheck()
                runCatching { inst.record?.stop() }.onFailure { AppLog.swallowed("WakeService", it) }
                inst.updateStandbyNotice("通话一直听，唤醒先让开")
            }
        }

        /**
         * 挂断叫待命回来。以前只在服务实例还在、running 为真时才恢复，
         * 通话期间服务被杀过，挂断就没人把它拉起来，唤醒一直不回来。
         * 现在：进程级标志先清；唤醒开关开着但服务没在跑就重新启动；
         * 3 秒后再核对一次，还没回来再拉一次（不靠用户关开开关）。
         */
        fun releaseStandbyForCall(ctx: Context? = null) {
            // 真通话还在时不许放让开：保活服务被系统单杀/
            // 孤儿自停的收尾 release 不能把主界面真通话的
            // 让开放掉，待命回来抢通话的麦（挂断路径先清
            // 挂断回调再 release，不受影响）
            if (!MicOwnerStateMachine.callReleaseAllowed(
                    CallKeepAliveService.isCallActive())) return
            standbyHeldForCall = false
            standbyHeldAt = 0L
            // 会话/插话还占麦时不清暂停租约，待命由它们的
            // 释放路径叫回，不在这里双开
            if (MicOwnerStateMachine.resumeAllowed(micSnapshot())) {
                sessionPausedUntil = 0L
                OfflineWake.clearRefractory()
            }
            val app = ctx?.applicationContext
            val inst = instance
            if (inst != null) {
                inst.main.post {
                    inst.triggerBlankUntil =
                        maxOf(inst.triggerBlankUntil,
                            System.currentTimeMillis() + 200L)
                    inst.keepMusicRoute()
                    inst.standbySuppressUntil = 0L
                    if (running && !inst.checking.get()) inst.startStandby()
                    inst.main.postDelayed({
                        if (running && !inst.checking.get() &&
                            !standbyHeldForCall) inst.startStandby()
                    }, 700L)
                }
            }
            if (app != null) {
                ensureWakeServiceRunning(app)
                Handler(Looper.getMainLooper()).postDelayed({
                    // 3 秒复核：服务还没起来/待命还没听上，再拉一次；
                    // 又进新通话（标志重新置上）就不许拉
                    if (!standbyHeldForCall) {
                        ensureWakeServiceRunning(app)
                        val cur = instance
                        if (cur != null && running && !cur.checking.get())
                            cur.main.post { cur.startStandby() }
                    }
                }, 3000L)
            }
        }

        /** 唤醒开关开着、服务却没在跑：重新启动（挂断恢复/重置共用）。
         *  用户自己关的唤醒（desired=false）绝不拉起。 */
        private fun ensureWakeServiceRunning(app: Context) {
            if (standbyHeldForCall) return
            if (!PermissionGuard.wakeDesired(app)) return
            if (running && instance != null) return
            runCatching {
                app.startForegroundService(
                    Intent(app, WakeService::class.java))
            }.onFailure { AppLog.swallowed("WakeService", it) }
        }

        /** 用户关窗/点暂停时掐掉这一轮确认识别，
         *  不让它听完又把窗弹回来；随后立刻恢复待命。
         *  实例不在/没在跑同样用 [ctx] 拉回服务，不静默放弃。 */
        fun cancelWakeSession(ctx: Context? = null) {
            val inst = instance
            if (inst == null || !running) {
                // 没确认轮可掐：无人占麦才清租约+拉回服务，
                // 会话还占着就等它的释放路径叫待命回来
                if (MicOwnerStateMachine.resumeAllowed(
                        micSnapshot())) {
                    sessionPausedUntil = 0L
                    OfflineWake.clearRefractory()
                    if (ctx != null && WakeStandbyLogic
                            .resumeNeedsServiceStart(
                                inst != null, running,
                                standbyHeldForCall,
                                PermissionGuard.wakeDesired(ctx)))
                        ensureWakeServiceRunning(
                            ctx.applicationContext)
                }
                return
            }
            inst.main.post {
                // 掐确认轮照做；清租约/惩罚/拉待命只在掐完
                // 无人占麦时，会话持有还在（关窗路径随后
                // releaseMicSession 放持有）不许提前清
                if (inst.checking.get()) inst.finishCheck()
                if (!MicOwnerStateMachine.resumeAllowed(
                        micSnapshot())) return@post
                sessionPausedUntil = 0L
                OfflineWake.clearRefractory()
                inst.triggerBlankUntil =
                    maxOf(inst.triggerBlankUntil, System.currentTimeMillis() + 200L)
                inst.keepMusicRoute()
                inst.standbySuppressUntil = 0L
                inst.awaitingQuietDip = false
                inst.penaltyUntil = 0L
                if (running && !standbyHeldForCall) inst.startStandby()
                inst.main.postDelayed({
                    if (running && !inst.checking.get() &&
                        !standbyHeldForCall) inst.startStandby()
                }, 700L)
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())

    /** 低频结构化日志：只记状态跳转/错误码/引擎包名，
     *  绝不记音频与识别正文。静默失败（建识别器失败、录音起不来、
     *  换引擎、静音没恢复）靠它在 logcat 里定位，不再靠猜。 */
    private fun wakeLog(event: String, detail: String = "",
                        warn: Boolean = false) {
        val msg = if (detail.isEmpty()) "event=$event"
            else "event=$event $detail"
        if (warn) Log.w("AP2Wake", msg) else Log.i("AP2Wake", msg)
    }

    // 提示音静音管理抽到 WakeEarconMuteManager（职责单一、可单测判定）
    private val earconMute by lazy {
        WakeEarconMuteManager(applicationContext, main) { event, detail ->
            wakeLog(event, detail, warn = event.endsWith("_failed") ||
                event.endsWith("_skip"))
        }
    }
    private var recognizer: SpeechRecognizer? = null
    // 当前实例绑的识别引擎：网络变了（VPN 开关/失败冷却）要换
    private var recognizerEngine: String? = null
    // record 由待命线程创建/释放、主线程只 stop() 逼 read 返回，
    // 跨线程可见性靠 @Volatile（释放竞态见 onDestroy 注释）
    @Volatile private var record: AudioRecord? = null
    @Volatile internal var thread: Thread? = null
    // 确认识别开关：待命线程触发置位、主线程 finishCheck/暂停清位，
    // 必须原子切换——普通 Boolean 两边同时写会互相覆盖：
    // 暂停刚清掉、待命线程又置位（暂停后还弹窗），或 finishCheck
    // 与新一轮触发交叉把新一轮的 checking 清掉（喊了没反应）。
    // 置位/清位一律 CAS，谁抢到谁负责收尾。
    internal val checking = AtomicBoolean(false)
    @Volatile private var checkGen = 0
    // 识别器每一轮的代次：旧一轮销毁后迟到的 onError/onResults
    // 不能再作用到新一轮（以前没有代次，迟到回调会把刚开始的
    // 确认识别误杀，表现为喊了没反应）。
    @Volatile private var recognizerRoundGen = 0
    @Volatile private var wokeThisCheck = false
    private var wakeCard: TextView? = null
    // 唤醒后主界面要听一句：这段时间待命录音不许回来抢麦克风
    @Volatile private var standbySuppressUntil = 0L
    @Volatile private var lastWakeAt = 0L
    private var lastPartialHeard = ""
    // 弱命中复核门：只剩尾音「欧」的临时文字闪一下不唤醒，
    // 连续两次弱命中或最终结果才唤醒（见 WakeWordMatcher.score）
    private val wakeHitGate = WakeWordMatcher.WakeHitGate()
    private var checkRetryCount = 0
    // 引擎报过语言不支持（12/13）后放宽语言参数并记住：
    // 只给偏好不硬指定，后续每轮直接放宽，不先失败一轮
    @Volatile private var languageRelaxed = false
    private var speechBegan = false
    private var recognizerReady = false
    private var checkStartedAt = 0L
    private var recognizerReadyAt = 0L
    private var lastSpeechActivityAt = 0L
    private var wakePanelShown = false
    // 误触发惩罚：识别提示音连环响多半是环境声反复触发确认识别。
    // 失败后短时间抬高门限（喊大声仍能触发），不装聋、也不连环响
    @Volatile private var falseStreak = 0
    @Volatile private var lastFalseAt = 0L
    @Volatile internal var penaltyUntil = 0L
    @Volatile private var penaltyFactor = 1.0
    // 识别提示音/播报尾音屏蔽期：这段时间待命只听不触发。
    // 以前识别结束的提示音从听筒出来又被麦克风听见，立刻再启动一轮
    // 识别、再响一声，自己跟自己连环响，喊唤醒词也挤不进去
    @Volatile private var triggerBlankUntil = 0L
    // 失败后等声音停顿再重新触发（dip 重新布防）：一轮确认识别
    // 失败后，持续的环境声/电视/旁人聊天不许立刻再触发下一轮——
    // 旧版惩罚/屏蔽一过、待命一恢复，同一片持续声音马上再启动
    // 识别，麦克风指示/提示音连环响。等 rms 真掉下去停顿约
    // 120ms（人喊唤醒词前天然有停顿）或贴近大声喊的起始跳变
    // 才重新布防；最长等 25 秒自动布防，不在嘈杂环境装聋到底。
    @Volatile private var awaitingQuietDip = false
    @Volatile private var awaitingQuietDipSince = 0L
    // 识别器故障连环次数（kind=3）：引擎连不上/不支持中文时
    // 环境声每停顿一次就再启动一轮报错，屏蔽期逐次拉长停响；
    // 识别真跑通一轮（kind 0/1/2）或用户重开开关就清零。
    @Volatile private var faultStreak = 0
    @Volatile private var lastFaultAt = 0L
    // 底噪跨待命重启保留：旧版每轮待命线程都从 110 重新学，
    // 确认识别失败回来门限又掉回低位，同一片环境声立刻再触发，
    // 底噪永远学不上去。保留上轮学到的底噪，2 分钟内的直接用；
    // 环境变安静时待命循环里底噪下降很快，不会把人挡在外面。
    @Volatile private var lastNoiseFloor = 110.0
    @Volatile private var lastNoiseFloorAt = 0L
    // 听到真人说话但不是唤醒词的连环次数（电视/旁人聊天）：单独计数，
    // 不和噪声误触发混在一起，免得用户重喊一次就被长惩罚挡住
    @Volatile private var speechFalseStreak = 0
    @Volatile private var lastSpeechFalseAt = 0L
    // 抑制期恢复只排一个延时，防多次调用叠出一串重复恢复
    @Volatile private var suppressScheduledFor = 0L
    // 是否已成功进前台：已在前台时重复 startForeground 失败不杀待命，
    // 没进前台就失败（Android 14 后台重启麦克风前台服务被拒）则停服发恢复通知
    @Volatile private var foregroundStarted = false
    // 差一点触发的上次提示时间（峰值分在 WakeVad.Window 里）
    @Volatile private var lastNearMissNoticeAt = 0L
    // 待命线程还活着时又有人叫 startStandby：记下待重启，旧线程
    // 退出时补拉一次。以前直接 return，旧线程随后退出就没人再拉，
    // 通知还显示待命、实际已经不听了（丢失唤醒）。
    // 确认识别开始时刻：看门狗靠它发现 checking 卡死
    // （回调全丢/窗被销毁没人 finishCheck），超时强制收尾
    // 恢复待命，不让一次卡死把唤醒永久关在门外
    @Volatile private var checkingSince = 0L
    // 强制重建待命的次数与当时心跳：旧线程 read 卡死不返回时
    // 允许另起新线程，但无帧进展最多强起 3 次防线程泄漏
    @Volatile private var forceRebuildCount = 0
    @Volatile private var forceRebuildFrameMark = 0L
    @Volatile private var standbyRestartPending = false
    @Volatile private var standbyRetryScheduled = false
    @Volatile private var standbyFailureStreak = 0
    // 待命线程代次：重置/看门狗重建时递增，旧线程读到下一帧就退出，
    // 不和新线程同时占麦
    @Volatile private var standbyGen = 0
    internal var lastNoticeState = ""

    /** 生效的抑制截止：实例字段与进程级会话暂停取晚的那个，
     *  服务重启后新实例也认会话还没结束，不回来抢麦。 */
    internal fun effectiveSuppressUntil(): Long =
        maxOf(standbySuppressUntil, sessionPausedUntil)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int,
                                startId: Int): Int {
        return try {
            onStartCommandInner(intent, startId)
        } catch (e: Exception) {
            // 入口兜底不崩：还没进前台就抛异常时先真进一次
            // 前台再停服，免得系统到点抛 DidNotStartInTime
            // 把兜底变成崩进程；已在前台只停服发恢复通知
            AppLog.swallowed("WakeService", e)
            if (!foregroundStarted) {
                ServiceGuard.guardUnit("WakeService") {
                    startForegroundSafely(buildStandbyNotice(
                        "唤醒启动异常，点重置恢复"))
                }
            }
            running = false
            ServiceGuard.guardUnit("WakeService") {
                postRecoveryNotice()
            }
            stopSelf(startId)
            START_NOT_STICKY
        }
    }

    private fun onStartCommandInner(intent: Intent?,
                                    startId: Int): Int {
        instance = this
        // Muse 直控指令后台轮询（幂等）：服务活着就能收指令
        com.xlm.aperiolite.core.ApCommand.ensurePolling(this)
        // 待命通知「暂停唤醒」：真关掉并记为用户关的，
        // 权限守护不会再把它拉回来（想用去设置→权限重开）
        // 底部窗没弹出来的通知重试：只重试底部窗，
        // 有悬浮窗权限绝不转拉主界面
        if (intent?.action == ACTION_WAKE_RETRY) {
            if (!PermissionGuard.wakeDesired(this)) {
                running = false
                checking.set(false)
                main.removeCallbacks(standbyWatchdog)
                runCatching { record?.stop() }.onFailure {
                    AppLog.swallowed("WakeService", it)
                }
                destroyRecognizer()
                unmuteEarcon()
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    .onFailure { AppLog.swallowed("WakeService", it) }
                foregroundStarted = false
                stopSelf(startId)
                return START_NOT_STICKY
            }
            val cmd = intent.getStringExtra(EXTRA_RETRY_CMD)
                .orEmpty()
            // 前台服务拉起必须及时进前台，防系统杀服
            running = true
            startForegroundSafely(buildStandbyNotice(
                "底部窗重试中…"))
            wakePrepare()
            if (!tryShowWakePanel(cmd)) wakeFallback(cmd, 1)
            return START_STICKY
        }
        if (intent?.action == ACTION_PAUSE) {
            PermissionGuard.setWakeDesired(this, false)
            running = false
            checking.set(false)
            checkingSince = 0L
            sessionPausedUntil = 0L
            // standbyGen++ 作废旧待命线程：它就算刚过完循环条件
            // 也不能再 CAS 置位触发确认（暂停后还弹窗的来源）
            checkGen++; recognizerRoundGen++; standbyGen++
            wakeLog("pause")
            wokeThisCheck = false
            runCatching { record?.stop() }.onFailure { AppLog.swallowed("WakeService", it) }
            destroyRecognizer()
            unmuteEarcon()
            main.removeCallbacks(standbyWatchdog)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }.onFailure { AppLog.swallowed("WakeService", it) }
            foregroundStarted = false
            stopSelf()
            return START_NOT_STICKY
        }
        // 唤醒词常驻监听已下线：旧版 sticky 服务、通知重试或重置
        // 都不能绕过用户当前关闭状态重新占用麦克风。
        if (!PermissionGuard.wakeDesired(this)) {
            running = false
            checking.set(false)
            main.removeCallbacks(standbyWatchdog)
            runCatching { record?.stop() }.onFailure {
                AppLog.swallowed("WakeService", it)
            }
            destroyRecognizer()
            unmuteEarcon()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                .onFailure { AppLog.swallowed("WakeService", it) }
            foregroundStarted = false
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // 待命通知「重置」：状态标志全清、待命重建，不用进设置
        // 也不用强制停止。真通话还在（保活回调在）就保留让开，
        // 不抢通话的麦；没真通话的让开标志是卡住的残留，一并清掉
        if (intent?.action == ACTION_RESET) {
            PermissionGuard.setWakeDesired(this, true)
            val nm0 = getSystemService(NotificationManager::class.java)
            nm0.createNotificationChannel(NotificationChannel(
                "ap2_wake", "Aperio 唤醒", NotificationManager.IMPORTANCE_LOW))
            running = true
            resetStandbyState()
            if (!startForegroundSafely(buildStandbyNotice(
                    if (standbyHeldForCall) "已重置，通话中先让开"
                    else "已重置，待命重建中"))) {
                running = false
                postRecoveryNotice()
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ensureRecognizer()
            scheduleStandbyWatchdog()
            main.postDelayed({ startStandby() }, 300L)
            main.postDelayed({ startStandby() }, 1000L)
            return START_STICKY
        }
        // 让开标志挂了很久又没有真通话（挂断没走完/通话对象没了）：
        // 是卡住的残留，清掉免得唤醒永远让开。刚 hold 的几秒内
        // 保活服务还没接上，不许误清（isStaleHold 留了宽限）
        if (WakeStandbyLogic.isStaleHold(
                standbyHeldForCall, standbyHeldAt,
                CallKeepAliveService.isCallActive(),
                System.currentTimeMillis())) {
            standbyHeldForCall = false
            standbyHeldAt = 0L
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(
            "ap2_wake", "Aperio 唤醒", NotificationManager.IMPORTANCE_LOW))
        // Android 14 起系统重启服务时从后台调麦克风前台服务会被拒并抛异常，
        // 以前没包 try/catch 会直接崩；失败就停服+发一条点开重开的恢复通知
        running = true
        if (!startForegroundSafely(buildStandbyNotice(
                if (standbyHeldForCall) "通话一直听，唤醒先让开"
                else "低功耗听唤醒词，说「小欧小欧」唤醒"))) {
            running = false
            postRecoveryNotice()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // 上次识别中途被杀可能留下媒体静音，启动时先恢复；
        // 正在确认识别中途被重复启动则别打断本轮静音
        if (!checking.get()) unmuteEarcon()
        // 预建识别器：喊唤醒词那一刻再建要等绑定，尾音都过去了
        ensureRecognizer()
        // 离线唤醒引擎后台预载：模型加载别堵待命线程第一帧，
        // 喊词时已经边听边判；失败只记账，待命自动退回在线
        AppExecutors.launch("offline-wake-preload") {
            val store = runCatching { Store(applicationContext) }
                .getOrNull()
            if (store?.wakeOfflineEnabled != false) {
                OfflineWake.ensure(applicationContext,
                    store?.wakeSensitivity ?: 1)
            }
        }
        // 已经在跑也重新拉一次待命：以前 running=true 就直接返回，
        // 待命线程死了/被惩罚挡住时用户再开开关、守护再拉都毫无反应。
        // 显式启动视为用户想用，清掉误触发惩罚和屏蔽期
        falseStreak = 0
        speechFalseStreak = 0
        penaltyUntil = 0L
        triggerBlankUntil = 0L
        awaitingQuietDip = false
        faultStreak = 0
        keepMusicRoute()
        scheduleStandbyWatchdog()
        startStandby()
        main.postDelayed({ startStandby() }, 900L)
        return START_STICKY
    }

    /** 重置：所有状态标志清零、旧待命线程作废、识别器销毁重建。
     *  真通话还在时保留让开（不抢麦），其余一律清。 */
    private fun resetStandbyState() {
        checking.set(false)
        checkingSince = 0L
        checkGen++; recognizerRoundGen++; standbyGen++
        wokeThisCheck = false
        standbySuppressUntil = 0L
        sessionPausedUntil = 0L
        forceRebuildCount = 0
        forceRebuildFrameMark = 0L
        suppressScheduledFor = 0L
        triggerBlankUntil = 0L
        awaitingQuietDip = false
        faultStreak = 0
        lastNoiseFloor = 110.0
        lastNoiseFloorAt = 0L
        penaltyUntil = 0L
        penaltyFactor = 1.0
        falseStreak = 0
        speechFalseStreak = 0
        standbyFailureStreak = 0
        standbyRestartPending = false
        standbyRetryScheduled = false
        lastStandbyFrameAt = 0L
        standbyStartedAt = 0L
        if (!CallKeepAliveService.isCallActive()) {
            standbyHeldForCall = false
            standbyHeldAt = 0L
        }
        runCatching { record?.stop() }.onFailure { AppLog.swallowed("WakeService", it) }
        destroyRecognizer()
        unmuteEarcon()
        // 重置连离线引擎一起清：失败冷却清掉立刻重试，
        // 下次待命重新建，不用等 10 分钟冷却
        OfflineWake.resetAll()
        wakeLog("reset", "heldForCall=$standbyHeldForCall")
    }

    /**
     * 待命心跳看门狗（每 5 秒）：该待命时待命线程死了、或超过
     * 10 秒没读到音频帧（录音被系统抢走/读卡住），就重建录音，
     * 不再靠「5 秒后重启」那一条路——重启条件被标志位卡住时
     * 以前就一直不回来，通知还显示待命。顺带清卡住的让开残留、
     * 状态变了刷新通知文字。
     */
    private val standbyWatchdog = object : Runnable {
        override fun run() {
            ServiceGuard.guardUnit("WakeService") { runInner() }
            if (running) main.postDelayed(this, 5000L)
        }

        private fun runInner() {
            if (!running) return
            val now = System.currentTimeMillis()
            if (WakeStandbyLogic.isStaleHold(
                    standbyHeldForCall, standbyHeldAt,
                    CallKeepAliveService.isCallActive(), now)) {
                standbyHeldForCall = false
                standbyHeldAt = 0L
                standbySuppressUntil = 0L
                sessionPausedUntil = 0L
                updateStandbyNotice("通话已结束，唤醒恢复待命")
                startStandby()
            }
            // 确认识别卡死（回调全丢/窗销毁没人收尾）：强制
            // finishCheck 恢复待命，不让 checking 永久挡住再喊
            if (WakeStandbyLogic.isCheckingStuck(
                    checking.get(), checkingSince, now)) {
                wakeLog("checking_stuck_recover",
                    "sinceMs=${now - checkingSince}", warn = true)
                finishCheck(0)
                updateStandbyNotice("唤醒确认卡住已恢复，再喊「小欧小欧」")
            }
            // 会话持有残留兜底：持有者漏释放超过 15 分钟清掉，
            // 不让待命永久让开（正常会话结束路径都会释放）
            if (sessionHolds.pruneStale(now, SESSION_HOLD_STALE_MS) > 0) {
                wakeLog("session_hold_stale_pruned", warn = true)
                if (!sessionHolds.isHeld()) startStandby()
            }
            val shouldStandby = MicOwnerStateMachine.canStandby(
                running, micSnapshot(effectiveSuppressUntil())) &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
            if (WakeStandbyLogic.shouldRebuild(
                    shouldStandby = shouldStandby,
                    threadAlive = thread?.isAlive == true,
                    lastFrameAt = lastStandbyFrameAt,
                    standbyStartedAt = standbyStartedAt,
                    now = now)) {
                // 心跳有进展就清强制重建计数
                if (lastStandbyFrameAt > forceRebuildFrameMark) {
                    forceRebuildCount = 0
                    forceRebuildFrameMark = lastStandbyFrameAt
                }
                val force = WakeStandbyLogic.shouldForceRebuild(
                    threadAlive = thread?.isAlive == true,
                    lastFrameAt = lastStandbyFrameAt,
                    standbyStartedAt = standbyStartedAt,
                    now = now, forceCount = forceRebuildCount)
                if (thread?.isAlive == true && !force &&
                    now - maxOf(lastStandbyFrameAt,
                        standbyStartedAt) >
                        WakeStandbyLogic.FORCE_REBUILD_AFTER_MS) {
                    // 旧线程 read 卡死且强制重建已到上限：明说，
                    // 不再每 5 秒另起线程泄漏；点重置可恢复
                    updateStandbyNotice(
                        "待命录音卡住，通知栏点「重置」恢复唤醒")
                } else {
                    // 旧线程作废+停录音逼它退出，再补拉新待命；
                    // read 卡死不返回的旧线程靠 force 另起新线程
                    // （旧代次作废，它醒来自己退出不抢麦）
                    standbyGen++
                    standbyRestartPending = true
                    standbyRetryScheduled = false
                    suppressScheduledFor = 0L
                    runCatching { record?.stop() }.onFailure { AppLog.swallowed("WakeService", it) }
                    wakeLog("standby_rebuild",
                        "threadAlive=${thread?.isAlive == true} " +
                            "force=$force", warn = true)
                    updateStandbyNotice("待命中断，正在重建")
                    if (force) {
                        forceRebuildCount++
                        forceRebuildFrameMark = lastStandbyFrameAt
                    }
                    main.postDelayed({ startStandby(force) }, 700L)
                }
            } else if (currentStateLabel() != lastNoticeState) {
                // 状态变了（进/出确认、暂停到期等）刷新通知，
                // 不每 5 秒刷一次打扰
                updateStandbyNotice(
                    if (standbyHeldForCall) "通话一直听，唤醒先让开"
                    else "低功耗听唤醒词，说「小欧小欧」唤醒")
            }
        }
    }

    private fun scheduleStandbyWatchdog() {
        main.removeCallbacks(standbyWatchdog)
        main.postDelayed(standbyWatchdog, 5000L)
    }

    /** 进前台失败不崩：已在前台时失败只刷新通知保待命；
     *  没进前台就失败返回 false，由调用方停服+恢复通知。 */
    private fun startForegroundSafely(notice: Notification): Boolean {
        val ok = ServiceGuard.startForegroundGuarded(
            this, "WakeService", NOTIFICATION_ID, notice,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        if (ok) {
            foregroundStarted = true
            return true
        }
        wakeLog("foreground_failed",
            "alreadyForeground=$foregroundStarted", warn = true)
        if (foregroundStarted) {
            runCatching {
                getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIFICATION_ID, notice)
            }.onFailure { AppLog.swallowed("WakeService", it) }
            return true
        }
        return false
    }

    /** 前台服务被系统拒（多半是后台重启）：发一条能点开重开的通知，
     *  不静默死亡、也不反复崩溃重启。 */
    private fun postRecoveryNotice() {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(
                "ap2_wake_call", "Aperio 唤醒界面",
                NotificationManager.IMPORTANCE_HIGH).apply {
                description = "喊「小欧小欧」后弹出 Aperio"
            })
            val open = PendingIntent.getActivity(this, 74,
                UiBridge.mainIntent(this)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
            val notice = NotificationCompat.Builder(this, "ap2_wake_call")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("唤醒没能启动")
                .setContentText("点开 Aperio，在设置→权限重新开启唤醒")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            nm.notify(RECOVERY_NOTIFICATION_ID, notice)
        }.onFailure { AppLog.swallowed("WakeService", it) }
    }

    // 确认识别开始前的音频状态：只恢复自己这一轮改掉的，
    // 别人（通话/VoIP/音乐）正在用的模式和 SCO 绝不抢
    private var audioModeBeforeCheck = AudioManager.MODE_NORMAL
    private var scoBeforeCheck = false

    private fun snapshotAudioRoute() {
        runCatching {
            val am = getSystemService(AudioManager::class.java)
            audioModeBeforeCheck = am.mode
            @Suppress("DEPRECATION")
            scoBeforeCheck = am.isBluetoothScoOn
        }.onFailure { AppLog.swallowed("WakeService", it) }
    }

    /** 待命不抢音频：平时什么都不动；只有自己确认识别这一轮
     *  把模式切成了通话模式/开了 SCO，结束时才恢复到识别前。
     *  识别前就是通话模式/SCO 开着（别人在用）一律不碰。 */
    private fun keepMusicRoute(afterOwnCheck: Boolean = false) {
        if (!afterOwnCheck) return
        runCatching {
            val am = getSystemService(AudioManager::class.java)
            if (am.mode == AudioManager.MODE_IN_CALL ||
                am.mode == AudioManager.MODE_RINGTONE) return
            if (audioModeBeforeCheck == AudioManager.MODE_NORMAL &&
                am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_NORMAL
            }
            @Suppress("DEPRECATION")
            if (!scoBeforeCheck && am.isBluetoothScoOn &&
                audioModeBeforeCheck == AudioManager.MODE_NORMAL) {
                am.stopBluetoothSco()
                am.isBluetoothScoOn = false
            }
        }.onFailure { AppLog.swallowed("WakeService", it) }
    }

    // 识别提示音静音：实现抽到 WakeEarconMuteManager
    // （含 ADJUST_MUTE 后 curVol==0 也能恢复的判定），这里只转发。
    private fun muteEarcon() = earconMute.mute()
    private fun unmuteEarcon() = earconMute.unmute()

    /**
     * 销毁识别器统一入口（主线程）：先摘监听再 cancel/destroy。
     * 外部方案此点可取——旧实例迟到的 onError/onResults 除了靠
     * 代次挡，源头摘掉监听更干净，不让已销毁实例的回调再进门；
     * 全服务销毁点都走这里，不再各处散写 cancel/destroy。
     * cancelFirst=false 用于预建未听/已报错的实例，保持原行为
     * （不对没在听的识别器发 cancel，免得平白触发一轮错误回调）。
     */
    private fun destroyRecognizer(cancelFirst: Boolean = true) {
        val sr = recognizer ?: run {
            recognizerEngine = null
            return
        }
        recognizer = null; recognizerEngine = null
        runCatching { sr.setRecognitionListener(null) }.onFailure { AppLog.swallowed("WakeService", it) }
        if (cancelFirst) runCatching { sr.cancel() }.onFailure { AppLog.swallowed("WakeService", it) }
        runCatching { sr.destroy() }.onFailure { AppLog.swallowed("WakeService", it) }
    }

    /** 识别器预建（主线程）：每轮确认完销毁，待命期间先建好下一个，
     *  喊词时不用等绑定，也不用复用已取消的旧实例（再喊没反应来源）。 */
    private fun ensureRecognizer() {
        // 网络变了选择引擎不同：预建的旧实例绑的是连不上那家，
        // 销毁换新，别等喊了才发现（断网时 chosen 为 null，
        // 不动现有实例，连上网下轮待命再换）
        val want = VoiceInput.chosenEnginePkg(this)
        if (recognizer != null && want != null &&
            recognizerEngine != want) {
            wakeLog("recognizer_engine_switch",
                "from=$recognizerEngine to=$want")
            destroyRecognizer(cancelFirst = false)
        }
        if (recognizer == null) runCatching {
            VoiceInput.createRecognizer(this).also {
                recognizer = it.first; recognizerEngine = it.second
            }
        }.onFailure {
            // 预建失败以前静默吞掉，喊词时才发现没识别器
            wakeLog("recognizer_create_failed",
                "where=ensure engine=$want " +
                    "error=${it.javaClass.simpleName}", warn = true)
        }
    }

    /** 待命失败退避只排一个延时，防多处调用叠出一串重启。 */
    private fun scheduleStandbyRetry(delayMs: Long) {
        if (standbyRetryScheduled) return
        standbyRetryScheduled = true
        main.postDelayed({
            standbyRetryScheduled = false
            startStandby()
        }, delayMs)
    }

    private fun startStandby(force: Boolean = false) {
        if (!running || checking.get() || standbyHeldForCall) return
        if (sessionHolds.isHeld()) {
            // 会话听/答/等确认中：待命整段让开不双开；
            // 释放路径会主动叫回，这里 5 秒复核兜底防漏叫
            scheduleStandbyRetry(5000L)
            return
        }
        if (bargeBlocked) {
            // 打断监听占麦听插话：待命让开，2 秒后复核；
            // 打断录完也会主动放行，双保险不靠单条路
            scheduleStandbyRetry(2000L)
            return
        }
        if (thread?.isAlive == true && !force) {
            // 旧线程可能正要退出（暂停/抑制/路由切换）：记下待重启，
            // 它退出时补拉，不让这次恢复请求丢失后待命静默死亡
            standbyRestartPending = true
            return
        }
        standbyRestartPending = false
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            updateStandbyNotice("没给麦克风权限，唤醒用不了；去设置→权限开启")
            scheduleStandbyRetry(5000L)
            return
        }
        ensureRecognizer()
        val suppressUntil = effectiveSuppressUntil()
        val suppressMs = suppressUntil - System.currentTimeMillis()
        if (suppressMs > 0) {
            // 刚唤醒、主界面正在听：等它听完再恢复待命，不抢麦。
            // 同一个抑制期只排一个延时，防重复调用叠出一串；
            // 抑制被延长（会话继续）时到期复核会再排下一段
            if (suppressScheduledFor != suppressUntil) {
                suppressScheduledFor = suppressUntil
                main.postDelayed({
                    suppressScheduledFor = 0L
                    startStandby()
                }, suppressMs + 300L)
            }
            return
        }
        val gen = standbyGen
        standbyStartedAt = System.currentTimeMillis()
        wakeLog("standby_start", "gen=$gen")
        thread = AppExecutors.newDaemonThread(
            "ap2-wake-standby") {
            val rate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // 音频源默认 MIC 优先（v0.53.78 真机教训：VOICE_RECOGNITION
            // 在用户 ROM 上增益明显更低，正常说话过不了门限），但顺序
            // 不写死：AudioSourceMemory 记上次真能录的源排第一、刚
            // 创建/启动失败的源冷却 30 分钟排后，换机/换 ROM 自动适配
            var chosenSource = -1
            val rec = AudioSourceMemory.order(this@WakeService, listOf(
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION))
                .firstNotNullOfOrNull { src ->
                try {
                    AudioRecord(src, rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        // 缓冲约 400ms：离线模型按 chunk 解码、
                        // 线程偶尔被系统调度卡一下时，200ms 缓冲
                        // 会溢出丢帧，唤醒词中间缺一块就再也判不
                        // 出来；400ms 够吸收卡顿，又不至于读到
                        // 太过期的声音把触发拖慢
                        maxOf(minBuf * 2, 12800)).also {
                        if (it.state != AudioRecord.STATE_INITIALIZED) {
                            runCatching { it.release() }.onFailure { AppLog.swallowed("WakeService", it) }
                            AudioSourceMemory.recordBad(
                                this@WakeService, src)
                        }
                    }.takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                        ?.also { chosenSource = src }
                } catch (_: Exception) {
                    AudioSourceMemory.recordBad(this@WakeService, src)
                    null
                }
            }
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                wakeLog("standby_record_create_failed",
                    "state=${rec?.state} streak=${standbyFailureStreak + 1}",
                    warn = true)
                runCatching { rec?.release() }.onFailure { AppLog.swallowed("WakeService", it) }
                // 麦克风暂时不可用：退避重试并明说，不假装待命
                standbyFailureStreak++
                main.post {
                    updateStandbyNotice(
                        "麦克风暂时不可用，唤醒正在重试")
                    scheduleStandbyRetry(
                        if (standbyFailureStreak >= 3) 10000L else 3000L)
                }
                return@newDaemonThread
            }
            record = rec
            var triggered = false
            var offlineTriggered = false
            var offlineKeyword = ""
            var offlineMode = false
            var readFailed = false
            var readErrorCode = 0
            try {
                rec.startRecording()
                if (rec.recordingState !=
                    AudioRecord.RECORDSTATE_RECORDING) {
                    // 构造成功不等于真在录：麦被占/权限被收时这里会停住，
                    // 以前 read 一直出错静默退避，通知还显示待命
                    readFailed = true
                    if (chosenSource >= 0) AudioSourceMemory.recordBad(
                        this@WakeService, chosenSource)
                    throw IllegalStateException("AudioRecord not recording")
                }
                // 真录起来才记好源：下次待命它排第一
                if (chosenSource >= 0) AudioSourceMemory.recordGood(
                    this@WakeService, chosenSource)
                standbyFailureStreak = 0
                // 新一轮待命清离线流：上一轮会话/朗读的残音不许
                // 拼到这一句上，也不用等把关门关门才清
                OfflineWake.resetStream()
                val buf = ShortArray(320) // 20ms 一帧，触发反应快一截
                // 底噪接着上轮学到的用（2 分钟内）：确认识别失败
                // 回来不再从低门限重新被同一片环境声触发
                var noiseFloor = if (lastNoiseFloorAt > 0L &&
                    System.currentTimeMillis() - lastNoiseFloorAt < 120_000L)
                    lastNoiseFloor.coerceIn(40.0, 500.0) else 110.0
                var prevRms = 0.0
                var quietDipFrames = 0
                // 第一级 VAD 滑动窗口（WakeVad）：持续像人声才进确认识别
                val vadWindow = WakeVad.Window()
                // 持续声源判定（成熟唤醒的 onset 门控）：电视/音乐是
                // 连说不停的声源，唤醒词是短促一句。记下本轮人声
                // 起点，持续超过 1.4 秒还没触发的多半不是喊唤醒词，
                // 不进确认识别（少响提示音）；真人先说一句再喊，
                // 窗口重置后下一句重新计时，不会被永久挡住
                var speechOnsetAt = 0L
                // 灵敏度三档：低=门限抬高少误触发，高=门限降低小声也能喊。
                // 每约 2 秒重读一次，设置里改完不用重启唤醒
                var sensFactor = 1.0
                var sensLevel = 1
                var sensTick = 0
                var offlineEnabled = true
                // 离线把关门+前置缓冲：静默不喂模型省电，
                // 开门先补喂约 600ms 缓冲不吃首字
                val wakeGate = WakeVad.Gate()
                val preRoll = WakeVad.PreRollRing(30)
                var lastSuppressedSeen = OfflineWake.suppressedCount
                // 声纹软验证：门开期间留段音频（上限约 3 秒，
                // 只在内存、命中判完即弃），档案/严格开关
                // 跟灵敏度一起约 2 秒重读，设置改完不用重启
                val segmentFrames = ArrayDeque<ShortArray>()
                var voiceProfile: WakeVoiceprint.Profile? = null
                var voiceStrict = false
                while (running && !checking.get() && !standbyHeldForCall &&
                    !bargeBlocked && !sessionHolds.isHeld() &&
                    gen == standbyGen &&
                    System.currentTimeMillis() >= effectiveSuppressUntil()) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) lastStandbyFrameAt =
                        System.currentTimeMillis()
                    if (n <= 0) {
                        readErrorCode = n
                        // 主动暂停/抑制/通话让开时 stop() 也会让 read
                        // 返回错误，那不是故障；其余情况记为真失败，
                        // 退出后明说并退避，不静默装待命
                        readFailed = running && !checking.get() &&
                            !standbyHeldForCall && !bargeBlocked &&
                            !sessionHolds.isHeld() &&
                            gen == standbyGen &&
                            System.currentTimeMillis() >= effectiveSuppressUntil()
                        break
                    }
                    // 灵敏度约每 2 秒重读（离线阈值/在线门限共用）：
                    // 设置里改完不用重启唤醒
                    if (sensTick++ % 100 == 0) {
                        val storeNow = runCatching {
                            Store(this@WakeService)
                        }.getOrNull()
                        sensLevel = storeNow?.wakeSensitivity ?: 1
                        offlineEnabled =
                            storeNow?.wakeOfflineEnabled ?: true
                        sensFactor = when (sensLevel) {
                            0 -> 1.45
                            2 -> 0.68
                            else -> 1.0
                        }
                        voiceProfile = storeNow?.let {
                            WakeVoiceprint.Profile.decode(
                                it.wakeVoiceprintProfile)
                        }
                        voiceStrict =
                            storeNow?.wakeVoiceprintStrict ?: false
                    }
                    // 离线待命优先（设置可切回旧在线待命）：
                    // VAD 把关门开着才喂关键词模型边听边判，
                    // 命中才唤醒，待命阶段绝不启动系统识别器——
                    // 在线确认那条路在真机上没完没了启动又失败，
                    // 这是根治点。引擎建不起来（原生库/模型故障）
                    // 才落到下面旧 VAD+在线确认待命，不装聋。
                    if (offlineEnabled &&
                        OfflineWake.ensure(this@WakeService, sensLevel)) {
                        if (!offlineMode) {
                            offlineMode = true
                            wakeLog("standby_offline_mode")
                            main.post {
                                updateStandbyNotice(
                                    "离线低功耗待命，说「小欧小欧」")
                            }
                        }
                        if (System.currentTimeMillis() < triggerBlankUntil) {
                            // 播报尾音/提示音屏蔽期不喂模型并清流，
                            // 不让自己的声音拼出唤醒词；但帧留进
                            // 前置缓冲：用户停止后立刻再喊，首字
                            // 落在屏蔽期里也不被整段丢掉，屏蔽过后
                            // 开门补喂还能判出来
                            OfflineWake.resetStream()
                            wakeGate.reset()
                            preRoll.push(buf, n)
                            segmentFrames.clear()
                            continue
                        }
                        // 两级听第一级：便宜能量/VAD 筛选先行，
                        // 静默帧连频带特征都不算、不喂模型；
                        // 有人声才开门进第二级离线 KWS 判定
                        val gateThreshold = WakeVad
                            .gateThresholdFor(noiseFloor, sensLevel)
                        val gateFrame = WakeVad.analyze(buf, n, rate,
                            skipBandBelowRms = gateThreshold * 0.55)
                        noiseFloor = when {
                            gateFrame.rms < noiseFloor ->
                                noiseFloor * 0.92 + gateFrame.rms * 0.08
                            gateFrame.rms < gateThreshold * 1.6 ->
                                noiseFloor * 0.997 + gateFrame.rms * 0.003
                            else -> noiseFloor * 0.9992 +
                                gateFrame.rms * 0.0008
                        }.coerceIn(40.0, 500.0)
                        lastNoiseFloor = noiseFloor
                        lastNoiseFloorAt = System.currentTimeMillis()
                        val decision = wakeGate.feed(
                            WakeVad.speechProbability(
                                gateFrame, gateThreshold),
                            gateFrame.rms,
                            System.currentTimeMillis(),
                            sensitivity = sensLevel,
                            gateThreshold = gateThreshold)
                        var hit: String? = null
                        when (decision) {
                            WakeVad.Gate.Decision.SKIP -> {
                                gateSkippedFrames++
                                preRoll.push(buf, n)
                            }
                            WakeVad.Gate.Decision.CLOSE_RESET -> {
                                gateSkippedFrames++
                                OfflineWake.resetStream()
                                segmentFrames.clear()
                                preRoll.push(buf, n)
                            }
                            WakeVad.Gate.Decision.OPEN_FLUSH -> {
                                // 先补喂开门前约 600ms，首字不丢；
                                // 段音频同步留存给声纹判定
                                segmentFrames.clear()
                                for (f in preRoll.drain()) {
                                    gateFedFrames++
                                    segmentFrames.addLast(f)
                                    hit = OfflineWake.feed(f, f.size)
                                    if (hit != null) break
                                }
                                if (hit == null) {
                                    gateFedFrames++
                                    preRoll.push(buf, n)
                                    segmentFrames.addLast(
                                        buf.copyOf(n))
                                    hit = OfflineWake.feed(buf, n)
                                }
                            }
                            WakeVad.Gate.Decision.FEED -> {
                                gateFedFrames++
                                preRoll.push(buf, n)
                                segmentFrames.addLast(buf.copyOf(n))
                                while (segmentFrames.size > 150)
                                    segmentFrames.removeFirst()
                                hit = OfflineWake.feed(buf, n)
                            }
                        }
                        if (hit != null) {
                            // 声纹软验证：默认只记分放行；用户
                            // 开严格且明显不像本人才拦（电视/
                            // 旁人误唤醒），不确定照样放行，
                            // 提不出特征 fail-open 不装聋
                            val vp = runCatching {
                                WakeVoiceprint.decide(
                                    voiceProfile,
                                    WakeVoiceprint.embedding(
                                        segmentFrames.toList()),
                                    voiceStrict)
                            }.getOrElse {
                                WakeVoiceprint.Decision(
                                    WakeVoiceprint.Verdict
                                        .NO_PROFILE, -1.0, true)
                            }
                            if (vp.verdict !=
                                WakeVoiceprint.Verdict.NO_PROFILE) {
                                runCatching {
                                    Store(this@WakeService)
                                        .recordWakeVoiceprint(
                                            vp.verdict.name,
                                            vp.score, !vp.allow)
                                }.onFailure { AppLog.swallowed("WakeService", it) }
                                wakeLog("standby_voiceprint",
                                    "verdict=${vp.verdict} " +
                                        "score=${(vp.score * 100)
                                            .toInt()} " +
                                        "allow=${vp.allow}")
                            }
                            if (!vp.allow) {
                                WakeStatsStore.record(this@WakeService,
                                    WakeEventKind.VOICEPRINT_BLOCKED, vp.score)
                                OfflineWake.resetStream()
                                wakeGate.reset()
                                preRoll.clear()
                                segmentFrames.clear()
                                main.post {
                                    updateStandbyNotice(
                                        "听到唤醒词但声纹不像本人，" +
                                            "严格模式已拦下")
                                }
                                continue
                            }
                            if (checking.compareAndSet(false, true)) {
                                // 触发竞态复核：读帧到置位之间会话/插话/
                                // 通话刚抢麦就放弃这一轮，不双开（状态机）
                                if (running && gen == standbyGen &&
                                    MicOwnerStateMachine.canStartChecking(
                                        micSnapshot(effectiveSuppressUntil()))) {
                                    checkingSince =
                                        System.currentTimeMillis()
                                    triggered = true
                                    offlineTriggered = true
                                    offlineKeyword = hit
                                    wakeLog("standby_offline_triggered",
                                        "keyword=$hit gen=$gen")
                                } else {
                                    checking.compareAndSet(true, false)
                                }
                            }
                            break
                        }
                        if (OfflineWake.suppressedCount >
                            lastSuppressedSeen) {
                            lastSuppressedSeen =
                                OfflineWake.suppressedCount
                            runCatching {
                                Store(this@WakeService)
                                    .incWakeOfflineSuppressed()
                            }.onFailure { AppLog.swallowed("WakeService", it) }
                        }
                        continue
                    } else if (offlineMode) {
                        offlineMode = false
                        wakeGate.reset()
                        preRoll.clear()
                        if (offlineEnabled) {
                            runCatching {
                                Store(this@WakeService)
                                    .incWakeOfflineFallback()
                            }.onFailure { AppLog.swallowed("WakeService", it) }
                            wakeLog("standby_offline_fallback",
                                "error=${OfflineWake.lastFailure}",
                                warn = true)
                            main.post {
                                updateStandbyNotice(
                                    "离线唤醒没起来，先用在线唤醒；" +
                                        "通知栏点重置可重试离线")
                            }
                        } else {
                            wakeLog("standby_offline_switched_off")
                            main.post {
                                updateStandbyNotice(
                                    "在线低功耗待命，说「小欧小欧」")
                            }
                        }
                    }
                    // 在线退回路同两级听：静默帧不算频带特征
                    val frame = WakeVad.analyze(buf, n, rate,
                        skipBandBelowRms = maxOf(200.0,
                            noiseFloor * 2.0).coerceAtMost(1100.0) *
                            sensFactor * 0.55)
                    val rms = frame.rms
                    // 门限比以前低一截（750→320 起）：正常说话不用喊。
                    // 环境噪声自适应：安静时快降、嘈杂时慢升，不被歌声带跑
                    val now = System.currentTimeMillis()
                    // 提示音/尾音屏蔽期：只读帧不计分、不抬底噪，
                    // 识别结束那声响完之前绝不自己触发自己
                    if (now < triggerBlankUntil) {
                        vadWindow.reset()
                        speechOnsetAt = 0L
                        prevRms = rms
                        continue
                    }
                    // v0.53.78 门限整体下调（320→200 起、倍数 2.3→2.0、
                    // 上限 1600→1100）：正常说话 rms 约 300 上下，
                    // 旧门限把真人声也挡在外面。防连环响靠屏蔽期+
                    // 惩罚退避+提示音静音，不靠把门限抬到喊不动
                    val baseThreshold = (maxOf(200.0, noiseFloor * 2.0)
                        .coerceAtMost(1100.0)) * sensFactor
                    // 底噪适应：安静时快降、嘈杂时慢升，持续噪声
                    // 几秒内把门限抬到噪声之上自动停响。但明显高过
                    // 门限的是人声不是底噪，几乎不许它抬底噪——
                    // 否则用户连喊几声底噪就爬上去、越喊越没反应
                    noiseFloor = when {
                        rms < noiseFloor -> noiseFloor * 0.92 + rms * 0.08
                        rms < baseThreshold * 1.6 ->
                            noiseFloor * 0.997 + rms * 0.003
                        else -> noiseFloor * 0.9992 + rms * 0.0008
                    }
                    noiseFloor = noiseFloor.coerceIn(40.0, 500.0)
                    lastNoiseFloor = noiseFloor
                    lastNoiseFloorAt = now
                    val threshold = if (now < penaltyUntil)
                        baseThreshold * penaltyFactor else baseThreshold
                    // 第一级 VAD 概率：响度+人声频带占比+过零率+峰值因数
                    // 软评分。敲击/电流声/低频轰鸣够响也不像人声，
                    // 不再启动联网确认识别（少响提示音、少送音频出去）
                    val probability =
                        WakeVad.speechProbability(frame, threshold)
                    // 贴近大声喊的起始帧：明显高过基础门限、像人声，
                    // 且是声音刚起来的跳变（上一帧还低/明显更小）。
                    // 只认起始跳变不认持续大声：电视/音乐一直大声
                    // 时旧版每轮都绕过惩罚再启动识别，连环响；
                    // 用户贴近喊的第一帧天然是跳变，照样绕过。
                    val loudOnset = rms > baseThreshold * 1.8 &&
                        frame.peak > baseThreshold * 2.6 &&
                        (prevRms < baseThreshold ||
                            rms > prevRms * 1.6) &&
                        WakeVad.speechProbability(frame, baseThreshold) >= 0.35
                    prevRms = rms
                    // 失败后等停顿重新布防（见 awaitingQuietDip）：
                    // 持续声音没停顿就不计分、不触发，只继续学底噪；
                    // 停顿约 120ms、等满 25 秒、或贴近大声喊起始，
                    // 才重新布防。喊唤醒词前天然有停顿，不受影响。
                    if (awaitingQuietDip && !loudOnset) {
                        if (rms < baseThreshold * 0.75) quietDipFrames++
                        else quietDipFrames = 0
                        if (quietDipFrames >= 6 ||
                            now - awaitingQuietDipSince > 25_000L) {
                            awaitingQuietDip = false
                            quietDipFrames = 0
                            vadWindow.reset()
                            speechOnsetAt = 0L
                        } else {
                            vadWindow.reset()
                            speechOnsetAt = 0L
                            continue
                        }
                    }
                    if (loudOnset) awaitingQuietDip = false
                    // 惩罚期里贴近大声喊仍能唤醒：起始帧直接计满分，
                    // 不被防误触发挡住
                    val loudBypass = now < penaltyUntil && loudOnset
                    val triggeredNow = if (loudBypass)
                        vadWindow.feed(1.0, loud = true)
                    else vadWindow.feed(
                        probability, loud = rms > threshold * 1.15)
                    // 差一点触发的留痕：攒过分又散掉且没进确认识别时，
                    // 待命通知明说卡在哪（15 秒最多一次），用户喊了
                    // 没反应时不用猜是没听见还是判定没过
                    if (!triggeredNow && vadWindow.score == 0.0 &&
                        vadWindow.peakScore >= 1.3 &&
                        now - lastNearMissNoticeAt > 15000L) {
                        lastNearMissNoticeAt = now
                        WakeStatsStore.record(this@WakeService,
                            WakeEventKind.NEAR_MISS, nearMissPeak = vadWindow.peakScore)
                        main.post {
                            updateStandbyNotice(
                                "听到声音了，没到唤醒线；贴近一点喊「小欧小欧」")
                        }
                    }
                    if (vadWindow.score == 0.0) vadWindow.clearPeak()
                    if (vadWindow.score > 0.0 && speechOnsetAt == 0L)
                        speechOnsetAt = now
                    if (vadWindow.score == 0.0) speechOnsetAt = 0L
                    // 持续声源（电视/旁人长聊）不进确认：大声贴近喊
                    // 的 loudBypass 不受影响，正常音量喊唤醒词是
                    // 1 秒内的短句，也不受影响
                    if (triggeredNow && !loudBypass &&
                        speechOnsetAt > 0L &&
                        now - speechOnsetAt > 1400L) {
                        vadWindow.reset()
                        speechOnsetAt = 0L
                        continue
                    }
                    // 约 60ms 人声就触发（很响时 40ms），不等整句喊完
                    if (triggeredNow) {
                        // 原子置位：暂停/通话让开刚清过 checking 时，
                        // 只有 CAS 成功才算本轮触发；置位后再复核
                        // running/代次，暂停恰好插在中间就回滚置位，
                        // 不让暂停后还启动确认识别弹窗
                        if (checking.compareAndSet(false, true)) {
                            // 触发竞态复核：读帧到置位之间会话/插话/
                            // 通话刚抢麦就放弃这一轮，不双开（状态机）
                            if (running && gen == standbyGen &&
                                MicOwnerStateMachine.canStartChecking(
                                    micSnapshot(effectiveSuppressUntil()))) {
                                checkingSince =
                                    System.currentTimeMillis()
                                triggered = true
                                wakeLog("standby_triggered", "gen=$gen")
                            } else {
                                checking.compareAndSet(true, false)
                            }
                        }
                        break
                    }
                }
            } catch (e: Exception) {
                if (readFailed) wakeLog("standby_record_not_recording",
                    "error=${e.javaClass.simpleName}", warn = true)
            } finally {
                // 录音只由待命线程自己 stop+release：主线程
                // （onDestroy/暂停/看门狗）只 stop() 逼 read 返回，
                // 绝不跨线程 release——read 还在 native 层跑时
                // release 会崩（use-after-free）
                runCatching { rec.stop() }.onFailure { AppLog.swallowed("WakeService", it) }
                runCatching { rec.release() }.onFailure { AppLog.swallowed("WakeService", it) }
                if (record === rec) record = null
            }
            // 必须先释放待命录音、再启动确认识别：
            // 两边同时占麦克风，识别会直接报错/听不到（麦有反应、AP 没反应）
            val restartPending = standbyRestartPending
            standbyRestartPending = false
            // 自己这条线程退出就清引用（触发/确认中也清）：
            // 旧版触发路径不清，靠 isAlive 判活勉强没事，
            // 强制重建后旧线程退出更不能把新线程引用清掉
            if (thread === Thread.currentThread()) thread = null
            if (triggered && running) main.post {
                if (offlineTriggered) offlineWakeHit(offlineKeyword)
                else checkWakeWord()
            }
            else if (running && !checking.get()) {
                when {
                    readFailed -> {
                        wakeLog("standby_read_failed",
                            "code=$readErrorCode " +
                                "streak=${standbyFailureStreak + 1}",
                            warn = true)
                        standbyFailureStreak++
                        main.post {
                            updateStandbyNotice(
                                "麦克风被占用或待命中断，唤醒正在重试")
                            scheduleStandbyRetry(when {
                                standbyFailureStreak >= 4 -> 10000L
                                standbyFailureStreak >= 2 -> 5000L
                                else -> 2000L
                            })
                        }
                    }
                    restartPending -> main.postDelayed({ startStandby() }, 120L)
                    // 主动暂停/抑制退出：抑制期还没过也要排到期
                    // 恢复——旧版这里什么都不排，只靠 resume 调用
                    // 或看门狗，任一条路漏了待命就静默死亡到
                    // 下次开关。到期复核时抑制若被延长会再排
                    !standbyHeldForCall &&
                        System.currentTimeMillis() <
                            effectiveSuppressUntil() ->
                        main.postDelayed({ startStandby() },
                            effectiveSuppressUntil() -
                                System.currentTimeMillis() + 300L)
                    System.currentTimeMillis() >= effectiveSuppressUntil() &&
                        !standbyHeldForCall && !bargeBlocked &&
                        !sessionHolds.isHeld() ->
                        main.postDelayed({ startStandby() }, 300L)
                    // 被重置/看门狗作废的旧线程：新待命还没拉起就补拉
                    gen != standbyGen && running && !checking.get() &&
                        !standbyHeldForCall ->
                        main.postDelayed({ startStandby() }, 300L)
                }
            }
        }.apply { start() }
    }

    /** 有人说话才短暂识别一次，完事释放、恢复音乐路由和待命。 */
    /** 唤醒词判定收紧（WakeWordMatcher）：只认句首、原字一次算、
     *  同音字连说两遍才算；小二/小儿/单个「欧」不再误触发。 */
    private fun isWakeWord(heard: String): Boolean =
        WakeWordMatcher.isWakeWord(heard)

    /** 连着唤醒词一起说（「小欧小欧打开抖音」）时去掉开头唤醒词，只留指令。 */
    private fun stripWakePrefix(heard: String): String =
        WakeWordMatcher.stripWakePrefix(heard)

    private fun heardCandidates(bundle: Bundle?): List<String> =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.filter { it.isNotBlank() } ?: emptyList()

    private fun heardText(bundle: Bundle?): String =
        heardCandidates(bundle).firstOrNull()?.trim().orEmpty()

    /** 多候选里优先取命中唤醒词的那条（同等命中取最长，指令更全）。
     *  以前只看第一条：第一条没认出、第二条认出时虽判唤醒，
     *  交出去的却是第一条，指令被串错或整句当指令发。 */
    private fun bestHeardText(bundle: Bundle?): String =
        WakeWordMatcher.bestCandidate(heardCandidates(bundle))

    private fun anyWake(bundle: Bundle?): Boolean =
        heardCandidates(bundle).any { isWakeWord(it) }

    /** 待命通知上留一句上次听到什么：喊了没反应时能看出卡在哪，不靠猜。 */
    private fun updateStandbyNotice(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildStandbyNotice(text))
        }.onFailure { AppLog.swallowed("WakeService", it) }
    }

    /**
     * 离线模型命中唤醒词：不走在线确认识别那一轮（没提示音、
     * 不联网、不等引擎），直接弹底部窗听指令。指令仍走底部窗
     * 在线识别；连着喊的指令若在窗起来前说完可能没听全，
     * 喊完词稍停再说指令最稳（真机验收重点）。
     */
    private fun offlineWakeHit(keyword: String) {
        if (!running) {
            checking.compareAndSet(true, false)
            wakeLog("offline_hit_abort", "reason=not_running", warn = true)
            return
        }
        if (!checking.get()) {
            wakeLog("offline_hit_abort",
                "reason=already_finished", warn = true)
            return
        }
        // 触发排队期间会话/插话/通话抢了麦：放弃弹窗，
        // 不顶掉正在用的会话、不双开（状态机判定）
        if (!MicOwnerStateMachine.canStartChecking(
                micSnapshot(effectiveSuppressUntil()))) {
            wakeLog("offline_hit_abort",
                "reason=mic_owned", warn = true)
            finishCheck()
            return
        }
        wokeThisCheck = true
        wakePanelShown = false
        runCatching { Store(this).incWakeOfflineHit(keyword) }.onFailure { AppLog.swallowed("WakeService", it) }
        WakeStatsStore.record(this, WakeEventKind.OFFLINE_HIT)
        // 唤醒提示音（默认关，设置里开）：短响一声知道它
        // 听见了；待命已停、屏蔽期盖着，不会自己触发自己
        if (runCatching { Store(this).wakeHitToneEnabled }
                .getOrDefault(false)) {
            runCatching {
                val tone = android.media.ToneGenerator(
                    AudioManager.STREAM_MUSIC, 40)
                tone.startTone(
                    android.media.ToneGenerator.TONE_PROP_BEEP, 120)
                main.postDelayed({ runCatching { tone.release() }.onFailure { AppLog.swallowed("WakeService", it) } },
                    250L)
            }.onFailure { AppLog.swallowed("WakeService", it) }
        }
        snapshotAudioRoute()
        finishCheck(0)
        wakeUpFinal(keyword.ifBlank { "小欧小欧" })
    }

    private fun checkWakeWord() {
        if (!running) {
            checking.compareAndSet(true, false)
            wakeLog("check_abort", "reason=not_running", warn = true)
            return
        }
        // 触发已排队、暂停/通话让开先 finishCheck 清了 checking：
        // 这一轮已经收尾，绝不复活识别器抢麦
        if (!checking.get()) {
            wakeLog("check_abort", "reason=already_finished", warn = true)
            return
        }
        // 同离线命中：排队期间麦被会话/插话/通话抢走就
        // 放弃确认识别，不双开（状态机判定）
        if (!MicOwnerStateMachine.canStartChecking(
                micSnapshot(effectiveSuppressUntil()))) {
            wakeLog("check_abort", "reason=mic_owned", warn = true)
            finishCheck()
            return
        }
        wokeThisCheck = false
        wakePanelShown = false
        speechBegan = false
        recognizerReady = false
        checkStartedAt = System.currentTimeMillis()
        recognizerReadyAt = 0L
        lastSpeechActivityAt = checkStartedAt
        lastPartialHeard = ""
        checkRetryCount = 0
        // 在线确认识别（离线引擎故障时的退回路）：断网别启动识别器，
        // 启动了也只会报错响提示音；明说没网，屏蔽几秒防环境声连环触发，
        // 网络回来马上喊就能用，不记误触发惩罚
        if (!VoiceInput.online(this)) {
            checking.compareAndSet(true, false)
            wakeLog("check_abort", "reason=offline", warn = true)
            triggerBlankUntil =
                System.currentTimeMillis() + 6000L
            // 断网时持续环境声也不许每 6 秒空触发一轮刷通知：
            // 同样等声音停顿再重新布防，连上网停顿后喊就能用
            awaitingQuietDip = true
            awaitingQuietDipSince = System.currentTimeMillis()
            updateStandbyNotice("离线唤醒没起来且没网，在线唤醒用不了；连上网或通知栏点重置重试离线")
            main.postDelayed({ startStandby() }, 300L)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            checking.compareAndSet(true, false)
            wakeLog("check_abort", "reason=no_recognizer", warn = true)
            updateStandbyNotice("本机没有语音识别服务，唤醒用不了")
            // 没识别服务就别每句说话都触发一轮空转，歇 20 秒再试
            standbySuppressUntil = System.currentTimeMillis() + 20000L
            main.postDelayed({ startStandby() }, 5000L)
            return
        }
        snapshotAudioRoute()
        val gen = ++checkGen
        startCheckRound()
        scheduleCheckWatchdog(gen)
    }

    /**
     * 确认识别看门狗：按识别器真实状态收尾，不再固定 1.8 秒一刀切。
     * 旧版从 startListening 起算 1.8 秒：识别服务绑定/联网慢时，
     * onReadyForSpeech 还没回来就被取消，用户明明喊了却没反应，
     * 还被记成噪声误触发挨惩罚。现在：
     * - 没就绪：最多等 4.2 秒，超时换新识别器重试，不惩罚用户；
     * - 已就绪没说话：就绪后 2.2 秒收（误触发不长期占麦）；
     * - 已开始说话：按最后活动时间收，长指令不被 5 秒硬砍。
     */
    private fun scheduleCheckWatchdog(gen: Int) {
        main.postDelayed({
            if (!checking.get() || gen != checkGen || wokeThisCheck) {
                return@postDelayed
            }
            val now = System.currentTimeMillis()
            when {
                isWakeWord(lastPartialHeard) -> {
                    wokeThisCheck = true
                    finishCheck()
                    wakeUpFinal(lastPartialHeard)
                }
                speechBegan || lastPartialHeard.isNotBlank() -> {
                    if (now - lastSpeechActivityAt > 3500L ||
                        now - checkStartedAt > 9000L) {
                        finishCheck(2)
                        if (lastPartialHeard.isNotBlank()) {
                            updateStandbyNotice("听到说话，但不是唤醒词")
                        }
                    } else scheduleCheckWatchdog(gen)
                }
                recognizerReady -> {
                    if (now - recognizerReadyAt > 2200L) finishCheck(1)
                    else scheduleCheckWatchdog(gen)
                }
                now - checkStartedAt > 4200L -> {
                    if (checkRetryCount < 2 && running) {
                        wakeLog("recognizer_watchdog_retry",
                            "engine=$recognizerEngine " +
                                "retry=${checkRetryCount + 1}", warn = true)
                        checkRetryCount++
                        destroyRecognizer()
                        recognizerReady = false
                        checkStartedAt = now
                        lastSpeechActivityAt = now
                        startCheckRound()
                        scheduleCheckWatchdog(gen)
                    } else {
                        finishCheck(3)
                        updateStandbyNotice(
                            "语音识别启动太慢，再喊「小欧小欧」试一次")
                    }
                }
                else -> scheduleCheckWatchdog(gen)
            }
        }, 500L)
    }

    private fun startCheckRound() {
        val round = ++recognizerRoundGen
        recognizerReady = false
        // 新一轮/重试换流：弱命中计数清零，不带上一轮残音
        wakeHitGate.reset()
        // 复用识别器实例：每轮销毁重建要重新绑定识别服务，
        // 喊完唤醒词它还没就绪，听到的只有尾音/静默
        // 按当前网络选引擎创建（VPN 优先谷歌、直连优先国内、
        // 刚联网失败的排最后）；预建实例在 ensureRecognizer
        // 已按同一规则对齐，这里直接复用
        val sr = recognizer ?: try {
            VoiceInput.createRecognizer(this).also {
                recognizer = it.first; recognizerEngine = it.second
            }.first
        } catch (e: Exception) {
            wakeLog("recognizer_create_failed",
                "where=check_round round=$round " +
                    "error=${e.javaClass.simpleName}", warn = true)
            finishCheck(3); return
        }
        wakeLog("check_round_start",
            "round=$round engine=$recognizerEngine retry=$checkRetryCount")
        // 本轮引擎快照：重试/销毁会清空 recognizerEngine，
        // 回调记账认快照，不记到下一家头上（Gemini 版同法）
        val roundEngine = recognizerEngine
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                ServiceGuard.guardUnit("WakeService") {
                    onResultsInner(results)
                }
            }
            private fun onResultsInner(results: Bundle?) {
                if (round != recognizerRoundGen) return
                VoiceInput.noteSuccess(this@WakeService, roundEngine)
                val heard = bestHeardText(results).ifEmpty { lastPartialHeard }
                if (wokeThisCheck) {
                    // 唤醒后同一轮继续听的指令听完了：交底部窗展开回答，
                    // 不再另起一轮识别（少一次提示音、少等一截）
                    if (!checking.get()) return
                    finishCheck()
                    val cmd = HeardText.normalize(stripWakePrefix(heard))
                    val handed = if (cmd.isNotBlank())
                        FloatingDotService.wakeCommandFinal(this@WakeService, cmd)
                    else FloatingDotService.startWakeListening(this@WakeService)
                    if (!handed) wakeFallback(cmd, 1)
                    return
                }
                val hit = anyWake(results) || isWakeWord(heard)
                wakeLog("check_result", "hit=$hit round=$round")
                if (hit) {
                    wokeThisCheck = true
                    WakeStatsStore.record(this@WakeService,
                        WakeEventKind.ONLINE_HIT, WakeWordMatcher.score(heard))
                }
                finishCheck(if (hit) 0 else if (heard.isBlank() && !speechBegan) 1 else 2)
                if (hit) wakeUpFinal(heard)
                else if (heard.isNotBlank())
                    updateStandbyNotice("听到说话，但不是唤醒词")
            }
            override fun onError(error: Int) {
                ServiceGuard.guardUnit("WakeService") {
                    onErrorInner(error)
                }
            }
            private fun onErrorInner(error: Int) {
                if (round != recognizerRoundGen) return
                wakeLog("recognizer_error",
                    "code=$error round=$round engine=$recognizerEngine " +
                        "retry=$checkRetryCount woke=$wokeThisCheck",
                    warn = true)
                // 联网失败先记账：下面的重试重建时自动换一家引擎，
                // 不在连不上的那家原地重试
                VoiceInput.noteFailure(this@WakeService, error, roundEngine)
                if (wokeThisCheck) {
                    if (!checking.get()) return
                    finishCheck()
                    val cmd = stripWakePrefix(lastPartialHeard)
                    val handed = if (cmd.isNotBlank())
                        FloatingDotService.wakeCommandFinal(this@WakeService, cmd)
                    else FloatingDotService.startWakeListening(this@WakeService)
                    if (!handed) wakeFallback(cmd, 1)
                    return
                }
                // 临时文字里已有唤醒词就直接唤醒，不因收尾报错白喊
                if (isWakeWord(lastPartialHeard)) {
                    wokeThisCheck = true
                    WakeStatsStore.record(this@WakeService,
                        WakeEventKind.ONLINE_HIT, WakeWordMatcher.score(lastPartialHeard))
                    finishCheck(); wakeUpFinal(lastPartialHeard); return
                }
                // 麦克风刚释放/识别忙/客户端被打断都是时序问题：
                // 销毁旧实例换新识别器再听，用户不用重喊。最多两次，
                // 延时递增，防连环报错占耳机；这类失败不惩罚用户。
                val retryable = error == SpeechRecognizer.ERROR_AUDIO ||
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_CLIENT
                // 联网类错误（网络抖动/服务端断开）：只重试一次，
                // 还不行就明说连不上；绝不记误触发惩罚——以前这类
                // 错误按「听到说话不是唤醒词」轻罚，网络差时越喊
                // 门限越高、越喊越没反应
                val onlineErr = VoiceInput.isOnlineError(error)
                // 语言不支持（12/13）：这家引擎不认中文硬指定。
                // noteFailure 已记账，销毁重建自动换一家，并放宽
                // 语言参数（只给偏好）再听一轮，用户再喊一次即可；
                // 旧版不认识 12，按噪声误触发连环惩罚「歇一会儿」，
                // 越喊门限越高。只重试一次，仍不行按故障收尾不惩罚。
                if (VoiceInput.isLanguageError(error) &&
                    checkRetryCount < 1 && running && checking.get()) {
                    checkRetryCount++
                    languageRelaxed = true
                    destroyRecognizer(cancelFirst = false)
                    recognizerReady = false
                    val retryRound = ++recognizerRoundGen
                    updateStandbyNotice(
                        "识别引擎不支持中文，已换一家再听，再喊「小欧小欧」")
                    main.postDelayed({
                        if (running && checking.get() && !wokeThisCheck &&
                            retryRound == recognizerRoundGen) {
                            checkStartedAt = System.currentTimeMillis()
                            lastSpeechActivityAt = checkStartedAt
                            startCheckRound()
                        }
                    }, 350L)
                    return
                }
                if (onlineErr && checkRetryCount < 1 && running && checking.get()) {
                    checkRetryCount++
                    destroyRecognizer(cancelFirst = false)
                    recognizerReady = false
                    // 先递增代次再排延时：旧识别器已销毁，它迟到的
                    // onError/onResults 带旧 round，进来就被代次挡掉，
                    // 不能穿透到重试轮（旧版延时期间代次没变，
                    // 迟到回调会误杀/重复重试刚排好的这一轮）
                    val retryRound = ++recognizerRoundGen
                    main.postDelayed({
                        if (running && checking.get() && !wokeThisCheck &&
                            retryRound == recognizerRoundGen) {
                            checkStartedAt = System.currentTimeMillis()
                            lastSpeechActivityAt = checkStartedAt
                            startCheckRound()
                        }
                    }, 500L)
                    return
                }
                if (retryable && checkRetryCount < 2 && running && checking.get()) {
                    checkRetryCount++
                    destroyRecognizer(cancelFirst = false)
                    recognizerReady = false
                    // 先递增代次再排延时：旧识别器已销毁，它迟到的
                    // onError/onResults 带旧 round，进来就被代次挡掉，
                    // 不能穿透到重试轮（旧版延时期间代次没变，
                    // 迟到回调会误杀/重复重试刚排好的这一轮）
                    val retryRound = ++recognizerRoundGen
                    main.postDelayed({
                        if (running && checking.get() && !wokeThisCheck &&
                            retryRound == recognizerRoundGen) {
                            checkStartedAt = System.currentTimeMillis()
                            lastSpeechActivityAt = checkStartedAt
                            startCheckRound()
                        }
                    }, if (checkRetryCount == 1) 180L else 350L)
                    return
                }
                // 服务类故障（联网/语言/权限/未知码）只短屏蔽防
                // 环境声连环启动识别，绝不进误触发惩罚抬门限：
                // 屏蔽几秒后正常音量喊就能进，不「歇一会儿」
                val finishKind = WakeStandbyLogic.errorFinishKind(
                    error, speechBegan || lastPartialHeard.isNotBlank())
                if (finishKind == 3) triggerBlankUntil = maxOf(
                    triggerBlankUntil, System.currentTimeMillis() +
                        if (error ==
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
                            15000L else 4000L)
                finishCheck(finishKind)
                updateStandbyNotice(when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                        "没听清，再喊「小欧小欧」"
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        "识别要联网，这会儿连不上，连上再喊"
                    SpeechRecognizer.ERROR_SERVER, 10, 11 ->
                        "识别服务忙或连不上，稍等再喊"
                    12, 13 ->
                        "识别引擎不支持中文，已标记换一家，稍后再喊"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        "没给麦克风权限，唤醒用不了"
                    else -> "识别没成功（$error），再喊一次"
                })
            }
            override fun onReadyForSpeech(params: Bundle?) {
                if (round != recognizerRoundGen) return
                recognizerReady = true
                recognizerReadyAt = System.currentTimeMillis()
            }
            override fun onBeginningOfSpeech() {
                if (round != recognizerRoundGen) return
                speechBegan = true
                lastSpeechActivityAt = System.currentTimeMillis()
            }
            override fun onRmsChanged(rmsdB: Float) {
                if (round != recognizerRoundGen) return
                // 各引擎标尺不一，只把明显有声当活动刷新看门狗，
                // 不拿它判唤醒；以前完全忽略，慢启动时会被误杀
                if (rmsdB > 2f) {
                    speechBegan = true
                    lastSpeechActivityAt = System.currentTimeMillis()
                }
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                if (round != recognizerRoundGen) return
                lastSpeechActivityAt = System.currentTimeMillis()
            }
            override fun onPartialResults(partialResults: Bundle?) {
                ServiceGuard.guardUnit("WakeService") {
                    onPartialResultsInner(partialResults)
                }
            }
            private fun onPartialResultsInner(partialResults: Bundle?) {
                if (round != recognizerRoundGen) return
                // 不等整句识别完：中途听到「小欧」立刻弹云朵窗，
                // 同一轮识别不掐断，接着听指令并实时刷文字进窗口
                val heard = bestHeardText(partialResults)
                if (heard.isNotBlank()) {
                    lastPartialHeard = heard
                    speechBegan = true
                    lastSpeechActivityAt = System.currentTimeMillis()
                }
                // 强命中（原字/连说两遍/尾音带指令）临时文字即唤醒；
                // 弱命中（只剩尾音「欧」）要连续两次才唤醒，电视/
                // 旁人说话闪出的单个「欧」不再误触发；最终结果
                // 弱命中在 onResults 照常唤醒，不把真喊挡在外面
                val heardScore = WakeWordMatcher.score(heard)
                if (!wokeThisCheck &&
                    wakeHitGate.feed(heardScore)) {
                    wokeThisCheck = true
                    WakeStatsStore.record(this@WakeService, WakeEventKind.ONLINE_HIT, heardScore)
                    wakeUpLive()
                } else if (wokeThisCheck && wakePanelShown) {
                    FloatingDotService.updateWakePartial(
                        this@WakeService,
                        stripWakePrefix(heard).ifBlank { "小欧小欧 ✓" })
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        // 先静音再起识别，开始那声提示音也盖住；重试轮再进这里
        // 会取消待恢复的延时，整轮保持静音不闪断
        muteEarcon()
        runCatching {
            sr.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                // 报过语言不支持就只给偏好不硬指定（见 languageRelaxed）
                if (!languageRelaxed)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                // 热词偏置（学 sherpa-onnx keywords boosting score：
                // 给唤醒词加分，让它在识别候选里更容易胜出，首字
                // 被启动延迟吃掉时也更容易补全成「小欧」）。
                // API 33+ 的 EXTRA_BIASING_STRINGS，不支持的引擎
                // 自动忽略；只在唤醒确认这一轮加，指令识别不加，
                // 免得把指令往唤醒词上带偏
                if (Build.VERSION.SDK_INT >= 33) {
                    putStringArrayListExtra(
                        RecognizerIntent.EXTRA_BIASING_STRINGS,
                        arrayListOf("小欧", "小欧小欧", "小欧同学"))
                }
                // 不要 EXTRA_PREFER_OFFLINE：本机没下离线中文包时
                // 识别会直接失败/无结果，且以前是静默失败——
                // 麦克风有反应、AP 一点反应都没有就是这个。
                // 和主界面语音输入走同一条在线识别路。
                // 静默收尾：等第二个「小欧」说完再判定，但别等
                // 太久（旧 1000/700 是在线路唤醒慢感来源之一）
                putExtra(RecognizerIntent
                    .EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
                putExtra(RecognizerIntent
                    .EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                    500L)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            })
        }.onFailure {
            wakeLog("recognizer_start_failed",
                "round=$round engine=$recognizerEngine " +
                    "error=${it.javaClass.simpleName}", warn = true)
            if (round == recognizerRoundGen) finishCheck(3)
        }
    }

    private fun wakePrepare() {
        lastWakeAt = System.currentTimeMillis()
        falseStreak = 0
        speechFalseStreak = 0
        penaltyUntil = 0L
        // 云朵窗/主界面马上要听：待命录音先不回来抢麦克风，
        // 听完由云朵窗叫 resumeStandby 提前恢复，不傻等
        standbySuppressUntil = lastWakeAt + 15000L
        sessionPausedUntil = standbySuppressUntil
        updateStandbyNotice("小欧在听…说吧")
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            @Suppress("DEPRECATION")
            pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP, "aperio:wake")
                .acquire(10000L)
        }.onFailure { AppLog.swallowed("WakeService", it) }
    }

    /** 唤醒词中途命中：先弹底部倾听胶囊，同一轮识别接着听指令，
     *  实时文字刷进窗口。云朵窗弹不出来才走旧兜底（卡+通知+主界面）。 */
    private fun wakeUpLive() {
        if (wakePanelShown) return
        wakePrepare()
        val cmd = stripWakePrefix(lastPartialHeard)
        wakePanelShown = FloatingDotService.showWakePanel(this, cmd)
        if (!wakePanelShown) {
            finishCheck()
            wakeFallback(cmd)
            return
        }
        // 这一轮最多再听 8 秒：超时把已听到的指令交出去，
        // 没指令就让底部胶囊另听一句，不无限占麦克风
        val gen = ++checkGen
        main.postDelayed({
            if (checking.get() && gen == checkGen && wokeThisCheck) {
                finishCheck()
                val heardCmd = HeardText.normalize(stripWakePrefix(lastPartialHeard))
                val handed = if (heardCmd.isNotBlank())
                    FloatingDotService.wakeCommandFinal(this, heardCmd)
                else FloatingDotService.startWakeListening(this)
                if (!handed) wakeFallback(heardCmd, 1)
            }
        }, 8000L)
    }

    /** 一轮识别已结束才确认唤醒：弹底部窗，带指令直接交，
     *  只喊了词就让底部胶囊接着听一句。 */
    private fun wakeUpFinal(heard: String) {
        wakePrepare()
        val cmd = HeardText.normalize(stripWakePrefix(heard))
        wakePanelShown = FloatingDotService.showWakePanel(this, cmd)
        if (!wakePanelShown) {
            wakeFallback(cmd)
            return
        }
        val handed = if (cmd.isNotBlank())
            FloatingDotService.wakeCommandFinal(this, cmd)
        else FloatingDotService.startWakeListening(this)
        if (!handed) wakeFallback(cmd)
    }

    private fun hasOverlayPermission(): Boolean =
        Build.VERSION.SDK_INT < 23 ||
            Settings.canDrawOverlays(this)

    /** 试弹底部窗并交指令/接着听：两步都成才算成。 */
    private fun tryShowWakePanel(cmd: String): Boolean {
        if (!FloatingDotService.showWakePanel(this, cmd))
            return false
        val handed = if (cmd.isNotBlank())
            FloatingDotService.wakeCommandFinal(this, cmd)
        else FloatingDotService.startWakeListening(this)
        wakePanelShown = handed
        if (handed) hideWakeCard()
        return handed
    }

    /**
     * 底部窗没弹出来：有悬浮窗权限只重试底部窗
     * （前台服务拉起、延时递增），重试用完发通知点
     * 重试+悬浮卡点重试，绝不直接拉主界面；只有没
     * 悬浮窗权限才进主界面，并明说原因和开启路。
     * attempt=已尝试次数。已听到的指令全程不丢。
     */
    private fun wakeFallback(cmd: String = "",
                             attempt: Int = 1) {
        when (WakeLaunchLogic.route(
                hasOverlayPermission(), attempt)) {
            WakeLaunchLogic.Route.MAIN_NO_PERMISSION -> {
                updateStandbyNotice(
                    WakeLaunchLogic.mainFallbackText())
                postWakeNotification(cmd, mainFallback = true)
                runCatching {
                    startActivity(wakeMainIntent(cmd))
                }.onFailure {
                    AppLog.swallowed("WakeService", it) }
            }
            WakeLaunchLogic.Route.RETRY_PANEL,
            WakeLaunchLogic.Route.BOTTOM_PANEL -> {
                updateStandbyNotice("底部窗没弹出来，正在重试…")
                main.postDelayed({
                    if (!tryShowWakePanel(cmd))
                        wakeFallback(cmd, attempt + 1)
                }, WakeLaunchLogic.retryDelayMs(attempt))
            }
            WakeLaunchLogic.Route.NOTIFY_RETRY -> {
                updateStandbyNotice(
                    WakeLaunchLogic.panelFailedText())
                showWakeCard(cmd)
                postWakeNotification(cmd, mainFallback = false)
                // 底部窗没起来、会话没开始：交接租约别挡着
                // 二次唤醒，用户马上再喊就能进（点卡重试
                // 底部窗的路也不受影响）
                resumeStandby(this)
            }
        }
    }

    private fun wakeMainIntent(cmd: String): Intent =
        // 带内部令牌：全屏通知/直达主界面的唤醒指令才会被认
        InternalIntent.attach(this,
            UiBridge.mainIntent(this))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply {
                putExtra(UiBridge.EXTRA_WAKE_NO_OVERLAY, true)
                if (cmd.isNotBlank())
                    putExtra(UiBridge.EXTRA_WAKE_TEXT, cmd)
                else putExtra(UiBridge.EXTRA_WAKE_LISTEN, true)
            }

    private fun wakeIntent(cmd: String = ""): PendingIntent =
        PendingIntent.getActivity(
            this, 71, wakeMainIntent(cmd),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)

    /** Android 14 起全屏通知要用户手动授予；没授予时 setFullScreenIntent
     *  只会被系统降级成普通通知、锁屏弹不出来，还看不出原因。 */
    private fun canUseFullScreen(nm: NotificationManager): Boolean =
        Build.VERSION.SDK_INT < 34 ||
            runCatching { nm.canUseFullScreenIntent() }.getOrDefault(false)

    /** 底部窗重试通知的点击意图：走前台服务重试底部窗，
     *  不拉主界面。 */
    private fun wakeRetryIntent(cmd: String): PendingIntent {
        val intent = Intent(this, WakeService::class.java)
            .setAction(ACTION_WAKE_RETRY)
            .putExtra(EXTRA_RETRY_CMD, cmd)
        return if (Build.VERSION.SDK_INT >= 26)
            PendingIntent.getForegroundService(this, 76, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
        else PendingIntent.getService(this, 76, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)
    }

    /**
     * 唤醒通知分两路：没悬浮窗权限才全屏通知+主界面
     * 并明说；有权限但底部窗没弹出来只发重试通知，
     * 点它重试底部窗，绝不全屏拉主界面。通知不露
     * 指令原文（锁屏/旁人可见）。
     */
    private fun postWakeNotification(cmd: String = "",
                                     mainFallback: Boolean) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(
                "ap2_wake_call", "Aperio 唤醒界面",
                NotificationManager.IMPORTANCE_HIGH).apply {
                description = "喊「小欧小欧」后弹出 Aperio"
            })
            val fullScreenOk = mainFallback &&
                canUseFullScreen(nm)
            val builder = NotificationCompat.Builder(this, "ap2_wake_call")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("小欧在听…")
                .setContentText(when {
                    !mainFallback ->
                        WakeLaunchLogic.panelFailedText()
                    cmd.isNotBlank() ->
                        WakeLaunchLogic.mainFallbackText() +
                            "听到了指令，点开发送。"
                    else -> WakeLaunchLogic.mainFallbackText() +
                        "说吧，听完自动发。"
                })
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(
                    if (mainFallback) wakeIntent(cmd)
                    else wakeRetryIntent(cmd))
                .setAutoCancel(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setTimeoutAfter(
                    if (mainFallback) 15000L else 30000L)
            if (!mainFallback) {
                // 有权限不全屏、不拉主界面，只等点重试
            } else if (fullScreenOk) {
                builder.setFullScreenIntent(wakeIntent(cmd), true)
            } else {
                val grant = PendingIntent.getActivity(this, 75,
                    Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                        Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE)
                builder.addAction(android.R.drawable.ic_dialog_info,
                    "开启全屏通知", grant)
            }
            nm.notify(71, builder.build())
        }.onFailure { AppLog.swallowed("WakeService", it) }
    }

    /** 悬浮唤醒卡：底部窗重试用完才出，贴底部居中，
     *  点它重试底部窗不进主界面；15 秒自动消失。 */
    private fun showWakeCard(cmd: String = "") {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) return
        hideWakeCard()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val card = TextView(this).apply {
            text = "☁  底部窗没弹出来，点我重试"
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(36, 52, 71))
            textSize = 16f
            setPadding(dp(22), dp(13), dp(22), dp(13))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    Color.argb(238, 244, 250, 255),
                    Color.argb(228, 196, 228, 255),
                    Color.argb(232, 255, 220, 238)
                )
            ).apply {
                cornerRadius = dp(28).toFloat()
                setStroke(maxOf(1, dp(1)), Color.argb(210, 255, 255, 255))
            }
            elevation = dp(10).toFloat()
            setOnClickListener {
                hideWakeCard()
                // 点卡只重试底部窗，有权限不拉主界面
                if (!tryShowWakePanel(cmd))
                    wakeFallback(cmd, 1)
            }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                // 锁屏上也要看得见、亮着屏等用户说话
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            // 没悬浮窗权限时的兜底卡也贴底部胶囊，不贴顶部
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(28); DisplayRefresh.applyTo(this, this@WakeService)
        }
        val wm = getSystemService(WindowManager::class.java) ?: return
        runCatching { wm.addView(card, lp) }
            .onSuccess {
                wakeCard = card
                main.postDelayed({ hideWakeCard() }, 15000L)
            }
    }

    private fun hideWakeCard() {
        wakeCard?.let { card ->
            runCatching {
                getSystemService(WindowManager::class.java)?.removeView(card)
            }.onFailure { AppLog.swallowed("WakeService", it) }
        }
        wakeCard = null
    }

    /**
     * 一轮确认识别收尾。falseKind：0=唤醒成功/主动取消，
     * 1=噪声误触发（没人说话），2=听到说话但不是唤醒词，
     * 3=识别器自身故障/启动太慢（不惩罚用户）。
     * 以前两种误触发共用 3.5 秒固定惩罚：惩罚一过环境声还在，
     * 立刻再触发、再响提示音，无限连环。现在噪声误触发惩罚
     * 逐次翻倍（4→8→16→32→60 秒封顶）真停响；真人说话没喊对
     * 只轻罚、连环多次（电视/旁人）才拉长，用户重喊不受长挡，
     * 贴近大声喊还能绕过惩罚（见待命 loudBypass）。
     */
    private fun finishCheck(falseKind: Int = 0) {
        // CAS 抢收尾权：finishCheck/ACTION_PAUSE/待命触发交叉时
        // 只有抢到 true->false 的那方收尾，另一方直接返回，
        // 不重复销毁识别器、也不清掉新一轮刚置位的 checking
        if (!checking.compareAndSet(true, false)) return
        checkingSince = 0L
        wakeLog("check_finish", "falseKind=$falseKind")
        // 误唤醒计数：1=噪声 2=说话非唤醒词 3=识别故障，
        // 0=成功/取消不记（成功在命中点已带分记过）
        when (falseKind) {
            1 -> WakeStatsStore.record(this, WakeEventKind.FALSE_NOISE)
            2 -> WakeStatsStore.record(this, WakeEventKind.FALSE_SPEECH)
            3 -> WakeStatsStore.record(this, WakeEventKind.FAULT)
        }
        wakePanelShown = false
        checkGen++
        recognizerRoundGen++
        recognizerReady = false
        // 取消后销毁：复用已取消的识别器下一轮常报忙/客户端错，
        // 喊了没反应；下一个在待命开始时预建（ensureRecognizer）
        destroyRecognizer()
        keepMusicRoute(afterOwnCheck = true)
        // 0.7 秒后恢复媒体音量（盖住结束提示音）；下一轮确认识别
        // 若更早开始，muteEarcon 会取消这个延时保持静音
        earconMute.scheduleUnmute(700L)
        // 识别结束提示音屏蔽：待命马上恢复也先不计分，
        // 不让听筒里那声响把下一轮识别自己触发出来
        triggerBlankUntil =
            maxOf(triggerBlankUntil, System.currentTimeMillis() + 500L)
        val now = System.currentTimeMillis()
        if (falseKind == 0) {
            // 唤醒成功/主动取消：停顿门控和故障连环都清零，
            // 答完恢复待命马上能再喊
            awaitingQuietDip = false
            faultStreak = 0
        } else {
            // 失败后等声音停顿再重新触发：持续环境声/电视不许
            // 屏蔽一过就立刻再启动一轮识别连环响（见字段注释）
            awaitingQuietDip = true
            awaitingQuietDipSince = now
            if (falseKind == 3) {
                // 识别器故障连环：屏蔽逐次拉长（4→10→20→30 秒），
                // 引擎连不上/不支持中文时不再每停顿一次就报错一轮；
                // 不抬门限、不记误触发，屏蔽过后正常音量仍能喊，
                // 用户关开开关/重置立即清零
                faultStreak = if (now - lastFaultAt < 180_000L)
                    faultStreak + 1 else 1
                lastFaultAt = now
                triggerBlankUntil = maxOf(triggerBlankUntil,
                    now + WakeStandbyLogic.faultBlankMs(faultStreak))
                wakeLog("check_fault_blank",
                    "streak=$faultStreak " +
                        "blankMs=${WakeStandbyLogic.faultBlankMs(faultStreak)}",
                    warn = true)
            } else {
                // 识别真跑通了（没匹配/听到不是唤醒词）：故障清零
                faultStreak = 0
            }
        }
        when (falseKind) {
            1 -> {
                falseStreak = if (now - lastFalseAt < 120000L)
                    falseStreak + 1 else 1
                lastFalseAt = now
                penaltyFactor = minOf(2.4, 1.5 + falseStreak * 0.25)
                val backoffSec = minOf(60L, 4L shl minOf(4, falseStreak - 1))
                penaltyUntil = now + backoffSec * 1000L
                if (falseStreak >= 3) updateStandbyNotice(
                    "周围太吵，唤醒先歇一会儿；贴近大声喊「小欧小欧」仍可唤醒")
            }
            2 -> {
                speechFalseStreak = if (now - lastSpeechFalseAt < 60000L)
                    speechFalseStreak + 1 else 1
                lastSpeechFalseAt = now
                when {
                    // v0.53.78 惩罚减轻：用户连喊几次没被认出时，
                    // 旧惩罚（3 次起门限翻倍 10 秒）会把人锁在外面，
                    // 表现为「越喊越没反应」
                    speechFalseStreak >= 8 -> {
                        penaltyFactor = 1.7
                        penaltyUntil = now + 15000L
                    }
                    speechFalseStreak >= 5 -> {
                        penaltyFactor = 1.35
                        penaltyUntil = now + 5000L
                    }
                    else -> {
                        // 用户连喊没被认出时不能越罚越聋：前几次
                        // 只留极短屏蔽，马上重喊就能进
                        penaltyFactor = 1.08
                        penaltyUntil = now + 400L
                    }
                }
            }
        }
        // 唤醒成功时 startStandby 会自己等抑制期过（云朵窗听完）再恢复；
        // 再补一个 1 秒后的恢复，防旧待命线程还没退出时那次被吞掉
        if (running) {
            main.postDelayed({ startStandby() }, 250L)
            main.postDelayed({ startStandby() }, 1000L)
        }
    }

    override fun onDestroy() {
        ServiceGuard.guardUnit("WakeService") { onDestroyInner() }
    }

    private fun onDestroyInner() {
        if (instance === this) instance = null
        // 先恢复媒体音量再清回调：延时恢复被 removeCallbacksAndMessages
        // 清掉的话，静音会一直留着
        unmuteEarcon()
        hideWakeCard()
        running = false
        checking.set(false)
        checkingSince = 0L
        // 只递增代次 + stop() 逼待命线程的 read 返回，由待命线程
        // 自己在 finally 里 release。旧版主线程直接 release：
        // read 还堵在 native 层时释放录音对象会崩（竞态）。
        // 线程已退出时 record 本就是 null；read 若死活不返回，
        // 录音对象宁可晚释放也不能跨线程强拆。
        standbyGen++
        wakeLog("destroy")
        foregroundStarted = false
        main.removeCallbacks(standbyWatchdog)
        main.removeCallbacksAndMessages(null)
        runCatching { record?.stop() }.onFailure { AppLog.swallowed("WakeService", it) }
        destroyRecognizer(cancelFirst = false)
        keepMusicRoute(afterOwnCheck = true)
        super.onDestroy()
    }
}

