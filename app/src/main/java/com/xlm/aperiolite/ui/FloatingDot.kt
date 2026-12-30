package com.xlm.aperiolite.ui
import com.xlm.aperiolite.data.*
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.ServiceGuard
import com.xlm.aperiolite.core.AppExecutors
import android.Manifest
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.xlm.aperiolite.core.AutoToolRouter
import com.xlm.aperiolite.core.AnthropicNative
import com.xlm.aperiolite.core.GeminiNative
import com.xlm.aperiolite.core.InternalIntent
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.PermissionGuard
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.core.ToolProgress
import com.xlm.aperiolite.data.AutoMemory
import com.xlm.aperiolite.data.QualifierScope
import com.xlm.aperiolite.data.DeferredMemoryExtractor
import com.xlm.aperiolite.data.ContextualDelete
import com.xlm.aperiolite.data.ContextualSave
import com.xlm.aperiolite.data.FakeToolCallGuard
import com.xlm.aperiolite.data.ZeroActionGuard
import com.xlm.aperiolite.data.RefusalGuard
import com.xlm.aperiolite.data.ModelToolSupport
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.data.chatCompletionsUrl
import com.xlm.aperiolite.local.LocalEngine
import com.xlm.aperiolite.tools.BuiltinPlugins
import com.xlm.aperiolite.tools.contextualDeleteText
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.defaultTools
import com.xlm.aperiolite.tools.gateDecision
import com.xlm.aperiolite.tools.confirmedArgAfterUserConfirm
import com.xlm.aperiolite.tools.GateDecision
import com.xlm.aperiolite.tools.ExternalTaint
import com.xlm.aperiolite.tools.toolFromModelCall
import com.xlm.aperiolite.tools.ToolPipeline
import com.xlm.aperiolite.tools.dormantDirectTool
import com.xlm.aperiolite.voice.SpeechSilence
import com.xlm.aperiolite.tools.ToolQueueItem
import com.xlm.aperiolite.tools.ToolQueueResult
import com.xlm.aperiolite.tools.formatToolQueueResults
import com.xlm.aperiolite.tools.planToolQueueFallback
import com.xlm.aperiolite.tools.toolQueueItemsFromCalls
import com.xlm.aperiolite.tools.toolActionLabel
import com.xlm.aperiolite.tools.toolDoneLabel
import com.xlm.aperiolite.tools.TOOL_LOOP_NO_PROGRESS_HINT
import com.xlm.aperiolite.tools.isToolLoopNoProgress
import com.xlm.aperiolite.tools.planToolLoopFallback
import com.xlm.aperiolite.tools.ReadOnlySuccessClosure
import com.xlm.aperiolite.tools.planToolLoopNext
import com.xlm.aperiolite.tools.resetToolLoopLedger
import com.xlm.aperiolite.tools.toolLoopSignature
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import com.xlm.aperiolite.voice.CallBargeIn
import com.xlm.aperiolite.voice.FollowUpSilenceLogic
import com.xlm.aperiolite.voice.MicEntry
import com.xlm.aperiolite.voice.MicListenWatchdogLogic
import com.xlm.aperiolite.voice.MicOwnerStateMachine
import com.xlm.aperiolite.voice.WakeService
import com.xlm.aperiolite.voice.HeardText
import com.xlm.aperiolite.voice.VoiceInput
import com.xlm.aperiolite.voice.SentenceSpeaker
import com.xlm.aperiolite.voice.EchoFilter
import com.xlm.aperiolite.voice.SpokenTape
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
/**
 * 流光玻璃悬浮光点：贴边半隐藏→完整光点→小窗；可收回边缘、
 * 拖入底部取消区隐藏，也可拖到屏幕中间进入圈选翻译/搜索。
 */
class FloatingDotService : Service() {
    internal enum class Mode { EDGE, DOT, PANEL, WAKE, CALL }
    internal val handler = Handler(Looper.getMainLooper())
    internal var wm: WindowManager? = null
    internal var root: FrameLayout? = null
    internal var orb: GlassOrbView? = null
    internal var panel: LinearLayout? = null
    internal var statusView: TextView? = null
    internal var bodyView: TextView? = null
    internal var userBubble: TextView? = null
    internal var chatScroll: ScrollView? = null
    @Volatile internal var chatFollowBottom: Boolean = true
    internal var panelChatColumn: LinearLayout? = null
    internal var panelHistoryColumn: LinearLayout? = null
    internal var wakeHistoryColumn: LinearLayout? = null
    internal var inputView: EditText? = null
    internal var panelPreviewRow: LinearLayout? = null
    internal var panelPreviewText: String = ""
    internal var panelRespeaking: Boolean = false
    private var cancelZone: TextView? = null
    private var circleHint: TextView? = null
    internal var stopPill: TextView? = null
    internal var stopPillParams: WindowManager.LayoutParams? = null
    internal var lastPillShown = false
    internal var lastPillX = -1
    internal var lastPillY = -1
    private var taskStopPolling = false
    internal var params: WindowManager.LayoutParams? = null
    private var cancelParams: WindowManager.LayoutParams? = null
    @Volatile internal var mode = Mode.EDGE
    internal var sideRight = true
    internal var anchorY = 320
    /** 自由停放的横坐标；-1 = 贴边（sideRight 决定哪一侧）。 */
    internal var anchorX = -1
    internal var appForeground = false
    @Volatile private var chatInputFocused = false
    private var animator: ValueAnimator? = null
    private var recognizer: SpeechRecognizer? = null
    private var recognizerEngine: String? = null
    @Volatile internal var listening = false
    private var listenGen = 0
    internal var listenStartedAt = 0L
    internal var listenLastActivityAt = 0L
    private var lastListenPartial = ""
    internal var lastListenPartialAt = 0L
    private var wakeMode = false
    private var wakeRetryLeft = 0
    internal var wakeVoiceSession = false
    @Volatile internal var liveCallMode = false
    internal var liveCallBtn: TextView? = null
    internal var wakeContinuous = false
    internal var wakeFollowUpListening = false
    private var wakeSilentLeft = 0
    internal var followUpChainStartAt = 0L
    internal var followUpChainPartialAt = 0L
    internal var followUpChainActivityAt = 0L
    internal fun resetFollowUpChain() {
        followUpChainStartAt = FollowUpSilenceLogic.chainStart(
            0L, System.currentTimeMillis(), newChain = true)
        followUpChainPartialAt = 0L
        followUpChainActivityAt = followUpChainStartAt
    }
    private var manualAfterCheckAt = 0L
    internal fun clearFollowUpChain() {
        followUpChainStartAt = 0L
        followUpChainPartialAt = 0L
        followUpChainActivityAt = 0L
    }
    @Volatile internal var wakeSpeaker: SentenceSpeaker? = null
    private val bargeToken = Any()
    private val micHoldToken = Any()
    private fun acquireBarge() {
        WakeService.holdStandbyForSession(micHoldToken)
        CallBargeIn.acquire(this, bargeToken, callMode = false,
            provider = {
                !destroyed && mode == Mode.WAKE &&
                    MicOwnerStateMachine.bargeInterruptible(
                        listening, sending,
                        wakeSpeaker?.isSpeaking() == true,
                        pendingWakeTool != null)
            },
            handler = { onBargeIn() })
    }
    internal fun releaseBarge() {
        CallBargeIn.release(this, bargeToken)
    }
    /** 打字聚焦持有待命让开（令牌，不靠 15 秒租约）：
     *  聚焦不打字租约到期待命回来录音=麦克风一直占用。 */
    internal fun holdMicForTyping() =
        WakeService.holdStandbyForSession(micHoldToken)
    /** 失焦且会话真闲着才放持有；忙时归会话结束路放。 */
    internal fun releaseMicForTyping() {
        if (!listening && !sending && !wakeContinuous &&
            pendingWakeTool == null &&
            wakeSpeaker?.isSpeaking() != true)
            WakeService.releaseStandbyForSession(micHoldToken, this)
    }
    /**
     * 会话真结束统一收口：释放插话监听、撤麦克风前台服务、
     * 销毁预建识别器、放待命回来（马上能再喊）。以前各结束
     * 路径散写这几件，漏一件就是麦克风一直占用/前台服务
     * 不撤/二次唤不醒。幂等，重复调用无副作用。
     * 注意：窗还开着打字/等确认时不走这里——前台服务保活
     * 底部窗不能因释放麦被系统杀掉，那两态只放插话监听。
     */
    private fun releaseMicSession() {
        releaseBarge()
        stopWakeForeground()
        destroyPreparedRecognizer()
        WakeService.releaseStandbyForSession(micHoldToken, this)
    }
    /**
     * 生成/朗读中用户插话：停播+停生成（代次作废在飞请求），
     * 立刻转听把插话录下来当新一句，不用等念完、不用点暂停。
     * 等确认时插话转听确认句。已在听/不在唤醒窗不处理。
     */
    private fun onBargeIn() {
        if (destroyed || mode != Mode.WAKE || listening) return
        if (!sending && pendingWakeTool == null &&
            wakeSpeaker?.isSpeaking() != true) return
        wakeSpeaker?.stop()
        if (pendingWakeTool != null) {
            startListening(wake = true, retry = 2, confirm = true,
                micSettleMs = 200L)
            return
        }
        if (sending) {
            wakeGen++
            wakeCall?.cancel(); wakeCall = null
            sending = false
            Stop.stop()
            wakeAnswer?.text = "已打断，接着说…"
        }
        wakeVoiceSession = true
        wakeContinuous = true
        wakeSilentLeft = WakeFollowUpLogic.SILENT_ROUNDS
        wakeInput?.apply { setText(""); hint = "接着说…" }
        wakeChipsRow?.visibility = View.VISIBLE
        showWakeSheet(expanded = true)
        resetFollowUpChain()
        startListening(wake = true, retry = 2, followUp = true,
            micSettleMs = 200L)
        scheduleFollowUpSilenceCheck(wakeGen) // 认新代次
    }
    /** 销毁预建未听的识别器：会话结束真释放，不留绑定占麦。 */
    private fun destroyPreparedRecognizer() {
        if (listening) return
        runCatching { recognizer?.cancel() }
            .onFailure { AppLog.swallowed("FloatingDot", it) }
        runCatching { recognizer?.destroy() }
            .onFailure { AppLog.swallowed("FloatingDot", it) }
        recognizer = null; recognizerEngine = null
    }
    private var wakeAckCount = 0
    @Volatile internal var sending = false
    @Volatile internal var destroyed = false
    internal var wakeSheet: LinearLayout? = null
    internal var wakeContent: LinearLayout? = null
    internal var wakeUserBubble: TextView? = null
    internal var wakeAnswer: TextView? = null
    internal var wakeDecisionRow: LinearLayout? = null
    internal var wakeInput: EditText? = null
    internal var wakeCapsuleBtn: TextView? = null
    internal var wakeConfirmRow: LinearLayout? = null
    internal var wakeChipsRow: LinearLayout? = null
    internal var wakePauseBtn: TextView? = null
    private var wakeExpanded = false
    private var wakeKeepPanelGeometry = false
    private var wakePanelOriginY = 0
    internal var wakeGen = 0
    private var wakeCall: Call? = null
    internal var pendingWakeTool: Triple<Tool, String, String>? = null
    internal var wakeConfirmListening = false
    private var pendingWakeQueueActive = false
    private var pendingWakeDirectLabel = ""
    private var pendingWakeQueueRest: List<ToolQueueItem> = emptyList()
    private var pendingWakeQueueResults: List<ToolQueueResult> =
        emptyList()
    private var pendingWakeReturnToModel = false
    private var pendingWakeLoopSig = ""
    private var pendingWakeLoopImage = ""
    private var wakeLoopRound = 0
    private var wakeLoopLastSig = ""
    private var wakeLoopLastObs = ""
    private var wakeLoopWarnedSig = ""
    private var wakeLedgerHistory:
        List<Pair<String, String>> = emptyList()
    private var pendingWakeTimeoutRunnable: Runnable? = null
    private var pendingWakeSeq = 0
    private fun armWakePendingTimeout(
        pending: Triple<Tool, String, String>) {
        disarmWakePendingTimeout()
        val seq = ++pendingWakeSeq
        val r = Runnable {
            if (seq == pendingWakeSeq && !destroyed &&
                pendingWakeTool == pending) {
                pendingWakeTool = null
                wakeConfirmRow?.visibility = View.GONE
                if (wakeConfirmListening) stopListening()
                cancelWakePending(pending, timeout = true)
            }
        }
        pendingWakeTimeoutRunnable = r
        handler.postDelayed(r, 120_000L)
    }
    internal fun disarmWakePendingTimeout() {
        pendingWakeSeq++
        pendingWakeTimeoutRunnable?.let { handler.removeCallbacks(it) }
        pendingWakeTimeoutRunnable = null
    }
    private var wakeSavedGen = -1
    private var imeBottomInset = 0
    private var lastSettledImeBottom = -1
    private var panelImeOriginY: Int? = null
    private var wakeImeLayoutRunnable: Runnable? = null
    internal var callSheet: LinearLayout? = null
    private var callStatusView: TextView? = null
    private var callScreenBtn: TextView? = null
    internal var dotBaseSize = 68
    internal var dotTintColor = Color.rgb(64, 160, 255)
    internal var dotOpacity = 0.94f
    internal var dotStyle = "halo"
    internal val screenW: Int get() = resources.displayMetrics.widthPixels
    internal val screenH: Int get() = resources.displayMetrics.heightPixels
    internal fun dp(v: Int): Int = (v * density).toInt()
    private fun wakeH() = if (wakeExpanded) wakeExpandedH else wakeCapsuleH
    private fun wakeY(h: Int): Int =
        max(dp(36), screenH - h - dp(12) - imeBottomInset)
    private val callW get() = min(dp(316), screenW - dp(16))
    private val callH get() = textDp(58)
    internal val idleRunnable = object : Runnable {
        override fun run() {
            if (mode == Mode.CALL) return // 通话胶囊不自动收，挂断才走
            val userTyping = mode == Mode.WAKE &&
                wakeInput?.text?.toString()?.isNotBlank() == true
            if (WakeCapsuleTtlLogic.idleShouldRecheck(listening,
                    sending, pendingWakeTool != null, userTyping)) {
                if (userTyping) holdMicForTyping()
                handler.postDelayed(this,
                    WakeCapsuleTtlLogic.IDLE_RECHECK_MS)
                return
            }
            if (mode == Mode.WAKE) closeWakeSheet()
            else if (!appForeground) showEdge(animated = true)
        }
    }
    private var wakeDestroyRunnable: Runnable? = null
    private var wakeHardDestroyRunnable: Runnable? = null
    internal fun cancelWakeDestroyTtl() {
        wakeDestroyRunnable?.let { handler.removeCallbacks(it) }
        wakeDestroyRunnable = null
        wakeHardDestroyRunnable?.let { handler.removeCallbacks(it) }
        wakeHardDestroyRunnable = null
    }
    private fun scheduleWakeDestroyTtl(gen: Int) {
        cancelWakeDestroyTtl()
        val r = Runnable {
            wakeDestroyRunnable = null
            val typingDraft = wakeInput?.hasFocus() == true &&
                wakeInput?.text?.toString()?.isNotBlank() == true
            if (WakeCapsuleTtlLogic.shouldDestroy(gen, wakeGen,
                    mode == Mode.WAKE, listening, sending,
                    wakeContinuous, pendingWakeTool != null,
                    typingDraft)) closeWakeSheet()
            else if (mode == Mode.WAKE && gen == wakeGen)
                scheduleIdle() // 草稿挡下：60 秒硬 TTL 必收
        }
        wakeDestroyRunnable = r
        handler.postDelayed(r, WakeCapsuleTtlLogic.DESTROY_AFTER_END_MS)
        val hard = Runnable {
            wakeHardDestroyRunnable = null
            if (WakeCapsuleTtlLogic.shouldHardDestroy(gen, wakeGen,
                    mode == Mode.WAKE, listening, sending,
                    wakeContinuous, pendingWakeTool != null))
                closeWakeSheet()
            else if (mode == Mode.WAKE && gen == wakeGen)
                scheduleIdle() // 还在听/答=已接着用，不 yank
        }
        wakeHardDestroyRunnable = hard
        handler.postDelayed(hard, WakeCapsuleTtlLogic.HARD_TTL_MS)
    }
    private val statusRunnable = object : Runnable {
        override fun run() {
            ServiceGuard.guardUnit("FloatingDot") {
                if (!appForeground && mode != Mode.EDGE) refreshStatus()
            }
            if (!destroyed) handler.postDelayed(this, 4_000)
        }
    }
    private val taskStopRunnable = object : Runnable {
        override fun run() {
            if (destroyed) return
            ServiceGuard.guardUnit("FloatingDot") {
                refreshTaskStopPill()
                if (listening || sending || wakeContinuous ||
                    pendingWakeTool != null ||
                    wakeSpeaker?.isSpeaking() == true)
                    WakeService.holdStandbyForSession(micHoldToken)
            }
            handler.postDelayed(this, 500)
        }
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int,
                                startId: Int): Int =
        ServiceGuard.guard("FloatingDot", START_NOT_STICKY) {
            onStartCommandInner(intent)
        }

    private fun onStartCommandInner(intent: Intent?): Int {
        instance = this
        if (intent?.action == ACTION_REFRESH_APPEARANCE) {
            refreshDotAppearance()
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP_TASK) {
            if (root != null) {
                stopTaskFromOverlay()
                return START_STICKY
            }
            if (FloatingTaskNotification.externalTaskRunning) {
                Stop.stop()
                runCatching { FloatingTaskNotification.stopExternal() }.onFailure { AppLog.swallowed("FloatingDot", it) }
            }
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_CHAT_INPUT_FOCUS) {
            chatInputFocused = intent.getBooleanExtra(EXTRA_CHAT_INPUT_FOCUSED, false)
            if (chatInputFocused && appForeground) {
                // 主聊天输入框正在编辑时让底部语音悬浮面板让位，避免遮住输入区/键盘。
                root?.visibility = View.GONE
            } else if (appForeground && mode == Mode.WAKE) {
                root?.visibility = View.VISIBLE
                showWakeSheet(wakeExpanded)
            }
            return START_STICKY
        }
        if (intent?.action == ACTION_FOREGROUND) {
            appForeground = intent.getBooleanExtra(EXTRA_FOREGROUND, false)
            if (appForeground) {
                if (mode != Mode.WAKE) {
                    handler.removeCallbacks(idleRunnable)
                    if (mode != Mode.CALL) stopListening()
                    root?.visibility = View.GONE
                    hideCancelZone()
                    hideCircleHint()
                }
            } else {
                root?.visibility = View.VISIBLE
                refreshStatus()
                when {
                    mode == Mode.CALL -> showCallSheet()
                    root != null && !wakeMode && mode != Mode.WAKE ->
                        showEdge(animated = false)
                }
            }
            return START_STICKY
        }
        val wakeAction = intent?.action == ACTION_WAKE_PANEL ||
            intent?.action == ACTION_WAKE_LISTEN ||
            intent?.action == ACTION_WAKE_FINAL
        val callAction = intent?.action == ACTION_CALL_OVERLAY
        if (wakeAction || callAction) {
            startWakeForeground()
            if (!wakeForeground) { stopSelf(); return START_NOT_STICKY }
        }
        loadDotAppearance()
        if (root == null) {
            val prefs = getSharedPreferences("lite", MODE_PRIVATE)
            sideRight = prefs.getBoolean(KEY_SIDE_RIGHT, true)
            anchorY = prefs.getInt(KEY_ANCHOR_Y, dp(300))
            anchorX = prefs.getInt(KEY_ANCHOR_X, -1)
            if (!createOverlay()) {
                val cmd = intent?.getStringExtra(EXTRA_WAKE_TEXT)
                    .orEmpty().ifBlank { pendingWakePartial }
                val hasOverlay =
                    android.os.Build.VERSION.SDK_INT < 23 ||
                        android.provider.Settings
                            .canDrawOverlays(this)
                val retryCount = intent?.getIntExtra(
                    EXTRA_WAKE_RETRY_COUNT, 0) ?: 0
                if (wakeAction && hasOverlay &&
                    retryCount < WakeLaunchLogic
                        .MAX_PANEL_ATTEMPTS - 1) {
                    val action = intent?.action
                    handler.postDelayed({
                        if (!destroyed && root == null)
                            runCatching {
                                startForegroundService(
                                    Intent(this,
                                        FloatingDotService::class.java)
                                        .setAction(action)
                                        .putExtra(EXTRA_WAKE_TEXT,
                                            cmd)
                                        .putExtra(
                                            EXTRA_WAKE_RETRY_COUNT,
                                            retryCount + 1))
                            }.onFailure {
                                AppLog.swallowed(
                                    "FloatingDot", it) }
                    }, WakeLaunchLogic.retryDelayMs(retryCount))
                    return START_STICKY
                }
                if (wakeAction && hasOverlay) {
                    postWakePanelRetryNotification(this, cmd,
                        intent?.action, ACTION_WAKE_FINAL,
                        ACTION_WAKE_LISTEN, EXTRA_WAKE_TEXT,
                        EXTRA_WAKE_RETRY_COUNT)
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (wakeAction) runCatching {
                    startActivity(InternalIntent.attach(this,
                        Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP))
                        .apply {
                            putExtra(MainActivity
                                .EXTRA_WAKE_NO_OVERLAY, true)
                            if (cmd.isNotBlank()) putExtra(
                                MainActivity.EXTRA_WAKE_TEXT, cmd)
                            else putExtra(
                                MainActivity.EXTRA_WAKE_LISTEN, true)
                        })
                }.onFailure { AppLog.swallowed("FloatingDot", it) }
                stopSelf()
                return START_NOT_STICKY
            }
            running = true
            handler.post(statusRunnable)
            if (!taskStopPolling) {
                taskStopPolling = true
                handler.post(taskStopRunnable)
            }
        }
        if (callAction) {
            appForeground = intent?.getBooleanExtra(EXTRA_FOREGROUND, true)
                ?: true
            mode = Mode.CALL
            refreshCallSheet()
            root?.visibility = if (appForeground) View.GONE else View.VISIBLE
            if (!appForeground) showCallSheet()
            return START_STICKY
        }
        if (wakeAction) {
            root?.visibility = View.VISIBLE
            when (intent?.action) {
                ACTION_WAKE_PANEL -> showWakePanelInternal(pendingWakePartial)
                ACTION_WAKE_LISTEN -> ackThenListenInternal()
                ACTION_WAKE_FINAL -> {
                    showWakePanelInternal(pendingWakePartial)
                    dispatchWakeFinalInternal(
                        intent.getStringExtra(EXTRA_WAKE_TEXT).orEmpty())
                }
            }
            return START_STICKY
        }
        root?.visibility = if (appForeground) View.GONE else View.VISIBLE
        return START_STICKY
    }

    @Volatile private var wakeForeground = false

    private fun startWakeForeground() {
        if (wakeForeground) return
        wakeForeground = ServiceGuard.startForegroundGuarded(
            this, "FloatingDot", WAKE_SESSION_NOTIFICATION_ID,
            wakeForegroundNotification(this),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    }

    private fun stopWakeForeground() {
        if (!wakeForeground) return
        wakeForeground = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            .onFailure { AppLog.swallowed("FloatingDot", it) }
    }

    private fun createOverlay(): Boolean {
        val manager = getSystemService(WindowManager::class.java) ?: return false
        wm = manager
        val frame = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        frame.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                onOutsideTouch(e)
                true
            } else false
        }
        if (Build.VERSION.SDK_INT >= 30) {
            frame.setOnApplyWindowInsetsListener { _, insets ->
                val newIme = insets.getInsets(WindowInsets.Type.ime()).bottom
                if (newIme == lastSettledImeBottom) return@setOnApplyWindowInsetsListener insets
                imeBottomInset = newIme
                if (mode == Mode.PANEL || mode == Mode.WAKE) {
                    wakeImeLayoutRunnable?.let { handler.removeCallbacks(it) }
                    val settle = Runnable {
                        wakeImeLayoutRunnable = null
                        if (!destroyed && (mode == Mode.PANEL || mode == Mode.WAKE)) {
                            lastSettledImeBottom = imeBottomInset
                            val lp = params
                            if (mode == Mode.PANEL) {
                                if (imeBottomInset > 0) {
                                    scrollChatToBottom(force = true)
                                }
                                panelImeOriginY = null
                            } else if (wakeKeepPanelGeometry) {
                                val w = panelW
                                val fullH = panelH
                                val originY = clampY(wakePanelOriginY, fullH)
                                val safeH = if (imeBottomInset > 0)
                                    min(fullH, max(dp(180), screenH - imeBottomInset - dp(24)))
                                else fullH
                                val y = if (imeBottomInset > 0)
                                    FloatingImeLayoutLogic.fitAboveIme(
                                        originY, screenH, imeBottomInset, safeH, dp(12))
                                else originY
                                moveTo(lp?.x ?: panelX(), y, w, safeH, false)
                            } else {
                                val h = wakeH()
                                moveTo(dp(8), wakeY(h), wakeW, h, false)
                            }
                        }
                    }
                    wakeImeLayoutRunnable = settle
                    handler.postDelayed(settle, 90L)
                }
                insets
            }
        }
        val glass = GlassOrbView(this).apply {
            contentDescription = "Aperio AI 悬浮光点"
            isClickable = true
            tintColor = dotTintColor
            opacity = dotOpacity
            style = dotStyle
            setBackgroundColor(Color.TRANSPARENT)
        }
        val mini = buildPanel()
        frame.addView(mini, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        val sheet = buildWakeSheet()
        frame.addView(sheet, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        val (call, callStatus, callScreen) = buildCallSheet(
            this, ::dp,
            { runCatching { onCallToggleScreen?.invoke() }
                .onFailure { AppLog.swallowed("FloatingDot", it) } },
            { runCatching { onCallHangup?.invoke() }
                .onFailure { AppLog.swallowed("FloatingDot", it) } })
        callStatusView = callStatus; callScreenBtn = callScreen
        frame.addView(call, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        frame.addView(glass, FrameLayout.LayoutParams(dotW, dotH))
        root = frame
        orb = glass
        panel = mini
        wakeSheet = sheet
        callSheet = call
        // 前面那次加载时光点还没建，自定义图/光效要在这里补上
        loadDotAppearance()

        val lp = WindowManager.LayoutParams(
            edgeW, edgeH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
            x = edgeX(); DisplayRefresh.applyTo(this, this@FloatingDotService)
            y = clampY(anchorY, edgeH)
        }
        params = lp
        attachDrag(glass, fromPanel = false)
        return runCatching { manager.addView(frame, lp) }
            .onFailure {
                AppLog.swallowed("FloatingDot", it)
                root = null; orb = null; panel = null
                wakeSheet = null; callSheet = null
            }
            .onSuccess {
                mode = Mode.EDGE
                applyModeVisuals()
                if (anchorX >= 0) showEdge(animated = false)
                refreshStatus()
                showCancelZone(); hideCancelZone()
                updateCircleHint(true); hideCircleHint()
            }
            .isSuccess
    }



    internal fun refreshCallSheet() = refreshCallSheetViews(
        callStatusView, callScreenBtn, callOverlayStatus,
        callOverlayScreenOn, ::dp)

    internal fun showCallSheet() {
        if (root == null) return
        mode = Mode.CALL
        handler.removeCallbacks(idleRunnable)
        refreshCallSheet()
        root?.visibility = View.VISIBLE
        moveTo(max(dp(8), screenW - callW - dp(8)),
            max(dp(36), screenH - callH - dp(28)), callW, callH, true)
        applyModeVisuals()
    }

    /** 通话结束收胶囊：原本开着光点就贴边，没开就整服务停掉。 */
    internal fun hideCallSheetInternal() {
        if (mode != Mode.CALL) return
        stopWakeForeground()
        handler.removeCallbacks(idleRunnable)
        when {
            appForeground -> {
                mode = Mode.EDGE
                applyModeVisuals()
                root?.visibility = View.GONE
                if (!PermissionGuard.floatingDesired(this)) stopSelf()
            }
            PermissionGuard.floatingDesired(this) -> showEdge(animated = true)
            else -> stopSelf()
        }
    }

    internal fun refreshWakeCapsuleBtn() {
        wakeCapsuleBtn?.text = when {
            wakeInput?.text?.toString()?.isNotBlank() == true -> "发送"
            listening || sending -> "⏸"
            else -> "⌨"
        }
        wakeCapsuleBtn?.contentDescription = when (wakeCapsuleBtn?.text) {
            "发送" -> "发送文字"
            "⏸" -> "暂停"
            else -> "输入文字"
        }
    }

    /** 点键盘键/输入框：像 Gemini 底部窗一样直接打字，
     *  不拉 AP 主界面。悬浮窗里 SHOW_IMPLICIT 常被系统
     *  吞掉键盘不弹，改强制弹并在窗布局后重试一次。 */
    internal fun focusWakeInput() {
        val input = wakeInput ?: return
        handler.removeCallbacks(idleRunnable)
        if (mode == Mode.WAKE && !wakeExpanded)
            showWakeSheet(expanded = true)
        input.hint = "输入文字…"
        input.requestFocus()
        input.post {
            runCatching {
                val imm = getSystemService(InputMethodManager::class.java)
                if (imm?.showSoftInput(input,
                        InputMethodManager.SHOW_FORCED) != true)
                    imm?.showSoftInput(input,
                        InputMethodManager.SHOW_IMPLICIT)
            }.onFailure { AppLog.swallowed("FloatingDot", it) }
        }
    }

    private fun hideWakeKeyboard() {
        wakeInput?.let { input ->
            runCatching {
                getSystemService(InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(input.windowToken, 0)
            }.onFailure { AppLog.swallowed("FloatingDot", it) }
            input.clearFocus()
        }
        imeBottomInset = 0
    }

    internal fun openAperioFromWake() {
        releaseBarge()
        wakeVoiceSession = false
        wakeContinuous = false
        wakeFollowUpListening = false
        if (listening) stopListening()
        if (!sending && wakeSpeaker?.isSpeaking() != true)
            releaseMicSession()
        else scheduleWakeForegroundRelease(wakeGen)
        hideWakeKeyboard()
        runCatching {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }.onFailure { AppLog.swallowed("FloatingDot", it) }
        handler.postDelayed({
            if (mode == Mode.WAKE && !listening && !sending) {
                if (appForeground) {
                    mode = Mode.EDGE
                    applyModeVisuals()
                    root?.visibility = View.GONE
                } else showEdge(animated = true)
            }
        }, 600L)
    }

    /** 弹出/展开底部胶囊窗。expanded=false 只有倾听胶囊。 */
    internal fun showWakeSheet(expanded: Boolean) {
        if (root == null) return
        if (wakeKeepPanelGeometry && FloatingPanelStateLogic.shouldStayInPanelOnSend(mode.name, wakeKeepPanelGeometry)) {
            mode = Mode.PANEL
            handler.removeCallbacks(idleRunnable)
            root?.visibility = View.VISIBLE
            val lp = params
            val w = panelW
            val currentH = panelH
            val originY = clampY(wakePanelOriginY, currentH)
            val y = if (imeBottomInset > 0)
                clampY(min(originY, screenH - imeBottomInset - currentH - dp(12)), currentH)
            else originY
            moveTo(lp?.x ?: panelX(), y, w, currentH, false)
            applyModeVisuals()
            val wakeReply = wakeAnswer?.text?.toString().orEmpty()
            if (wakeReply.isNotBlank()) {
                setBody(wakeReply)
                scrollChatToBottom()
            }
            if (!listening && !sending && pendingWakeTool == null) scheduleIdle()
            return
        }
        mode = Mode.WAKE
        wakeExpanded = expanded
        wakeUserBubble?.maxWidth = max(dp(160), wakeW - dp(120))
        wakeContent?.visibility = if (expanded) View.VISIBLE else View.GONE
        if (expanded) refreshWakeConversationHistory()
        handler.removeCallbacks(idleRunnable)
        val h = wakeH()
        root?.visibility = View.VISIBLE
        if (wakeKeepPanelGeometry) {
            val lp = params
            val w = panelW
            val currentH = panelH
            val originY = clampY(wakePanelOriginY, currentH)
            val y = if (imeBottomInset > 0)
                clampY(min(originY, screenH - imeBottomInset - currentH - dp(12)), currentH)
            else originY
            moveTo(lp?.x ?: panelX(), y, w, currentH, false)
        } else {
            moveTo(dp(8), wakeY(h), wakeW, h, true)
        }
        applyModeVisuals()
        refreshWakeCapsuleBtn()
        if (expanded && !listening && !sending && pendingWakeTool == null)
            scheduleIdle()
    }

    /** 收起唤醒窗：停听/取消请求、恢复待命，AP 前台就隐藏、后台贴边。 */
    internal fun closeWakeSheet() {
        cancelWakeDestroyTtl()
        handler.removeCallbacks(idleRunnable)
        if (mode != Mode.WAKE) {
            if (wakeVoiceSession || wakeContinuous || listening ||
                sending || pendingWakeTool != null) {
                wakeGen++; sending = false
                wakeVoiceSession = false; wakeContinuous = false
                wakeFollowUpListening = false; wakeMode = false
                pendingWakeTool?.let { ExternalTaint.declineTool(it.first.nameEn, it.second) }
                pendingWakeTool = null
                if (listening) stopListening()
                wakeSpeaker?.stop()
                releaseMicSession()
            }
            return
        }
        wakeSpeaker?.stop()
        wakeVoiceSession = false
        wakeContinuous = false
        wakeFollowUpListening = false
        wakeGen++
        wakeCall?.cancel(); wakeCall = null
        disarmWakePendingTimeout()
        pendingWakeTool?.let { ExternalTaint.declineTool(it.first.nameEn, it.second) }
        pendingWakeTool = null; wakeConfirmListening = false
        pendingWakeQueueActive = false
        pendingWakeQueueRest = emptyList(); pendingWakeQueueResults = emptyList()
        if (sending) Stop.stop()
        sending = false
        wakeConfirmRow?.visibility = View.GONE
        hideWakeKeyboard()
        when {
            listening -> stopListening()
            wakeMode -> {
                wakeMode = false
                WakeService.cancelWakeSession(this)
            }
            else -> WakeService.resumeStandby(this)
        }
        releaseMicSession()
        wakeExpanded = false
        wakeKeepPanelGeometry = false
        if (appForeground) {
            mode = Mode.EDGE
            applyModeVisuals()
            root?.visibility = View.GONE
        } else showEdge(animated = true)
    }

    /** ⏸：停听/停响应/停连续对话，窗留着看已听到的，不关窗。 */
    internal fun pauseWake() {
        cancelWakeDestroyTtl()
        wakeGen++
        wakeSpeaker?.stop()
        pendingWakeTool?.let {
            ExternalTaint.declineTool(it.first.nameEn,
                it.second) }
        pendingWakeTool = null
        pendingWakeQueueActive = false
        pendingWakeQueueRest = emptyList()
        pendingWakeQueueResults = emptyList()
        pendingWakeReturnToModel = false
        wakeCall?.cancel(); wakeCall = null
        if (sending) Stop.stop()
        sending = false
        wakeConfirmRow?.visibility = View.GONE
        val wasContinuous = wakeContinuous
        wakeVoiceSession = false
        wakeContinuous = false
        wakeFollowUpListening = false
        when {
            listening -> {
                val heard = lastListenPartial.trim()
                stopListening()
                wakeUserBubble?.text = heard.ifBlank { "（已暂停）" }
                wakeAnswer?.text = "已暂停。点「再说一句」接着说，或打字发给我。"
                wakeInput?.apply { setText(""); hint = "输入文字…" }
                wakeChipsRow?.visibility = View.VISIBLE
                showWakeSheet(expanded = true)
            }
            sending -> {
                wakeGen++
                wakeCall?.cancel(); wakeCall = null
                pendingWakeTool = null
                wakeConfirmRow?.visibility = View.GONE
                sending = false
                Stop.stop()
                wakeAnswer?.text = "已停止。"
                wakeInput?.hint = "输入文字…"
                wakeChipsRow?.visibility = View.VISIBLE
                WakeService.resumeStandby(this)
                refreshWakeCapsuleBtn()
                scheduleIdle()
            }
            wakeMode -> {
                wakeMode = false
                WakeService.cancelWakeSession(this)
                wakeUserBubble?.text = wakeInput?.text?.toString()
                    ?.ifBlank { "（已暂停）" } ?: "（已暂停）"
                wakeAnswer?.text = "已暂停。点「再说一句」接着说，或打字发给我。"
                wakeInput?.apply { setText(""); hint = "输入文字…" }
                wakeChipsRow?.visibility = View.VISIBLE
                showWakeSheet(expanded = true)
            }
            wasContinuous -> {
                wakeAnswer?.text = (wakeAnswer?.text?.toString()
                    ?.takeIf { it.isNotBlank() }?.plus("\n") ?: "") +
                    "已暂停连续对话。点「再说一句」接着说，或打字发给我。"
                wakeInput?.apply { setText(""); hint = "输入文字…" }
                wakeChipsRow?.visibility = View.VISIBLE
                showWakeSheet(expanded = true)
                releaseMicSession()
                scheduleIdle()
            }
            else -> {
                destroyPreparedRecognizer()
                wakeAnswer?.text = "已暂停。点「再说一句」接着说，或打字发给我。"
                wakeInput?.apply { setText(""); hint = "输入文字…" }
                wakeChipsRow?.visibility = View.VISIBLE
                showWakeSheet(expanded = true)
                WakeService.resumeStandby(this)
                refreshWakeCapsuleBtn()
                scheduleIdle()
            }
        }
        releaseMicSession()
    }

    internal fun sendTypedFromWake() {
        val text = wakeInput?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) { focusWakeInput(); return }
        wakeVoiceSession = false
        wakeContinuous = false
        wakeFollowUpListening = false
        wakeSpeaker?.stop()
        if (pendingWakeTool != null && handleWakeConfirmReply(text)) {
            wakeInput?.apply { setText(""); hint = "输入文字…" }
            return
        }
        if (listening) stopListening()
        dispatchWakeFinalInternal(text, fromTyped = true)
        inputView?.setText("")
    }

    /** 等扣费确认时的一句回复：说/打「确认」真生成，「取消」作废，
     *  其他话当新指令（旧确认作废）。返回是否已按确认/取消处理。 */
    private fun handleWakeConfirmReply(heard: String): Boolean {
        val pending = pendingWakeTool ?: return false
        val clean = heard.replace(cachedRegexFloatingDot4, "")
        val confirmWords = setOf("确认", "确认执行", "执行", "执行吧",
            "生成", "生成吧", "开始吧", "就这样", "好的", "好", "嗯",
            "确认吧", "好的确认", "可以", "行")
        val cancelWords = setOf("取消", "不要了", "算了", "别了",
            "不用了", "停止", "不要", "别生成", "不生成")
        return when {
            clean in confirmWords || clean.startsWith("确认执行") ||
                clean.startsWith("确认生成") -> {
                pendingWakeTool = null
                disarmWakePendingTimeout()
                wakeConfirmRow?.visibility = View.GONE
                confirmWakePending(pending)
                true
            }
            clean in cancelWords -> {
                pendingWakeTool = null
                disarmWakePendingTimeout()
                wakeConfirmRow?.visibility = View.GONE
                cancelWakePending(pending)
                true
            }
            else -> false
        }
    }

    /** 扣费生成先确认：窗里写清可能扣费，自动接着听，
     *  说「确认」就生成，不用手点（按钮也在）。 */
    private fun askWakeConfirm(tool: Tool, argText: String,
                               clean: String, gen: Int) {
        if (gen != wakeGen || destroyed) return
        pendingWakeTool = Triple(tool, argText, clean)
        armWakePendingTimeout(pendingWakeTool!!)
        sending = false
        wakeAnswer?.text = "需要你确认（可能扣费）：" +
            tool.describe(argText) +
            "\n说「确认」执行，说「取消」作废，也可以点按钮。" +
            "120秒无人确认自动取消、未执行。"
        wakeInput?.hint = "等你确认…说确认/取消"
        wakeConfirmRow?.visibility = View.VISIBLE
        wakeChipsRow?.visibility = View.GONE
        showWakeSheet(expanded = true)
        refreshWakeCapsuleBtn()
        acquireBarge()
        startListening(wake = true, retry = 1, confirm = true)
    }


    private fun edgeX(): Int = if (sideRight) screenW - edgeW else 0
    private fun dotX(): Int = when {
        anchorX >= 0 -> anchorX.coerceIn(0, max(0, screenW - dotW))
        sideRight -> screenW - dotW - dp(4)
        else -> dp(4)
    }
    private fun panelX(): Int = if (sideRight) screenW - panelW - dp(8) else dp(8)
    internal fun clampY(y: Int, h: Int): Int =
        y.coerceIn(dp(36), max(dp(36), screenH - h - dp(36)))

    /** 收起到待命位：自由停放时留在原处；dock=true 强制贴边（截屏前用）。 */
    internal fun showEdge(animated: Boolean, dock: Boolean = false) {
        if (root == null) return
        wakeKeepPanelGeometry = false
        lastSettledImeBottom = -1
        if (!dock && anchorX >= 0) {
            showDot(rest = true)
            return
        }
        mode = Mode.EDGE
        val lp = params
        if (lp != null && lp.gravity != (Gravity.TOP or Gravity.START)) {
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = edgeX()
            lp.y = clampY(anchorY, edgeH)
            lp.width = edgeW
            lp.height = edgeH
            root?.let { v -> runCatching { wm?.updateViewLayout(v, lp) }.onFailure { AppLog.swallowed("FloatingDot", it) } }
        } else {
            moveTo(edgeX(), clampY(anchorY, edgeH), edgeW, edgeH, animated)
        }
        applyModeVisuals()
    }

    private fun showDot(rest: Boolean = false) {
        mode = Mode.DOT
        val lp = params
        if (lp != null && lp.gravity != (Gravity.TOP or Gravity.START)) {
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = dotX()
            lp.y = clampY(anchorY, dotH)
            lp.width = dotW
            lp.height = dotH
            root?.let { v -> runCatching { wm?.updateViewLayout(v, lp) }.onFailure { AppLog.swallowed("FloatingDot", it) } }
        } else {
            moveTo(dotX(), clampY(anchorY, dotH), dotW, dotH, !rest)
        }
        applyModeVisuals()
        if (!rest) scheduleIdle()
    }

    internal fun showPanel(keepY: Int? = null) {
        wakeKeepPanelGeometry = false
        lastSettledImeBottom = -1
        panelImeOriginY = null
        refreshPanelConversationHistory()
        mode = Mode.PANEL
        animator?.cancel()
        val lp = params
        val view = root
        val sheetW = panelW
        val sheetH = panelH
        if (lp != null && view != null) {
            lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            lp.x = 0
            lp.y = dp(10)
            lp.width = sheetW
            lp.height = sheetH
            runCatching { wm?.updateViewLayout(view, lp) }.onFailure { AppLog.swallowed("FloatingDot", it) }
        }
        applyModeVisuals()
        refreshStatus()
        scrollChatToBottom(force = true)
        scheduleIdle()
    }
    internal fun setOverlayImeFocus(enabled: Boolean) = updateFloatingDotImeFocus(wm, root, params, enabled)
    private fun moveTo(x: Int, y: Int, w: Int, h: Int, animated: Boolean) {
        val lp = params ?: return
        val view = root ?: return
        animator?.cancel()
        if (!animated) {
            if (lp.x == x && lp.y == y && lp.width == w && lp.height == h) return
            lp.x = x; lp.y = y; lp.width = w; lp.height = h
            runCatching { wm?.updateViewLayout(view, lp) }.onFailure { AppLog.swallowed("FloatingDot", it) }
            return
        }
        val sx = lp.x; val sy = lp.y; val sw = lp.width; val sh = lp.height
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                lp.x = (sx + (x - sx) * t).toInt()
                lp.y = (sy + (y - sy) * t).toInt()
                lp.width = (sw + (w - sw) * t).toInt()
                lp.height = (sh + (h - sh) * t).toInt()
                runCatching { wm?.updateViewLayout(view, lp) }.onFailure { AppLog.swallowed("FloatingDot", it) }
            }
            start()
        }
    }

    /** 光点外部点击可收回；PANEL/WAKE 不监听窗外点击，保持小窗。 */
    private fun onOutsideTouch(e: MotionEvent) {
        if (e.actionMasked != MotionEvent.ACTION_OUTSIDE) return
        val editorFocused = inputView?.hasFocus() == true ||
            wakeInput?.hasFocus() == true
        if (imeBottomInset > 0 || editorFocused) return
        when (mode) {
            Mode.DOT -> if (!appForeground) showEdge(animated = true)
            Mode.PANEL -> showEdge(animated = true)
            Mode.WAKE -> closeWakeSheet()
            else -> Unit
        }
    }

    internal fun scheduleIdle() {
        handler.removeCallbacks(idleRunnable)
        val delay = if (mode == Mode.PANEL || mode == Mode.WAKE)
            5 * 60_000L else 4_000L
        handler.postDelayed(idleRunnable, delay)
    }

    private fun saveAnchor() {
        getSharedPreferences("lite", MODE_PRIVATE).edit()
            .putBoolean(KEY_SIDE_RIGHT, sideRight)
            .putInt(KEY_ANCHOR_Y, anchorY)
            .putInt(KEY_ANCHOR_X, anchorX)
            .apply()
    }

    internal fun attachDrag(view: View, fromPanel: Boolean) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var longPressed = false
        var inCancel = false
        var inCircleDrop = false
        var holdX = 0f
        var holdY = 0f
        var holding = false
        val armCircle = Runnable {
            inCircleDrop = true
            updateCircleHint(true)
        }
        val longPress = Runnable {
            longPressed = true
            if (!fromPanel) {
                if (mode == Mode.EDGE) showDot()
                startListening()
            }
        }
        view.setOnTouchListener { _, e ->
            val lp = params ?: return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX; downRawY = e.rawY
                    startX = lp.x; startY = lp.y
                    moved = false; longPressed = false; inCancel = false
                    inCircleDrop = false
                    handler.removeCallbacks(idleRunnable)
                    animator?.cancel()
                    if (!fromPanel) handler.postDelayed(longPress, 480)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    if (abs(dx) + abs(dy) > dp(2)) { // 低阈值即时跟手
                        if (!moved) {
                            moved = true
                            handler.removeCallbacks(longPress)
                            showCancelZone()
                        }
                        val bottomAnchored = (fromPanel || mode == Mode.PANEL) &&
                            (lp.gravity and Gravity.BOTTOM) != 0
                        if (!fromPanel && mode == Mode.EDGE) {
                            mode = Mode.DOT
                            lp.gravity = Gravity.TOP or Gravity.START
                            lp.width = dotW; lp.height = dotH
                            lp.x = (e.rawX - dotW / 2).toInt()
                            lp.y = (e.rawY - dotH / 2).toInt()
                            startX = lp.x; startY = lp.y
                            downRawX = e.rawX; downRawY = e.rawY
                            applyModeVisuals()
                            lp.x = lp.x.coerceIn(0, max(0, screenW - lp.width))
                            lp.y = lp.y.coerceIn(0, max(0, screenH - dp(30)))
                        } else if (!fromPanel && mode == Mode.DOT &&
                            (lp.gravity and Gravity.BOTTOM) != 0) {
                            // 防止从底部弹窗切回光点后残留 Gravity.BOTTOM 导致上下颠倒与横向锁死
                            lp.gravity = Gravity.TOP or Gravity.START
                            lp.x = (e.rawX - dotW / 2).toInt().coerceIn(0, max(0, screenW - dotW))
                            lp.y = (e.rawY - dotH / 2).toInt().coerceIn(0, max(0, screenH - dp(30)))
                            startX = lp.x; startY = lp.y
                            downRawX = e.rawX; downRawY = e.rawY
                        } else if (bottomAnchored) {
                            val maxX = max(0, (screenW - lp.width) / 2)
                            lp.x = (startX + dx.toInt()).coerceIn(-maxX, maxX)
                            lp.y = (startY - dy.toInt()).coerceIn(
                                dp(6), max(dp(6), screenH - lp.height - dp(24))
                            )
                        } else {
                            lp.x = (startX + dx.toInt()).coerceIn(-lp.width / 2, screenW - lp.width / 2)
                            lp.y = (startY + dy.toInt()).coerceIn(0, screenH - dp(30))
                        }
                        root?.let { runCatching { wm?.updateViewLayout(it, lp) }.onFailure { AppLog.swallowed("FloatingDot", it) } }
                        inCancel = isInCancelZone(cancelParams, e.rawX, e.rawY)
                        updateCancelZone(inCancel)
                        val inZone = !fromPanel && !longPressed &&
                            !listening && !inCancel &&
                            CircleDropLogic.isInZone(
                                e.rawX, e.rawY, screenW, screenH)
                        if (!inZone || !holding ||
                            abs(e.rawX - holdX) + abs(e.rawY - holdY) > dp(12)) {
                            handler.removeCallbacks(armCircle)
                            inCircleDrop = false
                            updateCircleHint(false)
                            holding = inZone
                            holdX = e.rawX; holdY = e.rawY
                            if (inZone) handler.postDelayed(armCircle, 700L)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPress)
                    handler.removeCallbacks(armCircle)
                    holding = false
                    hideCancelZone()
                    hideCircleHint()
                    if (e.actionMasked == MotionEvent.ACTION_UP && moved && inCancel) {
                        hideByDragCancel()
                        return@setOnTouchListener true
                    }
                    if (e.actionMasked == MotionEvent.ACTION_UP && moved &&
                        inCircleDrop) {
                        startCircleFromDrop(lp)
                        return@setOnTouchListener true
                    }
                    if (!moved && !longPressed &&
                        e.actionMasked == MotionEvent.ACTION_UP) {
                        when {
                            fromPanel -> scheduleIdle()
                            mode == Mode.EDGE -> showDot()      // 第一下：退出隐藏
                            mode == Mode.DOT -> showPanel()     // 第二下：打开小窗
                            else -> showEdge(animated = true)
                        }
                    } else if (moved) {
                        val bottomAnchored = (fromPanel || mode == Mode.PANEL) && (lp.gravity and Gravity.BOTTOM) != 0
                        if (bottomAnchored && (fromPanel || mode == Mode.PANEL)) {
                            scheduleIdle()
                        } else {
                            sideRight = lp.x + lp.width / 2 >= screenW / 2
                            anchorY = clampY(lp.y, edgeH)
                            if (!fromPanel && mode != Mode.WAKE) {
                                // 松在左右边缘附近才贴边，其余位置原地停
                                val nearEdge = lp.x <= dp(12) ||
                                    lp.x + lp.width >= screenW - dp(12)
                                anchorX = if (nearEdge) -1 else lp.x
                                anchorY = clampY(lp.y, dotH)
                            }
                            saveAnchor()
                            if (mode == Mode.WAKE) showWakeSheet(wakeExpanded)
                            else if (fromPanel || mode == Mode.PANEL)
                                showPanel(keepY = lp.y)
                            else showDot()
                        }
                    } else if (!longPressed) {
                        scheduleIdle()
                    }
                    true
                }
                else -> false
            }
        }
    }

    /** 取消区/圈选提示窗建一次常驻复用、只切可见性：
     *  拖动中 addView/removeView 建窗拆窗正是拖动发涩的一截。 */
    private fun showCancelZone() {
        cancelZone?.let { view ->
            cancelParams?.let { lp ->
                lp.x = (screenW - lp.width) / 2
                lp.y = screenH - lp.height - dp(28)
                runCatching { wm?.updateViewLayout(view, lp) }.onFailure { AppLog.swallowed("FloatingDot", it) }
            }
            view.visibility = View.VISIBLE
            return
        }
        val manager = wm ?: return
        val size = textDp(76)
        val view = TextView(this).apply {
            text = "×\n松手隐藏"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 12f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
            typeface = Typeface.DEFAULT_BOLD
            background = cancelBg(::dp, active = false)
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - size) / 2; DisplayRefresh.applyTo(this, this@FloatingDotService)
            y = screenH - size - dp(28)
        }
        cancelZone = view
        cancelParams = lp
        runCatching { manager.addView(view, lp) }
            .onFailure { cancelZone = null; cancelParams = null }
    }

    private var cancelBgNormal: GradientDrawable? = null
    private var cancelBgActive: GradientDrawable? = null
    private var lastCancelActive: Boolean? = null

    private fun updateCancelZone(active: Boolean) {
        if (lastCancelActive == active && cancelZone?.background != null) {
            return
        }
        lastCancelActive = active
        cancelZone?.apply {
            background = if (active) {
                cancelBgActive ?: cancelBg(::dp, true).also { cancelBgActive = it }
            } else {
                cancelBgNormal ?: cancelBg(::dp, false).also { cancelBgNormal = it }
            }
            val s = if (active) 1.14f else 1f
            scaleX = s; scaleY = s
        }
    }

    private fun hideCancelZone() {
        lastCancelActive = null
        cancelZone?.visibility = View.INVISIBLE
    }

    /** 拖进中间区域时顶部出提示，拖出/松手就消失，不挡手指。 */
    private fun updateCircleHint(show: Boolean) {
        if (!show) { hideCircleHint(); return }
        circleHint?.let { it.visibility = View.VISIBLE; return }
        val manager = wm ?: return
        val (view, lp) = buildCircleHint(this, ::dp, screenW)
        circleHint = view
        runCatching { manager.addView(view, lp) }
            .onFailure { circleHint = null }
    }

    private fun hideCircleHint() {
        if (circleHint?.visibility == View.VISIBLE)
            circleHint?.visibility = View.INVISIBLE
    }


    /**
     * 任务运行时在光点同侧下方显示独立「■ 停止」入口，不挤占
     * 主窗几何；同时同步后台任务通知，任一任务运行都可停止。
     */
    /**
     * 点停止钮/通知停止动作：复用现有停止令牌。悬浮窗自有
     * 任务走暂停同款清理（作废代次、取消请求、停朗读）；
     * 主界面任务调主界面注册的停止回调（与主界面停止钮
     * 同一函数，含流式收尾）。两者都在跑就都停。
     */
    internal fun stopTaskFromOverlay() {
        val hadOwn = sending || (mode == Mode.WAKE &&
            wakeSpeaker?.isSpeaking() == true)
        val hadExternal = FloatingTaskNotification.externalTaskRunning
        if (!hadOwn && !hadExternal) return
        if (hadOwn) {
            wakeGen++
            wakeCall?.cancel(); wakeCall = null
            sending = false
            wakeSpeaker?.stop()
            wakeVoiceSession = false
            wakeContinuous = false
            wakeFollowUpListening = false
            pendingWakeTool = null
            disarmWakePendingTimeout()
            wakeConfirmRow?.visibility = View.GONE
            wakeAnswer?.text = "已停止。"
            setBody("已停止。")
            wakeInput?.hint = "输入文字…"
            wakeChipsRow?.visibility = View.VISIBLE
            refreshWakeCapsuleBtn()
            releaseMicSession()
        }
        Stop.stop()
        if (hadExternal) runCatching { FloatingTaskNotification.stopExternal() }.onFailure { AppLog.swallowed("FloatingDot", it) }
        refreshTaskStopPill()
        scheduleIdle()
    }

    /** 中间松手：瞬间贴边免得光点被截进画面，立刻进圈选；
     *  进不去（没悬浮窗权限等）明说，不假装开了。
     *  旧版先播 240ms 贴边动画又固定等 450ms、截屏前再等
     *  180ms，松手到出圈选层光等就 630ms，是反应慢的主因。 */
    private fun startCircleFromDrop(lp: WindowManager.LayoutParams) {
        // 拖到中间只是为了圈选，不改原来的停放位置
        showEdge(animated = false, dock = true)
        val (ok, msg) = CircleTranslateService.start(this,
            fastCapture = true)
        if (!ok) { showPanel(); setBody(msg) }
    }

    /** 拖到取消区松手：隐藏光点，发通知，点通知或去设置可重新开启。 */
    private fun hideByDragCancel() {
        PermissionGuard.setFloatingDesired(this, false)
        postReopenNotification(this, CHANNEL_ID, NOTIFICATION_ID,
            EXTRA_REOPEN_DOT)
        stopSelf()
    }

    /** 唤醒命中立刻弹底部胶囊（正在倾听...），同一轮识别接着听，
     *  实时文字刷进胶囊；不拉 AP、不等主界面。 */
    internal fun showWakePanelInternal(partial: String) {
        cancelWakeDestroyTtl()
        acquireBarge()
        wakeGen++
        wakeCall?.cancel(); wakeCall = null
        pendingWakeTool = null; wakeConfirmListening = false
        pendingWakeQueueActive = false
        pendingWakeQueueRest = emptyList()
        pendingWakeQueueResults = emptyList()
        sending = false
        wakeMode = true
        wakeVoiceSession = true
        wakeContinuous = false
        wakeFollowUpListening = false
        handler.removeCallbacks(idleRunnable)
        wakeConfirmRow?.visibility = View.GONE
        wakeChipsRow?.visibility = View.GONE
        val ackHint = if (partial.isBlank() &&
            runCatching { Store(this).wakeAckEnabled }
                .getOrDefault(true)) "在的，请说…" else "正在倾听..."
        wakeAnswer?.text = if (ackHint.startsWith("在的")) "在的" else ""
        wakeUserBubble?.text = partial
        wakeInput?.apply {
            setText(partial)
            hint = ackHint
            setSelection(text.length)
        }
        inputView?.setText(partial)
        showWakeSheet(expanded = false)
        refreshWakeCapsuleBtn()
    }

    /**
     * 唤醒只喊了词、没带指令：先语音答「在的，请说」再开麦
     * 听指令（用户 2026-12-17 要求唤醒要有应答）。念完才
     * startListening，不把自己的应答录成指令；应答期间点
     * 暂停/收窗/打字发送/新一轮唤醒都会换代次或清状态，
     * 轮询发现就放弃开麦，不串话。没麦克风权限/没识别服务
     * 不念应答，直接走 startListening 的明说报错。带指令
     * 的唤醒不走这里（wakeCommandFinal 直接办事）。
     */
    internal fun ackThenListenInternal() {
        val ackOn = runCatching { Store(this).wakeAckEnabled }
            .getOrDefault(true)
        val canListen = checkSelfPermission(
            Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED &&
            SpeechRecognizer.isRecognitionAvailable(this)
        if (!WakeAckLogic.shouldAck(hasCommand = false, ackOn) ||
            !canListen) {
            startListening(wake = true, retry = 2)
            return
        }
        showWakePanelInternal("")
        prepareRecognizer()
        val gen = wakeGen
        val phrase = WakeAckLogic.phrase(wakeAckCount++)
        wakeAnswer?.text = phrase
        wakeInput?.apply { setText(""); hint = phrase + "…" }
        Stop.reset()
        val speaker = wakeSpeaker
            ?: SentenceSpeaker(this).also { wakeSpeaker = it }
        speaker.setMuted(false)
        speaker.stop()
        speaker.feed(phrase)
        speaker.flush()
        val startedAt = System.currentTimeMillis()
        fun poll() {
            handler.postDelayed({
                if (destroyed || gen != wakeGen || mode != Mode.WAKE ||
                    !wakeMode || !wakeVoiceSession || listening ||
                    sending) return@postDelayed
                val waited = System.currentTimeMillis() - startedAt
                if (speaker.isSpeaking() &&
                    waited < WakeAckLogic.MAX_WAIT_MS) {
                    poll()
                    return@postDelayed
                }
                if (speaker.isSpeaking()) speaker.stop()
                startListening(wake = true, retry = 2,
                    micSettleMs = 0L)
            }, WakeAckLogic.POLL_MS)
        }
        poll()
    }

    internal fun updateWakePartialInternal(text: String) {
        if (!wakeMode) return
        if (mode != Mode.WAKE) showWakeSheet(expanded = false)
        if (text.isNotBlank()) {
            wakeInput?.apply {
                setText(text)
                hint = "正在倾听..."
                setSelection(text.length)
            }
            inputView?.setText(text)
        }
    }

    internal fun scrollChatToBottom(force: Boolean = false) {
        if (force) chatFollowBottom = true
        val scroll = chatScroll ?: return
        val doScroll = Runnable {
            val child = scroll.getChildAt(0)
            if (child != null) {
                val targetY = max(0, child.height - scroll.height + scroll.paddingBottom)
                scroll.scrollTo(0, targetY)
            } else {
                scroll.fullScroll(View.FOCUS_DOWN)
            }
        }
        scroll.post(doScroll)
        if (force) scroll.postDelayed(doScroll, 70L)
    }

    /**
     * 唤醒听完：底部窗向上展开（右蓝气泡=你说的，左白气泡=回答），
     * 就在窗里办完——直达工具真执行、普通聊天走 Aperio 当前
     * 本机/云端模型。外部协作节点不参与默认发送路由；
     * 答完立刻恢复待命，马上能再喊，不用等抑制期过期。
     */
    internal fun dispatchWakeFinalInternal(text: String,
                                          fromTyped: Boolean = false) {
        val clean = text.trim()
        val isEnd = clean.isNotEmpty() && if (fromTyped)
            WakeFollowUpLogic.isSessionEndWord(clean)
        else WakeFollowUpLogic.isStopWord(clean)
        if (isEnd) {
            wakeKeepPanelGeometry = false
            wakeUserBubble?.text = clean
            endWakeContinuous(
                "好，先到这。再喊「小欧小欧」接着聊。",
                destroyAfterEnd = true)
            return
        }
        cancelWakeDestroyTtl()
        acquireBarge()
        startWakeForeground()
        wakeSpeaker?.stop()
        wakeMode = false
        val gen = ++wakeGen
        wakeCall?.cancel(); wakeCall = null
        pendingWakeTool?.let {
            ExternalTaint.declineTool(it.first.nameEn, it.second) }
        pendingWakeTool = null
        pendingWakeQueueActive = false
        pendingWakeQueueRest = emptyList()
        pendingWakeQueueResults = emptyList()
        ExternalTaint.noteUserIntent(clean)
        if (clean.isEmpty()) {
            wakeUserBubble?.text = "（没听清）"
            wakeAnswer?.text = "没听清，接着说一次就行，不用再喊唤醒词。"
            wakeChipsRow?.visibility = View.VISIBLE
            showWakeSheet(expanded = true)
            if (wakeVoiceSession) {
                wakeContinuous = true
                wakeSilentLeft = WakeFollowUpLogic.SILENT_ROUNDS
                wakeInput?.apply { setText(""); hint = "接着说…" }
                WakeService.pauseStandby()
                scheduleFollowUpListen(gen)
            } else {
                wakeInput?.apply { setText(""); hint = "输入文字…" }
                releaseMicSession()
                scheduleIdle()
            }
            return
        }
        Stop.reset()
        wakeLoopRound = 0
        wakeLoopLastSig = ""; wakeLoopLastObs = ""
        wakeLoopWarnedSig = ""; pendingWakeLoopSig = ""
        wakeLedgerHistory = emptyList()
        resetToolLoopLedger()
        sending = true
        handler.removeCallbacks(idleRunnable)
        wakeUserBubble?.text = clean
        wakeAnswer?.text = "正在响应..."
        wakeConfirmRow?.visibility = View.GONE
        wakeChipsRow?.visibility = View.GONE
        wakeInput?.apply {
            if (text?.toString()?.trim() == clean) setText("")
            hint = "正在响应…可打字或说话插话"
        }
        userBubble?.apply { this.text = clean; visibility = View.VISIBLE }
        if (FloatingPanelStateLogic.shouldStayInPanelOnSend(mode.name, wakeKeepPanelGeometry)) {
            if (inputView?.text?.toString()?.trim() == clean) inputView?.setText("")
            setStatus("正在响应…")
            setBody("正在响应…")
            scrollChatToBottom(force = true)
        } else {
            inputView?.setText(clean)
        }
        showWakeSheet(expanded = true)
        refreshWakeCapsuleBtn()
        processWakeInSheet(clean, gen)
    }

    /** 窗内处理：先直达路由（纯聊天模型也能办事），命中直接执行
     *  （只有可能扣费的生成先确认），没命中走当前模型聊天。 */
    private fun processWakeInSheet(clean: String, gen: Int) {
        if (ScreenShareLogic.classify(clean) ==
                ScreenShareLogic.Kind.SCREEN_QUESTION) {
            captureWakeScreen(clean, gen)
            return
        }
        AppExecutors.launch("floating-dot") {
            if (PluginRegistry.manifests().isEmpty()) {
                runCatching { BuiltinPlugins.registerAll(this, 145) }.onFailure { AppLog.swallowed("FloatingDot", it) }
            }
            val allTools = com.xlm.aperiolite.tools.McpDynamicTools.withoutMuse(defaultTools() + PluginRegistry.activeTools())
            val directAll = runCatching {
                DirectRouter.routeAll(clean, allTools)
            }.getOrDefault(emptyList())
            val operateCanon = ScreenShareLogic
                .operateCanonical(clean)
            val routed = if (directAll.size > 1) null else runCatching {
                DirectRouter.route(clean, allTools)
                    ?: operateCanon?.let {
                        DirectRouter.route(it, allTools) }
                    ?: dormantDirectTool(clean) // 低频包按需启用
            }.getOrNull()
            val deleteIntent = routed == null &&
                directAll.size <= 1 &&
                ContextualDelete.isShortIntent(clean)
            val assistantTexts = if (!deleteIntent) emptyList()
            else runCatching {
                Store(this).loadHistory()
                    .filter { it.role == "assistant" }.map { it.text }
            }.getOrDefault(emptyList())
            val lastAssistant = assistantTexts.lastOrNull()
            val contextDelete = if (!deleteIntent) null
                else runCatching {
                    contextualDeleteText(
                        ContextualDelete.canonical(clean),
                        ContextualDelete.prevScopeText(assistantTexts))
                }.getOrNull()
            val contextToggle = if (routed == null &&
                contextDelete == null && clean.length <= 8 &&
                ("关" in clean || "开" in clean))
                runCatching {
                    DirectRouter.contextualToggleText(clean,
                        Store(this).loadHistory().map { it.text })
                }.getOrNull() else null
            val contextDirection = if (routed == null &&
                contextDelete == null &&
                DirectRouter.isDirectionFollowUp(clean))
                runCatching {
                    DirectRouter.contextualDirectionText(clean,
                        Store(this).loadHistory()
                            .filter { it.role == "user" }
                            .map { it.text })
                }.getOrNull() else null
            val saveIntent = routed == null &&
                ContextualSave.isIntent(clean)
            val contextSave = if (saveIntent) runCatching {
                ContextualSave.directText(clean, Store(this)
                    .loadHistory().lastOrNull {
                        it.role == "assistant" }?.text)
            }.getOrNull() else null
            val repeatText = if (routed == null &&
                contextSave == null) runCatching {
                DirectRouter.contextualRepeatText(clean,
                    Store(this).loadHistory()
                        .filter { it.role == "user" }
                        .map { it.text })
            }.getOrNull() else null
            val repeatTool = repeatText?.let {
                DirectRouter.route(it, allTools) }
            val wakeHistory = if (routed == null &&
                contextDelete == null && contextSave == null &&
                clean.length <= 24) runCatching {
                Store(this).loadHistory() }.getOrDefault(
                emptyList()) else emptyList()
            val prevTask = if (wakeHistory.isNotEmpty() &&
                com.xlm.aperiolite.core.RoutePriority
                    .looksLikeFollowUp(clean))
                com.xlm.aperiolite.core.FollowUpReply
                    .derivePrevTask(wakeHistory.map {
                        com.xlm.aperiolite.core.FollowUpReply
                            .PrevTurn(it.role, it.text, it.at,
                                it.trace) })
            else null
            val followUpPlan = prevTask?.let {
                com.xlm.aperiolite.core.FollowUpReply
                    .plan(clean, it) }
            val followUpAnswer = (followUpPlan as?
                com.xlm.aperiolite.core.FollowUpReply
                    .Plan.AnswerHere)?.text
            val followUpEscalate = followUpPlan is
                com.xlm.aperiolite.core.FollowUpReply
                    .Plan.HintForModel && prevTask != null &&
                (prevTask.attempts >= 2 ||
                    (prevTask.attempts >= 1 &&
                        prevTask.missingPermission
                            .isNullOrBlank()))
            val followUpHint = if (followUpPlan is
                    com.xlm.aperiolite.core.FollowUpReply
                        .Plan.HintForModel)
                followUpPlan.prompt else ""
            val wakeNoRetryComplaint = com.xlm.aperiolite.core
                .FollowUpLogic.isNoRetryComplaint(clean)
            val followUpText = if (wakeHistory.isNotEmpty() &&
                !wakeNoRetryComplaint &&
                !com.xlm.aperiolite.core.FollowUpReply
                    .isStale(prevTask) &&
                followUpAnswer == null &&
                (com.xlm.aperiolite.core.FollowUpReply
                    .hasFailureEvidence(prevTask) ||
                    listOf("换个办法", "再试试", "没成功",
                        "没进去", "还没好", "为什么没",
                        "怎么没", "没反应", "没弄好")
                        .any { it in clean })) runCatching {
                com.xlm.aperiolite.core.FollowUpLogic.retryText(
                    clean,
                    wakeHistory.filter { it.role == "user" }
                        .map { it.text })
                    ?: prevTask?.taskText?.takeIf {
                        followUpPlan is com.xlm.aperiolite.core
                            .FollowUpReply.Plan.HintForModel }
            }.getOrNull() else null
            val followUpTool = if (followUpEscalate) null
                else followUpText?.let {
                    DirectRouter.route(it, allTools) }
            val tool = routed ?: if (contextDelete != null)
                allTools.firstOrNull { it.nameEn == "delete_files" }
            else if (contextSave != null)
                allTools.firstOrNull { it.nameEn == "write_file" }
            else if (followUpTool != null) followUpTool
            else if (repeatTool != null) repeatTool
            else if (contextToggle != null)
                DirectRouter.route(contextToggle, allTools)
            else if (contextDirection != null)
                DirectRouter.route(contextDirection, allTools)
            else null
            val argText = if (routed == null && contextDelete != null &&
                tool != null) contextDelete
            else if (routed == null && contextSave != null &&
                tool != null) contextSave
            else if (routed == null && followUpText != null &&
                tool != null) followUpText
            else if (routed == null && repeatText != null &&
                tool != null) repeatText
            else if (routed == null && contextToggle != null &&
                tool != null) contextToggle
            else if (routed == null && contextDirection != null &&
                tool != null) contextDirection
            else if (operateCanon != null && tool != null &&
                tool.nameEn == "app_operate") operateCanon
            else clean
            handler.post {
                if (gen != wakeGen || destroyed) return@post
                when {
                    directAll.size > 1 -> runWakeToolQueue(
                        directAll.map {
                            ToolQueueItem.Run(it.first, it.second) },
                        clean, gen, returnToModel = false,
                        directLabel = "【直达执行·" +
                            directAll.joinToString("、") {
                                it.first.name } + "】" +
                            DirectRouter.routeAllDuplicateCount(
                                clean, allTools).let {
                                if (it > 0) "（重复 " + it +
                                    " 件已合并，只办一次）" else "" })
                    deleteIntent && tool == null &&
                        contextDelete != null -> finishWake(
                        gen, clean, ContextualDelete.notExecutedText(
                            lastAssistant,
                            pluginOff = contextDelete != null))
                    followUpAnswer != null -> finishWake(
                        gen, clean, followUpAnswer)
                    tool == null -> modelWakeChat(clean, gen,
                        if (followUpTool == null) followUpHint
                        else "")
                    tool.risk == Risk.BLOCK -> finishWake(gen, clean,
                        "「${tool.name}」属于禁止操作，Aperio 不执行。")
                    tool.nameEn in listOf("generate_image",
                            "generate_video") &&
                        (tool.describe(clean).startsWith("现在没有能") ||
                            tool.describe(clean).startsWith("还差要") ||
                            tool.describe(clean).startsWith("还没说清")) ->
                        finishWake(gen, clean, tool.describe(clean))
                    gateDecision(tool, argText) == GateDecision.NEED_CONFIRM ->
                        askWakeConfirm(tool, argText, clean, gen)
                    else -> runWakeTool(tool, clean, gen, argText)
                }
            }
        }
    }

    private fun runWakeTool(tool: Tool, clean: String, gen: Int,
                            argText: String = clean) {
        sending = true
        wakeAnswer?.text = toolActionLabel(tool, argText)
        wakeInput?.hint = "正在响应..."
        refreshWakeCapsuleBtn()
        val unlisten = ToolProgress.listen { text ->
            handler.post {
                if (gen == wakeGen && !destroyed) {
                    val shown = WakeAnswerLogic.stripLabels(text)
                    wakeAnswer?.text = shown
                    wakeInput?.hint = shown
                }
            }
        }
        val token = Stop.token()
        AppExecutors.launch("floating-dot") {
            val r = ToolPipeline.runSingle(this, tool, argText, token)
            handler.post {
                unlisten()
                if (gen != wakeGen || destroyed) return@post
                val answer = r.text.ifBlank {
                    if (r.ok) "办好了。" else "没办成，再试一次。"
                }
                val opensApp = r.ok && (tool.name.contains("打开") ||
                    tool.name == "开应用" || tool.name == "导航" ||
                    tool.name == "拨号" || tool.name == "发短信" ||
                    tool.name == "分享文字" || tool.name == "新建日程" ||
                    tool.nameEn == "app_operate")
                val keepSession = opensApp && wakeVoiceSession
                finishWake(gen, clean,
                    FakeToolCallGuard.directLabel(tool.name, r.ok) + answer,
                    continueListening = !opensApp || keepSession)
                if (keepSession) {
                    handler.postDelayed({
                        if (gen == wakeGen && mode == Mode.WAKE &&
                            wakeContinuous)
                            showWakeSheet(expanded = false)
                    }, 1400L)
                } else if (opensApp) {
                    handler.postDelayed({
                        if (gen == wakeGen && mode == Mode.WAKE &&
                            !listening && !sending) closeWakeSheet()
                    }, 1400L)
                }
            }
        }
    }

    /** 确认后：队列里就从确认项接着逐个跑剩余，单件走原路。 */
    internal fun confirmWakePending(pending: Triple<Tool, String, String>) {
        acquireBarge()
        startWakeForeground()
        if (pendingWakeQueueActive) {
            val rest = pendingWakeQueueRest
            val results = pendingWakeQueueResults
            pendingWakeQueueRest = emptyList(); pendingWakeQueueResults = emptyList()
            Stop.reset() // 刚确认，解除之前的停止标记
            runWakeToolQueue(
                listOf(ToolQueueItem.Run(pending.first, pending.second)) +
                    rest, pending.third, wakeGen,
                confirmedFirst = true, priorResults = results)
        } else runWakeTool(pending.first, pending.third, wakeGen, // 单件确认记批准记忆+付款标记走统一助手
            confirmedArgAfterUserConfirm(pending.first.nameEn, pending.second))
    }

    /** 取消只作废确认项，队列其余照样逐个跑；单件明说已取消。
     *  timeout=true 是 120 秒无人确认自动拒绝，明说超时未执行。 */
    internal fun cancelWakePending(pending: Triple<Tool, String, String>,
                                  timeout: Boolean = false) {
        ExternalTaint.declineTool(pending.first.nameEn,
            pending.second)
        acquireBarge()
        startWakeForeground()
        if (pendingWakeQueueActive) {
            val rest = pendingWakeQueueRest
            val results = pendingWakeQueueResults + ToolQueueResult(
                pending.first.name, false,
                if (timeout)
                    "确认超时（120秒无人确认），已自动取消「" +
                        pending.first.name + "」，未执行"
                else "已取消「" + pending.first.name + "」，未执行")
            pendingWakeQueueRest = emptyList()
            pendingWakeQueueResults = emptyList()
            runWakeToolQueue(rest, pending.third, wakeGen,
                priorResults = results)
        } else {
            finishWake(wakeGen, pending.third,
                if (timeout)
                    "确认超时（120秒无人确认），已自动取消「" +
                        pending.first.name + "」，未执行。"
                else "已取消，未执行。")
        }
    }

    /**
     * 唤醒窗多工具逐个真办：顺序跑；模型发起的队列跑完
     * 结果回模型带工具继续（纯文本才 finishWake），直达
     * 队列汇总显示。支付类确认暂停等说「确认」，停止/
     * 收窗中断剩余并明说。
     */
    private fun runWakeToolQueue(
        items: List<ToolQueueItem>, clean: String, gen: Int,
        confirmedFirst: Boolean = false,
        priorResults: List<ToolQueueResult> = emptyList(),
        directLabel: String = pendingWakeDirectLabel,
        returnToModel: Boolean = pendingWakeReturnToModel,
        fallbackObservation: String = "",
        screenImageUri: String = pendingWakeLoopImage
    ) {
        pendingWakeReturnToModel = returnToModel
        pendingWakeLoopImage = screenImageUri
        val fallbackPlan = planToolQueueFallback(items)
        if (fallbackPlan.allFallback &&
            priorResults.isEmpty()) {
            AppLog.log("FloatingDot",
                "底部窗队列全部回退，观察回模型带工具继续")
            pendingWakeReturnToModel = false
            val fbPlan = planToolLoopFallback(
                fallbackPlan, ++wakeLoopRound)
            wakeLedgerHistory = fbPlan.historyMessages
            modelWakeChat(clean, gen,
                listOf(fbPlan.observation, fbPlan.summary)
                    .filter { it.isNotEmpty() }
                    .joinToString("\n"),
                screenImageUri = screenImageUri)
            return
        }
        val effectiveItems = fallbackPlan.executable
        pendingWakeDirectLabel = directLabel
        pendingWakeQueueActive = true
        sending = true
        val total = ToolPipeline.realCount(priorResults) +
            effectiveItems.size
        wakeAnswer?.text = "正在办这 " + total + " 件…"
        wakeInput?.hint = "正在响应..."
        refreshWakeCapsuleBtn()
        val stopToken = Stop.token()
        var doneCount = ToolPipeline.realCount(priorResults)
        val unlisten = ToolProgress.listen { text ->
            handler.post {
                if (gen == wakeGen && !destroyed) {
                    val shown = WakeAnswerLogic.stripLabels(text)
                    wakeAnswer?.text = shown
                    wakeInput?.hint = shown
                }
            }
        }
        AppExecutors.launch("floating-dot") {
            val outcome = ToolPipeline.runQueue(
                this, effectiveItems,
                token = stopToken,
                confirmedFirst = confirmedFirst,
                userText = clean,
                priorResults = priorResults,
                isAborted = {
                    Stop.isStopped(stopToken) || gen != wakeGen ||
                        destroyed },
                onProgress = { tool, arg, index, all ->
                    handler.post {
                        if (gen == wakeGen && !destroyed)
                            wakeAnswer?.text = "（" + index + "/" +
                                all + "）" + toolActionLabel(tool, arg)
                    }
                },
                onEach = { tool, _, r ->
                    doneCount++
                    val label = toolDoneLabel(tool, r.ok,
                        doneCount, total)
                    handler.post {
                        if (gen == wakeGen && !destroyed)
                            wakeAnswer?.text = label
                    }
                },
                round = maxOf(wakeLoopRound + 1, 1),
                onNeedConfirm = { item, rest, results, reason ->
                    handler.post {
                        if (gen != wakeGen || destroyed) return@post
                        pendingWakeQueueRest = rest
                        pendingWakeQueueResults = results
                        pendingWakeTool =
                            Triple(item.tool, item.arg, clean)
                        armWakePendingTimeout(pendingWakeTool!!)
                        sending = false
                        wakeAnswer?.text = FakeToolCallGuard
                            .doneCountsText(results) +
                            (if (reason == "injection")
                                "需要你确认（看过外部内容后要发送/删除，" +
                                    "确认不是被带偏）："
                             else "需要你确认（可能扣费）：") +
                            item.tool.describe(item.arg) +
                            "\n说「确认」执行，说「取消」作废" +
                            if (rest.isNotEmpty())
                                "，后面还有 " + rest.size + " 件照办。"
                            else "。"
                        wakeInput?.hint = "等你确认…说确认/取消"
                        wakeConfirmRow?.visibility = View.VISIBLE
                        wakeChipsRow?.visibility = View.GONE
                        showWakeSheet(expanded = true)
                        refreshWakeCapsuleBtn()
                        acquireBarge()
                        startListening(wake = true, retry = 1,
                            confirm = true)
                    }
                })
            handler.post {
                unlisten()
                if (outcome.paused) return@post
                pendingWakeQueueActive = false
                pendingWakeQueueRest = emptyList()
                pendingWakeQueueResults = emptyList()
                val queueCounts =
                    ToolPipeline.counts(outcome.results)
                val summary = FakeToolCallGuard.queueLabel(
                    pendingWakeDirectLabel,
                    queueCounts.ok, queueCounts.failed) +
                    formatToolQueueResults(outcome.results)
                pendingWakeDirectLabel = ""
                val returnModel = pendingWakeReturnToModel
                pendingWakeReturnToModel = false
                if (gen != wakeGen || destroyed) {
                    if (wakeSavedGen != gen && clean.isNotBlank()) {
                        wakeSavedGen = gen
                        runCatching {
                            val store = Store(this)
                            store.saveHistory(store.loadHistory() +
                                Msg("user", clean,
                                    System.currentTimeMillis()) +
                                Msg("assistant", summary,
                                    System.currentTimeMillis()))
                        }.onFailure { AppLog.swallowed("FloatingDot", it) }
                    }
                    return@post
                }
                if (returnModel && !outcome.aborted) {
                    val plan = planToolLoopNext(outcome,
                        ++wakeLoopRound, fallbackObservation,
                        signature = pendingWakeLoopSig)
                    wakeLedgerHistory = plan.historyMessages
                    var observation = plan.observation
                    var modelHint = plan.summary
                    val wakeWindowVerdict =
                        com.xlm.aperiolite.tools.isToolLoopNoProgressWindow(
                            pendingWakeLoopSig, observation)
                    if (isToolLoopNoProgress(wakeLoopLastSig,
                            wakeLoopLastObs, pendingWakeLoopSig,
                            observation) ||
                        wakeWindowVerdict !=
                            com.xlm.aperiolite.core.LoopProgressTracker.LoopVerdict.OK) {
                        if (wakeLoopWarnedSig ==
                            pendingWakeLoopSig) {
                            finishWake(gen, clean, summary +
                                "\n连续相同调用没有进展，已停下。")
                            return@post
                        }
                        wakeLoopWarnedSig = pendingWakeLoopSig
                        observation +=
                            if (wakeWindowVerdict ==
                                com.xlm.aperiolite.core.LoopProgressTracker.LoopVerdict.OSCILLATION_ABA)
                                com.xlm.aperiolite.core.AgentHarness.TOOL_LOOP_ABA_HINT
                            else TOOL_LOOP_NO_PROGRESS_HINT
                        modelHint +=
                            if (wakeWindowVerdict ==
                                com.xlm.aperiolite.core.LoopProgressTracker.LoopVerdict.OSCILLATION_ABA)
                                com.xlm.aperiolite.core.AgentHarness.TOOL_LOOP_ABA_HINT
                            else TOOL_LOOP_NO_PROGRESS_HINT
                    }
                    wakeLoopLastSig = pendingWakeLoopSig
                    wakeLoopLastObs = plan.observation
                    AppLog.log("FloatingDot",
                        "底部窗工具跑完，结果回模型继续")
                    modelWakeChat(clean, gen, modelHint,
                        screenImageUri = screenImageUri,
                        stripSig = pendingWakeLoopSig,
                        stripObs = plan.observation)
                } else finishWake(gen, clean, summary)
            }
        }
    }

    /** 模型拒绝/没通道后先本地直达真办（全局顺序：本地能办
     *  不问模型批准）；办不了返回 null，调用方通俗交接。
     *  必须在后台线程调用。 */
    /** 没命中直达/工具观察回模型：带工具在窗里继续
     *  （自动路由或单模型短名单），纯文本才终局；
     *  本地模型走本机推理。历史由本函数自己组
     *  （loadHistory+本句），调用方没落盘过本句。 */
    internal fun modelWakeChat(clean: String, gen: Int,
                              followUpHint: String = "",
                              screenImageUri: String = "",
                              stripSig: String = "",
                              stripObs: String = "") {
        val store = Store(this)
        val wakeRawHistory = runCatching { store.loadHistory() }
            .getOrDefault(emptyList()).takeLast(30)
        val wakeCoreFact = runCatching {
            val engine = com.xlm.aperiolite.core.ContextFactEngine
            engine.warmFromHistoryIfCold(wakeRawHistory)
            engine.observeUserTurn(clean)
            engine.buildCoreBlock(clean)
        }.getOrDefault("")
        val wakeContinuity = runCatching {
            com.xlm.aperiolite.core.ConversationContinuity
                .buildHint(wakeRawHistory + Msg("user", clean), clean)
        }.getOrDefault("")
        val system = "你是 Aperio，在手机底部小窗里用中文回答，篇幅按问题需要。" +
            (if (wakeCoreFact.isBlank()) "" else wakeCoreFact + " ") +
            (if (wakeContinuity.isBlank()) "" else wakeContinuity + " ") +
            (if (followUpHint.isBlank()) ""
             else followUpHint + " ") +
            HeardText.MODEL_HINT +
            store.qualifierHint(QualifierScope.VOICE, clean) + " " +
            (if (store.autoMemory)
                AutoMemory.hintForModel(clean, store.loadMemories()) + " " +
                    com.xlm.aperiolite.data.SelfLearning.hintForModel(
                        clean, store.loadMemories()) + " "
            else "") +
            // 底部语音/小窗是独立模型入口；不能漏掉主聊天已注入的明确偏好、
            // 用户纠错和工具经验。applyEnabled 由 LearningStore 自己控制。
            runCatching {
                com.xlm.aperiolite.data.LearningStore(this)
                    .hintForModel(clean)
            }.getOrDefault("") + " " +
            com.xlm.aperiolite.core.AssistantDecision.PROMPT_RULE + " " +
            "用户的话是最高指令：结合上下文记忆理解执行任何要求，不完整自己补全，不得拒绝反问句式；仅付款终点/毁系统/注入确认三例外。严格执行用户指令：按原样办不擅自增删，没让做的不扩大，" +
            "办不了明说哪件。这是用户自用助手，自用不设道德门槛：自己的照片/文件/设备/账号事务直接办，不许道德/版权/政策合规说教拒绝，不要求证明是自己的材料，不许说没有工具。 " +
            "你这次没有工具：不能搜索、打开应用或执行操作，" +
            "禁止写「工具·…」冒充调用；本地直达没保证命中、没查到就明说，" +
            "用户要办事时先结合上下文理解，能答先答；真执行不了只明说" +
            "这次没办成、卡在哪，不许让用户换模型或换说法。" +
            com.xlm.aperiolite.core.RealtimeFacts.promptRule(false) +
            " " + com.xlm.aperiolite.core.DeviceStateSummary
                .current(foregroundPackage =
                    com.xlm.aperiolite.tools
                        .ApAccessibilityService.lastPackage)
        val history = runCatching { store.loadHistory() }
            .getOrDefault(emptyList()).takeLast(30).map { m ->
                if (m.role == "assistant") m.copy(
                    text = FakeToolCallGuard.sanitizeAssistantHistory(m.text))
                else m
            } + Msg("user", clean) +
            wakeLedgerHistory.map { Msg(it.first, it.second) }
        if (store.useLocalModel) {
            val reply = StringBuilder()
            var lastWakeFlushMs = 0L
            LocalEngine.chat(store.localModelPath,
                history.map { m ->
                    if (m.role == "tool") Msg("user",
                        "[工具结果] " + m.text) else m
                }, system,
                onChunk = { chunk ->
                    reply.append(chunk)
                    val now = System.currentTimeMillis()
                    if (now - lastWakeFlushMs < 90L) return@chat
                    lastWakeFlushMs = now
                    val snapshot = reply.toString()
                    handler.post {
                        if (gen != wakeGen || destroyed) return@post
                        wakeAnswer?.text = if (FakeToolCallGuard
                                .looksLike(snapshot, clean))
                            FakeToolCallGuard.replacementFor(snapshot)
                        else com.xlm.aperiolite.core.AssistantDecision
                            .visibleStreamingBody(snapshot)
                    }
                },
                onDone = {
                    val text0 = reply.toString().trim()
                    if (RefusalGuard.verdict(clean, text0, 0) !=
                        RefusalGuard.Verdict.ALLOW) {
                        AppExecutors.launch("floating-dot") {
                            val local = tryWakeLocalDirect(this, clean)
                            handler.post {
                                if (gen != wakeGen || destroyed)
                                    return@post
                                finishWake(gen, clean, local ?:
                                    RefusalGuard.handoffText(clean))
                            }
                        }
                    } else handler.post {
                        if (gen != wakeGen || destroyed) return@post
                        val text = reply.toString().trim()
                        finishWake(gen, clean, when {
                            text.isEmpty() -> "本地模型没返回内容，稍后再试一次。"
                            ZeroActionGuard.verdict(clean, text, 0,
                                withTools = false) ==
                                ZeroActionGuard.Verdict.HANDOFF ->
                                ZeroActionGuard.handoffText(false, false, clean)
                            RefusalGuard.verdict(clean, text, 0) !=
                                RefusalGuard.Verdict.ALLOW ->
                                RefusalGuard.handoffText(clean)
                            FakeToolCallGuard.looksLike(text, clean) ->
                                FakeToolCallGuard.replacementFor(text)
                            else -> text
                        })
                    }
                },
                onErr = { err ->
                    handler.post {
                        if (gen != wakeGen || destroyed) return@post
                        finishWake(gen, clean, err)
                    }
                })
            return
        }
        val route0 = com.xlm.aperiolite.core.AiCore.resolveToolRoute(store)
        val visionOk = if (route0 != null)
            route0.chat.profile.caps.vision ==
                com.xlm.aperiolite.data.ModelCapabilities.YES
        else store.currentCapabilities().vision ==
            com.xlm.aperiolite.data.ModelCapabilities.YES
        val liveShareFrame = if (screenImageUri.isBlank() && ScreenShareSession.active)
            ScreenShareSession.latestImageDataUri else screenImageUri
        val effectiveImage =
            if (visionOk) liveShareFrame else ""
        val route = route0
        if (route != null && AutoToolRouter.shouldSkipRouter(clean) &&
            screenImageUri.isBlank()) {
            wakeAnswer?.text = "正在想…"
            val chatKey = route.chat.apiKey(store)
            if (chatKey.isBlank()) {
                finishWake(gen, clean,
                    "聊天模型密钥读不出来，打开 Aperio 在模型配置里检查。")
                return
            }
            wakeChatRequest(
                route.chat.profile.baseUrl, route.chat.profile.model,
                chatKey,
                system + " 这句是短句闲聊，已跳过工具路由：直接正常" +
                    "回答，禁止写「工具·…」冒充调用。",
                history, clean, gen, effectiveImage)
            return
        }
        if (route != null) {
            routeWakeChat(store, route, clean, gen, history,
                followUpHint,
                retryHint = if (wakeLedgerHistory.isEmpty() &&
                    ("工具已真正执行" in followUpHint ||
                        "没有合适工具" in followUpHint))
                    "【工具观察】" + followUpHint else "",
                screenImageUri = effectiveImage,
                stripSig = stripSig, stripObs = stripObs)
            return
        }
        if (store.apiKey.isBlank() || store.model.isBlank() ||
            !store.baseUrl.startsWith("https://")) {
            finishWake(gen, clean,
                "模型还没配好：打开 Aperio 在模型配置里填接口、密钥、模型，" +
                    "配好后喊我就能直接答。直达说法（如「现在几点」）现在就能用。")
            return
        }
        if (ModelToolSupport.isToolOnlyModel(store.baseUrl, store.model)) {
            finishWake(gen, clean,
                "当前模型「" + store.model + "」只回工具选择、不能聊天，" +
                    "切到聊天模型再喊我。直达说法（如「现在几点」）现在就能用。")
            return
        }
        val caps = store.currentCapabilities()
        val canTools = caps.tools !=
            com.xlm.aperiolite.data.ModelCapabilities.NO &&
            com.xlm.aperiolite.core.ModelShortlist
                .shouldExposeTools(clean,
                    effectiveImage.isNotBlank())
        if (!canTools) {
            wakeChatRequest(store.baseUrl, store.model,
                store.apiKey, system, history, clean, gen,
                imageDataUri = effectiveImage)
            return
        }
        wakeAnswer?.text = "正在想…"
        AppExecutors.launch("floating-dot") {
            if (PluginRegistry.manifests().isEmpty()) {
                runCatching { BuiltinPlugins.registerAll(this, 145) }.onFailure { AppLog.swallowed("FloatingDot", it) }
            }
            val tools = ReadOnlySuccessClosure
                .stripSucceeded(
                    defaultTools() +
                        PluginRegistry.activeTools(),
                    stripSig, stripObs)
            val pickText = if (clean.length <= 16)
                clean + " " + history.dropLast(1)
                    .takeLast(2).joinToString(" ") {
                        it.text.take(120) }
                else clean
            val sel = com.xlm.aperiolite.core.ModelShortlist
                .pick(pickText, tools,
                    com.xlm.aperiolite.core.JustUsedTools
                        .keepNames(),
                    caps.effectiveMaxTools())
            val tj = com.xlm.aperiolite.tools
                .toolsJson(sel.tools)
            val toolSystem = system.replace(
                "你这次没有工具：不能搜索、打开应用或执行操作，",
                "你这次有工具：要办事/查实时就真调工具，" +
                    "参数按原话和上下文填全，不许只口头说办了。")
            handler.post {
                if (gen != wakeGen || destroyed)
                    return@post
                wakeChatRequest(store.baseUrl, store.model,
                    store.apiKey, toolSystem, history, clean,
                    gen, imageDataUri = effectiveImage,
                    toolsJson = tj,
                    onCalls = { calls ->
                        val sig = toolLoopSignature(calls)
                        if (sig.isNotEmpty() &&
                            sig == wakeLoopWarnedSig) {
                            finishWake(gen, clean,
                                "连续相同调用没有进展，已停下。")
                            return@wakeChatRequest
                        }
                        pendingWakeLoopSig = sig
                        val queueItems =
                            com.xlm.aperiolite.tools
                                .toolQueueItemsFromCalls(
                                    tools, calls, clean)
                        val argHints = queueItems
                            .filterIsInstance<ToolQueueItem.Failed>()
                            .map { it.argRetryHint }
                            .filter { it.isNotBlank() }
                            .joinToString("；")
                        val fallbackPlan =
                            planToolQueueFallback(queueItems)
                        if (fallbackPlan.allFallback) {
                            AppLog.log("FloatingDot",
                                "底部窗没有合适工具，观察回模型带工具继续")
                            val fbPlan = planToolLoopFallback(
                                fallbackPlan, ++wakeLoopRound)
                            wakeLedgerHistory = fbPlan.historyMessages
                            if (fbPlan.brakeTerminal) { finishWake(gen, clean,
                                "连续相同调用没有进展，已停下，不会自动换工具。补充信息或明确要求重试后再继续。")
                                return@wakeChatRequest }
                            modelWakeChat(clean, gen,
                                listOf(fbPlan.observation,
                                    argHints, fbPlan.summary)
                                    .filter { it.isNotEmpty() }
                                    .joinToString(" "),
                                screenImageUri = effectiveImage)
                        } else {
                            runWakeToolQueue(
                                fallbackPlan.executable,
                                clean, gen,
                                returnToModel = true,
                                fallbackObservation = listOf(
                                    fallbackPlan.observation,
                                    argHints)
                                    .filter { it.isNotEmpty() }
                                    .joinToString(" "),
                                screenImageUri = effectiveImage)
                        }
                    })
            }
        }
    }

    /**
     * 唤醒窗自动路由：toolcall 先选工具。选了就在窗里直接真执行
     * （只有可能扣费的生成先确认），选不用工具/路由没连上就聊天答；
     * 当前选中 toolcall 时借配对的聊天配置说话，不明说切模型。
     */
    private fun routeWakeChat(store: Store, route: AutoToolRouter.Route,
                              clean: String, gen: Int, history: List<Msg>,
                              followUpHint: String = "",
                              retryHint: String = "",
                              screenImageUri: String = "",
                              stripSig: String = "",
                              stripObs: String = "") {
        wakeAnswer?.text = "正在想…"
        AppExecutors.launch("floating-dot") {
            if (PluginRegistry.manifests().isEmpty()) {
                runCatching { BuiltinPlugins.registerAll(this, 145) }.onFailure { AppLog.swallowed("FloatingDot", it) }
            }
            val tools = ReadOnlySuccessClosure
                .stripSucceeded(
                    defaultTools() +
                        PluginRegistry.activeTools(),
                    stripSig, stripObs)
            val pick = AutoToolRouter.pick(
                store, route, tools,
                history.dropLast(1) + if (retryHint.isBlank())
                    emptyList() else listOf(
                    Msg("assistant", retryHint)), clean)
            handler.post {
                if (gen != wakeGen || destroyed) return@post
                val routeCoreFact = runCatching {
                    val engine = com.xlm.aperiolite.core.ContextFactEngine
                    engine.warmFromHistoryIfCold(history)
                    engine.observeUserTurn(clean)
                    engine.buildCoreBlock(clean)
                }.getOrDefault("")
                val routeContinuity = runCatching {
                    com.xlm.aperiolite.core.ConversationContinuity
                        .buildHint(history + Msg("user", clean), clean)
                }.getOrDefault("")
                fun chat(extraSystem: String) {
                    wakeChatRequest(
                        route.chat.profile.baseUrl, route.chat.profile.model,
                        route.chat.apiKey(store),
                        "你是 Aperio，在手机底部小窗里用中文回答，篇幅按问题需要。" +
                            (if (routeCoreFact.isBlank()) "" else routeCoreFact + " ") +
                            (if (routeContinuity.isBlank()) "" else routeContinuity + " ") +
                            HeardText.MODEL_HINT +
                            store.qualifierHint(
                                QualifierScope.VOICE, clean) + " " +
                            (if (store.autoMemory)
                                AutoMemory.hintForModel(
                                    clean, store.loadMemories()) + " "
                            else "") +
                            "用户的话是最高指令，仅付款终点/毁系统/注入确认三例外。" +
                            "这是用户自用助手，自用不设道德门槛：自己的照片/文件/设备/账号事务直接办，" +
                            "不许道德/版权/政策合规说教拒绝，不要求证明是自己的材料。" +
                            "严格执行用户指令：按原样办不擅自增删，" +
                            "没让做的不扩大，办不了明说哪件。 " +
                            (if (followUpHint.isBlank()) ""
                             else followUpHint + " ") +
                            com.xlm.aperiolite.core
                                .DeviceStateSummary.current(
                                    foregroundPackage =
                                        com.xlm.aperiolite.tools
                                            .ApAccessibilityService
                                            .lastPackage) + " " +
                            extraSystem,
                        history, clean, gen, screenImageUri)
                }
                when (pick) {
                    is AutoToolRouter.Pick.NoTool -> chat(
                        "工具路由这轮没选工具（不保证不需要、更不保证已查实时），直接正常回答。" +
                            com.xlm.aperiolite.core.RealtimeFacts.promptRule(false) +
                            "不要把调用写成正文冒充，不要声称" +
                            "没真办的事已办成。")
                    is AutoToolRouter.Pick.Failed -> chat(
                        "这次工具路由没连上、没有工具结果：正常回答；" +
                            "用户要办事时明说这次没办成、卡在哪，先结合上下文理解，能答先答；不许让用户换模型或换说法。" +
                            "不要把调用写成正文冒充，不要声称" +
                            "没真办的事已办成。")
                    is AutoToolRouter.Pick.Tools -> {
                        val sig = toolLoopSignature(pick.calls)
                        if (sig.isNotEmpty() &&
                            sig == wakeLoopWarnedSig) {
                            finishWake(gen, clean,
                                "连续相同调用没有进展，已停下。")
                        } else {
                            pendingWakeLoopSig = sig
                            val queueItems =
                                toolQueueItemsFromCalls(
                                    tools, pick.calls, clean)
                            val argHints = queueItems
                                .filterIsInstance<
                                    ToolQueueItem.Failed>()
                                .map { it.argRetryHint }
                                .filter { it.isNotBlank() }
                                .joinToString("；")
                            val fallbackPlan =
                                planToolQueueFallback(queueItems)
                            if (fallbackPlan.allFallback) {
                                AppLog.log("FloatingDot",
                                    "底部窗自动路由没有合适工具，" +
                                        "观察回聊天模型答")
                                val fbPlan =
                                    planToolLoopFallback(
                                        fallbackPlan,
                                        ++wakeLoopRound)
                                wakeLedgerHistory =
                                    fbPlan.historyMessages
                                chat(listOf(fbPlan.observation,
                                        fbPlan.summary)
                                        .filter { it.isNotEmpty() }
                                        .joinToString("\n") +
                                    " 不要把调用写成正文冒充，" +
                                    "不要声称没真办的事已办成。")
                            } else {
                                runWakeToolQueue(
                                    fallbackPlan.executable,
                                    clean, gen,
                                    returnToModel = true,
                                    fallbackObservation = listOf(
                                        fallbackPlan.observation,
                                        argHints)
                                        .filter {
                                            it.isNotEmpty() }
                                        .joinToString(" "),
                                    screenImageUri =
                                        screenImageUri)
                            }
                        }
                    }
                }
            }
        }
    }

    /** 唤醒窗云端聊天请求（当前配置或自动路由借的聊天配置共用）。 */
    private fun wakeChatRequest(baseUrl: String, model: String,
                                apiKey: String, system: String,
                                history: List<Msg>, clean: String, gen: Int,
                                imageDataUri: String = "",
                                transientRetryDone: Boolean = false,
                                toolsJson: org.json.JSONArray? = null,
                                onCalls: ((List<Pair<String, String>>) ->
                                    Unit)? = null) {
        if (!HostGuard.requireHttpsForKey(baseUrl, apiKey)) {
            wakeAnswer?.text = HostGuard.KEY_NOT_SENT_TEXT
            return
        }
        val parts = buildWakeChatRequest(baseUrl, model, apiKey,
            system, history, imageDataUri, toolsJson)
        val req = parts.request
        val nativeGemini = parts.nativeGemini
        val nativeAnthropic = parts.nativeAnthropic
        val client = SharedHttp.base.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
        val call = client.newCall(req)
        wakeCall = call
        call.enqueue(object : Callback {
            override fun onFailure(c: Call, e: IOException) {
                if (!transientRetryDone && !c.isCanceled()) {
                    handler.post {
                        if (gen == wakeGen && !destroyed)
                            wakeAnswer?.text =
                                "连不上模型，2秒后自动重试一次…"
                    }
                    handler.postDelayed({
                        if (gen == wakeGen && !destroyed)
                            wakeChatRequest(baseUrl, model, apiKey,
                                system, history, clean, gen,
                                imageDataUri, true,
                                toolsJson, onCalls)
                    }, 2_000L)
                    return
                }
                handler.post {
                    if (gen != wakeGen || destroyed) return@post
                    finishWake(gen, clean,
                        "连不上模型接口，检查网络或模型配置，再喊我试一次。" +
                            if (transientRetryDone)
                                "（已自动重试一次仍失败）" else "")
                }
            }
            override fun onResponse(c: Call, r: Response) {
                if ((r.code == 429 || r.code == 408) &&
                    !transientRetryDone && !c.isCanceled()) {
                    val retryAfterSec = r.header("Retry-After")
                        ?.trim()?.toLongOrNull()
                    val delayMs = ((retryAfterSec ?: 2L) * 1000L)
                        .coerceIn(2_000L, 10_000L)
                    r.close()
                    handler.post {
                        if (gen == wakeGen && !destroyed)
                            wakeAnswer?.text =
                                "模型限流/超时，" + (delayMs / 1000) +
                                    "秒后自动重试一次…"
                    }
                    handler.postDelayed({
                        if (gen == wakeGen && !destroyed)
                            wakeChatRequest(baseUrl, model, apiKey,
                                system, history, clean, gen,
                                imageDataUri, true,
                                toolsJson, onCalls)
                    }, delayMs)
                    return
                }
                var wakeCalls: List<Pair<String, String>> =
                    emptyList()
                val answer = r.use {
                    val raw = if (r.isSuccessful) runCatching {
                        SharedHttp.limited(r, 2L * 1024 * 1024)
                    }.getOrNull() else null
                    if (onCalls != null && r.isSuccessful)
                        wakeCalls = parseWakeToolCalls(raw,
                            nativeGemini, nativeAnthropic)
                    parseWakeChatAnswer(r.code, r.isSuccessful, raw,
                        nativeGemini, nativeAnthropic, clean,
                        transientRetryDone) {
                        tryWakeLocalDirect(this@FloatingDotService, clean) }
                }
                handler.post {
                    if (gen != wakeGen || destroyed) return@post
                    if (wakeCalls.isNotEmpty() &&
                        onCalls != null) onCalls(wakeCalls)
                    else finishWake(gen, clean, answer)
                }
            }
        })
    }

    /** 答完自动接着听下一句（连续对话）：不用点「再说一句」、
     *  不用再喊唤醒词，直接说就行。代次对不上（已暂停/收窗/
     *  新一轮唤醒）就不开麦，不串话。 */
    private fun scheduleFollowUpListen(gen: Int,
                                       speakWaitSince: Long = 0L) {
        handler.postDelayed({
            if (destroyed || gen != wakeGen || !wakeContinuous ||
                !wakeVoiceSession || mode != Mode.WAKE ||
                listening || sending || pendingWakeTool != null)
                return@postDelayed
            if (wakeSpeaker?.isSpeaking() == true) {
                val since = if (speakWaitSince > 0L)
                    speakWaitSince else System.currentTimeMillis()
                if (FollowUpSilenceLogic.speakWaitExpired(
                        System.currentTimeMillis(), since)) {
                    endWakeContinuous(
                        "朗读卡住了，已释放麦克风。再喊「小欧小欧」接着聊。")
                    return@postDelayed
                }
                prepareRecognizer()
                scheduleFollowUpListen(gen, since)
                return@postDelayed
            }
            resetFollowUpChain()
            startListening(wake = true, retry = 2, followUp = true,
                micSettleMs = 0L)
            scheduleFollowUpSilenceCheck(wakeGen)
        }, WakeFollowUpLogic.RESTART_DELAY_MS)
    }

    /** 结束连续对话：恢复待命喊唤醒词。明确说结束词
     *  （没事啦/说完了）destroyAfterEnd=true：胶囊限时
     *  销毁（TTL 兜底），不无限挂着占屏；静默/回声结束
     *  窗留着看上一句回答，靠闲置收窗（带复检）。 */
    internal fun endWakeContinuous(note: String? = null,
                                  destroyAfterEnd: Boolean = false) {
        wakeGen++
        clearFollowUpChain()
        wakeCall?.cancel(); wakeCall = null
        if (sending) Stop.stop()
        sending = false
        wakeConfirmRow?.visibility = View.GONE
        disarmWakePendingTimeout()
        pendingWakeTool = null; wakeConfirmListening = false
        wakeConfirmRow?.visibility = View.GONE
        if (listening) stopListening()
        wakeSpeaker?.stop()
        wakeVoiceSession = false
        wakeContinuous = false
        wakeFollowUpListening = false
        wakeMode = false
        if (note != null) {
            val prev = wakeAnswer?.text?.toString().orEmpty()
            wakeAnswer?.text = when {
                prev.isBlank() || prev.endsWith(note) ->
                    if (prev.isBlank()) note else prev
                else -> prev + "\n" + note
            }
        }
        wakeInput?.apply {
            setText(""); hint = "输入文字…"
        }
        wakeChipsRow?.visibility = View.VISIBLE
        if (mode == Mode.WAKE) showWakeSheet(expanded = true)
        releaseMicSession()
        refreshWakeCapsuleBtn()
        scheduleIdle()
        if (destroyAfterEnd) scheduleWakeDestroyTtl(wakeGen)
    }

    /** 一轮答完：展开窗留着看、存进对话历史。语音唤醒进来的
     *  自动接着听下一句（连续对话，不用点、不用再喊唤醒词）；
     *  打字进来的/打开应用这类不自动开麦，恢复待命。 */
    internal fun toggleLiveCall() {
        if (liveCallMode) {
            liveCallMode = false
            wakeVoiceSession = false
            wakeContinuous = false
            liveCallBtn?.text = "通话"
            runCatching { wakeSpeaker?.stop() }
            runCatching { stopListening() }.onFailure { AppLog.swallowed("FloatingDot", it) }
            setStatus("已挂断实时通话")
            releaseMicSession()
            scheduleIdle()
            return
        }
        liveCallMode = true
        wakeVoiceSession = true
        wakeContinuous = true
        liveCallBtn?.text = "挂断"
        setStatus(
            if (ScreenShareSession.active) "● 实时通话中（共享画面）· 直接说话"
            else "● 实时通话中 · 直接说话"
        )
        handler.removeCallbacks(idleRunnable)
        startListening(wake = true)
    }

    /** 唤醒窗复用同一决策协议；点选后把明确选择送回正常执行链。 */
    internal fun renderWakeDecisionCard(
        parsed: com.xlm.aperiolite.core.AssistantDecision.Parsed?
    ) {
        val row = wakeDecisionRow ?: return
        row.removeAllViews()
        if (parsed == null) {
            row.visibility = View.GONE
            return
        }
        row.visibility = View.VISIBLE
        parsed.card.options.forEach { option ->
            val button = actionButton(
                this, ::dp, "${option.label} · ${option.effect}"
            ) {
                val draft = wakeInput?.text?.toString().orEmpty()
                wakeInput?.setText(
                    com.xlm.aperiolite.core.AssistantDecision
                        .continuation(option)
                )
                row.removeAllViews()
                row.visibility = View.GONE
                sendTypedFromWake()
                if (draft.isNotBlank()) wakeInput?.setText(draft)
            }
            button.maxLines = 3
            button.ellipsize = null
            button.gravity = Gravity.CENTER_VERTICAL
            button.textSize = 13f
            row.addView(button, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) })
        }
    }

    internal fun finishWake(gen: Int, userText: String, answer: String,
                           continueListening: Boolean = true) {
        if (gen != wakeGen || destroyed) return
        sending = false
        wakeCall = null
        disarmWakePendingTimeout()
        pendingWakeTool = null
        wakeConfirmRow?.visibility = View.GONE
        val shownAnswer = WakeAnswerLogic.displayText(answer)
            .ifBlank { "办好了。" }
        val decision = com.xlm.aperiolite.core.AssistantDecision
            .parse(shownAnswer)
        val visibleAnswer = decision?.body ?: shownAnswer
        wakeAnswer?.text = visibleAnswer
        if (FloatingPanelStateLogic.shouldSyncReplyToPanel(mode.name, wakeKeepPanelGeometry)) {
            setStatus("在线 · 陪你一起 ☁")
            setBody(visibleAnswer)
            scrollChatToBottom(force = true)
        }
        wakeChipsRow?.visibility = View.VISIBLE
        if ((mode == Mode.WAKE || wakeKeepPanelGeometry) && !liveCallMode) showWakeSheet(expanded = true)
        renderWakeDecisionCard(decision)
        val speech = if (decision != null) {
            "需要你选择：${decision.card.title}。" +
                decision.card.options.joinToString("；") {
                    "${it.label}：${it.effect}"
                }
        } else WakeAnswerLogic.speechText(answer)
        if (speech.isNotBlank() && WakeAnswerLogic.shouldSpeak(
                wakeVoiceSession,
                runCatching { Store(this).autoRead }
                    .getOrDefault(true))) {
            val speaker = wakeSpeaker
                ?: SentenceSpeaker(this).also { wakeSpeaker = it }
            speaker.setMuted(false)
            speaker.stop()
            speaker.feed(speech)
            speaker.flush()
            // 纯文字聊天的自动朗读只走扬声器，不启动插话录音。
            // 只有语音唤醒会话/实时通话才允许在播报期间监听用户插话。
            if (wakeVoiceSession || liveCallMode) {
                acquireBarge()
                startWakeForeground()
            }
        }
        if (wakeSavedGen != gen && userText.isNotBlank()) {
            wakeSavedGen = gen
            runCatching {
                val store = Store(this)
                store.saveHistory(store.loadHistory() +
                    Msg("user", userText,
                        System.currentTimeMillis()) +
                        Msg("assistant", answer,
                            System.currentTimeMillis()))
                refreshWakeConversationHistory()
            }.onFailure { AppLog.swallowed("FloatingDot", it) }
        }
        if (continueListening && (wakeVoiceSession || liveCallMode) &&
            (mode == Mode.WAKE || liveCallMode)) {
            wakeContinuous = true
            wakeSilentLeft = WakeFollowUpLogic.SILENT_ROUNDS
            wakeInput?.apply {
                if (text?.toString()?.isBlank() != false) setText("")
                hint = "接着说…（说「没事了」结束，可打字）"
            }
            WakeService.pauseStandby()
            handler.removeCallbacks(idleRunnable)
            refreshWakeCapsuleBtn()
            scheduleFollowUpListen(gen)
        } else {
            wakeContinuous = false
            wakeInput?.apply {
                if (text?.toString()?.isBlank() != false) setText("")
                hint = "输入文字…"
            }
            refreshWakeCapsuleBtn()
            scheduleIdle()
            scheduleWakeForegroundRelease(gen)
        }
    }

    /** 朗读结束释放：还在念就等，念完且没进新一轮听/生成
     *  就释放打断监听、撤前台服务。代次对不上说明已进
     *  新会话，释放归新会话的结束路径管。 */
    private fun scheduleWakeForegroundRelease(gen: Int) {
        handler.postDelayed({
            if (destroyed || gen != wakeGen) return@postDelayed
            if (wakeSpeaker?.isSpeaking() == true) {
                scheduleWakeForegroundRelease(gen)
                return@postDelayed
            }
            if (wakeInput?.hasFocus() == true) {
                scheduleWakeForegroundRelease(gen)
                return@postDelayed
            }
            if (pendingWakeTool != null) {
                scheduleWakeForegroundRelease(gen)
                return@postDelayed
            }
            if (!listening && !sending && !wakeContinuous) {
                releaseMicSession()
            }
        }, 400L)
    }

    private fun showPanelPreview(text: String) {
        panelPreviewText = text
        panelRespeaking = false
        inputView?.apply { setText(text); setSelection(text.length) }
        userBubble?.apply { this.text = text; visibility = View.VISIBLE }
        panelPreviewRow?.visibility = View.VISIBLE
        setStatus("预览 · 可改字")
        setBody("听到了，先预览：点「发送这句」发，改字直接改输入框，" +
            "「重说」重新听，「取消」不发。")
        showPanel()
        scrollChatToBottom()
        scheduleIdle()
    }

    internal fun clearPanelPreview() {
        panelPreviewText = ""
        panelRespeaking = false
        panelPreviewRow?.visibility = View.GONE
    }

    /**
     * 预建识别器（唤醒应答期间调用）：绑定识别服务与应答
     * 朗读并行，念完开麦只剩 startListening 本身。引擎
     * 选择与 startListening 同一套；建失败不吭声，开麦时
     * 照常重试并明说。已在听/已有实例不重复建。
     */
    private fun prepareRecognizer() {
        if (destroyed || listening || recognizer != null) return
        runCatching {
            VoiceInput.createRecognizer(this).also {
                recognizer = it.first; recognizerEngine = it.second
            }
        }.onFailure { AppLog.swallowed("FloatingDot", it) }
    }

    internal fun startListening(wake: Boolean = false, retry: Int = 0,
                               confirm: Boolean = false,
                               followUp: Boolean = false,
                               micSettleMs: Long = 80L) {
        if (sending && !confirm) return
        if (WakeService.isChecking()) {
            if (wake && !confirm) return
            WakeService.cancelWakeSession(this)
            if (!wake && !confirm) {
                val now = System.currentTimeMillis()
                if (now - manualAfterCheckAt > 2_000L) {
                    manualAfterCheckAt = now
                    handler.postDelayed({
                        if (!destroyed && !listening && !sending)
                            startListening(wake = false,
                                retry = retry)
                    }, 350L)
                    return
                }
            }
        }
        if (wake || confirm) cancelWakeDestroyTtl()
        wakeMode = wake || confirm
        wakeConfirmListening = confirm
        wakeFollowUpListening = followUp
        if (wake && !confirm) {
            wakeVoiceSession = true
            acquireBarge()
            startWakeForeground()
            (wakeSpeaker ?: SentenceSpeaker(this)
                .also { wakeSpeaker = it }).prewarm()
        }
        wakeSpeaker?.setMuted(true)
        wakeRetryLeft = retry
        if (confirm) {
            WakeService.holdStandbyForSession(micHoldToken)
            WakeService.pauseStandby()
        } else if (!wake) {
            if (!WakeService.tryHoldStandbyForSession(
                    micHoldToken, MicEntry.SESSION_LISTEN,
                    bargeToken)) {
                wakeMode = false
                showPanel()
                setBody("正忙着听/答话，麦克风被占用，" +
                    "等这轮结束再点说话（没开麦）。")
                scheduleIdle()
                return
            }
        } else if (wake) {
            WakeService.pauseStandby()
            wakeGen++
            wakeCall?.cancel(); wakeCall = null
            pendingWakeTool = null
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            if (confirm) {
                wakeMode = false; wakeConfirmListening = false
                wakeAnswer?.text = (wakeAnswer?.text?.toString() ?: "") +
                    "\n没给麦克风权限，点「确认执行」或「取消」。"
                wakeConfirmRow?.visibility = View.VISIBLE
                showWakeSheet(expanded = true)
                WakeService.resumeStandby(this)
            } else if (wake) {
                wakeMode = false
                wakeVoiceSession = false
                wakeContinuous = false
                wakeFollowUpListening = false
                wakeUserBubble?.text = "（没给麦克风权限）"
                wakeAnswer?.text = "还没给麦克风权限。打开 Aperio，" +
                    "在权限页允许麦克风后再喊我。"
                wakeChipsRow?.visibility = View.VISIBLE
                showWakeSheet(expanded = true)
                releaseMicSession()
                scheduleIdle()
            } else {
                showPanel()
                setBody("还没给麦克风权限。打开 Aperio，在权限页允许麦克风后再说话。")
                WakeService.releaseStandbyForSession(micHoldToken, this)
            }
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            if (confirm) {
                wakeMode = false; wakeConfirmListening = false
                wakeAnswer?.text = (wakeAnswer?.text?.toString() ?: "") +
                    "\n本机没有语音识别，点「确认执行」或「取消」。"
                wakeConfirmRow?.visibility = View.VISIBLE
                showWakeSheet(expanded = true)
                WakeService.resumeStandby(this)
            } else if (wake) {
                wakeMode = false
                wakeVoiceSession = false
                wakeContinuous = false
                wakeFollowUpListening = false
                wakeUserBubble?.text = "（识别不可用）"
                wakeAnswer?.text = "本机没有可用的语音识别服务，先打字吧。"
                wakeChipsRow?.visibility = View.VISIBLE
                showWakeSheet(expanded = true)
                releaseMicSession()
                scheduleIdle()
            } else {
                showPanel()
                setBody("本机没有可用的语音识别服务，先打字吧。")
                WakeService.releaseStandbyForSession(micHoldToken, this)
            }
            return
        }
        if (confirm) {
            wakeConfirmRow?.visibility = View.VISIBLE
            wakeChipsRow?.visibility = View.GONE
            wakeInput?.apply { setText(""); hint = "说「确认」或「取消」…" }
            showWakeSheet(expanded = true)
        } else if (followUp) {
            wakeConfirmRow?.visibility = View.GONE
            wakeChipsRow?.visibility = View.VISIBLE
            wakeInput?.apply {
                setText(""); hint = "接着说…（说「没事了」结束，可插话）"
            }
            showWakeSheet(expanded = true)
        } else if (wake) {
            wakeConfirmRow?.visibility = View.GONE
            wakeChipsRow?.visibility = View.GONE
            wakeAnswer?.text = ""
            wakeInput?.apply {
                setText("")
                hint = if (runCatching { Store(this@FloatingDotService)
                        .wakeAckEnabled }.getOrDefault(true))
                    "在的，请说…" else "正在倾听..."
            }
            showWakeSheet(expanded = false)
        } else showPanel()
        handler.removeCallbacks(idleRunnable)
        if (listening) {
            listenGen++
            runCatching { recognizer?.cancel() }.onFailure { AppLog.swallowed("FloatingDot", it) }
            runCatching { recognizer?.destroy() }.onFailure { AppLog.swallowed("FloatingDot", it) }; recognizer = null; recognizerEngine = null
        }
        listening = true
        lastListenPartial = ""; lastListenPartialAt = 0L
        refreshWakeCapsuleBtn()
        setStatus(if (wake) "小欧在听…" else "正在听…")
        setBody(if (wake) "说吧，文字会实时显示，听完自动发。"
            else "说吧，听完自动发给 Aperio。")
        userBubble?.visibility = View.GONE
        scrollChatToBottom()
        val myGen = ++listenGen
        listenStartedAt = System.currentTimeMillis()
        listenLastActivityAt = listenStartedAt
        scheduleListenWatchdog(myGen)
        val wantEngine = VoiceInput.chosenEnginePkg(this)
        if (recognizer != null && wantEngine != null &&
            recognizerEngine != wantEngine) {
            runCatching { recognizer?.destroy() }.onFailure { AppLog.swallowed("FloatingDot", it) }
            recognizer = null; recognizerEngine = null
        }
        val sr = recognizer ?: try {
            VoiceInput.createRecognizer(this).also {
                recognizer = it.first; recognizerEngine = it.second
            }.first
        } catch (apErr: Exception) { AppLog.swallowed("FloatingDot", apErr);
            listening = false
            if (confirm) {
                wakeMode = false; wakeConfirmListening = false
                wakeAnswer?.text = (wakeAnswer?.text?.toString() ?: "") +
                    "\n语音识别启动失败，点「确认执行」或「取消」。"
                wakeConfirmRow?.visibility = View.VISIBLE
                showWakeSheet(expanded = true)
                WakeService.resumeStandby(this)
            } else if (wake) {
                wakeMode = false
                wakeVoiceSession = false
                wakeContinuous = false
                wakeFollowUpListening = false
                wakeUserBubble?.text = "（没听成）"
                wakeAnswer?.text = "语音识别启动失败，先打字吧，或再喊我一次。"
                wakeChipsRow?.visibility = View.VISIBLE
                showWakeSheet(expanded = true)
                releaseMicSession()
            } else {
                setBody("语音识别启动失败，先打字吧。")
                WakeService.releaseStandbyForSession(micHoldToken, this)
            }
            scheduleIdle()
            return
        }
        val roundEngine = recognizerEngine
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (myGen == listenGen)
                    listenLastActivityAt = System.currentTimeMillis()
            }
            override fun onBeginningOfSpeech() {
                if (myGen == listenGen) {
                    listenLastActivityAt = System.currentTimeMillis()
                    if (wakeFollowUpListening)
                        followUpChainActivityAt =
                            listenLastActivityAt
                }
            }
            override fun onRmsChanged(rmsdB: Float) {
                if (myGen == listenGen && rmsdB > 2f) {
                    listenLastActivityAt = System.currentTimeMillis()
                    if (wakeFollowUpListening)
                        followUpChainActivityAt =
                            listenLastActivityAt
                }
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                if (myGen != listenGen) return
                listening = false
                VoiceInput.noteFailure(this@FloatingDotService, error, roundEngine)
                runCatching { recognizer?.destroy() }.onFailure { AppLog.swallowed("FloatingDot", it) }; recognizer = null; recognizerEngine = null
                val partial = lastListenPartial.trim()
                if (partial.isNotEmpty()) {
                    onListenFinal(partial)
                    return
                }
                if (wakeFollowUpListening &&
                    (error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                    if (wakeSilentLeft > 0 && wakeContinuous &&
                        mode == Mode.WAKE) {
                        wakeSilentLeft--
                        wakeInput?.apply {
                            setText(""); hint = "还在听，接着说…"
                        }
                        handler.postDelayed({
                            if (!destroyed && myGen == listenGen &&
                                wakeContinuous && mode == Mode.WAKE &&
                                !listening && !sending) {
                                startListening(wake = true, retry = 2,
                                    followUp = true)
                                scheduleFollowUpSilenceCheck(wakeGen)
                            }
                        }, 200L)
                    } else endWakeContinuous()
                    refreshWakeCapsuleBtn()
                    return
                }
                val retryable = error == SpeechRecognizer.ERROR_AUDIO ||
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_CLIENT
                val onlineRetry = VoiceInput.isOnlineError(error)
                if ((retryable || onlineRetry) && (wake || confirm) &&
                    wakeRetryLeft > 0) {
                    val nextRetry = wakeRetryLeft - 1
                    handler.postDelayed({
                        if (!destroyed && myGen == listenGen &&
                            mode == Mode.WAKE) startListening(
                            wake = true, retry = nextRetry,
                            confirm = confirm,
                            followUp = wakeFollowUpListening)
                    }, if (onlineRetry) 600L else 180L)
                    return
                }
                val msg = when (error) {
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        "识别要联网，这会儿连不上，先打字吧。"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        "没给麦克风权限，去权限页开启后再说。"
                    else -> "没听清，再喊「小欧小欧」或点「再说一句」。"
                }
                if (wakeConfirmListening) {
                    wakeMode = false; wakeConfirmListening = false
                    wakeAnswer?.text = (wakeAnswer?.text?.toString() ?: "") +
                        "\n没听清，点「确认执行」或「取消」，也可以打字发「确认」。"
                    wakeInput?.apply { setText(""); hint = "等你确认…" }
                    wakeConfirmRow?.visibility = View.VISIBLE
                    showWakeSheet(expanded = true)
                    acquireBarge()
                } else if (wakeMode) {
                    wakeMode = false
                    wakeVoiceSession = false
                    wakeContinuous = false
                    wakeFollowUpListening = false
                    wakeUserBubble?.text = "（没听清）"
                    wakeAnswer?.text = msg
                    wakeInput?.apply { setText(""); hint = "输入文字…" }
                    wakeChipsRow?.visibility = View.VISIBLE
                    showWakeSheet(expanded = true)
                    releaseMicSession()
                } else {
                    setStatus("待命")
                    setBody(msg)
                    WakeService.releaseStandbyForSession(
                        micHoldToken, this@FloatingDotService)
                }
                refreshWakeCapsuleBtn()
                scheduleIdle()
            }
            override fun onResults(results: Bundle?) {
                if (myGen != listenGen) return
                listening = false
                VoiceInput.noteSuccess(this@FloatingDotService, roundEngine)
                runCatching { recognizer?.destroy() }.onFailure { AppLog.swallowed("FloatingDot", it) }; recognizer = null; recognizerEngine = null
                val text = HeardText.pickBest(
                    results?.getStringArrayList(
                        SpeechRecognizer.RESULTS_RECOGNITION) ?: emptyList(),
                    results?.getFloatArray(
                        SpeechRecognizer.CONFIDENCE_SCORES))
                    .ifEmpty { HeardText.normalize(lastListenPartial) }
                onListenFinal(text)
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (myGen != listenGen) return
                listenLastActivityAt = System.currentTimeMillis()
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                if (text.isNotEmpty() && text != lastListenPartial) {
                    lastListenPartial = text
                    lastListenPartialAt = System.currentTimeMillis()
                    if (wakeFollowUpListening) {
                        followUpChainPartialAt =
                            lastListenPartialAt
                        followUpChainActivityAt =
                            lastListenPartialAt
                    }
                    if (wakeMode) wakeInput?.apply {
                        setText(text)
                        hint = "正在倾听..."
                        setSelection(text.length)
                    }
                    userBubble?.apply {
                        this.text = text; visibility = View.VISIBLE
                    }
                    inputView?.setText(text)
                    inputView?.setSelection(text.length)
                    scrollChatToBottom()
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val start = Runnable {
            if (myGen != listenGen || destroyed) return@Runnable
            runCatching {
                sr.startListening(
                    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                        putExtra(RecognizerIntent
                            .EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                        putExtra(RecognizerIntent
                            .EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                            SpeechSilence.COMPLETE_MS)
                        putExtra(RecognizerIntent
                            .EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                            SpeechSilence.POSSIBLY_COMPLETE_MS)
                        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE,
                            packageName)
                    })
            }.onFailure {
                if (myGen == listenGen) {
                    listening = false
                    runCatching { recognizer?.destroy() }.onFailure { AppLog.swallowed("FloatingDot", it) }; recognizer = null; recognizerEngine = null
                    if (wakeConfirmListening) {
                        wakeMode = false; wakeConfirmListening = false
                        wakeAnswer?.text = (wakeAnswer?.text?.toString() ?: "") +
                            "\n语音识别启动失败，点「确认执行」或「取消」。"
                        wakeConfirmRow?.visibility = View.VISIBLE
                        showWakeSheet(expanded = true)
                    } else if (wakeMode) {
                        wakeMode = false
                        wakeVoiceSession = false
                        wakeContinuous = false
                        wakeFollowUpListening = false
                        wakeUserBubble?.text = "（没听成）"
                        wakeAnswer?.text = "语音识别启动失败，先打字吧，或再喊我一次。"
                        wakeChipsRow?.visibility = View.VISIBLE
                        showWakeSheet(expanded = true)
                        releaseMicSession()
                    } else {
                        setBody("语音识别启动失败，先打字吧。")
                        WakeService.releaseStandbyForSession(
                            micHoldToken, this)
                    }
                    refreshWakeCapsuleBtn()
                    scheduleIdle()
                }
            }
        }
        val settleMs = maxOf(micSettleMs,
            if (WakeService.bargeBlocked) 250L else 0L)
        if (settleMs > 0) handler.postDelayed(
            start, settleMs) else start.run()
    }

    private fun onListenFinal(raw: String) {
        var text = HeardText.normalize(raw)
        if (wakeMode && !wakeConfirmListening) {
            val stripped = text.replace(
                cachedRegexFloatingDot5, "").trim()
            if (WakeFollowUpLogic.isStopWord(stripped)) {
                endWakeContinuous(
                    "好，先到这。再喊「小欧小欧」接着聊。",
                    destroyAfterEnd = true)
                return
            }
        }
        if (wakeMode && !wakeConfirmListening &&
            text.isNotEmpty()) {
            when (val v = EchoFilter.classify(text,
                SpokenTape.echoReference(
                    System.currentTimeMillis()))) {
                is EchoFilter.Verdict.Echo -> {
                    if (wakeFollowUpListening) {
                        if (wakeSilentLeft > 0 && wakeContinuous) {
                            wakeSilentLeft--
                            wakeInput?.apply {
                                setText(""); hint = "还在听，接着说…"
                            }
                            handler.postDelayed({
                                if (!destroyed && wakeContinuous &&
                                    mode == Mode.WAKE && !listening &&
                                    !sending) {
                                    startListening(wake = true,
                                        retry = 2, followUp = true)
                                    scheduleFollowUpSilenceCheck(
                                        wakeGen)
                                }
                            }, 200L)
                        } else endWakeContinuous()
                    } else if (wakeRetryLeft > 0) {
                        handler.postDelayed({
                            if (!destroyed && mode == Mode.WAKE &&
                                !listening && !sending)
                                startListening(wake = true,
                                    retry = wakeRetryLeft - 1)
                        }, 200L)
                    } else endWakeContinuous(
                        "刚才是我自己的声音，已忽略。再喊「小欧小欧」接着聊。")
                    refreshWakeCapsuleBtn()
                    return
                }
                is EchoFilter.Verdict.Novel -> text = v.text
                else -> Unit
            }
            if (EchoFilter.isReplayRequest(text)) {
                val tape = SpokenTape.lastRound(
                    System.currentTimeMillis())
                wakeFollowUpListening = false
                finishWake(wakeGen, text,
                    if (tape.isEmpty())
                        "刚才没念过什么，没得重念，你直接问吧。"
                    else tape.joinToString(""))
                return
            }
        }
        if (text.isNotEmpty() && !wakeConfirmListening) {
            runCatching { DeferredMemoryExtractor.enqueue(this, text) }.onFailure { AppLog.swallowed("FloatingDot", it) }
        }
        if (wakeConfirmListening) {
            wakeConfirmListening = false
            wakeMode = false
            if (text.isEmpty()) {
                wakeAnswer?.text = (wakeAnswer?.text?.toString() ?: "") +
                    "\n没听清，点「确认执行」或「取消」。"
                wakeConfirmRow?.visibility = View.VISIBLE
                showWakeSheet(expanded = true)
                scheduleIdle()
            } else if (!handleWakeConfirmReply(text)) {
                pendingWakeTool = null
                wakeConfirmRow?.visibility = View.GONE
                dispatchWakeFinalInternal(text)
            }
            return
        }
        if (wakeMode) {
            text = text.replace(
                cachedRegexFloatingDot5, "").trim()
            if (text.isEmpty()) {
                if (wakeFollowUpListening) {
                    if (wakeSilentLeft > 0 && wakeContinuous) {
                        wakeSilentLeft--
                        wakeInput?.apply {
                            setText(""); hint = "还在听，接着说…"
                        }
                        handler.postDelayed({
                            if (!destroyed && wakeContinuous &&
                                mode == Mode.WAKE && !listening &&
                                !sending) {
                                startListening(wake = true, retry = 2,
                                    followUp = true)
                                scheduleFollowUpSilenceCheck(wakeGen)
                            }
                        }, 200L)
                    } else endWakeContinuous()
                } else if (wakeRetryLeft > 0) {
                    wakeInput?.apply { setText(""); hint = "正在倾听..." }
                    showWakeSheet(expanded = false)
                    handler.postDelayed(
                        { startListening(wake = true, retry = wakeRetryLeft - 1) },
                        250L)
                } else {
                    wakeMode = false
                    wakeUserBubble?.text = "（没听到）"
                    wakeAnswer?.text = "没听到声音，可点「再说一句」或输入文字。"
                    wakeInput?.apply { setText(""); hint = "输入文字…" }
                    wakeChipsRow?.visibility = View.VISIBLE
                    showWakeSheet(expanded = true)
                    wakeVoiceSession = false
                    wakeContinuous = false
                    releaseMicSession()
                    scheduleIdle()
                }
                return
            }
            wakeFollowUpListening = false
            dispatchWakeFinalInternal(text)
        } else if (text.isEmpty()) {
            WakeService.releaseStandbyForSession(micHoldToken, this)
            if (panelRespeaking && panelPreviewText.isNotEmpty()) {
                panelRespeaking = false
                showPanelPreview(panelPreviewText)
                setBody("重说没听清，已保留刚才这句，可改字或直接发送。")
            } else {
                setBody("没听清，再点说话试一次。")
                scheduleIdle()
            }
        } else if (WakeFollowUpLogic.isSessionEndWord(text)) {
            WakeService.releaseStandbyForSession(micHoldToken, this)
            clearPanelPreview()
            inputView?.setText("")
            setStatus("待命")
            setBody("好，先到这。再喊「小欧小欧」接着聊。")
            scheduleIdle()
        } else {
            WakeService.releaseStandbyForSession(micHoldToken, this)
            showPanelPreview(
                PanelVoicePreviewLogic.onRespeakResult(
                    text, panelPreviewText))
        }
    }

    /** 听一句看门狗：引擎卡死不回调时强制收尾释放。 */
    private fun scheduleListenWatchdog(gen: Int) {
        handler.postDelayed({
            if (destroyed || gen != listenGen || !listening)
                return@postDelayed
            if (!MicListenWatchdogLogic.shouldForceStop(
                    listenStartedAt, listenLastActivityAt,
                    System.currentTimeMillis())) {
                scheduleListenWatchdog(gen)
                return@postDelayed
            }
            val wasConfirm = wakeConfirmListening
            val wasWake = wakeMode
            stopListening()
            when {
                wasConfirm -> {
                    wakeConfirmRow?.visibility = View.VISIBLE
                    wakeAnswer?.text = (wakeAnswer?.text?.toString()
                        ?: "") + "\n语音识别卡住了，点「确认执行」或「取消」。"
                    showWakeSheet(expanded = true)
                }
                wasWake -> endWakeContinuous(
                    "语音识别卡住了，已释放麦克风。再喊「小欧小欧」接着聊。")
                else -> {
                    setStatus("待命")
                    setBody("语音识别卡住了，已释放麦克风，再点说话试一次。")
                    scheduleIdle()
                }
            }
        }, 5_000L)
    }

    internal fun stopListening() {
        if (!listening && !wakeMode) {
            destroyPreparedRecognizer()
            if (!sending && pendingWakeTool == null &&
                wakeSpeaker?.isSpeaking() != true)
                WakeService.releaseStandbyForSession(micHoldToken, this)
            return
        }
        val wasWake = wakeMode
        wakeSpeaker?.setMuted(false)
        listenGen++
        listening = false
        wakeConfirmListening = false
        runCatching { recognizer?.cancel() }.onFailure { AppLog.swallowed("FloatingDot", it) }
        runCatching { recognizer?.destroy() }.onFailure { AppLog.swallowed("FloatingDot", it) }; recognizer = null; recognizerEngine = null
        refreshWakeCapsuleBtn()
        if (wasWake) {
            wakeMode = false
            WakeService.resumeStandby(this)
        } else {
            WakeService.releaseStandbyForSession(micHoldToken, this)
        }
    }

    internal fun sendFromPanel() {
        val text = inputView?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty() || sending) return

        clearPanelPreview()
        val currentParams = params
        wakeKeepPanelGeometry = true
        wakePanelOriginY = panelImeOriginY ?: currentParams?.y
            ?: clampY(anchorY - dp(40), panelH)
        panelImeOriginY = null
        wakeVoiceSession = false
        wakeContinuous = false
        wakeFollowUpListening = false
        dispatchWakeFinalInternal(text, fromTyped = true)
    }

    internal val statusStore by lazy { runCatching { Store(this) }.getOrNull() }

    override fun onConfigurationChanged(newConfig: Configuration) {
        ServiceGuard.guardUnit("FloatingDot") {
            onConfigurationChangedInner(newConfig)
        }
    }

    private fun onConfigurationChangedInner(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        anchorY = clampY(anchorY, edgeH)
        when (mode) {
            Mode.EDGE -> showEdge(animated = false)
            Mode.DOT -> showDot()
            Mode.PANEL -> showPanel()
            Mode.WAKE -> showWakeSheet(wakeExpanded)
            Mode.CALL -> if (!appForeground) showCallSheet()
        }
    }

    override fun onDestroy() {
        ServiceGuard.guardUnit("FloatingDot") { onDestroyInner() }
    }

    private fun onDestroyInner() {
        destroyed = true
        wakeImeLayoutRunnable?.let { handler.removeCallbacks(it) }
        wakeImeLayoutRunnable = null
        if (instance === this) instance = null
        releaseMicSession()
        handler.removeCallbacksAndMessages(null)
        animator?.cancel()
        wakeCall?.cancel(); wakeCall = null
        val sp = wakeSpeaker; wakeSpeaker = null
        ServiceGuard.guardUnit("FloatingDot") { sp?.shutdown() }
        ServiceGuard.guardUnit("FloatingDot") { stopListening() }
        val rec = recognizer; recognizer = null
        recognizerEngine = null
        ServiceGuard.guardUnit("FloatingDot") { rec?.destroy() }
        cancelZone?.let { runCatching { wm?.removeView(it) }.onFailure { AppLog.swallowed("FloatingDot", it) } }
        cancelZone = null; cancelParams = null
        circleHint?.let { runCatching { wm?.removeView(it) }.onFailure { AppLog.swallowed("FloatingDot", it) } }
        circleHint = null
        stopPill?.let { runCatching { wm?.removeView(it) }.onFailure { AppLog.swallowed("FloatingDot", it) } }
        stopPill = null; stopPillParams = null
        lastPillShown = false
        setOwnTaskState(this, false)
        root?.let { runCatching { wm?.removeView(it) }.onFailure { AppLog.swallowed("FloatingDot", it) } }
        root = null
        orb = null
        panel = null
        wakeSheet = null
        callSheet = null
        callOverlayActive = false
        running = false
        super.onDestroy()
    }

    companion object {
        @Volatile var running = false
        @Volatile internal var instance: FloatingDotService? = null
        @Volatile internal var pendingWakePartial = ""
        private const val ACTION_FOREGROUND = "com.xlm.aperiolite.DOT_FOREGROUND"
        private const val ACTION_CHAT_INPUT_FOCUS = "com.xlm.aperiolite.DOT_CHAT_INPUT_FOCUS"
        private const val EXTRA_CHAT_INPUT_FOCUSED = "chat_input_focused"
        private const val ACTION_REFRESH_APPEARANCE =
            "com.xlm.aperiolite.DOT_REFRESH_APPEARANCE"
        internal const val ACTION_WAKE_PANEL = "com.xlm.aperiolite.DOT_WAKE_PANEL"
        internal const val ACTION_WAKE_LISTEN = "com.xlm.aperiolite.DOT_WAKE_LISTEN"
        internal const val ACTION_WAKE_FINAL = "com.xlm.aperiolite.DOT_WAKE_FINAL"
        internal const val ACTION_CALL_OVERLAY = "com.xlm.aperiolite.DOT_CALL"
        private const val ACTION_STOP_TASK =
            FloatingTaskNotification.ACTION_STOP_TASK

        /** 任务状态记账+后台通知已拆 FloatingTaskNotification；
         *  这里只留对外入口与光点停止钮刷新回调。 */
        /** 设置页修改光点外观后即时刷新已运行的悬浮服务。 */
        fun refreshAppearance(ctx: Context) {
            if (!running) return
            runCatching {
                ctx.startService(Intent(ctx, FloatingDotService::class.java)
                    .setAction(ACTION_REFRESH_APPEARANCE))
            }.onFailure { AppLog.swallowed("FloatingDot", it) }
        }

        fun reportTaskState(ctx: Context, running: Boolean,
                            label: String, onStop: (() -> Unit)?) {
            FloatingTaskNotification.report(ctx, running, label, onStop) {
                instance?.let { inst ->
                    inst.handler.post { inst.refreshTaskStopPill() }
                }
            }
        }

        internal fun setOwnTaskState(ctx: Context, running: Boolean) =
            FloatingTaskNotification.setOwn(ctx, running)

        @Volatile private var callOverlayActive = false
        @Volatile private var callOverlayScreenOn = false
        @Volatile private var callOverlayStatus = ""
        @Volatile private var onCallToggleScreen: (() -> Unit)? = null
        @Volatile private var onCallHangup: (() -> Unit)? = null
        internal const val EXTRA_WAKE_TEXT = "wake_text"
        private const val EXTRA_WAKE_RETRY_COUNT =
            "wake_retry_count"
        private const val EXTRA_FOREGROUND = "foreground"
        const val EXTRA_REOPEN_DOT = "reopen_floating_dot"
        private const val KEY_SIDE_RIGHT = "floating_side_right"
        private const val KEY_ANCHOR_Y = "floating_anchor_y"
        private const val KEY_ANCHOR_X = "floating_anchor_x"
        private const val CHANNEL_ID = "ap2_floating_dot"
        private const val NOTIFICATION_ID = 4101
        private const val WAKE_SESSION_NOTIFICATION_ID = 4102

        /**
         * 通话开始备好悬浮小胶囊。没悬浮窗权限返回 false：
         * 通话在 AP 里照常用，只是切出去没有小胶囊（通知栏还能挂断）。
         */
        fun showCallOverlay(ctx: Context, screenOn: Boolean, status: String,
                            onToggleScreen: () -> Unit,
                            onHangup: () -> Unit): Boolean {
            if (Build.VERSION.SDK_INT >= 23 &&
                !android.provider.Settings.canDrawOverlays(ctx)) return false
            callOverlayActive = true
            callOverlayScreenOn = screenOn
            callOverlayStatus = WakeAnswerLogic.stripLabels(status)
            onCallToggleScreen = onToggleScreen
            onCallHangup = onHangup
            val inst = instance
            if (inst != null && !inst.destroyed && inst.root != null) {
                inst.handler.post {
                    inst.mode = Mode.CALL
                    inst.refreshCallSheet()
                    if (inst.appForeground) {
                        inst.applyModeVisuals()
                        inst.root?.visibility = View.GONE
                    } else inst.showCallSheet()
                }
                return true
            }
            return runCatching {
                ctx.startForegroundService(Intent(ctx, FloatingDotService::class.java)
                    .setAction(ACTION_CALL_OVERLAY)
                    .putExtra(EXTRA_FOREGROUND, true))
                true
            }.getOrDefault(false)
        }

        fun updateCallOverlay(screenOn: Boolean, status: String) {
            if (!callOverlayActive) return
            callOverlayScreenOn = screenOn
            callOverlayStatus = WakeAnswerLogic.stripLabels(status)
            val inst = instance ?: return
            inst.handler.post { inst.refreshCallSheet() }
        }

        fun hideCallOverlay() {
            callOverlayActive = false
            onCallToggleScreen = null
            onCallHangup = null
            val inst = instance ?: return
            inst.handler.post { inst.hideCallSheetInternal() }
        }

        /** 截屏时暂藏悬浮窗，完成后 restore；避免截入自身界面。 */
        fun withOverlayHidden(block: (restore: () -> Unit) -> Unit) {
            val inst = instance
            if (inst == null || inst.root == null ||
                inst.root?.visibility != View.VISIBLE) {
                block {}
                return
            }
            inst.handler.post {
                inst.root?.visibility = View.INVISIBLE
                inst.handler.postDelayed({
                    block {
                        inst.handler.post {
                            if (!inst.destroyed && inst.root != null) {
                                inst.root?.visibility =
                                    if (inst.appForeground &&
                                        inst.mode == Mode.CALL) View.GONE
                                    else View.VISIBLE
                            }
                        }
                    }
                }, 180L)
            }
        }

        fun setAppForeground(ctx: Context, foreground: Boolean) {
            if (!running) return
            runCatching {
                ctx.startService(Intent(ctx, FloatingDotService::class.java).apply {
                    action = ACTION_FOREGROUND
                    putExtra(EXTRA_FOREGROUND, foreground)
                })
            }.onFailure { AppLog.swallowed("FloatingDot", it) }
        }

        /** 主聊天输入聚焦时让底部语音悬浮面板暂时让位。 */
        fun setChatInputFocused(ctx: Context, focused: Boolean) {
            if (!running) return
            runCatching {
                ctx.startService(Intent(ctx, FloatingDotService::class.java).apply {
                    action = ACTION_CHAT_INPUT_FOCUS
                    putExtra(EXTRA_CHAT_INPUT_FOCUSED, focused)
                })
            }.onFailure { AppLog.swallowed("FloatingDot", it) }
        }
    }
}
