package com.xlm.aperiolite.ui

import android.os.Bundle
import android.os.Build
import android.os.Environment
import android.content.ContentValues
import android.provider.MediaStore
import java.io.File
import androidx.activity.ComponentActivity
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.animation.core.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import kotlin.math.roundToInt
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import com.xlm.aperiolite.R
import com.xlm.aperiolite.tools.TerminalEngine
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.viewinterop.AndroidView
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.browser.customtabs.CustomTabsIntent
import com.xlm.aperiolite.core.*
import com.xlm.aperiolite.data.*
import com.xlm.aperiolite.tools.*
import com.xlm.aperiolite.backup.GithubBackup
import com.xlm.aperiolite.backup.LocalBackup
import com.xlm.aperiolite.backup.MuseRelayBackup
import com.xlm.aperiolite.local.*
import com.xlm.aperiolite.voice.CallKeepAliveService
import com.xlm.aperiolite.voice.EchoFilter
import com.xlm.aperiolite.voice.SpokenTape
import com.xlm.aperiolite.voice.HeardText
import com.xlm.aperiolite.voice.InAppRecognizer
import com.xlm.aperiolite.voice.SentenceSpeaker
import com.xlm.aperiolite.voice.VoiceInput
import com.xlm.aperiolite.voice.WakeService
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit


class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_WAKE_LISTEN = "wake_listen"
        const val EXTRA_WAKE_TEXT = "wake_text"
        const val EXTRA_SHORTCUT_ID = "shortcut_id"
        const val EXTRA_EDIT_SHORTCUTS = "edit_shortcuts"
        // 本进程已提示过的崩溃摘要：旋转/重组不重复弹，
        // 没清除的话下次冷启动还会再提示
        private var crashPromptShownFor: String? = null
    }
    private var wakeListenTick by mutableStateOf(0)
    private var wakeText by mutableStateOf<String?>(null)
    // 别的应用分享进来的文字：只预填输入框，用户自己决定发不发
    private var sharedText by mutableStateOf<String?>(null)
    private var shortcutRunId by mutableStateOf<String?>(null)
    private var shortcutEditorTick by mutableStateOf(0)
    // 外部塞指令被拦的次数：界面据此明说只打开、没执行
    private var externalBlockedTick by mutableStateOf(0)
    // 回到前台就让能力扫描失效重扫：用户刚在系统设置里开完悬浮窗/权限，状态要立刻对
    private var resumeTick by mutableStateOf(0)

    /** 版本号读系统包信息，不硬编码（升版不用改界面字符串）。 */
    @Suppress("DEPRECATION")
    private fun appVersionText(): String = runCatching {
        val info = packageManager.getPackageInfo(packageName, 0)
        val code = if (android.os.Build.VERSION.SDK_INT >= 28)
            info.longVersionCode else info.versionCode.toLong()
        "v" + (info.versionName ?: "?") + "（" + code + "）"
    }.getOrDefault("v?")

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        // 崩溃日志最先装：后面任何一步崩了都能记下，下次启动提示导出
        runCatching { CrashLog.install(this) }
        // Muse 网页数据目录必须在本进程建任何 WebView 之前定好：
        // 对话内嵌与 Muse 网页入口共用同一目录、同一登录状态
        MuseWeb.prepareProcess()
        // 锁屏唤醒：锁屏上显示并亮屏（有密码仍需解锁，系统规则）
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true); setTurnScreenOn(true)
        }
        handleInternalIntent(intent)
        // 刷新桌面小组件：旧版建的 PendingIntent 没带内部令牌，
        // 不刷的话升级后点小组件快捷会被当外部注入拦掉
        DesktopWidget.refresh(this)
        // 内置插件注册挪到首帧之后（initLaunchersAndEffects 的 LaunchedEffect），
        // 不挡启动第一屏；注册完 capabilityTick++ 刷新工具清单
        // 通知权限不在打开应用时就讨：设内部提醒那一刻才按需申请（见确认执行处）
        setContent { App() }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInternalIntent(intent)
    }

    /**
     * 内部指令入口（冷启动/onNewIntent 共用）：wake_text 等
     * 参数只有带内部随机令牌才认（悬浮云朵/小组件/唤醒服务
     * 等内部发送方都带，见 InternalIntent）。MainActivity 是
     * exported，别的的应用/网页能塞参数拉起——没令牌一律
     * 只打开界面、不执行，并明说已忽略，防 intent 注入
     * 自动发送/跑快捷。普通打开（桌面图标）不带这些参数，
     * 不受影响也不误报。
     */
    private fun handleInternalIntent(intent: android.content.Intent?) {
        if (intent == null) return
        // 系统分享/划词：文字只预填，不自动发送（防外部注入）
        if (intent.action == android.content.Intent.ACTION_SEND ||
            intent.action ==
                android.content.Intent.ACTION_PROCESS_TEXT) {
            val shared = intent.getStringExtra(
                android.content.Intent.EXTRA_TEXT)
                ?: intent.getStringExtra(
                    android.content.Intent.EXTRA_PROCESS_TEXT)
            if (!shared.isNullOrBlank()) {
                sharedText = shared.take(8000)
                intent.removeExtra(android.content.Intent.EXTRA_TEXT)
                intent.removeExtra(
                    android.content.Intent.EXTRA_PROCESS_TEXT)
            }
            return
        }
        val asked = intent.getBooleanExtra(EXTRA_WAKE_LISTEN, false) ||
            intent.hasExtra(EXTRA_WAKE_TEXT) ||
            intent.hasExtra(EXTRA_SHORTCUT_ID) ||
            intent.getBooleanExtra(EXTRA_EDIT_SHORTCUTS, false) ||
            intent.getBooleanExtra(
                FloatingDotService.EXTRA_REOPEN_DOT, false)
        if (!asked) {
            intent.removeExtra(InternalIntent.EXTRA_TOKEN)
            return
        }
        if (!InternalIntent.isValid(this, intent)) {
            listOf(EXTRA_WAKE_LISTEN, EXTRA_WAKE_TEXT,
                EXTRA_SHORTCUT_ID, EXTRA_EDIT_SHORTCUTS,
                FloatingDotService.EXTRA_REOPEN_DOT,
                InternalIntent.EXTRA_TOKEN)
                .forEach { intent.removeExtra(it) }
            externalBlockedTick++
            return
        }
        intent.removeExtra(InternalIntent.EXTRA_TOKEN)
        if (intent.getBooleanExtra(EXTRA_WAKE_LISTEN, false)) {
            intent.removeExtra(EXTRA_WAKE_LISTEN); wakeListenTick++
            dismissSwipeLock()
        }
        intent.getStringExtra(EXTRA_WAKE_TEXT)?.let {
            intent.removeExtra(EXTRA_WAKE_TEXT); wakeText = it
            dismissSwipeLock()
        }
        intent.getStringExtra(EXTRA_SHORTCUT_ID)?.let {
            intent.removeExtra(EXTRA_SHORTCUT_ID); shortcutRunId = it
        }
        if (intent.getBooleanExtra(EXTRA_EDIT_SHORTCUTS, false)) {
            intent.removeExtra(EXTRA_EDIT_SHORTCUTS); shortcutEditorTick++
        }
        reopenFloatingDotIfAsked(intent)
    }

    /** 唤醒进来时滑掉无密码锁屏（有密码系统仍拦，不绕过）。 */
    private fun dismissSwipeLock() {
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                getSystemService(android.app.KeyguardManager::class.java)
                    ?.requestDismissKeyguard(this, null)
            }
        }
    }

    /** 拖到取消区隐藏后，点通知回来重新开启光点。 */
    private fun reopenFloatingDotIfAsked(intent: android.content.Intent?) {
        if (intent?.getBooleanExtra(
                FloatingDotService.EXTRA_REOPEN_DOT, false) == true) {
            intent.removeExtra(FloatingDotService.EXTRA_REOPEN_DOT)
            PermissionGuard.setFloatingDesired(this, true)
            runCatching {
                startService(android.content.Intent(
                    this, FloatingDotService::class.java))
            }
        }
    }

    override fun onResume() {
        super.onResume()
        CapabilityScanner.invalidate()
        resumeTick++
        // 权限守护：回前台真检测，root/悬浮窗/小窗掉了自动补，
        // 补完刷新界面状态，不再显示假的「待开启」
        PermissionGuard.checkAsync(this) { resumeTick++ }
        // AP1 规则：光点只在后台出现，前台不挡内容
        FloatingDotService.setAppForeground(this, true)
    }

    override fun onPause() {
        FloatingDotService.setAppForeground(this, false)
        super.onPause()
    }

    @Composable
    fun App() {
        // 状态/辅助函数全在 AppState（remember 住同一实例，语义同原 remember 状态），
        // launcher/effect 在 initLaunchersAndEffects 注册，五大区块与主界面都是
        // 接收 AppState 的成员函数；App 本体只剩调用，避开 Method too large。
        // 调用顺序与原 App 一致：先注册 launcher/effect，再套密度缩放进主界面。
        val s = remember { AppState() }
        initLaunchersAndEffects(s)
        val baseDensity = LocalDensity.current
        CompositionLocalProvider(
            LocalDensity provides Density(
                baseDensity.density, baseDensity.fontScale)
        ) {
            mainRoot(s)
        }
    }

    /**
     * App 的全部状态与辅助函数（原 App() 序言整体搬入，声明顺序不变）。
     * var x by remember { mutableStateOf(..) } 改为属性委托 by mutableStateOf(..)：
     * AppState 本身被 remember 住，状态对象只建一次，与原语义一致。
     * 原 remember(键) 派生值（tools/appearanceBitmaps/capabilities）改 derivedStateOf，
     * 计算里读原键，键变才重算；launcher 是 lateinit，由 initLaunchersAndEffects 赋值。
     * 成员函数可先用后声明，原先靠占位回调绕开的顺序问题不再需要，但接线时机不变。
     */
    private inner class AppState {
        var capabilityTick by mutableStateOf(0)
        val store = Store(this@MainActivity)
        val speaker = SentenceSpeaker(this@MainActivity)
        // 核心工具 + 已启用插件工具一起进路由/模型清单，能力扫描报的和真能用的保持一致
        // 流式每片都会重组界面，工具清单只在能力变化/回前台时重建，不逐片重造
        val tools by derivedStateOf {
            capabilityTick; resumeTick
            defaultTools() + PluginRegistry.activeTools()
        }
        var msgs by mutableStateOf(store.loadHistory())
        // 流式回复/语音草稿单独一格状态，不进 msgs：以前每片都换整个
        // 消息列表，整页（顶栏/台面/上下文扫描/所有气泡）跟着重组，回复越长越卡。
        // 现在每片只改这一格，只有最后一气泡重组；答完才一次性并入 msgs 存盘。
        // streamingActive 是派生布尔，只在开始/结束变，台面不逐片重组。
        var streamingText by mutableStateOf<String?>(null)
        var streamingRole by mutableStateOf("assistant")
        // 工具执行进度气泡：只显示步骤、不是模型回复正文；
        // 中途补充不能按「打断回复重答」处理，要走合并路径
        var streamingToolProgress by mutableStateOf(false)
        val streamingActive by derivedStateOf { streamingText != null }
        fun beginStreaming(role: String, initial: String = "",
            toolProgress: Boolean = false) {
            streamingRole = role; streamingText = initial
            streamingToolProgress = toolProgress
        }
        fun clearStreaming() {
            streamingText = null; streamingToolProgress = false
        }
        // 回复详细过程：每一步带时刻记下来，随回复存盘；气泡底部
        // 一行摘要默认收起，点开才全展开（时间/流程/调用了什么）。
        // streamingTrace 只在步数变化时更新，不逐片刷，流式不卡。
        var streamingTrace by mutableStateOf("")
        private val traceLock = Any()
        private val traceSteps = mutableListOf<Pair<Long, String>>()
        @Volatile private var traceActive = false
        private fun traceClean(what: String): String = what
            .replace(Regex("[\\t\\r\\n]+"), " ")
            .replace(Regex("Bearer\\s+\\S+"), "Bearer ***")
            .replace(Regex("sk-[A-Za-z0-9_-]{8,}"), "sk-***")
            .replace(Regex("AQ\\.[A-Za-z0-9_-]{8,}"), "AQ.***")
            .replace(Regex("(?i)(api[_-]?key|token|password|密码)\\s*[:=]\\s*\\S+"),
                "$1=***")
            .trim().take(240)
        private fun traceEncode(): String = synchronized(traceLock) {
            traceSteps.joinToString("\n") { it.first.toString() + "\t" + it.second }
                .take(MAX_TRACE_CHARS)
        }
        fun traceBegin(first: String) {
            synchronized(traceLock) { traceSteps.clear() }
            traceActive = true
            traceStep(first)
        }
        fun traceBeginIfIdle(first: String) {
            if (!traceActive) traceBegin(first) else traceStep(first)
        }
        fun traceStep(what: String) {
            if (!traceActive) return
            val clean = traceClean(what)
            if (clean.isEmpty()) return
            val encoded = synchronized(traceLock) {
                if (traceSteps.lastOrNull()?.second == clean) return
                if (traceSteps.size >= 60) {
                    if ("过程太长" !in traceSteps.last().second)
                        traceSteps += System.currentTimeMillis() to
                            "…过程太长，后面的步骤省略（已记 60 步）"
                    return
                }
                traceSteps += System.currentTimeMillis() to clean
                traceSteps.joinToString("\n") {
                    it.first.toString() + "\t" + it.second }
                    .take(MAX_TRACE_CHARS)
            }
            runOnUiThread { if (traceActive) streamingTrace = encoded }
        }
        /** 收尾：补最后一步，返回（完成时刻, 过程记录）贴到回复上。 */
        fun traceFinish(last: String): Pair<Long, String> {
            if (!traceActive) return System.currentTimeMillis() to ""
            traceStep(last)
            val encoded = traceEncode()
            traceActive = false
            runOnUiThread { streamingTrace = "" }
            return System.currentTimeMillis() to encoded
        }
        /** 带时间和过程的助手回复（过程没在记时只有完成时刻）。 */
        fun assistantMsg(text: String, finishStep: String): Msg {
            val (at, trace) = traceFinish(finishStep)
            return Msg("assistant", text, at = at, trace = trace)
        }
        var input by mutableStateOf("")
        var showSettings by mutableStateOf(false)
        // 侧边栏：一界面放不完的都进侧边栏，一区一类
        var showSidebar by mutableStateOf(false)
        var settingsSection by mutableStateOf("settings")
        // 开新对话先选聊天/工作，选完选择区隐藏，界面只剩当前区
        var showZoneChooser by mutableStateOf(false)
        var showWorkList by mutableStateOf(false)
        var zone by mutableStateOf("chat") // 只有聊天/工作两区
        var busy by mutableStateOf(false)
        // 回复/执行中直接发的补充：不排队等整轮，AI 合并理解（见 send 忙时分支）
        var mergeSupplement by mutableStateOf("")
        var mergeFromVoice by mutableStateOf(false)
        // 当前这一轮是不是语音发起：中途打字补充合并后回复仍朗读
        var activeFromVoice = false
        var nextMergeHint by mutableStateOf("")
        var activity by mutableStateOf("待命")
        // pending 只剩可能扣费的生成图片/视频（支付购买类保留确认）；
        // 其他工具一律直接执行，不再弹确认卡
        var pending by mutableStateOf<Pair<Tool, String>?>(null)
        var pendingWorkId by mutableStateOf<Long?>(null)
        var pendingFromVoice = false
        // 多工具队列等支付类确认时暂停：剩余队列/已出结果/汇总回调
        // 先存这里，确认后从确认项接着逐个跑，取消只作废确认项
        var pendingQueueActive = false
        var pendingQueueRest: List<ToolQueueItem> = emptyList()
        var pendingQueueResults: List<ToolQueueResult> = emptyList()
        var pendingQueueLog = ""
        var pendingQueueFromVoice = false
        var pendingQueueOnDone: ((String) -> Unit)? = null
        var pendingQueueDirectLabel = ""
        // 恢复门闩代次：待确认工具/工具队列是发送时记的 epoch，
        // 恢复后确认/落盘前核对，旧的作废不盖恢复后的数据
        var pendingRestoreEpoch = 0L
        var pendingQueueRestoreEpoch = 0L
        // 确认闸门超时默认拒绝：pending 挂上就起 120 秒计时，
        // 无人确认自动取消未执行；序号防旧计时误杀新 pending
        private val pendingTimeoutHandler =
            android.os.Handler(android.os.Looper.getMainLooper())
        private var pendingTimeoutRunnable: Runnable? = null
        private var pendingSeq = 0
        fun armPendingTimeout() {
            pendingTimeoutRunnable?.let {
                pendingTimeoutHandler.removeCallbacks(it) }
            val seq = ++pendingSeq
            val r = Runnable {
                if (seq == pendingSeq && pending != null)
                    cancelPending(timeout = true)
            }
            pendingTimeoutRunnable = r
            pendingTimeoutHandler.postDelayed(r, 120_000L)
        }
        fun disarmPendingTimeout() {
            pendingSeq++
            pendingTimeoutRunnable?.let {
                pendingTimeoutHandler.removeCallbacks(it) }
            pendingTimeoutRunnable = null
        }
        // 发送失败重试：保留上一条用户原文，点重试不重复追加 user 消息；
        // 照片附件发送时已清除，重试只发文字，界面明说
        var failedRetryText by mutableStateOf("")
        var failedRetryHadImage by mutableStateOf(false)
        var failedRetryFromVoice = false
        var failedRetryIsWork = false
        var failedRetryWorkId: Long? = null
        var failedRetryMsgText = ""
        // 上次异常退出提示：启动时读一次进状态，重组不重复读/不重复弹
        // 摘要取日志前几行（时间/线程/异常）；全文走 exportText 导出/复制
        var crashSummary by mutableStateOf<String?>(
            runCatching { CrashLog.exportText(this@MainActivity) }
                .getOrNull()?.takeIf { it.isNotBlank() }
                ?.lines()?.take(4)?.joinToString("\n")
                ?.takeIf { it != crashPromptShownFor }
                ?.also { crashPromptShownFor = it })
        var crashActionResult by mutableStateOf("")
        var workPages by mutableStateOf(store.loadWorkPages())
        var openWorkId by mutableStateOf<Long?>(null)
        var transferIndex by mutableStateOf<Int?>(null)
        // 超长上下文到上限：弹选择（核心导入工作区作前导 / 重新新对话 / 继续截断）
        var showContextLimit by mutableStateOf(false)
        var voiceModel by mutableStateOf(store.voiceModel)
        var theme by mutableStateOf(store.theme)
        // 外观自定义：壁纸背景（统一/分别）+ 头像，图片已复制到应用目录
        var appearanceTick by mutableStateOf(0)
        var wallpaperMode by mutableStateOf(store.wallpaperMode)
        var wallpaperBlur by mutableStateOf(store.wallpaperBlur)
        var wallpaperDim by mutableStateOf(store.wallpaperDim)
        var appearanceTarget by mutableStateOf("all")
        var cropTarget by mutableStateOf<String?>(null)
        var cropBitmap by mutableStateOf<android.graphics.Bitmap?>(null)
        var cropZoom by mutableStateOf(1f)
        var cropOffsetX by mutableStateOf(0f)
        var cropOffsetY by mutableStateOf(0f)
        // 外观图按需逐张解码并缓存：以前一进应用就把壁纸/侧边栏/设置/头像
        // 六张全解码，启动白等；现在哪张真显示才解哪张，appearanceTick 变了清缓存
        private var appearanceCacheTick = -1
        private val appearanceCache =
            mutableMapOf<String, android.graphics.Bitmap?>()
        private val appearanceImageCache =
            mutableMapOf<String, androidx.compose.ui.graphics.ImageBitmap?>()
        fun appearanceBitmap(target: String): android.graphics.Bitmap? {
            if (appearanceCacheTick != appearanceTick) {
                appearanceCache.clear(); appearanceImageCache.clear()
                appearanceCacheTick = appearanceTick
            }
            return appearanceCache.getOrPut(target) {
                store.appearanceFile(target)?.let { decodeAppearanceBitmap(it) }
            }
        }
        // ImageBitmap 也缓存：asImageBitmap() 每次重组新建包装会让
        // 气泡/壁纸参数永远不相等，列表项没法跳过重组
        fun appearanceImage(target: String):
            androidx.compose.ui.graphics.ImageBitmap? {
            val bmp = appearanceBitmap(target)
            if (bmp == null) return null
            return appearanceImageCache.getOrPut(target) { bmp.asImageBitmap() }
        }
        fun wallpaperFor(target: String):
            androidx.compose.ui.graphics.ImageBitmap? =
            if (wallpaperMode == "unified") appearanceImage("all")
            else appearanceImage(target) ?: appearanceImage("all")
        var pcAddress by mutableStateOf(store.pcAddress)
        var pcStatus by mutableStateOf("")
        var pcBusy by mutableStateOf(false)
        var pcPairCode by mutableStateOf(store.pcPairCode)
        var pcLinkMode by mutableStateOf(store.pcLinkMode)
        var pcRemoteBusy by mutableStateOf(false)
        var showPcQr by mutableStateOf(false)
        var pcNotifyText by mutableStateOf("")
        // 设备互连（手机/平板，陌生人凭临时邀请码连，见 DeviceLink）
        var deviceNameInput by mutableStateOf(store.deviceName)
        var peerAddress by mutableStateOf("")
        var peerInviteCode by mutableStateOf("")
        var peerLinkBusy by mutableStateOf(false)
        var peerLinkStatus by mutableStateOf("")
        var peerMsgText by mutableStateOf("")
        var showInviteQr by mutableStateOf(false)
        var discoveredDevices by mutableStateOf<List<Pair<String, String>>>(
            emptyList())
        var peerFiles by mutableStateOf<List<Pair<String, Long>>>(emptyList())
        var peerFilesFor by mutableStateOf("")
        var deviceFilePeerId by mutableStateOf("")
        lateinit var deviceFileLauncher:
            ManagedActivityResultLauncher<Array<String>, Uri?>
        fun peerAction(peer: PeerDevice,
                       block: (PeerDevice) -> Pair<Boolean, String>) {
            if (peerLinkBusy) {
                peerLinkStatus = "上一条还没回，等它回来再发"; return
            }
            peerLinkBusy = true
            AppExecutors.launch {
                val (ok, msg) = block(peer)
                runOnUiThread {
                    peerLinkBusy = false; nodeInboxTick++
                    peerLinkStatus = if (ok) msg else "失败：" + msg
                }
            }
        }
        fun connectPeerDevice(addr: String, code: String) {
            if (peerLinkBusy) return
            peerLinkBusy = true; peerLinkStatus = "正在连接对方设备…"
            AppExecutors.launch {
                val (ok, msg) = DeviceLink.pairWith(store, addr, code)
                runOnUiThread {
                    peerLinkBusy = false; nodeInboxTick++
                    peerLinkStatus = msg
                    if (ok) peerInviteCode = ""
                }
            }
        }
        var nodeInboxTick by mutableStateOf(0)
        @Volatile var relayPollAlive = true
        // 发命令给电脑：局域网直连→点对点打洞→云端中转，实测选路线
        fun sendPcCommand(kind: String, text: String, confirmed: Boolean) {
            if (pcRemoteBusy) {
                pcStatus = "上一条还没回，等它回来再发"
                return
            }
            pcRemoteBusy = true
            pcStatus = "正在连接电脑（先试直连，不通切云端）…"
            AppExecutors.launch {
                val (ok, msg) = PcRelay.sendCommand(store, kind, text,
                    confirmed)
                runOnUiThread {
                    pcRemoteBusy = false
                    nodeInboxTick++
                    pcStatus = when {
                        !ok -> "失败：" + msg
                        kind == "capabilities" ->
                            "电脑能力已同步" +
                                if (store.pcRemoteVersion.isNotBlank())
                                    "（电脑端 v" + store.pcRemoteVersion +
                                        "，" + store.pcCapabilities
                                        .split(",").count { it.isNotBlank() } +
                                        " 项）"
                                else ""
                        else -> msg
                    }
                    if (ok && kind == "notify") pcNotifyText = ""
                }
            }
        }
        // 电脑连接测试：扫码和手填共用；只动电脑连接，不影响 Muse 云端中转
        fun testPcConnection(addrRaw: String, codeRaw: String) {
            val addr = addrRaw.trim()
            // 地址只认 主机:端口：塞 @/路径会把请求发到别的地址
            if (!DeviceLink.isValidPeerAddress(addr)) {
                pcStatus = "地址不对：填 地址:端口，如 192.168.1.10:8765"
                return
            }
            pcAddress = addr
            store.pcAddress = addr
            pcPairCode = codeRaw.trim()
            store.pcPairCode = pcPairCode
            pcBusy = true; pcStatus = "正在连接 " + addr + "…"
            AppExecutors.launch {
                // 局域网只走 LanAuth HMAC 签名：连接码原文不上网，
                // 成功回包还要响应验签；旧电脑端不支持签名就明说
                // 更新，不降级发明文码（防中间人逼降级偷码）
                val code = store.pcPairCode
                if (code.length < 6) {
                    runOnUiThread {
                        pcBusy = false
                        pcStatus = "连接码至少 6 位且两边一致才能连电脑" +
                            "（没设码局域网直连已关闭防陌生人控制），未发送"
                    }
                    return@launch
                }
                val client = SharedHttp.base.newBuilder()
                    .connectTimeout(4, TimeUnit.SECONDS)
                    .readTimeout(4, TimeUnit.SECONDS)
                    .build()
                // 返回 请求 to nonce（验响应签名用）；GET 正文为空
                fun pcReq(path: String): Pair<Request, String> {
                    val nonce = LanAuth.newNonce()
                    val rb = Request.Builder().url("http://" + addr + path)
                    LanAuth.headers(code, LanAuth.MODE_PAIR, "GET", path,
                        LanAuth.bodySha256Hex(ByteArray(0)),
                        nonce = nonce)
                        .forEach { (k, v) -> rb.header(k, v) }
                    return rb.build() to nonce
                }
                fun respSigOk(resp: Response, path: String,
                              nonce: String,
                              bodyBytes: ByteArray): Boolean {
                    val sig = resp.header(
                        LanAuth.H_RESPONSE_SIGNATURE) ?: return false
                    return LanAuth.verifyResponse(code,
                        LanAuth.MODE_PAIR, "GET", path, nonce,
                        resp.code, LanAuth.bodySha256Hex(bodyBytes), sig)
                }
                val ok = runCatching {
                    val (req, nonce) = pcReq("/ping")
                    client.newCall(req).execute().use { resp ->
                        val bytes = resp.peekBody(4097).bytes()
                        resp.isSuccessful && bytes.size <= 4096 &&
                            respSigOk(resp, "/ping", nonce, bytes)
                    }
                }.getOrDefault(false)
                // 通了顺手拿能力清单，快捷键按它显示；拿不到不挡连接。
                // 能力清单只认验签通过的回包，冒充电脑的不采信
                if (ok) runCatching {
                    val (req, nonce) = pcReq("/capabilities")
                    client.newCall(req).execute().use { resp ->
                        val bytes = resp.peekBody(64 * 1024 + 1L).bytes()
                        if (resp.isSuccessful &&
                            bytes.size <= 64 * 1024 &&
                            respSigOk(resp, "/capabilities", nonce,
                                bytes)) {
                            PcRelay.saveCapabilitiesJson(store,
                                String(bytes, Charsets.UTF_8))
                        }
                    }
                }
                runOnUiThread {
                    pcBusy = false
                    nodeInboxTick++
                    pcStatus = if (ok) "已连通电脑端 " + addr + "，可以传文件"
                        else "连不上 " + addr + "：检查电脑端服务开没开、地址端口对不对、同一网络，两边连接码一致且至少6位，电脑端程序更新到支持签名鉴权的新版（旧版只认明文码的已不再降级连接）"
                }
            }
        }
        var termuxStatus by mutableStateOf("")
        // 手机终端配置（设置列表独立子页）：方式/超时
        var terminalMode by mutableStateOf(store.terminalMode)
        var terminalTimeout by mutableStateOf(store.terminalTimeoutSec)
        var terminalInput by mutableStateOf("")
        var terminalOutput by mutableStateOf("Aperio 内置终端\n输入 help 看可用命令\n")
        var terminalBusy by mutableStateOf(false)
        var terminalHistory by mutableStateOf(listOf<String>())
        var terminalHistIdx by mutableStateOf(-1)
        var terminalCwd by mutableStateOf("")
        val optionChip: @Composable (String, Boolean, () -> Unit) -> Unit =
            { label, selected, onClick ->
                Box(
                    Modifier.clip(RoundedCornerShape(999.dp))
                        .background(if (selected) Accent
                            else Color.White.copy(alpha = 0.9f))
                        .border(1.dp, if (selected) Accent else AccentLight,
                            RoundedCornerShape(999.dp))
                        .clickable { onClick() }
                        .padding(horizontal = 16.dp, vertical = 9.dp)
                ) {
                    Text(label, fontSize = 14.sp,
                        color = if (selected) Color.White else Ink,
                        fontWeight = if (selected) FontWeight.Bold
                            else FontWeight.Normal)
                }
            }
        var chatFontScale by mutableStateOf(store.chatFontScale)
        var favorites by mutableStateOf(store.loadFavorites())
        var showFavorites by mutableStateOf(false)
        // 侧边栏自定义快捷区：用户自己加应用/脚本/命令，长按编辑删除排序
        var shortcuts by mutableStateOf(store.loadShortcuts())
        var shortcutEdit by mutableStateOf<SidebarShortcut?>(null)
        var showShortcutAdd by mutableStateOf(false)
        var shortcutKind by mutableStateOf("app")
        var shortcutTitle by mutableStateOf("")
        var shortcutTarget by mutableStateOf("")
        var shortcutArg by mutableStateOf("")
        var shortcutQuery by mutableStateOf("")
        var connectedApps by mutableStateOf(store.loadConnectedApps())
        var appAccessQuery by mutableStateOf("")
        // 应用接入全量列表后台枚举一次缓存，搜索只在内存过滤，
        // 不再每敲一个字在主线程走一遍 PackageManager
        var installedAppsCache by mutableStateOf<List<Pair<String, String>>>(emptyList())
        var installedAppsLoadedAt by mutableStateOf(-1)
        var multiSelect by mutableStateOf(false)
        var selectedMsgs by mutableStateOf<Set<Int>>(emptySet())
        // 气泡点击回调固定一份：以前每条气泡每次重组都新建两个 lambda，
        // 参数永远不相等，可见气泡全跟着重组；现在只传下标+同一回调
        fun onTimelineClick(i: Int) {
            if (multiSelect) selectedMsgs =
                if (i in selectedMsgs) selectedMsgs - i else selectedMsgs + i
        }
        fun onTimelineLongPress(i: Int) {
            val m = msgs.getOrNull(i) ?: return
            if (m.text.isBlank()) notice = "这条还没内容"
            else transferIndex = i
        }
        // Markdown 链接点击：网页走系统浏览器页（复用已登录状态），
        // 邮箱/电话交系统，其他协议不打开（解析层已只放行这几类）
        fun onMarkdownLink(url: String) {
            val lower = url.lowercase()
            when {
                lower.startsWith("http://") ||
                    lower.startsWith("https://") ->
                    if (!openCustomTab(url)) browserUrl = url
                lower.startsWith("mailto:") ||
                    lower.startsWith("tel:") ->
                    runCatching {
                        startActivity(android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            Uri.parse(url)))
                    }.onFailure { notice = "这个链接打不开" }
                else -> notice = "这个链接打不开"
            }
        }
        // Markdown 代码块复制：走同一剪贴板通路，敏感内容自动标记
        fun onMarkdownCopyCode(code: String) {
            notice = if (copyClip(code, "代码"))
                "代码已复制（含敏感内容，已标记敏感；用完记得清剪贴板）"
            else "代码已复制"
        }
        var nodeServerOn by mutableStateOf(NodeServer.running)
        var museLinkMode by mutableStateOf(store.museLinkMode)
        var museRelayRepo by mutableStateOf(store.museRelayRepo)
        var museRelayBusy by mutableStateOf(false)
        var showPairQr by mutableStateOf(false)
        // Muse/电脑专用对话页：平常不显示在列表，只从设备空间对应卡片点开
        var peerChat by mutableStateOf<String?>(null) // "muse" / "pc"
        var peerInput by mutableStateOf("")
        var peerBusy by mutableStateOf(false)
        var peerGen = 0
        var peerError by mutableStateOf("")
        fun openPeerChat(kind: String) {
            if (callActive) { notice = "通话中，先挂断再打开对话页"; return }
            peerChat = kind; peerInput = ""; peerError = ""
            settingsSection = "device"; showSettings = true
            showSidebar = false; nodeInboxTick++
        }
        // 在线/离线：以实测状态为准，不假装在线
        fun peerStatus(kind: String): Pair<Boolean, String> =
            if (kind == "muse") when {
                MuseRelay.isPaired(store) -> true to "在线 · 云端中转"
                MuseRelay.hasPairing(store) -> false to "离线 · 已扫码待同步"
                museLinkMode != "cloud" && nodeServerOn ->
                    true to "在线 · 局域网节点"
                else -> false to "离线 · 未连接，先扫码配对"
            } else when {
                System.currentTimeMillis() - store.pcRemoteOnlineAt < 90_000 ->
                    true to "在线 · 远程" + when (store.pcRoute) {
                        "lan" -> " · 局域网直连"
                        "p2p" -> " · 点对点直连"
                        "cloud" -> " · 云端中转"
                        else -> ""
                    }
                pcStatus.contains("已连通电脑端") -> true to "在线 · 局域网直连"
                PcRelay.isPaired(store) -> false to "离线 · 已配对，电脑未在线"
                pcAddress.isNotBlank() -> false to "离线 · 未连通"
                else -> false to "离线 · 未配对"
            }
        /** 停止等待 peer 回复：代次作废旧回调，对方可能仍在处理，结果进记录。 */
        fun stopPeerWait() {
            if (!peerBusy) return
            peerGen++; peerBusy = false
            peerError = "已停止等待（对方可能仍在处理，结果回来会显示在记录里）"
        }
        fun sendPeerChat() {
            val kind = peerChat ?: return
            val typed = peerInput.trim()
            // Muse 专用页同样可带图片/视频/文件附件，只发附件也行
            val hasAttach = kind == "muse" &&
                (pendingAttachData.isNotEmpty() ||
                    pendingImageData.isNotEmpty() ||
                    pendingFileText.isNotEmpty())
            if ((typed.isEmpty() && !hasAttach) || peerBusy) return
            // Muse 中转协议一次只带一个附件：多附件不静默丢，
            // 明说并保留待发，去主聊天可多附件一起发
            if (kind == "muse" && pendingAttRecords.size > 1) {
                peerError = "Muse 中转一次只能带一个附件（现在 " +
                    pendingAttRecords.size + " 个），附件没丢：" +
                    "点移除清掉重选一个，或回主聊天多附件一起发"
                return
            }
            val text = typed.ifEmpty {
                when {
                    pendingImageData.isNotEmpty() -> "看看这张照片"
                    pendingAttachMime.startsWith("video/") -> "看看这个视频"
                    else -> "看看这个文件"
                }
            }
            // 危险命令也直接发（带 confirmed），不弹确认
            doSendPeer(kind, text, true)
        }
        fun doSendPeer(kind: String, text: String, confirmed: Boolean) {
            val gen = ++peerGen
            peerInput = ""; peerError = ""; peerBusy = true
            // 附件在主线程先取走清掉，后台只拿这一份
            val attachment = if (kind == "muse") when {
                pendingAttachData.isNotEmpty() -> MuseRelay.Attachment(
                    pendingAttachName, pendingAttachMime,
                    pendingAttachSize, pendingAttachData)
                pendingImageData.isNotEmpty() -> MuseRelay.Attachment(
                    pendingImageName.ifBlank { "照片.jpg" }, "image/jpeg",
                    pendingImageData.length * 3L / 4,
                    pendingImageData.substringAfter(
                        "base64,", pendingImageData))
                // 主聊天添加的文本类文件切到 Muse 页也能真发：
                // 提取文字按文本附件走，不卡在待发条里
                pendingFileText.isNotEmpty() -> MuseRelay.Attachment(
                    pendingFileName.ifBlank { "文件.txt" }, "text/plain",
                    pendingFileText.toByteArray(Charsets.UTF_8).size.toLong(),
                    android.util.Base64.encodeToString(
                        pendingFileText.toByteArray(Charsets.UTF_8),
                        android.util.Base64.NO_WRAP))
                else -> null
            } else null
            if (attachment != null) clearPendingAttachments()
            AppExecutors.launch {
                val (ok, msg) = if (kind == "muse") {
                    if (museLinkMode == "cloud") {
                        if (!MuseRelay.hasPairing(store)) {
                            false to "Muse 还没连接：回设备空间扫码配对一次"
                        } else {
                            if (!MuseRelay.isPaired(store)) {
                                MuseRelay.sync(store)
                            }
                            MuseRelay.ask(store, text, { gen != peerGen },
                                onProgress = {
                                    runOnUiThread { nodeInboxTick++ }
                                }, attachment = attachment)
                        }
                    } else if (attachment != null) {
                        // 局域网节点队列带不了附件文件，明说不假装发了
                        false to "局域网模式发不了附件，切云端中转再发" +
                            "（附件已清掉，重新添加）"
                    } else {
                        // 局域网：进节点队列，Muse 连上取走回传
                        val id = System.currentTimeMillis().toString() +
                            "-" + (1000 +
                                java.security.SecureRandom().nextInt(9000))
                        MuseRelay.locked {
                            val arr = store.loadNodeInbox()
                            arr.put(JSONObject().put("id", id)
                                .put("type", "muse")
                                .put("text", text.take(8000))
                                .put("status", "待 Muse 处理")
                                .put("at", System.currentTimeMillis()))
                            store.saveNodeInbox(arr)
                        }
                        runOnUiThread { nodeInboxTick++ }
                        var got: String? = null
                        val deadline = System.currentTimeMillis() + 10 * 60_000L
                        while (got == null && gen == peerGen &&
                            System.currentTimeMillis() < deadline) {
                            Thread.sleep(1_000)
                            val inbox = store.loadNodeInbox()
                            for (i in 0 until inbox.length()) {
                                val t = inbox.optJSONObject(i) ?: continue
                                if (t.optString("id") == id &&
                                    t.optString("result").isNotEmpty()) {
                                    got = t.optString("result")
                                }
                            }
                            runOnUiThread { nodeInboxTick++ }
                        }
                        if (got != null) true to got
                        else false to "已进队列，等 Muse 连接后处理" +
                            if (nodeServerOn) "" else "（节点服务还没开）"
                    }
                } else {
                    PcRelay.sendCommand(store, "shell", text, confirmed) {
                        runOnUiThread { nodeInboxTick++ }
                    }
                }
                runOnUiThread {
                    if (gen != peerGen) return@runOnUiThread
                    peerBusy = false; nodeInboxTick++
                    if (!ok) {
                        peerError = msg
                        // 已进队列的不要回填，免得重复发同一条
                        val queued = msg.contains("队列") ||
                            msg.contains("还没回")
                        if (!queued && peerInput.isEmpty()) {
                            peerInput = text
                        }
                    }
                }
            }
        }
        // 代码插件编辑器（侧边栏→脚本与包）：导入/粘贴/模板都先进编辑器，
        // 看过代码点保存才添加，默认不自动执行、不自动启用
        var pluginToDelete by mutableStateOf<PluginManifest?>(null)
        var scriptDraftId by mutableStateOf<String?>(null)
        var scriptName by mutableStateOf("")
        var scriptVersion by mutableStateOf("1.0.0")
        var scriptSource by mutableStateOf("粘贴代码")
        var scriptDesc by mutableStateOf("")
        var scriptMatch by mutableStateOf("")
        var scriptCode by mutableStateOf("")
        var scriptTestResult by mutableStateOf("")
        var scriptBusy by mutableStateOf(false)
        var callActive by mutableStateOf(false)
        var callStatus by mutableStateOf("")
        var callGen by mutableStateOf(0)
        // 通话看屏：开着时问到当前页面就截一次当前屏给模型，
        // 切到别的应用边找边问，不用自己截图；不问页面不截。
        var callScreenOn by mutableStateOf(false)
        // 通话识别连续失败次数：没听清自动再听，退避拉长防空转；
        // 不再失败几次就停下等点继续，只有长时间没声音才自动挂。
        var callErrStreak = 0
        var callLastErrCode = 0
        var callLastSoundAt = 0L
        var callSilenceWarned = false
        // 通话里待语音确认的只有可能扣费的生成：念清后说「确认执行」
        // 才真跑，说「取消」或改说别的就作废；其他工具通话里直接办
        var pendingCallTool: Pair<Tool, String>? = null
        var pendingCallHeard = ""
        // 通话多工具队列等确认时暂停：剩余/已出结果存这里续跑
        var pendingCallQueueActive = false
        var pendingCallDirectLabel = ""
        var pendingCallQueueRest: List<ToolQueueItem> = emptyList()
        var pendingCallQueueResults: List<ToolQueueResult> = emptyList()
        // 切到别的应用时悬浮胶囊刷听到的字/回答尾巴的节流时间
        var callOverlaySyncAt = 0L
        // 语音胶囊：应用内识别，识别文字实时进临时气泡，不弹大框
        var voiceListening by mutableStateOf(false)
        var voicePartial by mutableStateOf("")
        var voiceForCall by mutableStateOf(false)
        var voiceDraftActive by mutableStateOf(false)
        // 对话页：侧边栏一页一条，点进对应对话，长按删除/重命名
        // 启动不解析全部对话页挡首帧：先空列表，首帧后后台刷新补上
        // （侧边栏打开时本来也会后台刷新，当前对话 msgs 已单独加载）
        var chatPages by mutableStateOf<List<ChatPage>>(emptyList())
        var currentChatId by mutableStateOf(store.currentChatId)
        var chatPageMenu by mutableStateOf<ChatPage?>(null)
        var chatRenameTarget by mutableStateOf<ChatPage?>(null)
        var chatRenameText by mutableStateOf("")
        var chatDeleteTarget by mutableStateOf<ChatPage?>(null)
        // 侧边栏对话搜索：标题+正文一起搜，点结果打开那页
        var chatSearchQuery by mutableStateOf("")
        // 历史窗口：先只显最近 60 条，滚到顶再往前加载 60 条；
        // 下标一律用全量 msgs 下标（窗口起点偏移），多选/长按不错位
        var historyVisibleCount by mutableStateOf(60)
        fun historyStart(): Int =
            (msgs.size - historyVisibleCount).coerceAtLeast(0)
        /** 历史列表最后一项的列表下标（更早提示行占 1 项，extra=流式气泡）。 */
        fun historyListLastIndex(extra: Int = 0): Int {
            val start = historyStart()
            val header = if (start > 0) 1 else 0
            return (header + (msgs.size - start) - 1 + extra)
                .coerceAtLeast(0)
        }
        // 首次启动三步引导：没看过才弹，可跳过；设置→通用可重看
        var showOnboarding by mutableStateOf(!store.onboardingSeen)
        var onboardingStep by mutableStateOf(0)
        // 保存失败/空间不足提示：轮询 Store.lastSaveError 显示，可点掉
        var saveErrorText by mutableStateOf("")
        // 模型测试延迟：profileId -> 本次耗时毫秒；测试全部结果按耗时排序展示
        var modelTestLatencyMs by mutableStateOf<Map<String, Long>>(emptyMap())
        var modelTestAllResults by
            mutableStateOf<List<Triple<String, String, Long>>>(emptyList())
        lateinit var shortcutImportLauncher:
            ManagedActivityResultLauncher<Array<String>, Uri?>
        // 识别回调先占位、函数声明完再赋值（先用后声明编译不过）
        var onVoicePartial: (String) -> Unit = {}
        var onVoiceFinal: (String) -> Unit = {}
        var onVoiceError: (String) -> Unit = {}
        var onVoiceSound: () -> Unit = {}
        val voiceRecognizer = InAppRecognizer(this@MainActivity,
                onPartial = { onVoicePartial(it) },
                onFinal = { onVoiceFinal(it) },
                onError = { onVoiceError(it) },
                onErrorCode = { callLastErrCode = it },
                onSound = { onVoiceSound() })
        var contextBypassChars by mutableStateOf(0)
        var base by mutableStateOf(store.baseUrl)
        var key by mutableStateOf(store.apiKey)
        var model by mutableStateOf(store.model)
        // 多模型配置：列表/当前/名称/思考程度，切换后整套刷新，不串配置
        var profiles by mutableStateOf(store.profiles())
        var currentProfileId by mutableStateOf(store.currentProfile().id)
        var profileName by mutableStateOf(store.profileName)
        var thinking by mutableStateOf(store.thinkingLevel)
        var showTopMenu by mutableStateOf(false)
        var useLocal by mutableStateOf(store.useLocalModel)
        var useMuse by mutableStateOf(store.useMuseModel)
        // 对话页顶部一键切 Muse 网页：记住切入前是不是本地模型，
        // 切回时原样恢复。网页直接嵌在对话界面，不走 GitHub 中转，
        // 登录一次记住（与 Muse 网页入口共用登录状态）
        var museReturnLocal by mutableStateOf(false)
        // 内嵌网页的 WebView 切走再切回复用同一实例，不重加载页面；
        // 只存引用不进 Compose 状态，导航可用性单独记
        var museWebRef: WebView? = null
        var museWebCanBack by mutableStateOf(false)
        // Muse 页稳定性（2026-12-16 真机白屏、对话框消失）：
        // 加载/出错状态驱动舞台上的小提示，代次变化强制重建 WebView
        var museWebLoading by mutableStateOf(false)
        var museWebError by mutableStateOf("")
        var museWebGeneration by mutableStateOf(0)
        var museWebMicRequest: android.webkit.PermissionRequest? = null
        lateinit var museWebFileLauncher:
            ManagedActivityResultLauncher<android.content.Intent,
                androidx.activity.result.ActivityResult>
        lateinit var museWebMicPermission:
            ManagedActivityResultLauncher<String, Boolean>
        var localName by mutableStateOf(store.localModelName)
        var localTick by mutableStateOf(0)
        var localBusyId by mutableStateOf("")
        var localDownloadGen = 0
        var localProgress by mutableStateOf(0)
        var modelTestBusyId by mutableStateOf("")
        var modelTestGen = 0
        var modelTestAllGen = 0
        var modelTestAllActive by mutableStateOf(false)
        var modelTestResult by mutableStateOf("")
        // 服务商模型列表（AP1 同步模型）：拉真实 ID 点选，不手填展示名
        var modelListBusy by mutableStateOf(false)
        var modelListGen = 0
        var modelListCall: Call? = null
        var modelList by mutableStateOf<List<Pair<String, String>>>(emptyList())
        // 拉列表时一并读到的每个模型上下文（id -> tokens），列表里直接显示
        var modelContexts by mutableStateOf<Map<String, Long>>(emptyMap())
        // 拉取模型列表弹窗：列表不在参数页内嵌展开，弹窗里选完关闭回填
        var showModelListWindow by mutableStateOf(false)
        var modelListQuery by mutableStateOf("")
        // 拉取后自动识别能用的：id -> checking / ok / fail:原因 / needkey:原因
        var modelAvail by mutableStateOf<Map<String, String>>(emptyMap())
        var modelAvailOnlyUsable by mutableStateOf(true)
        var modelAvailBusy by mutableStateOf(false)
        var modelAvailDone by mutableStateOf(0)
        var modelAvailTotal by mutableStateOf(0)
        // 代次作废旧检测（改地址/密钥、重新拉取、点停止）；缓存同地址+同密钥的结论不重复测
        var modelAvailGen = 0
        val modelAvailCache = mutableMapOf<String, String>()
        val modelAvailCalls: MutableList<Call> =
            java.util.Collections.synchronizedList(mutableListOf())
        // AP1 式模型选择：顶部供应商胶囊过滤；添加供应商图标网格+一页表单
        var topProvider by mutableStateOf("")
        var showProviderPicker by mutableStateOf(false)
        // 模型页窗口化：打开的供应商窗口（供应商名）、参数编辑窗口、本地模型窗口
        var modelProviderWindow by mutableStateOf<String?>(null)
        var showModelEditWindow by mutableStateOf(false)
        var showLocalModelWindow by mutableStateOf(false)
        var draftPreset by mutableStateOf<ModelPreset?>(null)
        var draftName by mutableStateOf("")
        var draftBase by mutableStateOf("")
        var draftKey by mutableStateOf("")
        var draftModel by mutableStateOf("")
        var draftVoice by mutableStateOf("")
        var draftAdvanced by mutableStateOf(false)
        var draftTestBusy by mutableStateOf(false)
        var draftTestResult by mutableStateOf("")
        var channelTick by mutableStateOf(0)
        var rootBusy by mutableStateOf(false)
        var voiceAutoSendText by mutableStateOf<String?>(null)
        var browserUrl by mutableStateOf<String?>(null)
        var profileToDelete by mutableStateOf<ModelProfile?>(null)
        var autoRead by mutableStateOf(store.autoRead)
        // 说话声音弹窗：通话条点 ♪ 打开，通话中也能调语速/声音
        var showVoiceSettings by mutableStateOf(false)
        var voiceSettingsPausedCall = false
        // 功能模型绑定：展开选哪一角色 + 变更计数（Store 不是
        // Compose 状态，靠计数触发重组刷新解析结果）
        var modelRolePicker by mutableStateOf<ModelRole?>(null)
        var modelRoleTick by mutableStateOf(0)
        // 自动记忆：本机清单，用户可看可删
        var memories by mutableStateOf(store.loadMemories())
        var autoMemoryOn by mutableStateOf(store.autoMemory)
        var memoryToDelete by mutableStateOf<MemoryItem?>(null)
        var showClearMemories by mutableStateOf(false)
        // 限定词：记忆界面内分区自由增删改，不另开设置页
        var qualifiers by mutableStateOf(store.loadQualifiers())
        var qualifierInput by mutableStateOf("")
        var qualifierEditingId by mutableStateOf<String?>(null)
        var qualifierScopePick by mutableStateOf(QualifierScope.ALL)
        var qualifierImpPick by mutableStateOf(
            QualifierImportance.PREFER)
        var qualifierExpPick by mutableStateOf(QualifierExpiry.LONG)
        // notice 序号：同文案重复赋值也续时（进度条反复报同一句不被旧计时关掉）
        private val noticeState = mutableStateOf("")
        var noticeSeq by mutableStateOf(0)
        var notice: String
            get() = noticeState.value
            set(value) { noticeState.value = value; noticeSeq++ }
        // 检查更新状态单独存：离开设置页再回来还看得到进度/结果，
        // 不只靠 notice 胶囊（胶囊会自动消失）
        var updateStatus by mutableStateOf("")
        var updateChecking by mutableStateOf(false)
        var updateGen = 0
        // 提醒弹窗：关了到点只发普通通知，不全屏/不横幅弹窗
        var reminderPopupOn by mutableStateOf(store.reminderPopup)
        // 上下文占用：已用按当前区对话估算，上限只认当前模型
        // 实测 contextTokens；Muse/本地/没测过上限未知，不编百分比
        // AppState 不是 @Composable，派生值一律 derivedStateOf
        // （读到的状态变了才重算），不能用 remember
        val contextMsgs by derivedStateOf {
            if (zone == "work")
                workPages.firstOrNull { it.id == openWorkId }?.context
                    ?: emptyList()
            else msgs
        }
        val contextUsedTokens by derivedStateOf {
            ContextBudget.estimatedTokens(contextMsgs)
        }
        val contextLimitTokens by derivedStateOf {
            if (useMuse || useLocal) 0L else
                profiles.firstOrNull { it.id == currentProfileId }
                    ?.caps?.contextTokens ?: 0L
        }
        val contextRatio by derivedStateOf {
            if (contextLimitTokens > 0L)
                contextUsedTokens.toFloat() /
                    contextLimitTokens.toFloat()
            else null
        }
        val contextUsageText by derivedStateOf { when {
            useMuse -> "上下文：Muse 网页自己管，本机不估算"
            contextLimitTokens > 0L -> {
                val pct = contextUsedTokens * 100.0 /
                    contextLimitTokens.toDouble()
                val pctText = if (pct < 10.0)
                    "%.1f".format(java.util.Locale.US, pct)
                else pct.toInt().toString()
                "上下文已用约 " +
                    ContextBudget.tokenText(contextUsedTokens) +
                    " / " + ContextBudget.tokenText(contextLimitTokens) +
                    " token（" + pctText + "%）"
            }
            else -> "上下文已用约 " +
                ContextBudget.tokenText(contextUsedTokens) +
                " token · 上限未知（测能力后显示百分比）"
        } }
        // 待发照片：相机/相册选好先附上，发送时随这句话一起给图片模型
        // 或 Muse；只存内存不落历史
        var pendingImageName by mutableStateOf("")
        var pendingImageData by mutableStateOf("")
        // 待发附件（视频/文件，发给 Muse）：原始字节 base64，只存内存；
        // 普通模型发不了，发送时明说先切 Muse，附件保留不丢
        var pendingAttachName by mutableStateOf("")
        var pendingAttachMime by mutableStateOf("")
        var pendingAttachData by mutableStateOf("")
        var pendingAttachSize by mutableStateOf(0L)
        // 待发文件文字（文本/Word/Excel/PPT/压缩包在本机提取）：
        // 选好先挂在输入框上方，写一句要求再发送；以前选完立刻
        // 分析、非文本直接拒绝，用户看起来就是无法添加文件
        var pendingFileName by mutableStateOf("")
        var pendingFileText by mutableStateOf("")
        var pendingFileSize by mutableStateOf(0L)
        // 个别文件管理器只报 octet-stream：按扩展名补 MIME，
        // 图片才不会被当二进制文件挡住
        fun guessMime(name: String, mime: String?): String {
            if (!mime.isNullOrBlank() &&
                mime != "application/octet-stream") return mime
            val ext = name.substringAfterLast('.', "").lowercase()
            return android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(ext)
                ?: mime ?: "application/octet-stream"
        }
        // 待发附件的结构化记录（多附件：照片+多份提取文件可共存；
        // 二进制附件单槽新替旧）。发送时随消息存盘，重启还在
        var pendingAttRecords by mutableStateOf<List<MsgAttachment>>(
            emptyList())
        fun clearPendingAttachments() {
            pendingImageName = ""; pendingImageData = ""
            pendingAttachName = ""; pendingAttachMime = ""
            pendingAttachData = ""; pendingAttachSize = 0L
            pendingFileName = ""; pendingFileText = ""; pendingFileSize = 0L
            pendingAttRecords = emptyList()
        }
        fun upsertPendingRecord(att: MsgAttachment,
                                replaceKinds: Set<String>) {
            pendingAttRecords = mergePendingAttachments(
                pendingAttRecords, att, replaceKinds)
        }
        // 账号两类：每类一个应用内登录入口，密钥加密存
        var acctType by mutableStateOf("github")
        var acctId by mutableStateOf(store.accountId("github"))
        var acctServer by mutableStateOf(store.accountServer("github"))
        var acctSecret by mutableStateOf("")
        // 备份到/恢复自三选一分别记；没选过按现状默认：已配对 Muse 优先，
        // 已填令牌走 GitHub 兜底，都没有默认 Muse 中转引导扫码（新用户不填令牌）
        val defaultBackupRoute =
            if (MuseRelay.hasPairing(store) ||
                !store.accountConfigured("github")) "muse" else "github"
        var backupTarget by mutableStateOf(store.backupTarget.ifEmpty { defaultBackupRoute })
        var restoreSource by mutableStateOf(store.restoreSource.ifEmpty { defaultBackupRoute })
        // 本地文件备份：先打包加密，再让用户选保存位置，取消就明说未备份
        var pendingLocalEnvelope by mutableStateOf("")
        var backupPw by mutableStateOf(store.backupPassword)
        var cloudAutoDays by mutableStateOf(store.cloudAutoDays)
        var cloudStatus by mutableStateOf(store.cloudLastStatus)
        var cloudBusy by mutableStateOf(false)
        // 恢复门闩的界面镜像：store.isRestoring() 不是 Compose
        // 状态，靠这个触发重组禁用发送键；真判断仍查 store
        var restoreBusy by mutableStateOf(false)
        var showRestoreConfirm by mutableStateOf(false)
        var acctBusy by mutableStateOf(false)
        var showClearAcctConfirm by mutableStateOf(false)
        // 停止后才回来的工具结果先寄存，等当前任务结束再贴出来，不打乱正在流式的回复
        var deferredMsg by mutableStateOf<String?>(null)
        var deferredTrace = ""
        var deferredWorkId by mutableStateOf<Long?>(null)
        var deferredRestoreEpoch = 0L
        // 正在跑的重任务对应的工作页：停止/取消/迟到结果都要回写这一页，状态才一致
        var activeWorkId by mutableStateOf<Long?>(null)
        val capabilities by derivedStateOf {
            capabilityTick; resumeTick
            CapabilityScanner.scan(this@MainActivity, tools, accountCapabilityNotes(store))
        }
        // 任务日志重启不丢：恢复 + 变更即存本地
        init {
            TaskLog.restore(store.loadTaskLog())
            TaskLog.onChange = { store.saveTaskLog(it) }
            TaskLearning.restore(parseLearning(store.loadLearning()))
            TaskLearning.onChange = { store.saveLearning(learningJson(it)) }
        }
        val listState = LazyListState()

        // 切换/添加/复制/删除/恢复配置后，把界面字段整套换成当前配置
        fun refreshModelState() {
            cancelModelListFetch()
            profiles = store.profiles()
            currentProfileId = store.currentProfile().id
            profileName = store.profileName
            base = store.baseUrl; key = store.apiKey
            model = store.model; voiceModel = store.voiceModel
            thinking = store.thinkingLevel
            useLocal = store.useLocalModel; useMuse = store.useMuseModel
            localName = store.localModelName
            modelTestResult = ""; modelList = emptyList(); modelContexts = emptyMap(); showModelListWindow = false
            modelListQuery = ""
            modelAvailGen++; modelAvail = emptyMap(); modelAvailBusy = false
            modelAvailDone = 0; modelAvailTotal = 0
            synchronized(modelAvailCalls) {
                modelAvailCalls.forEach { runCatching { it.cancel() } }
                modelAvailCalls.clear()
            }
            // 切模型不改变工具/通道/账号能力，不失效能力缓存、不触发重扫，
            // 切换只换配置字段，立刻响应
        }

        // 关参数编辑窗口：没在检测/拉取就丢弃未保存的改动、回到已保存值；
        // 正在检测/拉取只关窗口不刷新，结果照常记到配置卡上。
        fun closeModelEditWindow() {
            if (modelTestBusyId.isNotEmpty() || modelListBusy) {
                showModelEditWindow = false
                notice = "窗口已关，检测/拉取还在跑，结果记在模型卡上"
            } else {
                refreshModelState()
                showModelEditWindow = false
            }
        }

        // 切入 Muse 网页（对话页顶部胶囊/选模型弹窗共用）：
        // 网页直接显示在对话界面，不扫码、不配对、不走 GitHub 中转；
        // 第一次在网页里登录一次，之后记住不用每次登
        fun switchToMuseChat() {
            if (callActive) { notice = "通话中，先挂断再切 Muse 网页"; return }
            if (busy) { notice = "正忙着，先点停止再切换"; return }
            if (useMuse) return
            museReturnLocal = useLocal
            store.useMuseModel = true; store.useLocalModel = false
            useMuse = true; useLocal = false
            zone = "chat"; openWorkId = null
            showSettings = false; peerChat = null
            notice = "已切到 Muse 网页，直接在下面聊；" +
                "登录一次会记住，点顶部胶囊切回普通模型"
        }

        // 切回普通模型：切入前用本地模型就回本地，否则回当前云端配置
        fun switchBackFromMuse() {
            if (busy) { notice = "正忙着，先点停止再切换"; return }
            if (!useMuse) return
            store.useMuseModel = false; useMuse = false
            if (museReturnLocal) {
                store.useLocalModel = true; useLocal = true
                notice = "已切回本地模型"
            } else {
                notice = "已切回普通模型：" +
                    model.ifBlank { profileName }
            }
        }

        /**
         * 恢复门闩开/关（三条恢复路线共用）：下载+解密+import
         * 全程包住，期间发送被拦、旧回复落盘被 epoch 作废。
         * 门闩认线程：begin/end/import 必须同在主线程（import
         * 同线程重入），下载/解密放后台线程；end 换线程会被
         * 门闩忽略、卡死到进程重启，所以收尾一律回主线程关。
         * 抢不到（已有恢复在跑）返回 null 并明说，不并发恢复。
         */
        fun beginRestoreGate(): Long? {
            val token = store.beginRestore()
            if (token == null) {
                cloudStatus = "已有恢复正在进行，未开始这次恢复；" +
                    "等恢复完成后再试"
            } else {
                restoreBusy = true
            }
            return token
        }

        fun endRestoreGate(token: Long) {
            store.endRestore(token)
            restoreBusy = false
        }

        /**
         * 发送时记的 epoch 已失效（期间恢复过/正在恢复）：
         * 旧回复/旧结果丢弃并明说，不 append 不落盘，
         * 不盖恢复后的记录。返回 true=已丢弃，调用方收尾。
         */
        fun discardStaleReply(epoch: Long,
                              what: String = "旧回复"): Boolean {
            if (store.canWriteAfterRestore(epoch)) return false
            clearStreaming(); speaker.stop()
            notice = "恢复备份后，恢复前的" + what +
                "已丢弃，未写入恢复后的记录；需要的话重新发一次"
            traceStep("恢复前的" + what + "已丢弃，未落盘")
            return true
        }

        // 恢复成功后整套刷新界面状态；三条恢复路线共用，不各写一份。
        // 必须在主线程调用（改 Compose 状态），且调用方已
        // beginRestoreGate 包住下载/解密、收尾 endRestoreGate。
        fun applyRestoredBackup(plain: String): String {
            if (!store.importBackup(plain)) {
                return "备份包校验失败，未覆盖本地数据"
            }
            store.backupPassword = backupPw
            theme = store.theme
            wallpaperMode = store.wallpaperMode
            wallpaperBlur = store.wallpaperBlur
            wallpaperDim = store.wallpaperDim
            appearanceTick++
            pcAddress = store.pcAddress
            msgs = store.loadHistory()
            historyVisibleCount = 60
            chatPages = store.loadChatPages()
            currentChatId = store.currentChatId
            workPages = store.loadWorkPages()
            TaskLog.restore(store.loadTaskLog())
            TaskLearning.restore(parseLearning(store.loadLearning()))
            refreshModelState()
            autoRead = store.autoRead
            memories = store.loadMemories()
            qualifiers = store.loadQualifiers()
            shortcuts = store.loadShortcuts()
            DesktopWidget.refresh(this@MainActivity)
            connectedApps = store.loadConnectedApps()
            favorites = store.loadFavorites()
            autoMemoryOn = store.autoMemory
            reminderPopupOn = store.reminderPopup
            cloudAutoDays = store.cloudAutoDays
            if (store.backupTarget.isNotEmpty()) {
                backupTarget = store.backupTarget
            }
            if (store.restoreSource.isNotEmpty()) {
                restoreSource = store.restoreSource
            }
            // 恢复后整套 UI 状态重读：终端/字号/连接/草稿等不留恢复前旧值
            terminalMode = store.terminalMode
            terminalTimeout = store.terminalTimeoutSec
            chatFontScale = store.chatFontScale
            museLinkMode = store.museLinkMode
            museRelayRepo = store.museRelayRepo
            pcPairCode = store.pcPairCode
            pcLinkMode = store.pcLinkMode
            deviceNameInput = store.deviceName
            cloudStatus = store.cloudLastStatus
            nodeServerOn = NodeServer.running
            openWorkId = null; peerChat = null
            draftPreset = null; draftName = ""; draftBase = ""
            draftKey = ""; draftModel = ""; draftVoice = ""
            modelTestLatencyMs = emptyMap()
            modelTestAllResults = emptyList()
            updateStatus = ""; localTick++; channelTick++
            acctId = store.accountId(acctType)
            acctServer = store.accountServer(acctType)
            acctSecret = ""
            // 刚恢复完别让自动备份立刻拿旧数据覆盖云端
            store.cloudLastAt = System.currentTimeMillis()
            PluginRegistry.clearAll()
            BuiltinPlugins.registerAll(this@MainActivity, 145)
            CapabilityScanner.invalidate()
            capabilityTick++
            return "已一键恢复，密钥如失效请重填"
        }

        fun openScriptEditor(cp: CodePlugin?) {
            scriptDraftId = cp?.id ?: ""
            scriptName = cp?.name ?: ""
            scriptVersion = cp?.version ?: "1.0.0"
            scriptSource = cp?.source ?: "粘贴代码"
            scriptDesc = cp?.description ?: ""
            scriptMatch = cp?.matchWords?.joinToString("，") ?: ""
            scriptCode = cp?.code ?: ""
            scriptTestResult = ""
        }

        fun draftCodePlugin(): CodePlugin = CodePlugin(
            scriptDraftId?.ifEmpty { CodePluginStore.newId() }
                ?: CodePluginStore.newId(),
            scriptName.trim().take(40),
            scriptVersion.trim().take(20).ifEmpty { "1.0.0" },
            scriptSource, scriptDesc.trim().take(120),
            scriptMatch.split(",", "，").map { it.trim().take(40) }
                .filter { it.isNotEmpty() }.take(10),
            scriptCode)

        fun saveScriptDraft() {
            val draft = draftCodePlugin()
            when {
                draft.name.isEmpty() -> { notice = "脚本名字要填，未添加"; return }
                draft.code.isBlank() -> { notice = "代码是空的，未添加"; return }
                PluginRegistry.manifests().any {
                    it.name == draft.name && it.id != draft.id } -> {
                    notice = "已有同名脚本/包，换个名字，未添加"; return
                }
            }
            scriptBusy = true
            ScriptEngine.validate(this@MainActivity, draft.code) { check ->
                scriptBusy = false
                if (!check.ok) { notice = check.text; return@validate }
                val existing = BuiltinPlugins.codePlugins(store)
                    .firstOrNull { it.id == draft.id }
                if (existing != null) {
                    val wasEnabled = PluginRegistry.isEnabled(draft.id)
                    PluginRegistry.unregister(draft.id)
                    val (m, plugin) = BuiltinPlugins.codePack(draft)
                    val r = PluginRegistry.register(m, plugin, 48)
                    if (!r.ok) {
                        val (om, oplugin) = BuiltinPlugins.codePack(existing)
                        PluginRegistry.register(om, oplugin, 48)
                        PluginRegistry.setEnabled(draft.id, wasEnabled)
                        notice = r.text + "，旧代码保留未改"
                        return@validate
                    }
                    BuiltinPlugins.saveCodePlugins(store,
                        BuiltinPlugins.codePlugins(store)
                            .map { if (it.id == draft.id) draft else it })
                    PluginRegistry.setEnabled(draft.id, wasEnabled)
                    notice = "已保存代码插件「" + draft.name + "」"
                } else if (BuiltinPlugins.codePlugins(store).size >= 50) {
                    notice = "代码插件已满 50 个，先删一个再添加，未添加"
                    return@validate
                } else {
                    val (m, plugin) = BuiltinPlugins.codePack(draft)
                    val r = PluginRegistry.register(m, plugin, 48)
                    if (!r.ok) { notice = r.text; return@validate }
                    BuiltinPlugins.saveCodePlugins(store,
                        BuiltinPlugins.codePlugins(store) + draft)
                    // 导入/新建默认不启用，用户看过代码自己打开开关
                    PluginRegistry.setEnabled(draft.id, false)
                    store.setPluginDisabled(draft.id, true)
                    store.setPluginRemoved(draft.id, false)
                    notice = "已添加代码插件「" + draft.name +
                        "」，默认未启用，打开开关后可用"
                }
                scriptDraftId = null
                CapabilityScanner.invalidate(); capabilityTick++
            }
        }

        fun testScriptDraft() {
            if (busy || pending != null) {
                scriptTestResult = "正忙着，办完再测试"; return
            }
            val draft = draftCodePlugin()
            if (draft.code.isBlank()) {
                scriptTestResult = "代码是空的，未运行"; return
            }
            scriptBusy = true; scriptTestResult = "正在测试运行…"
            ScriptEngine.validate(this@MainActivity, draft.code) { check ->
                if (!check.ok) {
                    scriptBusy = false; scriptTestResult = check.text
                    return@validate
                }
                AppExecutors.launch {
                    Stop.reset()
                    val r = ScriptEngine.run(
                        this@MainActivity, draft, "测试")
                    runOnUiThread {
                        scriptBusy = false
                        scriptTestResult = (if (r.ok) "测试成功：" else "测试失败：") + r.text
                    }
                }
            }
        }

        // 工作页上下文同步时保住前导：前导是工作区对话的引用头，不能被最近消息冲掉
        fun workContext(old: List<Msg>): List<Msg> {
            val recent = msgs.filter { m -> m.text.isNotBlank() }.takeLast(59)
            val preamble = old.firstOrNull {
                it.role == "system" && it.text.startsWith(ContextBudget.PREAMBLE_PREFIX)
            } ?: msgs.firstOrNull {
                it.role == "system" && it.text.startsWith(ContextBudget.PREAMBLE_PREFIX)
            }
            return if (preamble == null || recent.any { it.text == preamble.text }) recent
            else listOf(preamble) + recent
        }
        fun syncWorkPageById(id: Long?) {
            if (id == null) return
            workPages = workPages.map {
                if (it.id == id) it.copy(context = workContext(it.context)) else it
            }
            store.saveWorkPages(workPages)
        }
        // 工作页 id 不撞车：同一毫秒连建两页也不会互相串页/误删
        fun nextWorkId(): Long =
            maxOf(System.currentTimeMillis(), (workPages.maxOfOrNull { it.id } ?: 0L) + 1L)
        fun cleanTitle(text: String): String =
            text.replace(Regex("\\s+"), " ").trim().take(18).ifEmpty { "工作页" }

        // 大文件分段：云端 3 段并发汇总、本地逐段，再合并；明说覆盖范围，停止立即停
        fun summarizePlan(plan: LargeFilePlan, fromWork: Boolean = false,
                          instruction: String = "",
                          epoch: Long = store.restoreEpoch(),
                          attachments: List<MsgAttachment> = emptyList(),
                          fromVoice: Boolean = false) {
            if (busy) { notice = "正忙着，等这一件办完再分析文件"; return }
            // 切段期间恢复过：旧文件分析作废，不往恢复后的历史里写
            if (discardStaleReply(epoch, "文件分析")) return
            Stop.reset()
            // 任务开始领停止令牌：并发分段/一次性调用都传它，
            // 停了又发新任务时旧段结果作废，不执行时现领冒充
            val stopToken = Stop.token()
            busy = true; activity = "正在分析文件…"; zone = "chat"; showSettings = false
            traceBegin("收到文件「" + plan.name + "」，" + plan.coverageText() +
                if (instruction.isBlank()) "" else "；要求：" + instruction.take(80))
            msgs = msgs + Msg("user",
                (if (instruction.isBlank()) "分析文件「${plan.name}」"
                 else instruction + "\n[附文件：" + plan.name + "]"),
                at = System.currentTimeMillis(),
                attachments = attachments.ifEmpty {
                    listOf(MsgAttachment(name = plan.name,
                        mime = attachmentMimeForName(plan.name),
                        source = "extracted",
                        ref = "extracted-text")) }) +
                Msg("assistant", "正在分析：${plan.coverageText()}…")
            store.saveHistory(msgs)
            // 在工作区发起的文件分析是重任务：同样建工作页跟踪，不只聊天区有一条
            if (fromWork) {
                val page = WorkPage.create(
                    id = nextWorkId(), title = cleanTitle("分析文件「${plan.name}」"),
                    context = workContext(emptyList())
                )
                activeWorkId = page.id
                workPages = (listOf(page) + workPages).take(50)
                store.saveWorkPages(workPages)
                openWorkId = page.id
            }
            val summaries = mutableListOf<String>()
            // 已完成段数：并发时 summaries 要等全段回来才填，
            // 进度/失败文案用这个数，不报 0 段假装没进展
            var doneSegments = 0
            // 已失败收尾：并发迟到的进度回调不许覆盖失败消息
            var segmentFailed = false
            fun fail(err: String) {
                if (segmentFailed) return
                segmentFailed = true
                if (discardStaleReply(epoch, "文件分析结果")) {
                    busy = false; activeWorkId = null; return
                }
                busy = false; speaker.stop()
                val wid = activeWorkId; activeWorkId = null
                val failMsg = assistantMsg(
                    err + "（已完成 $doneSegments/${plan.segments.size} 段，未假装分析完）",
                    "分析未完成：" + err)
                // 合并阶段占位已摘掉走流式气泡；分段阶段占位还在 msgs 里
                msgs = if (streamingActive) msgs + failMsg
                    else msgs.dropLast(1) + failMsg
                clearStreaming()
                store.saveHistory(msgs); syncWorkPageById(wid)
            }
            fun finishAnalysis(reply: String) {
                busy = false
                if (discardStaleReply(epoch, "文件分析回复")) {
                    activeWorkId = null; return
                }
                if (Stop.stopped) { speaker.stop(); fail("已停止"); return }
                val wid = activeWorkId; activeWorkId = null
                // 语音发起的这一轮回复自动朗读（自动播报关也读），
                // 打字发起只认自动播报开关
                if (autoRead || fromVoice) speaker.flush()
                else speaker.stop()
                clearStreaming()
                msgs = msgs + assistantMsg(
                    if (reply.isNotBlank()) reply
                    else "分析没返回内容" +
                        if (summaries.isEmpty()) "，换个模型再试"
                        else "，各段要点：\n" + summaries.joinToString("\n"),
                    if (reply.isNotBlank()) "分析完成，回复已生成"
                    else "分析没返回内容")
                val ok = reply.isNotBlank()
                TaskLog.log("分析文件「${plan.name}」 -> " + if (ok) "成功" else "失败")
                TaskLearning.record("大文件分析", plan.name, ok, plan.coverageText())
                store.saveHistory(msgs); syncWorkPageById(wid)
            }
            fun merge() {
                if (discardStaleReply(epoch, "文件分析回复")) {
                    busy = false; activeWorkId = null; return
                }
                traceStep(if (plan.isLarge)
                    "调用模型（" + model + "）合并 " + summaries.size + " 段要点"
                    else "调用模型（" + model + "）直接分析全文")
                val replyBuf = StringBuilder()
                // 摘掉进度占位，合并回复走流式气泡逐片刷，不换整个列表
                msgs = msgs.dropLast(1)
                beginStreaming("assistant", "正在分析：${plan.coverageText()}…")
                // 短文件一遍直接分析，不分段也不合并，省一次调用
                val prompt = if (plan.isLarge) LargeFileSegmenter.mergePrompt(
                    plan, summaries.map { it.take(350) }, instruction
                ) else LargeFileSegmenter.directPrompt(plan, instruction)
                streamChat(store, tools, listOf(Msg("user", prompt)), heavy = true,
                    onChunk = { chunk ->
                        // 恢复后旧分析的流式片不再上屏/朗读，
                        // 收尾时 discardStaleReply 明说丢弃
                        if (store.canWriteAfterRestore(epoch)) {
                            replyBuf.append(chunk)
                            if (activity != "正在回复…")
                                activity = "正在回复…"
                            if ((autoRead || fromVoice) &&
                                !Stop.stopped)
                                speaker.feed(chunk)
                            streamingText = replyBuf.toString()
                        }
                    },
                    onDone = { finishAnalysis(replyBuf.toString()) },
                    onErr = { fail(it) },
                    onToolCall = { _ -> fail("模型想调用工具而不是汇总，已停") })
            }
            fun step(i: Int) {
                if (Stop.stopped) { fail("已停止"); return }
                if (i >= plan.segments.size) { merge(); return }
                var reply = ""
                traceStep("调用模型（" + model + "）分析第 " + (i + 1) +
                    "/" + plan.segments.size + " 段")
                streamChat(store, tools,
                    listOf(Msg("user",
                        LargeFileSegmenter.segmentPrompt(plan, plan.segments[i],
                            instruction))),
                    heavy = true,
                    onChunk = { reply += it },
                    onDone = {
                        if (discardStaleReply(epoch, "文件分析结果")) {
                            busy = false; activeWorkId = null
                        } else if (Stop.stopped) fail("已停止") else {
                            if (reply.isBlank()) {
                                fail("第 " + (i + 1) + " 段模型没返回，分析未完成")
                                return@streamChat
                            }
                            summaries += reply
                            doneSegments = summaries.size
                            traceStep("第 " + summaries.size + "/" +
                                plan.segments.size + " 段分析完成")
                            msgs = msgs.dropLast(1) + Msg(
                                "assistant",
                                "正在分析：已完成 ${summaries.size}/${plan.segments.size} 段…"
                            )
                            step(i + 1)
                        }
                    },
                    onErr = { fail(it) },
                    onToolCall = { _ -> fail("模型想调用工具而不是汇总，已停") })
            }
            // 云端模型：3 段并发汇总（OneShotChat 一次性调用，
            // 不拿单飞的 streamChat 并发互相顶掉）；本地模型
            // 不能并发，保留上面 step 逐段。合并仍走 merge 流式。
            fun stepConcurrent() {
                traceStep("调用" +
                    store.resolveModelRole(ModelRole.SUMMARY)
                        .statusText() + "并发分析 " +
                    plan.segments.size + " 段（3 段同时）")
                AppExecutors.launch {
                    try {
                        val done = LargeFileRunner.summarizeSegments(
                            plan, instruction, parallelism = 3,
                            token = stopToken,
                            onProgress = { doneCount, total ->
                                traceStep("第 " + doneCount + "/" + total +
                                    " 段分析完成")
                                runOnUiThread {
                                    // 已停止/已失败收尾：迟到进度不覆盖
                                    // 停止/失败消息，也不串进新任务
                                    if (segmentFailed ||
                                        Stop.isStopped(stopToken) ||
                                        !store.canWriteAfterRestore(epoch))
                                        return@runOnUiThread
                                    doneSegments = doneCount
                                    msgs = msgs.dropLast(1) + Msg(
                                        "assistant",
                                        "正在分析：已完成 $doneCount/$total 段…")
                                }
                            }) { prompt ->
                            // 分段汇总是总结活：吃总结模型绑定/自动选
                            OneShotChat.summarize(store, prompt, stopToken)
                        }
                        runOnUiThread {
                            // 点了停止：停止钮已就地收尾占位，
                            // 这里静默作废，不再补一条失败消息
                            if (Stop.isStopped(stopToken))
                                return@runOnUiThread
                            summaries += done
                            doneSegments = plan.segments.size
                            merge()
                        }
                    } catch (e: LargeFileSegmentException) {
                        runOnUiThread {
                            if (!Stop.isStopped(stopToken))
                                fail(e.message ?: "分析未完成")
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            if (!Stop.isStopped(stopToken))
                                fail(ErrorText.of(e, "模型没返回"))
                        }
                    }
                }
            }
            when {
                !plan.isLarge -> merge()
                store.useLocalModel -> step(0)
                else -> stepConcurrent()
            }
        }

        fun analyzeText(name: String, text: String,
                        instruction: String = "",
                        epoch: Long = store.restoreEpoch(),
                        attachments: List<MsgAttachment> = emptyList(),
                        fromVoice: Boolean = false) {
            if (text.isBlank()) { notice = "文件是空的，没什么可分析"; return }
            if (store.isRestoring()) {
                notice = "正在恢复备份，未开始分析；恢复完成后再发"
                return
            }
            if (busy) { notice = "正忙着，等这一件办完再分析文件"; return }
            if (pending != null) { notice = "先确认或取消当前工具，再分析文件"; return }
            val fromWork = zone == "work"
            // 切段在后台做，大文件不卡界面
            AppExecutors.launch {
                val plan = LargeFileSegmenter.plan(name, text)
                runOnUiThread {
                    summarizePlan(plan, fromWork, instruction, epoch,
                        attachments, fromVoice)
                }
            }
        }

        /**
         * 聊天添加文件：选好先挂待发，不立刻分析、不因扩展名拒绝。
         * 图片走看图；文本/Word/Excel/PPT/EPUB/zip 本机提取文字，
         * 发送时带用户的要求一起分析；提取不到的二进制原样待发，
         * 发送时明说普通模型读不了、去 Muse 页发，附件不丢。
         */
        fun attachChatFile(uri: Uri) {
            AppExecutors.launch {
                try {
                    var name = uri.lastPathSegment
                        ?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                        ?: "未命名文件"
                    var size = -1L
                    // 个别文件管理器给的 Uri 查不到元数据但流能读：
                    // 查名失败不挡添加，文件名退回 Uri 尾段
                    runCatching {
                        contentResolver.query(uri, null, null, null, null)?.use { c ->
                            if (c.moveToFirst()) {
                                val ni = c.getColumnIndex(
                                    OpenableColumns.DISPLAY_NAME)
                                val si = c.getColumnIndex(OpenableColumns.SIZE)
                                if (ni >= 0) name = c.getString(ni) ?: name
                                if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                            }
                        }
                    }
                    val mime = guessMime(name,
                        runCatching { contentResolver.getType(uri) }
                            .getOrNull())
                    if (mime.startsWith("image/")) {
                        attachImage(uri, name); return@launch
                    }
                    if (size > LargeFileSegmenter.MAX_FILE_BYTES) {
                        runOnUiThread {
                            notice = "「" + name + "」超过 20MB，拆小一点再添加"
                        }
                        return@launch
                    }
                    var tooLarge = false
                    val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = stream.read(buf)
                            if (n < 0) break
                            if (out.size() + n >
                                LargeFileSegmenter.MAX_FILE_BYTES) {
                                tooLarge = true; break
                            }
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    } ?: throw IllegalStateException("打不开这个文件")
                    if (tooLarge) {
                        runOnUiThread {
                            notice = "「" + name + "」超过 20MB，拆小一点再添加"
                        }
                        return@launch
                    }
                    val extracted = FileTextExtractor.extract(name, mime, bytes)
                    if (extracted != null && extracted.text.isNotBlank()) {
                        runOnUiThread {
                            // 多附件：提取文件可多份累加，不清照片；
                            // 二进制附件与提取文件互斥（发送链路不同）
                            pendingAttachName = ""; pendingAttachMime = ""
                            pendingAttachData = ""; pendingAttachSize = 0L
                            pendingAttRecords = pendingAttRecords
                                .filter { it.source != "picker" ||
                                    it.kind == "image" }
                            val first = pendingFileText.isEmpty()
                            pendingFileName = if (first) name
                                else pendingFileName + "、" + name
                            pendingFileText = if (first) extracted.text
                                else pendingFileText +
                                    "\n\n[附文件「" + name + "」内容]\n" +
                                    extracted.text
                            pendingFileSize += bytes.size.toLong()
                            upsertPendingRecord(MsgAttachment(
                                name = name, mime = mime,
                                sizeBytes = bytes.size.toLong(),
                                source = "extracted",
                                ref = "extracted-text:" +
                                    extracted.text.length + "字"),
                                emptySet())
                            notice = "已添加文件「" + name +
                                "」（共 " + pendingAttRecords.size +
                                " 个附件），写一句要求再发送" +
                                if (extracted.truncated)
                                    "（文字太长，只取前一部分）" else ""
                        }
                    } else if (extracted != null) {
                        runOnUiThread {
                            notice = "「" + name + "」是空的，没什么可添加"
                        }
                    } else {
                        // PDF/视频/二进制：原样待发，不冒充普通模型能读
                        val data = android.util.Base64.encodeToString(
                            bytes, android.util.Base64.NO_WRAP)
                        runOnUiThread {
                            pendingAttachName = name
                            pendingAttachMime = mime
                            pendingAttachData = data
                            pendingAttachSize = bytes.size.toLong()
                            upsertPendingRecord(MsgAttachment(
                                name = name, mime = mime,
                                sizeBytes = bytes.size.toLong(),
                                source = "picker", ref = "inline:" + mime),
                                setOf("video", "audio", "file"))
                            notice = "已添加文件「" + name +
                                "」；普通模型读不了这类文件，" +
                                "去设备空间 Muse 对话页发送，或换文本/Word/Excel"
                        }
                    }
                } catch (_: Exception) {
                    runOnUiThread {
                        notice = "这个文件读不了：换一个文件，或先复制到「下载」文件夹再选"
                    }
                }
            }
        }

        // 语音输入/通话共用应用内识别：不拉起系统识别大白框，
        // 识别文字实时进临时气泡，胶囊浮在对话页报状态；说完自动
        // 发出，忙/等确认不误发，失败不发
        fun clearVoiceDraft() {
            // 草稿在流式气泡里，不进 msgs；只清自己的草稿，不动回复流
            if (voiceDraftActive && streamingRole == "user") clearStreaming()
            voiceDraftActive = false
            voicePartial = ""
        }
        fun beginListening(forCall: Boolean) {
            clearVoiceDraft()
            voiceForCall = forCall
            voicePartial = ""
            voiceListening = true
            beginStreaming("user", "🎤 正在听…")
            voiceDraftActive = true
            speaker.stop()
            voiceRecognizer.start()
        }
        fun cancelListening() {
            voiceRecognizer.cancel()
            voiceListening = false
            clearVoiceDraft()
        }
        // 通话中开声音调节：先停听，免得试听被录进去当指令；
        // 关弹窗等试听念完自动接着听，不用再点继续听
        fun openVoiceSettings() {
            if (callActive && voiceListening) {
                cancelListening()
                voiceSettingsPausedCall = true
            }
            showVoiceSettings = true
        }
        fun previewVoiceSettings(): String =
            if (busy && callActive)
                "正在回复，先不试听打断；设置已保存，下一句按新声音念"
            else speaker.previewVoice()
        fun closeVoiceSettings() {
            showVoiceSettings = false
            if (voiceSettingsPausedCall) {
                voiceSettingsPausedCall = false
                if (callActive && !busy)
                    callListenAfterSpeech("试听一句")
            }
        }
        lateinit var micPermission: ManagedActivityResultLauncher<String, Boolean>
        // 权限引导专用：只申请不顺带干活，申请完明说结果
        lateinit var micGuidePermission: ManagedActivityResultLauncher<String, Boolean>
        lateinit var notifPermission: ManagedActivityResultLauncher<String, Boolean>
        // 语音输入入口在输入框右键：空输入时是麦克风，听的时候再点取消
        fun startVoice() {
            if (voiceListening && !callActive) cancelListening()
            // 回复中也能语音补充：开始听就停播报防回声，识别完走合并发送
            else if (busy && callActive) notice = "通话中直接说话就行"
            else if (!VoiceInput.available(this@MainActivity)) {
                notice = VoiceInput.unavailableText()
            } else if (checkSelfPermission(
                    android.Manifest.permission.RECORD_AUDIO
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                beginListening(false)
            } else {
                micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
            }
        }

        fun markCallSound() {
            if (!callActive) return
            callLastSoundAt = System.currentTimeMillis()
            callSilenceWarned = false
            // 不在这里清失败计数：环境噪音/半句识别也会触发有声音，
            // 清了退避永远拉不长、识别坏了空转；真听懂一句才清（callSend）
        }
        fun syncCallSurfaces(status: String = callStatus) {
            if (!callActive) return
            FloatingDotService.updateCallOverlay(callScreenOn, status)
            CallKeepAliveService.update(this@MainActivity, callScreenOn, status)
        }
        // 切到别的应用边找边问时，悬浮胶囊也要看得见听到了什么、
        // 回答到哪了，只报状态用户没法判断听对没有。节流刷胶囊，
        // 通知栏不跟着高频刷新。
        fun syncCallOverlayText(text: String) {
            if (!callActive || text.isBlank()) return
            val now = System.currentTimeMillis()
            if (now - callOverlaySyncAt < 700L) return
            callOverlaySyncAt = now
            FloatingDotService.updateCallOverlay(callScreenOn,
                text.takeLast(60))
        }
        /**
         * 开关通话看屏。开之前先确认有截屏通道（根/Shizuku/无障碍任一，
         * 有根环境也算，截的时候会静默恢复）；没有就明说不开假开关。
         * 切到别的应用靠悬浮小胶囊+前台服务保活，没悬浮窗权限也能截，
         * 只是切出去没有小胶囊，通知栏还能挂断。
         */
        fun setCallScreen(on: Boolean): Boolean {
            if (!on) {
                callScreenOn = false
                callStatus = "看屏关了，接着听…"
                syncCallSurfaces()
                return true
            }
            val ready = CallScreenCapture.channelReady() ||
                ChannelPolicy.rootEnvironmentPresent(this@MainActivity)
            if (!ready) {
                callScreenOn = false
                val msg = "看屏开不了：截当前屏需要根、Shizuku、无障碍任一，" +
                    "去设置→权限开启一条"
                callStatus = msg; notice = msg
                syncCallSurfaces(msg)
                return false
            }
            callScreenOn = true
            val overlayOk = FloatingDotService.showCallOverlay(
                this@MainActivity, true, "看屏开 · 切出去边找边问",
                onToggleScreen = {
                    runOnUiThread { if (callActive) setCallScreen(!callScreenOn) }
                },
                onHangup = { runOnUiThread { endCall() } })
            callStatus = if (overlayOk)
                "看屏开：切到要看的应用，问这个页面就行"
            else "看屏开：没悬浮窗权限，切出去没有小胶囊，通知栏可挂断"
            syncCallSurfaces()
            return true
        }
        fun isCallScreenQuestion(text: String): Boolean {
            val s = text.replace(Regex("[\\s，。！？、,.!?]"), "")
            // 明确指当前画面的说法才截屏：「这个模型怎么样」这类闲聊
            // 带「这个」不该误截（慢、还白白把屏幕发给模型）
            val strong = listOf(
                "这页", "页面", "屏幕", "按钮", "在哪", "哪里", "怎么点",
                "点哪个", "选哪个", "选哪", "这是什么", "这是啥",
                "写着", "写了什么", "显示什么", "读一下", "念一下",
                "帮我看看", "帮我找", "找不到", "看一下这个",
                "看看这个", "这个页面", "当前页面", "现在这个页面",
                "上面那个", "下面那个", "左边那个", "右边那个",
                "下一步点", "下一步怎么", "怎么操作", "卡住了",
                "什么意思", "这个呢", "这里呢")
            if (strong.any { it in s }) return true
            // 弱提示要带疑问/指向才算：这个/这里 + 呢/吗/怎么/哪
            val weak = listOf("这个", "这里", "上面", "下面", "左边", "右边")
            val asking = listOf("呢", "吗", "怎么", "哪", "什么", "帮我")
            return weak.any { it in s } && asking.any { it in s }
        }
        /**
         * 长时间没声音才自动挂：5 分钟没指令/没声音先提醒一次，
         * 再 30 秒没声音挂断。忙着办/正在念不计时，答完重新给满 5 分钟。
         */
        fun scheduleCallSilenceCheck(gen: Int) {
            android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed({
                    if (!callActive || gen != callGen) return@postDelayed
                    val now = System.currentTimeMillis()
                    if (busy || speaker.isSpeaking()) {
                        // 忙着办/正在念不计时；已提醒过的把计时顶在
                        // 提醒点上，提醒念完后给满 30 秒，不念一半挂断
                        callLastSoundAt = if (callSilenceWarned)
                            now - 270_000L else now
                    } else {
                        val silentMs = now - callLastSoundAt
                        when {
                            silentMs >= 300_000L -> {
                                endCall()
                                notice = "通话 5 分钟没声音，已自动挂断"
                                return@postDelayed
                            }
                            silentMs >= 270_000L && !callSilenceWarned -> {
                                callSilenceWarned = true
                                val msg = "还在吗？30 秒没声音我就先挂了"
                                callStatus = msg
                                syncCallSurfaces(msg)
                                if (voiceListening) cancelListening()
                                if (!Stop.stopped) {
                                    speaker.feed(msg); speaker.flush()
                                }
                                callListenAfterSpeech(msg)
                            }
                        }
                    }
                    scheduleCallSilenceCheck(gen)
                }, 10_000L)
        }

        // 实时通话一直听：听一句→直达/模型回→念完→自动再听，循环到挂断。
        // 工具调用、模型报错、没听清都不许停在「点继续听」等用户点——
        // 只有没权限这类重试没用的才停下；长时间没声音才自动挂。
        fun callListen() {
            if (!callActive || busy || voiceListening) return
            if (!VoiceInput.available(this@MainActivity)) {
                callStatus = VoiceInput.unavailableText(); return
            }
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                callStatus = "没给麦克风权限，通话用不了，去设置→权限引导开启"
                return
            }
            callStatus = if (callScreenOn) "看屏中 · 听你说…" else "听你说…"
            syncCallSurfaces()
            beginListening(true)
        }
        // 延迟再听：带代次，挂断/重开通话后旧的延迟不许在新通话里冒出来双开听
        fun callRelisten(delayMs: Long, status: String) {
            if (!callActive) return
            callStatus = status
            syncCallSurfaces(status)
            val gen = callGen
            android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed({
                    if (callActive && gen == callGen && !busy &&
                        !voiceListening) callListen()
                }, delayMs)
        }
        // 念完再听：真查播报队列空了才开听（不按字数猜时长），
        // 播报引擎坏了/没念就立刻接着听；最长等兜底防队列状态卡住永远不开听
        fun callListenAfterSpeech(spoken: String) {
            if (!callActive) return
            callStatus = "说完了，接着听…"
            syncCallSurfaces()
            val gen = callGen
            val deadline = System.currentTimeMillis() +
                (3000L + spoken.length * 320L).coerceAtMost(30000L)
            fun check() {
                if (!callActive || gen != callGen || busy ||
                    voiceListening) return
                if (!speaker.isSpeaking() ||
                    System.currentTimeMillis() > deadline) {
                    speaker.stop(); callListen()
                } else {
                    android.os.Handler(android.os.Looper.getMainLooper())
                        .postDelayed({ check() }, 350L)
                }
            }
            android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed({ check() }, 450L)
        }
        // 通话里念一句短的再接着听（工具结果/提示），长文只念开头，气泡里看全文
        fun callSpeakThenListen(text: String) {
            val spoken = text.take(240)
            if (!Stop.stopped) { speaker.feed(spoken); speaker.flush() }
            callListenAfterSpeech(spoken)
        }
        // 通话里真执行一个工具：直接跑（危险也直接）；只有可能扣费的
        // 生成念清后等说「确认执行」，禁止的明说不跑。
        // 结果念出来然后自动接着听，绝不停在等点继续。
        fun callRunTool(tool: Tool, argText: String, heard: String,
                        confirmed: Boolean = false,
                        direct: Boolean = false) {
            // 任务入口领停止令牌（callSend 已 Stop.reset 开新任务；
            // 等确认时不执行，确认后重新进这里领新令牌），
            // 不在执行那一刻现领，防旧任务顶新令牌复活
            val stopToken = Stop.token()
            when {
                gateDecision(tool) == GateDecision.REFUSED -> {
                    val msg = "「${tool.name}」属于禁止操作，Aperio 不执行。接着听"
                    msgs = msgs + Msg("assistant", msg)
                    store.saveHistory(msgs)
                    callSpeakThenListen(msg)
                }
                gateDecision(tool) == GateDecision.NEED_CONFIRM &&
                    !confirmed -> {
                    val desc = tool.describe(argText)
                    // 没配好/没说清这类确认了也办不了的，直接明说不绕确认
                    if (desc.startsWith("现在没有能") ||
                        desc.startsWith("还没说清")) {
                        msgs = msgs + Msg("assistant", desc)
                        store.saveHistory(msgs)
                        callSpeakThenListen(desc)
                        return
                    }
                    pendingCallTool = tool to argText
                    pendingCallHeard = heard
                    val msg = desc + "\n确认请说「确认执行」，取消请说「取消」。"
                    msgs = msgs + Msg("assistant", msg)
                    store.saveHistory(msgs)
                    callStatus = "可能扣费，等你说确认执行 / 取消"
                    syncCallSurfaces()
                    callSpeakThenListen(msg)
                }
                else -> {
                    busy = true
                    activity = "通话中，" + toolActionLabel(tool, argText)
                    callStatus = toolActionLabel(tool, argText)
                    syncCallSurfaces()
                    val gen = callGen
                    // 长工具进度（生成视频等）刷到胶囊，不干等
                    val unlisten = ToolProgress.listen { text ->
                        runOnUiThread {
                            if (callActive && gen == callGen) {
                                activity = text
                                callStatus = text
                                syncCallSurfaces(text)
                            }
                        }
                    }
                    AppExecutors.launch {
                        val r = runToolSafely(tool, this@MainActivity, argText, stopToken)
                        runOnUiThread {
                            unlisten()
                            busy = false
                            if (!callActive || gen != callGen)
                                return@runOnUiThread
                            TaskLog.log("$heard -> " +
                                if (r.ok) "成功" else "失败")
                            TaskLearning.record(tool.name, heard, r.ok, r.text)
                            // 直达标注只进记录，念的时候不念标注
                            msgs = msgs + Msg("assistant",
                                (if (direct) FakeToolCallGuard.directLabel(
                                    tool.name, r.ok) else "") + r.text)
                            store.saveHistory(msgs)
                            callSpeakThenListen(r.text)
                        }
                    }
                }
            }
        }
        /**
         * 通话里多工具逐个真办：顺序跑、结果汇总念出来接着听；
         * 支付类确认暂停队列念清等说「确认执行」，取消只作废那件、
         * 其余照跑；挂断/停止中断剩余并在汇总里明说。
         */
        fun callRunToolQueue(items: List<ToolQueueItem>, heard: String,
                             confirmedFirst: Boolean = false,
                             priorResults: List<ToolQueueResult> =
                                 emptyList(),
                             directLabel: String =
                                 pendingCallDirectLabel) {
            pendingCallDirectLabel = directLabel
            if (items.isEmpty() && priorResults.isEmpty()) {
                val msg = "没有工具结果，未执行。接着听"
                msgs = msgs + Msg("assistant", msg)
                store.saveHistory(msgs)
                callSpeakThenListen(msg)
                return
            }
            pendingCallQueueActive = true
            busy = true
            val total = priorResults.count { it.first.isNotEmpty() } +
                items.size
            activity = "通话中，准备逐个调用 " + total + " 个工具…"
            callStatus = activity
            syncCallSurfaces()
            val gen = callGen
            val stopToken = Stop.token()
            var doneCount = priorResults.count { it.first.isNotEmpty() }
            val unlisten = ToolProgress.listen { text ->
                runOnUiThread {
                    if (callActive && gen == callGen) {
                        activity = text
                        callStatus = text
                        syncCallSurfaces(text)
                    }
                }
            }
            AppExecutors.launch {
                val outcome = runToolQueueSequential(
                    this@MainActivity, items, token = stopToken,
                    confirmedFirst = confirmedFirst,
                    priorResults = priorResults,
                    isAborted = {
                        Stop.isStopped(stopToken) ||
                            gen != callGen || !callActive },
                    onProgress = { tool, arg, index, all ->
                        traceStep("（" + index + "/" + all + "）" +
                            toolActionLabel(tool, arg).removeSuffix("…") +
                            "（" + tool.nameEn + "），参数：" + arg.take(100))
                        runOnUiThread {
                            if (callActive && gen == callGen) {
                                activity = "通话中，（" + index + "/" +
                                    all + "）" + toolActionLabel(tool, arg)
                                callStatus = activity
                                syncCallSurfaces()
                            }
                        }
                    },
                    onEach = { tool, _, r ->
                        traceStep("工具「" + tool.name + "」（" + tool.nameEn +
                            "）" + if (r.ok) "完成" else
                            "失败：" + r.text.take(100))
                        TaskLog.log(heard + " -> " +
                            if (r.ok) "成功" else "失败")
                        TaskLearning.record(tool.name, heard, r.ok, r.text)
                        doneCount++
                        val label = toolDoneLabel(tool, r.ok,
                            doneCount, total)
                        runOnUiThread {
                            if (callActive && gen == callGen) {
                                activity = "通话中，" + label
                                callStatus = label
                                syncCallSurfaces(label)
                            }
                        }
                    },
                    onNeedConfirm = { item, rest, results ->
                        traceStep("调用「" + item.tool.name + "」（" +
                            item.tool.nameEn + "）可能扣费，等你确认" +
                            if (rest.isNotEmpty())
                                "（后面还有 " + rest.size + " 个）" else "")
                        runOnUiThread {
                            pendingCallQueueRest = rest
                            pendingCallQueueResults = results
                            pendingCallTool = item.tool to item.arg
                            pendingCallHeard = heard
                            busy = false
                            val msg = FakeToolCallGuard
                                .doneCountsText(results) +
                                item.tool.describe(item.arg) +
                                "\n确认请说「确认执行」，取消请说「取消」" +
                                if (rest.isNotEmpty())
                                    "，后面还有 " + rest.size + " 件照办。"
                                else "。"
                            msgs = msgs + Msg("assistant", msg)
                            store.saveHistory(msgs)
                            callStatus = "可能扣费，等你说确认执行 / 取消"
                            syncCallSurfaces()
                            if (callActive && gen == callGen)
                                callSpeakThenListen(msg)
                        }
                    })
                runOnUiThread {
                    unlisten()
                    if (outcome.paused) return@runOnUiThread
                    pendingCallQueueActive = false
                    pendingCallQueueRest = emptyList()
                    pendingCallQueueResults = emptyList()
                    busy = false
                    val summary = FakeToolCallGuard.queueLabel(
                        pendingCallDirectLabel,
                        outcome.results.count {
                            it.first.isNotEmpty() && it.second },
                        outcome.results.count {
                            it.first.isNotEmpty() && !it.second }) +
                        formatToolQueueResults(outcome.results)
                    pendingCallDirectLabel = ""
                    msgs = msgs + Msg("assistant", summary)
                    store.saveHistory(msgs)
                    // 已挂断就只留记录不念；还在通话念汇总接着听
                    if (callActive && gen == callGen)
                        callSpeakThenListen(summary)
                }
            }
        }
        fun callModel(heard: String,
                      screen: CallScreenCapture.Result? = null) {
            if (!callActive) return
            // 看屏选模型：通话模型能看图就用它；不能就用主模型看图；
            // 都看不了图只带屏幕文字，绝不把截图发给纯聊天模型假装看过。
            val voiceVision = if (store.voiceModel.isBlank())
                ModelCapabilities.UNKNOWN else ModelToolSupport.guessBadges(
                    store.baseUrl, store.voiceModel)
                    .firstOrNull { it.first == "看图" }?.second
                    ?: ModelCapabilities.UNKNOWN
            val mainVision = store.currentCapabilities().vision
            var imageUri = ""
            var modelOverride = store.voiceModel
            if (screen != null && screen.imageDataUri.isNotEmpty() &&
                !store.useLocalModel) {
                when {
                    store.voiceModel.isNotBlank() &&
                        voiceVision == ModelCapabilities.YES ->
                        imageUri = screen.imageDataUri
                    mainVision == ModelCapabilities.YES ||
                        (mainVision == ModelCapabilities.UNKNOWN &&
                            ModelToolSupport.guessBadges(
                                store.baseUrl, store.model)
                                .firstOrNull { it.first == "看图" }?.second ==
                                ModelCapabilities.YES) -> {
                        imageUri = screen.imageDataUri
                        modelOverride = ""
                    }
                    // 看图能力没实测、名字也看不出来：只带屏幕文字，
                    // 不把截图硬发给 glm-4-flash 这类纯聊天模型等报错；
                    // 在模型页点检测能力测出看图✓后自动带图。
                }
            }
            val screenHint = if (screen == null) "" else buildString {
                append("用户打开了通话看屏，附的是他问这句时当前手机屏幕")
                append(if (imageUri.isNotEmpty()) "截图" else "文字")
                append("。他边找边问，只根据当前画面回答，指出点哪里、")
                append("下一步做什么，短句口语化；看不清或画面里没有就明说，")
                append("不要编。")
                if (screen.packageName.isNotBlank()) {
                    append("当前应用包名：").append(screen.packageName).append("。")
                }
                if (screen.screenText.isNotBlank()) {
                    append("屏幕文字：").append(screen.screenText.take(3000))
                } else if (imageUri.isEmpty()) {
                    append("这次没拿到屏幕文字。")
                }
                if (imageUri.isEmpty() && screen.imageDataUri.isNotEmpty()) {
                    append("当前模型看不了图，只能按屏幕文字答；")
                    append("需要看图请他切 glm-4v-flash 这类看图模型。")
                }
            }
            callStatus = if (screen != null) "看着当前屏，想一想…" else "想一想…"
            syncCallSurfaces()
            busy = true; activity = "通话中，正在想…"
            beginStreaming("assistant")
            val replyBuf = StringBuilder()
            streamChat(store, tools, msgs,
                contextHint = listOf(
                    HeardText.MODEL_HINT,
                    if (store.autoMemory)
                        AutoMemory.hintForModel(heard, store.loadMemories())
                    else "",
                    "现在是实时通话，回复要念出来：先给结论，" +
                        "最多两句、约60字说清，口语化，不要列表、" +
                        "符号、抱歉套话和祝愉快之类收尾；" +
                        "用户明确要求详细时才展开。",
                    screenHint
                ).filter { it.isNotBlank() }.joinToString(" "),
                imageDataUri = imageUri,
                modelOverride = modelOverride,
                qualifierScope = QualifierScope.VOICE,
                onChunk = { chunk ->
                    replyBuf.append(chunk)
                    if (!Stop.stopped) speaker.feed(chunk)
                    val reply = replyBuf.toString()
                    streamingText = reply
                    syncCallOverlayText(reply)
                },
                onDone = {
                    busy = false
                    val reply = replyBuf.toString()
                    // 流式气泡一次性并入历史；已挂断/已打断也并，不留悬空状态
                    clearStreaming()
                    if (reply.isNotBlank())
                        msgs = msgs + Msg("assistant", reply)
                    if (!callActive) {
                        if (reply.isNotBlank()) store.saveHistory(msgs)
                        return@streamChat
                    }
                    if (voiceListening) {
                        if (reply.isNotBlank()) store.saveHistory(msgs)
                        return@streamChat // 已打断并在听，不抢
                    }
                    if (Stop.stopped) {
                        speaker.stop()
                        if (reply.isNotBlank()) store.saveHistory(msgs)
                        callRelisten(350L, "已打断，接着听…")
                        return@streamChat
                    }
                    speaker.flush()
                    if (reply.isBlank()) {
                        msgs = msgs +
                            Msg("assistant", "没听清或模型没返回，再说一次")
                    }
                    store.saveHistory(msgs)
                    callListenAfterSpeech(reply)
                },
                onErr = { err ->
                    busy = false
                    clearStreaming()
                    if (!callActive || voiceListening) return@streamChat
                    speaker.stop()
                    msgs = msgs + Msg("assistant", err)
                    store.saveHistory(msgs)
                    // 模型报错也自动接着听，用户换一句就能重试，不停住
                    callRelisten(900L, err + "，接着听，你再说一次")
                },
                onToolCall = { calls ->
                    busy = false
                    val reply = replyBuf.toString()
                    clearStreaming()
                    if (!callActive || voiceListening) {
                        if (reply.isNotBlank()) {
                            msgs = msgs + Msg("assistant", reply)
                            store.saveHistory(msgs)
                        }
                        return@streamChat
                    }
                    speaker.stop()
                    // 模型挑的工具在通话里逐个真办（几个都办），
                    // 办完念汇总接着听；不认识/禁止的记失败不吞其余。
                    // 带 tool_calls 的前言若已声称办成（预先假报），
                    // 丢弃不落盘，只留真结果汇总
                    if (reply.isNotBlank() &&
                        !FakeToolCallGuard.looksLike(reply, heard) &&
                        !FakeToolCallGuard
                            .containsCompletionClaim(reply, heard))
                        msgs = msgs + Msg("assistant", reply)
                    callRunToolQueue(
                        toolQueueItemsFromCalls(tools, calls, heard), heard)
                })
        }
        fun callSend(heard: String) {
            if (!callActive) return
            // 通话里说的长期事实/指令也记，和打字同一套记忆；
            // 延后批量提取，只入队不堵通话回复
            if (autoMemoryOn) DeferredMemoryExtractor.enqueue(
                this@MainActivity, heard) { memories = it }
            markCallSound()
            callErrStreak = 0 // 真听懂一句才清失败退避
            Stop.reset()
            // 「再说一遍」重念播报磁带原句，不绕模型重新生成
            // （重答可能变样还慢）；待确认时也能重念确认词，
            // 待确认项留着，念完接着等确认/取消
            if (EchoFilter.isReplayRequest(heard)) {
                val tape = SpokenTape.lastRound(
                    System.currentTimeMillis())
                msgs = msgs + Msg("user", heard)
                if (tape.isNotEmpty() && speaker.replayLast()) {
                    msgs = msgs + Msg("assistant",
                        "好，再说一遍：\n" + tape.joinToString(""))
                    store.saveHistory(msgs)
                    callListenAfterSpeech(tape.joinToString(""))
                } else {
                    val msg = "刚才没念过什么，没得重念，你直接问吧。接着听"
                    msgs = msgs + Msg("assistant", msg)
                    store.saveHistory(msgs)
                    callSpeakThenListen(msg)
                }
                return
            }
            val clean = heard.replace(Regex("[\\s，。！？、,.!?]"), "")
            // 待语音确认：说「确认执行」真跑，说「取消」作废，
            // 改说别的就取消待确认、按新的一句办，不把人困在确认里
            pendingCallTool?.let { (tool, argText) ->
                val confirmWords = setOf("确认", "执行吧", "就这样",
                    "生成吧", "开始吧", "好的确认", "确认吧")
                val cancelWords = listOf("取消", "不要了", "算了", "别了",
                    "不用了", "停止")
                when {
                    clean.startsWith("确认执行") || clean in confirmWords -> {
                        pendingCallTool = null
                        msgs = msgs + Msg("user", heard)
                        store.saveHistory(msgs)
                        if (pendingCallQueueActive) {
                            // 确认后从确认项接着逐个跑剩余队列
                            val rest = pendingCallQueueRest
                            val results = pendingCallQueueResults
                            pendingCallQueueRest = emptyList()
                            pendingCallQueueResults = emptyList()
                            callRunToolQueue(
                                listOf(ToolQueueItem.Run(tool, argText)) +
                                    rest, pendingCallHeard,
                                confirmedFirst = true,
                                priorResults = results)
                        } else {
                            callRunTool(tool, argText, pendingCallHeard,
                                confirmed = true)
                        }
                        return
                    }
                    cancelWords.any { clean == it || clean.startsWith(it) } -> {
                        pendingCallTool = null
                        msgs = msgs + Msg("user", heard)
                        store.saveHistory(msgs)
                        if (pendingCallQueueActive) {
                            // 取消只作废确认项，其余照样逐个跑
                            val rest = pendingCallQueueRest
                            val results = pendingCallQueueResults +
                                ToolQueueResult(tool.name, false,
                                    "已取消「" + tool.name + "」，未执行")
                            pendingCallQueueRest = emptyList()
                            pendingCallQueueResults = emptyList()
                            callRunToolQueue(rest, pendingCallHeard,
                                priorResults = results)
                        } else {
                            val msg = "已取消「${tool.name}」，未执行。接着听"
                            msgs = msgs + Msg("assistant", msg)
                            store.saveHistory(msgs)
                            callSpeakThenListen(msg)
                        }
                        return
                    }
                    else -> {
                        pendingCallTool = null
                        msgs = msgs + Msg("assistant",
                            "刚才待确认的「${tool.name}」已取消，未执行" +
                                if (pendingCallQueueActive &&
                                    pendingCallQueueRest.isNotEmpty())
                                    "，队列里剩余 " +
                                        pendingCallQueueRest.size +
                                        " 件也一并作废"
                                else "")
                        pendingCallQueueActive = false
                        pendingCallQueueRest = emptyList()
                        pendingCallQueueResults = emptyList()
                        store.saveHistory(msgs)
                        // 落到下面按新的一句正常办
                    }
                }
            }
            // 语音开关看屏：说打开/关闭就真开关，不绕模型猜
            val wantScreenOff = listOf("关闭看屏", "关掉看屏", "别看屏幕",
                "不要看屏幕", "停止看屏").any { it in clean }
            val wantScreenOn = !wantScreenOff && listOf(
                "打开看屏", "开启看屏", "看我屏幕", "看着屏幕",
                "边找边问", "看当前屏幕", "你能看屏幕吗", "能看我屏幕吗"
            ).any { it in clean }
            msgs = msgs + Msg("user", heard)
            store.saveHistory(msgs)
            if (wantScreenOff) {
                setCallScreen(false)
                val msg = "看屏关了，接着听，你说下一句"
                msgs = msgs + Msg("assistant", msg)
                store.saveHistory(msgs)
                callSpeakThenListen(msg)
                return
            }
            if (wantScreenOn) {
                val ok = setCallScreen(true)
                val msg = if (ok)
                    "看屏开了。切到你要看的应用，问我这个页面就行，我边看边答"
                else callStatus
                msgs = msgs + Msg("assistant", msg)
                store.saveHistory(msgs)
                callSpeakThenListen(msg)
                return
            }
            val screenQuestion = callScreenOn && isCallScreenQuestion(heard)
            // 直达优先：现在几点了/打开应用这类本机就能办，不绕模型，
            // 更不会模型调个工具就停住等点继续；问当前页面时先看屏，
            // 不让直达路由把「这个在哪」截走乱办。
            // 一句话几件直达事逐个办；单件走原路
            val directAll = if (screenQuestion) emptyList()
                else DirectRouter.routeAll(heard, tools)
            if (directAll.size > 1) {
                callRunToolQueue(directAll.map {
                    ToolQueueItem.Run(it.first, it.second) }, heard,
                    directLabel = "【直达执行·" +
                        directAll.joinToString("、") { it.first.name } +
                        "】" +
                        DirectRouter.routeAllDuplicateCount(heard, tools)
                            .let { if (it > 0) "（重复 " + it +
                                " 件已合并，只办一次）" else "" })
                return
            }
            val direct = if (screenQuestion) null
                else DirectRouter.route(heard, tools)
            if (direct != null) {
                callRunTool(direct, heard, heard, direct = true); return }
            // 通话里短句删除同样带上文范围真直达，不绕模型假报；
            // 取不出范围/插件关闭系统明说未执行，不落回模型
            val lastAssistant = msgs.lastOrNull {
                it.role == "assistant" }?.text
            val deleteIntent = !screenQuestion &&
                ContextualDelete.isShortIntent(heard)
            val contextDelete = if (!deleteIntent) null
                else contextualDeleteText(
                    ContextualDelete.canonical(heard),
                    ContextualDelete.prevForRetry(lastAssistant))
            if (deleteIntent) {
                val delTool = tools.firstOrNull {
                    it.nameEn == "delete_files" }
                if (contextDelete != null && delTool != null) {
                    callRunTool(delTool, contextDelete, heard,
                        direct = true); return
                }
                val msg = ContextualDelete.notExecutedText(
                    lastAssistant,
                    pluginOff = contextDelete != null &&
                        delTool == null) + "接着听"
                msgs = msgs + Msg("assistant", msg)
                store.saveHistory(msgs)
                callSpeakThenListen(msg)
                return
            }
            if (screenQuestion) {
                if (useMuse) {
                    val msg = "Muse 网页看不了当前屏。切回普通看图模型，" +
                        "比如 glm-4v-flash，再问这个页面"
                    msgs = msgs + Msg("assistant", msg)
                    store.saveHistory(msgs)
                    callSpeakThenListen(msg)
                    return
                }
                busy = true; activity = "通话中，正在看当前屏…"
                callStatus = "正在看当前屏…"
                syncCallSurfaces()
                val gen = callGen
                CallScreenCapture.capture(this@MainActivity) { screen ->
                    runOnUiThread {
                        busy = false
                        if (!callActive || gen != callGen) return@runOnUiThread
                        if (!screen.hasScreen) {
                            val msg = screen.error.ifBlank {
                                "当前屏没截到，检查根、Shizuku、无障碍授权"
                            } + "。接着听，你再说一次"
                            msgs = msgs + Msg("assistant", msg)
                            store.saveHistory(msgs)
                            callSpeakThenListen(msg)
                        } else {
                            // 历史里只记看过屏，不把截图数据塞进对话记录
                            msgs = msgs.dropLast(1) + Msg("user",
                                heard + "\n[通话看屏：已看当前屏幕]")
                            store.saveHistory(msgs)
                            callModel(heard, screen)
                        }
                    }
                }
                return
            }
            callModel(heard)
        }
        fun startCall() {
            if (callActive) { notice = "已经在通话中，直接说话就行"; return }
            if (busy || pending != null) { notice = "正忙着，办完再通话"; return }
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
                notice = "先去权限页开启麦克风，再通话"; return
            }
            if (!VoiceInput.available(this@MainActivity)) {
                notice = VoiceInput.unavailableText(); return
            }
            // 通话胶囊浮在对话页：先回对话页再开始，不弹大窗
            zone = "chat"; showSettings = false; peerChat = null
            if (useMuse) { // 通话不叠在 Muse 网页上，先切回普通模型
                store.useMuseModel = false; useMuse = false
                if (museReturnLocal) {
                    store.useLocalModel = true; useLocal = true
                }
            }
            showSidebar = false; showZoneChooser = false
            callGen++; callErrStreak = 0
            callScreenOn = false
            pendingCallTool = null
            pendingCallQueueActive = false
            pendingCallQueueRest = emptyList()
            pendingCallQueueResults = emptyList()
            callActive = true
            markCallSound()
            // 预热播报引擎：第一句回答不用等 TTS 初始化
            speaker.prewarm()
            // 通话一直听，唤醒待命整段让开麦克风；前台服务保活，
            // 切到别的应用边找边问也不会被系统清掉。
            WakeService.holdStandbyForCall()
            callStatus = if (store.voiceModel.isBlank())
                "一直听，答完自动接着听；点看屏可切出去边找边问"
            else "通话模型：" + store.voiceModel + " · 点看屏边找边问"
            CallKeepAliveService.start(this@MainActivity, false, callStatus) {
                runOnUiThread { endCall() }
            }
            FloatingDotService.showCallOverlay(
                this@MainActivity, false, callStatus,
                onToggleScreen = {
                    runOnUiThread { if (callActive) setCallScreen(!callScreenOn) }
                },
                onHangup = { runOnUiThread { endCall() } })
            scheduleCallSilenceCheck(callGen)
            // 先让用户看清胶囊提示，再开始听；之后一直循环听，
            // 挂断或 5 分钟没声音才停
            val gen = callGen
            android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed({
                    if (callActive && gen == callGen) callListen()
                }, 900L)
        }
        fun endCall() {
            callGen++; callErrStreak = 0
            callActive = false; callStatus = ""
            callScreenOn = false
            pendingCallTool = null
            pendingCallQueueActive = false
            pendingCallQueueRest = emptyList()
            pendingCallQueueResults = emptyList()
            callSilenceWarned = false
            cancelListening()
            Stop.stop(); speaker.stop(); cancelStream(); toolGen++
            // 挂断时正在流的半截回复并入历史，不悬空也不丢
            if (streamingActive && streamingRole == "assistant") {
                val partial = streamingText.orEmpty()
                clearStreaming()
                if (partial.isNotBlank()) {
                    msgs = msgs + Msg("assistant", partial)
                    store.saveHistory(msgs)
                }
            }
            busy = false
            FloatingDotService.hideCallOverlay()
            CallKeepAliveService.stop(this@MainActivity)
            WakeService.releaseStandbyForCall(this@MainActivity)
        }
        // 识别回调接线：上面函数都声明完了再赋值，胶囊和气泡共用
        init {
            onVoiceSound = { if (callActive) markCallSound() }
            onVoicePartial = { text ->
                // 回声过滤（voiceloop 式按新词判定）：通话里
                // 临时文字整段是自己刚念的尾音就不上屏、不算
                // 用户在说话；混着新话只显示新话那截
                val shown = if (callActive) {
                    when (val v = EchoFilter.classify(text,
                        SpokenTape.echoReference(
                            System.currentTimeMillis()))) {
                        is EchoFilter.Verdict.Echo -> null
                        is EchoFilter.Verdict.Novel -> v.text
                        else -> text
                    }
                } else text
                if (shown != null) {
                    if (callActive) {
                        markCallSound()
                        syncCallOverlayText("听到了：" + shown)
                    }
                    voicePartial = shown
                    if (voiceDraftActive &&
                        streamingRole == "user") {
                        streamingText = shown
                    }
                }
            }
            onVoiceFinal = { heard ->
                val forCall = voiceForCall
                voiceListening = false
                clearVoiceDraft()
                if (forCall) {
                    if (callActive) {
                        // 整句是自己刚念的回声：丢掉接着听，
                        // 不发给模型自己跟自己聊；混着新话
                        // 只发新话那截（确认/取消短答永不丢，
                        // 过滤器里已保护）
                        when (val v = EchoFilter.classify(heard,
                            SpokenTape.echoReference(
                                System.currentTimeMillis()))) {
                            is EchoFilter.Verdict.Echo ->
                                callRelisten(350L,
                                    "刚才是我自己的声音，已忽略，接着听…")
                            is EchoFilter.Verdict.Novel ->
                                callSend(v.text)
                            else -> callSend(heard)
                        }
                    }
                } else if (pending != null) {
                    // 扣费确认不用手点：说「确认」真生成，说「取消」作废
                    input = ""; notice = ""
                    if (!handlePendingReply(heard)) {
                        input = heard
                        notice = "生成可能扣费，先说「确认」或「取消」"
                    }
                } else {
                    input = heard; notice = ""
                    if (busy) {
                        notice = "正忙着，这句先放输入框，没发"
                    } else voiceAutoSendText = heard
                }
            }
            onVoiceError = { err ->
                val forCall = voiceForCall
                voiceListening = false
                clearVoiceDraft()
                if (forCall) {
                    if (callActive) {
                        // 没听清/识别忙这类自动接着听，一直听不用点；
                        // 只有没权限/没识别服务重试没用才停下明说。
                        // 其余失败退避拉长防空转，5 分钟没声音自动挂。
                        val fatal = "没给麦克风权限" in err ||
                            "没有可用的语音识别" in err
                        callErrStreak++
                        if (fatal) {
                            callStatus = err + "（点继续听重试，或挂断）"
                            syncCallSurfaces()
                        } else {
                            // 联网失败退避拉长（3→6→10 秒）：在线识别
                            // 网络没回来前高频重试只会连环响提示音；
                            // 没听清保持短退避。连上后自动接着听，
                            // 不用挂断重开
                            val delay = VoiceInput.callRelistenDelayMs(
                                callLastErrCode, callErrStreak)
                            val status = if (VoiceInput.isOnlineError(
                                    callLastErrCode))
                                "识别要联网，连上自动接着听…"
                            else err + "，接着听…"
                            callRelisten(delay, status)
                        }
                    }
                } else notice = if (pending != null)
                    err + "。确认还在，说「确认」或点卡上的执行/取消"
                else err
            }

        }
        // 对话页：新建/切换/删除，侧边栏一页一条；当前页先存再切
        fun refreshChatPages() {
            chatPages = store.loadChatPages()
            currentChatId = store.currentChatId
        }
        // 侧边栏打开时刷新走后台：loadChatPages 要解析全部对话页 JSON，
        // 在主线程做会卡住滑入动画第一帧；先用旧列表滑出来，读完再换
        fun refreshChatPagesAsync() {
            AppExecutors.launch {
                val pages = store.loadChatPages()
                val cur = store.currentChatId
                runOnUiThread { chatPages = pages; currentChatId = cur }
            }
        }
        fun chatTimeText(ts: Long): String {
            if (ts <= 0L) return ""
            val now = java.util.Calendar.getInstance()
            val cal = java.util.Calendar.getInstance()
                .apply { timeInMillis = ts }
            val sameDay =
                now.get(java.util.Calendar.YEAR) ==
                    cal.get(java.util.Calendar.YEAR) &&
                now.get(java.util.Calendar.DAY_OF_YEAR) ==
                    cal.get(java.util.Calendar.DAY_OF_YEAR)
            return java.text.SimpleDateFormat(
                if (sameDay) "HH:mm" else "M月d日 HH:mm",
                java.util.Locale.CHINA).format(java.util.Date(ts))
        }
        fun openChatPage(page: ChatPage) {
            if (busy || pending != null) {
                notice = "正忙着，办完再换对话"; return
            }
            if (callActive) { notice = "通话中，先挂断再换对话"; return }
            cancelListening()
            store.saveHistory(msgs)
            val loaded = store.switchChatPage(page.id)
            if (loaded == null) {
                notice = "这页对话找不到了"; refreshChatPages(); return
            }
            msgs = loaded; input = ""; clearPendingAttachments()
            transferIndex = null; activeWorkId = null; openWorkId = null
            zone = "chat"; showSettings = false
            showZoneChooser = false; showSidebar = false
            refreshChatPages()
        }
        fun newChatPage() {
            if (busy || pending != null) {
                notice = "正忙着，办完再开新对话"; return
            }
            if (callActive) { notice = "通话中，先挂断再开新对话"; return }
            cancelListening()
            store.saveHistory(msgs)
            store.newChatPage()
            msgs = emptyList(); input = ""; clearPendingAttachments()
            transferIndex = null; activeWorkId = null; openWorkId = null
            zone = "chat"; showSettings = false
            showZoneChooser = false; showSidebar = false
            refreshChatPages()
        }
        fun deleteChatPage(page: ChatPage) {
            if (busy || pending != null) {
                notice = "正忙着，办完再删除对话"; return
            }
            if (callActive) { notice = "通话中，先挂断再删除对话"; return }
            cancelListening()
            val wasCurrent = page.id == currentChatId
            if (!wasCurrent) store.saveHistory(msgs)
            val (pages, current) = store.deleteChatPage(page.id)
            chatPages = pages; currentChatId = current.id
            if (wasCurrent) { msgs = current.msgs; input = ""; clearPendingAttachments() }
            chatDeleteTarget = null; chatPageMenu = null
            notice = "已删除对话「" + page.displayTitle() + "」"
        }

        /**
         * 复制到剪贴板：内容像密码/密钥/令牌（或调用方明说敏感）就
         * 打 Android 13+ 敏感标记，系统剪贴板预览隐藏内容。
         * 返回是否按敏感处理，调用方据此提示用户用完清理。
         */
        fun copyClip(text: String, label: String = "Aperio",
                     forceSensitive: Boolean = false): Boolean {
            val sensitive = forceSensitive || isSensitiveClip(text)
            val clip = android.content.ClipData.newPlainText(label, text)
            if (sensitive &&
                android.os.Build.VERSION.SDK_INT >= 33) {
                clip.description.extras = android.os.PersistableBundle()
                    .apply {
                        putBoolean(android.content.ClipDescription
                            .EXTRA_IS_SENSITIVE, true)
                    }
            }
            val cm = getSystemService(
                android.content.Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            cm.setPrimaryClip(clip)
            return sensitive
        }

        /** 写文本文件到下载目录（与说明/日志导出同一通路），返回结果话。 */
        fun exportTextToDownloads(name: String, mime: String,
                                  text: String): String {
            // 块体：里面要用 return 提前返回，表达式体不许 return
            return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return "没存上，稍后再试"
                contentResolver.openOutputStream(uri)?.use {
                    it.write(text.toByteArray(Charsets.UTF_8))
                } ?: return "没存上，稍后再试"
            } else {
                val dir = getExternalFilesDir(null)
                    ?: return "没存上，稍后再试"
                File(dir, name).writeText(text)
            }
            "已导出到下载目录：" + name
            } catch (_: Exception) {
                "没存上，检查存储空间和权限"
            }
        }

        private fun safeFileName(raw: String): String =
            raw.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "-")
                .trim('-').take(40).ifBlank { "对话" }

        /** 整段对话导出 Markdown/TXT 到下载；当前页用内存最新消息。 */
        fun exportChatPage(page: ChatPage, markdown: Boolean) {
            val list = if (page.id == currentChatId) msgs else page.msgs
            if (list.isEmpty()) {
                notice = "这页还没有内容，没什么可导出"; return
            }
            val title = page.displayTitle()
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm",
                java.util.Locale.CHINA).format(java.util.Date())
            val name = "Aperio对话-" + safeFileName(title) + "-" + stamp +
                if (markdown) ".md" else ".txt"
            notice = exportTextToDownloads(name,
                if (markdown) "text/markdown" else "text/plain",
                chatExportText(title, list, markdown))
        }

        /** 单个快捷模块单独导出成 JSON 文件到下载。 */
        fun exportShortcut(sc: SidebarShortcut) {
            val name = "Aperio快捷-" + safeFileName(sc.title) + ".json"
            notice = exportTextToDownloads(name, "application/json",
                shortcutExportJson(sc))
        }

        /**
         * 从文件导入一个快捷：先过 parseShortcutImport 同一套校验，
         * 再查应用已接入/脚本已启用（与添加表单可选范围一致），
         * 满 24 个或已有同款不重复加。导入不自动运行。
         */
        fun importShortcutText(raw: String) {
            val (sc, err) = parseShortcutImport(raw)
            if (sc == null) { notice = err; return }
            when {
                shortcuts.size >= 24 ->
                    notice = "快捷已满 24 个，先删一个再导入"
                shortcuts.any { it.kind == sc.kind &&
                    it.target == sc.target && it.title == sc.title } ->
                    notice = "已有同名同目标的快捷「" + sc.title + "」，未重复导入"
                sc.kind == "app" &&
                    connectedApps.none { it.pkg == sc.target } ->
                    notice = "这个快捷的应用还没接入：先去设置→应用接入" +
                        "打开它，再导入（未导入）"
                sc.kind == "script" &&
                    PluginRegistry.activeTools()
                        .none { it.nameEn == sc.target } ->
                    notice = "这个快捷的脚本没启用：先去设置→脚本与包" +
                        "开启，再导入（未导入）"
                else -> {
                    persistShortcuts(shortcuts + sc)
                    notice = "已导入快捷「" + sc.title + "」，在侧边栏快捷区"
                }
            }
        }

        /**
         * 用户消息一键重发：原文作为新的一条再发（不删旧记录），
         * 附件标记剥掉只发文字；忙/等确认/Muse 网页时明说不发。
         */
        fun resendUserMsg(idx: Int) {
            val m = msgs.getOrNull(idx) ?: return
            if (m.role != "user") { notice = "只能重发自己说的话"; return }
            val text = m.text.substringBefore("\n[附照片")
                .substringBefore("\n[附视频").substringBefore("\n[附文件")
                .trim()
            if (text.isEmpty()) { notice = "这条只有附件标记，没文字可重发"; return }
            if (busy || pending != null) {
                notice = "正忙着，办完再重发"; return
            }
            if (callActive) { notice = "通话中直接说话就行"; return }
            if (useMuse) {
                notice = "现在是 Muse 网页，切回普通模型再重发"; return
            }
            if (input.isNotBlank() || pendingImageData.isNotEmpty() ||
                pendingAttachData.isNotEmpty() ||
                pendingFileText.isNotEmpty()) {
                notice = "输入框/待发附件里还有内容，先发掉或清掉再重发"
                return
            }
            input = text
            send()
        }

        // 大文件：选文件直接自动分段分析，不问目标
        lateinit var fileLauncher: ManagedActivityResultLauncher<Array<String>, Uri?>
        // 导入本地模型文件（GGUF）：复制进应用目录
        lateinit var localModelImportLauncher: ManagedActivityResultLauncher<Array<String>, Uri?>
        // 扫码配对：扫 Muse 或电脑端二维码，自动填好并连接，不手填
        lateinit var pairScanLauncher: ManagedActivityResultLauncher<android.content.Intent, androidx.activity.result.ActivityResult>
        // 扫码统一入口：备份页/设备空间共用，打不开扫码明说
        fun launchPairScan(prompt: String) {
            runCatching {
                val intent = com.google.zxing.integration.android
                    .IntentIntegrator(this@MainActivity)
                    .setDesiredBarcodeFormats(
                        com.google.zxing.integration.android
                            .IntentIntegrator.QR_CODE)
                    .setPrompt(prompt).setBeepEnabled(false)
                    // 竖屏扫码，不用 ZXing 默认横屏页
                    .setCaptureActivity(PortraitCaptureActivity::class.java)
                    .setOrientationLocked(true)
                    .createScanIntent()
                pairScanLauncher.launch(intent)
            }.onFailure { notice = "打不开扫码，检查相机权限" }
        }
        // 本地文件备份：用户选保存位置，加密包写进去；取消明说未备份
        lateinit var localBackupLauncher: ManagedActivityResultLauncher<String, Uri?>
        // 本地文件恢复：选加密包，本地解密校验后才覆盖
        lateinit var localRestoreLauncher: ManagedActivityResultLauncher<Array<String>, Uri?>
        // 设备空间传文件到电脑端：真上传到 http://电脑地址/upload?filename=，失败明说不假装
        lateinit var pcFileLauncher: ManagedActivityResultLauncher<Array<String>, Uri?>
        // 导入代码插件文件：只读解析不执行，进编辑器看过代码再保存
        lateinit var scriptImportLauncher: ManagedActivityResultLauncher<Array<String>, Uri?>
        lateinit var scriptBatchImportLauncher: ManagedActivityResultLauncher<Array<String>, List<Uri>>
        // 相机/照片：缩小压缩后附到下一句话，发送时走图片模型（如 glm-4v-flash）
        fun attachImage(uri: Uri, fallbackName: String) {
            AppExecutors.launch {
                try {
                    var name = fallbackName
                    contentResolver.query(uri, null, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (ni >= 0) name = c.getString(ni) ?: name
                        }
                    }
                    val bounds = android.graphics.BitmapFactory.Options()
                        .apply { inJustDecodeBounds = true }
                    contentResolver.openInputStream(uri)?.use {
                        android.graphics.BitmapFactory.decodeStream(it, null, bounds)
                    }
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0)
                        throw IllegalStateException("not image")
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= 1280 ||
                        bounds.outHeight / (sample * 2) >= 1280) sample *= 2
                    var bmp = contentResolver.openInputStream(uri)?.use {
                        android.graphics.BitmapFactory.decodeStream(it, null,
                            android.graphics.BitmapFactory.Options()
                                .apply { inSampleSize = sample })
                    } ?: throw IllegalStateException("not image")
                    // 相机照片常带方向标记，不转正模型看到的是躺着的图
                    val degrees = try {
                        contentResolver.openInputStream(uri)?.use { stream ->
                            when (android.media.ExifInterface(stream).getAttributeInt(
                                android.media.ExifInterface.TAG_ORIENTATION,
                                android.media.ExifInterface.ORIENTATION_NORMAL)) {
                                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                                else -> 0f
                            }
                        } ?: 0f
                    } catch (_: Exception) { 0f }
                    if (degrees != 0f) {
                        val m = android.graphics.Matrix().apply { postRotate(degrees) }
                        val rotated = android.graphics.Bitmap.createBitmap(
                            bmp, 0, 0, bmp.width, bmp.height, m, true)
                        if (rotated !== bmp) bmp.recycle()
                        bmp = rotated
                    }
                    val scale = minOf(1f, 1280f / maxOf(bmp.width, bmp.height))
                    if (scale < 1f) {
                        val scaled = android.graphics.Bitmap.createScaledBitmap(
                            bmp, (bmp.width * scale).toInt().coerceAtLeast(1),
                            (bmp.height * scale).toInt().coerceAtLeast(1), true)
                        if (scaled !== bmp) bmp.recycle()
                        bmp = scaled
                    }
                    val out = java.io.ByteArrayOutputStream()
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
                    bmp.recycle()
                    val data = "data:image/jpeg;base64," + android.util.Base64.encodeToString(
                        out.toByteArray(), android.util.Base64.NO_WRAP)
                    runOnUiThread {
                        // 多附件：照片与提取文件可共存一起发
                        pendingImageName = name; pendingImageData = data
                        upsertPendingRecord(MsgAttachment(
                            name = name.ifBlank { "照片.jpg" },
                            mime = "image/jpeg",
                            sizeBytes = data.length * 3L / 4,
                            source = "picker", ref = "inline:image/jpeg",
                            kind = "image"), setOf("image"))
                        notice = when {
                            peerChat == "muse" -> "已附照片，写一句发给 Muse"
                            store.currentCapabilities().vision ==
                                ModelCapabilities.NO ->
                                "已附照片，但当前模型实测看不了图，" +
                                    "切图片模型再发"
                            store.currentCapabilities().vision ==
                                ModelCapabilities.YES ->
                                "已附照片，写一句一起发送"
                            else -> "已附照片，写一句一起发送" +
                                "（需图片模型，如 glm-4v-flash）"
                        }
                    }
                } catch (_: Exception) {
                    runOnUiThread { notice = "这张照片读不了，换一张试试" }
                }
            }
        }
        // 视频/文件附件（发给 Muse）：读原文件 base64 待发，上限 20MB 明说；
        // 图片文件仍走 attachImage 压缩，不原样传大图
        fun attachFile(uri: Uri, fallbackName: String) {
            AppExecutors.launch {
              run attach@{
                try {
                    var name = fallbackName; var size = -1L
                    contentResolver.query(uri, null, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (ni >= 0) name = c.getString(ni) ?: name
                            val si = c.getColumnIndex(OpenableColumns.SIZE)
                            if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                        }
                    }
                    val mime = guessMime(name,
                        runCatching { contentResolver.getType(uri) }
                            .getOrNull())
                    if (mime.startsWith("image/")) {
                        attachImage(uri, name); return@attach
                    }
                    if (size > MuseRelay.MAX_ATTACHMENT_BYTES) {
                        runOnUiThread {
                            notice = "「" + name + "」超过 20MB，" +
                                "拆小一点再发给 Muse"
                        }
                        return@attach
                    }
                    // 边读边限流：大小报不准时也不把内存撑爆
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    contentResolver.openInputStream(uri)?.use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MuseRelay.MAX_ATTACHMENT_BYTES) {
                                runOnUiThread {
                                    notice = "「" + name + "」超过 20MB，" +
                                        "拆小一点再发给 Muse"
                                }
                                return@attach
                            }
                            out.write(buf, 0, n)
                        }
                    } ?: throw IllegalStateException("打不开这个文件")
                    val data = android.util.Base64.encodeToString(
                        out.toByteArray(), android.util.Base64.NO_WRAP)
                    runOnUiThread {
                        pendingAttachName = name
                        pendingAttachMime = mime
                        pendingAttachData = data
                        pendingAttachSize = total
                        upsertPendingRecord(MsgAttachment(
                            name = name, mime = mime, sizeBytes = total,
                            source = "picker", ref = "inline:" + mime),
                            setOf("video", "audio", "file"))
                        notice = "已附" +
                            (if (mime.startsWith("video/")) "视频" else "文件") +
                            "「" + name + "」，写一句发给 Muse"
                    }
                } catch (_: Exception) {
                    runOnUiThread { notice = "这个文件读不了，换一个试试" }
                }
              }
            }
        }
        lateinit var photoLauncher: ManagedActivityResultLauncher<Array<String>, Uri?>
        lateinit var videoLauncher: ManagedActivityResultLauncher<Array<String>, Uri?>
        var cameraUri by mutableStateOf<Uri?>(null)
        lateinit var cameraLauncher: ManagedActivityResultLauncher<Uri, Boolean>
        // 外观选图走系统相册，不用额外权限；选完先裁剪预览，保存才复制进应用目录
        fun openAppearanceCrop(uri: Uri, target: String) {
            AppExecutors.launch {
                try {
                    val bounds = android.graphics.BitmapFactory.Options()
                        .apply { inJustDecodeBounds = true }
                    contentResolver.openInputStream(uri)?.use {
                        android.graphics.BitmapFactory.decodeStream(it, null, bounds)
                    }
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0)
                        throw IllegalStateException("not image")
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= 1800 ||
                        bounds.outHeight / (sample * 2) >= 1800) sample *= 2
                    var bmp = contentResolver.openInputStream(uri)?.use {
                        android.graphics.BitmapFactory.decodeStream(it, null,
                            android.graphics.BitmapFactory.Options()
                                .apply { inSampleSize = sample })
                    } ?: throw IllegalStateException("not image")
                    val degrees = try {
                        contentResolver.openInputStream(uri)?.use { stream ->
                            when (android.media.ExifInterface(stream).getAttributeInt(
                                android.media.ExifInterface.TAG_ORIENTATION,
                                android.media.ExifInterface.ORIENTATION_NORMAL)) {
                                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                                else -> 0f
                            }
                        } ?: 0f
                    } catch (_: Exception) { 0f }
                    if (degrees != 0f) {
                        val m = android.graphics.Matrix().apply { postRotate(degrees) }
                        val rotated = android.graphics.Bitmap.createBitmap(
                            bmp, 0, 0, bmp.width, bmp.height, m, true)
                        if (rotated !== bmp) bmp.recycle()
                        bmp = rotated
                    }
                    runOnUiThread {
                        cropTarget = target; cropBitmap = bmp
                        cropZoom = 1f; cropOffsetX = 0f; cropOffsetY = 0f
                    }
                } catch (_: Exception) {
                    runOnUiThread { notice = "这张图片读不了，换一张试试" }
                }
            }
        }
        lateinit var appearanceLauncher: ManagedActivityResultLauncher<Array<String>, Uri?>
        fun pickAppearance(target: String) {
            appearanceTarget = target
            runCatching { appearanceLauncher.launch(arrayOf("image/*")) }
                .onFailure { notice = "打不开系统相册" }
        }
        fun saveAppearanceCrop() {
            val target = cropTarget ?: return
            val src = cropBitmap ?: return
            val aspect = if ((target == "avatar" || target == "userAvatar")) 1f else 0.52f
            val maxDim = if ((target == "avatar" || target == "userAvatar")) 640 else 1600
            AppExecutors.launch {
                val ok = try {
                    val cropped = cropAppearanceBitmap(
                        src, aspect, cropZoom, cropOffsetX, cropOffsetY, maxDim)
                    val out = java.io.ByteArrayOutputStream()
                    cropped.compress(
                        android.graphics.Bitmap.CompressFormat.JPEG, 82, out)
                    store.saveAppearanceImage(target, out.toByteArray())
                } catch (_: Exception) { false }
                runOnUiThread {
                    if (ok) {
                        appearanceTick++
                        cropTarget = null; cropBitmap = null
                        notice = if ((target == "avatar" || target == "userAvatar")) "头像已更新" else "背景已更新"
                    } else notice = "图片保存失败，换一张试试"
                }
            }
        }

        fun launchCamera() {
            runCatching {
                val dir = java.io.File(cacheDir, "camera").apply { mkdirs() }
                val file = java.io.File(dir,
                    "ap2-" + System.currentTimeMillis() + ".jpg")
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    this@MainActivity, packageName + ".fileprovider", file)
                cameraUri = uri
                cameraLauncher.launch(uri)
            }.onFailure { notice = "打不开相机，检查有没有相机应用" }
        }

        // 直接新建工作页（侧边栏/工作区按钮），不用先聊天再长按转
        fun newWorkPage() {
            if (busy || pending != null) { notice = "正忙着，办完再新建工作页"; return }
            val page = WorkPage.create(
                id = nextWorkId(), title = "新工作",
                context = emptyList()
            )
            workPages = (listOf(page) + workPages).take(50)
            store.saveWorkPages(workPages)
            zone = "work"; openWorkId = page.id
            showSettings = false; showSidebar = false; showZoneChooser = false
            notice = "已新建工作页，在下面说个任务就行"
        }

        // retryText 非空 = 失败重试：原文已在历史里，不重复追加 user 消息，
        // 附件已清除只重试文字；其余照走 send/stream 路径
        fun send(fromVoice: Boolean = false, retryText: String? = null) {
            val isRetry = retryText != null
            if (isRetry && (busy || pending != null)) {
                // 忙时不重复发，重试入口保留
                failedRetryText = retryText.orEmpty()
                notice = "正忙着，办完再点重试"
                return
            }
            val typed = if (isRetry) retryText.orEmpty().trim()
                else input.trim()
            if (typed.isEmpty() && pendingImageData.isEmpty() &&
                pendingAttachData.isEmpty() && pendingFileText.isEmpty()) return
            val text = typed.ifEmpty {
                when {
                    pendingImageData.isNotEmpty() -> "看看这张照片"
                    pendingAttachMime.startsWith("video/") -> "看看这个视频"
                    pendingFileText.isNotEmpty() -> "分析这个文件"
                    else -> "看看这个文件"
                }
            }
            // 恢复备份中不发送并明说：输入/附件/重试入口都保留，
            // 恢复完再发。停止和取消确认是收尾动作，照常放行。
            if (store.isRestoring()) {
                val cleanWord = text.replace(
                    Regex("[\\s，。！？、,.!?]"), "")
                val isStopWord = busy && cleanWord in
                    setOf("停", "停止", "别做了", "停下", "别弄了")
                val isCancelWord = pending != null && cleanWord in
                    setOf("取消", "不要了", "算了", "别了",
                        "不用了", "停止", "不要", "别生成", "不生成")
                if (!isStopWord && !isCancelWord) {
                    if (isRetry) failedRetryText = typed
                    notice = "正在恢复备份，未发送；恢复完成后再发" +
                        "（输入和附件不会丢）"
                    return
                }
            }
            // 发送前记恢复代次：回复/工具结果落盘前核对，
            // 期间恢复过就丢弃旧回复明说，不盖恢复后的记录
            val sendEpoch = store.restoreEpoch()
            // 回复/执行中直接发：不排队，补充合并进当前任务由 AI 理解。
            // 流式回复中：打断当前回复（已生成的保留），原要求+补充一起重答；
            // 工具/分析执行中：当前这步做完立刻合并处理，剩余工具停下汇总。
            if (busy && !isRetry) {
                val cleanStop = text.replace(
                    Regex("[\\s，。！？、,.!?]"), "")
                if (cleanStop in setOf("停", "停止", "别做了", "停下", "别弄了")) {
                    Stop.stop(); speaker.stop(); cancelStream(); toolGen++
                    mergeSupplement = ""
                    if (streamingActive && streamingRole == "assistant") {
                        val last = streamingText.orEmpty()
                        clearStreaming()
                        msgs = msgs + assistantMsg(
                            if (last.isBlank()) "已停止"
                            else last + "\n（已停止）", "你说了停止")
                        store.saveHistory(msgs)
                    }
                    busy = false; input = ""; notice = "已停止"
                    return
                }
                if (callActive) {
                    notice = "通话中直接说话就行，不用打字发"
                    return
                }
                if (useMuse) {
                    notice = "现在是 Muse 网页，直接在网页里发补充"
                    return
                }
                if (pendingAttachData.isNotEmpty()) {
                    notice = "这类文件普通模型读不了，附件和输入不会丢"
                    return
                }
                val supplement = if (pendingFileText.isNotEmpty())
                    text + "\n[附文件「" + pendingFileName + "」内容]\n" +
                        pendingFileText.take(6000)
                else text
                if (autoMemoryOn) DeferredMemoryExtractor.enqueue(
                    this@MainActivity, text) { memories = it }
                val streamingReply = streamingActive &&
                    streamingRole == "assistant" &&
                    !streamingToolProgress
                val thinkingOnly = !streamingReply &&
                    (activity.startsWith("正在想") ||
                        activity.startsWith("正在自动选工具") ||
                        activity.startsWith("正在汇总"))
                if (streamingReply || thinkingOnly) {
                    // 打断重答：已生成的半截保留进历史，模型看得到原要求、
                    // 半截回复和补充，自己合并理解，不从头重复已说清的
                    Stop.stop(); speaker.stop(); cancelStream(); toolGen++
                    if (streamingReply) {
                        val last = streamingText.orEmpty()
                        clearStreaming()
                        if (last.isNotBlank()) {
                            msgs = msgs + assistantMsg(
                                last + "\n（你中途补充，已合并处理）",
                                "回复中途收到补充，打断合并")
                            store.saveHistory(msgs)
                        }
                    }
                    busy = false
                    nextMergeHint = "用户在你回复中途补充了下面这句：" +
                        "把上一条要求和这句补充合并理解，以补充为准调整，" +
                        "已说清/已办完的不要重复，没办的接着办完。"
                    input = supplement
                    // 照片附件留给合并这一轮一起发
                    pendingFileText = ""; pendingFileName = ""
                    pendingFileSize = 0L
                    send(fromVoice || activeFromVoice)
                    return
                }
                // 工具/文件分析执行中：记下补充，当前步一完自动合并发送；
                // 工具队列在下一步前会停下剩余并带结果一起合并
                mergeSupplement = if (mergeSupplement.isEmpty()) supplement
                    else mergeSupplement + "\n" + supplement
                mergeFromVoice = activeFromVoice || fromVoice
                input = ""
                pendingFileText = ""; pendingFileName = ""; pendingFileSize = 0L
                notice = "已收到补充，当前这步做完立刻合并处理"
                traceStep("执行中收到补充，合并处理：" + text.take(80))
                return
            }
            if (pending != null) {
                if (handlePendingReply(text)) { input = ""; return }
                notice = "生成可能扣费，先确认或取消（说/打「确认」或「取消」）"
                return
            }
            // Muse 已改网页直嵌：AP2 输入框不再经中转发送，
            // 唤醒/小组件等旧路进来也明说去网页里发，不假装发了
            if (useMuse) {
                if (isRetry) failedRetryText = typed
                notice = "现在是 Muse 网页，直接在网页里打字发送" +
                    "（附件点网页里的附件按钮）；切回普通模型再用这里发"
                return
            }
            // 已添加的文本类文件：带用户要求一起分析，文件不进普通
            // 聊天上下文硬塞，长文件自动分段（summarizePlan）
            if (!isRetry && pendingFileText.isNotEmpty() &&
                pendingImageData.isEmpty()) {
                val fileName = pendingFileName.ifBlank { "文件" }
                val fileText = pendingFileText
                val fileRecords = pendingAttRecords
                input = ""; notice = ""
                showSettings = false; showZoneChooser = false
                clearPendingAttachments()
                analyzeText(fileName, fileText,
                    if (typed.isEmpty()) "" else typed.take(2000),
                    epoch = sendEpoch, attachments = fileRecords,
                    fromVoice = fromVoice)
                return
            }
            // 附照片看图接线：当前配置能看图（实测✓，或没判✕且
            // 模型名像多模态）行为不变；不能看图（实测✕/纯文本/
            // 本地模型/选工具专用）按「看图」角色解析改走绑定或
            // 自动选的看图配置发这一轮，不切换当前配置。解析不到
            // 可用看图配置明说并保留附件/输入，不假装看了图。
            // 借的配置在 streamChat 里按它自己的地址/密钥/模型名
            // 发，Anthropic/Gemini 原生与 OpenAI 兼容两路都对。
            var visionProfile: AutoToolRouter.Resolved? = null
            var visionNote = ""
            if (!isRetry && pendingImageData.isNotEmpty()) {
                val curProf = store.currentProfile()
                val curCaps = store.currentCapabilities()
                val curCand = RoleCandidate(curProf.id, curProf.name,
                    curProf.baseUrl, curProf.model,
                    store.profileHasKey(curProf.id), curCaps.chat,
                    curCaps.tools, curCaps.vision)
                val currentCanSee = !useLocal &&
                    !curCand.isToolOnly && !curCand.isNonChatModel &&
                    (curCaps.vision == ModelCapabilities.YES ||
                        (curCaps.vision != ModelCapabilities.NO &&
                            ModelRoles.looksVision(curCand)))
                if (!currentCanSee) {
                    val res = store.resolveModelRole(ModelRole.VISION)
                    val cand = res.candidate
                    val prof = cand?.let { c ->
                        store.profiles().firstOrNull { it.id == c.id } }
                    if (cand == null || prof == null) {
                        notice = "当前模型「" +
                            (if (useLocal) localName.ifBlank { "本地模型" }
                             else curProf.model.ifBlank { curProf.name }) +
                            "」看不了图，也没有能看图的模型配置：" +
                            res.note +
                            "（附件和输入不会丢）"
                        return
                    }
                    visionProfile = AutoToolRouter.Resolved(prof)
                    visionNote = res.statusText() +
                        "；当前模型看不了图，这轮改走它看图，" +
                        "不切换当前配置"
                }
            }
            // 视频/文件附件普通模型收不了：明说明说，附件和输入都保留
            if (!isRetry && pendingAttachData.isNotEmpty()) {
                notice = "这类文件普通模型读不了：去设备空间 Muse 对话页" +
                    "点发送（附件和输入不会丢），或换文本/Word/Excel 文件"
                return
            }
            // 超长上下文到上限：先让用户选，不静默截断；直达工具不靠上下文，不拦
            // 「现在删」这类带上文范围的短句也算直达，不被上下文上限拦下
            val directHit = if (pendingImageData.isEmpty() &&
                pendingAttachData.isEmpty() && pendingFileText.isEmpty())
                DirectRouter.route(text, tools) else null
            val contextDeleteHit = directHit == null &&
                ContextualDelete.isShortIntent(text)
            if (!isRetry && !useLocal && directHit == null &&
                !contextDeleteHit && ContextBudget.atLimit(msgs, model) &&
                ContextBudget.usageChars(msgs) > contextBypassChars
            ) {
                showContextLimit = true
                notice = "上下文到上限了，先选怎么接着聊（输入不会丢）"
                return
            }
            notice = ""; showSettings = false; showZoneChooser = false
            if (!isRetry && (pendingImageData.isNotEmpty() ||
                    pendingAttachData.isNotEmpty() ||
                    pendingFileText.isNotEmpty()) &&
                text.length > LargeFileSegmenter.DIRECT_LIMIT) {
                notice = "附照片/视频/文件时先把话说短一点，长文本去掉附件再发"
                return
            }
            // 粘贴的长文本也走大文件分段，不整段塞给模型
            if (!isRetry && text.length > LargeFileSegmenter.DIRECT_LIMIT) {
                input = ""
                analyzeText("粘贴的长文本", text, epoch = sendEpoch,
                    fromVoice = fromVoice,
                    attachments = listOf(MsgAttachment(
                        name = "粘贴的长文本", mime = "text/plain",
                        sizeBytes = text.toByteArray(Charsets.UTF_8)
                            .size.toLong(),
                        source = "pasted",
                        ref = "pasted-text:" + text.length + "字",
                        kind = "text")))
                return
            }
            // 自动记忆：只入队，回复后空闲时合并多轮延后提取
            // 存本机（删过的重说才重记），不在回复前同步提取堵发送
            if (autoMemoryOn && !isRetry) DeferredMemoryExtractor.enqueue(
                this@MainActivity, text) { memories = it }
            // 聊天区全能力日常用；工作区发出的算重任务长任务，先建工作页跟踪
            // 重试回原来的区/工作页（页还在才回，删了就回聊天区）
            val retryWorkPage = if (isRetry && failedRetryIsWork)
                workPages.firstOrNull { it.id == failedRetryWorkId }
                else null
            val isWork = if (isRetry) retryWorkPage != null
                else zone == "work"
            if (!isRetry) input = ""
            Stop.reset(); activeFromVoice = fromVoice
            zone = if (isWork) "work" else "chat"
            if (retryWorkPage != null) openWorkId = retryWorkPage.id
            // 重试只发文字：不消费后来新挂的照片/附件，也不清它们
            val imageData = if (isRetry) "" else pendingImageData
            // 多附件：照片+提取文件一起发，文件内容带进这一轮
            // （上限 6000 字与补充合并同一规矩），记录随消息存盘
            val attRecords = if (isRetry) emptyList()
                else pendingAttRecords
            val shownText = text + when {
                pendingAttachData.isNotEmpty() -> "\n[附" +
                    (if (pendingAttachMime.startsWith("video/"))
                        "视频" else "文件") + "：" + pendingAttachName + "]"
                imageData.isNotEmpty() && pendingFileText.isNotEmpty() ->
                    "\n[附照片：" + pendingImageName + "]" +
                        "\n[附文件「" + pendingFileName + "」内容]\n" +
                        pendingFileText.take(6000)
                imageData.isNotEmpty() -> "\n[附照片：" + pendingImageName + "]"
                else -> ""
            }
            if (!isRetry) {
                pendingImageData = ""; pendingImageName = ""
                pendingAttachData = ""; pendingAttachName = ""
                pendingAttachMime = ""; pendingAttachSize = 0L
                pendingFileName = ""; pendingFileText = ""
                pendingFileSize = 0L; pendingAttRecords = emptyList()
                // 发了新话，旧的失败重试入口作废，不留过期按钮
                failedRetryText = ""; failedRetryMsgText = ""
                msgs = msgs + Msg("user", shownText,
                    at = System.currentTimeMillis(),
                    attachments = attRecords); store.saveHistory(msgs)
            } else if (failedRetryMsgText.isNotEmpty() &&
                msgs.lastOrNull()?.role == "assistant" &&
                msgs.lastOrNull()?.text == failedRetryMsgText) {
                // 重试前撤掉那条失败提示，历史里不留失败噪音；
                // 原 user 消息保留、不重复追加
                msgs = msgs.dropLast(1); store.saveHistory(msgs)
                failedRetryMsgText = ""
            }
            traceBegin(when {
                isRetry && failedRetryHadImage ->
                    "重试上一条（原文不重复追加，照片附件已清除、只重试文字）"
                isRetry -> "重试上一条（原文不重复追加）"
                else -> "收到你的话（" + (if (fromVoice) "语音" else "打字") +
                    "）：" + text.take(80) +
                    if (imageData.isNotEmpty())
                        "；附照片「" + pendingImageName + "」" else ""
            })
            if (visionNote.isNotEmpty()) {
                traceStep(visionNote)
                notice = visionNote
            }
            var workId: Long? = null
            if (retryWorkPage != null) {
                workId = retryWorkPage.id; activeWorkId = retryWorkPage.id
            } else if (isWork && openWorkId != null &&
                workPages.any { it.id == openWorkId }) {
                workId = openWorkId; activeWorkId = openWorkId
                workPages = workPages.map {
                    if (it.id == openWorkId && it.title == "新工作")
                        it.copy(title = cleanTitle(text)) else it
                }
                store.saveWorkPages(workPages)
            } else if (isWork) {
                val page = WorkPage.create(
                    id = nextWorkId(),
                    title = cleanTitle(text),
                    context = workContext(emptyList())
                )
                workId = page.id; activeWorkId = page.id
                workPages = (listOf(page) + workPages).take(50)
                store.saveWorkPages(workPages)
                openWorkId = page.id
            }
            fun syncWorkPage() {
                val id = workId ?: return
                workPages = workPages.map {
                    if (it.id == id) it.copy(context = workContext(it.context)) else it
                }
                store.saveWorkPages(workPages)
            }
            // 附照片走图片模型，不走直达工具（免得一句话被路由截走、照片白附）
            // 一句话几件直达事（如「查电量，打开微信」）逐个真办，
            // 结果汇总一条；单件走原路
            val directAll = if (imageData.isEmpty())
                DirectRouter.routeAll(text, tools) else emptyList()
            val routedTool = if (imageData.isEmpty() && directAll.size <= 1)
                DirectRouter.route(text, tools) else null
            // 「现在删/全部删除」没范围：从上一条助手回复取刚提过的
            // 删除范围，合成明确指令真直达删文件，不交给模型续演——
            // 模型曾仿冒【直达执行·删文件】假报已删，文件根本没删。
            // 取不出明确范围就照常走模型，不猜着删。
            val lastAssistantText = msgs.lastOrNull {
                it.role == "assistant" }?.text
            val deleteIntent = routedTool == null &&
                imageData.isEmpty() && directAll.size <= 1 &&
                ContextualDelete.isShortIntent(text)
            val contextDelete = if (deleteIntent)
                contextualDeleteText(
                    ContextualDelete.canonical(text),
                    ContextualDelete.prevForRetry(lastAssistantText))
            else null
            val tool = routedTool ?: if (contextDelete != null)
                tools.firstOrNull { it.nameEn == "delete_files" } else null
            val directText = if (routedTool == null &&
                contextDelete != null && tool != null) contextDelete
            else text
            // 直达工具走 pendingWorkId 跟踪；模型路径用 activeWorkId，停止时回写
            if (tool != null || directAll.size > 1) activeWorkId = null
            if (directAll.size > 1) {
                executeToolQueue(directAll.map {
                    ToolQueueItem.Run(it.first, it.second)
                }, workId, text, fromVoice, epoch = sendEpoch,
                    directLabel = "【直达执行·" +
                        directAll.joinToString("、") { it.first.name } +
                        "】" +
                        DirectRouter.routeAllDuplicateCount(text, tools)
                            .let { if (it > 0) "（重复 " + it +
                                " 件已合并，只办一次）" else "" })
            } else if (tool != null && tool.risk == Risk.BLOCK) {
                // 禁止级工具直接拒绝并明说，不弹确认也不执行
                traceStep("直达命中禁止工具「" + tool.name + "」（" +
                    tool.nameEn + "），拒绝执行")
                msgs = msgs + assistantMsg(
                    "「${tool.name}」属于禁止操作，Aperio 不执行",
                    "已拒绝，未执行")
                store.saveHistory(msgs); syncWorkPage()
                if (autoRead || fromVoice) {
                    speaker.feed("「" + tool.name +
                        "」属于禁止操作，未执行")
                    speaker.flush()
                }
            } else if (tool != null &&
                (gateDecision(tool) == GateDecision.RUN_DIRECT ||
                    // 没配好/没说清的生成请求确认了也办不了，直接明说
                    (tool.nameEn in listOf("generate_image", "generate_video") &&
                        (tool.describe(directText).startsWith("现在没有能") ||
                            tool.describe(directText).startsWith("还没说清"))))) {
                busy = true; activity = toolActionLabel(tool, directText)
                // 直达工具也要有实时步骤气泡：以前只有顶栏一行字，
                // 不知道进行到哪一步、这步等了多久
                beginStreaming("assistant", toolProgress = true)
                traceStep("直达调用工具「" + tool.name + "」（" + tool.nameEn +
                    "），参数：" + directText.take(100))
                // gen 即本任务开始（上面 Stop.reset 后）领的停止
                // 令牌（Stop.token() 就是当前代次），传给执行层
                val gen = Stop.generation
                val unlisten = ToolProgress.listen { progressText ->
                    traceStep(progressText)
                    runOnUiThread {
                        if (gen == Stop.generation) activity = progressText
                    }
                }
                AppExecutors.launch {
                    val r = runToolSafely(tool, this@MainActivity, directText, gen)
                    runOnUiThread {
                        unlisten()
                        busy = false
                        if (discardStaleReply(sendEpoch,
                                "工具结果")) {
                            return@runOnUiThread
                        }
                        clearStreaming()
                        TaskLog.log("$directText -> " + if (r.ok) "成功" else "失败")
                        TaskLearning.record(tool.name, directText, r.ok, r.text)
                        // 直达命中在回复正文标注走的是哪条路：
                        // 关键词误命中时用户一眼能看出不是模型答的
                        msgs = msgs + assistantMsg(
                            FakeToolCallGuard.directLabel(tool.name, r.ok) +
                                if (gen != Stop.generation)
                                    "已停止（工具已执行完）：\n" + r.text
                                else r.text,
                            "工具「" + tool.name + "」" +
                                if (r.ok) "执行完成" else "执行失败")
                        store.saveHistory(msgs); syncWorkPage()
                        // 语音说的这一轮结果自动朗读（自动播报关
                        // 也读）；已停止不读，标注不念
                        if ((autoRead || fromVoice) &&
                            gen == Stop.generation) {
                            speaker.feed(r.text.take(600))
                            speaker.flush()
                        }
                    }
                }
            } else if (tool != null) {
                pendingWorkId = workId; pendingFromVoice = fromVoice
                pendingRestoreEpoch = sendEpoch
                traceStep("调用「" + tool.name + "」（" + tool.nameEn +
                    "）可能扣费，等你确认")
                pending = tool to directText; armPendingTimeout()
                beginStreaming("assistant", toolProgress = true)
                activity = "等你确认：" + tool.name
            } else if (deleteIntent) {
                // 短句删除取不出范围/插件关闭：系统明说未执行，
                // 不落回模型让它假报已删
                val msg = ContextualDelete.notExecutedText(
                    lastAssistantText,
                    pluginOff = contextDelete != null)
                traceStep("短句删除未执行：" + msg.take(60))
                msgs = msgs + assistantMsg(msg, "未执行")
                store.saveHistory(msgs); syncWorkPage()
                if (autoRead || fromVoice) {
                    speaker.feed(msg.take(600)); speaker.flush()
                }
            } else {
                busy = true
                val replyBuf = StringBuilder()
                // 回复走流式气泡：逐片只刷最后一气泡，答完才并入 msgs
                beginStreaming("assistant")
                // 聊天这一步（单模型原路 / 自动路由借聊天模型说话共用）：
                // extraHint 带工具结果时让聊天模型基于真结果汇总，
                // 汇总失败也不丢工具结果（fallbackText 兜底显示）
                fun startChat(route: AutoToolRouter.Route? = null,
                              extraHint: String = "",
                              policyOverride: String = "",
                              fallbackText: String = "") {
                    // 路由/工具汇总期间恢复过：旧任务不再发模型，
                    // 旧回复/旧汇总丢弃明说
                    if (discardStaleReply(sendEpoch, "旧回复")) {
                        busy = false; activeWorkId = null; return
                    }
                    // 工具进度气泡切回回复气泡：汇总正文接着在
                    // 同一气泡里长出来，中途补充按打断回复处理
                    if (streamingActive) streamingToolProgress = false
                    else beginStreaming("assistant")
                    // 带工具结果汇总时明说在汇总，不笼统思考中
                    activity = if (fallbackText.isNotEmpty())
                        "正在汇总工具结果…" else "正在想…"
                    // 分清「等模型第一个字」和「生成中」各用了多久：
                    // 调用步记时刻、首字步报等待、完成步报生成时长
                    val modelCallAt = System.currentTimeMillis()
                    var firstTokenAt = 0L
                    traceStep((if (fallbackText.isNotEmpty())
                        "调用聊天模型（" + (route?.chat?.label ?: model) +
                            "）汇总工具结果组织回复"
                        else "调用模型（" +
                            (route?.chat?.label
                                ?: visionProfile?.label ?: model) +
                            "）" + if (imageData.isNotEmpty()) "看图回复"
                            else "生成回复") +
                        "，等待模型第一个字…")
                    streamChat(store, tools, msgs, heavy = isWork,
                        imageDataUri = imageData,
                        // 看图改走的配置只发这一轮，不切换当前配置；
                        // 附照片本就不带工具，suppressTools 再兜一层
                        chatProfile = route?.chat ?: visionProfile,
                        suppressTools = route != null ||
                            visionProfile != null,
                        toolPolicyOverride = policyOverride,
                        contextHint = listOf(
                            nextMergeHint.also { nextMergeHint = "" },
                            if (fromVoice) HeardText.MODEL_HINT else "",
                            CapabilityScanner.summaryForModel(capabilities,
                                canCallTools = imageData.isEmpty() &&
                                    route == null && !useLocal &&
                                    store.modelToolsAuto()),
                            TaskLearning.hintFor(text, forModel = true).let {
                                if (it.isEmpty()) "" else "任务经验：$it"
                            },
                            // 相关记忆才喂回，不相关不硬塞
                            if (autoMemoryOn) AutoMemory.hintForModel(text, memories)
                            else "",
                            extraHint
                        ).filter { it.isNotEmpty() }.joinToString(" "),
                        onChunk = { chunk ->
                            // streamChat 已把片段合并成批，这里只刷流式
                            // 气泡一格，不换整个消息列表、不逐片存盘。
                            // 恢复后旧回复的片不再上屏/朗读，收尾丢弃明说。
                            // 带真工具汇总时模型文字只是未核实解读：
                            // 不朗读、不盖过真结果，气泡先显示真汇总
                            if (store.canWriteAfterRestore(sendEpoch)) {
                                // 首字到达单独记一步并报等待时长：
                                // 分清「等模型」和「正在生成」
                                if (replyBuf.isEmpty()) {
                                    firstTokenAt =
                                        System.currentTimeMillis()
                                    traceStep("模型第一个字到了（等了 " +
                                        formatTraceDuration(
                                            firstTokenAt - modelCallAt) +
                                        "），正在生成回复…")
                                }
                                replyBuf.append(chunk)
                                if (fallbackText.isNotEmpty()) {
                                    streamingText = fallbackText +
                                        "\n\n（模型解读中，未核实，" +
                                        "以上真结果为准）"
                                } else {
                                    // 语音输入这一轮回复自动朗读，
                                    // 自动播报关也读；打字只认开关
                                    if ((autoRead || fromVoice) &&
                                        !Stop.stopped)
                                        speaker.feed(chunk)
                                    streamingText = replyBuf.toString()
                                }
                            }
                        },
                        onDone = {
                            // 回复落盘前核对代次：恢复过就丢弃旧回复
                            // 明说，不 append 不存盘不留重试入口
                            if (discardStaleReply(sendEpoch, "旧回复")) {
                                busy = false; activeWorkId = null
                                return@streamChat
                            }
                            val reply = replyBuf.toString()
                            clearStreaming()
                            // 模型整条只回「已停止」不是正常回答：多半
                            // 照着旧历史的停止标记学。按没返回处理留
                            // 重试，且不把这句存进历史继续教它学。
                            val stopOnly = fallbackText.isBlank() &&
                                !Stop.stopped &&
                                FakeToolCallGuard.isStopOnlyReply(reply)
                            if (reply.isNotBlank() && !stopOnly) {
                                failedRetryText = ""; failedRetryMsgText = ""
                            } else if (fallbackText.isBlank()) {
                                // 没返回内容也算发送失败，留重试入口
                                failedRetryText = text
                                failedRetryHadImage = imageData.isNotEmpty()
                                failedRetryFromVoice = fromVoice
                                failedRetryIsWork = isWork
                                failedRetryWorkId = workId
                                failedRetryMsgText = if (stopOnly)
                                    "模型只回了「已停止」，没正常回答，" +
                                        "点重试或换个模型"
                                else "模型没返回内容，换个说法或检查模型配置"
                            }
                            // 真汇总原文为主体，模型解读分开标注，
                            // 模型翻案/改数字也盖不住真结果
                            val shown = when {
                                fallbackText.isNotEmpty() &&
                                    reply.isNotBlank() &&
                                    reply.trim() != fallbackText.trim() ->
                                    fallbackText +
                                        "\n\n模型解读（未核实，以上" +
                                        "真结果为准）：\n" + reply
                                fallbackText.isNotEmpty() -> fallbackText
                                stopOnly -> "模型只回了「已停止」，没正常" +
                                    "回答。点下面重试，或换个模型再发。"
                                reply.isNotBlank() -> reply
                                else -> "模型没返回内容，换个说法或检查模型配置"
                            }
                            msgs = msgs + assistantMsg(shown,
                                when {
                                    stopOnly -> "模型只回已停止，未正常回答"
                                    reply.isNotBlank() ||
                                        fallbackText.isNotEmpty() ->
                                        "回复生成完成" +
                                            if (firstTokenAt > 0L)
                                                "（生成用了 " +
                                                    formatTraceDuration(
                                                        System.currentTimeMillis() -
                                                            firstTokenAt) +
                                                    "）"
                                            else ""
                                    else -> "模型没返回内容（等了 " +
                                        formatTraceDuration(
                                            System.currentTimeMillis() -
                                                modelCallAt) +
                                        "没等到内容）"
                                })
                            busy = false; activeWorkId = null
                            if ((autoRead || fromVoice) &&
                                !Stop.stopped) {
                                // 汇总路径朗读真结果，不念未核实解读；
                                // 没返回内容把提示念出来，不静默
                                if (fallbackText.isNotEmpty())
                                    speaker.feed(fallbackText.take(600))
                                else if (reply.isBlank())
                                    speaker.feed(shown.take(600))
                                speaker.flush()
                            } else speaker.stop()
                            store.saveHistory(msgs); syncWorkPage()
                        },
                        onErr = { err ->
                            if (discardStaleReply(sendEpoch, "旧回复")) {
                                busy = false; activeWorkId = null
                                return@streamChat
                            }
                            clearStreaming()
                            if (fallbackText.isBlank()) {
                                // 纯模型失败留重试入口（原文保留）；
                                // 带工具汇总兜底的不重试，防工具重复执行
                                failedRetryText = text
                                failedRetryHadImage = imageData.isNotEmpty()
                                failedRetryFromVoice = fromVoice
                                failedRetryIsWork = isWork
                                failedRetryWorkId = workId
                                failedRetryMsgText = err
                            }
                            msgs = msgs + assistantMsg(
                                if (fallbackText.isBlank()) err
                                else fallbackText +
                                    "\n（聊天模型汇总失败：" + err + "）",
                                // 失败步记清：等了多久、首字到没到、
                                // err 里带的 HTTP 状态/错误类型/已重试
                                // 次数（有才有，不编）；放宽到 160 字
                                // 免得重试说明被截掉，traceClean 仍
                                // 脱敏+封顶 240
                                "模型调用失败（" +
                                    (if (firstTokenAt > 0L)
                                        "生成中中断，已生成 " +
                                            formatTraceDuration(
                                                System.currentTimeMillis() -
                                                    firstTokenAt)
                                    else "等了 " + formatTraceDuration(
                                        System.currentTimeMillis() -
                                            modelCallAt) +
                                        "没等到第一个字") +
                                    "）：" + err.take(160))
                            busy = false; activeWorkId = null
                            // 语音这一轮失败也念明原因，不静默
                            if ((autoRead || fromVoice) &&
                                !Stop.stopped) {
                                speaker.feed(err.take(600))
                                speaker.flush()
                            } else speaker.stop()
                            store.saveHistory(msgs); syncWorkPage()
                        },
                        onToolCall = { calls ->
                            // 第二层：模型一次挑几个工具就逐个真执行，
                            // 每个结果进汇总；不认识/禁止记失败不吞
                            // 其余，只有支付类生成先确认（暂停队列）。
                            // 恢复后旧模型挑的工具不执行、回复不落盘
                            if (discardStaleReply(sendEpoch,
                                    "旧回复和工具调用")) {
                                busy = false; activeWorkId = null
                                return@streamChat
                            }
                            val reply = replyBuf.toString()
                            clearStreaming()
                            activeWorkId = null; speaker.stop()
                            traceStep("模型决定调用 " + calls.size +
                                " 个工具：" + calls.joinToString("、") {
                                    it.first })
                            // 带 tool_calls 的前言若已声称办成是
                            // 预先假报：丢弃不落盘，只留真结果
                            if (reply.isNotBlank() &&
                                !FakeToolCallGuard.looksLike(reply, text) &&
                                !FakeToolCallGuard
                                    .containsCompletionClaim(reply, text))
                                msgs = msgs + Msg("assistant", reply,
                                    at = System.currentTimeMillis())
                            store.saveHistory(msgs); syncWorkPage()
                            executeToolQueue(
                                toolQueueItemsFromCalls(tools, calls, text),
                                workId, text, fromVoice,
                                epoch = sendEpoch)
                        })
                }
                // 自动工具路由：纯聊天模型 + toolcall 配置自动配对，
                // 没命中直达的话先让 toolcall 选工具，聊天模型负责说话。
                // 附照片走图片模型、不路由；本地模型不路由。
                val route = if (imageData.isEmpty() && !useLocal)
                    AutoToolRouter.resolve(store) else null
                if (route == null) {
                    startChat()
                } else if (AutoToolRouter.shouldSkipRouter(text)) {
                    // 短句闲聊跳过选工具：不问 toolcall、只发一次聊天请求，
                    // 不并行双请求防重复计费
                    activity = "短句闲聊，跳过选工具，直接聊天…"
                    traceStep("短句闲聊跳过选工具模型（不问 " +
                        route.router.label + "，省一次请求）：直接由聊天模型（" +
                        route.chat.label + "）回答")
                    startChat(route,
                        policyOverride =
                            "这句是短句闲聊，已跳过工具路由：直接正常回答。" +
                                "禁止写「工具·…」冒充调用，禁止声称正在" +
                                "搜索、打开或执行任何操作。")
                } else {
                    activity = "正在自动选工具（" + route.router.label +
                        "，最多等 12 秒）…"
                    traceStep("自动工具路由：先让选工具模型（" +
                        route.router.label + "）判断要不要调用工具，聊天模型（" +
                        route.chat.label + "）负责说话")
                    val routeGen = Stop.generation
                    val historyForRoute = msgs.dropLast(1)
                    AppExecutors.launch {
                        val pick = AutoToolRouter.pick(
                            store, route, tools, historyForRoute, text)
                        runOnUiThread {
                            // 已点停止/已发新任务：旧路由结果作废，不串话
                            if (routeGen != Stop.generation || Stop.stopped)
                                return@runOnUiThread
                            // 选工具期间恢复过：旧路由结果作废明说，
                            // 不再发模型/执行工具
                            if (discardStaleReply(sendEpoch, "旧回复")) {
                                busy = false; activeWorkId = null
                                return@runOnUiThread
                            }
                            when (pick) {
                                is AutoToolRouter.Pick.NoTool -> {
                                    traceStep("选工具模型判断：这句不用工具，直接聊天")
                                    startChat(route,
                                    policyOverride =
                                        "工具路由已检查：这句不需要工具，" +
                                            "直接正常回答。禁止写「工具·…」" +
                                            "冒充调用，禁止声称正在搜索、" +
                                            "打开或执行任何操作。")
                                }
                                is AutoToolRouter.Pick.Failed -> {
                                    traceStep("选工具模型没连上：" +
                                        pick.reason + "，降级直接聊天")
                                    // 路由没连上不堵聊天：明说一句，
                                    // 聊天模型直接答，不假装办了事
                                    notice = pick.reason
                                    startChat(route,
                                        policyOverride =
                                            "这次工具路由没连上、没有工具结果：" +
                                                "正常聊天回答；用户要办事或" +
                                                "查实时信息时明说这次没办成，" +
                                                "请他说直达触发词或稍后再试。" +
                                                "禁止写「工具·…」冒充调用。")
                                }
                                is AutoToolRouter.Pick.Tools -> {
                                    traceStep("选工具模型选中 " +
                                        pick.calls.size + " 个工具：" +
                                        pick.calls.joinToString("、") {
                                            it.first })
                                    // 选了几个就逐个真执行（不认识/
                                    // 禁止记失败不吞其余，支付类确认
                                    // 暂停队列），全部结果汇总喂回
                                    // 聊天模型说话；汇总失败兜底显示
                                    // 真汇总，不丢结果
                                    clearStreaming()
                                    executeToolQueue(
                                        toolQueueItemsFromCalls(
                                            tools, pick.calls, text),
                                        workId, text, fromVoice,
                                        epoch = sendEpoch
                                    ) { summary ->
                                        if (discardStaleReply(sendEpoch,
                                                "工具结果汇总")) {
                                            busy = false
                                            activeWorkId = null
                                        } else if (Stop.stopped) {
                                            msgs = msgs + assistantMsg(
                                                summary, "已停止，工具结果如上")
                                            store.saveHistory(msgs)
                                            syncWorkPage()
                                        } else {
                                            busy = true
                                            startChat(route,
                                                extraHint =
                                                    "以下工具已逐个真正" +
                                                        "执行（成功/失败" +
                                                        "计数见汇总末行，" +
                                                        "失败件没有办" +
                                                        "成），结果汇总" +
                                                        "如下：\n" +
                                                        summary +
                                                        "\n请基于这些真" +
                                                        "结果用中文简洁" +
                                                        "回答用户，数字/" +
                                                        "时间/金额/名字" +
                                                        "原样保留；标了" +
                                                        "失败的如实说没" +
                                                        "办成和原因，不" +
                                                        "要假装成功；结" +
                                                        "果里没有的不要编。",
                                                policyOverride =
                                                    "工具已由自动路由" +
                                                        "逐个尝试，结果" +
                                                        "如上（失败件未" +
                                                        "办成）：只基于结" +
                                                        "果回答，禁止再" +
                                                        "写「工具·…」或" +
                                                        "声称还要调用工具。",
                                                fallbackText = summary)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 测试一份模型配置 = AP1 式能力检测：真发小请求逐项测
        // 聊天/流式/工具/看图/思考，并读上下文长度，结果存回配置卡显示。
        // 当前配置测界面里正在填的值（未保存也测得出，但不冒充已保存配置的
        // 能力，保存后重测才记住）；其它配置测它自己存的值，不切换。
        fun testModelConfig(prof: ModelProfile? = null,
            onDone: ((Boolean, Long) -> Unit)? = null) {
            if (modelTestBusyId.isNotEmpty()) {
                onDone?.invoke(false, 0L); return
            }
            val targetId = prof?.id ?: currentProfileId
            val useDraft = prof == null || prof.id == currentProfileId
            val b = (if (useDraft) base else prof!!.baseUrl).trim()
            val k = (if (useDraft) key else store.profileApiKey(prof!!.id)).trim()
            val m = (if (useDraft) model else prof!!.model).trim()
            val saved = profiles.firstOrNull { it.id == targetId }
            val matchesSaved = saved != null &&
                normalizeModelBaseUrl(b) == normalizeModelBaseUrl(saved.baseUrl) &&
                m == saved.model && k == store.profileApiKey(targetId).trim()
            fun stamp() = java.text.SimpleDateFormat("HH:mm:ss",
                java.util.Locale.CHINA).format(java.util.Date())
            // 重测前先留旧实测对照：完成后显示旧->新变化和上次时间，
            // 失败不覆盖旧实测（record 只记本次成败，caps 保留旧的）
            val oldCaps = saved?.caps ?: ModelCapabilities()
            fun capsTime(c: ModelCapabilities): String =
                if (c.checkedAt > 0) java.text.SimpleDateFormat(
                    "M月d日 HH:mm", java.util.Locale.CHINA)
                    .format(java.util.Date(c.checkedAt)) else "未检测"
            fun capsDiff(old: ModelCapabilities,
                         new: ModelCapabilities): String {
                if (!old.checked)
                    return "上次未检测，本次：" + new.summary()
                val changes = old.badges().zip(new.badges())
                    .filter { (o, n) -> o.second != n.second }
                    .map { (o, n) -> o.first + " " +
                        ModelCapabilities.mark(o.second) + "->" +
                        ModelCapabilities.mark(n.second) }
                val ctxChange = if (old.contextTokens != new.contextTokens)
                    listOf("上下文 " +
                        (if (old.contextTokens > 0)
                            ModelCapabilities.contextText(old.contextTokens)
                         else "?") + "->" +
                        (if (new.contextTokens > 0)
                            ModelCapabilities.contextText(new.contextTokens)
                         else "?")) else emptyList()
                val all = changes + ctxChange
                return "上次（" + capsTime(old) + "）" + old.summary() +
                    if (all.isEmpty()) "；本次与上次一致"
                    else "；变化：" + all.joinToString("、")
            }
            fun latencyText(ms: Long): String =
                if (ms < 1000) ms.toString() + "毫秒"
                else String.format(java.util.Locale.CHINA,
                    "%.1f秒", ms / 1000.0)
            fun finish(ok: Boolean, msg: String, latencyMs: Long = 0L) {
                if (latencyMs > 0) modelTestLatencyMs =
                    modelTestLatencyMs + (targetId to latencyMs)
                if (matchesSaved) {
                    // 只记本次成败+耗时，不动 caps：旧实测保留
                    store.recordProfileTest(targetId, ok,
                        msg + if (latencyMs > 0)
                            "（耗时" + latencyText(latencyMs) + "）" else "")
                    profiles = store.profiles()
                }
                modelTestResult = (if (ok) "✓ 成功 · " else "✕ 失败 · ") +
                    stamp() + (if (msg.isNotEmpty()) "：" + msg else "") +
                    if (!ok && oldCaps.checked)
                        "。本次失败未覆盖上次实测（" + capsTime(oldCaps) +
                            "）：" + oldCaps.summary()
                    else ""
            }
            val invalid = when {
                b.isEmpty() -> "没填接口地址"
                !b.startsWith("https://") -> "地址要以 https:// 开头"
                k.isEmpty() -> "没填密钥"
                m.isEmpty() -> "没填模型"
                else -> ""
            }
            if (invalid.isNotEmpty()) {
                finish(false, invalid); onDone?.invoke(false, 0L); return
            }
            val testGen = ++modelTestGen
            modelTestBusyId = targetId
            modelTestResult = "检测中 1/5：聊天和流式…" +
                if (oldCaps.checked)
                    "（上次 " + capsTime(oldCaps) + "：" +
                        oldCaps.summary() + "）" else ""
            AppExecutors.launch {
                val testStartedAt = System.currentTimeMillis()
                val result = ModelCapabilityProbe.probe(b, k, m) { progress ->
                    runOnUiThread {
                        if (testGen == modelTestGen &&
                            modelTestBusyId == targetId)
                            modelTestResult = progress
                    }
                }
                runOnUiThread {
                    if (testGen != modelTestGen) return@runOnUiThread
                    val latencyMs = System.currentTimeMillis() - testStartedAt
                    modelTestLatencyMs =
                        modelTestLatencyMs + (targetId to latencyMs)
                    val resultMsg = result.message +
                        "（耗时" + latencyText(latencyMs) + "）"
                    modelTestBusyId = ""
                    if (matchesSaved) {
                        // 限流/网络没测成的项不覆盖上次实测结果
                        val old = saved?.caps ?: ModelCapabilities()
                        fun keep(new: String, prev: String) =
                            if (new == ModelCapabilities.UNKNOWN &&
                                prev != ModelCapabilities.UNKNOWN) prev else new
                        val merged = if (result.chatOk) result.caps.copy(
                            tools = keep(result.caps.tools, old.tools),
                            vision = keep(result.caps.vision, old.vision),
                            thinking = keep(result.caps.thinking, old.thinking),
                            stream = keep(result.caps.stream, old.stream),
                            imageGen = keep(result.caps.imageGen, old.imageGen),
                            videoGen = keep(result.caps.videoGen, old.videoGen),
                            contextTokens = if (result.caps.contextTokens > 0)
                                result.caps.contextTokens else old.contextTokens
                        ) else old
                        if (result.chatOk || !old.checked) {
                            store.recordProfileCapabilities(
                                targetId, result.chatOk, resultMsg, merged)
                        } else {
                            store.recordProfileTest(
                                targetId, false, resultMsg)
                        }
                        // 当前配置的工具实测同步进旧学习记录，两处一致；
                        // 本次聊天都没测通时不拿半截结果覆盖旧学习记录
                        if (result.chatOk && targetId == currentProfileId) {
                            when (result.caps.tools) {
                                ModelCapabilities.YES ->
                                    store.learnToolSupport(true)
                                ModelCapabilities.NO ->
                                    store.learnToolSupport(false)
                            }
                        }
                        profiles = store.profiles()
                        modelTestResult =
                            (if (result.chatOk) "✓ 能力检测 · "
                             else "✕ 能力检测 · ") + stamp() +
                                "：" + resultMsg + "。" +
                                if (result.chatOk) capsDiff(old, merged)
                                else if (old.checked)
                                    "本次失败未覆盖上次实测（" +
                                        capsTime(old) + "）：" +
                                        old.summary()
                                else capsDiff(old, merged)
                    } else {
                        // 测的是还没保存的值：只显示对照，不写回旧配置冒充
                        modelTestResult =
                            (if (result.chatOk) "✓ 能力检测（未保存）· "
                             else "✕ 能力检测（未保存）· ") + stamp() +
                                "：" + resultMsg + "。" +
                                capsDiff(oldCaps, result.caps) +
                                "。保存配置后重新检测才会记住"
                    }
                    onDone?.invoke(result.chatOk, latencyMs)
                }
            }
        }

        // 测试全部：一份测完再测下一份（真发请求逐项测，不并发防限流误判），
        // 结果逐份记在各自模型卡上；中途关窗口也照常测完。
        fun testAllModelConfigs(list: List<ModelProfile>) {
            if (list.isEmpty()) return
            if (modelTestBusyId.isNotEmpty()) {
                notice = "正在检测，等测完再测试全部"; return
            }
            val allGen = ++modelTestAllGen
            modelTestAllActive = true
            notice = "开始测试全部 " + list.size + " 个模型，逐个测"
            modelTestAllResults = emptyList()
            val collected =
                mutableListOf<Triple<String, String, Long>>()
            fun next(i: Int) {
                if (allGen != modelTestAllGen) return
                if (i >= list.size) {
                    modelTestAllActive = false
                    val fastest = collected
                        .filter { it.third > 0 }
                        .minByOrNull { it.third }
                    notice = "测试全部完成，结果按耗时排序在下方" +
                        if (fastest != null)
                            "，最快 " + fastest.first else ""
                    return
                }
                // 测之前重读最新配置，避免用旧快照覆盖刚测出的结果
                val fresh = profiles.firstOrNull { it.id == list[i].id }
                    ?: list[i]
                testModelConfig(fresh) { ok, latencyMs ->
                    if (allGen != modelTestAllGen) return@testModelConfig
                    collected += Triple(
                        fresh.model.ifBlank { fresh.name },
                        if (ok) "✓成功" else "✕失败", latencyMs)
                    // 按耗时快→慢排序展示，没测出耗时的排最后
                    modelTestAllResults = collected.sortedBy {
                        if (it.third > 0) it.third else Long.MAX_VALUE }
                    next(i + 1)
                }
            }
            next(0)
        }

        // 停止自动检测：作废代次并取消在飞请求，已测出的标记保留
        fun stopModelAvailCheck() {
            modelAvailGen++; modelAvailBusy = false
            synchronized(modelAvailCalls) {
                modelAvailCalls.forEach { runCatching { it.cancel() } }
                modelAvailCalls.clear()
            }
            modelAvail = modelAvail.mapValues {
                if (it.value == "checking") "fail:已停止检测" else it.value
            }
        }

        // 自动识别能用的：对拉到的每个模型真发一小请求（和聊天同一通路），
        // 标记可用/不可用/需密钥。并发 3 个防限流误判；同地址同密钥测过的不重复测。
        fun probeModelAvailability(
            b: String, k: String, models: List<Pair<String, String>>
        ) {
            val gen = ++modelAvailGen
            val cacheKey = { id: String ->
                normalizeModelBaseUrl(b) + "|" + k.hashCode() + "|" + id
            }
            if (k.isEmpty()) {
                // 没填密钥不发请求，全部标需密钥
                modelAvail = models.associate {
                    it.first to "needkey:没填密钥，填好重新拉取"
                }
                modelAvailBusy = false
                modelAvailDone = models.size; modelAvailTotal = models.size
                return
            }
            val initial = mutableMapOf<String, String>()
            val todo = mutableListOf<String>()
            models.forEach { (id, _) ->
                val cached = synchronized(modelAvailCache) {
                    modelAvailCache[cacheKey(id)]
                }
                if (cached != null) initial[id] = cached
                else { initial[id] = "checking"; todo += id }
            }
            modelAvail = initial
            modelAvailDone = models.size - todo.size
            modelAvailTotal = models.size
            if (todo.isEmpty()) { modelAvailBusy = false; return }
            modelAvailBusy = true
            val client = httpClient.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS).build()
            val pool = AppExecutors.newFixed(3, "ap2-model-probe")
            todo.forEach { id ->
                pool.execute {
                    if (gen != modelAvailGen) return@execute
                    // toolcall 这类只回工具选择的模型必须带 tools 测，
                    // 纯聊天 hi 会被拒、被误标不可用还被「只显示能用的」藏掉
                    fun attempt(withTools: Boolean): String {
                        val body = JSONObject().put("model", id)
                            .put("messages", JSONArray().put(
                                JSONObject().put("role", "user")
                                    .put("content", if (withTools)
                                        "调用 capability_probe，参数 ok 为 true。"
                                        else "hi")))
                            .put("stream", false).put("max_tokens", 64)
                        if (withTools) {
                            body.put("tools", JSONArray().put(JSONObject()
                                .put("type", "function")
                                .put("function", JSONObject()
                                    .put("name", "capability_probe")
                                    .put("description", "能力检测探针")
                                    .put("parameters", JSONObject()
                                        .put("type", "object")
                                        .put("properties", JSONObject()
                                            .put("ok", JSONObject()
                                                .put("type", "boolean")))
                                        .put("required", JSONArray()
                                            .put("ok"))))))
                            body.put("tool_choice", "required")
                        }
                        val call = client.newCall(modelRequest(b, k, body))
                        modelAvailCalls += call
                        return try {
                            call.execute().use { r ->
                                when {
                                    r.isSuccessful -> "ok"
                                    r.code == 401 || r.code == 403 ->
                                        "needkey:" + httpErrorText(r.code,
                                            SharedHttp.limitedTruncate(r, 8192).take(300))
                                            .removePrefix("失败（" + r.code + "）：")
                                    else -> "fail:" + httpErrorText(r.code,
                                        SharedHttp.limitedTruncate(r, 8192).take(300))
                                        .removePrefix("失败（" + r.code + "）：")
                                }
                            }
                        } catch (_: java.net.SocketTimeoutException) {
                            "fail:检测超时"
                        } catch (_: Exception) {
                            "fail:网络不通"
                        } finally {
                            modelAvailCalls -= call
                        }
                    }
                    var verdict = attempt(
                        ModelToolSupport.isToolOnlyModel(b, id))
                    if (verdict.startsWith("fail:") &&
                        ModelToolSupport.looksLikeToolsRequired(400, verdict)) {
                        verdict = attempt(true)
                    }
                    if (gen != modelAvailGen) return@execute
                    // 只缓存能用/需密钥；不可用可能是网络抖动，重新拉取要重试
                    if (!verdict.startsWith("fail")) {
                        synchronized(modelAvailCache) {
                            modelAvailCache[cacheKey(id)] = verdict
                        }
                    }
                    runOnUiThread {
                        if (gen != modelAvailGen) return@runOnUiThread
                        modelAvail = modelAvail + (id to verdict)
                        modelAvailDone++
                        if (modelAvailDone >= modelAvailTotal) {
                            modelAvailBusy = false
                            val okCount = modelAvail.values
                                .count { it == "ok" }
                            modelTestResult = "已拉取 " + modelAvailTotal +
                                " 个模型，能用 " + okCount + " 个" +
                                if (modelAvailOnlyUsable)
                                    "（只显示能用的）" else ""
                        }
                    }
                }
            }
            pool.shutdown()
        }

        /** 取消拉模型列表：代次作废+取消在飞请求，旧结果不回写新配置。 */
        fun cancelModelListFetch() {
            modelListGen++
            runCatching { modelListCall?.cancel() }
            modelListCall = null
            if (modelListBusy) modelListBusy = false
        }
        /** 停止模型检测/测试全部：代次作废，迟到结果不写卡、不续跑下一份。 */
        fun stopModelTest() {
            modelTestGen++; modelTestAllGen++
            modelTestAllActive = false
            if (modelTestBusyId.isNotEmpty()) {
                modelTestBusyId = ""
                modelTestResult = "已停止检测（在飞请求回来也不会写回）"
                notice = "已停止模型检测"
            }
        }

        // 拉服务商模型列表（AP1 同步模型）：GET /models，点选真实 ID；
        // 拉完自动检测每个模型能不能用，默认只显示能用的
        fun fetchModelList() {
            if (modelListBusy) return
            val b = base.trim(); val k = key.trim()
            val m = model.trim()
            if (!HostGuard.isHttpsUrl(b)) {
                modelTestResult = "失败：" + HostGuard.KEY_NOT_SENT_TEXT; return
            }
            val listGen = ++modelListGen
            stopModelAvailCheck()
            modelAvail = emptyMap(); modelAvailDone = 0; modelAvailTotal = 0
            modelListBusy = true; modelTestResult = "正在拉取模型列表…"
            AppExecutors.launch {
                var result = ""
                var fetched: List<Pair<String, String>> = emptyList()
                var fetchedContexts: Map<String, Long> = emptyMap()
                try {
                    val nativeGemini = GeminiNative.isNative(b, k, m)
                    val nativeAnthropic = !nativeGemini &&
                        AnthropicNative.isNative(b, k, m)
                    val reqBuilder = if (nativeGemini) {
                        // Gemini 原生列表同样只用 x-goog-api-key
                        GeminiNative.modelsRequest(b, k).newBuilder()
                    } else if (nativeAnthropic) {
                        // Anthropic 原生列表只用 x-api-key+版本头
                        AnthropicNative.modelsRequest(b, k).newBuilder()
                    } else {
                        Request.Builder()
                            .url(normalizeModelBaseUrl(b) + "/models")
                            .header("Accept", "application/json")
                            .apply {
                                if (k.isNotEmpty()) {
                                    header("Authorization", "Bearer " + k)
                                }
                            }
                    }
                    val call = httpClient.newBuilder()
                        .connectTimeout(15, TimeUnit.SECONDS)
                        .readTimeout(30, TimeUnit.SECONDS).build()
                        .newCall(reqBuilder.build())
                    modelListCall = call
                    call.execute().use { r ->
                            val text = SharedHttp.limitedTruncate(r, 2 * 1024 * 1024)
                            if (!r.isSuccessful) {
                                result = if ((r.code == 401 || r.code == 403) &&
                                    k.isEmpty())
                                    "需密钥：先填密钥再拉取模型列表"
                                else httpErrorText(r.code, text.take(500))
                            } else {
                                fetched = if (nativeGemini) {
                                    fetchedContexts =
                                        GeminiNative.parseModelContexts(text)
                                    GeminiNative.parseModels(text)
                                } else if (nativeAnthropic) {
                                    fetchedContexts = AnthropicNative
                                        .parseModelContexts(text)
                                    AnthropicNative.parseModels(text)
                                } else {
                                    val data = JSONObject(text)
                                        .optJSONArray("data")
                                    val list =
                                        mutableListOf<Pair<String, String>>()
                                    val contexts =
                                        mutableMapOf<String, Long>()
                                    if (data != null) {
                                        for (i in 0 until data.length()) {
                                            val o = data.optJSONObject(i)
                                                ?: continue
                                            val id = o.optString("id").trim()
                                            if (id.isEmpty()) continue
                                            val name = o.optString("name")
                                                .trim().ifEmpty {
                                                    o.optString("display_name")
                                                        .trim()
                                                }
                                            list += id to name
                                            val ctx = ModelCapabilities
                                                .contextFromJson(o)
                                            if (ctx > 0) contexts[id] = ctx
                                        }
                                        fetchedContexts = contexts
                                    }
                                    list.distinctBy { it.first }
                                        .sortedBy { it.first.lowercase() }
                                }
                                result = if (fetched.isEmpty())
                                    "失败：服务商没返回模型列表"
                                else if (k.isEmpty())
                                    "已拉取 " + fetched.size +
                                        " 个模型，都需密钥，填好重新拉取"
                                else "已拉取 " + fetched.size +
                                    " 个模型，正在自动检测能用的…"
                            }
                        }
                } catch (e: java.net.SocketTimeoutException) {
                    result = "失败：超时"
                } catch (_: Exception) {
                    result = "失败：网络不通或地址不对"
                }
                runOnUiThread {
                    // 代次/地址/密钥变了：旧列表不回写（防切配置后串列表）
                    if (listGen != modelListGen ||
                        base.trim() != b || key.trim() != k)
                        return@runOnUiThread
                    modelListCall = null
                    modelListBusy = false; modelList = fetched
                    modelContexts = fetchedContexts
                    modelTestResult = result
                    if (fetched.isNotEmpty()) {
                        probeModelAvailability(b, k, fetched)
                    }
                }
            }
        }

        // 取消确认也要留痕并回写工作页，不然工作页只剩一句没下文、状态对不上
        fun persistShortcuts(list: List<SidebarShortcut>) {
            shortcuts = list.distinctBy { it.id }.take(24)
            store.saveShortcuts(shortcuts)
            // 桌面小组件显示前 4 个快捷，保存后立刻刷新桌面
            DesktopWidget.refresh(this@MainActivity)
        }

        fun runShortcut(sc: SidebarShortcut) {
            if (busy || pending != null) { notice = "正忙着，办完再点快捷"; return }
            when (sc.kind) {
                "app" -> {
                    val conn = connectedApps.firstOrNull { it.pkg == sc.target }
                    if (conn == null) {
                        notice = "「" + sc.title + "」还没接入，先去设置→应用接入打开它"
                        return
                    }
                    showSidebar = false
                    if (conn.level == "open") {
                        val intent = packageManager.getLaunchIntentForPackage(sc.target)
                        if (intent == null) notice = "「" + sc.title + "」打不开"
                        else runCatching {
                            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(intent); notice = "已打开 " + sc.title
                        }.onFailure { notice = "打开「" + sc.title + "」失败" }
                    } else {
                        notice = "正在小窗打开 " + sc.title + "…"
                        AppExecutors.launch {
                            val (_, msg) = ChannelPolicy.openAppWindowed(
                                this@MainActivity, sc.target, sc.title)
                            runOnUiThread { notice = msg }
                        }
                    }
                }
                "script" -> {
                    val tool = tools.firstOrNull { it.nameEn == sc.target }
                    if (tool == null) {
                        notice = "脚本「" + sc.title + "」没启用，去设置→脚本与包开启"
                        return
                    }
                    showSidebar = false; showSettings = false; zone = "chat"
                    // 脚本快捷直接执行，不弹确认
                    executeToolNow(tool, sc.arg.ifBlank { sc.title },
                        null, sc.title)
                }
                else -> {
                    showSidebar = false; showSettings = false; zone = "chat"
                    input = sc.arg.ifBlank { sc.title }
                    send()
                }
            }
        }

        // timeout=true 是 120 秒无人确认的自动拒绝：明说超时未执行，
        // 队列里只作废确认项、其余照办（与手动取消同一语义）
        fun cancelPending(timeout: Boolean = false) {
            val p = pending ?: return
            disarmPendingTimeout()
            pending = null; pendingFromVoice = false
            if (voiceListening && !callActive) cancelListening()
            // 恢复前挂的待确认：整队作废明说，不续跑剩余工具、
            // 不往恢复后的历史里写取消消息
            val pendingEpoch = if (pendingQueueActive)
                pendingQueueRestoreEpoch else pendingRestoreEpoch
            if (discardStaleReply(pendingEpoch,
                    "待确认工具「" + p.first.name + "」")) {
                pendingQueueActive = false
                pendingQueueRest = emptyList()
                pendingQueueResults = emptyList()
                pendingQueueOnDone = null
                pendingQueueFromVoice = false
                pendingWorkId = null
                busy = false
                return
            }
            if (timeout) {
                traceStep("确认超时（120秒无人确认），自动取消「" +
                    p.first.name + "」，未执行")
                notice = "确认超时（120秒无人确认），已自动取消「" +
                    p.first.name + "」，未执行"
                activity = "确认超时，已取消未执行"
            }
            if (pendingQueueActive) {
                // 多工具队列里取消只作废确认项，其余照样逐个跑
                val results = pendingQueueResults + ToolQueueResult(
                    p.first.name, false,
                    if (timeout)
                        "确认超时（120秒无人确认），已自动取消「" +
                            p.first.name + "」，未执行"
                    else "已取消执行「" + p.first.name + "」，未执行")
                val rest = pendingQueueRest
                pendingQueueRest = emptyList()
                pendingQueueResults = emptyList()
                when {
                    rest.isEmpty() -> finishToolQueue(
                        ToolQueueOutcome(results), toolGen)
                    Stop.stopped -> finishToolQueue(ToolQueueOutcome(
                        results + ToolQueueResult("", false,
                            "已停止，剩余 " + rest.size + " 个工具未执行"),
                        aborted = true), toolGen)
                    else -> runToolQueue(rest, false, results)
                }
                return
            }
            clearStreaming()
            msgs = msgs + assistantMsg(
                if (timeout)
                    "确认超时（120秒无人确认），已自动取消执行「" +
                        p.first.name + "」，未执行"
                else "已取消执行「${p.first.name}」，未执行",
                if (timeout) "确认超时自动取消，未执行"
                else "你取消了「" + p.first.name + "」，未执行")
            store.saveHistory(msgs)
            syncWorkPageById(pendingWorkId); pendingWorkId = null
        }

        /** 直接执行一个工具（不弹确认）：模型调用/快捷脚本/扣费确认后共用。
         *  禁止级仍拒绝；进度、停止代次、结果留痕和以前确认卡执行一致。 */
        fun executeToolNow(tool: Tool, text: String, workId: Long?,
                           logText: String = text,
                           epoch: Long = store.restoreEpoch(),
                           fromVoice: Boolean = false) {
            pending = null; pendingFromVoice = false
            if (voiceListening && !callActive) cancelListening()
            // 恢复中/恢复前确认的工具不执行并明说
            if (store.isRestoring()) {
                notice = "正在恢复备份，「" + tool.name +
                    "」未执行；恢复完成后再发"
                pendingWorkId = null
                return
            }
            if (discardStaleReply(epoch,
                    "待确认工具「" + tool.name + "」")) {
                pendingWorkId = null
                return
            }
            traceBeginIfIdle("调用工具「" + tool.name + "」（" + tool.nameEn + "）")
            if (tool.risk == Risk.BLOCK) {
                msgs = msgs + assistantMsg(
                    "「${tool.name}」属于禁止操作，Aperio 不执行",
                    "禁止工具，拒绝执行")
                store.saveHistory(msgs); syncWorkPageById(workId)
                pendingWorkId = null
                return
            }
            pendingWorkId = workId
            Stop.reset(); busy = true
            if (!callActive)
                beginStreaming("assistant", toolProgress = true)
            // 本函数入口就是任务开始（确认后/模型调用都从这里进，
            // 上面刚 reset 开新任务），在这里领令牌传给执行层
            val stopToken = Stop.token()
            activity = toolActionLabel(tool, text)
            traceStep(toolActionLabel(tool, text).removeSuffix("…") +
                "（" + tool.nameEn + "），参数：" + text.take(100))
            val gen = toolGen
            val unlisten = ToolProgress.listen { progressText ->
                traceStep(progressText)
                runOnUiThread {
                    if (gen == toolGen) activity = progressText
                }
            }
            // 通知权限按需申请：只有内部提醒才需要
            if (tool.nameEn == "set_reminder" && isInternalReminder(text) &&
                android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            AppExecutors.launch {
                val r = runToolSafely(tool, this@MainActivity, text, stopToken)
                runOnUiThread {
                    unlisten()
                    // 工具执行期间恢复过：结果丢弃明说，不落盘不寄存
                    if (discardStaleReply(epoch, "工具结果")) {
                        busy = false; pendingWorkId = null
                        return@runOnUiThread
                    }
                    TaskLog.log("$logText -> " + if (r.ok) "成功" else "失败")
                    TaskLearning.record(tool.name, logText, r.ok, r.text)
                    if (gen != toolGen) {
                        // 用户已停止：结果如实寄存，不打乱新任务
                        val note = "已停止：刚才的工具可能已执行完，结果是：" + r.text
                        if (busy) {
                            deferredMsg = note
                            deferredWorkId = pendingWorkId
                            deferredRestoreEpoch = epoch
                            deferredTrace = traceFinish("已停止，工具结果寄存").second
                        } else {
                            clearStreaming()
                            msgs = msgs + assistantMsg(note,
                                "已停止，工具「" + tool.name + "」结果如上")
                            store.saveHistory(msgs)
                            syncWorkPageById(pendingWorkId)
                        }
                        pendingWorkId = null
                    } else {
                        busy = false; clearStreaming()
                        msgs = msgs + assistantMsg(
                            if (r.ok || r.text.startsWith("失败") ||
                                "未执行" in r.text.take(30)) r.text
                            else "失败：" + r.text,
                            "工具「" + tool.name + "」" +
                                if (r.ok) "执行完成" else "执行失败")
                        store.saveHistory(msgs)
                        syncWorkPageById(pendingWorkId)
                        pendingWorkId = null
                        if ((autoRead || fromVoice) &&
                            !Stop.stopped) {
                            speaker.feed(r.text.take(600))
                            speaker.flush()
                        }
                    }
                }
            }
        }

        /**
         * 多工具逐个真执行（模型多 tool_calls/直达多件/自动路由多选
         * 共用）：顺序跑、每个结果都进汇总，一个失败不吞其余；
         * 支付类确认暂停队列等确认，确认/取消后接着跑剩余；
         * 停止中断剩余并明说。onDone 给汇总（如喂回聊天模型说话），
         * 不给就直接汇总成一条消息。一次上限在队列里封顶明说。
         */
        fun executeToolQueue(items: List<ToolQueueItem>, workId: Long?,
                             logText: String, fromVoice: Boolean = false,
                             epoch: Long = store.restoreEpoch(),
                             directLabel: String = "",
                             onDone: ((String) -> Unit)? = null) {
            if (items.isEmpty()) {
                onDone?.invoke("没有工具结果，未执行"); return
            }
            // 恢复中/恢复前排的工具队列不执行并明说
            if (store.isRestoring()) {
                notice = "正在恢复备份，工具未执行；恢复完成后再发"
                busy = false; activeWorkId = null
                return
            }
            if (discardStaleReply(epoch, "工具调用")) {
                busy = false; activeWorkId = null
                return
            }
            pendingQueueRestoreEpoch = epoch
            pendingRestoreEpoch = epoch
            pendingQueueActive = true
            pendingQueueRest = emptyList()
            pendingQueueResults = emptyList()
            pendingQueueLog = logText
            pendingQueueFromVoice = fromVoice
            pendingQueueOnDone = onDone
            pendingQueueDirectLabel = directLabel
            pendingWorkId = workId
            traceBeginIfIdle("准备调用 " + items.size + " 个工具：" +
                items.joinToString("、") {
                    when (it) {
                        is ToolQueueItem.Run -> it.tool.name + "（" +
                            it.tool.nameEn + "）"
                        is ToolQueueItem.Failed -> it.name + "（未执行）"
                    }
                })
            runToolQueue(items, false, emptyList())
        }

        fun runToolQueue(items: List<ToolQueueItem>,
                         confirmedFirst: Boolean,
                         priorResults: List<ToolQueueResult>) {
            if (voiceListening && !callActive) cancelListening()
            busy = true
            // 队列执行全程挂实时步骤气泡（第几个/共几个、当前步
            // 计时、下一步）；汇总生成时同一气泡接着显示回复
            if (!callActive)
                beginStreaming("assistant", toolProgress = true)
            val total = priorResults.count { it.first.isNotEmpty() } +
                items.size
            activity = if (total > 1)
                "准备逐个调用 " + total + " 个工具…"
            else items.filterIsInstance<ToolQueueItem.Run>()
                .firstOrNull()?.let { toolActionLabel(it.tool, it.arg) }
                ?: "正在调用工具…"
            // 通知权限按需申请：队列里有内部提醒才需要
            if (items.filterIsInstance<ToolQueueItem.Run>().any {
                    it.tool.nameEn == "set_reminder" &&
                        isInternalReminder(it.arg) } &&
                android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            val gen = toolGen
            val stopToken = Stop.token()
            var doneCount = priorResults.count { it.first.isNotEmpty() }
            val unlisten = ToolProgress.listen { progressText ->
                traceStep(progressText)
                runOnUiThread {
                    if (gen == toolGen) activity = progressText
                }
            }
            AppExecutors.launch {
                val outcome = runToolQueueSequential(
                    this@MainActivity, items, token = stopToken,
                    confirmedFirst = confirmedFirst,
                    priorResults = priorResults,
                    isAborted = {
                        Stop.isStopped(stopToken) || gen != toolGen ||
                            mergeSupplement.isNotEmpty() },
                    onProgress = { tool, arg, index, all ->
                        // 与通话队列一致：每个工具开始也记一步
                        // （i/n、中文名、英文名、参数摘要），
                        // 开始→完成两步时间戳就是这个工具耗时；
                        // 参数经 traceClean 脱敏，不带密钥
                        traceStep("（" + index + "/" + all + "）" +
                            toolActionLabel(tool, arg).removeSuffix("…") +
                            "（" + tool.nameEn + "），参数：" +
                            arg.take(100))
                        runOnUiThread {
                            if (gen == toolGen) activity =
                                if (all > 1) "（" + index + "/" + all +
                                    "）" + toolActionLabel(tool)
                                else toolActionLabel(tool, arg)
                        }
                    },
                    onEach = { tool, _, r ->
                        traceStep("工具「" + tool.name + "」（" +
                            tool.nameEn + "）" +
                            if (r.ok) "完成" else
                            "失败：" + r.text.take(100))
                        TaskLog.log(pendingQueueLog + " -> " +
                            if (r.ok) "成功" else "失败")
                        TaskLearning.record(tool.name, pendingQueueLog,
                            r.ok, r.text)
                        doneCount++
                        val label = toolDoneLabel(tool, r.ok,
                            doneCount, total)
                        runOnUiThread {
                            if (gen == toolGen) activity = label
                        }
                    },
                    onNeedConfirm = { item, rest, results ->
                        runOnUiThread {
                            pendingQueueRest = rest
                            pendingQueueResults = results
                            pending = item.tool to item.arg
                            armPendingTimeout()
                            traceStep("等你确认：" + item.tool.name +
                                if (rest.isNotEmpty())
                                    "（后面还有 " + rest.size + " 个）"
                                else "")
                            pendingFromVoice = pendingQueueFromVoice
                            busy = false
                            activity = "等你确认：" + item.tool.name +
                                if (rest.isNotEmpty())
                                    "（后面还有 " + rest.size + " 个）"
                                else ""
                            store.saveHistory(msgs)
                            syncWorkPageById(pendingWorkId)
                        }
                    })
                runOnUiThread {
                    unlisten()
                    // 暂停等确认：状态已存，确认/取消时续跑
                    if (!outcome.paused) finishToolQueue(outcome, gen)
                }
            }
        }

        fun finishToolQueue(outcome: ToolQueueOutcome, gen: Int) {
            val queueFromVoice = pendingQueueFromVoice
            val directLabel = pendingQueueDirectLabel
            pendingQueueDirectLabel = ""
            val okCount = outcome.results.count {
                it.first.isNotEmpty() && it.second }
            val failCount = outcome.results.count {
                it.first.isNotEmpty() && !it.second }
            val summary = FakeToolCallGuard.queueLabel(
                directLabel, okCount, failCount) +
                formatToolQueueResults(outcome.results)
            val onDone = pendingQueueOnDone
            val wid = pendingWorkId
            pendingQueueActive = false
            pendingQueueRest = emptyList()
            pendingQueueResults = emptyList()
            pendingQueueOnDone = null
            pendingQueueFromVoice = false
            if (pendingWorkId == wid) pendingWorkId = null
            // 队列跑期间恢复过：汇总丢弃明说，不落盘不寄存
            // 不喂模型；中途补充保留，effect 会按新代次发送
            if (discardStaleReply(pendingQueueRestoreEpoch,
                    "工具结果汇总")) {
                busy = false; activeWorkId = null
                return
            }
            if (outcome.aborted && gen == toolGen &&
                mergeSupplement.isNotEmpty() && !Stop.stopped) {
                // 用户中途补充：已完成结果进历史，剩余停下，
                // 补充随即合并发送，模型结合结果+补充接着办
                busy = false; clearStreaming()
                msgs = msgs + assistantMsg(
                    summary + "\n（收到补充，剩余先停下合并处理）",
                    "工具执行中收到补充，合并处理")
                store.saveHistory(msgs); syncWorkPageById(wid)
                return
            }
            if (outcome.aborted || gen != toolGen) {
                // 已停止：已完成结果和剩余未执行如实寄存/显示，
                // 不再喂模型汇总打乱新任务
                val note = if ("已停止" in summary) summary
                    else "已停止。\n" + summary
                if (busy && gen != toolGen) {
                    deferredMsg = note; deferredWorkId = wid
                    deferredRestoreEpoch = pendingQueueRestoreEpoch
                    deferredTrace = traceFinish("已停止，剩余工具未执行").second
                } else {
                    busy = false; clearStreaming()
                    msgs = msgs + assistantMsg(note,
                        "已停止，剩余工具未执行")
                    store.saveHistory(msgs); syncWorkPageById(wid)
                }
                return
            }
            busy = false
            activity = if (outcome.results.any {
                    it.first.isNotEmpty() && !it.second })
                "工具执行完，有失败，看结果" else "工具执行完成"
            if (onDone != null) {
                traceStep("工具跑完：成功 " + okCount + " 件，失败 " +
                    failCount + " 件，汇总结果交给下一步")
                onDone(summary + "\n（系统计数：成功 " + okCount +
                    " 件，失败 " + failCount + " 件）")
            } else {
                clearStreaming()
                msgs = msgs + assistantMsg(summary,
                    "工具执行完：成功 " + okCount + " 件，失败 " +
                        failCount + " 件")
                store.saveHistory(msgs); syncWorkPageById(wid)
                // 语音这一轮工具结果自动朗读；有 onDone 的汇总
                // 由聊天模型那步朗读，这里不重复念
                if ((autoRead || queueFromVoice) && !Stop.stopped) {
                    speaker.feed(summary.take(600)); speaker.flush()
                }
            }
        }

        fun executePending() {
            val p = pending ?: return
            // 恢复中确认不执行，待确认保留；恢复完代次失效
            // 再确认就整队作废明说（cancelPending 里丢弃）
            if (store.isRestoring()) {
                notice = "正在恢复备份，「" + p.first.name +
                    "」未执行；恢复完成后再确认"
                return
            }
            val pendingEpoch = if (pendingQueueActive)
                pendingQueueRestoreEpoch else pendingRestoreEpoch
            if (!store.canWriteAfterRestore(pendingEpoch)) {
                cancelPending()
                return
            }
            disarmPendingTimeout()
            // 本机今日生成次数：确认执行就记一次（成功失败都算尝试，
            // 只作本机参考，不代表供应商剩余额度）
            if (p.first.nameEn in
                listOf("generate_image", "generate_video")) {
                store.recordMediaGenToday()
            }
            if (pendingQueueActive) {
                // 确认后从确认项接着逐个跑剩余队列
                pending = null; pendingFromVoice = false
                val rest = pendingQueueRest
                val results = pendingQueueResults
                pendingQueueRest = emptyList()
                pendingQueueResults = emptyList()
                Stop.reset() // 刚确认，解除之前的停止标记
                runToolQueue(
                    listOf(ToolQueueItem.Run(p.first, p.second)) + rest,
                    true, results)
                return
            }
            executeToolNow(p.first, p.second, pendingWorkId,
                epoch = pendingRestoreEpoch,
                fromVoice = pendingFromVoice)
        }

        /** 等扣费确认时的一句回复：说/打「确认」真执行，「取消」作废，
         *  其他话不冒充确认（返回 false，确认还留着）。 */
        fun handlePendingReply(heard: String): Boolean {
            if (pending == null) return false
            val clean = heard.replace(Regex("[\\s，。！？、,.!?]"), "")
            val confirmWords = setOf("确认", "确认执行", "执行", "执行吧",
                "生成", "生成吧", "开始吧", "就这样", "好的", "好", "嗯",
                "确认吧", "好的确认", "可以", "行")
            val cancelWords = setOf("取消", "不要了", "算了", "别了",
                "不用了", "停止", "不要", "别生成", "不生成")
            val isConfirm = clean in confirmWords ||
                clean.startsWith("确认执行") ||
                clean.startsWith("确认生成")
            // 恢复中说确认不执行（待确认保留）；恢复后旧待确认
            // 说确认/取消都整队作废明说，不往恢复后历史写这句
            if (isConfirm && store.isRestoring()) {
                notice = "正在恢复备份，未执行；恢复完成后再确认"
                return true
            }
            val pendingEpoch = if (pendingQueueActive)
                pendingQueueRestoreEpoch else pendingRestoreEpoch
            if ((isConfirm || clean in cancelWords) &&
                !store.canWriteAfterRestore(pendingEpoch)) {
                cancelPending()
                return true
            }
            return when {
                clean in confirmWords || clean.startsWith("确认执行") ||
                    clean.startsWith("确认生成") -> {
                    traceStep("你确认了，继续执行")
                    msgs = msgs + Msg("user", heard,
                        at = System.currentTimeMillis())
                    store.saveHistory(msgs)
                    executePending()
                    true
                }
                clean in cancelWords -> {
                    traceStep("你取消了")
                    msgs = msgs + Msg("user", heard,
                        at = System.currentTimeMillis())
                    store.saveHistory(msgs)
                    cancelPending()
                    true
                }
                else -> false
            }
        }

        // 原 App 里每轮重组现算；改 getter 后由读取处订阅状态，值不变
        val statusText: String get() = when {
            callActive -> callStatus.ifBlank { "通话中" }
            pending != null -> activity
            busy -> activity
            cloudBusy -> "正在备份/恢复…"
            acctBusy -> "正在验证账号…"
            else -> "就绪"
        }
    }

    /**
     * launcher 注册与 effect（原 App() 里与状态声明交错的部分抽出）。
     * 相对顺序与原来一致且全部无条件调用，remember 槽位顺序不变；
     * 在密度缩放的 CompositionLocalProvider 之外调用，与原来位置一致。
     */
    @Composable
    private fun initLaunchersAndEffects(s: AppState) {
        with(s) {
            // 草稿/分区 rememberSaveable：旋转/进程重建后恢复输入与所在分区
            // （密钥不进保存状态；超长草稿不存，防保存包过大）
            var savedInput by rememberSaveable { mutableStateOf<String?>(null) }
            var savedPeerInput by rememberSaveable { mutableStateOf<String?>(null) }
            var savedSection by rememberSaveable { mutableStateOf<String?>(null) }
            var savedZone by rememberSaveable { mutableStateOf<String?>(null) }
            var savedDraft by rememberSaveable {
                mutableStateOf<String?>(null) }
            LaunchedEffect(Unit) {
                savedInput?.let { if (input.isEmpty()) input = it }
                savedPeerInput?.let { if (peerInput.isEmpty()) peerInput = it }
                savedSection?.let { settingsSection = it }
                savedZone?.let { if (it == "chat" || it == "work") zone = it }
                savedDraft?.let { raw ->
                    val d = raw.split("\u0001")
                    if (draftName.isEmpty() && d.size >= 4) {
                        draftName = d[0]; draftBase = d[1]
                        draftModel = d[2]; draftVoice = d[3]
                    }
                }
            }
            LaunchedEffect(input) {
                savedInput = input.takeIf { it.length <= 20_000 } }
            LaunchedEffect(peerInput) {
                savedPeerInput = peerInput.takeIf { it.length <= 20_000 } }
            LaunchedEffect(settingsSection) { savedSection = settingsSection }
            LaunchedEffect(zone) { savedZone = zone }
            LaunchedEffect(draftName, draftBase, draftModel, draftVoice) {
                savedDraft = listOf(draftName, draftBase, draftModel,
                    draftVoice).joinToString("\u0001")
            }
            micPermission = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                if (granted) beginListening(false)
                else notice = "没给麦克风权限，语音输入用不了。想用去系统设置→应用→Aperio→权限里打开麦克风"
            }
            // Muse 网页内嵌：文件上传选择 + 网页语音麦克风权限
            museWebFileLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) { result ->
                val cb = MuseWeb.pendingFileCallback
                MuseWeb.pendingFileCallback = null
                cb?.onReceiveValue(
                    android.webkit.WebChromeClient.FileChooserParams
                        .parseResult(result.resultCode, result.data))
            }
            museWebMicPermission = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                val req = museWebMicRequest
                museWebMicRequest = null
                if (granted) {
                    req?.grant(arrayOf(android.webkit.PermissionRequest
                        .RESOURCE_AUDIO_CAPTURE))
                } else {
                    req?.deny()
                    notice = "没给麦克风权限，Muse 网页语音用不了"
                }
            }
            micGuidePermission = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                notice = if (granted) "已开启麦克风权限" else "没给麦克风权限，语音输入用不了"
            }
            notifPermission = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                notice = if (granted) "已开启通知权限" else "没给通知权限，提醒可能不弹"
            }
            fileLauncher = rememberLauncherForActivityResult(
                OpenDocumentOrGetContent()
            ) { uri ->
                if (uri != null) {
                    // Muse 网页附件走网页自带上传；专用页仍走中转附件；
                    // 普通模型保持原样分析
                    when {
                        // 专用页优先：以前 useMuse 在前，Muse 专用页
                        // 点添加附件会被网页提示挡掉，文件加不进去
                        peerChat == "muse" -> attachFile(uri, "文件")
                        useMuse -> notice =
                            "Muse 网页里点附件按钮选文件发送"
                        else -> attachChatFile(uri)
                    }
                }
            }
            localModelImportLauncher = rememberLauncherForActivityResult(
                OpenDocumentOrGetContent()
            ) { uri ->
                if (uri == null) return@rememberLauncherForActivityResult
                AppExecutors.launch {
                    var name = "imported-model.gguf"
                    try {
                        contentResolver.query(uri, null, null, null, null)?.use { c ->
                            if (c.moveToFirst()) {
                                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (ni >= 0) name = c.getString(ni) ?: name
                            }
                        }
                    } catch (_: Exception) { }
                    val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                        .let { if (it.lowercase().endsWith(".gguf")) it else "$it.gguf" }
                    val dest = java.io.File(LocalModels.dir(this@MainActivity), safe)
                    val part = java.io.File(dest.parentFile, safe + ".part")
                    val ok = try {
                        contentResolver.openInputStream(uri)?.use { input ->
                            part.outputStream().use { input.copyTo(it) }
                        } != null && LocalModels.isGguf(part) &&
                            run {
                                if (dest.exists()) dest.delete()
                                part.renameTo(dest)
                            }
                    } catch (_: Exception) { false }
                    if (!ok) part.delete()
                    runOnUiThread {
                        localTick++
                        notice = if (ok) "已导入本地模型：" + safe
                            else "导入失败：不是 GGUF 模型文件或读不了"
                    }
                }
            }

            pairScanLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) { result ->
                val parsed = com.google.zxing.integration.android.IntentIntegrator
                    .parseActivityResult(result.resultCode, result.data)
                val content = parsed?.contents
                if (content.isNullOrBlank()) {
                    notice = "没扫到配对码"
                    return@rememberLauncherForActivityResult
                }
                try {
                    val o = JSONObject(content)
                    when (o.optString("kind")) {
                        "muse-connect", "muse-relay" -> {
                            // 扫码配对一次完成：连接码带齐中转信息，不填令牌；
                            // 已填令牌不覆盖，保留作 GitHub 兜底
                            val (paired, pairMsg) = MuseRelay.applyPairing(store, o)
                            if (!paired) {
                                            notice = pairMsg
                                cloudStatus = pairMsg
                            } else {
                                museRelayRepo = store.museRelayRepo
                                museLinkMode = "cloud"
                                // 扫码连接后备份/恢复默认走 Muse 中转
                                backupTarget = "muse"; store.backupTarget = "muse"
                                restoreSource = "muse"; store.restoreSource = "muse"
                                notice = pairMsg
                                cloudStatus = pairMsg
                                AppExecutors.launch {
                                    val (ok, msg) = MuseRelay.sync(store)
                                    runOnUiThread {
                                        nodeInboxTick++
                                        cloudStatus = if (ok) {
                                            "Muse 已连接，可一键备份/恢复"
                                        } else msg
                                        notice = msg
                                    }
                                }
                            }
                        }
                        "pc-relay" -> {
                            store.museRelayProvider = "github"
                            museRelayRepo = o.optString("repo")
                            store.museRelayRepo = museRelayRepo
                            store.pcRelaySecret = o.optString("secret")
                            pcLinkMode = "remote"; store.pcLinkMode = "remote"
                            notice = "电脑远程配对完成，同步中…"
                            AppExecutors.launch {
                                val (ok, msg) = PcRelay.sync(store)
                                runOnUiThread { nodeInboxTick++; notice = msg }
                            }
                        }
                        "device" -> {
                            // 设备互连扫码：地址+临时邀请码，马上连接
                            val addr = o.optString("address")
                            val code = o.optString("code")
                            if (addr.isBlank() || code.isBlank()) {
                                notice = "二维码里没有设备地址或邀请码"
                            } else {
                                peerAddress = addr; peerInviteCode = code
                                settingsSection = "device"
                                showSettings = true; showSidebar = false
                                notice = "已扫到「" + o.optString("name")
                                    .ifEmpty { "对方设备" } + "」，正在连接…"
                                connectPeerDevice(addr, code)
                            }
                        }
                        "node", "pc", "computer" -> {
                            // 电脑扫码优先：自动填地址和连接码，马上测试连接
                            val addr = o.optString("address").ifBlank {
                                val h = o.optString("host")
                                val pt = o.optInt("port", 8765)
                                if (h.isBlank()) "" else h + ":" + pt
                            }
                            val code = o.optString("code")
                                .ifBlank { o.optString("pairCode") }
                            if (addr.isBlank()) {
                                notice = "二维码里没有电脑地址"
                            } else {
                                notice = "已扫到电脑端，正在连接…"
                                testPcConnection(addr, code)
                            }
                        }
                        else -> {
                                    notice = "这不是 Aperio 配对码"
                        }
                    }
                } catch (_: Exception) {
                    notice = "这不是 Aperio 配对码"
                }
            }
            localBackupLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("application/json")
            ) { uri ->
                val envelope = pendingLocalEnvelope
                pendingLocalEnvelope = ""
                if (uri == null || envelope.isEmpty()) {
                    cloudBusy = false
                    cloudStatus = "已取消，未备份到本地文件"
                    return@rememberLauncherForActivityResult
                }
                AppExecutors.launch {
                    val ok = try {
                        contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(envelope.toByteArray(Charsets.UTF_8))
                        } != null
                    } catch (_: Exception) { false }
                    runOnUiThread {
                        cloudBusy = false
                        if (ok) store.cloudLastAt = System.currentTimeMillis()
                        cloudStatus = if (ok) {
                            "已备份到本地文件（加密包，记住备份密码）"
                        } else {
                            "写本地文件失败，未备份，换个位置再试"
                        }
                        store.cloudLastStatus = cloudStatus
                    }
                }
            }
            localRestoreLauncher = rememberLauncherForActivityResult(
                OpenDocumentOrGetContent()
            ) { uri ->
                if (uri == null) {
                    cloudBusy = false
                    cloudStatus = "已取消，未恢复"
                    return@rememberLauncherForActivityResult
                }
                // 选好文件才开恢复门闩：读文件+解密+import 全程
                // 包住，收尾回主线程关；选文件期间不占门闩
                val restoreToken = beginRestoreGate()
                if (restoreToken == null) {
                    cloudBusy = false
                    return@rememberLauncherForActivityResult
                }
                cloudBusy = true; cloudStatus = "正在读本地备份文件…"
                try { AppExecutors.launch {
                    val envelope = try {
                        contentResolver.openInputStream(uri)?.use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(256 * 1024)
                            var tooBig = false
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (out.size() + n > 20 * 1024 * 1024) {
                                    tooBig = true; break
                                }
                                out.write(buf, 0, n)
                            }
                            if (tooBig) null
                            else String(out.toByteArray(), Charsets.UTF_8)
                        }
                    } catch (_: Exception) { null }
                    if (envelope.isNullOrBlank()) {
                        runOnUiThread {
                            try {
                                cloudBusy = false
                                cloudStatus = "这个文件读不了或太大了，未恢复"
                                store.cloudLastStatus = cloudStatus
                            } finally {
                                endRestoreGate(restoreToken)
                            }
                        }
                    } else {
                        val (plain, openError) = runCatching {
                            LocalBackup.open(envelope, backupPw)
                        }.getOrElse {
                            null to "解密本地备份失败，未恢复"
                        }
                        runOnUiThread {
                            try {
                                cloudBusy = false
                                cloudStatus = if (plain != null) {
                                    // 成功时 openError 是提示（旧包未做
                                    // SHA-256 校验），拼在结果后面明说
                                    applyRestoredBackup(plain) +
                                        if (openError.isNotBlank())
                                            "（" + openError + "）" else ""
                                } else openError
                                store.cloudLastStatus = cloudStatus
                            } finally {
                                endRestoreGate(restoreToken)
                            }
                        }
                    }
                } } catch (_: Exception) {
                    cloudBusy = false
                    cloudStatus = "读本地备份文件失败，未恢复"
                    endRestoreGate(restoreToken)
                }
            }
            pcFileLauncher = rememberLauncherForActivityResult(
                OpenDocumentOrGetContent()
            ) { uri ->
                if (uri == null) return@rememberLauncherForActivityResult
                val addr = pcAddress.trim()
                if (addr.isEmpty()) { pcStatus = "先填电脑端地址，再传文件"; return@rememberLauncherForActivityResult }
                if (!DeviceLink.isValidPeerAddress(addr)) {
                    pcStatus = "电脑端地址不对：填 地址:端口，如 192.168.1.10:8765，未传"
                    return@rememberLauncherForActivityResult
                }
                pcBusy = true; pcStatus = "正在传文件到 " + addr + "…"
                AppExecutors.launch {
                    val result = runCatching {
                        var name = "ap2-file"
                        contentResolver.query(uri, null, null, null, null)?.use { c ->
                            if (c.moveToFirst()) {
                                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (ni >= 0) name = c.getString(ni) ?: name
                            }
                        }
                        val bytes = contentResolver.openInputStream(uri)?.use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(256 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (out.size() + n > 50 * 1024 * 1024) {
                                    throw IllegalStateException("too large")
                                }
                                out.write(buf, 0, n)
                            }
                            out.toByteArray()
                        } ?: throw IllegalStateException("read fail")
                        val client = SharedHttp.base.newBuilder()
                            .connectTimeout(10, TimeUnit.SECONDS)
                            .writeTimeout(60, TimeUnit.SECONDS).build()
                        // 只走 LanAuth 签名：连接码原文不上网，
                        // 签名覆盖正文哈希+带查询串的完整路径
                        // （rawPath 取 OkHttp 规范化后的
                        // encodedPath+查询，与电脑端请求行逐字一致）
                        val code = store.pcPairCode
                        if (code.length < 6) {
                            "连接码至少 6 位且两边一致才能传文件，未传"
                        } else {
                            val body = bytes.toRequestBody(
                                "application/octet-stream".toMediaType())
                            val url = "http://" + addr +
                                "/upload?filename=" +
                                java.net.URLEncoder.encode(name, "UTF-8")
                            val httpUrl = Request.Builder().url(url)
                                .build().url
                            val rawPath = httpUrl.encodedPath +
                                (httpUrl.encodedQuery?.let {
                                    "?" + it } ?: "")
                            val nonce = LanAuth.newNonce()
                            val reqBuilder = Request.Builder().url(url)
                                .post(body)
                            LanAuth.headers(code, LanAuth.MODE_PAIR,
                                "POST", rawPath,
                                LanAuth.bodySha256Hex(bytes),
                                nonce = nonce)
                                .forEach { (k, v) ->
                                    reqBuilder.header(k, v) }
                            client.newCall(reqBuilder.build()).execute()
                                .use { resp ->
                                    val respBytes =
                                        resp.peekBody(4097).bytes()
                                    val sig = resp.header(
                                        LanAuth.H_RESPONSE_SIGNATURE)
                                    when {
                                        resp.isSuccessful && sig != null &&
                                            respBytes.size <= 4096 &&
                                            LanAuth.verifyResponse(code,
                                                LanAuth.MODE_PAIR, "POST",
                                                rawPath, nonce, resp.code,
                                                LanAuth.bodySha256Hex(
                                                    respBytes), sig) ->
                                            "已传到电脑端：" + name
                                        resp.isSuccessful ->
                                            "电脑回执签名不对或没签名，" +
                                                "未确认传到（可能不是真" +
                                                "电脑，或电脑端程序太旧" +
                                                "不支持签名鉴权，更新" +
                                                "电脑端后再试）"
                                        else -> "电脑端拒收（" +
                                            resp.code +
                                            "），文件未传到；连接码要" +
                                            "两边一致且至少6位，电脑端" +
                                            "更新到支持签名鉴权的新版"
                                    }
                                }
                        }
                    }.getOrElse {
                        if (it.message == "too large") "文件超过 50MB，未传"
                        else "传文件失败：连不上电脑端或接收服务没开，文件未传到"
                    }
                    runOnUiThread { pcBusy = false; pcStatus = result }
                }
            }

            deviceFileLauncher = rememberLauncherForActivityResult(
                OpenDocumentOrGetContent()
            ) { uri ->
                if (uri == null) return@rememberLauncherForActivityResult
                val peer = store.loadPeerDevices()
                    .firstOrNull { it.id == deviceFilePeerId }
                if (peer == null) {
                    peerLinkStatus = "先连接对方设备，再传文件"
                    return@rememberLauncherForActivityResult
                }
                peerAction(peer) {
                    DeviceLink.uploadFile(this@MainActivity, store, it, uri)
                }
            }

            scriptImportLauncher = rememberLauncherForActivityResult(
                OpenDocumentOrGetContent()
            ) { uri ->
                if (uri == null) return@rememberLauncherForActivityResult
                AppExecutors.launch {
                    var name = "script.js"
                    try {
                        contentResolver.query(uri, null, null, null, null)?.use { c ->
                            if (c.moveToFirst()) {
                                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (ni >= 0) name = c.getString(ni) ?: name
                            }
                        }
                    } catch (_: Exception) { }
                    val bytes = try {
                        contentResolver.openInputStream(uri)?.use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(64 * 1024)
                            var tooBig = false
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (out.size() + n > 4 * 1024 * 1024) {
                                    tooBig = true; break
                                }
                                out.write(buf, 0, n)
                            }
                            if (tooBig) null else out.toByteArray()
                        }
                    } catch (_: Exception) { null }
                    runOnUiThread {
                        if (bytes == null) {
                            notice = "这个文件读不了或超过 4MB，未添加"
                        } else {
                            val outcome = CodePluginStore.parseImportedChecked(
                                name, bytes, BuiltinPlugins.codePlugins(store))
                            val cp = outcome.plugin
                            if (cp == null) notice = outcome.error
                            else {
                                openScriptEditor(cp.copy(id = ""))
                                scriptDraftId = cp.id
                                notice = "已读入「" + cp.name + "」· " +
                                    outcome.versionNote + " · " +
                                    (outcome.risk?.summary ?: "") +
                                    (if (outcome.warnings.isEmpty()) ""
                                     else "；" + outcome.warnings.joinToString("；")) +
                                    "。看过代码点保存才添加，未自动运行"
                            }
                        }
                    }
                }
            }

            scriptBatchImportLauncher = rememberLauncherForActivityResult(
                OpenMultipleDocumentsOrGetContent()
            ) { uris ->
                if (uris.isEmpty()) return@rememberLauncherForActivityResult
                notice = "正在批量导入 " + uris.size + " 个插件文件…"
                AppExecutors.launch {
                    val inputs = mutableListOf<PluginFileInput>()
                    var unreadable = 0
                    for (uri in uris.take(50)) {
                        var name = "plugin.js"
                        try {
                            contentResolver.query(uri, null, null, null, null)?.use { c ->
                                if (c.moveToFirst()) {
                                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                    if (ni >= 0) name = c.getString(ni) ?: name
                                }
                            }
                        } catch (_: Exception) { }
                        val bytes = try {
                            contentResolver.openInputStream(uri)?.use { input ->
                                val out = java.io.ByteArrayOutputStream()
                                val buf = ByteArray(64 * 1024)
                                var tooBig = false
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    if (out.size() + n > 4 * 1024 * 1024) { tooBig = true; break }
                                    out.write(buf, 0, n)
                                }
                                if (tooBig) null else out.toByteArray()
                            }
                        } catch (_: Exception) { null }
                        if (bytes == null) unreadable++ else inputs += PluginFileInput(name, bytes)
                    }
                    val existing = BuiltinPlugins.codePlugins(store)
                    val outcome = PluginFileIo.importMany(inputs, existing)
                    val merged = PluginFileIo.mergeInto(existing, outcome)
                    val changed = merged.size != existing.size ||
                        merged.any { m -> existing.none { it.id == m.id && it.code == m.code } }
                    var saveNote = ""
                    if (changed) {
                        BuiltinPlugins.saveCodePlugins(store, merged)
                        // 落盘回读：存完再读回来对数量/代码，
                        // 对不上明说没保存，不拿解析计数冒充已导入
                        val back = BuiltinPlugins.codePlugins(store)
                        saveNote = if (back.size == merged.size &&
                            merged.all { m -> back.any { it.id == m.id && it.code == m.code } })
                            "\n" + PluginFileIo.mergeReport(existing, outcome) +
                                "，已保存"
                        else "\n保存后回读对不上，未确认导入成功，重新导入一次"
                        BuiltinPlugins.registerAll(this@MainActivity, 145)
                        // 批量导入默认禁用：新代码没看过不自动启用，
                        // 覆盖旧插件同样先禁用，看过再开
                        outcome.plugins.forEach { cp ->
                            PluginRegistry.setEnabled(cp.id, false)
                            store.setPluginDisabled(cp.id, true)
                            store.setPluginRemoved(cp.id, false)
                        }
                        if (outcome.plugins.isNotEmpty())
                            saveNote += "；导入的插件已默认禁用，" +
                                "去脚本与包看过代码再启用"
                    } else if (outcome.plugins.isNotEmpty()) {
                        saveNote = "\n" +
                            PluginFileIo.mergeReport(existing, outcome) +
                            "（与现有相同或超上限，未改动）"
                    }
                    runOnUiThread {
                        capabilityTick++
                        notice = outcome.summaryText() + saveNote +
                            if (unreadable > 0) "；" + unreadable + " 个文件读不了或超过4MB已跳过" else ""
                    }
                }
            }

            // 快捷模块从文件导入：读文本（限 256KB）走同一套校验，不自动运行
            shortcutImportLauncher = rememberLauncherForActivityResult(
                OpenDocumentOrGetContent()
            ) { uri ->
                if (uri == null) return@rememberLauncherForActivityResult
                AppExecutors.launch {
                    val text = try {
                        contentResolver.openInputStream(uri)?.use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(16 * 1024)
                            var tooBig = false
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (out.size() + n > 256 * 1024) {
                                    tooBig = true; break
                                }
                                out.write(buf, 0, n)
                            }
                            if (tooBig) null
                            else String(out.toByteArray(), Charsets.UTF_8)
                        }
                    } catch (_: Exception) { null }
                    runOnUiThread {
                        if (text == null)
                            notice = "这个文件读不了或超过 256KB，未导入"
                        else importShortcutText(text)
                    }
                }
            }
            photoLauncher = rememberLauncherForActivityResult(
                OpenDocumentOrGetContent()
            ) { uri -> if (uri != null) attachImage(uri, "相册照片") }
            videoLauncher = rememberLauncherForActivityResult(
                OpenDocumentOrGetContent()
            ) { uri -> if (uri != null) attachFile(uri, "视频") }
            cameraLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.TakePicture()
            ) { ok ->
                val uri = cameraUri
                if (ok && uri != null) attachImage(uri, "刚拍的照片")
                else if (!ok) notice = "没拍照，已取消"
            }
            appearanceLauncher = rememberLauncherForActivityResult(
                OpenDocumentOrGetContent()
            ) { uri ->
                if (uri != null) openAppearanceCrop(uri, appearanceTarget)
            }
            // 内置插件首帧后注册，不挡启动；注册完刷新工具/能力清单
            LaunchedEffect(Unit) {
                // 注册异常不能静默吞掉整页包：明说并照样刷新清单
                runCatching { BuiltinPlugins.registerAll(this@MainActivity, 145) }
                    .onFailure { notice = "插件注册失败：" + (it.message ?: "未知错误") }
                capabilityTick++
                runCatching { WorkflowTools.rescheduleAll(this@MainActivity) }
            }
            // 自动备份后台周期任务排期（长期不开应用也跑）；下面打开应用检查只作兜底
            LaunchedEffect(Unit) {
                com.xlm.aperiolite.backup.AutoBackupWorker.schedule(this@MainActivity)
            }
            // 自动备份周期：打开应用时检查到期就按所选路线覆盖备份，
            // 本地文件不能自动写（要用户选位置），选本地时不自动备份
            LaunchedEffect(Unit) {
                val autoRoute = store.backupTarget.ifEmpty { defaultBackupRoute }
                val autoReady = when (autoRoute) {
                    "muse" -> MuseRelay.isPaired(store)
                    "github" -> store.accountConfigured("github")
                    else -> false
                }
                if (GithubBackup.isDue(store.cloudLastAt, store.cloudAutoDays) &&
                    autoReady && store.backupPassword.length >= 10
                ) {
                    cloudBusy = true
                    AppExecutors.launch {
                        // 主路线挂自动降级另一条云路线（与后台
                        // 周期任务同一套，见 AutoBackupWorker）
                        val r = com.xlm.aperiolite.backup
                            .AutoBackupWorker.backupWithFallback(
                                store, autoRoute,
                                store.exportBackup(),
                                store.backupPassword)
                        runOnUiThread {
                            cloudBusy = false
                            if (r.ok) store.cloudLastAt = System.currentTimeMillis()
                            store.cloudLastStatus = "自动备份：" + r.text
                            cloudStatus = store.cloudLastStatus
                        }
                    }
                }
            }

            // Muse 云端中转自动同步：有待回任务时秒级轮询，空闲降频省电
            LaunchedEffect(Unit) {
                Thread {
                    while (relayPollAlive) {
                        val inbox = store.loadNodeInbox()
                        val before = inbox.toString()
                        var pendingAt = 0L
                        for (i in 0 until inbox.length()) {
                            val t = inbox.optJSONObject(i) ?: continue
                            if (t.optString("result").isEmpty() &&
                                t.optString("status") !in
                                listOf("已回传", "已执行", "执行失败")) {
                                pendingAt = maxOf(pendingAt, t.optLong("at"))
                            }
                        }
                        val age = System.currentTimeMillis() - pendingAt
                        if (MuseRelay.hasPairing(store)) {
                            // 有待回任务：只拉不推，1 秒一轮；空闲才全同步
                            val ok = if (pendingAt != 0L) {
                                MuseRelay.pullOnly(store)
                            } else {
                                MuseRelay.sync(store).first
                            }
                            // 内容没变不刷 UI：以前每轮都 tick，主线程
                            // 反复重解析收件箱、整表重组
                            if (ok && store.loadNodeInbox().toString() != before) {
                                runOnUiThread { nodeInboxTick++ }
                            }
                        }
                        Thread.sleep(when {
                            pendingAt == 0L -> 30_000
                            age < 5 * 60_000 -> 1_000
                            age < 30 * 60_000 -> 2_000
                            else -> 30_000
                        })
                    }
                }.start()
            }
            DisposableEffect(Unit) {
                onDispose {
                    relayPollAlive = false
                    voiceRecognizer.destroy()
                    speaker.shutdown(); cancelStream()
                }
            }
            // 底部唤醒窗答完会把一问一答存进历史：回前台时补进来，
            // 不然主界面拿旧列表存盘会把唤醒那轮覆盖掉
            LaunchedEffect(resumeTick) {
                if (resumeTick > 0) nodeServerOn = NodeServer.running
                if (resumeTick > 0 && !busy && pending == null) {
                    val h = store.loadHistory()
                    if (h.size > msgs.size) msgs = h
                }
            }
            // 打开侧边栏先刷新对话页列表，标题/首句/时间才是最新
            LaunchedEffect(showSidebar) {
                if (showSidebar) refreshChatPagesAsync()
            }
            // 换对话页历史窗口回到最近 60 条，不把上一页展开量带过来
            LaunchedEffect(currentChatId) { historyVisibleCount = 60 }
            // 保存失败/空间不足：后台写盘失败也要冒到界面，2 秒查一次
            LaunchedEffect(Unit) {
                while (true) {
                    val err = store.lastSaveError
                    if (err != saveErrorText) saveErrorText = err
                    kotlinx.coroutines.delay(2000L)
                }
            }
            // 历史滚到顶加载更早 60 条：只认手指滚动到顶（程序滚到底
            // 不触发），加载后把原来那条顶回原位置，画面不跳。
            // 列表第 0 项是「更早」提示行，消息从第 1 项起。
            LaunchedEffect(Unit) {
                snapshotFlow {
                    listState.isScrollInProgress to
                        listState.firstVisibleItemIndex
                }.collect { (scrolling, first) ->
                    if (scrolling && first <= 1 && historyStart() > 0) {
                        val added = minOf(60, historyStart())
                        val oldOffset = listState.firstVisibleItemScrollOffset
                        historyVisibleCount += added
                        // 等新行组合进列表再定位回原消息（下标 +added）
                        kotlinx.coroutines.delay(50L)
                        runCatching {
                            listState.scrollToItem(first + added, oldOffset)
                        }
                    }
                }
            }
            LaunchedEffect(busy, pending) {
                if (!busy && pending == null &&
                    mergeSupplement.isNotEmpty() && !callActive && !useMuse) {
                    val supplement = mergeSupplement
                    mergeSupplement = ""
                    nextMergeHint = "用户在上一件执行中途补充了下面这句：" +
                        "结合刚完成的结果和这句补充合并理解，以补充为准，" +
                        "已办完的不要重复，没办的接着办完。"
                    input = supplement
                    send(mergeFromVoice)
                }
                if (!busy) deferredMsg?.let {
                    deferredMsg = null
                    // 寄存期间恢复过：旧工具结果丢弃明说，
                    // 不贴进恢复后的历史
                    if (discardStaleReply(deferredRestoreEpoch,
                            "寄存的工具结果")) {
                        deferredTrace = ""; deferredWorkId = null
                    } else {
                        msgs = msgs + Msg("assistant", it,
                            at = System.currentTimeMillis(),
                            trace = deferredTrace)
                        deferredTrace = ""
                        store.saveHistory(msgs)
                        syncWorkPageById(deferredWorkId)
                        deferredWorkId = null
                    }
                }
            }
            LaunchedEffect(Unit) {
                refreshChatPagesAsync()
                if (msgs.isNotEmpty()) listState.scrollToItem(historyListLastIndex())
            }
            // 上次没提取完的记忆队列（进程被杀等）接着延后提取
            LaunchedEffect(Unit) {
                DeferredMemoryExtractor.resume(
                    this@MainActivity) { memories = it }
            }
            // 外部塞指令被拦：明说只打开、没执行，不静默吞
            LaunchedEffect(externalBlockedTick) {
                if (externalBlockedTick > 0) notice =
                    "已忽略外部打开请求里带的指令（没有内部令牌），" +
                        "只打开 Aperio，未发送、未执行"
            }
            // 唤醒词命中：亮屏进应用后直接听一句，识别完自动发
            LaunchedEffect(wakeListenTick) {
                if (wakeListenTick > 0) {
                    // 悬浮窗弹不出来走主界面兜底：至少文字应答
                    // 「在的」，语音应答在悬浮胶囊那条路
                    notice = "在的，请说…"
                    startVoice()
                }
            }
            // 分享进来的文字：预填输入框，不自动发
            LaunchedEffect(sharedText) {
                val t = sharedText?.trim().orEmpty()
                if (t.isEmpty()) return@LaunchedEffect
                sharedText = null
                zone = "chat"; showSettings = false; showSidebar = false
                input = t
                notice = "分享的文字已放输入框，确认后再发送"
            }
            // 云朵窗唤醒听完交过来的指令：按当前模型自动发，忙时留输入框
            LaunchedEffect(wakeText) {
                val t = wakeText?.trim().orEmpty()
                if (t.isEmpty()) return@LaunchedEffect
                wakeText = null
                zone = "chat"; showSettings = false; showSidebar = false
                input = t
                if (busy || pending != null) notice = "正忙着，这句先放输入框，没发"
                else voiceAutoSendText = t
            }
            // 桌面小组件快捷：等插件注册完再跑，脚本快捷才找得到工具
            LaunchedEffect(shortcutRunId) {
                val id = shortcutRunId ?: return@LaunchedEffect
                shortcutRunId = null
                android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed({
                        val sc = store.loadShortcuts()
                            .firstOrNull { it.id == id }
                        if (sc != null) runShortcut(sc)
                        else notice = "这个快捷已删除，去侧边栏重新添加"
                    }, 700L)
            }
            // 桌面小组件空位/设置页：直接打开快捷编辑
            LaunchedEffect(shortcutEditorTick) {
                if (shortcutEditorTick > 0) {
                    shortcutEdit = null; shortcutKind = "command"
                    shortcutTitle = ""; shortcutTarget = ""
                    shortcutArg = ""; shortcutQuery = ""
                    showSettings = false; showSidebar = false
                    showShortcutAdd = true
                }
            }
            // 点开键盘窗口变矮（adjustResize），聊天区随之上移；
            // 视口明显变矮就滚到最新消息，不被键盘挡住，收键盘自动恢复
            LaunchedEffect(Unit) {
                var prevHeight = 0
                snapshotFlow { listState.layoutInfo.viewportSize.height }
                    .collect { height ->
                        if (height > 0) {
                            val total = historyListLastIndex(
                                if (streamingActive) 1 else 0) + 1
                            if (prevHeight > 0 && height < prevHeight - 80 &&
                                total > 0) {
                                listState.animateScrollToItem(
                                    total - 1, 100_000)
                            }
                            prevHeight = height
                        }
                    }
            }
            LaunchedEffect(msgs.size) {
                if (msgs.isEmpty()) return@LaunchedEffect
                // 用户上翻看历史时不被新消息拽回底部；刚发送或本来就在底部才跟随
                val total = historyListLastIndex(
                    if (streamingActive) 1 else 0) + 1
                val visibleLast =
                    listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                if (msgs.last().role == "user" && !streamingActive) {
                    listState.animateScrollToItem(historyListLastIndex())
                } else if (visibleLast >= total - 2) {
                    listState.scrollToItem(total - 1, 100_000)
                }
            }
            // 流式跟随单独节流：以前每片都重启 effect+scrollToItem 强行
            // 测量长气泡；现在最多约 260ms 贴一次底，上翻/手指滑动不拽
            LaunchedEffect(Unit) {
                var lastScrollAt = 0L
                var lastScrolledLen = -1
                snapshotFlow { streamingText?.length ?: -1 }.collect { len ->
                    if (len < 0) { lastScrolledLen = -1; return@collect }
                    val total = historyListLastIndex(1) + 1
                    val visibleLast = listState.layoutInfo
                        .visibleItemsInfo.lastOrNull()?.index ?: -1
                    val now = System.currentTimeMillis()
                    // 用户手指正在滑时绝不抢滚（抢滚是流式时
                    // 滑动发涩的主因之一）；贴底也降到约 260ms
                    // 一次，scrollToItem 要强行测量长气泡
                    val scrollGap = when {
                        len < 6000 -> 260L
                        len < 15000 -> 420L
                        else -> 650L
                    }
                    val scrollDelta = when {
                        len < 6000 -> 60
                        len < 15000 -> 140
                        else -> 260
                    }
                    if (!listState.isScrollInProgress &&
                        visibleLast >= total - 2 &&
                        (lastScrolledLen < 0 ||
                            (now - lastScrollAt >= scrollGap &&
                                len - lastScrolledLen >= scrollDelta) ||
                            len - lastScrolledLen >= 900)) {
                        listState.scrollToItem(total - 1, 100_000)
                        lastScrollAt = now; lastScrolledLen = len
                    }
                }
            }

            // 步骤变化贴底：工具执行时正文不长，只靠流式跟随
            // 看不到新步骤；本来在底部才贴，上翻/滑动不拽
            LaunchedEffect(streamingTrace) {
                if (streamingTrace.isEmpty() || !streamingActive)
                    return@LaunchedEffect
                val total = historyListLastIndex(1) + 1
                val visibleLast = listState.layoutInfo
                    .visibleItemsInfo.lastOrNull()?.index ?: -1
                if (!listState.isScrollInProgress &&
                    visibleLast >= total - 2)
                    listState.scrollToItem(total - 1, 100_000)
            }

            // 语音说完自动发（打字仍手动）
            LaunchedEffect(voiceAutoSendText) {
                val t = voiceAutoSendText ?: return@LaunchedEffect
                voiceAutoSendText = null
                if (!busy && pending == null && input.trim() == t.trim())
                    send(fromVoice = true)
            }
            // 语音发起的扣费生成：确认卡出来自动接着听，
            // 说「确认」就生成、说「取消」作废，不用手点
            LaunchedEffect(pending) {
                if (pending != null && pendingFromVoice && !callActive &&
                    !voiceListening && !busy) startVoice()
            }

        }
    }

    // 唤醒灵敏度三档：原在 settingsMid 权限卡内，抽独立成员函数减小方法体积，
    // 状态经 with(s) 读同一批 AppState 状态，语义不变。
    @OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
    @Composable
    private fun ColumnScope.wakeSensitivityRow(s: AppState) {
        with(s) {
            // 唤醒灵敏度三档：改完约 2 秒内生效，不用重启唤醒
            var wakeSens by remember {
                mutableStateOf(store.wakeSensitivity)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("唤醒灵敏度", color = Ink, fontSize = 15.sp,
                    modifier = Modifier.weight(1f))
                for ((v, label) in listOf(0 to "低", 1 to "中", 2 to "高")) {
                        Box(
                            Modifier.clip(
                                RoundedCornerShape(999.dp))
                                .background(if (wakeSens == v)
                                    Accent else Color.White
                                    .copy(alpha = 0.85f))
                                .clickable {
                                    wakeSens = v
                                    store.wakeSensitivity = v
                                }
                                .padding(horizontal = 14.dp,
                                    vertical = 6.dp)
                        ) {
                            Text(label, fontSize = 13.sp,
                                color = if (wakeSens == v)
                                    Color.White else Ink)
                        }
                        Spacer(Modifier.width(6.dp))
                    }
            }
        }
    }

    // 权限守护行：root/悬浮窗/无障碍/小窗开过又掉了自动补回。
    // 独立成员函数防方法过大；状态经 with(s) 读同一批 AppState 状态。
    @Composable
    private fun ColumnScope.permissionGuardRow(s: AppState) {
        with(s) {
            var guardOn by remember {
                mutableStateOf(PermissionGuard.enabled(this@MainActivity))
            }
            var guardBusy by remember { mutableStateOf(false) }
            val guardSummary = remember(resumeTick, guardBusy) {
                PermissionGuard.lastSummary(this@MainActivity)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("权限守护", color = Ink, fontSize = 15.sp,
                        fontWeight = FontWeight.Bold)
                    Text(
                        if (guardSummary.isNotBlank()) guardSummary
                        else "开过的权限掉了自动检测补回",
                        color = SubInk, fontSize = 13.sp)
                }
                CompactSwitch(checked = guardOn, onCheckedChange = { on ->
                    guardOn = on
                    PermissionGuard.setEnabled(this@MainActivity, on)
                    if (on) {
                        guardBusy = true
                        PermissionGuard.checkAsync(
                            this@MainActivity, force = true) { result ->
                            guardBusy = false
                            channelTick++
                            CapabilityScanner.invalidate()
                            capabilityTick++
                            notice = result.summary
                        }
                    }
                })
            }
            OutlinedButton(
                onClick = {
                    if (guardBusy) return@OutlinedButton
                    guardBusy = true
                    notice = "正在检测权限，掉了的自动补…"
                    PermissionGuard.checkAsync(
                        this@MainActivity, force = true) { result ->
                        guardBusy = false
                        channelTick++
                        CapabilityScanner.invalidate()
                        capabilityTick++
                        notice = result.summary
                    }
                },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp),
                contentPadding = PaddingValues(
                    horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(if (guardBusy) "检测恢复中…" else "立即检测恢复权限",
                    color = Accent, maxLines = 1)
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    // 设备互连卡：手机/平板局域网直连，陌生人凭临时邀请码连；
    // 传文件/控制/同步按设备授权，可撤销。独立成员函数防方法过大。
    @OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
    @Composable
    private fun ColumnScope.settingsDeviceLink(s: AppState) {
        with(s) {
            if (settingsSection != "device") return
            val tick = nodeInboxTick
            val peers = store.loadPeerDevices()
            val hosts = store.loadHostDevices()
            val chip: @Composable (String, Boolean, () -> Unit) -> Unit =
                { label, enabled, onClick ->
                    OutlinedButton(onClick = onClick, enabled = enabled,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.heightIn(min = 40.dp),
                        contentPadding = PaddingValues(
                            horizontal = 12.dp, vertical = 4.dp)) {
                        Text(label, color = Accent, fontSize = 13.sp)
                    }
                }
            DeviceCard("设备互连",
                listOf(Color(0xFFF4FAFF), Color(0xFFD6EBFF),
                    Color(0xFFFFE3EC))) {
                Text("手机/平板同一 WiFi 直连。陌生人也能连：给对方临时邀请码，" +
                    "连上后按设备管权限，可随时撤销。只在可信 WiFi 开，" +
                    "局域网明文传输，用完关闭。",
                    color = SubInk, fontSize = 13.sp)
                // 本机：名字 + 开关 + 邀请码
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (nodeServerOn) "互连已开启" else "互连未开启",
                            color = Ink, fontSize = 15.sp,
                            fontWeight = FontWeight.Bold)
                        Text(if (nodeServerOn)
                            NodeServer.lanAddresses().joinToString("、")
                                .ifEmpty { "没找到局域网地址，连上 WiFi 再看" }
                            else "开启后对方才能连进来",
                            color = SubInk, fontSize = 13.sp)
                    }
                    CompactSwitch(checked = nodeServerOn,
                        onCheckedChange = { on ->
                            if (on) {
                                notice = NodeService.start(this@MainActivity)
                                nodeServerOn = NodeServer.running
                                if (nodeServerOn &&
                                    !DeviceLink.inviteValid(store)) {
                                    DeviceLink.refreshInvite(store)
                                }
                            } else {
                                NodeService.stop(this@MainActivity); nodeServerOn = false
                                notice = "设备互连已关闭，对方连不进来"
                            }
                            nodeInboxTick++
                        })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(deviceNameInput,
                        { deviceNameInput = it; store.deviceName = it },
                        label = { Text("本机名字（对方看到的）") },
                        singleLine = true,
                        placeholder = { Text(DeviceLink.myName(store)) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(999.dp))
                }
                if (nodeServerOn) {
                    val remainMin = ((store.deviceInviteExpiry -
                        System.currentTimeMillis()) / 60000).coerceAtLeast(0)
                    Text(if (DeviceLink.inviteValid(store))
                        "邀请码 " + store.deviceInviteCode +
                            "（约 " + remainMin + " 分钟内有效，用一次作废）"
                        else "邀请码已过期，点刷新生成新的",
                        color = Ink, fontSize = 15.sp,
                        fontWeight = FontWeight.Bold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        chip("刷新邀请码", true) {
                            DeviceLink.refreshInvite(store)
                            showInviteQr = true; nodeInboxTick++
                            notice = "新邀请码已生成，旧码作废"
                        }
                        chip(if (showInviteQr) "收起二维码" else "邀请二维码",
                            true) { showInviteQr = !showInviteQr }
                        chip("复制邀请信息", true) {
                            val addr = NodeServer.lanAddresses()
                                .firstOrNull() ?: ""
                            copyClip(
                                "Aperio 设备互连：地址 " + addr +
                                    " 邀请码 " + store.deviceInviteCode +
                                    "（10 分钟内在设备空间连接）",
                                forceSensitive = true)
                            notice = "已复制邀请信息（已标记敏感），" +
                                "发给对方即可，用完清剪贴板"
                        }
                    }
                    if (showInviteQr && DeviceLink.inviteValid(store)) {
                        val addr = NodeServer.lanAddresses().firstOrNull()
                        if (addr != null) {
                            val payload = DeviceLink.invitePayload(store, addr)
                            val qr = remember(payload) { pairQrBitmap(payload) }
                            if (qr != null) {
                                Image(qr.asImageBitmap(),
                                    contentDescription = "设备互连邀请二维码",
                                    modifier = Modifier.fillMaxWidth()
                                        .height(240.dp))
                            }
                            Text("对方扫这个码就连上（陌生人也行）",
                                color = SubInk, fontSize = 13.sp)
                        }
                    }
                }
                // 连接对方
                Text("连接对方设备", color = Ink, fontSize = 15.sp,
                    fontWeight = FontWeight.Bold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    chip("发现附近设备", !peerLinkBusy) {
                        peerLinkBusy = true
                        peerLinkStatus = "正在找附近开了互连的设备…"
                        AppExecutors.launch {
                            val found = DeviceLink.discover(
                                this@MainActivity, store)
                            runOnUiThread {
                                peerLinkBusy = false
                                discoveredDevices = found
                                peerLinkStatus = if (found.isEmpty())
                                    "没发现：对方要开互连、两台同一 WiFi"
                                else "发现 " + found.size +
                                    " 台，点一台填地址，再输对方邀请码"
                            }
                        }
                    }
                    chip("扫码连接", !peerLinkBusy) {
                        launchPairScan("扫对方邀请二维码")
                    }
                }
                discoveredDevices.forEach { (addr, name) ->
                    Text("📱 " + name + " · " + addr, color = Accent,
                        fontSize = 14.sp,
                        modifier = Modifier.clickable {
                            peerAddress = addr
                            peerLinkStatus = "已填「" + name +
                                "」地址，输对方邀请码后点连接"
                        }.padding(vertical = 4.dp))
                }
                OutlinedTextField(peerAddress, { peerAddress = it },
                    label = { Text("对方地址，如 192.168.1.20:8765") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(999.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(peerInviteCode, { peerInviteCode = it },
                        label = { Text("对方邀请码") }, singleLine = true,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(999.dp))
                    Button(onClick = {
                        connectPeerDevice(peerAddress, peerInviteCode)
                    }, enabled = !peerLinkBusy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Accent),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                        contentPadding = PaddingValues(
                            horizontal = 16.dp, vertical = 6.dp)) {
                        Text(if (peerLinkBusy) "连接中…" else "连接")
                    }
                }
                // 已连接设备：传文件/控制/同步
                if (peers.isNotEmpty()) {
                    Text("已连接设备", color = Ink, fontSize = 15.sp,
                        fontWeight = FontWeight.Bold)
                    OutlinedTextField(peerMsgText, { peerMsgText = it },
                        label = { Text("发给对方的文字（点设备下「发文字」）") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(999.dp))
                }
                peers.forEach { peer ->
                    Column(Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color.White.copy(alpha = 0.75f))
                        .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("📱 " + peer.name + " · " + peer.address,
                            color = Ink, fontSize = 14.sp,
                            fontWeight = FontWeight.Bold)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            chip("测试", !peerLinkBusy) {
                                peerAction(peer) { DeviceLink.ping(store, it) }
                            }
                            chip("传文件", !peerLinkBusy) {
                                deviceFilePeerId = peer.id
                                runCatching {
                                    deviceFileLauncher.launch(arrayOf("*/*"))
                                }.onFailure {
                                    peerLinkStatus = "打不开文件选择器"
                                }
                            }
                            chip("对方文件", !peerLinkBusy) {
                                peerLinkBusy = true
                                AppExecutors.launch {
                                    val (ok, files) =
                                        DeviceLink.listFiles(peer)
                                    runOnUiThread {
                                        peerLinkBusy = false
                                        peerFiles = files
                                        peerFilesFor = peer.id
                                        peerLinkStatus = if (!ok)
                                            "拿不到对方文件列表（对方没给文件权限或连不上）"
                                        else if (files.isEmpty())
                                            "对方还没收到过文件"
                                        else "对方有 " + files.size +
                                            " 个文件，点名字下载"
                                    }
                                }
                            }
                            chip("发文字", !peerLinkBusy) {
                                val t = peerMsgText.trim()
                                if (t.isEmpty()) {
                                    peerLinkStatus = "先在上面写要发的内容"
                                } else peerAction(peer) {
                                    val r = DeviceLink.sendText(it, t)
                                    if (r.first) runOnUiThread {
                                        peerMsgText = ""
                                    }
                                    r
                                }
                            }
                            chip("响铃找机", !peerLinkBusy) {
                                peerAction(peer) {
                                    DeviceLink.sendCommand(store, it,
                                        "ring", "")
                                }
                            }
                            chip("停响铃", !peerLinkBusy) {
                                peerAction(peer) {
                                    DeviceLink.sendCommand(store, it,
                                        "ring-stop", "")
                                }
                            }
                            chip("手电开", !peerLinkBusy) {
                                peerAction(peer) {
                                    DeviceLink.sendCommand(store, it,
                                        "flashlight-on", "")
                                }
                            }
                            chip("手电关", !peerLinkBusy) {
                                peerAction(peer) {
                                    DeviceLink.sendCommand(store, it,
                                        "flashlight-off", "")
                                }
                            }
                            chip("音量+", !peerLinkBusy) {
                                peerAction(peer) {
                                    DeviceLink.sendCommand(store, it,
                                        "volume-up", "")
                                }
                            }
                            chip("音量-", !peerLinkBusy) {
                                peerAction(peer) {
                                    DeviceLink.sendCommand(store, it,
                                        "volume-down", "")
                                }
                            }
                            chip("媒体暂停/继续", !peerLinkBusy) {
                                peerAction(peer) {
                                    DeviceLink.sendCommand(store, it,
                                        "media-play-pause", "")
                                }
                            }
                            chip("下一首", !peerLinkBusy) {
                                peerAction(peer) {
                                    DeviceLink.sendCommand(store, it,
                                        "media-next", "")
                                }
                            }
                            chip("发我的剪贴板", !peerLinkBusy) {
                                peerAction(peer) {
                                    DeviceLink.syncClipboard(
                                        this@MainActivity, it, true)
                                }
                            }
                            chip("取对方剪贴板", !peerLinkBusy) {
                                peerAction(peer) {
                                    DeviceLink.syncClipboard(
                                        this@MainActivity, it, false)
                                }
                            }
                            chip("同步收藏+快捷", !peerLinkBusy) {
                                peerAction(peer) {
                                    val r = DeviceLink
                                        .syncFavoritesShortcuts(store, it)
                                    if (r.first) runOnUiThread {
                                        favorites = store.loadFavorites()
                                        shortcuts = store.loadShortcuts()
                                    }
                                    r
                                }
                            }
                            chip("删除连接", !peerLinkBusy) {
                                store.savePeerDevices(
                                    store.loadPeerDevices()
                                        .filter { d -> d.id != peer.id })
                                nodeInboxTick++
                                peerLinkStatus = "已删除「" + peer.name +
                                    "」的连接（对方那边的授权要对方撤销）"
                            }
                        }
                        if (peerFilesFor == peer.id) {
                            peerFiles.forEach { (name, size) ->
                                Text("⬇ " + name + "（" +
                                    (size / 1024) + "KB）",
                                    color = Accent, fontSize = 13.sp,
                                    modifier = Modifier.clickable(
                                        enabled = !peerLinkBusy) {
                                        peerAction(peer) {
                                            DeviceLink.downloadFile(
                                                this@MainActivity, it, name)
                                        }
                                    }.padding(vertical = 3.dp))
                            }
                        }
                    }
                }
                // 连过我的设备：权限/撤销
                if (hosts.isNotEmpty()) {
                    Text("连过我的设备（权限我说了算）", color = Ink,
                        fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
                hosts.forEach { host ->
                    Column(Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color.White.copy(alpha = 0.75f))
                        .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("📱 " + host.name, color = Ink,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f))
                            Text("撤销", color = Coral, fontSize = 13.sp,
                                modifier = Modifier.clickable {
                                    store.saveHostDevices(
                                        store.loadHostDevices()
                                            .filter { d -> d.id != host.id })
                                    nodeInboxTick++
                                    peerLinkStatus = "已撤销「" + host.name +
                                        "」，它再连要新邀请码"
                                }.padding(6.dp))
                        }
                        listOf("files" to "传文件", "control" to "控制",
                            "sync" to "同步").forEach { (perm, label) ->
                            Row(verticalAlignment =
                                Alignment.CenterVertically) {
                                Text(label, color = SubInk, fontSize = 13.sp,
                                    modifier = Modifier.weight(1f))
                                CompactSwitch(checked = when (perm) {
                                    "files" -> host.files
                                    "control" -> host.control
                                    else -> host.sync
                                }, onCheckedChange = { on ->
                                    store.saveHostDevices(
                                        store.loadHostDevices().map { d ->
                                            if (d.id != host.id) d
                                            else when (perm) {
                                                "files" -> d.copy(files = on)
                                                "control" ->
                                                    d.copy(control = on)
                                                else -> d.copy(sync = on)
                                            }
                                        })
                                    nodeInboxTick++
                                })
                            }
                        }
                    }
                }
                if (peerLinkStatus.isNotEmpty()) {
                    Text(peerLinkStatus, color = SubInk, fontSize = 13.sp)
                }
            }
        }
    }

    // 版本与更新卡（含增量更新检查）：原在 settingsMid 关于分区内，抽独立成员函数
    // 减小方法体积；notice/browserUrl 经 with(s) 写同一批 AppState 状态。
    @OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
    @Composable
    private fun ColumnScope.settingsVersionUpdate(s: AppState) {
        with(s) {
            SectionCard("版本与更新", "") {
            Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Aperio " + appVersionText(), color = Ink, fontSize = 15.sp,
                modifier = Modifier.weight(1f))
            Text(if (updateChecking) "停止" else "检查更新",
                color = if (updateChecking) SubInk else Accent,
                fontSize = 14.sp,
                modifier = Modifier.clickable {
                    if (updateChecking) {
                        updateGen++; updateChecking = false
                        updateStatus = "已停止等待检查更新" +
                            "（后台下载可能继续，完成不自动安装）"
                        notice = updateStatus
                        return@clickable
                    }
                    // 增量更新：清单对得上只下差分包合成本地装，
                    // 对不上自动整包；进度同时写卡片状态行和
                    // notice 胶囊，点了立刻有反应，不再像没点
                    val updGen = ++updateGen
                    updateChecking = true
                    updateStatus = "正在检查更新…"
                    notice = "正在检查更新…"
                    AppExecutors.launch {
                        // 线程里任何异常都变成明说失败：
                        // 以前没兜底，线程死了界面毫无反应
                        val result = try {
                            Updater.checkAndDownload(
                                this@MainActivity) { msg ->
                                runOnUiThread {
                                    if (updGen == updateGen) {
                                        updateStatus = msg; notice = msg
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Updater.Result.Failed(
                                "检查更新失败：" +
                                    (e.message ?: e.javaClass.simpleName))
                        }
                        runOnUiThread {
                            if (updGen != updateGen) return@runOnUiThread
                            updateChecking = false
                            val text = when (result) {
                                is Updater.Result.Latest ->
                                    "已是最新版 v" + result.versionName
                                is Updater.Result.Ready ->
                                    "新版 v" + result.versionName +
                                        (if (result.viaPatch)
                                            " 已增量下载合成，"
                                        else " 已下载，") +
                                        "点安装覆盖即可"
                                is Updater.Result.NewerNoManifest ->
                                    "有新版 v" + result.versionName +
                                        "，已打开构建页"
                                is Updater.Result.Failed ->
                                    result.message
                            }
                            updateStatus = text; notice = text
                            if (result is Updater.Result.Ready) {
                                try {
                                    Updater.install(
                                        this@MainActivity,
                                        result.apk)?.let {
                                        updateStatus = it; notice = it
                                    }
                                } catch (e: Exception) {
                                    val msg = "打不开系统安装器：" +
                                        (e.message
                                            ?: e.javaClass.simpleName)
                                    updateStatus = msg; notice = msg
                                }
                            } else if (result is
                                Updater.Result.NewerNoManifest) {
                                browserUrl =
                                    "https://github.com/lxm5440-ai/AperioLite/actions"
                            }
                        }
                    }
                }.padding(horizontal = 8.dp, vertical = 6.dp))
            }
            if (updateStatus.isNotEmpty()) {
                Text(updateStatus, color = SubInk, fontSize = 13.sp)
            }
            }
        }
    }


    // 关于页：顶部带图横幅 + 一行简介 + 功能胶囊，完整说明做成文件式弹窗，
    // 还能导出成说明文件到下载目录；页面本身不再堆长文字。
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun ColumnScope.settingsAboutCard(s: AppState) {
        with(s) {
            var showDoc by remember { mutableStateOf(false) }
            SectionCard("关于 Aperio", "") {
                // 横幅图：渐变底 + 代码画的云朵/星光，不打包图片、不增大包
                Box(
                    Modifier.fillMaxWidth().height(118.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Brush.linearGradient(listOf(
                            Color(0xFFD9EEFB), Color(0xFFE6E4FB),
                            Color(0xFFFBE3EF))))
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        val w = size.width; val h = size.height
                        // 云朵：几团圆叠出云形，右下角一团粉云
                        fun cloud(cx: Float, cy: Float, r: Float, c: Color) {
                            drawCircle(c, r, Offset(cx, cy))
                            drawCircle(c, r * 0.72f, Offset(cx - r * 0.85f, cy + r * 0.18f))
                            drawCircle(c, r * 0.78f, Offset(cx + r * 0.85f, cy + r * 0.15f))
                            drawRect(c, Offset(cx - r * 0.85f, cy),
                                Size(r * 1.7f, r * 0.55f))
                        }
                        cloud(w * 0.86f, h * 0.34f, h * 0.20f,
                            Color.White.copy(alpha = 0.85f))
                        cloud(w * 0.70f, h * 0.78f, h * 0.15f,
                            Color(0xFFF7B7D9).copy(alpha = 0.75f))
                        cloud(w * 0.97f, h * 0.82f, h * 0.12f,
                            Color.White.copy(alpha = 0.7f))
                        // 星光小点
                        listOf(0.58f to 0.22f, 0.66f to 0.52f, 0.93f to 0.60f)
                            .forEach { (x, y) ->
                                drawCircle(Color(0xFFF2C14E),
                                    h * 0.035f, Offset(w * x, h * y))
                            }
                    }
                    Row(
                        Modifier.fillMaxSize().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier.size(62.dp)
                                .clip(RoundedCornerShape(18.dp))
                                .background(Brush.linearGradient(listOf(
                                    Color(0xFFCEE6F2), Color(0xFF8FC3DF))))
                        ) {
                            Image(
                                painterResource(
                                    R.drawable.ic_launcher_simple_foreground),
                                contentDescription = "Aperio 图标",
                                modifier = Modifier.fillMaxSize())
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Aperio", maxLines = 1,
                                modifier = Modifier.graphicsLayer {
                                    rotationZ = -2f },
                                style = TextStyle(
                                    brush = Brush.linearGradient(listOf(
                                        Color(0xFF3E8FD9), Color(0xFF7A7FE0),
                                        Color(0xFFE87FA8))),
                                    fontFamily = FontFamily.Cursive,
                                    fontStyle = FontStyle.Italic,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 34.sp, lineHeight = 38.sp,
                                    letterSpacing = 1.sp))
                            Text("浅蓝水彩 · 本机优先的语音 AI 助手",
                                color = SubInk, fontSize = 12.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Text("能听、能聊、能办事、能记住。直达优先，直接执行，扣费先确认，随时可停。",
                    color = Ink, fontSize = 13.sp, lineHeight = 19.sp)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (chip in listOf("唤醒说话", "圈选翻译/搜索", "Muse 网页",
                        "设备空间", "桌面小组件", "代码插件", "密钥本机加密")) {
                        Box(
                            Modifier.clip(RoundedCornerShape(999.dp))
                                .background(Color.White.copy(alpha = 0.85f))
                                .border(1.dp, Color(0xFFD6EBFF),
                                    RoundedCornerShape(999.dp))
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(chip, color = Ink, fontSize = 12.sp,
                                maxLines = 1)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { showDoc = true },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Accent),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                        contentPadding = PaddingValues(
                            horizontal = 8.dp, vertical = 6.dp)
                    ) { Text("完整说明", fontSize = 15.sp) }
                    OutlinedButton(
                        onClick = {
                            AppExecutors.launch {
                                val msg = exportAboutDoc()
                                runOnUiThread { notice = msg }
                            }
                        },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                        contentPadding = PaddingValues(
                            horizontal = 8.dp, vertical = 6.dp)
                    ) { Text("导出说明文件", color = Accent, fontSize = 15.sp) }
                }
                Text("覆盖安装不丢数据，不要先卸载。",
                    color = SubInk, fontSize = 12.sp)
            }
            SectionCard("开源许可", "") {
                Text("AndroidX / Jetpack Compose、OkHttp、ZXing 为 Apache-2.0；" +
                    "本地模型引擎等以各自仓库许可为准。",
                    color = Ink, fontSize = 12.sp, lineHeight = 18.sp)
                Text("源码仓库：github.com/lxm5440-ai/AperioLite",
                    color = Accent, fontSize = 12.sp,
                    modifier = Modifier.clickable {
                        browserUrl =
                            "https://github.com/lxm5440-ai/AperioLite"
                    }.padding(vertical = 4.dp))
            }
            if (showDoc) {
                // 文件式说明：像打开一个说明文件，可选字复制，可导出
                AlertDialog(
                    onDismissRequest = { showDoc = false },
                    title = { Text("Aperio使用说明.md", fontSize = 16.sp) },
                    text = {
                        SelectionContainer {
                            Text(ABOUT_DOC, color = Ink, fontSize = 13.sp,
                                lineHeight = 20.sp,
                                modifier = Modifier.heightIn(max = 520.dp)
                                    .verticalScroll(rememberScrollState()))
                        }
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                AppExecutors.launch {
                                    val msg = exportAboutDoc()
                                    runOnUiThread { notice = msg }
                                }
                            },
                            contentPadding = PaddingValues(
                                horizontal = 8.dp, vertical = 6.dp)
                        ) { Text("导出文件") }
                    },
                    dismissButton = {
                        OutlinedButton(
                            onClick = { showDoc = false },
                            contentPadding = PaddingValues(
                                horizontal = 8.dp, vertical = 6.dp)
                        ) { Text("关闭", color = Accent) }
                    })
            }
        }
    }

    // 导出完整说明为文件到下载目录，返回给用户看的结果话
    private fun exportAboutDoc(): String {
        val name = "Aperio使用说明.md"
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "text/markdown")
                    put(MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return "说明文件没存上，稍后再试"
                contentResolver.openOutputStream(uri)?.use {
                    it.write(ABOUT_DOC.toByteArray(Charsets.UTF_8))
                } ?: return "说明文件没存上，稍后再试"
            } else {
                val dir = getExternalFilesDir(null)
                    ?: return "说明文件没存上，稍后再试"
                File(dir, name).writeText(ABOUT_DOC)
            }
            "已导出到下载目录：" + name
        } catch (_: Exception) {
            "说明文件没存上，检查存储权限"
        }
    }

    // 导出上次异常日志到下载目录（与说明导出同一通路），返回结果话
    private fun exportCrashLog(): String {
        val name = "Aperio-异常日志.txt"
        val text = runCatching { CrashLog.exportText(this) }
            .getOrDefault("")
        if (text.isBlank()) return "异常日志是空的，没什么可导出"
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return "异常日志没存上，稍后再试"
                contentResolver.openOutputStream(uri)?.use {
                    it.write(text.toByteArray(Charsets.UTF_8))
                } ?: return "异常日志没存上，稍后再试"
            } else {
                val dir = getExternalFilesDir(null)
                    ?: return "异常日志没存上，稍后再试"
                File(dir, name).writeText(text)
            }
            "已导出到下载目录：" + name
        } catch (_: Exception) {
            "异常日志没存上，检查存储权限"
        }
    }

    // 设置中段按分区拆小函数：每区独立方法，避免单个方法过大（Method too large）。
    // 状态经 with(s) 读同一批 AppState 状态，调用顺序与原 if 顺序一致，功能不变。
    @OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
    @Composable
    private fun ColumnScope.settingsMid(s: AppState) {
        with(s) {
            // 终端分区
            val settingsTerminal: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "terminal") {
                            // 手机终端配置：内置做满不依赖 Termux；已装 Termux 可选
                            val termuxInstalled = remember(resumeTick) {
                                runCatching {
                                    packageManager.getPackageInfo("com.termux", 0); true
                                }.getOrDefault(false)
                            }

                            // 真终端窗口：黑底等宽、输入、输出滚动、历史、清屏
                            run {
                                val termScroll = rememberScrollState()
                                LaunchedEffect(terminalOutput) {
                                    termScroll.animateScrollTo(termScroll.maxValue)
                                }
                                // 默认工作目录就是下载目录，不再单独设置
                                fun termBaseDir(): java.io.File =
                                    android.os.Environment
                                        .getExternalStoragePublicDirectory(
                                            android.os.Environment.DIRECTORY_DOWNLOADS)
                                        .takeIf { it.isDirectory } ?: filesDir
                                fun termCwd(): java.io.File = terminalCwd.takeIf {
                                    it.isNotEmpty() && java.io.File(it).isDirectory
                                }?.let { java.io.File(it) } ?: termBaseDir()
                                fun executeTerm(cmd: String) {
                                    val cwd = termCwd()
                                    if (terminalMode == "termux" &&
                                        !TerminalEngine.isDownload(cmd)) {
                                        terminalOutput += try {
                                            val intent = android.content.Intent(
                                                "com.termux.RUN_COMMAND").apply {
                                                setClassName("com.termux",
                                                    "com.termux.app.RunCommandService")
                                                putExtra("com.termux.RUN_COMMAND_PATH",
                                                    "/data/data/com.termux/files/usr/bin/sh")
                                                putExtra("com.termux.RUN_COMMAND_ARGUMENTS",
                                                    arrayOf("-c", cmd))
                                                putExtra("com.termux.RUN_COMMAND_WORKDIR",
                                                    cwd.absolutePath)
                                                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                                            }
                                            startService(intent)
                                            "已发给 Termux 执行（输出在 Termux 里看）\n"
                                        } catch (_: Exception) {
                                            "Termux 没授权外部应用\n"
                                        }
                                        return
                                    }
                                    terminalBusy = true
                                    val timeout = if (TerminalEngine.isDownload(cmd))
                                        maxOf(terminalTimeout, 600)
                                    else terminalTimeout
                                    AppExecutors.launch {
                                        val r = TerminalEngine.run(
                                            this@MainActivity, cmd, cwd, timeout
                                        ) { progress ->
                                            runOnUiThread {
                                                terminalOutput += progress + "\n"
                                            }
                                        }
                                        runOnUiThread {
                                            terminalBusy = false
                                            terminalOutput += r.text +
                                                if (r.text.endsWith("\n")) "" else "\n"
                                        }
                                    }
                                }
                                fun runTerm() {
                                    val cmd = terminalInput.trim()
                                    if (cmd.isEmpty() || terminalBusy) return
                                    terminalHistory = terminalHistory + cmd
                                    terminalHistIdx = -1
                                    terminalInput = ""
                                    if (cmd == "clear") { terminalOutput = ""; return }
                                    terminalOutput += "$ " + cmd + "\n"
                                    if (cmd == "help") {
                                        terminalOutput += TerminalEngine.HELP
                                        return
                                    }
                                    val head = TerminalEngine.headOf(cmd)
                                    if (head == "cd" &&
                                        TerminalEngine.segmentHeads(cmd).size == 1) {
                                        val arg = cmd.substringAfter(" ", "").trim()
                                        val cwd = termCwd()
                                        val target = when {
                                            arg.isEmpty() || arg == "~" -> termBaseDir()
                                            arg == ".." -> cwd.parentFile ?: cwd
                                            arg.startsWith("/") -> java.io.File(arg)
                                            arg.startsWith("~/") -> java.io.File(
                                                termBaseDir(), arg.drop(2))
                                            else -> java.io.File(cwd, arg)
                                        }
                                        if (target.isDirectory) {
                                            terminalCwd = target.absolutePath
                                            terminalOutput += target.absolutePath + "\n"
                                        } else terminalOutput += "目录不存在\n"
                                        return
                                    }
                                    val (danger, reason) =
                                        TerminalEngine.dangerOf(cmd)
                                    when (danger) {
                                        TerminalEngine.Danger.BLOCKED ->
                                            terminalOutput += reason + "\n"
                                        // 危险命令也直接跑，不再弹窗确认
                                        else -> executeTerm(cmd)
                                    }
                                }
                                Column(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(Color(0xFF0B0F14))
                                        .border(1.dp, Color(0xFF2A3B4D),
                                            RoundedCornerShape(16.dp))
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("终端", color = Color(0xFF7EE2A8),
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 13.sp, fontWeight = FontWeight.Bold,
                                            modifier = Modifier.weight(1f))
                                        Text(if (terminalBusy) "停止" else "清屏",
                                            color = if (terminalBusy)
                                                Color(0xFFFF9E9E)
                                            else Color(0xFF9FB3C8), fontSize = 13.sp,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(999.dp))
                                                .clickable {
                                                    if (terminalBusy)
                                                        TerminalEngine.cancel()
                                                    else terminalOutput = ""
                                                }
                                                .padding(horizontal = 8.dp, vertical = 4.dp))
                                    }
                                    Box(Modifier.fillMaxWidth().height(300.dp)
                                        .verticalScroll(termScroll)) {
                                        SelectionContainer {
                                            Text(terminalOutput,
                                                color = Color(0xFFE6EDF3),
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 13.sp, lineHeight = 18.sp)
                                        }
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text("$", color = Color(0xFF7EE2A8),
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 15.sp, fontWeight = FontWeight.Bold)
                                        OutlinedTextField(
                                            value = terminalInput,
                                            onValueChange = { terminalInput = it },
                                            singleLine = true,
                                            enabled = !terminalBusy,
                                            placeholder = { Text("输入命令，如 ls / curl 网址 -O",
                                                color = Color(0xFF6B7C8D), fontSize = 13.sp) },
                                            textStyle = androidx.compose.ui.text.TextStyle(
                                                color = Color(0xFFE6EDF3), fontSize = 14.sp,
                                                fontFamily = FontFamily.Monospace),
                                            keyboardOptions = KeyboardOptions(
                                                imeAction = ImeAction.Send),
                                            keyboardActions = KeyboardActions(
                                                onSend = { runTerm() }),
                                            colors = OutlinedTextFieldDefaults.colors(
                                                focusedBorderColor = Color(0xFF2F81F7),
                                                unfocusedBorderColor = Color(0xFF2A3B4D),
                                                focusedContainerColor = Color(0xFF111820),
                                                unfocusedContainerColor = Color(0xFF111820),
                                                cursorColor = Color(0xFF7EE2A8)),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.weight(1f))
                                        Text("↑", color = Color(0xFF9FB3C8), fontSize = 18.sp,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(999.dp))
                                                .clickable {
                                                    if (terminalHistory.isNotEmpty()) {
                                                        terminalHistIdx = if (terminalHistIdx < 0)
                                                            terminalHistory.lastIndex
                                                        else maxOf(0, terminalHistIdx - 1)
                                                        terminalInput =
                                                            terminalHistory[terminalHistIdx]
                                                    }
                                                }.padding(horizontal = 6.dp, vertical = 4.dp))
                                        Text("↓", color = Color(0xFF9FB3C8), fontSize = 18.sp,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(999.dp))
                                                .clickable {
                                                    if (terminalHistIdx >= 0) {
                                                        terminalHistIdx++
                                                        terminalInput = if (terminalHistIdx >
                                                            terminalHistory.lastIndex) {
                                                            terminalHistIdx = -1; ""
                                                        } else terminalHistory[terminalHistIdx]
                                                    }
                                                }.padding(horizontal = 6.dp, vertical = 4.dp))
                                        Button(onClick = { runTerm() },
                                            enabled = !terminalBusy,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = Color(0xFF1F6FEB)),
                                            shape = RoundedCornerShape(10.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 14.dp, vertical = 8.dp)) {
                                            Text("运行", fontSize = 14.sp)
                                        }
                                    }
                                }
                            }
                            SectionCard("终端方式", "") {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    optionChip("内置终端", terminalMode == "builtin") {
                                        terminalMode = "builtin"
                                        store.terminalMode = "builtin"
                                    }
                                    if (termuxInstalled) {
                                        optionChip("Termux（可选）",
                                            terminalMode == "termux") {
                                            terminalMode = "termux"
                                            store.terminalMode = "termux"
                                            }
                                    }
                                }
                                if (!termuxInstalled) {
                                    // 官方推荐 F-Droid 下载页，可直接下 APK，不用装 F-Droid
                                    OutlinedButton(onClick = {
                                        val url =
                                            "https://f-droid.org/en/packages/com.termux/"
                                        if (!openCustomTab(url)) browserUrl = url
                                    }, shape = RoundedCornerShape(999.dp),
                                        contentPadding = PaddingValues(
                                            horizontal = 12.dp, vertical = 6.dp)) {
                                        Text("下载 Termux（官方）", color = Accent,
                                            maxLines = 1)
                                    }
                                }
                                if (termuxInstalled && terminalMode == "termux") {
                                    Text("走 Termux 需要它允许外部应用：" +
                                        "在 Termux 的 ~/.termux/termux.properties " +
                                        "加 allow-external-apps=true 后重启 Termux。",
                                        color = SubInk, fontSize = 13.sp)
                                    Row(horizontalArrangement =
                                        Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(onClick = {
                                            copyClip(
                                                "allow-external-apps=true",
                                                label = "termux")
                                            notice = "已复制配置行，去 Termux 粘贴"
                                        }, shape = RoundedCornerShape(999.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                            Text("复制配置行", color = Accent)
                                        }
                                        OutlinedButton(onClick = {
                                            val intent = packageManager
                                                .getLaunchIntentForPackage("com.termux")
                                            if (intent == null) {
                                                termuxStatus = "打不开 Termux，检查它是否被停用"
                                            } else runCatching {
                                                startActivity(intent)
                                            }.onFailure {
                                                termuxStatus = "打不开 Termux，检查它是否被停用"
                                            }
                                        }, shape = RoundedCornerShape(999.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                            Text("打开 Termux", color = Accent)
                                        }
                                    }
                                    if (termuxStatus.isNotEmpty()) {
                                        Text(termuxStatus, color = SubInk,
                                            fontSize = 13.sp)
                                    }
                                }
                            }
                            SectionCard("运行设置", "") {
                                Text("超时", color = Ink, fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold)
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    listOf(5, 15, 30, 60).forEach { sec ->
                                        optionChip(sec.toString() + " 秒",
                                            terminalTimeout == sec) {
                                            terminalTimeout = sec
                                            store.terminalTimeoutSec = sec
                                        }
                                    }
                                }
                            }
                            }
            }
            // 权限分区
            val settingsPermissions: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "permissions") {
                            // 权限就是权限：独立页，只管权限与办事通道，不混模型/通用
                            SectionCard("权限与通道", "",
                                listOf(Color.White.copy(alpha = 0.92f), Color(0xFFFFE3EC))) {
                            // 权限卡：麦克风/通知/唤醒
                            val permissionsBasic: @Composable ColumnScope.() -> Unit = {
                            val micOk = checkSelfPermission(
                                android.Manifest.permission.RECORD_AUDIO) ==
                                android.content.pm.PackageManager.PERMISSION_GRANTED
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("麦克风", color = Ink, fontSize = 15.sp,
                                    modifier = Modifier.weight(1f))
                                if (micOk) Text("已开启", color = Accent, fontSize = 14.sp)
                                else Text("去开启", color = Accent, fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        micGuidePermission.launch(
                                            android.Manifest.permission.RECORD_AUDIO)
                                    }.padding(horizontal = 12.dp, vertical = 8.dp))
                            }
                            val notifOk = android.os.Build.VERSION.SDK_INT < 33 ||
                                checkSelfPermission(
                                    android.Manifest.permission.POST_NOTIFICATIONS) ==
                                android.content.pm.PackageManager.PERMISSION_GRANTED
                            val alarmMgr = getSystemService(
                                android.content.Context.ALARM_SERVICE)
                                as android.app.AlarmManager
                            val exactOk = android.os.Build.VERSION.SDK_INT < 31 ||
                                alarmMgr.canScheduleExactAlarms()
                            // 提醒基础功能合并一处
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("提醒", color = Ink, fontSize = 15.sp)
                                    Text(when {
                                        !notifOk -> "通知未开"
                                        !exactOk -> "准时提醒未开"
                                        else -> "已就绪"
                                    }, color = SubInk, fontSize = 13.sp)
                                }
                                if (notifOk && exactOk)
                                    Text("已开启", color = Accent, fontSize = 14.sp)
                                else Text("去开启", color = Accent, fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        if (!notifOk) notifPermission.launch(
                                            android.Manifest.permission.POST_NOTIFICATIONS)
                                        else runCatching {
                                            startActivity(android.content.Intent(
                                                android.provider.Settings
                                                    .ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                                Uri.parse("package:" + packageName)))
                                        }.onFailure { notice = "打不开提醒设置页" }
                                    }.padding(horizontal = 12.dp, vertical = 8.dp))
                            }
                            // 提醒弹窗开关：关了到点只发普通通知，
                            // 不全屏/不横幅弹窗，仍响铃震动；
                            // 已设的提醒到点现读开关，不用重设
                            Row(verticalAlignment =
                                Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("提醒弹窗", color = Ink,
                                        fontSize = 15.sp)
                                    Text(if (reminderPopupOn)
                                        "到点全屏/横幅弹窗提醒"
                                        else "只发通知，不弹窗（仍响铃震动）",
                                        color = SubInk, fontSize = 12.sp)
                                }
                                CompactSwitch(
                                    checked = reminderPopupOn,
                                    onCheckedChange = { on ->
                                        reminderPopupOn = on
                                        store.reminderPopup = on
                                        notice = if (on)
                                            "提醒弹窗已开：到点会弹窗提醒"
                                        else "提醒弹窗已关：到点只发通知，" +
                                            "不弹窗"
                                    })
                            }
                            var wakeOn by remember(resumeTick) { mutableStateOf(
                                com.xlm.aperiolite.voice.WakeService.running ||
                                    PermissionGuard.wakeDesired(this@MainActivity)) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("唤醒「小欧小欧」", color = Ink, fontSize = 15.sp,
                                    modifier = Modifier.weight(1f))
                                CompactSwitch(checked = wakeOn, onCheckedChange = { on ->
                                    if (on && checkSelfPermission(
                                            android.Manifest.permission.RECORD_AUDIO) !=
                                        android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                        notice = "先开启麦克风，再开唤醒"
                                        micGuidePermission.launch(
                                            android.Manifest.permission.RECORD_AUDIO)
                                        return@CompactSwitch
                                    }
                                    wakeOn = on
                                    PermissionGuard.setWakeDesired(
                                        this@MainActivity, on)
                                    val intent = android.content.Intent(
                                        this@MainActivity,
                                        com.xlm.aperiolite.voice.WakeService::class.java)
                                    if (on) {
                                        runCatching { startForegroundService(intent) }
                                            .onFailure { wakeOn = false; notice = "唤醒服务启动失败" }
                                    } else stopService(intent)
                                })
                            }
                            wakeSensitivityRow(s)
                            // 新旧唤醒切换：离线异常/想对比时一键
                            // 切回旧在线待命，约 2 秒内生效不用重启
                            var wakeOfflineOn by remember(resumeTick) {
                                mutableStateOf(store.wakeOfflineEnabled)
                            }
                            Row(verticalAlignment =
                                Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("离线唤醒（新）", color = Ink,
                                        fontSize = 15.sp)
                                    Text(
                                        if (wakeOfflineOn)
                                            "本机模型待命，不联网不起识别器"
                                        else
                                            "已切旧在线待命，喊词走联网确认",
                                        color = SubInk, fontSize = 12.sp)
                                }
                                CompactSwitch(checked = wakeOfflineOn,
                                    onCheckedChange = { on ->
                                        wakeOfflineOn = on
                                        store.wakeOfflineEnabled = on
                                    })
                            }
                            var wakeAckOn by remember(resumeTick) {
                                mutableStateOf(store.wakeAckEnabled)
                            }
                            Row(verticalAlignment =
                                Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("唤醒应答", color = Ink,
                                        fontSize = 15.sp)
                                    Text(
                                        if (wakeAckOn)
                                            "只喊唤醒词时先答「在的，请说」再听指令"
                                        else
                                            "喊醒后不说话，直接听指令",
                                        color = SubInk, fontSize = 12.sp)
                                }
                                CompactSwitch(checked = wakeAckOn,
                                    onCheckedChange = { on ->
                                        wakeAckOn = on
                                        store.wakeAckEnabled = on
                                    })
                            }
                            var wakeToneOn by remember(resumeTick) {
                                mutableStateOf(store.wakeHitToneEnabled)
                            }
                            Row(verticalAlignment =
                                Alignment.CenterVertically) {
                                Text("唤醒提示音", color = Ink,
                                    fontSize = 15.sp,
                                    modifier = Modifier.weight(1f))
                                CompactSwitch(checked = wakeToneOn,
                                    onCheckedChange = { on ->
                                        wakeToneOn = on
                                        store.wakeHitToneEnabled = on
                                    })
                            }
                            // 触发数据记录：调灵敏度看真数不靠体感
                            val wakeStats = remember(resumeTick) {
                                val last = store.wakeLastHitAt
                                val lastText = if (last > 0L) {
                                    " · 上次 " +
                                        java.text.SimpleDateFormat(
                                            "MM-dd HH:mm",
                                            java.util.Locale.CHINA)
                                            .format(java.util.Date(last)) +
                                        "「" + store.wakeLastKeyword + "」"
                                } else ""
                                "离线已唤醒 " + store.wakeOfflineHits +
                                    " 次 · 防重复压掉 " +
                                    store.wakeOfflineSuppressed +
                                    " 次 · 退回在线 " +
                                    store.wakeOfflineFallbacks +
                                    " 次" + lastText
                            }
                            Text(wakeStats, color = SubInk,
                                fontSize = 12.sp)
                            // 待命听声时系统会一直显示麦克风指示点，先说清
                            // 不是偷听；通知栏「暂停唤醒」不用进应用就能关
                            Text("唤醒待命本机听声，会显示麦克风指示点；喊醒后听指令要联网，通知栏可暂停",
                                color = SubInk, fontSize = 12.sp)
                            // Android 14 起全屏通知要手动授予：没开锁屏唤醒
                            // 可能弹不出来，给直达系统设置页的入口，回前台自动重检
                            val fullScreenOk = remember(resumeTick, wakeOn) {
                                android.os.Build.VERSION.SDK_INT < 34 ||
                                    runCatching {
                                        getSystemService(
                                            android.app.NotificationManager::class.java)
                                            .canUseFullScreenIntent()
                                    }.getOrDefault(false)
                            }
                            if (wakeOn && !fullScreenOk) {
                                Row(verticalAlignment =
                                    Alignment.CenterVertically) {
                                    Text("全屏通知未开，锁屏唤醒可能弹不出来",
                                        color = SubInk, fontSize = 13.sp,
                                        modifier = Modifier.weight(1f))
                                    Text("去开启", color = Accent,
                                        fontSize = 14.sp,
                                        modifier = Modifier.clickable {
                                            runCatching {
                                                startActivity(
                                                    android.content.Intent(
                                                        android.provider.Settings
                                                            .ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                                        Uri.parse(
                                                            "package:" +
                                                                packageName)))
                                            }.onFailure {
                                                notice = "打不开全屏通知设置页"
                                            }
                                        }.padding(horizontal = 12.dp,
                                            vertical = 8.dp))
                                }
                            }
                            // 后台保活：电池优化会杀唤醒/悬浮/提醒，
                            // 给豁免引导，状态实测、回前台重检
                            val batteryOk = remember(resumeTick) {
                                runCatching {
                                    (getSystemService(
                                        android.content.Context.POWER_SERVICE)
                                        as android.os.PowerManager)
                                        .isIgnoringBatteryOptimizations(
                                            packageName)
                                }.getOrDefault(false)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("后台保活（电池豁免）", color = Ink,
                                        fontSize = 15.sp)
                                    Text(if (batteryOk)
                                        "已豁免，唤醒/悬浮/提醒不易被系统杀掉"
                                        else "未豁免：系统省电可能杀掉唤醒、" +
                                            "悬浮窗和提醒，建议开启",
                                        color = SubInk, fontSize = 12.sp)
                                }
                                if (batteryOk) Text("已开启", color = Accent,
                                    fontSize = 14.sp)
                                else Text("去开启", color = Accent,
                                    fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        val done = runCatching {
                                            startActivity(
                                                android.content.Intent(
                                                    android.provider.Settings
                                                        .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                                    Uri.parse("package:" +
                                                        packageName)))
                                            true
                                        }.getOrDefault(false)
                                        if (!done) runCatching {
                                            startActivity(
                                                android.content.Intent(
                                                    android.provider.Settings
                                                        .ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                        }.onFailure {
                                            notice = "打不开电池设置页，" +
                                                "去系统设置→应用→Aperio→电池里选不限制"
                                        }
                                    }.padding(horizontal = 12.dp,
                                        vertical = 8.dp))
                            }
                            // ROM 家族引导：按本机系统给厂商私有页直达
                            // （自启动/后台省电/锁屏弹窗），跳不过去退
                            // 应用设置并明说手动路径；能力摘要全是实测
                            val caps = remember(resumeTick) {
                                CapabilityProbe.probe(this@MainActivity)
                            }
                            Text(CapabilityProbe.summary(caps),
                                color = SubInk, fontSize = 12.sp)
                            listOf(
                                GuideTarget.AUTO_START,
                                GuideTarget.VENDOR_BATTERY,
                                GuideTarget.LOCK_POPUP
                            ).forEach { target ->
                                Row(verticalAlignment =
                                    Alignment.CenterVertically) {
                                    Text(target.label, color = Ink,
                                        fontSize = 15.sp,
                                        modifier = Modifier.weight(1f))
                                    Text("去设置", color = Accent,
                                        fontSize = 14.sp,
                                        modifier = Modifier.clickable {
                                            notice = RomGuide.open(
                                                this@MainActivity, target)
                                        }.padding(horizontal = 12.dp,
                                            vertical = 8.dp))
                                }
                            }
                            Text("再在最近任务里锁定 Aperio，保活才稳。",
                                color = SubInk, fontSize = 12.sp)
                            }
                            // 权限卡：悬浮窗/应用权限/Shizuku
                            val permissionsOverlay: @Composable ColumnScope.() -> Unit = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("悬浮窗", color = Ink, fontSize = 15.sp,
                                    modifier = Modifier.weight(1f))
                                if (OverlayReserve.canDraw(this@MainActivity)) {
                                    var dotOn by remember(resumeTick) {
                                        mutableStateOf(FloatingDotService.running ||
                                            PermissionGuard.floatingDesired(
                                                this@MainActivity))
                                    }
                                    CompactSwitch(checked = dotOn, onCheckedChange = { on ->
                                        val intent = android.content.Intent(
                                            this@MainActivity,
                                            FloatingDotService::class.java)
                                        PermissionGuard.setFloatingDesired(
                                            this@MainActivity, on)
                                        if (on) {
                                            runCatching { startService(intent) }
                                                .onSuccess { dotOn = true }
                                                .onFailure {
                                                    notice = "光点启动失败"
                                                }
                                        } else {
                                            stopService(intent); dotOn = false
                                        }
                                    })
                                } else Text("去开启", color = Accent, fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        runCatching {
                                            startActivity(
                                                OverlayReserve.guideIntent(this@MainActivity))
                                        }.onFailure { notice = "打不开悬浮窗设置页" }
                                    }.padding(horizontal = 12.dp, vertical = 8.dp))
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("圈选翻译", color = Ink, fontSize = 15.sp,
                                    modifier = Modifier.weight(1f))
                                Text("立即圈选", color = Accent, fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        notice =
                                            CircleTranslateService.start(
                                                this@MainActivity).second
                                    }.padding(horizontal = 8.dp, vertical = 8.dp))
                                Text("长按横条设置", color = Accent, fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        // 设为默认助手后，长按底部横条直接圈选翻译
                                        val done = runCatching {
                                            if (android.os.Build.VERSION.SDK_INT >= 29) {
                                                val rm = getSystemService(
                                                    android.app.role.RoleManager::class.java)
                                                if (rm != null &&
                                                    rm.isRoleHeld(
                                                        android.app.role.RoleManager
                                                            .ROLE_ASSISTANT)) {
                                                    notice =
                                                        "已是默认助手，长按底部横条就能圈选"
                                                    true
                                                } else if (rm != null &&
                                                    rm.isRoleAvailable(
                                                        android.app.role.RoleManager
                                                            .ROLE_ASSISTANT)) {
                                                    startActivity(
                                                        rm.createRequestRoleIntent(
                                                            android.app.role.RoleManager
                                                                .ROLE_ASSISTANT))
                                                    true
                                                } else false
                                            } else false
                                        }.getOrDefault(false)
                                        if (!done) runCatching {
                                            startActivity(android.content.Intent(
                                                android.provider.Settings
                                                    .ACTION_VOICE_INPUT_SETTINGS))
                                        }.onFailure {
                                            notice = "打不开助手设置页"
                                        }
                                    }.padding(horizontal = 8.dp, vertical = 8.dp))
                            }
                            Text("隐私：圈选截图只在本机做文字识别（OCR），" +
                                "图片不上传；点翻译时只把识别出的文字" +
                                "发给已配的智谱免费模型。",
                                color = SubInk, fontSize = 12.sp)
                            Text("应用权限总页", color = Accent, fontSize = 14.sp,
                                modifier = Modifier.clickable {
                                    runCatching {
                                        startActivity(android.content.Intent(
                                            android.provider.Settings
                                                .ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.parse("package:" + packageName)))
                                    }.onFailure { notice = "打不开应用设置页" }
                                }.padding(vertical = 6.dp))
                            // 系统特殊权限：状态实测，点去开启跳系统设置页，回前台重检
                            val specialPerms = remember(resumeTick) {
                                val a11y = runCatching {
                                    android.provider.Settings.Secure.getString(
                                        contentResolver,
                                        android.provider.Settings.Secure
                                            .ENABLED_ACCESSIBILITY_SERVICES)
                                        ?.contains(packageName) == true
                                }.getOrDefault(false)
                                val notifListen = runCatching {
                                    android.provider.Settings.Secure.getString(
                                        contentResolver,
                                        "enabled_notification_listeners")
                                        ?.contains(packageName) == true
                                }.getOrDefault(false)
                                val usage = runCatching {
                                    val ops = getSystemService(
                                        android.content.Context.APP_OPS_SERVICE)
                                        as android.app.AppOpsManager
                                    val mode = if (android.os.Build.VERSION.SDK_INT >= 29)
                                        ops.unsafeCheckOpNoThrow(
                                            android.app.AppOpsManager
                                                .OPSTR_GET_USAGE_STATS,
                                            android.os.Process.myUid(), packageName)
                                    else ops.checkOpNoThrow(
                                        android.app.AppOpsManager
                                            .OPSTR_GET_USAGE_STATS,
                                        android.os.Process.myUid(), packageName)
                                    mode == android.app.AppOpsManager.MODE_ALLOWED
                                }.getOrDefault(false)
                                val install = android.os.Build.VERSION.SDK_INT < 26 ||
                                    packageManager.canRequestPackageInstalls()
                                val files = android.os.Build.VERSION.SDK_INT < 30 ||
                                    android.os.Environment.isExternalStorageManager()
                                listOf(a11y, notifListen, usage, install, files)
                            }
                            val permRow: @Composable (
                                String, Boolean, () -> Unit) -> Unit =
                                { title, ok, open ->
                                    Row(verticalAlignment =
                                        Alignment.CenterVertically) {
                                        Text(title, color = Ink, fontSize = 15.sp,
                                            modifier = Modifier.weight(1f))
                                        if (ok) Text("已开启", color = Accent,
                                            fontSize = 14.sp)
                                        else Text("去开启", color = Accent,
                                            fontSize = 14.sp,
                                            modifier = Modifier.clickable { open() }
                                                .padding(horizontal = 12.dp,
                                                    vertical = 8.dp))
                                    }
                                }
                            fun openSettings(action: String, withPackage: Boolean) {
                                runCatching {
                                    startActivity(android.content.Intent(action).apply {
                                        if (withPackage) data =
                                            Uri.parse("package:" + packageName)
                                    })
                                }.onFailure { notice = "打不开系统设置页" }
                            }
                            permRow("无障碍",
                                specialPerms[0]) {
                                openSettings(android.provider.Settings
                                    .ACTION_ACCESSIBILITY_SETTINGS, false)
                            }
                            Text("隐私：无障碍只在你让它办事时读当前页面" +
                                "文字/按钮并点击滑动，不在后台偷看；" +
                                "读到的页面文字可能随任务发给已配置模型" +
                                "判断下一步，不用可随时在系统设置关掉。",
                                color = SubInk, fontSize = 12.sp)
                            permRow("通知读取",
                                specialPerms[1]) {
                                openSettings("android.settings" +
                                    ".ACTION_NOTIFICATION_LISTENER_SETTINGS", false)
                            }
                            permRow("使用情况",
                                specialPerms[2]) {
                                openSettings(android.provider.Settings
                                    .ACTION_USAGE_ACCESS_SETTINGS, false)
                            }
                            permRow("安装应用",
                                specialPerms[3]) {
                                openSettings(android.provider.Settings
                                    .ACTION_MANAGE_UNKNOWN_APP_SOURCES, true)
                            }
                            permRow("文件访问",
                                specialPerms[4]) {
                                if (android.os.Build.VERSION.SDK_INT >= 30)
                                    openSettings(android.provider.Settings
                                        .ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                        true)
                                else openSettings(android.provider.Settings
                                    .ACTION_APPLICATION_DETAILS_SETTINGS, true)
                            }
                            // Shizuku：装了直达应用开启，没装引导官方下载，
                            // 回 Aperio 前台按 resumeTick 自动重检装没装
                            val shizukuInstalled = remember(resumeTick) {
                                runCatching {
                                    packageManager.getPackageInfo(
                                        ChannelPolicy.SHIZUKU_PACKAGE, 0); true
                                }.getOrDefault(false)
                            }
                            val shizukuStatus = remember(resumeTick, channelTick) {
                                com.xlm.aperiolite.core.ShizukuChannel
                                    .status(this@MainActivity)
                            }
                            listOf(
                                Triple("Shizuku", shizukuInstalled,
                                    "https://shizuku.rikka.app/zh-hans/download/")
                            ).forEach { (label, installed, url) ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(label, color = Ink, fontSize = 15.sp)
                                        Text(shizukuStatus.note,
                                            color = SubInk, fontSize = 13.sp)
                                    }
                                    Text(when {
                                            !installed -> "去下载"
                                            shizukuStatus.ready -> "已授权"
                                            else -> "请求授权"
                                        },
                                        color = Accent, fontSize = 14.sp,
                                        modifier = Modifier.clickable {
                                            val pkg =
                                                ChannelPolicy.SHIZUKU_PACKAGE
                                            if (installed && !shizukuStatus.ready &&
                                                com.xlm.aperiolite.core
                                                    .ShizukuChannel.requestPermission()) {
                                                notice = "在 Shizuku 弹窗里点允许"
                                                channelTick++
                                            }
                                            val intent = if (installed &&
                                                !com.xlm.aperiolite.core
                                                    .ShizukuChannel.ping())
                                                packageManager
                                                    .getLaunchIntentForPackage(pkg)
                                                else null
                                            if (intent != null) {
                                                runCatching { startActivity(intent) }
                                                    .onFailure {
                                                        notice = "打不开 " + label +
                                                            "，检查它是否被停用"
                                                    }
                                            } else if (!openCustomTab(url)) {
                                                browserUrl = url
                                            }
                                        }.padding(horizontal = 12.dp, vertical = 8.dp))
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            }
                            // 权限卡：办事通道
                            val permissionsChannels: @Composable ColumnScope.() -> Unit = {
                            val channelStatuses = remember(capabilities, channelTick) {
                                ChannelPolicy.probe(this@MainActivity)
                            }
                            // 无障碍/Shizuku 上面已有专用行，这里只留根权限卡，不重复
                            channelStatuses.filter {
                                it.channel == Channel.ROOT
                            }.forEach { st ->
                                Column(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                                        .background(Color.White.copy(alpha = 0.65f)).padding(horizontal = 12.dp, vertical = 10.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(st.channel.label, color = Ink, fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold)
                                        Spacer(Modifier.weight(1f))
                                        Text(
                                            when (st.state) {
                                                ChannelState.READY -> "可用"
                                                ChannelState.INSTALLED_NEED_ENABLE -> "待开启"
                                                ChannelState.NOT_INSTALLED -> "未装"
                                            },
                                            color = if (st.ready) Accent else Coral, fontSize = 13.sp
                                        )
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    Text(st.note, color = SubInk, fontSize = 13.sp)
                                    if (st.channel == Channel.ROOT) {
                                        Spacer(Modifier.height(8.dp))
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(
                                                onClick = {
                                                    if (rootBusy) return@OutlinedButton
                                                    rootBusy = true
                                                    notice = "正在请求根权限，在弹窗里点允许"
                                                    AppExecutors.launch {
                                                        val ok = ChannelPolicy
                                                            .requestRootAccess(
                                                                this@MainActivity)
                                                        if (ok) PermissionGuard
                                                            .checkAsync(
                                                                this@MainActivity,
                                                                force = true)
                                                        runOnUiThread {
                                                            rootBusy = false
                                                            channelTick++
                                                            CapabilityScanner.invalidate()
                                                            capabilityTick++
                                                            notice = if (ok)
                                                                "根权限已授权，可用"
                                                            else "根权限没授权：在 KernelSU 超级用户里给 Aperio 打开，再点请求授权"
                                                        }
                                                    }
                                                },
                                                shape = RoundedCornerShape(16.dp),
                                                modifier = Modifier.fillMaxWidth()
                                                    .heightIn(min = 44.dp),
                                                contentPadding = PaddingValues(
                                                    horizontal = 10.dp, vertical = 6.dp)
                                            ) {
                                                Text(if (rootBusy) "请求中…"
                                                    else if (st.ready) "重新检测根权限"
                                                    else "请求授权", color = Accent, maxLines = 1)
                                            }
                                            OutlinedButton(
                                                onClick = {
                                                    runCatching {
                                                        startActivity(ChannelPolicy
                                                            .guideIntent(this@MainActivity, st.channel))
                                                    }.onFailure {
                                                        notice = "打不开 KernelSU 官方页，检查网络"
                                                    }
                                                },
                                                shape = RoundedCornerShape(16.dp),
                                                modifier = Modifier.fillMaxWidth()
                                                    .heightIn(min = 44.dp),
                                                contentPadding = PaddingValues(
                                                    horizontal = 10.dp, vertical = 6.dp)
                                            ) {
                                                val hasManager = remember(resumeTick) {
                                                    listOf("me.weishu.kernelsu",
                                                        "com.rifsxd.ksunext",
                                                        "com.topjohnwu.magisk").any {
                                                        runCatching {
                                                            packageManager
                                                                .getPackageInfo(it, 0); true
                                                        }.getOrDefault(false)
                                                    }
                                                }
                                                Text(if (hasManager) "打开 KernelSU"
                                                    else "装 KernelSU",
                                                    color = Accent, maxLines = 1)
                                            }
                                        }
                                    } else if (!st.ready && st.channel != Channel.DIRECT) {
                                        Spacer(Modifier.height(8.dp))
                                        OutlinedButton(
                                            onClick = {
                                                runCatching {
                                                    startActivity(
                                                        ChannelPolicy.guideIntent(this@MainActivity, st.channel)
                                                    )
                                                }
                                            },
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier.fillMaxWidth()
                                                .heightIn(min = 44.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 10.dp, vertical = 6.dp)
                                        ) {
                                            Text(if (st.state ==
                                                ChannelState.NOT_INSTALLED)
                                                "去下载" else "去开启",
                                                color = Accent, maxLines = 1)
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            }
                            permissionGuardRow(s)
                            permissionsBasic()
                            permissionsOverlay()
                            permissionsChannels()
                            }
                            }
            }
            // 关于分区：简洁带图，完整说明收进文件式弹窗（见 settingsAboutCard）
            val settingsAbout: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "about") {
                            settingsAboutCard(s)
                            settingsVersionUpdate(s)
                            }
            }
            // 账号分区
            val settingsAccount: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "account") {
                            // 账号只留 GitHub；自定义接口在模型配置里，不重复
                            SectionCard("账号", "") {
                            if (acctType == "github") {
                                Button(
                                    onClick = {
                                        val url =
                                            "https://github.com/settings/tokens/new?description=Aperio&scopes=repo"
                                        if (!openCustomTab(url)) browserUrl = url
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("GitHub 网页登录 / 生成令牌",
                                        fontSize = 16.sp)
                                }
                                OutlinedButton(
                                    onClick = {
                                        browserUrl =
                                            "https://github.com/settings/tokens/new?description=Aperio&scopes=repo"
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("内置浏览器打开", color = Accent) }
                            }
                            OutlinedTextField(acctId, { acctId = it },
                                label = { Text("GitHub 用户名（不是邮箱）") },
                                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp))
                            OutlinedTextField(acctSecret, { acctSecret = it },
                                label = { Text(
                                    if (store.accountConfigured(acctType))
                                        "令牌（已保存）" else "令牌（粘贴回来）"
                                ) },
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    if (cloudBusy) {
                                        notice = "备份处理中，办完再改账号"
                                        return@OutlinedButton
                                    }
                                    val id = acctId.trim()
                                    val problem = when {
                                        id.isEmpty() -> "先填 GitHub 用户名"
                                        "@" in id ->
                                            "填 GitHub 用户名，不是邮箱"
                                        !id.matches(Regex("[A-Za-z0-9-]+")) ->
                                            "GitHub 用户名不对：只能是字母、数字和横线"
                                        acctSecret.isBlank() &&
                                            !store.accountConfigured(acctType) ->
                                            "先填密钥"
                                        else -> ""
                                    }
                                    if (problem.isNotEmpty()) {
                                        notice = problem; return@OutlinedButton
                                    }
                                    // 密钥留空（含只打空格）= 不改已保存的，绝不误删
                                    val saved = store.saveAccount(acctType, id, acctServer,
                                        acctSecret.takeIf { it.isNotBlank() })
                                    if (!saved) {
                                        notice = "账号格式不对，未保存"
                                        return@OutlinedButton
                                    }
                                    if (acctSecret.isNotBlank() &&
                                        store.accountSecret(acctType) != acctSecret.trim()
                                    ) {
                                        notice = "密钥加密保存失败，未保存，稍后再试"
                                    } else {
                                        acctId = id; acctSecret = ""
                                        CapabilityScanner.invalidate(); capabilityTick++
                                        notice = "已保存账号（密钥加密存）"
                                    }
                                }, shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 46.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("保存", color = Accent)
                                }
                                run {
                                    OutlinedButton(onClick = {
                                        if (acctBusy) return@OutlinedButton
                                        val secret = acctSecret.trim().ifEmpty {
                                            store.accountSecret(acctType)
                                        }
                                        if (acctId.isBlank() || secret.isBlank()) {
                                            notice = "先填用户名和令牌，再验证"
                                            return@OutlinedButton
                                        }
                                        acctBusy = true; notice = "正在验证…"
                                        verifyAccount(acctType, acctId, secret) {
                                            acctBusy = false; notice = it
                                        }
                                    }, enabled = !acctBusy,
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 46.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                        Text(if (acctBusy) "验证中…" else "验证",
                                            color = Accent)
                                    }
                                }
                                OutlinedButton(onClick = {
                                    if (cloudBusy) notice = "备份处理中，办完再改账号"
                                    else showClearAcctConfirm = true
                                }, shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 46.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("清除", color = Coral)
                                }
                            }
                            }
                            }
            }
            // 备份分区（含 startBackup/startRestoreCheck 局部函数）
            val settingsBackup: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "backup") {
                            // 备份/恢复分别三选一：Muse 中转（默认，扫码配对一次）、
                            // GitHub（已填令牌兜底）、本地文件
                            fun startBackup() {
                                if (cloudBusy) return
                                backupPw = backupPw.trim()
                                if (backupPw.length < 10) {
                                    cloudStatus = "备份密码至少 10 位，未备份"
                                    return
                                }
                                if (backupTarget == "muse" &&
                                    !MuseRelay.hasPairing(store)) {
                                    cloudStatus =
                                        "还没连接 Muse：扫码配对一次即可，不用填令牌"
                                    launchPairScan("扫 Muse 连接码")
                                    return
                                }
                                if (backupTarget == "github" &&
                                    !store.accountConfigured("github")) {
                                    cloudStatus = "GitHub 还没填令牌：" +
                                        "可选 Muse 中转或本地文件；" +
                                        "要用 GitHub 再去设置→账号填一次"
                                    return
                                }
                                store.backupPassword = backupPw
                                if (store.backupPassword != backupPw) {
                                    cloudStatus =
                                        "备份密码加密保存失败，未备份，稍后再试"
                                    return
                                }
                                cloudBusy = true
                                cloudStatus = when (backupTarget) {
                                    "muse" -> "正在经 Muse 中转备份…"
                                    "github" -> "正在备份到 GitHub…"
                                    else -> "正在打包加密备份…"
                                }
                                val route = backupTarget
                                AppExecutors.launch {
                                    if (route == "local") {
                                        val (envelope, sealError) =
                                            LocalBackup.seal(
                                                store.exportBackup(), backupPw)
                                        runOnUiThread {
                                            if (envelope == null) {
                                                cloudBusy = false
                                                cloudStatus = sealError
                                                store.cloudLastStatus =
                                                    cloudStatus
                                            } else {
                                                pendingLocalEnvelope = envelope
                                                cloudStatus =
                                                    "选个位置保存备份文件"
                                                runCatching {
                                                    localBackupLauncher.launch(
                                                        LocalBackup.FILE_NAME)
                                                }.onFailure {
                                                    cloudBusy = false
                                                    pendingLocalEnvelope = ""
                                                    cloudStatus =
                                                        "打不开文件选择器，未备份"
                                                    store.cloudLastStatus =
                                                        cloudStatus
                                                }
                                            }
                                        }
                                    } else {
                                        val r = if (route == "muse") {
                                            MuseRelayBackup(store).backupNow(
                                                store.exportBackup(), backupPw)
                                        } else {
                                            GithubBackup(
                                                { store.accountId("github") },
                                                { store.accountSecret("github") },
                                                { store.museRelayRepo }
                                            ).backupNow(
                                                store.exportBackup(), backupPw)
                                        }
                                        runOnUiThread {
                                            cloudBusy = false
                                            if (r.ok) store.cloudLastAt =
                                                System.currentTimeMillis()
                                            store.cloudLastStatus = r.text
                                            cloudStatus = r.text
                                            nodeInboxTick++
                                        }
                                    }
                                }
                            }
                            fun startRestoreCheck() {
                                if (cloudBusy) return
                                backupPw = backupPw.trim()
                                when {
                                    store.isRestoring() -> cloudStatus =
                                        "正在恢复备份，等恢复完成后再恢复"
                                    busy -> cloudStatus =
                                        "正忙着，等当前任务办完再恢复"
                                    backupPw.length < 10 -> cloudStatus =
                                        "备份密码至少 10 位，未恢复"
                                    restoreSource == "muse" &&
                                        !MuseRelay.hasPairing(store) -> {
                                        cloudStatus =
                                            "还没连接 Muse：扫码配对一次即可，不用填令牌"
                                        launchPairScan("扫 Muse 连接码")
                                    }
                                    restoreSource == "github" &&
                                        !store.accountConfigured("github") ->
                                        cloudStatus = "GitHub 还没填令牌：" +
                                            "可选 Muse 中转或本地文件；" +
                                            "要用 GitHub 再去设置→账号填一次"
                                    else -> showRestoreConfirm = true
                                }
                            }
                            SectionCard("备份与恢复", "") {
                            val museTick = nodeInboxTick
                            // 备份卡：连接状态与备份/恢复路线选择
                            val backupRoute: @Composable ColumnScope.() -> Unit = {
                            if (MuseRelay.isPaired(store)) {
                                Text("Muse 已连接：备份/恢复一键完成，" +
                                    "加密包经中转队列交给 Muse 保存/回传",
                                    color = SubInk, fontSize = 13.sp)
                            } else if (MuseRelay.hasPairing(store)) {
                                Text("已扫码连接 Muse，还没同步成功：" +
                                    "点立即同步，通了就能一键备份/恢复",
                                    color = SubInk, fontSize = 13.sp)
                                OutlinedButton(onClick = {
                                    if (!cloudBusy) {
                                        cloudBusy = true
                                        cloudStatus = "正在同步 Muse 中转…"
                                        AppExecutors.launch {
                                            val (ok, msg) =
                                                MuseRelay.sync(store)
                                            runOnUiThread {
                                                cloudBusy = false
                                                nodeInboxTick++
                                                cloudStatus = if (ok) {
                                                    "Muse 已连接，可一键备份/恢复"
                                                } else msg
                                            }
                                        }
                                    }
                                }, enabled = !cloudBusy,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth()
                                        .heightIn(min = 44.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("立即同步", color = Accent)
                                }
                            } else {
                                Text("还没连接 Muse：扫码配对一次，之后备份/恢复" +
                                    "一键完成，不用填 GitHub 令牌。" +
                                    "也可以选 GitHub（已填令牌）或本地文件",
                                    color = SubInk, fontSize = 13.sp)
                                Button(onClick = {
                                    launchPairScan("扫 Muse 连接码")
                                }, colors = ButtonDefaults.buttonColors(
                                    containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth()
                                        .heightIn(min = 48.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("扫码连接 Muse", fontSize = 16.sp)
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("备份到", color = Ink, fontSize = 14.sp,
                                    modifier = Modifier.width(52.dp))
                                listOf("muse" to "Muse 中转",
                                    "github" to "GitHub",
                                    "local" to "本地文件")
                                    .forEach { (route, label) ->
                                        Box(
                                            Modifier.weight(1f)
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(
                                                    if (backupTarget == route)
                                                        Accent
                                                    else Color.White
                                                        .copy(alpha = 0.8f))
                                                .clickable {
                                                    backupTarget = route
                                                    store.backupTarget = route
                                                }
                                                .padding(vertical = 7.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(label, fontSize = 13.sp,
                                                color = if (backupTarget == route)
                                                    Color.White else Ink)
                                        }
                                    }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("恢复自", color = Ink, fontSize = 14.sp,
                                    modifier = Modifier.width(52.dp))
                                listOf("muse" to "Muse 中转",
                                    "github" to "GitHub",
                                    "local" to "本地文件")
                                    .forEach { (route, label) ->
                                        Box(
                                            Modifier.weight(1f)
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(
                                                    if (restoreSource == route)
                                                        Accent
                                                    else Color.White
                                                        .copy(alpha = 0.8f))
                                                .clickable {
                                                    restoreSource = route
                                                    store.restoreSource = route
                                                }
                                                .padding(vertical = 7.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(label, fontSize = 13.sp,
                                                color = if (restoreSource == route)
                                                    Color.White else Ink)
                                        }
                                    }
                            }
                            }
                            // 备份卡：密码与执行按钮
                            val backupExecute: @Composable ColumnScope.() -> Unit = {
                            Text(when (backupTarget) {
                                "muse" -> "备份：加密包经 Muse 中转队列保存，覆盖旧备份"
                                "github" -> "备份：加密包存 GitHub 私有仓库" +
                                    "（中转仓库私有就复用，没有自动创建 ap2-backup）"
                                else -> "备份：加密包存到你选的本地文件，自己保管"
                            } + "；" + when (restoreSource) {
                                "muse" -> "恢复：请 Muse 把备份包回传回来"
                                "github" -> "恢复：从 GitHub 私有仓库下载"
                                else -> "恢复：选之前保存的备份文件"
                            }, color = SubInk, fontSize = 12.sp)
                            OutlinedTextField(backupPw, { backupPw = it },
                                label = { Text("备份密码（至少 10 位，记住它）") },
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp))
                            Row(verticalAlignment =
                                Alignment.CenterVertically) {
                                Text("复制密码", color = Accent,
                                    fontSize = 13.sp,
                                    modifier = Modifier.clickable {
                                        if (backupPw.isEmpty()) {
                                            notice = "备份密码还没填"
                                        } else {
                                            copyClip(backupPw,
                                                label = "备份密码",
                                                forceSensitive = true)
                                            notice = "备份密码已复制" +
                                                "（已标记敏感，预览隐藏）；" +
                                                "粘贴保存后记得清剪贴板，" +
                                                "别发给别人"
                                        }
                                    }.padding(vertical = 4.dp,
                                        horizontal = 2.dp))
                                Text("　复制后尽快粘贴到密码管理器，" +
                                    "不要留在剪贴板里",
                                    color = SubInk, fontSize = 12.sp)
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("自动备份", color = Ink, fontSize = 14.sp,
                                    modifier = Modifier.width(64.dp))
                                listOf(0 to "关", 1 to "每天", 7 to "每周", 30 to "每月")
                                    .forEach { (days, label) ->
                                        Box(
                                            Modifier.weight(1f)
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(if (cloudAutoDays == days) Accent
                                                    else Color.White.copy(alpha = 0.8f))
                                                .clickable {
                                                    cloudAutoDays = days
                                                    store.cloudAutoDays = days
                                                }
                                                .padding(vertical = 7.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(label, fontSize = 13.sp,
                                                color = if (cloudAutoDays == days)
                                                    Color.White else Ink)
                                        }
                                    }
                            }
                            if (backupTarget == "local") {
                                Text("本地文件要手动选位置，不能自动备份；" +
                                    "自动备份只对 Muse 中转/GitHub 生效",
                                    color = SubInk, fontSize = 12.sp)
                            }
                            if (cloudStatus.isNotEmpty())
                                Text(cloudStatus, color = SubInk, fontSize = 13.sp)
                            if (backupTarget == "github" ||
                                restoreSource == "github") {
                                OutlinedButton(onClick = {
                                    if (cloudBusy) return@OutlinedButton
                                    if (!store.accountConfigured("github")) {
                                        cloudStatus = "GitHub 还没填令牌：" +
                                            "可选 Muse 中转或本地文件；" +
                                            "要用 GitHub 再去设置→账号填一次"
                                        return@OutlinedButton
                                    }
                                    cloudBusy = true
                                    cloudStatus = "正在验证 GitHub 账号…"
                                    AppExecutors.launch {
                                        val r = GithubBackup(
                                            { store.accountId("github") },
                                            { store.accountSecret("github") },
                                            { store.museRelayRepo }
                                        ).testLogin()
                                        runOnUiThread {
                                            cloudBusy = false
                                            cloudStatus = r.text
                                        }
                                    }
                                }, enabled = !cloudBusy,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth()
                                        .heightIn(min = 44.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("验证备份仓库", color = Accent)
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { startBackup() },
                                    enabled = !cloudBusy,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 48.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 6.dp)) {
                                    Text(if (cloudBusy) "处理中…"
                                        else if (backupTarget == "muse")
                                            "一键备份" else "备份")
                                }
                                OutlinedButton(
                                    onClick = { startRestoreCheck() },
                                    enabled = !cloudBusy,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 48.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 6.dp)) {
                                    Text(if (restoreSource == "muse")
                                        "一键恢复" else "恢复", color = Accent)
                                }
                            }
                            }
                            backupRoute()
                            backupExecute()
                            }
                            }
            }
            // 脚本与包分区
            val settingsScripts: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "scripts") {
                                // 订阅 capabilityTick：注册完/开关变化后本页跟着刷新，
                                // 不停在注册前的空清单（曾整页显示还没有脚本或包）
                                capabilityTick
                                // 进页时注册表还是空的就当场补注册一次再刷新
                                LaunchedEffect(Unit) {
                                    if (PluginRegistry.manifests().isEmpty()) {
                                        runCatching {
                                            BuiltinPlugins.registerAll(
                                                this@MainActivity, 145)
                                        }.onFailure {
                                            notice = "插件注册失败：" +
                                                (it.message ?: "未知错误")
                                        }
                                        capabilityTick++
                                    }
                                }
                                // 脚本与包只在这里管：内置包 + 用户真代码插件
                                val migrationNotice = store.scriptMigrationNotice
                                if (migrationNotice.isNotEmpty()) {
                                    SectionCard("旧插件已转代码",
                                        migrationNotice,
                                        listOf(Color.White.copy(alpha = 0.92f),
                                            Color(0xFFFFF0C9))) {
                                        Text("知道了", color = Accent, fontSize = 14.sp,
                                            modifier = Modifier.clickable {
                                                store.scriptMigrationNotice = ""
                                                capabilityTick++
                                            }.padding(vertical = 6.dp))
                                    }
                                }
                                SectionCard("已装脚本与包",
                                    "",
                                    ) {
                                    val manifests = PluginRegistry.manifests()
                                    val codeById = BuiltinPlugins.codePlugins(store)
                                        .associateBy { it.id }
                                    if (manifests.isEmpty()) {
                                        Text("还没有脚本或包。", color = SubInk, fontSize = 14.sp)
                                    }
                                    manifests.forEach { m ->
                                        val cp = codeById[m.id]
                                        Column(
                                            Modifier.fillMaxWidth()
                                                .clip(RoundedCornerShape(18.dp))
                                                .background(Color.White.copy(alpha = 0.75f))
                                                .border(1.dp, Color.White.copy(alpha = 0.9f),
                                                    RoundedCornerShape(18.dp))
                                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                        ) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Column(Modifier.weight(1f)) {
                                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                                        Text(m.name, color = Ink, fontSize = 15.sp,
                                                            fontWeight = FontWeight.Bold)
                                                        Spacer(Modifier.width(8.dp))
                                                        Box(
                                                            Modifier.clip(RoundedCornerShape(999.dp))
                                                                .background(if (m.essential)
                                                                    Color(0xFFCDEEDD)
                                                                    else Color(0xFFD6EBFF))
                                                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                                        ) {
                                                            Text(if (m.essential) "必要" else "可选",
                                                                color = Ink, fontSize = 11.sp)
                                                        }
                                                    }
                                                    Text(
                                                        (if (m.description.isNotEmpty())
                                                            m.description + " · " else "") +
                                                            "版本 " + m.version + " · 来源 " + m.source,
                                                        color = SubInk, fontSize = 11.sp,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis)
                                                }
                                                if (!m.essential) {
                                                    Text("删除", color = Coral, fontSize = 14.sp,
                                                        modifier = Modifier
                                                            .clickable { pluginToDelete = m }
                                                            .padding(horizontal = 10.dp, vertical = 8.dp))
                                                }
                                                CompactSwitch(
                                                    checked = PluginRegistry.isEnabled(m.id),
                                                    onCheckedChange = { on ->
                                                        PluginRegistry.setEnabled(m.id, on)
                                                        store.setPluginDisabled(m.id, !on)
                                                        CapabilityScanner.invalidate()
                                                        capabilityTick++
                                                    })
                                            }
                                            if (cp != null) {
                                                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                                    Text("查看 / 编辑代码", color = Accent,
                                                        fontSize = 13.sp,
                                                        modifier = Modifier.clickable {
                                                            openScriptEditor(cp)
                                                        }.padding(vertical = 6.dp))
                                                    Text("测试运行", color = Accent,
                                                        fontSize = 13.sp,
                                                        modifier = Modifier.clickable {
                                                            openScriptEditor(cp)
                                                            notice = "在编辑器里点「测试运行」"
                                                        }.padding(vertical = 6.dp))
                                                    Text("导出复制", color = Accent,
                                                        fontSize = 13.sp,
                                                        modifier = Modifier.clickable {
                                                            val sensitive = copyClip(
                                                                CodePluginStore
                                                                    .exportJson(cp),
                                                                label = cp.name)
                                                            notice = "已复制「" + cp.name +
                                                                "」插件包 JSON，可粘贴分享/备份" +
                                                                if (sensitive)
                                                                    "（含敏感内容，已标记敏感）"
                                                                else ""
                                                        }.padding(vertical = 6.dp))
                                                }
                                                Text(CodePluginStore.riskReport(cp).summary,
                                                    color = SubInk, fontSize = 11.sp)
                                            }
                                        }
                                    }
                                    Text("已启用脚本/包工具 " + PluginRegistry.activeTools().size +
                                        " 个，和核心工具一样直接执行。",
                                        color = SubInk, fontSize = 13.sp)
                                }
                                SectionCard("添加代码插件",
                                    "真 JS 代码：exports.run(params, host) 返回结果；" +
                                        "导入不自动运行，保存后默认未启用",
                                    listOf(Color.White.copy(alpha = 0.92f), Color(0xFFCDEEDD))) {
                                    Button(
                                        onClick = {
                                            runCatching {
                                                scriptImportLauncher.launch(
                                                    arrayOf("*/*"))
                                            }.onFailure {
                                                notice = "打不开文件选择器"
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Accent),
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("导入脚本 / 插件包文件") }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = {
                                                runCatching {
                                                    scriptBatchImportLauncher.launch(arrayOf("*/*"))
                                                }.onFailure { notice = "打不开文件选择器" }
                                            },
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("批量导入插件", color = Ink) }
                                        OutlinedButton(
                                            onClick = {
                                                notice = "正在导出全部插件到下载目录…"
                                                AppExecutors.launch {
                                                    val r = PluginFileIo.exportAllToDownloads(
                                                        this@MainActivity,
                                                        BuiltinPlugins.codePlugins(store))
                                                    runOnUiThread { notice = r.text }
                                                }
                                            },
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("导出全部插件", color = Ink) }
                                    }
                                    Text("支持 .js 脚本、.json 代码包、.toolpkg 包" +
                                        "（manifest.json + main.js）；AP1 高级包接口暂不兼容会明说",
                                        color = SubInk, fontSize = 12.sp)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = { openScriptEditor(null) },
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("粘贴代码", color = Ink) }
                                        OutlinedButton(
                                            onClick = {
                                                openScriptEditor(null)
                                                scriptName = "我的脚本"
                                                scriptMatch = "我的脚本"
                                                scriptDesc = "返回当前时间，并处理你说的话"
                                                scriptCode = CodePluginStore.TEMPLATE
                                            },
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("新建脚本模板", color = Ink) }
                                    }
                                    Text("示例模板（真代码，点开可改可测）",
                                        color = SubInk, fontSize = 12.sp)
                                    CodePluginStore.TEMPLATES.forEach { tpl ->
                                        Text("· " + tpl.title + "：" + tpl.description,
                                            color = Accent, fontSize = 13.sp,
                                            modifier = Modifier.clickable {
                                                openScriptEditor(null)
                                                scriptName = tpl.title
                                                scriptMatch = tpl.matchWords.joinToString("，")
                                                scriptDesc = tpl.description
                                                scriptCode = tpl.code
                                            }.padding(vertical = 4.dp))
                                    }
                                }
                            }
            }
            // 设备空间：设备状态卡
            val settingsDeviceStatus: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "device") {
                                // 设备空间独立页：手机连接电脑端传文件，不进设置
                                DeviceCard("设备状态",
                                    listOf(Color(0xFFF4FAFF), Color(0xFFD6EBFF),
                                        Color(0xFFFFE3EC))) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        DeviceSpaceIcon(56.dp)
                                        Spacer(Modifier.width(14.dp))
                                        Column(Modifier.weight(1f),
                                            verticalArrangement =
                                                Arrangement.spacedBy(6.dp)) {
                                            Text(
                                                if (pcStatus.contains("已连通电脑端")) "电脑端已连通"
                                                else "未连接 · 待电脑端开启",
                                                color = Ink, fontSize = 16.sp,
                                                fontWeight = FontWeight.Bold)
                                            val routeTick = nodeInboxTick
                                            DeviceStatusLine(
                                                "电脑局域网：" +
                                                    if (pcAddress.isBlank())
                                                        "未填地址"
                                                    else pcAddress,
                                                pcAddress.isNotBlank())
                                            DeviceStatusLine(
                                                "电脑远程：" + when {
                                                    !PcRelay.isPaired(store) ->
                                                        "未配对"
                                                    System.currentTimeMillis() -
                                                        store.pcRemoteOnlineAt <
                                                        90_000 ->
                                                        "在线"
                                                    store.pcRelayLastSync > 0 ->
                                                        "已配对，电脑未在线"
                                                    else -> "已配对，待同步"
                                                } + " · 当前路线：" + when (
                                                    store.pcRoute) {
                                                    "lan" -> "局域网直连"
                                                    "p2p" -> "点对点直连"
                                                    "cloud" -> "云端中转"
                                                    else -> "未连接"
                                                } + if (store
                                                        .pcRouteLatencyMs >= 0)
                                                    " " + store
                                                        .pcRouteLatencyMs +
                                                        "ms" else "",
                                                PcRelay.isPaired(store) &&
                                                    System.currentTimeMillis() -
                                                        store.pcRemoteOnlineAt <
                                                        90_000)
                                            // Muse 状态单独显示，与电脑连接互不影响
                                            val museTick = nodeInboxTick
                                            DeviceStatusLine(
                                                "Muse：" + when {
                                                    MuseRelay.isPaired(store) ->
                                                        "已连接 · 自动同步中"
                                                    MuseRelay.hasPairing(store) ->
                                                        "已扫码，待同步"
                                                    else -> "未连接 · 扫码配对"
                                                },
                                                MuseRelay.isPaired(store))
                                        }
                                        Box(
                                            Modifier.clip(RoundedCornerShape(999.dp))
                                                .background(if (pcStatus.contains("已连通电脑端"))
                                                    Color(0xFFCDEEDD) else Color(0xFFFFE9B8))
                                                .padding(horizontal = 10.dp, vertical = 4.dp)
                                        ) {
                                            Row(verticalAlignment =
                                                Alignment.CenterVertically) {
                                                Box(Modifier.size(8.dp)
                                                    .clip(CircleShape)
                                                    .background(
                                                        if (pcStatus.contains(
                                                                "已连通电脑端"))
                                                            Color(0xFF58C98B)
                                                        else BusyAmber)
                                                    .border(1.5.dp,
                                                        Color.White,
                                                        CircleShape))
                                                Spacer(Modifier.width(6.dp))
                                                Text(if (pcStatus.contains("已连通电脑端")) "已连接" else "未连接",
                                                    color = Ink, fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 1)
                                            }
                                        }
                                    }
                                }
                            }
            }
            // 设备空间：连接电脑端卡
            val settingsDevicePc: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "device") {
                                DeviceCard("连接电脑端",
                                    listOf(Color(0xFFF4FAFF), Color(0xFFE3F0FF),
                                        Color(0xFFCDEEDD))) {
                                    // 连接电脑端卡：模式选择与局域网直连
                                    val devicePcMode: @Composable ColumnScope.() -> Unit = {
                                    Row(horizontalArrangement =
                                        Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(Color(0xFFE3F0FF))
                                            .padding(4.dp)) {
                                        listOf("lan" to "局域网直连",
                                            "remote" to "云端远程")
                                            .forEach { (mode, label) ->
                                                if (pcLinkMode == mode) {
                                                    Button(onClick = {},
                                                        colors = ButtonDefaults
                                                            .buttonColors(
                                                                containerColor =
                                                                    Accent),
                                                        shape =
                                                            RoundedCornerShape(
                                                                999.dp),
                                                        modifier = Modifier
                                                            .weight(1f)
                                                            .heightIn(min = 44.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                                        Text(label)
                                                    }
                                                } else {
                                                    OutlinedButton(onClick = {
                                                        pcLinkMode = mode
                                                        store.pcLinkMode = mode
                                                    }, shape =
                                                        RoundedCornerShape(
                                                            999.dp),
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .heightIn(min = 44.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                                        Text(label,
                                                            color = Accent)
                                                    }
                                                }
                                            }
                                    }
                                    if (pcLinkMode == "lan") {
                                    Button(
                                        onClick = {
                                            launchPairScan("扫电脑端二维码")
                                        },
                                        enabled = !pcBusy,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Accent),
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("扫码连接电脑") }
                                    Text("或手填（兜底）", color = SubInk, fontSize = 13.sp)
                                    OutlinedTextField(pcAddress, { pcAddress = it; pcStatus = "" },
                                        label = { Text("电脑端地址，如 192.168.1.10:8765") },
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(999.dp))
                                    OutlinedTextField(pcPairCode,
                                        { pcPairCode = it; store.pcPairCode = it },
                                        label = { Text("连接码（电脑端显示的码，可空）") },
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(999.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            onClick = {
                                                testPcConnection(pcAddress, pcPairCode)
                                            },
                                            enabled = !pcBusy,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = Accent),
                                            shape = RoundedCornerShape(999.dp),
                                            modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text(if (pcBusy) "连接中…" else "连接 / 测试") }
                                        OutlinedButton(
                                            onClick = {
                                                if (pcAddress.isBlank()) {
                                                    pcStatus = "先填电脑端地址并测连通，再传文件"
                                                } else {
                                                    store.pcAddress = pcAddress.trim()
                                                    runCatching {
                                                        pcFileLauncher.launch(arrayOf("*/*"))
                                                    }.onFailure {
                                                        pcStatus = "打不开文件选择器"
                                                    }
                                                }
                                            },
                                            shape = RoundedCornerShape(999.dp),
                                            modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("传文件到电脑端", color = Accent) }
                                    }

                                    }
                                    }
                                    // 连接电脑端卡：云端远程状态与扫码
                                    val devicePcRemoteStatus: @Composable ColumnScope.() -> Unit = {
                                    if (pcLinkMode == "remote") {
                                        Text("远程状态：" + when {
                                            !store.accountConfigured(
                                                "github") ->
                                                "电脑云端远程需已填 GitHub 令牌兜底，或用局域网直连"
                                            !PcRelay.isPaired(store) ->
                                                "未配对"
                                            System.currentTimeMillis() -
                                                store.pcRemoteOnlineAt <
                                                90_000 -> "电脑在线"
                                            else -> "已配对，电脑未在线（确认电脑开着、程序在运行）"
                                        }, color = SubInk, fontSize = 13.sp)
                                        Row(horizontalArrangement =
                                            Arrangement.spacedBy(6.dp),
                                            modifier = Modifier.fillMaxWidth()
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(Color(0xFFE3F0FF))
                                                .padding(4.dp)) {
                                            Button(onClick = {
                                                showPcQr = !showPcQr
                                            }, colors = ButtonDefaults
                                                .buttonColors(
                                                    containerColor = Accent),
                                                shape = RoundedCornerShape(
                                                    16.dp),
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                                Text("连接电脑")
                                            }
                                            OutlinedButton(onClick = {
                                                launchPairScan("扫电脑端配对码")
                                            }, shape = RoundedCornerShape(
                                                16.dp),
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                                Text("扫码配对", color = Accent)
                                            }
                                        }
                                    }
                                    }
                                    // 连接电脑端卡：云端远程配对码与同步
                                    val devicePcRemoteSync: @Composable ColumnScope.() -> Unit = {
                                    if (pcLinkMode == "remote") {
                                        if (showPcQr) {
                                            val payload = JSONObject()
                                                .put("app", "AP2")
                                                .put("kind", "pc-relay")
                                                .put("provider", "github")
                                                .put("repo", museRelayRepo)
                                                .put("secret", PcRelay
                                                    .ensureSecret(store))
                                                .toString()
                                            val qr = remember(payload) {
                                                pairQrBitmap(payload) }
                                            if (qr != null) {
                                                Image(qr.asImageBitmap(),
                                                    contentDescription =
                                                        "电脑配对二维码",
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .height(260.dp))
                                            }
                                            Text("粘贴到电脑端，或扫电脑端二维码",
                                                color = SubInk,
                                                fontSize = 13.sp)
                                            OutlinedButton(onClick = {
                                                copyClip(payload,
                                                    forceSensitive = true)
                                                notice =
                                                    "已复制电脑配对信息（已标记敏感），" +
                                                        "粘贴到电脑端一次即可，用完清剪贴板"
                                            }, shape = RoundedCornerShape(
                                                16.dp),
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                                Text("复制配对",
                                                    color = Accent)
                                            }
                                        }
                                        OutlinedButton(onClick = {
                                            if (!pcRemoteBusy) {
                                                pcRemoteBusy = true
                                                AppExecutors.launch {
                                                    val (ok, msg) =
                                                        PcRelay.sync(store)
                                                    runOnUiThread {
                                                        pcRemoteBusy = false
                                                        nodeInboxTick++
                                                        pcStatus = msg
                                                    }
                                                }
                                            }
                                        }, shape = RoundedCornerShape(999.dp),
                                            modifier = Modifier.fillMaxWidth()
                                                .heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                            Text("立即同步", color = Accent)
                                        }
                                    }
                                    }
                                    Button(onClick = { openPeerChat("pc") },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Accent),
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier.fillMaxWidth()
                                            .heightIn(min = 48.dp),
                                        contentPadding = PaddingValues(
                                            horizontal = 8.dp, vertical = 6.dp)) {
                                        Text("打开电脑对话 ›", fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold)
                                    }
                                    // 电脑快捷键：按电脑端 capabilities 显示，
                                    // 没声明支持的不出现；直接执行
                                    val pcCapsTick = nodeInboxTick
                                    val pcCaps = store.pcCapabilities
                                        .split(",").map { it.trim() }
                                        .filter { it.isNotEmpty() }.toSet()
                                    val pcCanSend = !pcRemoteBusy &&
                                        (PcRelay.isPaired(store) ||
                                            store.pcAddress.isNotBlank())
                                    fun pcShortcutClick(b: PcShortcut) {
                                        // 锁屏/睡眠/关机/重启也直接发，不确认
                                        sendPcCommand(b.kind, b.text, true)
                                    }
                                    Row(verticalAlignment =
                                        Alignment.CenterVertically,
                                        modifier = Modifier.fillMaxWidth()) {
                                        Text("电脑快捷键" +
                                            if (store.pcRemoteVersion
                                                    .isNotBlank())
                                                " · 电脑端 v" +
                                                    store.pcRemoteVersion
                                            else "",
                                            color = Ink, fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.weight(1f))
                                        Text(if (pcRemoteBusy) "等待…" else
                                            "刷新能力", color = Accent,
                                            fontSize = 13.sp,
                                            modifier = Modifier.clickable(
                                                enabled = pcCanSend) {
                                                sendPcCommand(
                                                    "capabilities", "",
                                                    false)
                                            }.padding(horizontal = 8.dp,
                                                vertical = 6.dp))
                                    }
                                    if (!PcRelay.isPaired(store) &&
                                        store.pcAddress.isBlank()) {
                                        Text("先连接电脑，再用快捷键",
                                            color = SubInk, fontSize = 13.sp)
                                    } else if (pcCaps.isEmpty()) {
                                        Text("还没拿到电脑能力，点刷新能力",
                                            color = SubInk, fontSize = 13.sp)
                                    } else {
                                        listOf(
                                            listOf(
                                                PcShortcut("状态", "status",
                                                    "status"),
                                                PcShortcut("文件", "list",
                                                    "list"),
                                                PcShortcut("截屏",
                                                    "screenshot",
                                                    "screenshot"),
                                                PcShortcut("剪贴板",
                                                    "clipboard-get",
                                                    "clipboard-get"),
                                                PcShortcut("进程",
                                                    "processes",
                                                    "processes")),
                                            listOf(
                                                PcShortcut("音量-", "volume",
                                                    "volume", "down"),
                                                PcShortcut("音量+", "volume",
                                                    "volume", "up"),
                                                PcShortcut("静音", "volume",
                                                    "volume", "mute"),
                                                PcShortcut("取消静音",
                                                    "volume", "volume",
                                                    "unmute")),
                                            listOf(
                                                PcShortcut("上一首", "media",
                                                    "media", "prev"),
                                                PcShortcut("播放/暂停",
                                                    "media", "media",
                                                    "play-pause"),
                                                PcShortcut("下一首", "media",
                                                    "media", "next"),
                                                PcShortcut("停止", "media",
                                                    "media", "stop")),
                                            listOf(
                                                PcShortcut("磁盘", "disk",
                                                    "disk"),
                                                PcShortcut("电池", "battery",
                                                    "battery"),
                                                PcShortcut("网络", "network",
                                                    "network"),
                                                PcShortcut("开机时长",
                                                    "uptime", "uptime"),
                                                PcShortcut("窗口",
                                                    "window-list",
                                                    "window-list")),
                                            listOf(
                                                PcShortcut("系统信息",
                                                    "sysinfo", "sysinfo"),
                                                PcShortcut("WiFi", "wifi",
                                                    "wifi"),
                                                PcShortcut("亮度",
                                                    "brightness",
                                                    "brightness"),
                                                PcShortcut("最近文件",
                                                    "recent-files",
                                                    "recent-files"),
                                                PcShortcut("服务",
                                                    "services",
                                                    "services")),
                                            listOf(
                                                PcShortcut("锁屏", "lock",
                                                    "lock"),
                                                PcShortcut("睡眠", "sleep",
                                                    "sleep"),
                                                PcShortcut("关机", "shutdown",
                                                    "shutdown"),
                                                PcShortcut("重启", "restart",
                                                    "restart"),
                                                PcShortcut("取消关机",
                                                    "shutdown-cancel",
                                                    "shutdown-cancel"))
                                        ).forEach { row ->
                                            val shown = row.filter {
                                                it.cap in pcCaps }
                                            if (shown.isNotEmpty()) {
                                                PcShortcutRow(shown,
                                                    pcCanSend) { b ->
                                                    pcShortcutClick(b)
                                                }
                                            }
                                        }
                                        if ("notify" in pcCaps) {
                                            Row(horizontalArrangement =
                                                Arrangement.spacedBy(8.dp),
                                                verticalAlignment =
                                                    Alignment.CenterVertically,
                                                modifier = Modifier
                                                    .fillMaxWidth()) {
                                                OutlinedTextField(
                                                    pcNotifyText,
                                                    { pcNotifyText = it },
                                                    label = {
                                                        Text("发到电脑的通知")
                                                    },
                                                    singleLine = true,
                                                    modifier = Modifier
                                                        .weight(1f),
                                                    shape = RoundedCornerShape(
                                                        999.dp))
                                                Button(onClick = {
                                                    val t = pcNotifyText
                                                        .trim()
                                                    if (t.isEmpty()) {
                                                        pcStatus =
                                                            "先写通知内容"
                                                    } else {
                                                        sendPcCommand(
                                                            "notify", t,
                                                            false)
                                                    }
                                                }, enabled = pcCanSend,
                                                    colors = ButtonDefaults
                                                        .buttonColors(
                                                            containerColor =
                                                                Accent),
                                                    shape = RoundedCornerShape(
                                                        999.dp),
                                                    modifier = Modifier
                                                        .heightIn(min = 44.dp),
                                                    contentPadding =
                                                        PaddingValues(
                                                            horizontal = 14.dp,
                                                            vertical = 6.dp)) {
                                                    Text("发通知")
                                                }
                                            }
                                        }
                                    }
                                    if (pcStatus.isNotEmpty())
                                        Text(pcStatus, color = SubInk,
                                            fontSize = 13.sp)
                                    devicePcMode()
                                    devicePcRemoteStatus()
                                    devicePcRemoteSync()
                                }
                            }
            }
            // 设备空间：Muse 接入卡
            val settingsDeviceMuse: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "device") {
                                DeviceCard("Muse 接入",
                                    listOf(Color(0xFFFFF7FB), Color(0xFFFFE3EC),
                                        Color(0xFFD6EBFF))) {
                                    // Muse 接入卡：模式选择
                                    val museModeRow: @Composable ColumnScope.() -> Unit = {
                                    Row(horizontalArrangement =
                                        Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(Color(0xFFE3F0FF))
                                            .padding(4.dp)) {
                                        listOf("cloud" to "云端中转",
                                            "lan" to "局域网直连")
                                            .forEach { (mode, label) ->
                                                if (museLinkMode == mode) {
                                                    Button(onClick = {},
                                                        colors = ButtonDefaults
                                                            .buttonColors(
                                                                containerColor =
                                                                    Accent),
                                                        shape =
                                                            RoundedCornerShape(
                                                                999.dp),
                                                        modifier = Modifier
                                                            .weight(1f)
                                                            .heightIn(min = 44.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                                        Text(label)
                                                    }
                                                } else {
                                                    OutlinedButton(onClick = {
                                                        museLinkMode = mode
                                                        store.museLinkMode = mode
                                                    }, shape =
                                                        RoundedCornerShape(
                                                            999.dp),
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .heightIn(min = 44.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                                        Text(label,
                                                            color = Accent)
                                                    }
                                                }
                                            }
                                    }
                                    }
                                    // Muse 接入卡：云端中转
                                    val museCloud: @Composable ColumnScope.() -> Unit = {
                                    if (museLinkMode == "cloud") {
                                        // 扫码配对一次完成：连接码带齐中转信息，
                                        // 不填令牌；已填令牌保留作 GitHub 兜底
                                        val museCardTick = nodeInboxTick
                                        Text(when {
                                            MuseRelay.isPaired(store) ->
                                                "Muse 已连接 · 自动同步中，备份/恢复一键完成"
                                            MuseRelay.hasPairing(store) ->
                                                "已扫码连接，点立即同步确认"
                                            else ->
                                                "扫 Muse 给的连接码一次即可，不用填任何东西"
                                        }, color = SubInk, fontSize = 13.sp)
                                        Button(onClick = {
                                            launchPairScan("扫 Muse 连接码")
                                        }, colors = ButtonDefaults.buttonColors(
                                            containerColor = Accent),
                                            shape = RoundedCornerShape(999.dp),
                                            modifier = Modifier.fillMaxWidth()
                                                .heightIn(min = 44.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 8.dp, vertical = 6.dp)) {
                                            Text(if (MuseRelay.hasPairing(store))
                                                "重新扫码连接 Muse"
                                                else "扫码连接 Muse", fontSize = 16.sp)
                                        }
                                        Row(horizontalArrangement =
                                            Arrangement.spacedBy(6.dp),
                                            modifier = Modifier.fillMaxWidth()
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(Color(0xFFE3F0FF))
                                                .padding(4.dp)) {
                                            OutlinedButton(onClick = {
                                                showPairQr = !showPairQr
                                            }, shape = RoundedCornerShape(999.dp),
                                                modifier = Modifier.weight(1f)
                                                    .heightIn(min = 48.dp),
                                                contentPadding = PaddingValues(
                                                    horizontal = 8.dp,
                                                    vertical = 6.dp)) {
                                                Text("我的配对码", color = Accent)
                                            }
                                            Button(onClick = {
                                                if (!MuseRelay.hasPairing(store)) {
                                                    notice =
                                                        "先扫码连接 Muse，再同步"
                                                } else if (!museRelayBusy) {
                                                    museRelayBusy = true
                                                    AppExecutors.launch {
                                                        val (ok, msg) =
                                                            MuseRelay.sync(store)
                                                        runOnUiThread {
                                                            museRelayBusy = false
                                                            nodeInboxTick++
                                                            notice = msg
                                                        }
                                                    }
                                                }
                                            }, colors = ButtonDefaults
                                                .buttonColors(
                                                    containerColor = Accent),
                                                shape = RoundedCornerShape(999.dp),
                                                modifier = Modifier.weight(1f)
                                                    .heightIn(min = 48.dp),
                                                contentPadding = PaddingValues(
                                                    horizontal = 8.dp,
                                                    vertical = 6.dp)) {
                                                Text(if (museRelayBusy)
                                                    "同步中…" else "立即同步")
                                            }
                                        }
                                        if (showPairQr) {
                                            if (store.accountConfigured("github")) {
                                                // 已填令牌兜底：截图给 Muse，
                                                // Muse 用你的私有仓库中转
                                                val payload = JSONObject()
                                                    .put("app", "AP2")
                                                    .put("kind", "muse-relay")
                                                    .put("repo", museRelayRepo)
                                                    .put("secret", MuseRelay
                                                        .ensureSecret(store))
                                                    .toString()
                                                val qr = remember(payload) {
                                                    pairQrBitmap(payload) }
                                                if (qr != null) {
                                                    Image(qr.asImageBitmap(),
                                                        contentDescription =
                                                            "Muse 配对二维码",
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .height(260.dp))
                                                }
                                                Text("已填令牌兜底：截图发给 Muse 配对",
                                                    color = SubInk,
                                                    fontSize = 13.sp)
                                            } else {
                                                Text("不用在这里填任何东西：" +
                                                    "让 Muse 发连接码，扫一次就连好",
                                                    color = SubInk,
                                                    fontSize = 13.sp)
                                            }
                                        }
                                        if (store.accountConfigured("github") ||
                                            museRelayRepo.isNotBlank()) {
                                            OutlinedTextField(museRelayRepo,
                                                { museRelayRepo = it
                                                  store.museRelayRepo = it },
                                                label = { Text(
                                                    "GitHub 中转仓库（已填令牌兜底，可空）") },
                                                modifier = Modifier.fillMaxWidth(),
                                                shape = RoundedCornerShape(999.dp))
                                        }
                                    }
                                    }
                                    // Muse 接入卡：局域网与发任务
                                    val museLanTask: @Composable ColumnScope.() -> Unit = {
                                    if (museLinkMode != "cloud") {
                                    Row(verticalAlignment =
                                        Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(if (nodeServerOn)
                                                "节点服务已开启" else "节点服务已关闭",
                                                color = Ink, fontSize = 15.sp,
                                                fontWeight = FontWeight.Bold)
                                            Text(
                                                if (nodeServerOn)
                                                    NodeServer.lanAddresses()
                                                        .joinToString("、")
                                                        .ifEmpty { "没找到局域网地址" } +
                                                        " · 配对码 " +
                                                        store.pcPairCode
                                                else "开启后显示局域网地址和配对码",
                                                color = SubInk, fontSize = 13.sp)
                                        }
                                        CompactSwitch(checked = nodeServerOn,
                                            onCheckedChange = { on ->
                                                if (on) {
                                                    notice = NodeService.start(
                                                        this@MainActivity)
                                                    nodeServerOn =
                                                        NodeServer.running
                                                    pcPairCode = store.pcPairCode
                                                } else {
                                                    NodeService.stop(
                                                        this@MainActivity)
                                                    nodeServerOn = false
                                                    notice = "节点服务已关闭"
                                                }
                                            })
                                    }
                                    if (nodeServerOn) {
                                        OutlinedButton(onClick = {
                                            val text = "Aperio 节点地址：" +
                                                NodeServer.lanAddresses()
                                                    .joinToString("、") +
                                                " 配对码：" + store.pcPairCode +
                                                " 接口：GET /status，POST /task {text}，POST /result {id,ok,text}，POST /upload?filename=，鉴权走 LanAuth HMAC 签名头（配对码派生密钥、时间窗防重放，配对码原文不要发明文头）"
                                            copyClip(text,
                                                forceSensitive = true)
                                            notice = "已复制地址和配对码" +
                                                "（已标记敏感），发给 Muse 即可连接，" +
                                                "用完清剪贴板"
                                        }, shape = RoundedCornerShape(999.dp),
                                            modifier = Modifier.fillMaxWidth()
                                                .heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                            Text("复制给 Muse 的连接信息",
                                                color = Accent)
                                        }
                                    }
                                        val nodeAddr =
                                            NodeServer.lanAddresses().firstOrNull()
                                        if (nodeAddr != null) {
                                            val payload = JSONObject().put("app", "AP2")
                                                .put("kind", "node").put("address", nodeAddr)
                                                .put("code", store.pcPairCode).toString()
                                            val qr = remember(payload) { pairQrBitmap(payload) }
                                            if (qr != null) {
                                                Image(qr.asImageBitmap(), contentDescription = "节点配对二维码",
                                                    modifier = Modifier.fillMaxWidth().height(220.dp))
                                            }
                                        }
                                    }
                                    }
                                    // Muse 接入卡：任务队列结果
                                    val museInbox: @Composable ColumnScope.() -> Unit = {
                                    val inbox = remember(nodeInboxTick) {
                                        store.loadNodeInbox()
                                    }
                                    if (inbox.length() == 0) {
                                        Text("任务队列是空的",
                                            color = SubInk, fontSize = 13.sp)
                                    }
                                    for (i in inbox.length() - 1 downTo 0) {
                                        val t = inbox.optJSONObject(i)
                                            ?: continue
                                        Column(
                                            Modifier.fillMaxWidth()
                                                .clip(RoundedCornerShape(16.dp))
                                                .background(Color.White
                                                    .copy(alpha = 0.75f))
                                                .padding(12.dp)
                                        ) {
                                            Text(t.optString("status") + " · " +
                                                t.optString("type"),
                                                color = SubInk, fontSize = 12.sp)
                                            Text(t.optString("text"),
                                                color = Ink, fontSize = 14.sp)
                                            if (t.optString("result")
                                                    .isNotEmpty()) {
                                                Text("回传：" +
                                                    t.optString("result"),
                                                    color = Ink, fontSize = 14.sp)
                                            }
                                            Row(horizontalArrangement =
                                                Arrangement.spacedBy(8.dp)) {
                                                if (t.optString("type") == "cmd" &&
                                                    t.optString("status") ==
                                                    "待处理") {
                                                    Text("确认执行",
                                                        color = Accent,
                                                        fontSize = 13.sp,
                                                        modifier = Modifier
                                                            .clickable {
                                                                val cmd =
                                                                    t.optString(
                                                                        "text")
                                                                AppExecutors.launch {
                                                                    val (ok, out) =
                                                                        ChannelPolicy
                                                                            .runShellAuto(
                                                                                this@MainActivity,
                                                                                cmd)
                                                                    MuseRelay
                                                                        .locked {
                                                                    val arr = store
                                                                        .loadNodeInbox()
                                                                    for (j in 0 until
                                                                        arr.length()) {
                                                                        val item = arr
                                                                            .optJSONObject(j)
                                                                            ?: continue
                                                                        if (item.optString(
                                                                                "id") ==
                                                                            t.optString(
                                                                                "id")) {
                                                                            item.put(
                                                                                "result",
                                                                                out)
                                                                            item.put(
                                                                                "status",
                                                                                if (ok)
                                                                                    "已执行"
                                                                                else
                                                                                    "执行失败")
                                                                        }
                                                                    }
                                                                    store
                                                                        .saveNodeInbox(
                                                                            arr)
                                                                    }
                                                                    runOnUiThread {
                                                                        nodeInboxTick++
                                                                    }
                                                                }
                                                            }.padding(6.dp))
                                                }
                                                Text("删除", color = Coral,
                                                    fontSize = 13.sp,
                                                    modifier = Modifier.clickable {
                                                        // 等锁可能要等同步传完，
                                                        // 放后台线程免得卡界面
                                                        AppExecutors.launch {
                                                        MuseRelay.locked {
                                                        val arr = store
                                                            .loadNodeInbox()
                                                        val kept = JSONArray()
                                                        for (j in 0 until
                                                            arr.length()) {
                                                            val item = arr
                                                                .optJSONObject(j)
                                                                ?: continue
                                                            if (item.optString(
                                                                    "id") !=
                                                                t.optString("id")) {
                                                                kept.put(item)
                                                            }
                                                        }
                                                        store.saveNodeInbox(kept)
                                                        }
                                                        runOnUiThread {
                                                            nodeInboxTick++
                                                        }
                                                        }
                                                    }.padding(6.dp))
                                            }
                                        }
                                    }
                                    }
                                    // 设备空间 Muse 入口改走 Muse 网页浏览器
                                    // （独立登录状态，登一次记住）；中转配对/
                                    // 同步/局域网/任务队列保持不变
                                    Button(onClick = {
                                        runCatching {
                                            startActivity(
                                                android.content.Intent(
                                                    this@MainActivity,
                                                    MuseBrowserActivity::class.java))
                                        }.onFailure {
                                            notice = "Muse 网页打不开"
                                        }
                                    },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Accent),
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier.fillMaxWidth()
                                            .heightIn(min = 48.dp),
                                        contentPadding = PaddingValues(
                                            horizontal = 8.dp, vertical = 6.dp)) {
                                        Text("打开 Muse 网页 ›", fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold)
                                    }
                                    museModeRow()
                                    museCloud()
                                    museLanTask()
                                    museInbox()
                                }
                            }
            }
            settingsTerminal()
            settingsPermissions()
            settingsAbout()
            settingsAccount()
            settingsBackup()
            settingsScripts()
            settingsDeviceStatus()
            settingsDeviceLink(s)
            settingsDevicePc()
            settingsDeviceMuse()
        }
    }

    // 弹窗按类型拆小函数：每个弹窗独立方法，顺序与原 if/let 顺序一致。
    @OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
    @Composable
    private fun dialogContent(s: AppState) {
        with(s) {
            // 新建窗口选聊天/工作
            val dialogZoneChooser: @Composable () -> Unit = {
            if (showZoneChooser) {
                Dialog(onDismissRequest = { showZoneChooser = false }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 420.dp)) {
                        Column(Modifier.padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("新建窗口", color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Box(
                                    Modifier.weight(1f).clip(RoundedCornerShape(18.dp))
                                        .background(Brush.horizontalGradient(
                                            listOf(AccentLight, Accent)))
                                        .clickable { newChatPage() }
                                        .padding(vertical = 14.dp),
                                    contentAlignment = Alignment.Center
                                ) { Text("聊天", color = Color.White, fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold) }
                                Box(
                                    Modifier.weight(1f).clip(RoundedCornerShape(18.dp))
                                        .background(Color(0xFFCDEEDD))
                                        .clickable {
                                            showZoneChooser = false
                                            newWorkPage()
                                        }.padding(vertical = 14.dp),
                                    contentAlignment = Alignment.Center
                                ) { Text("工作", color = Ink, fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold) }
                            }
                            Text("取消", color = SubInk, fontSize = 14.sp,
                                modifier = Modifier.align(Alignment.CenterHorizontally)
                                    .clickable { showZoneChooser = false }
                                    .padding(6.dp))
                        }
                    }
                }
            }
            }
            // 对话页长按菜单
            val dialogChatPageMenu: @Composable () -> Unit = {
            // 对话页长按菜单：重命名/删除
            chatPageMenu?.let { page ->
                Dialog(onDismissRequest = { chatPageMenu = null }) {
                    Surface(shape = RoundedCornerShape(28.dp),
                        color = Color.White,
                        modifier = Modifier.widthIn(max = 420.dp)) {
                        Column(Modifier.padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(page.displayTitle(), color = Ink,
                                fontSize = 17.sp, fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                            Text(page.firstLine().ifBlank { "还没有内容" },
                                color = SubInk, fontSize = 13.sp, maxLines = 2)
                            OutlinedButton(
                                onClick = {
                                    chatRenameText = page.displayTitle()
                                    chatRenameTarget = page
                                    chatPageMenu = null
                                },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth()
                                    .heightIn(min = 48.dp)
                            , contentPadding = PaddingValues(
                                horizontal = 8.dp, vertical = 6.dp)) {
                                Text("重命名", color = Ink)
                            }
                            Row(horizontalArrangement =
                                Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        chatPageMenu = null
                                        exportChatPage(page, true)
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 48.dp)
                                , contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("导出 Markdown", color = Ink,
                                        maxLines = 1)
                                }
                                OutlinedButton(
                                    onClick = {
                                        chatPageMenu = null
                                        exportChatPage(page, false)
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 48.dp)
                                , contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("导出 TXT", color = Ink,
                                        maxLines = 1)
                                }
                            }
                            Text("整段导出到下载目录，含每条时刻（有记录的）",
                                color = SubInk, fontSize = 12.sp)
                            OutlinedButton(
                                onClick = {
                                    chatDeleteTarget = page
                                    chatPageMenu = null
                                },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth()
                                    .heightIn(min = 48.dp)
                            , contentPadding = PaddingValues(
                                horizontal = 8.dp, vertical = 6.dp)) {
                                Text("删除这页对话", color = Coral)
                            }
                            Text("取消", color = SubInk, fontSize = 14.sp,
                                modifier = Modifier
                                    .align(Alignment.CenterHorizontally)
                                    .clickable { chatPageMenu = null }
                                    .padding(6.dp))
                        }
                    }
                }
            }
            }
            // 对话重命名
            val dialogChatRename: @Composable () -> Unit = {
            chatRenameTarget?.let { page ->
                Dialog(onDismissRequest = { chatRenameTarget = null }) {
                    Surface(shape = RoundedCornerShape(28.dp),
                        color = Color.White,
                        modifier = Modifier.widthIn(max = 420.dp)) {
                        Column(Modifier.padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("重命名对话", color = Ink, fontSize = 17.sp,
                                fontWeight = FontWeight.Bold)
                            OutlinedTextField(
                                chatRenameText, { chatRenameText = it },
                                label = { Text("标题") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth())
                            Row(horizontalArrangement =
                                Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { chatRenameTarget = null },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 48.dp)
                                , contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("取消", color = Ink)
                                }
                                Button(
                                    onClick = {
                                        if (chatRenameText.isBlank()) {
                                            notice = "标题不能为空"
                                            return@Button
                                        }
                                        chatPages = store.renameChatPage(
                                            page.id, chatRenameText)
                                        chatRenameTarget = null
                                        notice = "已重命名"
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 48.dp)
                                , contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("保存")
                                }
                            }
                        }
                    }
                }
            }
            }
            // 对话删除确认
            val dialogChatDelete: @Composable () -> Unit = {
            chatDeleteTarget?.let { page ->
                Dialog(onDismissRequest = { chatDeleteTarget = null }) {
                    Surface(shape = RoundedCornerShape(28.dp),
                        color = Color.White,
                        modifier = Modifier.widthIn(max = 420.dp)) {
                        Column(Modifier.padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("删除「" + page.displayTitle() + "」？",
                                color = Ink, fontSize = 17.sp,
                                fontWeight = FontWeight.Bold)
                            Text("这页对话的记录一起删，删了找不回。" +
                                if (page.id == currentChatId)
                                    "删的是当前页，会切到最近的另一页。"
                                else "",
                                color = SubInk, fontSize = 14.sp)
                            Row(horizontalArrangement =
                                Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { chatDeleteTarget = null },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 48.dp)
                                , contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("取消", color = Ink)
                                }
                                Button(
                                    onClick = { deleteChatPage(page) },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Coral),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 48.dp)
                                , contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("删除")
                                }
                            }
                        }
                    }
                }
            }
            }
            // 工作列表
            val dialogWorkList: @Composable () -> Unit = {
            // 工作列表：聊天页小胶囊点开，选已有工作页或新建
            if (showWorkList) {
                Dialog(onDismissRequest = { showWorkList = false }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 520.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("工作", color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            if (workPages.isEmpty()) {
                                Text("还没有工作页", color = SubInk, fontSize = 14.sp)
                            } else {
                                workPages.forEach { page ->
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(Color(0xFFEAF3FF))
                                            .clickable {
                                                zone = "work"; openWorkId = page.id
                                                showSettings = false
                                                showWorkList = false
                                            }.padding(horizontal = 14.dp,
                                                vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(page.title, color = Ink,
                                                fontSize = 15.sp, maxLines = 1,
                                                fontWeight = FontWeight.Bold)
                                            Text(page.createdAtText(), color = SubInk,
                                                fontSize = 12.sp, maxLines = 1)
                                        }
                                        Text("›", color = SubInk, fontSize = 20.sp)
                                    }
                                }
                            }
                            Button(
                                onClick = { showWorkList = false; newWorkPage() },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Accent),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("＋ 新建工作", fontSize = 16.sp) }
                            Text("取消", color = SubInk, fontSize = 14.sp,
                                modifier = Modifier.align(Alignment.CenterHorizontally)
                                    .clickable { showWorkList = false }
                                    .padding(6.dp))
                        }
                    }
                }
            }
            // 玻璃 Aperio 已搬到顶部中间胶囊（模型配置），底部不再悬浮重复
            }
            // 添加/编辑快捷
            val dialogShortcutAdd: @Composable () -> Unit = {
            // 快捷模块添加/编辑：应用只选已接入的，脚本选已启用工具，命令填一句话
            if (showShortcutAdd) {
                Dialog(onDismissRequest = { showShortcutAdd = false }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // 快捷弹窗：表单
                            val shortcutForm: @Composable ColumnScope.() -> Unit = {
                            Text(if (shortcutEdit == null) "添加快捷" else "编辑快捷",
                                color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("app" to "应用", "script" to "脚本",
                                    "command" to "命令").forEach { (id, label) ->
                                    Box(
                                        Modifier.weight(1f).clip(RoundedCornerShape(999.dp))
                                            .background(if (shortcutKind == id) Accent
                                                else Color(0xFFEAF3FF))
                                            .clickable {
                                                shortcutKind = id; shortcutTarget = ""
                                            }.padding(vertical = 9.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(label, fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (shortcutKind == id)
                                                Color.White else Ink)
                                    }
                                }
                            }
                            OutlinedTextField(shortcutTitle, { shortcutTitle = it },
                                label = { Text("名字") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp), singleLine = true)
                            if (shortcutKind == "app") {
                                if (connectedApps.isEmpty()) {
                                    Text("还没接入应用，先去设置→应用接入自选接入",
                                        color = SubInk, fontSize = 13.sp)
                                    OutlinedButton(onClick = {
                                        showShortcutAdd = false; showSidebar = false
                                        settingsSection = "appaccess"; showSettings = true
                                    }, shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                        Text("去应用接入", color = Ink)
                                    }
                                } else {
                                    OutlinedTextField(shortcutQuery,
                                        { shortcutQuery = it },
                                        label = { Text("搜已接入应用") },
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(16.dp),
                                        singleLine = true)
                                    connectedApps.filter {
                                        shortcutQuery.isBlank() ||
                                            shortcutQuery.trim() in it.label
                                    }.take(20).forEach { conn ->
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .clip(RoundedCornerShape(14.dp))
                                                .background(if (shortcutTarget == conn.pkg)
                                                    Color(0xFFD6EBFF)
                                                    else Color(0xFFF2F7FC))
                                                .clickable {
                                                    shortcutTarget = conn.pkg
                                                    if (shortcutTitle.isBlank())
                                                        shortcutTitle = conn.label
                                                }.padding(horizontal = 12.dp,
                                                    vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(conn.label, color = Ink, fontSize = 15.sp,
                                                modifier = Modifier.weight(1f))
                                            Text(when (conn.level) {
                                                "operate" -> "可操作"
                                                "window" -> "小窗"
                                                else -> "只打开"
                                            }, color = SubInk, fontSize = 12.sp)
                                        }
                                    }
                                }
                            } else if (shortcutKind == "script") {
                                val scriptTools = PluginRegistry.activeTools()
                                if (scriptTools.isEmpty()) {
                                    Text("没启用脚本，先去设置→脚本与包开启",
                                        color = SubInk, fontSize = 13.sp)
                                }
                                OutlinedTextField(shortcutQuery,
                                    { shortcutQuery = it },
                                    label = { Text("搜工具（共 " +
                                        scriptTools.size + " 个）") },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp))
                                scriptTools.filter { tool ->
                                    shortcutQuery.isBlank() ||
                                        shortcutQuery.trim() in tool.name ||
                                        shortcutQuery.trim() in tool.nameEn
                                }.forEach { tool ->
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(if (shortcutTarget == tool.nameEn)
                                                Color(0xFFD6EBFF) else Color(0xFFF2F7FC))
                                            .clickable {
                                                shortcutTarget = tool.nameEn
                                                if (shortcutTitle.isBlank())
                                                    shortcutTitle = tool.name
                                            }.padding(horizontal = 12.dp,
                                                vertical = 10.dp)
                                    ) {
                                        Text(tool.name, color = Ink, fontSize = 15.sp)
                                    }
                                }
                                OutlinedTextField(shortcutArg, { shortcutArg = it },
                                    label = { Text("参数（可空）") },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp))
                            } else {
                                OutlinedTextField(shortcutArg, { shortcutArg = it },
                                    label = { Text("命令，如：在抖音里上滑") },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp))
                            }
                            }
                            // 快捷弹窗：保存与编辑操作
                            val shortcutActions: @Composable ColumnScope.() -> Unit = {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedButton(
                                    onClick = { showShortcutAdd = false },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                                Button(
                                    onClick = {
                                        val title = shortcutTitle.trim().take(24)
                                        val target = if (shortcutKind == "command")
                                            shortcutArg.trim() else shortcutTarget.trim()
                                        when {
                                            title.isEmpty() ->
                                                notice = "快捷名字要填，未保存"
                                            target.isEmpty() ->
                                                notice = "先选应用/脚本或填命令，未保存"
                                            shortcutEdit == null && shortcuts.size >= 24 ->
                                                notice = "快捷已满 24 个，先删一个"
                                            else -> {
                                                val item = SidebarShortcut(
                                                    shortcutEdit?.id
                                                        ?: ("sc" + System.currentTimeMillis()),
                                                    title, shortcutKind, target,
                                                    shortcutArg.trim().take(500))
                                                persistShortcuts(
                                                    if (shortcutEdit == null)
                                                        shortcuts + item
                                                    else shortcuts.map {
                                                        if (it.id == item.id) item else it
                                                    })
                                                showShortcutAdd = false
                                                notice = "已保存快捷「" + title + "」"
                                            }
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("保存") }
                            }
                            shortcutEdit?.let { editing ->
                                OutlinedButton(
                                    onClick = { exportShortcut(editing) },
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth()
                                , contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("导出这个快捷到下载（JSON 文件，" +
                                        "可在侧边栏「导入」回来）",
                                        color = Accent, maxLines = 1)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf("上移", "下移", "删除").forEach { label ->
                                        OutlinedButton(
                                            onClick = {
                                                val idx = shortcuts.indexOfFirst {
                                                    it.id == editing.id }
                                                if (idx >= 0) {
                                                    val list = shortcuts.toMutableList()
                                                    when (label) {
                                                        "上移" -> if (idx > 0) {
                                                            val x = list.removeAt(idx)
                                                            list.add(idx - 1, x)
                                                        }
                                                        "下移" -> if (idx < list.lastIndex) {
                                                            val x = list.removeAt(idx)
                                                            list.add(idx + 1, x)
                                                        }
                                                        else -> list.removeAt(idx)
                                                    }
                                                    persistShortcuts(list)
                                                    if (label == "删除") {
                                                        showShortcutAdd = false
                                                        notice = "已删除快捷「" +
                                                            editing.title + "」"
                                                    }
                                                }
                                            },
                                            shape = RoundedCornerShape(14.dp),
                                            modifier = Modifier.weight(1f)
                                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                            Text(label,
                                                color = if (label == "删除") Coral else Ink)
                                        }
                                    }
                                }
                            }
                            }
                            shortcutForm()
                            shortcutActions()
                        }
                    }
                }
            }
            }
            // 代码插件编辑器
            val dialogScriptEditor: @Composable () -> Unit = {

            // 代码插件编辑器：看代码、改代码、测试运行、保存
            if (scriptDraftId != null) {
                Dialog(onDismissRequest = { if (!scriptBusy) scriptDraftId = null }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 640.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("代码插件", color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            Text("来源：" + scriptSource + " · 版本 " + scriptVersion +
                                "。代码在本机 JS 引擎运行，聊天调用直接执行；" +
                                "host 可用 log/now/openApp/setReminder/httpGet/readFile/writeFile，" +
                                "删除/发送/付款/终端不提供。",
                                color = SubInk, fontSize = 13.sp)
                            OutlinedTextField(scriptName, { scriptName = it },
                                label = { Text("插件名字") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp))
                            OutlinedTextField(scriptMatch, { scriptMatch = it },
                                label = { Text("直达说法（多个用逗号分开，可空）") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp))
                            OutlinedTextField(scriptDesc, { scriptDesc = it },
                                label = { Text("一句话说明（给模型看，可空）") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp))
                            OutlinedTextField(scriptCode, { scriptCode = it },
                                label = { Text("JS 代码（exports.run 入口）") },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp),
                                shape = RoundedCornerShape(16.dp))
                            if (scriptTestResult.isNotEmpty()) {
                                Text(scriptTestResult, color = Ink, fontSize = 13.sp)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { testScriptDraft() },
                                    enabled = !scriptBusy,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("测试运行", color = Ink) }
                                Button(
                                    onClick = { saveScriptDraft() },
                                    enabled = !scriptBusy,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text(if (scriptBusy) "处理中…" else "保存") }
                            }
                            Text("取消", color = SubInk, fontSize = 14.sp,
                                modifier = Modifier.clickable {
                                    if (!scriptBusy) scriptDraftId = null
                                }.padding(vertical = 6.dp))
                        }
                    }
                }
            }

            }
            // 删除插件确认
            val dialogPluginDelete: @Composable () -> Unit = {
            // 删除脚本/包确认：必要项根本没有删除按钮，这里只处理可选/自加
            pluginToDelete?.let { m ->
                Dialog(onDismissRequest = { pluginToDelete = null }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Text("删除脚本 / 包", color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            Text("删除「" + m.name + "」？删了重启也不会回来，" +
                                "它的工具立刻不能用。",
                                color = SubInk, fontSize = 15.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { pluginToDelete = null },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                                Button(
                                    onClick = {
                                        val r = PluginRegistry.unregister(m.id)
                                        if (r.ok) {
                                            // 代码插件删代码清单，内置可选包记删除状态，
                                            // 两边都持久化，重启不复活
                                            BuiltinPlugins.saveCodePlugins(store,
                                                BuiltinPlugins.codePlugins(store)
                                                    .filter { it.id != m.id })
                                            store.setPluginRemoved(m.id, true)
                                            CapabilityScanner.invalidate()
                                            capabilityTick++
                                        }
                                        notice = r.text
                                        pluginToDelete = null
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Coral),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("删除") }
                            }
                        }
                    }
                }
            }

            }
            // 清除账号确认
            val dialogClearAccount: @Composable () -> Unit = {
            // 清除账号确认：密钥清了要重填，先问清
            if (showClearAcctConfirm) {
                Dialog(onDismissRequest = { showClearAcctConfirm = false }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Text("清除账号", color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            Text("清除当前账号的登录信息和密钥？清了要重新填。",
                                color = SubInk, fontSize = 15.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { showClearAcctConfirm = false },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                                Button(
                                    onClick = {
                                        showClearAcctConfirm = false
                                        store.clearAccount(acctType)
                                        acctId = ""; acctServer = ""; acctSecret = ""
                                        CapabilityScanner.invalidate(); capabilityTick++
                                        notice = "已清除账号"
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Coral),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("清除") }
                            }
                        }
                    }
                }
            }

            }
            // 删除记忆确认
            val dialogMemoryDelete: @Composable () -> Unit = {
            // 删除一条记忆确认：只删记忆，聊天历史不动，删过的不自动复活
            memoryToDelete?.let { m ->
                Dialog(onDismissRequest = { memoryToDelete = null }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Text("删除这条记忆", color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            Text("「${m.text}」\n删了以后模型就不再知道这件事；" +
                                "聊天记录不动，旧对话也不会把它自动记回来。",
                                color = SubInk, fontSize = 15.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { memoryToDelete = null },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                                Button(
                                    onClick = {
                                        memories = store.deleteMemory(m.id)
                                        memoryToDelete = null
                                        notice = "已删除这条记忆"
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Coral),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("删除") }
                            }
                        }
                    }
                }
            }

            }
            // 清空记忆确认
            val dialogClearMemories: @Composable () -> Unit = {
            // 清空全部记忆确认
            if (showClearMemories) {
                Dialog(onDismissRequest = { showClearMemories = false }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Text("清空全部记忆", color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            Text("清空已记住的 ${memories.size} 条？聊天记录不动，" +
                                "旧对话不会把它们自动记回来；以后新说的还会重新记。",
                                color = SubInk, fontSize = 15.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { showClearMemories = false },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                                Button(
                                    onClick = {
                                        memories = store.clearMemories()
                                        showClearMemories = false
                                        notice = "已清空全部记忆"
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Coral),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("清空") }
                            }
                        }
                    }
                }
            }


            }
            // 内置浏览器
            val dialogBrowser: @Composable () -> Unit = {
            // 内置浏览器：不截取、不记录密码/令牌，用户自己复制回填
            browserUrl?.let { startUrl ->
                var currentUrl by remember(startUrl) { mutableStateOf(startUrl) }
                var canBack by remember(startUrl) { mutableStateOf(false) }
                var canForward by remember(startUrl) { mutableStateOf(false) }
                var webRef by remember(startUrl) { mutableStateOf<WebView?>(null) }
                Dialog(
                    onDismissRequest = { browserUrl = null },
                    properties = DialogProperties(usePlatformDefaultWidth = false)
                ) {
                    Surface(
                        shape = RoundedCornerShape(0.dp), color = Color.White,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        Column(Modifier.fillMaxSize()) {
                            Row(
                                Modifier.fillMaxWidth().padding(
                                    horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text("←", fontSize = 20.sp,
                                    color = if (canBack) Ink else SubInk,
                                    modifier = Modifier.clickable {
                                        if (canBack) webRef?.goBack()
                                    }.padding(8.dp))
                                Text("→", fontSize = 20.sp,
                                    color = if (canForward) Ink else SubInk,
                                    modifier = Modifier.clickable {
                                        if (canForward) webRef?.goForward()
                                    }.padding(8.dp))
                                Text("↻", fontSize = 18.sp, color = Ink,
                                    modifier = Modifier.clickable {
                                        webRef?.reload()
                                    }.padding(8.dp))
                                Text(currentUrl, color = SubInk, fontSize = 12.sp,
                                    maxLines = 1, modifier = Modifier.weight(1f))
                                Text("✕", fontSize = 18.sp, color = Ink,
                                    modifier = Modifier.clickable {
                                        browserUrl = null
                                    }.padding(8.dp))
                            }
                            Row(
                                Modifier.fillMaxWidth().padding(
                                    horizontal = 12.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("临时登录窗，与 Muse 网页共用登录；被拦时用系统浏览器",
                                    color = SubInk, fontSize = 12.sp,
                                    modifier = Modifier.weight(1f))
                                Text("用系统浏览器打开", color = Accent,
                                    fontSize = 13.sp,
                                    modifier = Modifier.clickable {
                                        if (!openCustomTab(currentUrl)) {
                                            notice = "打不开系统浏览器"
                                        }
                                    }.padding(6.dp))
                            }
                            AndroidView(
                                factory = { ctx ->
                                    WebView(ctx).apply {
                                        settings.javaScriptEnabled = true
                                        settings.allowFileAccess = false
                                        settings.domStorageEnabled = true
                                        settings.loadWithOverviewMode = true
                                        settings.useWideViewPort = true
                                        @Suppress("DEPRECATION")
                                        settings.saveFormData = false
                                        webViewClient = object : WebViewClient() {
                                            override fun onPageStarted(
                                                view: WebView?, url: String?,
                                                favicon: android.graphics.Bitmap?
                                            ) {
                                                if (!url.isNullOrEmpty()) {
                                                    currentUrl = url
                                                }
                                                canBack = view?.canGoBack() == true
                                                canForward =
                                                    view?.canGoForward() == true
                                            }
                                            override fun onReceivedError(
                                                view: WebView?,
                                                request: android.webkit.WebResourceRequest?,
                                                error: android.webkit.WebResourceError?
                                            ) {
                                                if (request?.isForMainFrame == true) {
                                                    notice = "网页打不开，检查网络或用系统浏览器"
                                                }
                                            }
                                            override fun onPageFinished(
                                                view: WebView?, url: String?
                                            ) {
                                                if (!url.isNullOrEmpty()) {
                                                    currentUrl = url
                                                }
                                                canBack = view?.canGoBack() == true
                                                canForward =
                                                    view?.canGoForward() == true
                                            }
                                        }
                                        setDownloadListener { url, _, _, _, _ ->
                                            if (!openCustomTab(url)) {
                                                notice = "下载打不开，换系统浏览器试试"
                                            }
                                        }
                                        webRef = this
                                        loadUrl(startUrl)
                                    }
                                },
                                modifier = Modifier.weight(1f).fillMaxWidth()
                            )
                        }
                    }
                }
            }
            }
            // 顶部胶囊选模型
            val dialogModelMenu: @Composable () -> Unit = {

            // 顶部胶囊点开（AP1 式选择模型）：供应商胶囊、模型卡片点选、思考滑杆
            if (showTopMenu) {
                val providers = profiles
                    .groupBy { ModelPresets.providerOf(it.name, it.baseUrl) }
                val providerNames = providers.keys.toList()
                val selProvider = when {
                    // 点了 Muse 胶囊就切到 Muse 卡片，哪怕当前还没在用 Muse；
                    // 之前只认 useMuse 时的 Muse，普通模型下点它等于没点
                    topProvider == "Muse" -> "Muse"
                    useMuse && topProvider.isEmpty() -> "Muse"
                    topProvider in providerNames -> topProvider
                    else -> ModelPresets.providerOf(profileName, base)
                        .takeIf { it in providerNames }
                        ?: providerNames.firstOrNull() ?: ""
                }
                Dialog(onDismissRequest = { showTopMenu = false }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            noticeInDialog(s)
                            // 选模型弹窗：标题与供应商胶囊
                            val modelMenuHeader: @Composable ColumnScope.() -> Unit = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("选择模型", color = Ink, fontSize = 22.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.weight(1f))
                                Text("配置管理", color = Accent, fontSize = 15.sp,
                                    modifier = Modifier.clickable {
                                        showTopMenu = false
                                        settingsSection = "model"
                                        showSettings = true
                                    }.padding(8.dp))
                            }
                            Text("当前：" + if (useMuse) "Muse 网页"
                                else model.ifBlank { "未填模型" } + " · " +
                                    ModelPresets.providerOf(profileName, base),
                                color = SubInk, fontSize = 14.sp)
                            Row(verticalAlignment =
                                Alignment.CenterVertically) {
                                ContextRing(contextRatio,
                                    contextUsageText, size = 26.dp)
                                Spacer(Modifier.width(8.dp))
                                Text(contextUsageText, color = SubInk,
                                    fontSize = 13.sp)
                            }
                            // 供应商横向胶囊
                            Row(
                                Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val museSel = selProvider == "Muse"
                                Box(
                                    Modifier.clip(RoundedCornerShape(14.dp))
                                        .background(if (museSel) Color(0xFFEAF3FF)
                                            else Color.White)
                                        .border(1.dp, if (museSel) Accent
                                            else AccentLight, RoundedCornerShape(14.dp))
                                        .semantics {
                                            contentDescription = "选择 Muse"
                                        }
                                        .clickable { topProvider = "Muse" }
                                        .padding(horizontal = 14.dp,
                                            vertical = 10.dp)
                                ) { Text("Muse", color = Ink, fontSize = 15.sp) }
                                providerNames.forEach { prov ->
                                    val sel = prov == selProvider
                                    Box(
                                        Modifier.clip(RoundedCornerShape(14.dp))
                                            .background(if (sel) Color(0xFFEAF3FF)
                                                else Color.White)
                                            .border(1.dp, if (sel) Accent
                                                else AccentLight,
                                                RoundedCornerShape(14.dp))
                                            .clickable { topProvider = prov }
                                            .padding(horizontal = 14.dp,
                                                vertical = 10.dp)
                                    ) {
                                        Text(ModelPresets.iconOf(prov) + " " + prov +
                                            " · " + (providers[prov]?.size ?: 0),
                                            color = Ink, fontSize = 15.sp,
                                            maxLines = 1)
                                    }
                                }
                            }
                            // 模型卡片：点选立即切换
                            }
                            // 选模型弹窗：模型卡片
                            val modelMenuCards: @Composable ColumnScope.() -> Unit = {
                            if (selProvider == "Muse") {
                                Column(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(18.dp))
                                        .background(Color(0xFFEAF3FF))
                                        .border(if (useMuse) 2.dp else 1.dp,
                                            Accent, RoundedCornerShape(18.dp))
                                        .clickable {
                                            // 与对话页顶部胶囊同一入口：
                                            // 直接切到内嵌 Muse 网页，
                                            // 不扫码、不走中转
                                            showTopMenu = false
                                            if (useMuse) {
                                                notice = "已在 Muse 对话，" +
                                                    "点对话页顶部胶囊切回普通模型"
                                            } else switchToMuseChat()
                                        }.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(verticalAlignment =
                                        Alignment.CenterVertically) {
                                        Text("Muse", color = Ink, fontSize = 17.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.weight(1f))
                                        if (useMuse) Text("✓", color = Accent,
                                            fontSize = 18.sp,
                                            fontWeight = FontWeight.Bold)
                                    }
                                    Text("网页版直接嵌在对话界面 · " +
                                        "登录一次记住，不用填 API",
                                        color = SubInk, fontSize = 13.sp)
                                }
                            } else {
                                FlowRow(
                                    horizontalArrangement =
                                        Arrangement.spacedBy(10.dp),
                                    verticalArrangement =
                                        Arrangement.spacedBy(10.dp)
                                ) {
                                    (providers[selProvider] ?: emptyList())
                                        .forEach { prof ->
                                        val cur = !useMuse && !useLocal &&
                                            prof.id == currentProfileId
                                        Column(
                                            Modifier.width(168.dp)
                                                .clip(RoundedCornerShape(18.dp))
                                                .background(if (cur)
                                                    Color(0xFFEAF3FF)
                                                    else Color.White)
                                                .border(if (cur) 2.dp else 1.dp,
                                                    if (cur) Accent
                                                    else AccentLight,
                                                    RoundedCornerShape(18.dp))
                                                .clickable {
                                                    if (cur) {
                                                        showTopMenu = false
                                                    } else if (busy) {
                                                        notice = "正忙着，先点停止再切换模型"
                                                    } else if (store.switchProfile(
                                                            prof.id)) {
                                                        store.useLocalModel = false
                                                        store.useMuseModel = false
                                                        refreshModelState()
                                                        showTopMenu = false
                                                        notice = "已切换到 " +
                                                            prof.model.ifBlank {
                                                                prof.name }
                                                    }
                                                }.padding(10.dp),
                                            verticalArrangement =
                                                Arrangement.spacedBy(8.dp)
                                        ) {
                                            Row(verticalAlignment =
                                                Alignment.CenterVertically) {
                                                Text(prof.model.ifBlank {
                                                        prof.name },
                                                    color = Ink, fontSize = 16.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.weight(1f))
                                                if (cur) Text("✓", color = Accent,
                                                    fontSize = 18.sp,
                                                    fontWeight = FontWeight.Bold)
                                            }
                                            FlowRow(horizontalArrangement =
                                                Arrangement.spacedBy(6.dp),
                                                verticalArrangement =
                                                    Arrangement.spacedBy(6.dp)) {
                                                // 自动识别标记：测过/没密钥一眼看清
                                                val availBadge = when {
                                                    store.profileApiKey(prof.id)
                                                        .isBlank() ->
                                                        "需密钥" to
                                                            Color(0xFFD9822B)
                                                    prof.testState == "ok" ->
                                                        "✓ 能用" to
                                                            Color(0xFF1E9E57)
                                                    prof.testState == "fail" ->
                                                        "✕ 不可用" to
                                                            Color(0xFFD93A2B)
                                                    else -> "未测" to SubInk
                                                }
                                                Text(availBadge.first,
                                                    color = availBadge.second,
                                                    fontSize = 12.sp,
                                                    modifier = Modifier
                                                        .border(1.dp,
                                                            availBadge.second
                                                                .copy(alpha =
                                                                    0.55f),
                                                            RoundedCornerShape(
                                                                8.dp))
                                                        .padding(horizontal = 7.dp,
                                                            vertical = 2.dp))
                                                // 实测能力徽标（没测显示 ?，不靠名字猜）
                                                listOf(
                                                    "工具" to prof.caps.tools,
                                                    "看图" to prof.caps.vision,
                                                    "思考" to prof.caps.thinking
                                                ).forEach { (label, state) ->
                                                    val c = when (state) {
                                                        ModelCapabilities.YES ->
                                                            Color(0xFF1E9E57)
                                                        ModelCapabilities.NO ->
                                                            Color(0xFFD93A2B)
                                                        ModelCapabilities.PARTIAL ->
                                                            Color(0xFFD9822B)
                                                        else -> SubInk
                                                    }
                                                    Text(label +
                                                        ModelCapabilities
                                                            .mark(state),
                                                        color = c,
                                                        fontSize = 12.sp,
                                                        modifier = Modifier
                                                            .border(1.dp,
                                                                c.copy(alpha =
                                                                    0.55f),
                                                                RoundedCornerShape(
                                                                    8.dp))
                                                            .padding(
                                                                horizontal =
                                                                    7.dp,
                                                                vertical =
                                                                    2.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                                Text("点卡片立即切换到这个模型。",
                                    color = SubInk, fontSize = 13.sp)
                            }
                            }
                            // 选模型弹窗：思考深度
                            val modelMenuThinking: @Composable ColumnScope.() -> Unit = {
                            // 思考深度滑杆
                            Column(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(18.dp))
                                    .border(1.dp, AccentLight,
                                        RoundedCornerShape(18.dp))
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text("思考深度", color = Ink, fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold)
                                val levels = listOf(
                                    ThinkingLevel.FAST to "快速",
                                    ThinkingLevel.AUTO to "自动",
                                    ThinkingLevel.STANDARD to "标准",
                                    ThinkingLevel.DEEP to "深入")
                                val idx = levels.indexOfFirst {
                                    it.first == thinking }
                                    .let { if (it < 0) 1 else it }
                                Row(verticalAlignment =
                                    Alignment.CenterVertically) {
                                    Text("思考程度：", color = SubInk,
                                        fontSize = 14.sp)
                                    Text(levels[idx].second, color = Ink,
                                        fontSize = 14.sp,
                                        modifier = Modifier.width(52.dp))
                                    Slider(
                                        value = idx.toFloat(),
                                        onValueChange = { v ->
                                            val id = levels[v.roundToInt()
                                                .coerceIn(0, 3)].first
                                            if (id != thinking) {
                                                thinking = id
                                                store.thinkingLevel = id
                                                profiles = store.profiles()
                                                if (busy) notice =
                                                    "思考程度已改，下一次请求生效"
                                            }
                                        },
                                        valueRange = 0f..3f, steps = 2,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                            }
                            modelMenuHeader()
                            modelMenuCards()
                            modelMenuThinking()
                        }
                    }
                }
            }
            }
            // 添加供应商网格
            val dialogProviderPicker: @Composable () -> Unit = {

            // 添加供应商（AP1 式图标网格）：常用 + 中转，点选进一页表单
            if (showProviderPicker) {
                Dialog(onDismissRequest = { showProviderPicker = false }) {
                    Surface(shape = RoundedCornerShape(28.dp),
                        color = Color(0xFFEAF4FF),
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState())
                                .padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Text("创建供应商", color = Ink, fontSize = 22.sp,
                                fontWeight = FontWeight.Bold)
                            listOf("common" to "常用", "relay" to "中转")
                                .forEach { (group, label) ->
                                Text(label, color = SubInk, fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold)
                                ModelPresets.all.filter { it.group == group }
                                    .chunked(2).forEach { rowPresets ->
                                    Row(Modifier.fillMaxWidth(),
                                        horizontalArrangement =
                                            Arrangement.spacedBy(10.dp)) {
                                        rowPresets.forEach { preset ->
                                            Row(
                                                Modifier.weight(1f)
                                                    .clip(RoundedCornerShape(14.dp))
                                                    .clickable {
                                                        draftPreset = preset
                                                        draftName = preset.name
                                                        draftBase = preset.baseUrl
                                                        draftKey = ""
                                                        draftModel = preset.model
                                                        draftVoice = ""
                                                        draftAdvanced =
                                                            preset.model.isBlank()
                                                        draftTestResult = ""
                                                        showProviderPicker = false
                                                    }.padding(horizontal = 8.dp,
                                                        vertical = 10.dp),
                                                verticalAlignment =
                                                    Alignment.CenterVertically
                                            ) {
                                                Box(
                                                    Modifier.size(34.dp)
                                                        .clip(CircleShape)
                                                        .background(Color.White),
                                                    contentAlignment =
                                                        Alignment.Center
                                                ) {
                                                    Text(preset.icon.ifBlank {
                                                            preset.name.take(1) },
                                                        color = Ink, fontSize = 15.sp,
                                                        fontWeight =
                                                            FontWeight.Bold)
                                                }
                                                Spacer(Modifier.width(10.dp))
                                                Text(preset.name, color = Ink,
                                                    fontSize = 15.sp, maxLines = 1)
                                            }
                                        }
                                        if (rowPresets.size == 1) {
                                            Spacer(Modifier.weight(1f))
                                        }
                                    }
                                }
                            }
                            Row(Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End) {
                                Text("取消", color = Accent, fontSize = 15.sp,
                                    modifier = Modifier.clickable {
                                        showProviderPicker = false
                                    }.padding(10.dp))
                            }
                        }
                    }
                }
            }

            }
            // 创建供应商表单
            val dialogProviderCreate: @Composable () -> Unit = {
            // 创建供应商表单：一页填完，保存/测试明显，高级设置可收缩
            draftPreset?.let { preset ->
                Dialog(onDismissRequest = { draftPreset = null }) {
                    Surface(shape = RoundedCornerShape(28.dp),
                        color = Color(0xFFEAF4FF),
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState())
                                .padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            // 创建供应商：表单与高级设置
                            val providerCreateForm: @Composable ColumnScope.() -> Unit = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("‹", color = Ink, fontSize = 26.sp,
                                    modifier = Modifier.clickable {
                                        draftPreset = null
                                        showProviderPicker = true
                                    }.padding(end = 12.dp))
                                Text("创建供应商", color = Ink, fontSize = 22.sp,
                                    fontWeight = FontWeight.Bold)
                            }
                            OutlinedTextField(draftName, { draftName = it },
                                label = { Text("档案名称") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp),
                                singleLine = true)
                            Row(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .border(1.dp, AccentLight,
                                        RoundedCornerShape(16.dp))
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("供应商类型", color = SubInk,
                                        fontSize = 12.sp)
                                    Text(preset.icon + "  " + preset.name,
                                        color = Ink, fontSize = 16.sp)
                                }
                                Text("⌄", color = SubInk, fontSize = 18.sp)
                            }
                            OutlinedTextField(draftBase,
                                { draftBase = it; draftTestResult = "" },
                                label = { Text("API 地址") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("账号", color = Ink, fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.weight(1f))
                                if (preset.keyUrl.isNotEmpty()) {
                                    Text("网页拿密钥", color = Accent,
                                        fontSize = 14.sp,
                                        modifier = Modifier.clickable {
                                            if (!openCustomTab(preset.keyUrl)) {
                                                browserUrl = preset.keyUrl
                                            }
                                        }.padding(8.dp))
                                }
                            }
                            OutlinedTextField(draftKey,
                                { draftKey = it; draftTestResult = "" },
                                label = { Text("API 密钥（加密存本机）") },
                                visualTransformation =
                                    PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp))
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    draftAdvanced = !draftAdvanced
                                }.padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("高级设置", color = Ink, fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.weight(1f))
                                Text(if (draftAdvanced) "⌃" else "⌄",
                                    color = SubInk, fontSize = 18.sp)
                            }
                            if (draftAdvanced) {
                                OutlinedTextField(draftModel,
                                    { draftModel = it; draftTestResult = "" },
                                    label = { Text("模型（真实 ID）") },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp))
                                OutlinedTextField(draftVoice,
                                    { draftVoice = it },
                                    label = { Text("通话模型（可空）") },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp))
                            }
                            if (draftTestResult.isNotEmpty()) {
                                Text(draftTestResult, fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = when {
                                        draftTestResult.startsWith("✓") ->
                                            Color(0xFF1E9E57)
                                        draftTestResult.startsWith("✕") ->
                                            Color(0xFFD93A2B)
                                        else -> SubInk
                                    })
                            }
                            }
                            // 创建供应商：测试/保存按钮
                            val providerCreateActions: @Composable ColumnScope.() -> Unit = {
                            Row(horizontalArrangement =
                                Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { draftPreset = null },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.heightIn(min = 46.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                                Button(
                                    onClick = {
                                        val b = draftBase.trim()
                                        val k = draftKey.trim()
                                        val m = draftModel.trim()
                                        val invalid = when {
                                            !b.startsWith("https://") ->
                                                "✕ 失败：地址要以 https:// 开头"
                                            k.isEmpty() -> "✕ 失败：没填密钥"
                                            m.isEmpty() -> {
                                                draftAdvanced = true
                                                "✕ 失败：没填模型，在高级设置里填"
                                            }
                                            else -> ""
                                        }
                                        if (invalid.isNotEmpty()) {
                                            draftTestResult = invalid
                                        } else if (!draftTestBusy) {
                                            draftTestBusy = true
                                            draftTestResult = "测试中…正在真发请求"
                                            AppExecutors.launch {
                                                // toolcall 这类只回工具选择的模型
                                                // 必须带 tools 测，纯聊天 hi 会被
                                                // 400 拒、误报地址密钥模型不对
                                                fun attempt(withTools: Boolean):
                                                    Pair<Boolean, String> {
                                                    val body = JSONObject()
                                                        .put("model", m)
                                                        .put("messages", JSONArray()
                                                            .put(JSONObject()
                                                                .put("role", "user")
                                                                .put("content",
                                                                    if (withTools)
                                                                        "调用 capability_probe，参数 ok 为 true。"
                                                                    else "hi")))
                                                        .put("stream", false)
                                                        .put("max_tokens", 64)
                                                    if (withTools) {
                                                        body.put("tools", JSONArray()
                                                            .put(JSONObject()
                                                                .put("type", "function")
                                                                .put("function", JSONObject()
                                                                    .put("name", "capability_probe")
                                                                    .put("description", "能力检测探针")
                                                                    .put("parameters", JSONObject()
                                                                        .put("type", "object")
                                                                        .put("properties", JSONObject()
                                                                            .put("ok", JSONObject()
                                                                                .put("type", "boolean")))
                                                                        .put("required", JSONArray()
                                                                            .put("ok"))))))
                                                        body.put("tool_choice", "required")
                                                    }
                                                    return try {
                                                        httpClient.newBuilder()
                                                            .connectTimeout(15,
                                                                TimeUnit.SECONDS)
                                                            .readTimeout(30,
                                                                TimeUnit.SECONDS)
                                                            .build()
                                                            .newCall(modelRequest(
                                                                b, k, body))
                                                            .execute().use { r ->
                                                                if (r.isSuccessful) {
                                                                    true to if (withTools)
                                                                        "地址、密钥、模型都可用（只回工具选择，不能聊天）"
                                                                    else "地址、密钥、模型都可用"
                                                                } else false to httpErrorText(
                                                                    r.code,
                                                                    SharedHttp.limitedTruncate(r, 8192)
                                                                        .take(500))
                                                                    .removePrefix("失败：")
                                                                    .removePrefix("失败")
                                                            }
                                                    } catch (_: java.net
                                                            .SocketTimeoutException) {
                                                        false to "超时，检查网络或地址"
                                                    } catch (_: Exception) {
                                                        false to "网络不通或地址不对"
                                                    }
                                                }
                                                var (ok, result) = attempt(
                                                    ModelToolSupport
                                                        .isToolOnlyModel(b, m))
                                                if (!ok && ModelToolSupport
                                                        .looksLikeToolsRequired(
                                                            400, result)) {
                                                    val retry = attempt(true)
                                                    ok = retry.first
                                                    result = retry.second
                                                }
                                                runOnUiThread {
                                                    draftTestBusy = false
                                                    draftTestResult =
                                                        (if (ok) "✓ 成功："
                                                         else "✕ 失败：") + result
                                                }
                                            }
                                        }
                                    },
                                    enabled = !draftTestBusy,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Color(0xFF1E9E57)),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 46.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                    Text(if (draftTestBusy) "测试中…" else "测试",
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold)
                                }
                                Button(
                                    onClick = {
                                        if (busy) {
                                            notice = "正忙着，先点停止再添加供应商"
                                            return@Button
                                        }
                                        if (!draftBase.trim()
                                                .startsWith("https://")) {
                                            draftTestResult =
                                                "✕ 失败：地址要以 https:// 开头，未保存"
                                            return@Button
                                        }
                                        if (draftModel.isBlank()) {
                                            draftAdvanced = true
                                            draftTestResult =
                                                "✕ 失败：模型不能为空，在高级设置里填"
                                            return@Button
                                        }
                                        val added = store.addProfile(preset)
                                        if (added == null) {
                                            draftTestResult =
                                                "✕ 失败：配置已满 20 份，先删一份"
                                            return@Button
                                        }
                                        store.updateCurrentProfile(
                                            draftName.ifBlank { preset.name },
                                            draftBase, draftModel, draftVoice)
                                        store.apiKey = draftKey
                                        store.useLocalModel = false
                                        store.useMuseModel = false
                                        draftPreset = null
                                        refreshModelState()
                                        notice = if (draftKey.isNotBlank() &&
                                            store.apiKey != draftKey.trim())
                                            "密钥加密保存失败，其余已保存，稍后再填密钥"
                                        else "已保存「" + profileName +
                                            "」并切换过去"
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 46.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("保存", fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold)
                                }
                            }
                            }
                            providerCreateForm()
                            providerCreateActions()
                        }
                    }
                }
            }
            }
            // 删除模型配置确认
            val dialogProfileDelete: @Composable () -> Unit = {

            // 删除模型配置确认：删当前会自动切换，界面明说切到哪份
            profileToDelete?.let { prof ->
                Dialog(onDismissRequest = { profileToDelete = null }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Text("删除模型配置", color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            Text("删除「" + prof.name + "」？这份的接口、模型和密钥" +
                                "都会删掉。" +
                                if (prof.id == currentProfileId)
                                    "这是当前配置，删后自动切到剩下第一份。"
                                else "",
                                color = SubInk, fontSize = 15.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { profileToDelete = null },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                                Button(
                                    onClick = {
                                        profileToDelete = null
                                        if (busy) {
                                            notice = "正忙着，先点停止再删除模型配置"
                                        } else {
                                            val r = store.deleteProfile(prof.id)
                                            if (r == null) {
                                                notice = "至少保留一个模型配置，不能删"
                                            } else {
                                                refreshModelState()
                                                notice = "已删除「" + r.first +
                                                    "」，现在当前是「" + r.second + "」"
                                            }
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Coral),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("删除") }
                            }
                        }
                    }
                }
            }

            }
            // 恢复确认
            val dialogRestoreConfirm: @Composable () -> Unit = {
            // 一键恢复确认：覆盖本地数据，先问清；来源按恢复自选择走
            if (showRestoreConfirm) {
                Dialog(onDismissRequest = { showRestoreConfirm = false }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Text("一键恢复", color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            Text(when (restoreSource) {
                                "muse" -> "请 Muse 经中转队列回传备份包，" +
                                    "解密后覆盖本地聊天、设置和工作页。"
                                "github" -> "从 GitHub 私有仓库下载备份，" +
                                    "解密后覆盖本地聊天、设置和工作页。"
                                else -> "选本地备份文件，解密后覆盖本地" +
                                    "聊天、设置和工作页。"
                            } + "密钥换机后需重填。确定恢复？",
                                color = SubInk, fontSize = 15.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { showRestoreConfirm = false },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                                Button(
                                    onClick = {
                                        showRestoreConfirm = false
                                        if (restoreSource == "local") {
                                            cloudStatus = "选本地备份文件"
                                            runCatching {
                                                localRestoreLauncher.launch(
                                                    arrayOf("*/*"))
                                            }.onFailure {
                                                cloudStatus =
                                                    "打不开文件选择器，未恢复"
                                            }
                                        } else {
                                            // 下载+解密+import 全程开恢复
                                            // 门闩，收尾回主线程关；抢不到
                                            // 说明已有恢复在跑，明说不并发
                                            val restoreToken =
                                                beginRestoreGate()
                                            if (restoreToken != null) {
                                                cloudBusy = true
                                                cloudStatus =
                                                    if (restoreSource == "muse") {
                                                        "正在请 Muse 回传备份…"
                                                    } else {
                                                        "正在从 GitHub 恢复…"
                                                    }
                                                val route = restoreSource
                                                try {
                                                    AppExecutors.launch {
                                                        try {
                                                            val (r, plain) =
                                                                if (route == "muse") {
                                                                    MuseRelayBackup(store)
                                                                        .restore(backupPw)
                                                                } else {
                                                                    GithubBackup(
                                                                        { store.accountId("github") },
                                                                        { store.accountSecret("github") },
                                                                        { store.museRelayRepo }
                                                                    ).restore(backupPw)
                                                                }
                                                            runOnUiThread {
                                                                try {
                                                                    cloudBusy = false
                                                                    nodeInboxTick++
                                                                    cloudStatus =
                                                                        if (r.ok && plain != null) {
                                                                            applyRestoredBackup(plain)
                                                                        } else r.text
                                                                    store.cloudLastStatus =
                                                                        cloudStatus
                                                                } finally {
                                                                    endRestoreGate(
                                                                        restoreToken)
                                                                }
                                                            }
                                                        } catch (_: Exception) {
                                                            runOnUiThread {
                                                                try {
                                                                    cloudBusy = false
                                                                    cloudStatus =
                                                                        "恢复失败，未恢复"
                                                                    store.cloudLastStatus =
                                                                        cloudStatus
                                                                } finally {
                                                                    endRestoreGate(
                                                                        restoreToken)
                                                                }
                                                            }
                                                        }
                                                    }
                                                } catch (_: Exception) {
                                                    cloudBusy = false
                                                    cloudStatus =
                                                        "恢复失败，未恢复"
                                                    endRestoreGate(restoreToken)
                                                }
                                            }
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("恢复") }
                            }
                        }
                    }
                }
            }
            }
            // 收藏消息
            val dialogFavorites: @Composable () -> Unit = {

            if (showFavorites) {
                Dialog(onDismissRequest = { showFavorites = false }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState())
                                .padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text("收藏消息", color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            if (favorites.isEmpty()) {
                                Text("还没有收藏，长按消息点收藏",
                                    color = SubInk, fontSize = 14.sp)
                            }
                            favorites.asReversed().forEach { fav ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(fav, color = Ink, fontSize = 14.sp,
                                        modifier = Modifier.weight(1f)
                                            .clickable { input = fav })
                                    Text("删除", color = Coral, fontSize = 13.sp,
                                        modifier = Modifier.clickable {
                                            favorites = favorites - fav
                                            store.saveFavorites(favorites)
                                        }.padding(8.dp))
                                }
                            }
                            OutlinedButton(
                                onClick = { showFavorites = false },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("关闭", color = Ink) }
                        }
                    }
                }
            }

            }
            // 长按消息动作
            val dialogMessageActions: @Composable () -> Unit = {
            // 长按菜单：转工作/复制/重写/删除/引用/朗读，忙时重写删除不串请求
            transferIndex?.let { idx ->
                val msg = msgs.getOrNull(idx)
                if (msg == null) {
                    transferIndex = null
                } else {
                val contextMsgs = msgs.take(idx + 1)
                    .filter { it.text.isNotBlank() }.takeLast(30)
                // 长按动作按组拆局部函数，避免 onClick 的 when 过大；
                // 三组依次调用，只有命中的那组真正执行，行为与原单个 when 一致。
                // 转工作区/复制/重写
                fun messageActionWork(label: String) {
                    when (label) {
                                                    "转到工作区" -> {
                                                        if (busy || pending != null) {
                                                            notice =
                                                                "正忙着，办完再转工作区"
                                                        } else {
                                                            val title = cleanTitle(
                                                                contextMsgs.lastOrNull {
                                                                    it.role == "user"
                                                                }?.text ?: msg.text)
                                                            val page = WorkPage.create(
                                                                id = nextWorkId(),
                                                                title = title,
                                                                context = contextMsgs)
                                                            workPages =
                                                                (listOf(page) +
                                                                    workPages).take(50)
                                                            store.saveWorkPages(
                                                                workPages)
                                                            openWorkId = page.id
                                                            zone = "work"
                                                        }
                                                    }
                                                    "复制消息" -> {
                                                        notice = if (copyClip(
                                                                msg.text))
                                                            "已复制（含敏感内容，" +
                                                                "已标记敏感、预览隐藏；" +
                                                                "用完记得清剪贴板）"
                                                        else "已复制"
                                                    }
                                                    "重发这条" ->
                                                        resendUserMsg(idx)
                                                    "重写", "重新生成" -> {
                                                        if (busy || pending != null) {
                                                            notice =
                                                                "正忙着，办完再重写"
                                                        } else if (msg.role ==
                                                            "user") {
                                                            input = msg.text
                                                                .substringBefore(
                                                                    "\n[附照片")
                                                            msgs = msgs
                                                                .filterIndexed {
                                                                    i, _ -> i != idx }
                                                            store.saveHistory(msgs)
                                                            notice =
                                                                "已填回输入框，改完发送"
                                                        } else {
                                                            val userIdx = msgs
                                                                .take(idx)
                                                                .indexOfLast {
                                                                    it.role == "user" }
                                                            if (userIdx < 0) {
                                                                notice =
                                                                    "找不到上一句，重新生成不了"
                                                            } else {
                                                                val history =
                                                                    msgs.take(
                                                                        userIdx + 1)
                                                                msgs = history
                                                                store.saveHistory(
                                                                    msgs)
                                                                beginStreaming(
                                                                    "assistant")
                                                                traceBegin(
                                                                    "重新生成上一条回复")
                                                                Stop.reset()
                                                                busy = true
                                                                activity =
                                                                    "正在重新生成…"
                                                                traceStep(
                                                                    "调用模型（" +
                                                                        model +
                                                                        "）重新生成")
                                                                val replyBuf =
                                                                    StringBuilder()
                                                                streamChat(
                                                                    store, tools,
                                                                    history,
                                                                    onChunk = { c ->
                                                                        replyBuf
                                                                            .append(c)
                                                                        streamingText =
                                                                            replyBuf
                                                                                .toString()
                                                                    },
                                                                    onDone = {
                                                                        val reply =
                                                                            replyBuf
                                                                                .toString()
                                                                        clearStreaming()
                                                                        msgs = msgs +
                                                                            assistantMsg(
                                                                                reply.ifBlank {
                                                                                    "模型没返回内容，再试一次"
                                                                                },
                                                                                "重新生成完成")
                                                                        busy = false
                                                                        store
                                                                            .saveHistory(
                                                                                msgs)
                                                                    },
                                                                    onErr = { err ->
                                                                        clearStreaming()
                                                                        busy = false
                                                                        msgs = msgs +
                                                                            assistantMsg(
                                                                                err,
                                                                                "重新生成失败：" +
                                                                                    err.take(100))
                                                                        store
                                                                            .saveHistory(
                                                                                msgs)
                                                                    },
                                                                    onToolCall =
                                                                        { calls ->
                                                                            // 重新生成想调几个
                                                                            // 工具就逐个真执行
                                                                            clearStreaming()
                                                                            val lastUser =
                                                                                history.lastOrNull {
                                                                                    it.role == "user"
                                                                                }?.text.orEmpty()
                                                                            store
                                                                                .saveHistory(
                                                                                    msgs)
                                                                            executeToolQueue(
                                                                                toolQueueItemsFromCalls(
                                                                                    tools, calls,
                                                                                    lastUser),
                                                                                null, lastUser)
                                                                        })
                                                            }
                                                        }
                                                    }
                    }
                }
                // 回复/朗读
                fun messageActionReply(label: String) {
                    when (label) {
                                                    "回复" -> {
                                                        input = "> " +
                                                            msg.text.take(120)
                                                                .replace("\n", " ") +
                                                            "\n" + input
                                                        notice = "已引用，写回复后发送"
                                                    }
                                                    "播放语音" -> {
                                                        if (speaker.isFailed()) {
                                                            notice =
                                                                speaker.statusText()
                                                        } else {
                                                            Stop.reset()
                                                            speaker.stop()
                                                            speaker.feed(msg.text)
                                                            speaker.flush()
                                                            notice = "正在朗读"
                                                        }
                                                    }
                                                    "收藏消息" -> {
                                                        if (msg.text in favorites) {
                                                            notice = "已经收藏过了"
                                                        } else {
                                                            favorites =
                                                                favorites + msg.text
                                                            store.saveFavorites(
                                                                favorites)
                                                            notice =
                                                                "已收藏，侧边栏可看"
                                                        }
                                                    }
                                                    "修改记忆" -> {
                                                        memories = store.addMemories(
                                                            AutoMemory.extract(
                                                                msg.text),
                                                            respectDeleted = false)
                                                        settingsSection = "settings"
                                                        showSettings = true
                                                        notice =
                                                            "在设置记忆里查看/删除"
                                                    }
                                                    "插入总结", "翻译" -> {
                                                        if (busy ||
                                                            pending != null) {
                                                            notice =
                                                                "正忙着，办完再" + label
                                                        } else if (!useLocal &&
                                                            (store.apiKey.isBlank() ||
                                                                store.model
                                                                    .isBlank())) {
                                                            notice =
                                                                "没可用模型，先填模型配置或选本地模型"
                                                        } else {
                                                            val prompt =
                                                                if (label == "翻译")
                                                                    "把下面这段翻译成中文（已是中文就译成英文），只给译文：\n" +
                                                                        msg.text
                                                                else
                                                                    "总结下面对话到这条为止的要点，简洁列出：\n" +
                                                                        contextMsgs
                                                                            .joinToString(
                                                                                "\n") {
                                                                                it.role +
                                                                                    "：" +
                                                                                    it.text
                                                                            }
                                                            beginStreaming(
                                                                "assistant")
                                                            traceBegin(label +
                                                                "这条消息")
                                                            Stop.reset()
                                                            busy = true
                                                            activity =
                                                                "正在" + label + "…"
                                                            traceStep("调用模型（" +
                                                                model + "）" +
                                                                label)
                                                            val replyBuf =
                                                                StringBuilder()
                                                            streamChat(
                                                                store, tools,
                                                                listOf(Msg(
                                                                    "user", prompt)),
                                                                onChunk = { c ->
                                                                    replyBuf
                                                                        .append(c)
                                                                    streamingText =
                                                                        replyBuf
                                                                            .toString()
                                                                },
                                                                onDone = {
                                                                    val reply =
                                                                        replyBuf
                                                                            .toString()
                                                                    clearStreaming()
                                                                    msgs = msgs +
                                                                        assistantMsg(
                                                                            reply.ifBlank {
                                                                                label +
                                                                                    "没返回，再试一次"
                                                                            },
                                                                            label + "完成")
                                                                    busy = false
                                                                    store
                                                                        .saveHistory(
                                                                            msgs)
                                                                },
                                                                onErr = { err ->
                                                                    clearStreaming()
                                                                    busy = false
                                                                    msgs = msgs +
                                                                        assistantMsg(
                                                                            err,
                                                                            label + "失败：" +
                                                                                err.take(100))
                                                                    store
                                                                        .saveHistory(
                                                                            msgs)
                                                                },
                                                                onToolCall =
                                                                    { _ ->
                                                                        clearStreaming()
                                                                        busy = false
                                                                        msgs = msgs +
                                                                            assistantMsg(
                                                                                label +
                                                                                    "时模型想调用工具，未执行",
                                                                                "模型想调用工具，未执行")
                                                                        store
                                                                            .saveHistory(
                                                                                msgs)
                                                                    })
                                                        }
                                                    }
                    }
                }
                // 删除
                fun messageActionBranch(label: String) {
                    when (label) {
                                                    "创建分支" -> {
                                                        if (busy ||
                                                            pending != null) {
                                                            notice =
                                                                "正忙着，办完再创建分支"
                                                        } else {
                                                            val page = WorkPage.create(
                                                                id = nextWorkId(),
                                                                title = "分支前原对话",
                                                                context = msgs)
                                                            workPages =
                                                                (listOf(page) +
                                                                    workPages).take(50)
                                                            store.saveWorkPages(
                                                                workPages)
                                                            msgs = msgs.take(idx + 1)
                                                            store.saveHistory(msgs)
                                                            zone = "chat"
                                                            notice =
                                                                "已从这条创建分支，原对话存工作页"
                                                        }
                                                    }
                                                    "消息信息" -> {
                                                        notice = (if (msg.role ==
                                                                "user") "我的消息"
                                                            else "Aperio 回复") +
                                                            " · 第 " + (idx + 1) +
                                                            " 条 · " +
                                                            msg.text.length + " 字"
                                                    }
                                                    "多选" -> {
                                                        multiSelect = true
                                                        selectedMsgs = setOf(idx)
                                                        notice = "点选消息，下方复制/删除/转工作区"
                                                    }
                                                    "删除" -> {
                                                        if (busy || pending != null) {
                                                            notice =
                                                                "正忙着，办完再删除"
                                                        } else {
                                                            msgs = msgs
                                                                .filterIndexed {
                                                                    i, _ -> i != idx }
                                                            store.saveHistory(msgs)
                                                            notice = "已删除这条"
                                                        }
                                                    }
                    }
                }
                Dialog(onDismissRequest = { transferIndex = null }) {
                    // 流光玻璃小列表：半透明渐变+细白边，窄一点
                    Surface(shape = RoundedCornerShape(18.dp),
                        color = Color.Transparent,
                        modifier = Modifier.widthIn(max = 248.dp)
                            .background(
                                Brush.linearGradient(listOf(
                                    Color(0xE6EAF4FF), Color(0xD9FDEFF4),
                                    Color(0xE6E6F7F1))),
                                RoundedCornerShape(18.dp))
                            .border(1.dp, Color.White.copy(alpha = 0.75f),
                                RoundedCornerShape(18.dp))) {
                        Column(Modifier.padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            // 自由选取：拖选文字，系统菜单复制任意文段
                            Box(Modifier.fillMaxWidth().heightIn(max = 64.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.White.copy(alpha = 0.55f))
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 8.dp, vertical = 6.dp)) {
                                SelectionContainer {
                                    Text(msg.text, color = Ink, fontSize = 12.sp,
                                        lineHeight = 16.sp)
                                }
                            }
                            Text("拖选文字复制文段", color = SubInk,
                                fontSize = 10.sp,
                                modifier = Modifier.padding(start = 4.dp, bottom = 2.dp))
                            // 只留常用：转工作/复制/重生成或重写/朗读/回复/删除，选字在上方拖选
                            val actions = listOf(
                                Triple("↗", "转工作", "转到工作区"),
                                Triple("⧉", "复制", "复制消息")) +
                                (if (msg.role == "user") listOf(
                                    Triple("↻", "重发", "重发这条"))
                                 else emptyList()) + listOf(
                                if (msg.role == "user")
                                    Triple("✎", "重写", "重写")
                                else Triple("↻", "重生成", "重新生成"),
                                Triple("♪", "朗读", "播放语音"),
                                Triple("↩", "回复", "回复"),
                                Triple("★", "收藏", "收藏消息"),
                                Triple("译", "翻译", "翻译"),
                                Triple("总", "总结", "插入总结"),
                                Triple("⑂", "分支", "创建分支"),
                                Triple("☑", "多选", "多选"),
                                Triple("忆", "记忆", "修改记忆"),
                                Triple("ⓘ", "信息", "消息信息"),
                                Triple("✕", "删除", "删除"))
                            Column(Modifier.heightIn(max = 220.dp)
                                .verticalScroll(rememberScrollState())) {
                                actions.forEach { (icon, short, label) ->
                                    Row(verticalAlignment =
                                        Alignment.CenterVertically,
                                        modifier = Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(9.dp))
                                            .clickable {
                                                transferIndex = null
                                                messageActionWork(label)
                                                messageActionReply(label)
                                                messageActionBranch(label)
                                            }
                                            .padding(horizontal = 8.dp,
                                                vertical = 6.dp)) {
                                        Text(icon, fontSize = 14.sp,
                                            color = if (label == "删除")
                                                Coral else Accent,
                                            modifier = Modifier.width(24.dp))
                                        Text(short, fontSize = 13.sp,
                                            color = if (label == "删除")
                                                Coral else Ink, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
            }



            // 实时通话不再大弹窗：流光玻璃胶囊浮在对话页（见 voiceCapsule）

            // 外观裁剪预览
            val dialogAppearanceCrop: @Composable () -> Unit = {
            // 外观裁剪预览：拖动滑杆调缩放/位置，保存才写入应用目录
            if (cropTarget != null && cropBitmap != null) {
                val target = cropTarget!!
                val bmp = cropBitmap!!
                Dialog(onDismissRequest = { cropTarget = null; cropBitmap = null }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(if ((target == "avatar" || target == "userAvatar")) "裁剪头像" else "裁剪背景",
                                color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            Box(
                                Modifier.fillMaxWidth()
                                    .aspectRatio(if ((target == "avatar" || target == "userAvatar")) 1f else 0.52f)
                                    .clip(if ((target == "avatar" || target == "userAvatar")) CircleShape
                                        else RoundedCornerShape(22.dp))
                                    .background(Color(0xFFE3F0FF))
                            ) {
                                Image(bmp.asImageBitmap(), contentDescription = "裁剪预览",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize().graphicsLayer {
                                        scaleX = cropZoom; scaleY = cropZoom
                                        translationX = cropOffsetX * 140f
                                        translationY = cropOffsetY * 140f
                                    })
                                if (target != "avatar" && target != "userAvatar" && wallpaperDim > 0f) {
                                    Box(Modifier.fillMaxSize().background(
                                        Color.Black.copy(alpha = wallpaperDim)))
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("缩放", color = Ink, fontSize = 14.sp,
                                    modifier = Modifier.width(48.dp))
                                Slider(value = cropZoom,
                                    onValueChange = { cropZoom = it },
                                    valueRange = 1f..3f,
                                    modifier = Modifier.weight(1f))
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("左右", color = Ink, fontSize = 14.sp,
                                    modifier = Modifier.width(48.dp))
                                Slider(value = cropOffsetX,
                                    onValueChange = { cropOffsetX = it },
                                    valueRange = -1f..1f,
                                    modifier = Modifier.weight(1f))
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("上下", color = Ink, fontSize = 14.sp,
                                    modifier = Modifier.width(48.dp))
                                Slider(value = cropOffsetY,
                                    onValueChange = { cropOffsetY = it },
                                    valueRange = -1f..1f,
                                    modifier = Modifier.weight(1f))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    cropTarget = null; cropBitmap = null
                                }, shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("取消", color = Ink)
                                }
                                Button(onClick = { saveAppearanceCrop() },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("保存")
                                }
                            }
                        }
                    }
                }
            }
            }
            // 超长上下文处理选择
            val dialogContextLimit: @Composable () -> Unit = {

            // 超长上下文到上限的选择：核心导入工作区作前导 / 重新新对话 / 继续截断
            if (showContextLimit) {
                Dialog(onDismissRequest = { showContextLimit = false }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Text("上下文到上限了", color = Ink,
                                fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            Text(
                                ContextBudget.usageText(msgs, model) +
                                    "。再聊下去旧内容会被截断。选一种接着办，输入框里的内容不会丢：",
                                color = SubInk, fontSize = 15.sp
                            )
                            Button(
                                onClick = {
                                    val preamble = ContextBudget.corePreamble(
                                        msgs, memories.map { it.text })
                                    val recent = msgs.filter {
                                        it.text.isNotBlank() &&
                                            it.role in listOf("user", "assistant")
                                    }.takeLast(12)
                                    val title = cleanTitle(
                                        msgs.lastOrNull { it.role == "user" }?.text
                                            ?: "超长对话核心")
                                    val page = WorkPage.create(
                                        id = nextWorkId(), title = title,
                                        context = listOf(preamble) + recent
                                    )
                                    workPages = (listOf(page) + workPages).take(50)
                                    store.saveWorkPages(workPages)
                                    // 新的工作区对话只带前导引用，不带整段旧对话
                                    msgs = listOf(preamble, Msg("assistant",
                                        "已把上一段对话核心导入工作区「" + title +
                                            "」，并引用为本对话前导。直接接着说就行。"))
                                    store.saveHistory(msgs)
                                    contextBypassChars = 0
                                    showContextLimit = false
                                    showSettings = false; showZoneChooser = false
                                    openWorkId = page.id; zone = "work"
                                    notice = "已导入工作区，前导已引用"
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Accent),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("核心导入工作区，引用为前导") }
                            OutlinedButton(
                                onClick = {
                                    newChatPage()
                                    contextBypassChars = 0
                                    showContextLimit = false
                                    transferIndex = null; activeWorkId = null
                                    openWorkId = null; showSettings = false
                                    zone = "chat"; showZoneChooser = true
                                    notice = "已开新对话（自动记忆保留）"
                                },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("重新一个新对话", color = Ink) }
                            OutlinedButton(
                                onClick = {
                                    contextBypassChars =
                                        ContextBudget.usageChars(msgs) +
                                            ContextBudget.limitChars(model) / 4
                                    showContextLimit = false
                                    notice = "继续本对话，超限的旧内容自动截断"
                                    send()
                                },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("继续本对话（自动截断旧内容）", color = Ink) }
                            Text("取消", color = SubInk, fontSize = 14.sp,
                                modifier = Modifier.clickable { showContextLimit = false }
                                    .padding(vertical = 4.dp))
                        }
                    }
                }
            }
            }
            // 首次启动三步引导：可跳过，设置→通用可重看；每步可直达对应页
            val dialogOnboarding: @Composable () -> Unit = {
            if (showOnboarding) {
                val steps = listOf(
                    Triple("① 先配一个模型",
                        "点顶部胶囊进模型配置：填接口地址和密钥，" +
                            "先拉模型列表选模型，再测能力。" +
                            "没配模型也能先逛，聊天办事要靠它。",
                        "去模型配置"),
                    Triple("② 权限用到再开",
                        "麦克风、悬浮窗、无障碍、后台保活都在" +
                            "设置→权限里，用到哪项开哪项，" +
                            "不用一次全开。",
                        "去权限页"),
                    Triple("③ 直接说话办事",
                        "打字、点麦克风说话，或喊「小欧小欧」。" +
                            "侧边栏能搜对话，长按消息可重发/复制，" +
                            "长按对话可导出。只有支付/扣费生成会先确认，其他直接执行，点停止立刻停。",
                        "开始用"))
                val step = onboardingStep.coerceIn(0, steps.lastIndex)
                Dialog(onDismissRequest = {
                    store.onboardingSeen = true; showOnboarding = false
                }) {
                    Surface(shape = RoundedCornerShape(28.dp),
                        color = Color.White,
                        modifier = Modifier.widthIn(max = 460.dp)) {
                        Column(Modifier.padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("欢迎用 Aperio（" + (step + 1) + "/3）",
                                color = SubInk, fontSize = 13.sp)
                            Text(steps[step].first, color = Ink,
                                fontSize = 19.sp, fontWeight = FontWeight.Bold)
                            Text(steps[step].second, color = SubInk,
                                fontSize = 15.sp)
                            Row(horizontalArrangement =
                                Arrangement.spacedBy(8.dp)) {
                                steps.indices.forEach { i ->
                                    Box(Modifier.weight(1f).height(4.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (i <= step) Accent
                                            else AccentLight.copy(alpha = 0.4f)))
                                }
                            }
                            Button(
                                onClick = {
                                    when (step) {
                                        0 -> {
                                            store.onboardingSeen = true
                                            showOnboarding = false
                                            settingsSection = "model"
                                            showSettings = true
                                        }
                                        1 -> {
                                            store.onboardingSeen = true
                                            showOnboarding = false
                                            settingsSection = "permissions"
                                            showSettings = true
                                        }
                                        else -> {
                                            store.onboardingSeen = true
                                            showOnboarding = false
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Accent),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth()
                                    .heightIn(min = 48.dp)
                            , contentPadding = PaddingValues(
                                horizontal = 8.dp, vertical = 6.dp)) {
                                Text(steps[step].third)
                            }
                            Row(horizontalArrangement =
                                Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth()) {
                                Text("跳过引导", color = SubInk,
                                    fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        store.onboardingSeen = true
                                        showOnboarding = false
                                    }.padding(6.dp))
                                if (step < steps.lastIndex) {
                                    Text("下一步 ›", color = Accent,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.clickable {
                                            onboardingStep = step + 1
                                        }.padding(6.dp))
                                }
                            }
                        }
                    }
                }
            }
            }
            // 扣费确认卡：只有可能扣费的生成图片/视频才弹（支付购买类保留确认），
            // 其他工具直接执行。语音发起的会自动接着听，说「确认」就行不用手点
            val dialogPendingConfirm: @Composable () -> Unit = {
            pending?.let { (tool, text) ->
                Dialog(onDismissRequest = { cancelPending() }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Text("确认执行（可能扣费）· ${tool.name}", color = Ink,
                                fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            Text(tool.describe(text), color = SubInk, fontSize = 15.sp)
                            if (tool.nameEn in listOf("generate_image",
                                    "generate_video")) {
                                Text("供应商剩余额度本机查不到（剩余未知），" +
                                    "这次生成可能扣额度或次数；" +
                                    "本机今天已确认生成 " +
                                    store.mediaGenTodayCount() +
                                    " 次（只记本机确认次数，" +
                                    "不代表供应商还剩多少）。",
                                    color = Coral, fontSize = 13.sp)
                            }
                            Text("120秒内无人确认将自动取消、未执行（默认拒绝）",
                                color = SubInk, fontSize = 13.sp)
                            if (voiceListening && !callActive) {
                                Text("🎙 正在听：" +
                                    voicePartial.ifBlank { "说「确认」执行，说「取消」作废" },
                                    color = Accent, fontSize = 14.sp)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { cancelPending() },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                                if (voiceListening && !callActive) {
                                    OutlinedButton(
                                        onClick = { cancelListening() },
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消聆听", color = Ink) }
                                } else {
                                    OutlinedButton(
                                        onClick = { startVoice() },
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("🎙 说确认", color = Ink) }
                                }
                                Button(
                                    onClick = { executePending() },
                                    colors = ButtonDefaults.buttonColors(containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("执行") }
                            }
                        }
                    }
                }
            }
            }
            dialogZoneChooser()
            dialogChatPageMenu()
            dialogChatRename()
            dialogChatDelete()
            dialogWorkList()
            dialogShortcutAdd()
            dialogScriptEditor()
            dialogPluginDelete()
            dialogClearAccount()
            dialogMemoryDelete()
            dialogClearMemories()
            dialogBrowser()
            dialogModelMenu()
            dialogProviderPicker()
            dialogProviderCreate()
            dialogProfileDelete()
            dialogRestoreConfirm()
            dialogFavorites()
            dialogMessageActions()
            dialogAppearanceCrop()
            dialogContextLimit()
            dialogPendingConfirm()
            dialogOnboarding()
            // 上次异常退出：启动读一次、只弹一次（重组不重复弹）；
            // 可导出到下载/复制，关闭并清除后不再提示
            crashSummary?.let { summary ->
                Dialog(onDismissRequest = { crashSummary = null }) {
                    Surface(shape = RoundedCornerShape(28.dp),
                        color = Color.White,
                        modifier = Modifier.widthIn(max = 560.dp)) {
                        Column(
                            Modifier.verticalScroll(rememberScrollState())
                                .padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Text("上次异常退出", color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            Text(summary, color = SubInk, fontSize = 14.sp)
                            Text("把异常日志导出或复制发给开发者，能定位" +
                                "崩溃原因；日志只在本机，不自动上传。",
                                color = SubInk, fontSize = 13.sp)
                            if (crashActionResult.isNotEmpty()) {
                                Text(crashActionResult, color = Accent,
                                    fontSize = 13.sp)
                            }
                            Row(horizontalArrangement =
                                Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        AppExecutors.launch {
                                            val msg = exportCrashLog()
                                            runOnUiThread {
                                                crashActionResult = msg
                                            }
                                        }
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 44.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 6.dp)
                                ) { Text("导出到下载", color = Ink) }
                                OutlinedButton(
                                    onClick = {
                                        val sensitive = copyClip(
                                            runCatching {
                                                CrashLog.exportText(
                                                    this@MainActivity)
                                            }.getOrDefault(summary))
                                        crashActionResult = "已复制异常日志" +
                                            if (sensitive)
                                                "（含敏感内容，已标记敏感）"
                                            else ""
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 44.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 6.dp)
                                ) { Text("复制日志", color = Ink) }
                            }
                            Row(horizontalArrangement =
                                Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { crashSummary = null },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 44.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 6.dp)
                                ) { Text("稍后再说", color = Ink) }
                                Button(
                                    onClick = {
                                        runCatching {
                                            CrashLog.clear(this@MainActivity)
                                        }
                                        crashSummary = null
                                        crashActionResult = ""
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 44.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 6.dp)
                                ) { Text("关闭并清除") }
                            }
                        }
                    }
                }
            }
        }
    }

    // 桌面小组件分区：原 settingsContent 内 val lambda，抽独立成员函数减小方法体积；
    // 快捷编辑状态经 with(s) 写同一批 AppState 状态，语义不变。
    @OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
    @Composable
    private fun ColumnScope.settingsWidgetSection(s: AppState) {
        with(s) {
            if (settingsSection == "widget") {
            SectionCard("桌面小组件", "",
                listOf(Color.White.copy(alpha = 0.92f), Color(0xFFD6EBFF))) {
            Text("长按桌面空白处 → 小组件 → 找到 Aperio 添加。" +
                "小组件上可直接输入文字、打开 AP、说话、圈选翻译，",
                color = SubInk, fontSize = 13.sp)
            Text("下面一排是快捷指令，可编辑：应用、脚本或一句命令，" +
                "前 4 个显示在桌面，改完自动刷新。",
                color = SubInk, fontSize = 13.sp)
            if (shortcuts.isEmpty()) {
                Text("暂无快捷，点下面添加第一个",
                    color = SubInk, fontSize = 13.sp)
            } else {
                for ((i, sc) in shortcuts.take(4).withIndex()) {
                    Row(verticalAlignment =
                        Alignment.CenterVertically) {
                        Text((i + 1).toString() + ". " + sc.title,
                            color = Ink, fontSize = 14.sp,
                            modifier = Modifier.weight(1f))
                        Text(when (sc.kind) {
                            "app" -> "应用"
                            "script" -> "脚本"
                            else -> "命令"
                        }, color = SubInk, fontSize = 12.sp)
                        Text("编辑", color = Accent,
                            fontSize = 14.sp,
                            modifier = Modifier.clickable {
                                shortcutEdit = sc
                                shortcutKind = sc.kind
                                shortcutTitle = sc.title
                                shortcutTarget = sc.target
                                shortcutArg = sc.arg
                                shortcutQuery = ""
                                showShortcutAdd = true
                            }.padding(horizontal = 12.dp,
                                vertical = 8.dp))
                    }
                }
                if (shortcuts.size > 4) {
                    Text("还有 " + (shortcuts.size - 4) +
                        " 个在侧边栏，排序靠前的上桌面",
                        color = SubInk, fontSize = 12.sp)
                }
            }
            Row(horizontalArrangement =
                Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    shortcutEdit = null
                    shortcutKind = "command"
                    shortcutTitle = ""; shortcutTarget = ""
                    shortcutArg = ""; shortcutQuery = ""
                    showShortcutAdd = true
                }, shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1f)
                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                    Text("＋ 添加快捷", color = Ink)
                }
                OutlinedButton(onClick = {
                    DesktopWidget.refresh(this@MainActivity)
                    notice = "已刷新桌面小组件（没添加时先长按桌面添加）"
                }, shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1f)
                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                    Text("刷新小组件", color = Ink)
                }
            }
            }
            }
        }
    }

    /** Dialog 内 notice 共用条：弹窗是独立窗口，主界面胶囊被挡住，
     *  主要弹窗（模型窗/顶胶囊选模型）顶部共用这一条，点一下关。 */
    @Composable
    private fun noticeInDialog(s: AppState) {
        with(s) {
            if (notice.isNotEmpty()) {
                Text(notice, color = Color.White, fontSize = 13.sp,
                    modifier = Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xE62E3A4A))
                        .clickable { notice = "" }
                        .padding(horizontal = 14.dp, vertical = 9.dp))
            }
        }
    }

    // 模型页流光玻璃窗口：供应商/模型/参数/本地模型分窗口，
    // 主页面只留当前摘要和供应商入口，不再把所有配置塞一页翻。
    // 窗口外壳：半透明流光渐变 + 细白边 + 大圆角，内容区自己滚动。
    @Composable
    private fun ModelGlassWindow(
        title: String, subtitle: String, onClose: () -> Unit,
        content: @Composable ColumnScope.() -> Unit
    ) {
        Dialog(onDismissRequest = onClose,
            properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Box(Modifier.fillMaxSize().padding(horizontal = 14.dp,
                vertical = 24.dp), contentAlignment = Alignment.Center) {
                Column(
                    Modifier.widthIn(max = 620.dp).fillMaxWidth()
                        .heightIn(max = 820.dp)
                        .shadow(12.dp, RoundedCornerShape(28.dp))
                        .clip(RoundedCornerShape(28.dp))
                        .background(ModelGlassBrush)
                        .border(1.dp, Color.White.copy(alpha = 0.95f),
                            RoundedCornerShape(28.dp))
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(title, color = Ink, fontSize = 19.sp,
                                fontWeight = FontWeight.Bold, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                            if (subtitle.isNotEmpty()) {
                                Text(subtitle, color = SubInk, fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Box(
                            Modifier.size(34.dp).clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.85f))
                                .border(1.dp, AccentLight, CircleShape)
                                .clickable { onClose() },
                            contentAlignment = Alignment.Center
                        ) {
                            Text("✕", color = Ink, fontSize = 15.sp,
                                fontWeight = FontWeight.Bold)
                        }
                    }
                    Column(
                        Modifier.fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) { content() }
                }
            }
        }
    }

    // 功能模型绑定区：翻译/看图/总结/选工具各指定一份配置，
    // 不用每次手动切当前模型。点一行展开选「自动」或任一配置；
    // 不合格的显示原因、点了明说未绑定；绑定失效（配置被删/
    // 没密钥/能力不合）行上明说并显示退回自动选的结果。
    @Composable
    private fun ColumnScope.modelRolesSection(s: AppState) {
        with(s) {
            modelRoleTick // 读变更计数，绑定改完重组刷新解析
            Column(
                Modifier.fillMaxWidth()
                    .shadow(3.dp, RoundedCornerShape(20.dp))
                    .clip(RoundedCornerShape(20.dp))
                    .background(ModelGlassBrush)
                    .border(1.dp, Color.White.copy(alpha = 0.95f),
                        RoundedCornerShape(20.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text("功能模型", color = Ink, fontSize = 15.sp,
                    fontWeight = FontWeight.Bold)
                for (role in ModelRole.values()) {
                    val res = store.resolveModelRole(role)
                    val boundId = store.modelRoleBindings()[role]
                    val expanded = modelRolePicker == role
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable {
                                modelRolePicker =
                                    if (expanded) null else role
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(role.label + " · " + when {
                                    boundId.isNullOrBlank() -> "自动"
                                    res.source ==
                                        ModelRoles.Source.BOUND ->
                                        "已绑定"
                                    else -> "绑定失效"
                                },
                                color = Ink, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold)
                            Text(res.statusText().removePrefix(
                                    role.label + "模型："),
                                color = if (res.candidate == null)
                                    Coral else SubInk,
                                fontSize = 12.sp, maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                        }
                        Text(if (expanded) "▴" else "›",
                            color = SubInk, fontSize = 18.sp)
                    }
                    if (expanded) {
                        if (!boundId.isNullOrBlank() &&
                            profiles.none { it.id == boundId }) {
                            Text("绑定的配置已不存在（可能被删了），" +
                                "选自动或重新绑定",
                                color = Coral, fontSize = 12.sp,
                                modifier = Modifier.padding(
                                    start = 10.dp, bottom = 4.dp))
                        }
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.White.copy(
                                    alpha = 0.75f))
                                .clickable {
                                    val err = store.setModelRoleBinding(
                                        role, null)
                                    if (err != null) notice = err
                                    else {
                                        modelRoleTick++
                                        modelRolePicker = null
                                        notice = role.label +
                                            "已改回自动选：" +
                                            store.resolveModelRole(role)
                                                .statusText()
                                    }
                                }
                                .padding(horizontal = 10.dp,
                                    vertical = 7.dp),
                            verticalAlignment =
                                Alignment.CenterVertically
                        ) {
                            Text("自动", color = Ink, fontSize = 14.sp,
                                modifier = Modifier.weight(1f))
                            if (boundId.isNullOrBlank())
                                Text("● 当前", color =
                                    Color(0xFF1E9E57), fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold)
                        }
                        for (prof in profiles) {
                            val cand = RoleCandidate(prof.id,
                                prof.name, prof.baseUrl, prof.model,
                                store.profileHasKey(prof.id),
                                prof.caps.chat, prof.caps.tools,
                                prof.caps.vision)
                            val why = ModelRoles.ineligibleReason(
                                role, cand)
                            val selected = boundId == prof.id
                            Spacer(Modifier.height(4.dp))
                            Row(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color.White.copy(
                                        alpha = 0.75f))
                                    .border(1.dp, if (selected)
                                        Color(0xFF1E9E57)
                                        else Color.Transparent,
                                        RoundedCornerShape(12.dp))
                                    .clickable {
                                        if (why.isNotEmpty()) {
                                            notice = why + "，未绑定"
                                        } else {
                                            val err = store
                                                .setModelRoleBinding(
                                                    role, prof.id)
                                            if (err != null)
                                                notice = err
                                            else {
                                                modelRoleTick++
                                                modelRolePicker = null
                                                notice = role.label +
                                                    "已绑定「" +
                                                    prof.model.ifBlank {
                                                        prof.name } + "」"
                                            }
                                        }
                                    }
                                    .padding(horizontal = 10.dp,
                                        vertical = 7.dp),
                                verticalAlignment =
                                    Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(prof.model.ifBlank {
                                            prof.name } +
                                        if (prof.id ==
                                            currentProfileId)
                                            "（当前模型）" else "",
                                        color = if (why.isEmpty())
                                            Ink else SubInk,
                                        fontSize = 14.sp, maxLines = 1,
                                        overflow =
                                            TextOverflow.Ellipsis)
                                    Text(if (why.isNotEmpty()) why
                                        else prof.name,
                                        color = if (why.isNotEmpty())
                                            Coral else SubInk,
                                        fontSize = 11.sp, maxLines = 2)
                                }
                                if (selected)
                                    Text("● 已绑", color =
                                        Color(0xFF1E9E57),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold)
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                    }
                    if (role != ModelRole.values().last()) {
                        Box(Modifier.fillMaxWidth().height(1.dp)
                            .background(AccentLight.copy(
                                alpha = 0.6f)))
                    }
                }
            }
        }
    }

    // 模型主页面：当前摘要卡 + 供应商窗口入口 + 添加供应商/本地模型，
    // 一屏看完；每个供应商的模型、参数都在各自窗口里。
    @Composable
    private fun ColumnScope.modelProviderWindows(s: AppState) {
        with(s) {
            if (settingsSection != "model") return
            val cur = profiles.firstOrNull { it.id == currentProfileId }
            val curProvider = ModelPresets.providerOf(profileName, base)
            // 当前摘要窗口
            Column(
                Modifier.fillMaxWidth()
                    .shadow(4.dp, RoundedCornerShape(22.dp))
                    .clip(RoundedCornerShape(22.dp))
                    .background(ModelGlassBrush)
                    .border(1.dp, Color.White.copy(alpha = 0.95f),
                        RoundedCornerShape(22.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(42.dp).clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.9f))
                            .border(1.dp, AccentLight, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(ModelPresets.iconOf(curProvider), color = Ink,
                            fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(when {
                                useMuse -> "Muse 网页"
                                useLocal -> localName.ifBlank { "本地模型" }
                                else -> model.ifBlank { "未填模型" }
                            },
                            color = Ink, fontSize = 16.sp,
                            fontWeight = FontWeight.Bold, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        Text(when {
                                useMuse -> "当前激活 · 网页版"
                                useLocal -> "当前激活 · 本地模型"
                                else -> "当前激活 · " + curProvider +
                                    " · 思考" + ThinkingLevel.label(thinking)
                            },
                            color = SubInk, fontSize = 12.sp, maxLines = 1)
                    }
                    Text("●", color = Color(0xFF1E9E57), fontSize = 14.sp)
                }
                if (!useMuse && !useLocal && cur != null) {
                    if (cur.caps.checked) {
                        CapabilityChips(cur.caps.badges(), prefix = "实测")
                        Text(if (cur.caps.contextTokens > 0)
                            "上下文 " + ModelCapabilities
                                .contextText(cur.caps.contextTokens)
                            else "上下文 接口没给，点测能力再读",
                            color = SubInk, fontSize = 11.sp)
                        val (curAge, curStale) = capsAgeText(cur.caps)
                        if (curAge.isNotEmpty()) Text(curAge,
                            color = if (curStale) Coral else SubInk,
                            fontSize = 11.sp,
                            fontWeight = if (curStale) FontWeight.Bold
                                else FontWeight.Normal)
                    } else {
                        CapabilityChips(ModelToolSupport.guessBadges(
                            cur.baseUrl, cur.model), prefix = "预计")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { showModelEditWindow = true },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Accent),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                        contentPadding = PaddingValues(
                            horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text("⚙ 参数编辑", fontSize = 14.sp,
                            fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        onClick = {
                            if (modelTestBusyId.isNotEmpty()) stopModelTest()
                            else testModelConfig()
                        },
                        enabled = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                        contentPadding = PaddingValues(
                            horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(if (modelTestBusyId.isNotEmpty())
                            "停止检测" else "◎ 测能力",
                            color = Accent, fontSize = 14.sp,
                            fontWeight = FontWeight.Bold)
                    }
                }
                if (modelTestResult.isNotEmpty()) {
                    Text(modelTestResult, fontSize = 12.sp, maxLines = 5,
                        fontWeight = FontWeight.Bold,
                        color = when {
                            modelTestResult.startsWith("✓") ->
                                Color(0xFF1E9E57)
                            modelTestResult.startsWith("✕") ->
                                Color(0xFFD93A2B)
                            else -> Accent
                        })
                }
            }
            modelRolesSection(s)
            // 供应商窗口入口：一家一个玻璃行，点开看它下面的模型
            val providers = profiles.groupBy {
                ModelPresets.providerOf(it.name, it.baseUrl) }
            providers.forEach { (prov, list) ->
                val hasCurrent = list.any { it.id == currentProfileId }
                Row(
                    Modifier.fillMaxWidth()
                        .shadow(3.dp, RoundedCornerShape(20.dp))
                        .clip(RoundedCornerShape(20.dp))
                        .background(ModelGlassBrush)
                        .border(1.dp, if (hasCurrent) Accent
                            else Color.White.copy(alpha = 0.95f),
                            RoundedCornerShape(20.dp))
                        .clickable { modelProviderWindow = prov }
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(40.dp).clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.9f))
                            .border(1.dp, AccentLight, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(ModelPresets.iconOf(prov), color = Ink,
                            fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(prov + " · " + list.size + " 个模型",
                            color = Ink, fontSize = 15.sp,
                            fontWeight = FontWeight.Bold, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        Text(list.joinToString("、") {
                                it.model.ifBlank { it.name } },
                            color = SubInk, fontSize = 12.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                    if (hasCurrent) {
                        Text("当前激活", color = Color(0xFF1E9E57),
                            fontSize = 11.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .border(1.dp,
                                    Color(0xFF1E9E57).copy(alpha = 0.55f),
                                    RoundedCornerShape(999.dp))
                                .padding(horizontal = 8.dp, vertical = 2.dp))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text("›", color = SubInk, fontSize = 22.sp)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        if (busy) notice = "正忙着，先点停止再添加供应商"
                        else showProviderPicker = true
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Accent),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 42.dp),
                    contentPadding = PaddingValues(
                        horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text("＋ 添加供应商", fontSize = 15.sp,
                        fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = { showLocalModelWindow = true },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 42.dp),
                    contentPadding = PaddingValues(
                        horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text("本地模型 ›", color = Accent, fontSize = 15.sp,
                        fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    // 供应商窗口：这家下面的模型逐个列，切换/测能力/编辑/复制/删除
    // 都在这窗口里；添加模型=复制这家一份（含密钥）再改模型 ID。
    @Composable
    private fun modelProviderWindowDialog(s: AppState) {
        with(s) {
            val prov = modelProviderWindow ?: return
            val list = profiles.filter {
                ModelPresets.providerOf(it.name, it.baseUrl) == prov }
            LaunchedEffect(prov, list.isEmpty()) {
                if (list.isEmpty()) modelProviderWindow = null
            }
            if (list.isEmpty()) return
            ModelGlassWindow(
                title = ModelPresets.iconOf(prov) + " " + prov +
                    " · " + list.size + " 个模型",
                subtitle = "点「切换」激活，参数点「编辑」进窗口改",
                onClose = { modelProviderWindow = null }
            ) {
                noticeInDialog(s)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (busy) {
                                notice = "正忙着，先点停止再添加模型"
                            } else {
                                val dup = store.duplicateProfile(list.first().id)
                                if (dup == null) {
                                    notice = "模型配置已满 20 份，先删一份再添加"
                                } else {
                                    store.useLocalModel = false
                                    store.useMuseModel = false
                                    refreshModelState()
                                    showModelEditWindow = true
                                    notice = "已复制「" + prov +
                                        "」一份（含密钥），改模型 ID 后保存"
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Accent),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                        contentPadding = PaddingValues(
                            horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text("＋ 添加模型", fontSize = 14.sp,
                            fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        onClick = {
                            if (modelTestBusyId.isNotEmpty()) stopModelTest()
                            else testAllModelConfigs(list)
                        },
                        enabled = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                        contentPadding = PaddingValues(
                            horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(if (modelTestBusyId.isNotEmpty())
                            "停止测试" else "◎ 测试全部",
                            color = Accent, fontSize = 14.sp,
                            fontWeight = FontWeight.Bold)
                    }
                }
                if (modelTestResult.isNotEmpty()) {
                    Text(modelTestResult, fontSize = 12.sp, maxLines = 5,
                        fontWeight = FontWeight.Bold,
                        color = when {
                            modelTestResult.startsWith("✓") ->
                                Color(0xFF1E9E57)
                            modelTestResult.startsWith("✕") ->
                                Color(0xFFD93A2B)
                            else -> Accent
                        })
                }
                if (modelTestAllResults.isNotEmpty()) {
                    Column(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White.copy(alpha = 0.75f))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text("测试全部耗时排序（快 → 慢）", color = Ink,
                            fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        modelTestAllResults.forEachIndexed { i, r ->
                            Text((i + 1).toString() + ". " + r.first +
                                "　" + r.second + "　" +
                                if (r.third > 0)
                                    if (r.third < 1000)
                                        r.third.toString() + "毫秒"
                                    else String.format(
                                        java.util.Locale.CHINA,
                                        "%.1f秒", r.third / 1000.0)
                                else "未测出耗时",
                                color = if (r.second.startsWith("✓"))
                                    Color(0xFF1E9E57) else Coral,
                                fontSize = 12.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                list.forEach { prof ->
                    val isCurrent = prof.id == currentProfileId &&
                        !useLocal && !useMuse
                    Column(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color.White.copy(alpha = 0.78f))
                            .border(1.dp, when {
                                modelTestBusyId == prof.id -> Accent
                                isCurrent -> Color(0xFF1E9E57)
                                prof.testState == "fail" -> Color(0xFFD93A2B)
                                else -> AccentLight
                            }, RoundedCornerShape(18.dp))
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(prof.model.ifBlank { "未填模型" },
                                color = Ink, fontSize = 15.sp,
                                fontWeight = FontWeight.Bold, maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f))
                            if (isCurrent) {
                                Text("● 当前激活", color = Color(0xFF1E9E57),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .border(1.dp,
                                            Color(0xFF1E9E57)
                                                .copy(alpha = 0.55f),
                                            RoundedCornerShape(999.dp))
                                        .padding(horizontal = 8.dp,
                                            vertical = 2.dp))
                            }
                        }
                        Text(prof.name + " · 思考" +
                            ThinkingLevel.label(prof.thinking),
                            color = SubInk, fontSize = 12.sp, maxLines = 1)
                        if (prof.caps.checked) {
                            CapabilityChips(prof.caps.badges(),
                                prefix = "实测")
                            Text(if (prof.caps.contextTokens > 0)
                                "上下文 " + ModelCapabilities
                                    .contextText(prof.caps.contextTokens)
                                else "上下文 接口没给，点测能力再读",
                                color = SubInk, fontSize = 11.sp)
                            val (profAge, profStale) = capsAgeText(prof.caps)
                            if (profAge.isNotEmpty()) Text(profAge,
                                color = if (profStale) Coral else SubInk,
                                fontSize = 11.sp,
                                fontWeight = if (profStale) FontWeight.Bold
                                    else FontWeight.Normal)
                            modelTestLatencyMs[prof.id]?.let { ms ->
                                Text("上次测试耗时 " +
                                    if (ms < 1000) ms.toString() + " 毫秒"
                                    else String.format(
                                        java.util.Locale.CHINA,
                                        "%.1f 秒", ms / 1000.0),
                                    color = SubInk, fontSize = 11.sp)
                            }
                        } else {
                            CapabilityChips(ModelToolSupport.guessBadges(
                                prof.baseUrl, prof.model), prefix = "预计")
                        }
                        val testTime = if (prof.testAt > 0)
                            java.text.SimpleDateFormat("M月d日 HH:mm:ss",
                                java.util.Locale.CHINA)
                                .format(java.util.Date(prof.testAt)) else ""
                        Text(
                            when {
                                modelTestBusyId == prof.id ->
                                    "● 测试中…正在真发请求验证"
                                prof.testState == "ok" -> "✓ 成功 · " +
                                    testTime + if (prof.testMsg.isNotEmpty())
                                        "：" + prof.testMsg else ""
                                prof.testState == "fail" -> "✕ 失败 · " +
                                    testTime + if (prof.testMsg.isNotEmpty())
                                        "：" + prof.testMsg else ""
                                else -> "○ 还没检测"
                            },
                            color = when {
                                modelTestBusyId == prof.id -> Accent
                                prof.testState == "ok" -> Color(0xFF1E9E57)
                                prof.testState == "fail" -> Color(0xFFD93A2B)
                                else -> SubInk
                            },
                            fontSize = 12.sp, maxLines = 2,
                            fontWeight = if (prof.testState.isNotEmpty())
                                FontWeight.Bold else FontWeight.Normal)
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (!isCurrent) {
                                Text("切换", color = Accent, fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable {
                                        if (busy) {
                                            notice = "正忙着，先点停止再切换模型"
                                        } else if (store.switchProfile(
                                                prof.id)) {
                                            store.useLocalModel = false
                                            store.useMuseModel = false
                                            refreshModelState()
                                            notice = "已切换到「" +
                                                prof.model.ifBlank { prof.name } +
                                                "」"
                                        }
                                    }.padding(horizontal = 9.dp,
                                        vertical = 6.dp))
                            }
                            Text(if (modelTestBusyId == prof.id)
                                "停止" else "测能力",
                                color = Accent, fontSize = 14.sp,
                                modifier = Modifier.clickable {
                                    if (modelTestBusyId == prof.id)
                                        stopModelTest()
                                    else if (modelTestBusyId.isEmpty())
                                        testModelConfig(prof)
                                    else notice = "正在检测另一个模型，先点停止"
                                }.padding(horizontal = 9.dp, vertical = 6.dp))
                            Text("编辑", color = Accent, fontSize = 14.sp,
                                modifier = Modifier.clickable {
                                    if (busy) {
                                        notice = "正忙着，先点停止再编辑模型"
                                    } else {
                                        if (prof.id != currentProfileId &&
                                            store.switchProfile(prof.id)) {
                                            store.useLocalModel = false
                                            store.useMuseModel = false
                                            refreshModelState()
                                            notice = "已切到「" +
                                                prof.model.ifBlank { prof.name } +
                                                "」，在窗口里改参数"
                                        }
                                        showModelEditWindow = true
                                    }
                                }.padding(horizontal = 9.dp, vertical = 6.dp))
                            Text("复制", color = Accent, fontSize = 14.sp,
                                modifier = Modifier.clickable {
                                    if (busy) {
                                        notice = "正忙着，先点停止再复制模型"
                                    } else {
                                        val dup = store.duplicateProfile(prof.id)
                                        if (dup == null) {
                                            notice = "模型配置已满 20 份，先删一份再复制"
                                        } else {
                                            store.useLocalModel = false
                                            store.useMuseModel = false
                                            refreshModelState()
                                            notice = "已复制为「" + dup.name +
                                                "」并切换过去，改完记得保存"
                                        }
                                    }
                                }.padding(horizontal = 9.dp, vertical = 6.dp))
                            Text("删除", color = Coral, fontSize = 14.sp,
                                modifier = Modifier.clickable {
                                    if (profiles.size <= 1) {
                                        notice = "至少保留一个模型配置，不能删"
                                    } else profileToDelete = prof
                                }.padding(horizontal = 9.dp, vertical = 6.dp))
                        }
                    }
                }
            }
        }
    }

    // 参数编辑窗口：接口/密钥/①拉列表选模型/②检测能力/保存都在这窗口，
    // 表单本体仍是 settingsContent 里的 settingsModelCurrent+Save。
    @Composable
    private fun modelEditWindowDialog(
        s: AppState, content: @Composable ColumnScope.() -> Unit
    ) {
        with(s) {
            if (!showModelEditWindow) return
            ModelGlassWindow(
                title = "⚙ 参数 · " + profileName,
                subtitle = model.ifBlank { "未填模型" } + " · " +
                    ModelPresets.providerOf(profileName, base),
                onClose = { closeModelEditWindow() }
            ) { noticeInDialog(s); content() }
        }
    }

    // 本地模型窗口：下载/选用/删除/导入都在这窗口，不占模型主页。
    @Composable
    private fun modelLocalWindowDialog(
        s: AppState, content: @Composable ColumnScope.() -> Unit
    ) {
        with(s) {
            if (!showLocalModelWindow) return
            ModelGlassWindow(
                title = "本地模型",
                subtitle = "下载后断网可用 · 不支持工具调用",
                onClose = { showLocalModelWindow = false }
            ) { noticeInDialog(s); content() }
        }
    }

    // 设置页按分区拆小函数（ColumnScope），模型区再按卡拆；
    // settingsMid(s) 仍在原位置调用（应用接入之后、日志之前）。
    @OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
    @Composable
    private fun settingsContent(s: AppState) {
        with(s) {
            // 设置标题与返回
            val settingsHeader: @Composable ColumnScope.() -> Unit = {
                            Text(
                                when (settingsSection) {
                                    "model" -> "模型配置"
                                    "permissions" -> "权限"
                                    "terminal" -> "手机终端"
                                    "device" -> "设备空间"
                                    "scripts" -> "脚本与包"
                                    "widget" -> "桌面小组件"
                                    "appaccess" -> "应用接入"
                                    "appearance" -> "外观"
                                    "general" -> "通用"
                                    "memory" -> "记忆"
                                    "account" -> "账号"
                                    "backup" -> "备份"
                                    "log" -> "日志"
                                    "about" -> "关于"
                                    else -> "设置"
                                },
                                color = Ink, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                            // 设置列表式：一行一项、分组清楚、点进子页
                            if (settingsSection != "settings") {
                                Text("‹ 设置", color = Accent, fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable {
                                        settingsSection = "settings"
                                    }.padding(vertical = 4.dp))
                            }
            }
            // 设置列表
            val settingsList: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "settings") {
                                listOf(
                                    "常用" to listOf(
                                        Triple("appearance", "外观", if (listOf("all", "chat", "sidebar", "settings", "avatar", "userAvatar")
                                            .any { store.appearanceFile(it) != null }) "自定义" else when (theme) { "cream" -> "奶油"; "mint" -> "薄荷"; "pink" -> "粉"; else -> "浅蓝" }),
                                        Triple("general", "通用", ""),
                                        Triple("memory", "记忆",
                                            if (autoMemoryOn) "开" else "关"),
                                        Triple("appaccess", "应用接入",
                                            connectedApps.size.toString() + " 个"),
                                        Triple("permissions", "权限", ""),
                                        Triple("terminal", "手机终端",
                                            if (terminalMode == "termux") "Termux" else "内置"),
                                        Triple("scripts", "脚本与包", ""),
                                        Triple("widget", "桌面小组件",
                                            shortcuts.size.toString() + " 个快捷")
                                    ),
                                    "账号与备份" to listOf(
                                        Triple("account", "账号", ""),
                                        Triple("backup", "备份", "")
                                    ),
                                    "其他" to listOf(
                                        Triple("log", "日志", ""),
                                        Triple("about", "关于", appVersionText())
                                    )
                                ).forEach { (group, rows) ->
                                  androidx.compose.runtime.key(group) {
                                    // 分组可收缩：常用/账号默认展开，其他默认收起，状态记住
                                    var groupExpanded by remember(group) {
                                        mutableStateOf(store.sectionExpanded(
                                            "settings_group_" + group, group != "其他"))
                                    }
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(999.dp))
                                            .clickable {
                                                groupExpanded = !groupExpanded
                                                store.setSectionExpanded(
                                                    "settings_group_" + group,
                                                    groupExpanded)
                                            }
                                            .padding(horizontal = 6.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(group, color = SubInk, fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.weight(1f))
                                        Text(if (groupExpanded) "收起 ⌄" else "展开 ›",
                                            color = Accent, fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold)
                                    }
                                    AnimatedVisibility(
                                        visible = groupExpanded,
                                        enter = expandVertically() + fadeIn(),
                                        exit = shrinkVertically() + fadeOut()
                                    ) {
                                    Column(
                                        Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(18.dp))
                                            .background(Color.White.copy(alpha = 0.88f))
                                            .border(1.dp,
                                                Color.White.copy(alpha = 0.95f),
                                                RoundedCornerShape(18.dp))
                                    ) {
                                        rows.forEachIndexed { idx, (id, label, value) ->
                                            if (idx > 0) Box(
                                                Modifier.fillMaxWidth()
                                                    .padding(start = 52.dp)
                                                    .height(1.dp)
                                                    .background(Color(0xFFE3EAF2)))
                                            Row(
                                                Modifier.fillMaxWidth()
                                                    .clickable { settingsSection = id }
                                                    .padding(horizontal = 12.dp,
                                                        vertical = 10.dp),
                                                verticalAlignment =
                                                    Alignment.CenterVertically
                                            ) {
                                                NavBadge(id)
                                                Spacer(Modifier.width(10.dp))
                                                Text(label, color = Ink, fontSize = 15.sp,
                                                    modifier = Modifier.weight(1f))
                                                if (value.isNotEmpty()) {
                                                    Text(value, color = SubInk,
                                                        fontSize = 13.sp)
                                                    Spacer(Modifier.width(6.dp))
                                                }
                                                Text("›", color = SubInk, fontSize = 20.sp)
                                            }
                                        }
                                    }
                                    }
                                  }
                                }
                            }
            }
            // 模型区主页：当前摘要 + 供应商窗口入口（窗口本体在
            // modelProviderWindows / modelProviderWindowDialog 独立函数）
            val settingsModelProfiles: @Composable ColumnScope.() -> Unit = {
                modelProviderWindows(s)
            }
            // 模型区：参数编辑窗口表单（紧凑：先拉模型列表选模型，再检测能力）
            val settingsModelCurrent: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "model") {
                            Column(verticalArrangement =
                                Arrangement.spacedBy(6.dp)) {
                            CompactModelField("接口地址（OpenAI 兼容）", base,
                                { base = it; cancelModelListFetch(); stopModelAvailCheck()
                                    modelList = emptyList()
                                    modelContexts = emptyMap()
                                    showModelListWindow = false
                                    modelAvail = emptyMap()
                                    modelTestResult = "" },
                                placeholder = "https://…")
                            CompactModelField("API 密钥（加密存）", key,
                                { key = it; cancelModelListFetch(); stopModelAvailCheck()
                                    modelList = emptyList()
                                    modelContexts = emptyMap()
                                    showModelListWindow = false
                                    modelAvail = emptyMap()
                                    modelTestResult = "" },
                                password = true,
                                placeholder = "填好密钥先拉模型列表")
                            // 顺序：①拉列表选模型 ②检测能力，不要反过来
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        if (modelListBusy) {
                                            cancelModelListFetch()
                                            modelTestResult = "已停止拉取模型列表"
                                        } else {
                                            showModelListWindow = true
                                            if (modelList.isEmpty())
                                                fetchModelList()
                                        }
                                    },
                                    enabled = true,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Accent),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 42.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text(if (modelListBusy) "停止拉取"
                                        else if (modelList.isNotEmpty())
                                            "① 选择模型"
                                        else "① 拉取模型列表",
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1)
                                }
                                OutlinedButton(
                                    onClick = {
                                        if (modelTestBusyId.isNotEmpty())
                                            stopModelTest()
                                        else testModelConfig()
                                    },
                                    enabled = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 42.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text(if (modelTestBusyId.isNotEmpty())
                                        "停止检测" else "② 检测能力",
                                        color = Accent, fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1)
                                }
                            }
                            // 状态条：拉取/检测结果或下一步提示
                            run {
                                val cur = profiles.firstOrNull {
                                    it.id == currentProfileId }
                                val testing = modelTestBusyId ==
                                    currentProfileId
                                val state = if (testing) "testing"
                                    else cur?.testState ?: ""
                                val bannerText = when {
                                    testing -> "● 检测中…正在逐项实测"
                                    modelTestResult.isNotEmpty() ->
                                        modelTestResult
                                    state == "ok" -> "✓ 成功 · " +
                                        java.text.SimpleDateFormat(
                                            "M月d日 HH:mm:ss",
                                            java.util.Locale.CHINA).format(
                                            java.util.Date(cur!!.testAt)) +
                                        if (cur.testMsg.isNotEmpty())
                                            "：" + cur.testMsg else ""
                                    state == "fail" -> "✕ 失败 · " +
                                        java.text.SimpleDateFormat(
                                            "M月d日 HH:mm:ss",
                                            java.util.Locale.CHINA).format(
                                            java.util.Date(cur!!.testAt)) +
                                        if (cur.testMsg.isNotEmpty())
                                            "：" + cur.testMsg else ""
                                    else -> "先点①拉列表选模型，再点②检测能力"
                                }
                                val bannerColor = when {
                                    bannerText.startsWith("✓") ->
                                        Color(0xFF1E9E57)
                                    bannerText.startsWith("✕") ||
                                        bannerText.startsWith("失败") ->
                                        Color(0xFFD93A2B)
                                    testing || modelListBusy -> Accent
                                    else -> SubInk
                                }
                                Box(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(
                                            bannerColor.copy(alpha = 0.12f))
                                        .border(1.dp,
                                            bannerColor.copy(alpha = 0.55f),
                                            RoundedCornerShape(12.dp))
                                        .padding(horizontal = 10.dp,
                                            vertical = 7.dp)
                                ) {
                                    Text(bannerText, color = bannerColor,
                                        fontSize = 13.sp, maxLines = 3,
                                        fontWeight = FontWeight.Bold)
                                }
                            }
                            // 已拉取时参数页只留一行入口，列表在弹窗里选
                            if (modelList.isNotEmpty() &&
                                !showModelListWindow) {
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color.White.copy(
                                            alpha = 0.85f))
                                        .border(1.dp, AccentLight,
                                            RoundedCornerShape(12.dp))
                                        .clickable {
                                            showModelListWindow = true
                                        }
                                        .padding(horizontal = 10.dp,
                                            vertical = 8.dp),
                                    verticalAlignment =
                                        Alignment.CenterVertically
                                ) {
                                    Text("已拉取 " + modelList.size +
                                        " 个模型 · 能用 " +
                                        modelList.count {
                                            modelAvail[it.first] == "ok" } +
                                        " 个",
                                        color = Ink, fontSize = 13.sp,
                                        modifier = Modifier.weight(1f))
                                    Text("选择模型 ›", color = Accent,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold)
                                }
                            }
                            if (showModelListWindow) {
                                ModelGlassWindow(
                                    title = "选择模型",
                                    subtitle = if (modelList.isEmpty())
                                        "拉取中…" else
                                        "点一个选好关闭 · 共 " +
                                            modelList.size + " 个",
                                    onClose = {
                                        showModelListWindow = false
                                    }
                                ) {
                                    if (modelListBusy) {
                                        Text("正在拉取模型列表…",
                                            color = Accent, fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold)
                                    } else if (modelList.isEmpty()) {
                                        Text(modelTestResult.ifEmpty {
                                            "还没拉到模型" },
                                            color = SubInk, fontSize = 13.sp)
                                        Button(
                                            onClick = { fetchModelList() },
                                            colors = ButtonDefaults
                                                .buttonColors(
                                                    containerColor = Accent),
                                            shape = RoundedCornerShape(14.dp),
                                            modifier = Modifier.fillMaxWidth()
                                                .heightIn(min = 42.dp)
                                        ) {
                                            Text("重新拉取",
                                                fontWeight = FontWeight.Bold)
                                        }
                                    } else {
                                CompactModelField("搜模型", modelListQuery,
                                    { modelListQuery = it },
                                    placeholder = "输入关键字过滤")
                                val okCount = modelList.count {
                                    modelAvail[it.first] == "ok" }
                                Row(
                                    verticalAlignment =
                                        Alignment.CenterVertically,
                                    horizontalArrangement =
                                        Arrangement.spacedBy(6.dp)
                                ) {
                                    listOf(true to "只看能用",
                                        false to "全部")
                                        .forEach { (only, label) ->
                                            val sel =
                                                modelAvailOnlyUsable == only
                                            Box(
                                                Modifier.clip(
                                                    RoundedCornerShape(999.dp))
                                                    .background(if (sel) Accent
                                                        else Color.White.copy(
                                                            alpha = 0.85f))
                                                    .clickable {
                                                        modelAvailOnlyUsable =
                                                            only
                                                    }
                                                    .padding(horizontal = 10.dp,
                                                        vertical = 4.dp)
                                            ) {
                                                Text(label + if (only)
                                                    " " + okCount
                                                    else " " + modelList.size,
                                                    fontSize = 12.sp,
                                                    color = if (sel)
                                                        Color.White else Ink)
                                            }
                                        }
                                    Text(
                                        if (modelAvailBusy)
                                            "检测中 " + modelAvailDone +
                                                "/" + modelAvailTotal
                                        else "能用 " + okCount + " 个",
                                        color = SubInk, fontSize = 12.sp,
                                        modifier = Modifier.weight(1f))
                                    if (modelAvailBusy) {
                                        Text("停止检测", color = Accent,
                                            fontSize = 12.sp,
                                            modifier = Modifier.clickable {
                                                stopModelAvailCheck()
                                            }.padding(4.dp))
                                    }
                                }
                                val shownModels = modelList.filter {
                                    (id, name) ->
                                    val verdict = modelAvail[id]
                                        ?: "checking"
                                    val usable = verdict == "ok" ||
                                        verdict == "checking" || model == id
                                    (modelListQuery.isBlank() ||
                                        id.contains(modelListQuery, true) ||
                                        name.contains(modelListQuery,
                                            true)) &&
                                        (!modelAvailOnlyUsable || usable)
                                }.take(100)
                                if (shownModels.size >= 100) {
                                    Text("只显示前 100 个，搜索缩小范围",
                                        color = SubInk, fontSize = 12.sp)
                                }
                                Column(
                                    Modifier.fillMaxWidth(),
                                    verticalArrangement =
                                        Arrangement.spacedBy(5.dp)
                                ) {
                                    shownModels.forEach { (id, name) ->
                                        val verdict = modelAvail[id]
                                            ?: "checking"
                                        val badge = when {
                                            verdict == "ok" ->
                                                "✓ 能用" to Color(0xFF1E9E57)
                                            verdict.startsWith("needkey") ->
                                                "需密钥" to Color(0xFFD9822B)
                                            verdict.startsWith("fail") ->
                                                "✕ 不可用" to
                                                    Color(0xFFD93A2B)
                                            else -> "检测中…" to Accent
                                        }
                                        val reason = verdict
                                            .substringAfter(":", "")
                                        Column(
                                            Modifier.fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(if (model == id)
                                                    Color(0xFFD6EBFF)
                                                    else Color.White.copy(
                                                        alpha = 0.8f))
                                                .clickable {
                                                    model = id
                                                    showModelListWindow =
                                                        false
                                                    modelTestResult = ""
                                                    notice = when {
                                                        verdict == "ok" ->
                                                            "已选 " + id +
                                                                "，点②检测能力"
                                                        verdict.startsWith(
                                                            "needkey") ->
                                                            "已选 " + id +
                                                                "，但需密钥"
                                                        verdict.startsWith(
                                                            "fail") ->
                                                            "已选 " + id +
                                                                "，但不可用：" +
                                                                reason
                                                        else -> "已选 " + id +
                                                            "，等检测结果"
                                                    }
                                                }.padding(horizontal = 10.dp,
                                                    vertical = 7.dp),
                                            verticalArrangement =
                                                Arrangement.spacedBy(4.dp)
                                        ) {
                                            Row(
                                                verticalAlignment =
                                                    Alignment.CenterVertically,
                                                horizontalArrangement =
                                                    Arrangement.spacedBy(6.dp)
                                            ) {
                                                Text(id, color = Ink,
                                                    fontSize = 13.sp,
                                                    fontWeight =
                                                        FontWeight.Bold,
                                                    maxLines = 1,
                                                    overflow =
                                                        TextOverflow.Ellipsis,
                                                    modifier =
                                                        Modifier.weight(1f))
                                                Text(badge.first,
                                                    color = badge.second,
                                                    fontSize = 11.sp,
                                                    fontWeight =
                                                        FontWeight.Bold,
                                                    modifier = Modifier
                                                        .border(1.dp,
                                                            badge.second.copy(
                                                                alpha = 0.55f),
                                                            RoundedCornerShape(
                                                                999.dp))
                                                        .padding(
                                                            horizontal = 7.dp,
                                                            vertical = 1.dp))
                                            }
                                            // 每个模型的能力一眼看清（预计）
                                            CapabilityChips(
                                                ModelToolSupport.guessBadges(
                                                    base, id),
                                                prefix = "预计")
                                            val ctxTokens =
                                                modelContexts[id] ?: 0L
                                            Text(if (ctxTokens > 0)
                                                "上下文 " + ModelCapabilities
                                                    .contextText(ctxTokens)
                                                else "上下文 接口没给",
                                                color = if (ctxTokens > 0)
                                                    Color(0xFF1E9E57)
                                                    else SubInk,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold)
                                            val sub = when {
                                                reason.isNotEmpty() &&
                                                    verdict != "ok" -> reason
                                                name.isNotEmpty() &&
                                                    name != id -> name
                                                else -> ""
                                            }
                                            if (sub.isNotEmpty()) {
                                                Text(sub, color = SubInk,
                                                    fontSize = 11.sp,
                                                    maxLines = 2)
                                            }
                                        }
                                    }
                                    if (shownModels.isEmpty()) {
                                        Text(when {
                                            modelAvailBusy ->
                                                "正在检测能用的模型…"
                                            modelListQuery.isNotBlank() ->
                                                "没搜到这个模型"
                                            modelAvailOnlyUsable ->
                                                "没有能用的模型，点「全部」看原因"
                                            else -> "没搜到这个模型"
                                        }, color = SubInk, fontSize = 12.sp)
                                    }
                                }
                                        OutlinedButton(
                                            onClick = { fetchModelList() },
                                            enabled = !modelListBusy,
                                            shape = RoundedCornerShape(14.dp),
                                            modifier = Modifier.fillMaxWidth()
                                                .heightIn(min = 40.dp)
                                        ) {
                                            Text("重新拉取模型列表",
                                                color = Accent,
                                                fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                            }
                            Row(horizontalArrangement =
                                Arrangement.spacedBy(8.dp)) {
                                CompactModelField("模型（真实 ID）", model,
                                    { model = it; modelTestResult = "" },
                                    modifier = Modifier.weight(1.3f),
                                    placeholder = "从上面列表点选")
                                CompactModelField("配置名称", profileName,
                                    { profileName = it },
                                    modifier = Modifier.weight(1f))
                            }
                            // 当前模型能力：实测优先，没测显示预计
                            run {
                                val savedProf = profiles.firstOrNull {
                                    it.id == currentProfileId }
                                val caps = savedProf?.caps
                                if (caps != null && caps.checked &&
                                    savedProf.model == model.trim()) {
                                    CapabilityChips(caps.badges(),
                                        prefix = "实测")
                                    val extra = listOfNotNull(
                                        if (caps.contextTokens > 0)
                                            "上下文 " + ModelCapabilities
                                                .contextText(
                                                    caps.contextTokens)
                                        else "上下文 接口没给",
                                        caps.note.ifEmpty { null }
                                    ).joinToString(" · ")
                                    if (extra.isNotEmpty()) {
                                        Text(extra, color = SubInk,
                                            fontSize = 11.sp, maxLines = 2)
                                    }
                                } else {
                                    CapabilityChips(
                                        ModelToolSupport.guessBadges(
                                            base, model),
                                        prefix = "预计")
                                    val listCtx =
                                        modelContexts[model.trim()] ?: 0L
                                    Text((if (listCtx > 0)
                                        "上下文 " + ModelCapabilities
                                            .contextText(listCtx) + " · "
                                        else "上下文 接口没给 · ") +
                                        "✓支持 ✕不支持 ?看不出来，" +
                                        "点②检测能力实测为准",
                                        color = SubInk, fontSize = 11.sp)
                                }
                            }
                            Text(
                                // 已配 toolcall 时自动配对：一眼看清谁聊天、
                                // 谁选工具，不用手动切换
                                AutoToolRouter.resolve(store)?.statusText()
                                    ?: when (store.modelToolVerdict()) {
                                        ModelToolSupport.Verdict.SUPPORTED ->
                                            "工具调用：自动开（实测/判断支持）"
                                        ModelToolSupport.Verdict.UNSUPPORTED ->
                                            "工具调用：自动关（纯聊天，直达工具照常用；" +
                                                "再配一份 ScaleDown toolcall 就能自动选工具）"
                                        ModelToolSupport.Verdict.UNKNOWN ->
                                            "工具调用：自动判断（先试，不支持会自动关）"
                                    },
                                color = SubInk, fontSize = 11.sp
                            )
                            CompactModelField("通话模型（可空）", voiceModel,
                                { voiceModel = it },
                                placeholder = "实时通话自选，可空")
                            Row(horizontalArrangement =
                                Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    val url = ModelPresets.all.firstOrNull {
                                        it.keyUrl.isNotEmpty() &&
                                            normalizeModelBaseUrl(base) ==
                                                normalizeModelBaseUrl(it.baseUrl)
                                    }?.keyUrl ?: ""
                                    if (url.isEmpty()) {
                                        notice = "这个接口没有官方密钥页，手动填密钥"
                                    } else if (!openCustomTab(url)) {
                                        browserUrl = url
                                    }
                                }, shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 36.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 2.dp)) {
                                    Text("网页拿密钥", color = Accent,
                                        fontSize = 13.sp)
                                }
                                OutlinedButton(onClick = {
                                    val url = ModelPresets.all.firstOrNull {
                                        it.keyUrl.isNotEmpty() &&
                                            normalizeModelBaseUrl(base) ==
                                                normalizeModelBaseUrl(it.baseUrl)
                                    }?.keyUrl ?: ""
                                    if (url.isEmpty()) {
                                        notice = "这个接口没有官方密钥页，手动填密钥"
                                    } else browserUrl = url
                                }, shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                        .heightIn(min = 36.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 2.dp)) {
                                    Text("内置浏览器", color = Accent,
                                        fontSize = 13.sp)
                                }
                            }
                            }
                            }
            }
            // 模型区：本地模型窗口内容（标题/副标题在窗口头）
            val settingsModelLocal: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "model") {
                            Column(verticalArrangement =
                                Arrangement.spacedBy(6.dp)) {
                            val tick = localTick
                            LocalModels.catalog.forEach { info ->
                                val f = LocalModels.file(this@MainActivity, info)
                                val has = tick >= 0 && LocalModels.downloaded(
                                    this@MainActivity, info)
                                val selected = useLocal &&
                                    store.localModelPath == f.absolutePath
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(info.name +
                                            if (selected) " · 已选用" else "",
                                            color = Ink, fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold)
                                        Text(info.note + " · " +
                                            LocalModels.sizeText(info.sizeBytes) +
                                            if (has) " · 已下载" else "",
                                            color = SubInk, fontSize = 12.sp)
                                    }
                                    if (localBusyId == info.id) {
                                        Text("下载中 " + localProgress + "%",
                                            color = Accent, fontSize = 13.sp)
                                        Text("停止", color = Coral,
                                            fontSize = 13.sp,
                                            modifier = Modifier.clickable {
                                                localDownloadGen++
                                                localBusyId = ""
                                                notice = "已停止等待下载" +
                                                    "（后台可能继续，下完不自动选用）"
                                            }.padding(8.dp))
                                    } else if (!has) {
                                        Text("下载", color = Accent, fontSize = 14.sp,
                                            modifier = Modifier.clickable {
                                                if (localBusyId.isNotEmpty()) {
                                                    notice = "正下载着，等下完"
                                                } else {
                                                    localBusyId = info.id
                                                    localProgress = 0
                                                    val dlGen = ++localDownloadGen
                                                    LocalModels.download(
                                                        this@MainActivity, info,
                                                        onProgress = { pct ->
                                                            runOnUiThread {
                                                                if (dlGen ==
                                                                    localDownloadGen)
                                                                    localProgress = pct
                                                            }
                                                        },
                                                        onDone = { r ->
                                                            runOnUiThread {
                                                                if (dlGen !=
                                                                    localDownloadGen) {
                                                                    localTick++
                                                                    return@runOnUiThread
                                                                }
                                                                localBusyId = ""
                                                                localTick++
                                                                notice = if (r == "成功")
                                                                    "已下载「" + info.name +
                                                                        "」，点选用就能用"
                                                                else r
                                                            }
                                                        })
                                                }
                                            }.padding(8.dp))
                                    } else {
                                        if (!selected) {
                                            Text("选用", color = Accent,
                                                fontSize = 14.sp,
                                                modifier = Modifier.clickable {
                                                    if (busy) {
                                                        notice = "正忙着，先点停止再换模型"
                                                    } else {
                                                        store.useLocalModel = true; store.useMuseModel = false
                                                        store.localModelPath =
                                                            f.absolutePath
                                                        store.localModelName = info.name
                                                        useLocal = true; useMuse = false
                                                        localName = info.name
                                                        notice = "已选用本地模型「" +
                                                            info.name + "」"
                                                    }
                                                }.padding(8.dp))
                                        }
                                        Text("删除", color = Coral, fontSize = 14.sp,
                                            modifier = Modifier.clickable {
                                                if (busy) {
                                                    notice = "正忙着，先点停止再删模型"
                                                } else {
                                                    if (selected) {
                                                        store.useLocalModel = false; store.useMuseModel = false
                                                        useLocal = false; useMuse = false
                                                        LocalEngine.unload()
                                                    }
                                                    f.delete(); localTick++
                                                    notice = "已删除「" + info.name + "」"
                                                }
                                            }.padding(8.dp))
                                    }
                                }
                            }
                            LocalModels.imported(this@MainActivity).forEach { f ->
                                val selected = useLocal &&
                                    store.localModelPath == f.absolutePath
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(f.name +
                                            if (selected) " · 已选用" else "",
                                            color = Ink, fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold)
                                        Text("导入 · " +
                                            LocalModels.sizeText(f.length()),
                                            color = SubInk, fontSize = 12.sp)
                                    }
                                    if (!selected) {
                                        Text("选用", color = Accent, fontSize = 14.sp,
                                            modifier = Modifier.clickable {
                                                if (busy) {
                                                    notice = "正忙着，先点停止再换模型"
                                                } else {
                                                    store.useLocalModel = true; store.useMuseModel = false
                                                    store.localModelPath =
                                                        f.absolutePath
                                                    store.localModelName = f.name
                                                    useLocal = true; useMuse = false
                                                    localName = f.name
                                                    notice = "已选用本地模型"
                                                }
                                            }.padding(8.dp))
                                    }
                                    Text("删除", color = Coral, fontSize = 14.sp,
                                        modifier = Modifier.clickable {
                                            if (busy) {
                                                notice = "正忙着，先点停止再删模型"
                                            } else {
                                                if (selected) {
                                                    store.useLocalModel = false; store.useMuseModel = false
                                                    useLocal = false; useMuse = false
                                                    LocalEngine.unload()
                                                }
                                                f.delete(); localTick++
                                                notice = "已删除导入模型"
                                            }
                                        }.padding(8.dp))
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        localModelImportLauncher.launch(arrayOf("*/*"))
                                    }.onFailure { notice = "打不开文件选择器" }
                                },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("导入本地模型文件（GGUF）", color = Ink) }
                            }
                            }
            }
            // 外观分区
            val settingsAppearance: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "appearance") {
                            SectionCard("外观", "",
                                listOf(Color.White.copy(alpha = 0.92f), Color(0xFFFFF0C9))) {
                            Text("主题色", color = SubInk, fontSize = 13.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("sky" to "浅蓝", "cream" to "奶油",
                                    "mint" to "薄荷", "pink" to "粉").forEach { (id, label) ->
                                    Box(
                                        Modifier.weight(1f).clip(RoundedCornerShape(999.dp))
                                            .background(if (theme == id) Accent
                                                else Color.White.copy(alpha = 0.85f))
                                            .clickable { theme = id; store.theme = id }
                                            .padding(vertical = 9.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(label, fontSize = 13.sp,
                                            color = if (theme == id) Color.White else Ink)
                                    }
                                }
                            }
                            Text("背景图片", color = SubInk, fontSize = 13.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("unified" to "统一背景",
                                    "separate" to "分别设置").forEach { (id, label) ->
                                    Box(
                                        Modifier.weight(1f).clip(RoundedCornerShape(999.dp))
                                            .background(if (wallpaperMode == id) Accent
                                                else Color.White.copy(alpha = 0.85f))
                                            .clickable {
                                                wallpaperMode = id
                                                store.wallpaperMode = id
                                            }.padding(vertical = 9.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(label, fontSize = 13.sp,
                                            color = if (wallpaperMode == id)
                                                Color.White else Ink)
                                    }
                                }
                            }
                            val wallpaperRows = if (wallpaperMode == "unified")
                                listOf("all" to "全部界面")
                            else listOf("chat" to "对话页", "sidebar" to "侧边栏",
                                "settings" to "设置页")
                            wallpaperRows.forEach { (target, label) ->
                                AppearanceImageRow(label, appearanceBitmap(target),
                                    avatar = false,
                                    onPick = { pickAppearance(target) },
                                    onClear = {
                                        store.clearAppearanceImage(target)
                                        appearanceTick++; notice = "已恢复默认背景"
                                    })
                            }
                            AppearanceImageRow("AI 头像", appearanceBitmap("avatar"),
                                avatar = true,
                                onPick = { pickAppearance("avatar") },
                                onClear = {
                                    store.clearAppearanceImage("avatar")
                                    appearanceTick++; notice = "已恢复默认头像"
                                })
                            AppearanceImageRow("我的头像", appearanceBitmap("userAvatar"),
                                avatar = true,
                                onPick = { pickAppearance("userAvatar") },
                                onClear = {
                                    store.clearAppearanceImage("userAvatar")
                                    appearanceTick++; notice = "已恢复默认头像"
                                })
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("模糊", color = Ink, fontSize = 14.sp,
                                    modifier = Modifier.width(48.dp))
                                Slider(value = wallpaperBlur,
                                    onValueChange = {
                                        wallpaperBlur = it; store.wallpaperBlur = it
                                    },
                                    valueRange = 0f..24f,
                                    modifier = Modifier.weight(1f))
                                Text(wallpaperBlur.toInt().toString(),
                                    color = SubInk, fontSize = 13.sp,
                                    modifier = Modifier.width(28.dp),
                                    textAlign = TextAlign.End)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("暗度", color = Ink, fontSize = 14.sp,
                                    modifier = Modifier.width(48.dp))
                                Slider(value = wallpaperDim,
                                    onValueChange = {
                                        wallpaperDim = it; store.wallpaperDim = it
                                    },
                                    valueRange = 0f..0.65f,
                                    modifier = Modifier.weight(1f))
                                Text((wallpaperDim * 100).toInt().toString() + "%",
                                    color = SubInk, fontSize = 13.sp,
                                    modifier = Modifier.width(40.dp),
                                    textAlign = TextAlign.End)
                            }
                            OutlinedButton(onClick = {
                                store.clearAllAppearanceImages()
                                wallpaperBlur = 0f; store.wallpaperBlur = 0f
                                wallpaperDim = 0.12f; store.wallpaperDim = 0.12f
                                appearanceTick++; notice = "外观已恢复默认"
                            }, shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                Text("恢复默认外观", color = Ink)
                            }
                            }
                            }
            }
            // 通用分区
            val settingsGeneral: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "general") {
                            SectionCard("通用", "") {
                            Text("聊天字号",
                                color = SubInk, fontSize = 13.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(0.85f to "小", 1f to "标准",
                                    1.15f to "大", 1.3f to "特大").forEach { (v, label) ->
                                    Box(
                                        Modifier.weight(1f)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (chatFontScale == v) Accent
                                                else Color.White.copy(alpha = 0.85f))
                                            .clickable {
                                                chatFontScale = v
                                                store.chatFontScale = v
                                            }
                                            .padding(vertical = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(label, fontSize = 13.sp,
                                            color = if (chatFontScale == v)
                                                Color.White else Ink)
                                    }
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("自动播报", color = Ink, fontSize = 15.sp,
                                    modifier = Modifier.weight(1f))
                                CompactSwitch(checked = autoRead, onCheckedChange = {
                                    autoRead = it; store.autoRead = it
                                    if (!it) speaker.stop()
                                })
                            }
                            Text("说话声音", color = Ink, fontSize = 15.sp,
                                fontWeight = FontWeight.Bold)
                            voiceSettingsControls(s)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("新手引导", color = Ink,
                                        fontSize = 15.sp)
                                    Text("配模型、开权限、说话办事三步",
                                        color = SubInk, fontSize = 12.sp)
                                }
                                Text("重看", color = Accent, fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable {
                                        onboardingStep = 0
                                        showOnboarding = true
                                    }.padding(horizontal = 12.dp,
                                        vertical = 8.dp))
                            }
                            }
                            // 自动记忆：对话自动提取、本机存、相关时喂回，可看可删
                            }
            }
            // 记忆分区
            val settingsMemory: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "memory") {
                            SectionCard("记忆", "",
                                listOf(Color.White.copy(alpha = 0.92f), Color(0xFFCDEEDD))) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("自动记忆", color = Ink, fontSize = 15.sp,
                                    modifier = Modifier.weight(1f))
                                CompactSwitch(checked = autoMemoryOn, onCheckedChange = {
                                    autoMemoryOn = it; store.autoMemory = it
                                    if (it) {
                                        memories = store.addMemories(
                                            AutoMemory.extractFromHistory(msgs),
                                            respectDeleted = true
                                        )
                                    } else {
                                        // 关了：排队未提取的一并作废
                                        DeferredMemoryExtractor
                                            .cancelPending(
                                                this@MainActivity)
                                    }
                                })
                            }
                            Text(if (autoMemoryOn)
                                "回复后空闲时合并多轮再提取，不堵回复"
                                else "已关：不再自动提取，已记的保留可删",
                                color = SubInk, fontSize = 12.sp)
                            if (memories.isEmpty()) {
                                Text("暂无记忆", color = SubInk, fontSize = 13.sp)
                            } else {
                                Text("${memories.size} 条",
                                    color = SubInk, fontSize = 13.sp)
                                memories.asReversed().forEach { m ->
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(m.text, color = Ink, fontSize = 14.sp)
                                            if (m.createdAt > 0) {
                                                Text(
                                                    java.text.SimpleDateFormat(
                                                        "M月d日", java.util.Locale.CHINA
                                                    ).format(java.util.Date(m.createdAt)),
                                                    color = SubInk, fontSize = 12.sp
                                                )
                                            }
                                        }
                                        Text("删除", color = Coral, fontSize = 14.sp,
                                            modifier = Modifier
                                                .clickable { memoryToDelete = m }
                                                .padding(horizontal = 12.dp, vertical = 8.dp))
                                    }
                                }
                                OutlinedButton(
                                    onClick = { showClearMemories = true },
                                    shape = RoundedCornerShape(16.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("清空", color = Coral) }
                            }
                            }
                            // ---- 限定词分区：用户亲手定的规矩，自由增删改，
                            // 就在记忆界面里，不另开设置页 ----
                            Text("限定词 · " + qualifiers.count { it.enabled } +
                                "/" + qualifiers.size + " 条开着",
                                color = Ink, fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(top = 10.dp))
                            Text("你亲手定的规矩，每次都带给模型；" +
                                "和记忆冲突时以限定词为准。" +
                                "也能直接说「加一条限定词 …」。",
                                color = SubInk, fontSize = 12.sp)
                            OutlinedTextField(
                                qualifierInput, { qualifierInput = it },
                                label = { Text("写一条规矩") },
                                placeholder = {
                                    Text("例：回复先给结论，再说原因") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp)
                            )
                            Row(horizontalArrangement =
                                Arrangement.spacedBy(8.dp),
                                modifier = Modifier.horizontalScroll(
                                    rememberScrollState())) {
                                QualifierScope.entries.forEach { sc ->
                                    if (qualifierScopePick == sc) {
                                        Button(onClick = {},
                                            shape = RoundedCornerShape(14.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 10.dp,
                                                vertical = 4.dp)) {
                                            Text(sc.label, fontSize = 13.sp)
                                        }
                                    } else {
                                        OutlinedButton(onClick = {
                                            qualifierScopePick = sc },
                                            shape = RoundedCornerShape(14.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 10.dp,
                                                vertical = 4.dp)) {
                                            Text(sc.label, fontSize = 13.sp)
                                        }
                                    }
                                }
                            }
                            Row(horizontalArrangement =
                                Arrangement.spacedBy(8.dp)) {
                                QualifierImportance.entries.forEach { im ->
                                    if (qualifierImpPick == im) {
                                        Button(onClick = {},
                                            shape = RoundedCornerShape(14.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 10.dp,
                                                vertical = 4.dp)) {
                                            Text(im.label, fontSize = 13.sp)
                                        }
                                    } else {
                                        OutlinedButton(onClick = {
                                            qualifierImpPick = im },
                                            shape = RoundedCornerShape(14.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 10.dp,
                                                vertical = 4.dp)) {
                                            Text(im.label, fontSize = 13.sp)
                                        }
                                    }
                                }
                                QualifierExpiry.entries.forEach { ex ->
                                    if (qualifierExpPick == ex) {
                                        Button(onClick = {},
                                            shape = RoundedCornerShape(14.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 10.dp,
                                                vertical = 4.dp)) {
                                            Text(ex.label, fontSize = 13.sp)
                                        }
                                    } else {
                                        OutlinedButton(onClick = {
                                            qualifierExpPick = ex },
                                            shape = RoundedCornerShape(14.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 10.dp,
                                                vertical = 4.dp)) {
                                            Text(ex.label, fontSize = 13.sp)
                                        }
                                    }
                                }
                            }
                            Row(horizontalArrangement =
                                Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    val now = System.currentTimeMillis()
                                    val applied = if (
                                        qualifierEditingId != null)
                                        Qualifiers.edit(qualifiers,
                                            qualifierEditingId!!,
                                            qualifierInput,
                                            qualifierScopePick,
                                            qualifierImpPick,
                                            qualifierExpPick, now)
                                    else Qualifiers.add(qualifiers,
                                        qualifierInput,
                                        qualifierScopePick,
                                        qualifierImpPick,
                                        qualifierExpPick, now)
                                    if (!applied.changed) {
                                        notice = applied.message
                                    } else if (store.saveQualifiers(
                                            applied.list)) {
                                        qualifiers = applied.list
                                        qualifierInput = ""
                                        qualifierEditingId = null
                                        notice = applied.message
                                    } else {
                                        notice = "限定词保存失败，未生效"
                                    }
                                }, shape = RoundedCornerShape(16.dp)) {
                                    Text(if (qualifierEditingId != null)
                                        "保存修改" else "添加限定词")
                                }
                                if (qualifierEditingId != null) {
                                    OutlinedButton(onClick = {
                                        qualifierEditingId = null
                                        qualifierInput = ""
                                    }, shape = RoundedCornerShape(16.dp)) {
                                        Text("取消编辑")
                                    }
                                }
                                OutlinedButton(onClick = {
                                    val restored = Qualifiers
                                        .restorePresets(qualifiers,
                                            System.currentTimeMillis())
                                    if (store.saveQualifiers(restored)) {
                                        qualifiers = restored
                                        notice = "预置限定词已恢复默认，" +
                                            "你自己加的没动"
                                    } else {
                                        notice = "恢复失败，未保存"
                                    }
                                }, shape = RoundedCornerShape(16.dp)) {
                                    Text("恢复预置")
                                }
                            }
                            qualifiers.forEach { q ->
                                Row(verticalAlignment =
                                    Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth()
                                        .padding(vertical = 4.dp)) {
                                    Column(Modifier.weight(1f)) {
                                        Text(q.text,
                                            color = if (q.enabled) Ink
                                            else SubInk,
                                            fontSize = 14.sp)
                                        Text(q.scope.label + " · " +
                                            q.importance.label + " · " +
                                            q.expiry.label + " · " +
                                            q.source.label +
                                            if (!q.enabled) " · 关着"
                                            else "",
                                            color = SubInk,
                                            fontSize = 12.sp)
                                    }
                                    Switch(q.enabled, { on ->
                                        val next = qualifiers.map {
                                            if (it.id == q.id)
                                                it.copy(enabled = on,
                                                    updatedAt = System
                                                        .currentTimeMillis())
                                            else it
                                        }
                                        if (store.saveQualifiers(next)) {
                                            qualifiers = next
                                        } else {
                                            notice =
                                                "限定词开关保存失败，未生效"
                                        }
                                    })
                                    Text("编辑", color = Accent,
                                        fontSize = 14.sp,
                                        modifier = Modifier.clickable {
                                            qualifierEditingId = q.id
                                            qualifierInput = q.text
                                            qualifierScopePick = q.scope
                                            qualifierImpPick =
                                                q.importance
                                            qualifierExpPick = q.expiry
                                        }.padding(horizontal = 8.dp,
                                            vertical = 8.dp))
                                    Text("删除", color = Coral,
                                        fontSize = 14.sp,
                                        modifier = Modifier.clickable {
                                            val next = qualifiers
                                                .filter { it.id != q.id }
                                            if (store.saveQualifiers(
                                                    next)) {
                                                qualifiers = next
                                                if (qualifierEditingId ==
                                                    q.id) {
                                                    qualifierEditingId =
                                                        null
                                                    qualifierInput = ""
                                                }
                                                notice = "已删除限定词：「" +
                                                    q.text.take(40) + "」"
                                            } else {
                                                notice =
                                                    "限定词删除失败，未生效"
                                            }
                                        }.padding(horizontal = 8.dp,
                                            vertical = 8.dp))
                                }
                            }
                            }
            }
            // 应用接入分区
            val settingsAppAccess: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "appaccess") {
                            LaunchedEffect(resumeTick) {
                                if (installedAppsLoadedAt != resumeTick) {
                                    AppExecutors.launch {
                                        val pm = packageManager
                                        val all = runCatching {
                                            pm.getInstalledApplications(0)
                                        }.getOrDefault(emptyList())
                                            .mapNotNull { app ->
                                                if (app.packageName == packageName) null
                                                else if (pm.getLaunchIntentForPackage(
                                                        app.packageName) == null) null
                                                else app.packageName to runCatching {
                                                    pm.getApplicationLabel(app).toString()
                                                }.getOrDefault(app.packageName)
                                            }
                                            .filter { it.second.isNotBlank() }
                                            .distinctBy { it.first }
                                        runOnUiThread {
                                            installedAppsCache = all
                                            installedAppsLoadedAt = resumeTick
                                        }
                                    }
                                }
                            }
                            SectionCard("应用接入", "",
                                listOf(Color.White.copy(alpha = 0.92f), Color(0xFFD6EBFF))) {
                            Text("已接入 " + connectedApps.size + " 个",
                                color = SubInk, fontSize = 13.sp)
                            OutlinedTextField(appAccessQuery, { appAccessQuery = it },
                                label = { Text("搜应用") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp), singleLine = true)
                            val installedApps = remember(
                                appAccessQuery, connectedApps, installedAppsCache) {
                                installedAppsCache
                                    .filter {
                                        appAccessQuery.isBlank() ||
                                            appAccessQuery.trim() in it.second ||
                                            appAccessQuery.trim() in it.first }
                                    .sortedWith(compareBy(
                                        { connectedApps.none { c -> c.pkg == it.first } },
                                        { it.second }))
                                    .take(40)
                            }
                            if (installedApps.isEmpty()) {
                                Text(if (installedAppsCache.isEmpty())
                                    "正在读取应用…" else "没找到应用",
                                    color = SubInk, fontSize = 13.sp)
                            }
                            installedApps.forEach { (pkg, label) ->
                                val conn = connectedApps.firstOrNull { it.pkg == pkg }
                                Column(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(Color.White.copy(alpha = 0.75f))
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalArrangement = Arrangement.spacedBy(7.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(label.take(1), color = Ink, fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.size(34.dp)
                                                .clip(CircleShape)
                                                .background(AccentLight)
                                                .padding(top = 6.dp),
                                            textAlign = TextAlign.Center)
                                        Spacer(Modifier.width(10.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(label, color = Ink, fontSize = 15.sp,
                                                fontWeight = FontWeight.Bold, maxLines = 1)
                                            Text(pkg, color = SubInk, fontSize = 11.sp,
                                                maxLines = 1)
                                        }
                                        CompactSwitch(checked = conn != null, onCheckedChange = { on ->
                                            connectedApps = if (on) {
                                                if (connectedApps.size >= 60) {
                                                    notice = "接入已满 60 个，先关掉一个"
                                                    connectedApps
                                                } else connectedApps +
                                                    ConnectedApp(pkg, label, "window")
                                            } else connectedApps.filter { it.pkg != pkg }
                                            store.saveConnectedApps(connectedApps)
                                            if (!on) notice = "已取消接入「" + label + "」，不再操作它"
                                        })
                                    }
                                    if (conn != null) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            listOf("open" to "只打开", "window" to "小窗",
                                                "operate" to "可操作").forEach { (lv, text) ->
                                                Box(
                                                    Modifier.weight(1f)
                                                        .clip(RoundedCornerShape(999.dp))
                                                        .background(if (conn.level == lv) Accent
                                                            else Color.White.copy(alpha = 0.9f))
                                                        .clickable {
                                                            connectedApps = connectedApps.map {
                                                                if (it.pkg == pkg)
                                                                    it.copy(level = lv) else it
                                                            }
                                                            store.saveConnectedApps(connectedApps)
                                                        }.padding(vertical = 7.dp),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Text(text, fontSize = 12.sp,
                                                        color = if (conn.level == lv)
                                                            Color.White else Ink)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            }
                            }
            }
            // 日志分区
            val settingsLog: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "log") {
                                // 任务学习/日志只放这里，不占对话和工作台面
                                SectionCard("任务学习", "") {
                                    Text(TaskLearning.statsText(), color = SubInk, fontSize = 13.sp)
                                    TaskLearning.hintFor("").takeIf { it.isNotEmpty() }?.let {
                                        Text("最近经验：" + it, color = SubInk, fontSize = 13.sp)
                                    }
                                }
                                SectionCard("任务日志", "") {
                                Text("清空日志", color = Coral, fontSize = 13.sp,
                                    modifier = Modifier.clickable {
                                        TaskLog.clear(); capabilityTick++
                                    }.padding(vertical = 4.dp))
                                val entries = TaskLog.snapshot()
                                if (entries.isEmpty()) {
                                    Text("暂无日志",
                                        color = SubInk, fontSize = 14.sp)
                                } else {
                                    entries.asReversed().forEach { e ->
                                        Text(e, color = SubInk, fontSize = 14.sp)
                                    }
                                }
                                }
                                // 运行日志：内存最近 500 条、写入前已
                                // 脱敏，进程重启清空；导出到下载目录
                                SectionCard("运行日志", "") {
                                    val appLogCount =
                                        AppLog.snapshot().size
                                    Text("最近 " + appLogCount +
                                        " 条（只存内存，重启清空；" +
                                        "已脱敏，不带密钥）",
                                        color = SubInk, fontSize = 13.sp)
                                    OutlinedButton(
                                        onClick = {
                                            val text = AppLog.exportText()
                                            notice = if (text.isBlank()) {
                                                "运行日志是空的，没什么可导出"
                                            } else {
                                                val stamp =
                                                    java.text.SimpleDateFormat(
                                                        "yyyyMMdd-HHmm",
                                                        java.util.Locale.CHINA)
                                                        .format(java.util.Date())
                                                exportTextToDownloads(
                                                    "Aperio运行日志-" +
                                                        stamp + ".txt",
                                                    "text/plain", text)
                                            }
                                        },
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.fillMaxWidth()
                                            .heightIn(min = 44.dp),
                                        contentPadding = PaddingValues(
                                            horizontal = 8.dp,
                                            vertical = 6.dp)) {
                                        Text("导出运行日志到下载",
                                            color = Accent)
                                    }
                                }
                            }
            }
            // 模型区：参数编辑窗口保存栏（取消丢弃未保存改动，保存关窗口）
            val settingsModelSave: @Composable ColumnScope.() -> Unit = {
                            if (settingsSection == "model") {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                onClick = { closeModelEditWindow() },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                Text("取消", color = Ink,
                                    fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            }
                            Button(
                                onClick = {
                                    if (busy) {
                                        notice = "正忙着，先点停止再改模型配置"
                                        return@Button
                                    }
                                    if (!base.trim().startsWith("https://")) {
                                        notice = "接口地址要以 https:// 开头（加密连接），未保存"
                                        return@Button
                                    }
                                    if (model.isBlank()) {
                                        notice = "模型名不能为空，未保存"
                                        return@Button
                                    }
                                    store.updateCurrentProfile(
                                        profileName, base, model, voiceModel)
                                    store.apiKey = key
                                    store.useLocalModel = false; store.useMuseModel = false
                                    refreshModelState()
                                    if (key.isNotBlank() && store.apiKey != key.trim()) {
                                        notice = "密钥加密保存失败，其余已保存，稍后再填密钥"
                                        return@Button
                                    }
                                    CapabilityScanner.invalidate(); capabilityTick++
                                    notice = "已保存模型配置"
                                    showModelEditWindow = false
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Accent),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("保存模型配置", fontSize = 16.sp) }
                            }
                            }
            }
                        val settingsScroll = remember(settingsSection) {
                            androidx.compose.foundation.ScrollState(0)
                        }
                        Column(
                            Modifier.fillMaxSize()
                                .verticalScroll(settingsScroll),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            settingsHeader()
                            settingsList()
                            settingsModelProfiles()
                            settingsAppearance()
                            settingsGeneral()
                            settingsWidgetSection(s)
                            settingsMemory()
                            settingsAppAccess()
                            settingsMid(s)
                            settingsLog()
                        }
            // 模型窗口层：供应商窗口 / 参数编辑窗口 / 本地模型窗口，
            // 都浮在模型主页上，关掉回到主页，不再塞一页
            if (settingsSection == "model") {
                modelProviderWindowDialog(s)
                modelEditWindowDialog(s) {
                    settingsModelCurrent()
                    settingsModelSave()
                }
                modelLocalWindowDialog(s) { settingsModelLocal() }
            }
        }
    }



    /**
     * 对话界面内嵌 Muse 网页：替代原来的 GitHub 中转对话。
     * 网页干净全屏占满对话区：不显示浏览器边框/工具栏（无后退/刷新/主页
     * 按钮行、无台面卡圆角边框），系统返回键仍先退网页历史。
     * 登录一次记住（与 Muse 网页入口共用登录），
     * 回复秒回，图片/视频/文件走网页自带附件按钮。
     * WebView 实例复用：切回普通再切回来不重加载、页面位置还在；
     * 离开舞台只暂停+落盘 Cookie，不销毁。
     */
    @Composable
    private fun museWebStage(s: AppState) {
        with(s) {
            BackHandler(enabled = museWebCanBack) {
                museWebRef?.goBack()
            }
            DisposableEffect(Unit) {
                museWebRef?.onResume()
                museWebRef?.resumeTimers()
                onDispose {
                    museWebRef?.onPause()
                    android.webkit.CookieManager.getInstance().flush()
                }
            }
            // 加载超过 12 秒还没好，多半卡住了：给个能点的重载，
            // 不让人对着白屏干等（正常加载不显示，不加浏览器边框）
            var slowLoad by remember { mutableStateOf(false) }
            DisposableEffect(museWebLoading, museWebGeneration) {
                slowLoad = false
                val handler = android.os.Handler(
                    android.os.Looper.getMainLooper())
                val task = Runnable {
                    if (museWebLoading) slowLoad = true
                }
                if (museWebLoading) handler.postDelayed(task, 12_000)
                onDispose { handler.removeCallbacks(task) }
            }
            fun reloadMuse(home: Boolean) {
                museWebError = ""
                slowLoad = false
                val v = museWebRef
                if (v == null) {
                    museWebGeneration++
                } else {
                    museWebLoading = true
                    // 手动重载顺带清缓存（不清登录），旧外壳不残留
                    v.clearCache(true)
                    if (home) v.loadUrl(MuseWeb.HOME_URL) else v.reload()
                }
            }
            Box(Modifier.fillMaxSize()) {
                // 干净全屏：无工具栏、无圆角边框，网页直接铺满对话区。
                // key(代次)：渲染进程崩了就整块重建，不复用死掉的白屏
                key(museWebGeneration) {
                    AndroidView(
                        factory = { ctx ->
                            val existing = museWebRef
                            if (existing != null) {
                                (existing.parent as? android.view.ViewGroup)
                                    ?.removeView(existing)
                                existing.onResume()
                                existing.resumeTimers()
                                // 复用的实例若停在空白/没地址，主动回主页，
                                // 不把上次的白屏原样端回来
                                if (existing.url.isNullOrEmpty() ||
                                    existing.url == "about:blank") {
                                    museWebLoading = true
                                    existing.loadUrl(MuseWeb.HOME_URL)
                                } else {
                                    // 离开期间可能半死成只剩外壳
                                    // （标题+输入框在、消息区空白）：
                                    // 查一次，健康不重载不丢位置
                                    MuseWeb.healIfShellOnly(
                                        existing,
                                        onNotice = { notice = it },
                                        onLoadError = {
                                            museWebError = it
                                        })
                                }
                                existing
                            } else {
                                museWebLoading = true
                                MuseWeb.create(
                                    ctx,
                                    onFileChooser = { intent ->
                                        runCatching {
                                            museWebFileLauncher.launch(intent)
                                        }.isSuccess
                                    },
                                    onMicPermissionNeeded = { req ->
                                        museWebMicRequest = req
                                        museWebMicPermission.launch(
                                            android.Manifest.permission
                                                .RECORD_AUDIO)
                                    },
                                    onNotice = { notice = it },
                                    onNavChanged = { museWebCanBack = it },
                                    onLoadState = { loading ->
                                        museWebLoading = loading
                                        if (loading) museWebError = ""
                                    },
                                    onLoadError = { museWebError = it },
                                    onRenderGone = {
                                        // 旧实例已死：销毁并重建，登录不丢
                                        val dead = museWebRef
                                        museWebRef = null
                                        museWebCanBack = false
                                        runCatching {
                                            (dead?.parent as?
                                                android.view.ViewGroup)
                                                ?.removeView(dead)
                                            dead?.destroy()
                                        }
                                        notice = "Muse 页刚才崩了，正在自动重开"
                                        museWebGeneration++
                                    }
                                ).also { museWebRef = it }
                            }
                        },
                        update = { view ->
                            view.onResume()
                            view.resumeTimers()
                        },
                        onRelease = { view ->
                            view.onPause()
                            android.webkit.CookieManager.getInstance()
                                .flush()
                            (view.parent as? android.view.ViewGroup)
                                ?.removeView(view)
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
                // 只在出错/卡住时出现的小胶囊，平时不挡页面、无边框感
                if (museWebError.isNotEmpty() || slowLoad) {
                    Column(
                        Modifier.align(Alignment.Center)
                            .padding(24.dp)
                            .shadow(10.dp, RoundedCornerShape(24.dp))
                            .clip(RoundedCornerShape(24.dp))
                            .background(Color.White.copy(alpha = 0.94f))
                            .border(1.dp, Color.White,
                                RoundedCornerShape(24.dp))
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                        horizontalAlignment =
                            Alignment.CenterHorizontally
                    ) {
                        Text(
                            if (museWebError.isNotEmpty()) museWebError
                            else "Muse 页加载有点慢，可能卡住了",
                            color = Ink, fontSize = 14.sp,
                            textAlign = TextAlign.Center)
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(10.dp)) {
                            Text("重新加载", color = Color.White,
                                fontSize = 14.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(Color(0xFF4AA3E8))
                                    .clickable { reloadMuse(false) }
                                    .padding(horizontal = 18.dp,
                                        vertical = 9.dp))
                            Text("回 Muse 主页", color = Ink,
                                fontSize = 14.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(Color(0xFFE3F0FC))
                                    .clickable { reloadMuse(true) }
                                    .padding(horizontal = 18.dp,
                                        vertical = 9.dp))
                        }
                    }
                } else if (museWebLoading) {
                    // 正常加载中：底部小胶囊报状态，不再是无声白屏
                    Row(
                        Modifier.align(Alignment.BottomCenter)
                            .padding(bottom = 18.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color.White.copy(alpha = 0.88f))
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("Muse 页加载中…", color = Ink,
                            fontSize = 13.sp)
                    }
                }
            }
        }
    }

    // Muse/电脑专用对话页：只从设备空间对应卡片点开，平常不在列表里。
    // 气泡实时显示（队列同步/回传就刷新），发送走各自通道，顶部报在线/离线。
    @OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
    @Composable
    private fun peerChatPage(s: AppState) {
        with(s) {
            val kind = peerChat ?: return
            val isMuse = kind == "muse"
            val tick = nodeInboxTick
            val (online, statusText) = peerStatus(kind)
            // 页面打开期间定时刷新：电脑同步心跳/结果，Muse 局域网回传也靠它刷
            LaunchedEffect(kind) {
                Thread {
                    while (peerChat == kind) {
                        Thread.sleep(1_000)
                        if (peerChat != kind) break
                        // Muse 拉取全局轮询已在做，这里不再重复拉一遍；
                        // 电脑同步只在队列真变了才刷 UI
                        if (!isMuse && PcRelay.isPaired(store)) {
                            val before = store.loadPcQueue().toString()
                            PcRelay.sync(store)
                            if (store.loadPcQueue().toString() != before) {
                                runOnUiThread { nodeInboxTick++ }
                            }
                        }
                    }
                }.start()
            }
            val peerMsgs = remember(tick, kind) {
                val out = mutableListOf<PeerMsg>()
                if (isMuse) {
                    val arr = store.loadNodeInbox()
                    for (i in 0 until arr.length()) {
                        val t = arr.optJSONObject(i) ?: continue
                        if (t.optString("type") != "muse") continue
                        out.add(PeerMsg(t.optString("text"),
                            t.optString("result"), t.optString("status"),
                            t.optLong("at")))
                    }
                } else {
                    val arr = store.loadPcQueue()
                    for (i in 0 until arr.length()) {
                        val t = arr.optJSONObject(i) ?: continue
                        if (t.optString("type") != "pc") continue
                        val k = t.optString("kind")
                        if (k !in listOf("shell", "status", "list")) continue
                        val mine = t.optString("text").ifBlank {
                            if (k == "status") "电脑状态" else "列文件"
                        }
                        out.add(PeerMsg(mine, t.optString("result"),
                            t.optString("status"), t.optLong("at")))
                    }
                }
                out.sortedBy { it.at }
            }
            val peerListState = rememberLazyListState()
            LaunchedEffect(peerMsgs.size,
                peerMsgs.lastOrNull()?.reply?.length) {
                if (peerMsgs.isNotEmpty()) {
                    peerListState.animateScrollToItem(peerMsgs.lastIndex)
                }
            }
            Column(Modifier.fillMaxSize().padding(horizontal = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("‹ 设备空间", color = Accent, fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clickable { peerChat = null }
                            .padding(vertical = 6.dp, horizontal = 4.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (isMuse) "Muse 对话" else "电脑对话",
                            color = Ink, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(9.dp).clip(CircleShape)
                                .background(if (online) Color(0xFF58C98B)
                                    else BusyAmber)
                                .border(1.5.dp, Color.White, CircleShape))
                            Spacer(Modifier.width(6.dp))
                            Text(statusText, color = SubInk, fontSize = 12.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Text("刷新", color = Accent, fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clickable {
                            AppExecutors.launch {
                                if (isMuse) {
                                    if (MuseRelay.hasPairing(store)) {
                                        MuseRelay.sync(store)
                                    }
                                } else if (PcRelay.isPaired(store)) {
                                    PcRelay.sync(store)
                                }
                                runOnUiThread { nodeInboxTick++ }
                            }
                        }.padding(8.dp))
                }
                Spacer(Modifier.height(6.dp))
                if (peerMsgs.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center) {
                        Text(if (online) "还没有对话，发一句试试"
                            else "还没连上，先回设备空间连接",
                            color = SubInk, fontSize = 14.sp,
                            textAlign = TextAlign.Center)
                    }
                } else {
                    LazyColumn(state = peerListState,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(vertical = 6.dp)) {
                        itemsIndexed(peerMsgs, key = { i, m -> i.toString() + "_" + m.at }) { _, m ->
                            Column(
                                verticalArrangement =
                                    Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End) {
                                    Box(Modifier.fillMaxWidth(0.82f)
                                        .clip(RoundedCornerShape(
                                            topStart = 18.dp, topEnd = 18.dp,
                                            bottomStart = 18.dp,
                                            bottomEnd = 6.dp))
                                        .background(Brush.horizontalGradient(
                                            listOf(AccentLight, Accent)))
                                        .padding(horizontal = 14.dp,
                                            vertical = 10.dp)) {
                                        SelectionContainer {
                                            Text(m.mine, color = Color.White,
                                                fontSize = 15.sp)
                                        }
                                    }
                                }
                                Row(Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top) {
                                    Box(Modifier.size(34.dp).clip(CircleShape)
                                        .background(Brush.linearGradient(
                                            if (isMuse) listOf(
                                                Color(0xFFFFD9E2),
                                                Color(0xFFD6EBFF))
                                            else listOf(Color(0xFFCDEEDD),
                                                Color(0xFFD6EBFF))))
                                        .border(1.dp, Color.White, CircleShape),
                                        contentAlignment = Alignment.Center) {
                                        Text(if (isMuse) "M" else "电",
                                            color = Ink, fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold)
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Box(Modifier.fillMaxWidth(0.82f)
                                        .clip(RoundedCornerShape(
                                            topStart = 18.dp, topEnd = 18.dp,
                                            bottomStart = 6.dp,
                                            bottomEnd = 18.dp))
                                        .background(Color.White
                                            .copy(alpha = 0.92f))
                                        .border(1.dp,
                                            Color.White.copy(alpha = 0.95f),
                                            RoundedCornerShape(
                                                topStart = 18.dp,
                                                topEnd = 18.dp,
                                                bottomStart = 6.dp,
                                                bottomEnd = 18.dp))
                                        .padding(horizontal = 14.dp,
                                            vertical = 10.dp)) {
                                        if (isMuse &&
                                            m.reply.isNotEmpty()) {
                                            MarkdownText(m.reply,
                                                onOpenLink =
                                                    ::onMarkdownLink,
                                                onCopyCode =
                                                    ::onMarkdownCopyCode)
                                        } else SelectionContainer {
                                            Text(
                                                if (m.reply.isNotEmpty())
                                                    m.reply
                                                else "等待回复…（" +
                                                    m.status.ifBlank { "已发送" } +
                                                    "）",
                                                color = if (m.reply.isEmpty())
                                                    SubInk else Ink,
                                                fontSize = 15.sp,
                                                fontFamily = if (isMuse)
                                                    FontFamily.Default
                                                    else FontFamily.Monospace)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (peerError.isNotEmpty()) {
                    Text(peerError, color = Coral, fontSize = 13.sp,
                        modifier = Modifier.padding(vertical = 4.dp))
                }
                // Muse 专用页待发附件条：图片/视频/文件都能带
                if (isMuse && (pendingAttachData.isNotEmpty() ||
                        pendingImageData.isNotEmpty() ||
                        pendingFileText.isNotEmpty())) {
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color.White.copy(alpha = 0.9f))
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("已附：" + pendingAttachName
                            .ifBlank { pendingFileName }
                            .ifBlank { pendingImageName },
                            color = Ink, fontSize = 13.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f))
                        Text("移除", color = Coral, fontSize = 13.sp,
                            modifier = Modifier.clickable {
                                clearPendingAttachments()
                            }.padding(6.dp))
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    if (isMuse) {
                        // 附件入口：任意文件（含图片/视频）选好待发
                        Box(
                            Modifier.size(48.dp).clip(CircleShape)
                                .background(Brush.linearGradient(
                                    listOf(Color(0xFFD6EBFF),
                                        Color(0xFFBFE0FA))))
                                .semantics {
                                    contentDescription = "添加附件"
                                }
                                .clickable {
                                    if (peerBusy) {
                                        peerError = "正忙着，等回复再添加"
                                    } else runCatching {
                                        fileLauncher.launch(arrayOf("*/*"))
                                    }.onFailure {
                                        peerError = "打不开文件选择器"
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text("＋", color = Ink, fontSize = 22.sp,
                                fontWeight = FontWeight.Bold)
                        }
                    }
                    OutlinedTextField(peerInput, { peerInput = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text(
                            if (isMuse) "发给 Muse…"
                            else "给电脑的命令，如 dir", color = SubInk) },
                        shape = RoundedCornerShape(24.dp),
                        singleLine = false, maxLines = 3,
                        keyboardOptions = KeyboardOptions(
                            imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = { sendPeerChat() }))
                    if (peerBusy) {
                        OutlinedButton(onClick = { stopPeerWait() },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = PaddingValues(
                                horizontal = 14.dp, vertical = 6.dp)) {
                            Text("停止等待", color = Coral,
                                fontWeight = FontWeight.Bold)
                        }
                    }
                    Button(onClick = { sendPeerChat() },
                        enabled = !peerBusy && (peerInput.isNotBlank() ||
                            (isMuse && (pendingAttachData.isNotEmpty() ||
                                pendingImageData.isNotEmpty() ||
                                pendingFileText.isNotEmpty()))),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Accent),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                        contentPadding = PaddingValues(
                            horizontal = 18.dp, vertical = 6.dp)) {
                        Text(if (peerBusy) "等待…" else "发送",
                            fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }

    // 侧边栏 Column 内容拆三段小函数，顺序不变。
    @OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
    @Composable
    private fun sidebarContent(s: AppState) {
        with(s) {
            // 侧边栏：顶部头像入口与新建窗口
            val sidebarTop: @Composable ColumnScope.() -> Unit = {
                    // AP1 式顶部头像入口：点头像换头像（走外观选图/裁剪，
                    // 与设置→外观的 AI 头像同一张），点名字一带进设备空间。
                    // 不再另放设备空间卡，避免同一入口重复两处。
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(24.dp))
                            .semantics { contentDescription = "设备空间" }
                            .clickable {
                                settingsSection = "device"; showSettings = true
                                showSidebar = false; peerChat = null
                            }.padding(horizontal = 2.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier.size(68.dp)
                                .semantics { contentDescription = "换头像" }
                                .clickable { pickAppearance("avatar") },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                Modifier.size(64.dp).clip(CircleShape)
                                    .background(Brush.linearGradient(listOf(
                                        Color(0xFFD6EBFF),
                                        Color(0xFFFFD9E2))))
                                    .border(2.dp,
                                        Color.White.copy(alpha = 0.95f),
                                        CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                val avatarBmp = appearanceImage("avatar")
                                if (avatarBmp != null) {
                                    Image(avatarBmp,
                                        contentDescription = "Aperio 头像",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize())
                                } else {
                                    Text("☁", color = Accent,
                                        fontSize = 30.sp,
                                        fontWeight = FontWeight.Bold)
                                }
                            }
                            // 右下小徽标：看得出头像能点换图
                            Box(
                                Modifier.align(Alignment.BottomEnd)
                                    .size(20.dp).clip(CircleShape)
                                    .background(Color.White)
                                    .border(1.dp, AccentLight, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("✎", color = Accent, fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold)
                            }
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            // 全名个性化：手写感斜体 + 蓝粉流光渐变，
                            // 不打包字体文件、不增大包体积；系统无手写体时
                            // 自动回退默认字体，渐变和斜体仍在。
                            Text(
                                "Aperio",
                                maxLines = 1,
                                modifier = Modifier.graphicsLayer {
                                    rotationZ = -2f
                                },
                                style = TextStyle(
                                    brush = Brush.linearGradient(listOf(
                                        Color(0xFF3E8FD9),
                                        Color(0xFF7A7FE0),
                                        Color(0xFFE87FA8))),
                                    fontFamily = FontFamily.Cursive,
                                    fontStyle = FontStyle.Italic,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 30.sp,
                                    lineHeight = 34.sp,
                                    letterSpacing = 1.sp
                                )
                            )
                            Text(
                                if (pcAddress.isBlank())
                                    "点击进入设备空间"
                                else "点击进入设备空间 · " + pcAddress,
                                color = SubInk, fontSize = 13.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                        }
                        Text("›", color = SubInk, fontSize = 22.sp,
                            modifier = Modifier.padding(horizontal = 6.dp))
                    }
                    Spacer(Modifier.height(14.dp))
                    // 侧边栏只留一个「新建窗口」：点开再选聊天/工作
                    Box(
                        Modifier.fillMaxWidth()
                            .shadow(3.dp, RoundedCornerShape(18.dp))
                            .clip(RoundedCornerShape(18.dp))
                            .background(Brush.horizontalGradient(
                                listOf(AccentLight, Accent)))
                            .border(1.dp, Color.White.copy(alpha = 0.9f),
                                RoundedCornerShape(18.dp))
                            .clickable {
                                if (busy || pending != null) {
                                    notice = "正忙着，办完再开新窗口"
                                } else showZoneChooser = true
                            }.padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("＋ 新建窗口", color = Color.White, fontSize = 15.sp,
                            fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.height(14.dp))
            }
            // 侧边栏：收藏/对话/工作/快捷列表
            val sidebarList: @Composable ColumnScope.() -> Unit = {
                    // 懒列表：对话页再多也只组合看得见的几行，
                    // 以前整列全组合，侧边栏一开就卡第一帧
                    LazyColumn(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                      item {
                        // 对话搜索：标题和正文一起搜，点结果打开那页
                        OutlinedTextField(chatSearchQuery,
                            { chatSearchQuery = it },
                            label = { Text("搜对话（标题/内容）") },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth())
                      }
                      item {
                        Text("收藏消息（" + favorites.size + "）", color = Ink,
                            fontSize = 16.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.White.copy(alpha = 0.55f))
                                .clickable {
                                    showSidebar = false; showFavorites = true
                                }.padding(horizontal = 12.dp, vertical = 10.dp))
                      }
                      item {
                        Spacer(Modifier.height(6.dp))
                        Text("对话", color = Ink, fontSize = 16.sp,
                            fontWeight = FontWeight.Bold)
                      }
                      val chatQuery = chatSearchQuery.trim()
                      val shownPages = if (chatQuery.isEmpty()) chatPages
                        else chatPages.filter { page ->
                            val pageMsgs = if (page.id == currentChatId)
                                msgs else page.msgs
                            page.displayTitle().contains(chatQuery, true) ||
                                pageMsgs.any {
                                    it.text.contains(chatQuery, true) }
                        }
                      if (shownPages.isEmpty()) {
                        item { Text(if (chatQuery.isEmpty()) "还没有对话"
                            else "没搜到含「" + chatQuery + "」的对话",
                            color = SubInk, fontSize = 13.sp) }
                      } else {
                        items(shownPages, key = { it.id }) { page ->
                                val isCurrent = page.id == currentChatId
                                Column(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(
                                            if (isCurrent)
                                                AccentLight.copy(alpha = 0.55f)
                                            else Color.White.copy(alpha = 0.55f))
                                        .combinedClickable(
                                            onClick = { openChatPage(page) },
                                            onLongClick = { chatPageMenu = page }
                                        ).padding(horizontal = 12.dp,
                                            vertical = 8.dp),
                                    verticalArrangement =
                                        Arrangement.spacedBy(2.dp)
                                ) {
                                    Row(
                                        verticalAlignment =
                                            Alignment.CenterVertically
                                    ) {
                                        Text(page.displayTitle(), color = Ink,
                                            fontSize = 14.sp, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.weight(1f))
                                        if (isCurrent) Text("当前",
                                            color = Accent, fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold)
                                    }
                                    Text(run {
                                        if (chatQuery.isEmpty())
                                            page.firstLine()
                                                .ifBlank { "还没有内容" }
                                        else {
                                            val pageMsgs =
                                                if (page.id == currentChatId)
                                                    msgs else page.msgs
                                            val hit = pageMsgs.firstOrNull {
                                                it.text.contains(
                                                    chatQuery, true) }
                                            if (hit == null)
                                                page.firstLine()
                                                    .ifBlank { "标题命中" }
                                            else {
                                                val flat = hit.text.replace(
                                                    Regex("\\s+"), " ")
                                                val at = flat.indexOf(
                                                    chatQuery, ignoreCase = true)
                                                val from = (at - 12)
                                                    .coerceAtLeast(0)
                                                (if (from > 0) "…" else "") +
                                                    flat.substring(from)
                                                        .take(48)
                                            }
                                        }
                                    },
                                        color = SubInk, fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                    Text(chatTimeText(page.updatedAt),
                                        color = SubInk, fontSize = 11.sp,
                                        maxLines = 1)
                                }
                        }
                      }
                      item {
                        Spacer(Modifier.height(6.dp))
                        Text("工作页", color = Ink, fontSize = 16.sp,
                            fontWeight = FontWeight.Bold)
                      }
                      if (workPages.isEmpty()) {
                        item {
                            Text("还没有工作页，点上面「＋ 新建窗口」选工作",
                                color = SubInk, fontSize = 13.sp)
                        }
                      } else {
                        items(workPages.take(8), key = { it.id }) { page ->
                                Text(page.title, color = Ink, fontSize = 14.sp,
                                    maxLines = 1,
                                    modifier = Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color.White.copy(alpha = 0.55f))
                                        .clickable {
                                            zone = "work"; openWorkId = page.id
                                            showSettings = false; showSidebar = false
                                            showZoneChooser = false
                                        }.padding(horizontal = 12.dp, vertical = 8.dp))
                        }
                      }
                      if (workPages.size > 8) {
                        item {
                            Text("查看全部工作页（" + workPages.size + "）›",
                                color = Accent, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color.White.copy(alpha = 0.55f))
                                    .clickable {
                                        showSidebar = false
                                        showWorkList = true
                                    }.padding(horizontal = 12.dp,
                                        vertical = 10.dp))
                        }
                      }
                      item {
                        Spacer(Modifier.height(6.dp))
                        // 自定义快捷区（AP1 式）：系统入口不放这里，用户自己加
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("快捷", color = Ink, fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f))
                            Text("导入", color = Accent, fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.clickable {
                                    runCatching {
                                        shortcutImportLauncher.launch(
                                            arrayOf("*/*"))
                                    }.onFailure {
                                        notice = "打不开文件选择器" }
                                }.padding(horizontal = 8.dp, vertical = 6.dp))
                            Text("＋", color = Color.White, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.size(32.dp).clip(CircleShape)
                                    .background(Accent)
                                    .clickable {
                                        shortcutEdit = null; shortcutKind = "app"
                                        shortcutTitle = ""; shortcutTarget = ""
                                        shortcutArg = ""; shortcutQuery = ""
                                        showShortcutAdd = true
                                    }.padding(top = 3.dp),
                                textAlign = TextAlign.Center)
                        }
                      }
                      if (shortcuts.isEmpty()) {
                        item {
                            Text("点 ＋ 添加应用、脚本或命令", color = SubInk,
                                fontSize = 13.sp)
                        }
                      }
                      itemsIndexed(shortcuts.chunked(4)) { _, rowItems ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                rowItems.forEach { sc ->
                                    Column(
                                        Modifier.weight(1f)
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(Color.White.copy(alpha = 0.78f))
                                            .border(1.dp, Color.White.copy(alpha = 0.95f),
                                                RoundedCornerShape(16.dp))
                                            .combinedClickable(
                                                onClick = { runShortcut(sc) },
                                                onLongClick = {
                                                    shortcutEdit = sc
                                                    shortcutKind = sc.kind
                                                    shortcutTitle = sc.title
                                                    shortcutTarget = sc.target
                                                    shortcutArg = sc.arg
                                                    shortcutQuery = ""
                                                    showShortcutAdd = true
                                                }
                                            ).padding(vertical = 9.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Text(
                                            when (sc.kind) {
                                                "app" -> sc.title.take(1)
                                                "script" -> "▦"
                                                else -> "⌘"
                                            },
                                            color = Ink, fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.size(36.dp)
                                                .clip(CircleShape)
                                                .background(ChipColors[
                                                    (sc.id.hashCode() and 3).coerceIn(0, 3)])
                                                .padding(top = 7.dp),
                                            textAlign = TextAlign.Center)
                                        Text(sc.title, color = Ink, fontSize = 11.sp,
                                            maxLines = 1, textAlign = TextAlign.Center)
                                    }
                                }
                                repeat(4 - rowItems.size) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
            }
            // 侧边栏：底部设置行
            val sidebarSettingsRow: @Composable ColumnScope.() -> Unit = {
                    Spacer(Modifier.height(12.dp))
                    // 设置固定最底部（AP1 式），不随列表滚动
                    Row(
                        Modifier.fillMaxWidth()
                            .shadow(3.dp, RoundedCornerShape(18.dp))
                            .clip(RoundedCornerShape(18.dp))
                            .background(Brush.horizontalGradient(
                                listOf(Color.White.copy(alpha = 0.95f),
                                    Color(0xFFEAF3FF))))
                            .border(1.dp, Color.White.copy(alpha = 0.95f),
                                RoundedCornerShape(18.dp))
                            .clickable {
                                settingsSection = "settings"; showSettings = true
                                showSidebar = false; peerChat = null
                            }.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        NavBadge("settings")
                        Spacer(Modifier.width(12.dp))
                        Text("设置", color = Ink, fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f))
                        Text("›", color = SubInk, fontSize = 20.sp)
                    }
            }
                // 侧边栏顺畅开合：遮罩淡入淡出，面板从左滑入滑出，
                // 不再一开一关硬切（2026-12-16 用户要求补上）
                AnimatedVisibility(
                    visible = showSidebar,
                    enter = fadeIn(tween(180)),
                    exit = fadeOut(tween(150))
                ) {
                    Box(
                        Modifier.fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.35f))
                            .clickable { showSidebar = false }
                    )
                }
                AnimatedVisibility(
                    visible = showSidebar,
                    enter = slideInHorizontally(
                        tween(200, easing = FastOutSlowInEasing)) { -it },
                    exit = slideOutHorizontally(
                        tween(170, easing = FastOutSlowInEasing)) { -it }
                ) {
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            Modifier.fillMaxHeight().fillMaxWidth(0.84f)
                                .widthIn(max = 340.dp)
                                .background(Brush.verticalGradient(when (theme) {
                                "cream" -> listOf(Color(0xFFFFF6EA), Color(0xFFFFE9B8))
                                "mint" -> listOf(Color(0xFFF2FFF7), Color(0xFFCDEEDD))
                                "pink" -> listOf(Color(0xFFFFF5F8), Color(0xFFFFD9E2))
                                else -> listOf(Cream, SkyBg)
                            }))
                        ) {
                            WallpaperLayer(wallpaperFor("sidebar"), wallpaperBlur,
                                wallpaperDim, Modifier.fillMaxSize())
                        }
                        Column(
                            Modifier.fillMaxHeight().fillMaxWidth(0.84f)
                                .widthIn(max = 340.dp)
                                .pointerInput(Unit) { detectTapGestures { } }
                                .padding(horizontal = 20.dp, vertical = 18.dp)
                        ) {
                            sidebarTop()
                            sidebarList()
                            sidebarSettingsRow()
                        }
                    }
                }
        }
    }

    // 说话声音调节：设置→通用和通话条 ♪ 共用同一套控件。
    // 语速默认 1.15（比系统默认快一截）；改完下一句就生效，
    // 试听真念一句，引擎没就绪明说准备中不假装出声。
    @Composable
    private fun voiceSettingsControls(s: AppState) {
        with(s) {
            var rate by remember(showVoiceSettings, resumeTick) {
                mutableStateOf(store.ttsRate) }
            var pitch by remember(showVoiceSettings, resumeTick) {
                mutableStateOf(store.ttsPitch) }
            var volume by remember(showVoiceSettings, resumeTick) {
                mutableStateOf(store.ttsVolume) }
            var voiceName by remember(showVoiceSettings, resumeTick) {
                mutableStateOf(store.ttsVoiceName) }
            var voiceTick by remember { mutableStateOf(0) }
            // 引擎懒初始化：打开面板先唤醒它，声音名单出来
            // 前几秒轮询刷新，出来就停，不无限刷
            LaunchedEffect(showVoiceSettings) {
                speaker.availableVoices()
                repeat(5) {
                    kotlinx.coroutines.delay(700L)
                    voiceTick++
                }
            }
            val voices = remember(voiceTick, showVoiceSettings) {
                speaker.availableVoices()
            }
            val sliderRow: @Composable (
                String, Float, ClosedFloatingPointRange<Float>,
                Int, String, (Float) -> Unit) -> Unit =
                { label, value, range, steps, valueText, onChange ->
                    Row(verticalAlignment =
                        Alignment.CenterVertically) {
                        Text(label, color = Ink, fontSize = 14.sp,
                            modifier = Modifier.width(44.dp))
                        Slider(value = value,
                            onValueChange = onChange,
                            valueRange = range, steps = steps,
                            modifier = Modifier.weight(1f))
                        Text(valueText, color = SubInk,
                            fontSize = 13.sp,
                            modifier = Modifier.width(52.dp),
                            textAlign = TextAlign.End)
                    }
                }
            Text("语速快慢", color = SubInk, fontSize = 13.sp)
            Row(horizontalArrangement =
                Arrangement.spacedBy(8.dp)) {
                listOf(1f to "正常", 1.15f to "快一点",
                    1.3f to "更快", 1.5f to "很快")
                    .forEach { (v, label) ->
                        Box(
                            Modifier.weight(1f)
                                .clip(RoundedCornerShape(999.dp))
                                .background(
                                    if (kotlin.math.abs(rate - v) < 0.01f)
                                        Accent
                                    else Color.White.copy(alpha = 0.85f))
                                .clickable {
                                    rate = v; store.ttsRate = v
                                    notice = previewVoiceSettings()
                                }.padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(label, fontSize = 13.sp,
                                color = if (
                                    kotlin.math.abs(rate - v) < 0.01f)
                                    Color.White else Ink)
                        }
                    }
            }
            sliderRow("语速", rate, 0.7f..1.8f, 21,
                "%.2f".format(java.util.Locale.US, rate) + "×") {
                rate = it; store.ttsRate = it
            }
            sliderRow("音调", pitch, 0.7f..1.4f, 13,
                "%.2f".format(java.util.Locale.US, pitch)) {
                pitch = it; store.ttsPitch = it
            }
            sliderRow("音量", volume, 0.2f..1f, 15,
                (volume * 100).toInt().toString() + "%") {
                volume = it; store.ttsVolume = it
            }
            Text("声音", color = SubInk, fontSize = 13.sp)
            Column(
                Modifier.fillMaxWidth().heightIn(max = 190.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val voiceRow: @Composable (String, String) -> Unit =
                    { name, label ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    if (voiceName == name) AccentLight
                                    else Color.White.copy(alpha = 0.8f))
                                .clickable {
                                    voiceName = name
                                    store.ttsVoiceName = name
                                    notice = previewVoiceSettings()
                                }.padding(horizontal = 12.dp,
                                    vertical = 9.dp),
                            verticalAlignment =
                                Alignment.CenterVertically
                        ) {
                            Text(if (voiceName == name) "✓ " else "　",
                                color = Accent, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold)
                            Text(label, color = Ink, fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f))
                        }
                    }
                voiceRow("", "系统默认声（推荐）")
                voices.forEach { v -> voiceRow(v.name, v.label) }
                if (voices.isEmpty()) Text(
                    if (speaker.isFailed())
                        "本机语音播报不可用，缺中文语音包或引擎失败"
                    else "正在读取本机声音，稍等几秒…",
                    color = SubInk, fontSize = 12.sp)
            }
            Row(horizontalArrangement =
                Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    notice = previewVoiceSettings()
                    voiceTick++
                }, shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1f)
                        .heightIn(min = 46.dp),
                    contentPadding = PaddingValues(
                        horizontal = 8.dp, vertical = 6.dp)) {
                    Text("试听一句", color = Ink)
                }
                OutlinedButton(onClick = {
                    store.resetTtsVoice()
                    rate = store.ttsRate; pitch = store.ttsPitch
                    volume = store.ttsVolume
                    voiceName = store.ttsVoiceName
                    notice = previewVoiceSettings()
                }, shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1f)
                        .heightIn(min = 46.dp),
                    contentPadding = PaddingValues(
                        horizontal = 8.dp, vertical = 6.dp)) {
                    Text("恢复默认", color = Ink)
                }
            }
            Text("改完下一句就按新声音念；音量最高 100%，" +
                "还嫌小就调手机媒体音量。联网声断网可能念不出来。",
                color = SubInk, fontSize = 12.sp)
        }
    }

    // 语音/通话流光玻璃小长条胶囊：浮在对话页底部浮岛上方。
    // 识别文字实时进临时气泡、回复流式进气泡，胶囊只报状态和
    // 回复尾巴，不再大弹窗挡对话，也没有系统识别大白框
    @OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
    @Composable
    private fun voiceCapsule(s: AppState) {
        with(s) {
            val flow = rememberInfiniteTransition(label = "voiceGlass")
            val pos by flow.animateFloat(
                initialValue = 0f, targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(1600, easing = LinearEasing),
                    repeatMode = RepeatMode.Reverse), label = "voiceGlassPos")
            val replyTail = if (streamingActive &&
                streamingRole == "assistant")
                streamingText.orEmpty()
            else msgs.lastOrNull {
                it.role == "assistant" && it.text.isNotBlank()
            }?.text.orEmpty()
            val status = when {
                voiceListening && callActive && callScreenOn ->
                    "通话中 · 看屏开 · 听你说…"
                voiceListening && callActive -> "通话中 · 听你说…"
                voiceListening && pending != null ->
                    "正在听…说「确认」或「取消」"
                voiceListening -> "正在听…说完自动发"
                busy && callScreenOn -> "通话中 · 看屏开 · 想一想…"
                busy -> "通话中 · 想一想…"
                callScreenOn -> "通话中 · 看屏开"
                else -> "通话中"
            }
            val mainText = when {
                voiceListening -> voicePartial.ifBlank { "说吧，我听着" }
                // 报错/没配模型这类提示优先于旧回复尾巴显示
                callStatus.isNotBlank() && (replyTail.isBlank() ||
                    "接着听" in callStatus || "点继续听" in callStatus ||
                    "没" in callStatus) ->
                    callStatus
                replyTail.isNotBlank() -> MarkdownParser.plainTail(
                    replyTail, streamingActive, 90)
                else -> callStatus
            }
            val pill: @Composable (String, Color, () -> Unit) -> Unit =
                { label, bg, onClick ->
                    Box(
                        Modifier.clip(RoundedCornerShape(999.dp))
                            .background(bg)
                            .clickable { onClick() }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(label, color = Color.White, fontSize = 12.sp,
                            fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }
            Row(
                Modifier.fillMaxWidth()
                    .shadow(10.dp, RoundedCornerShape(24.dp))
                    .clip(RoundedCornerShape(24.dp))
                    // 流光在绘制阶段读动画值：只重绘胶囊，不每帧重组整行
                    .drawBehind {
                        drawRect(Brush.horizontalGradient(listOf(
                            AccentLight.copy(alpha = 0.92f),
                            Color.White.copy(alpha = 0.94f),
                            Color(0xFFFFD9E2).copy(alpha = 0.92f),
                            Accent.copy(alpha = 0.88f + (1f - pos) * 0.08f))))
                    }
                    .border(1.5.dp, Color.White.copy(alpha = 0.95f),
                        RoundedCornerShape(24.dp))
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Box(Modifier.size(10.dp).clip(CircleShape)
                    .background(
                        if (voiceListening) Coral else Accent))
                Column(Modifier.weight(1f)) {
                    Text(status, color = SubInk, fontSize = 11.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (mainText.isNotBlank()) Text(mainText, color = Ink,
                        fontSize = 13.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
                // ♪ 声音调节：通话中也能调语速/音调/音量/声音
                pill("♪", SubInk) { openVoiceSettings() }
                if (voiceListening && !callActive) {
                    pill("取消", SubInk) { cancelListening() }
                    pill("说完了", Accent) { voiceRecognizer.finish() }
                } else if (callActive) {
                    // 按钮按状态分开，不再一个「打断/继续听」让人猜：
                    // 在听=说完了；想/办=打断（打断后自动接着听）；
                    // 停下等着=继续听（明确大按钮，一直都在）
                    when {
                        voiceListening ->
                            pill("说完了", Accent) { voiceRecognizer.finish() }
                        busy -> pill("打断", Accent) {
                            Stop.stop(); speaker.stop(); cancelStream()
                            // 打断时半截回复并入历史，不悬空
                            if (streamingActive &&
                                streamingRole == "assistant") {
                                val partial = streamingText.orEmpty()
                                clearStreaming()
                                if (partial.isNotBlank()) {
                                    msgs = msgs + Msg("assistant", partial)
                                    store.saveHistory(msgs)
                                }
                            }
                            busy = false; Stop.reset(); callListen()
                        }
                        else -> pill("继续听", Accent) {
                            callErrStreak = 0
                            Stop.reset(); speaker.stop(); callListen()
                        }
                    }
                    pill(if (callScreenOn) "👁 看屏开" else "看屏",
                        if (callScreenOn) Accent else SubInk) {
                        setCallScreen(!callScreenOn)
                    }
                    pill("挂断", Coral) { endCall() }
                }
            }
        }
    }

    // 主界面：MaterialTheme + 台面布局（顶部栏/台面卡/输入浮岛仍为内部小 lambda，
    // 定义在 BoxWithConstraints 内捕获 isTablet/compactHeight，顺序不变）；
    // 语音胶囊、侧边栏、弹窗在原位置调用。
    @OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
    @Composable
    private fun mainRoot(s: AppState) {
        with(s) {
            MaterialTheme {
              // 系统返回分层：侧栏→peer→设置子页→设置→通话→工作页→工作区；
              // 都没有才退出。Muse 网页历史的 BackHandler 在舞台内后注册优先。
              val backLayer = auditBackLayer(showSidebar, peerChat,
                  showSettings, settingsSection, callActive, zone, openWorkId)
              BackHandler(enabled = backLayer.isNotEmpty()) {
                  when (backLayer) {
                      "sidebar" -> showSidebar = false
                      "peer" -> peerChat = null
                      "settingsSection" -> settingsSection = "settings"
                      "settings" -> { showSettings = false; peerChat = null }
                      "call" -> endCall()
                      "workPage" -> openWorkId = null
                      "workZone" -> zone = "chat"
                  }
              }
              // 平板铺满整宽（不缩成手机窄栏），只加边距和列数；横屏矮屏收起大标题不挤台面
              BoxWithConstraints(
                  Modifier.fillMaxSize()
                      .background(Brush.verticalGradient(when (theme) {
                            "cream" -> listOf(Color(0xFFFFF6EA), Color(0xFFFFE9B8))
                            "mint" -> listOf(Color(0xFFF2FFF7), Color(0xFFCDEEDD))
                            "pink" -> listOf(Color(0xFFFFF5F8), Color(0xFFFFD9E2))
                            else -> listOf(Cream, SkyBg)
                        }))
                      // 左右滑动：右滑开侧边栏；左滑关侧边栏/从设置返回/工作区回聊天
                      .pointerInput(showSidebar, showSettings, zone, useMuse) {
                          var total = 0f
                          var fired = false
                          detectHorizontalDragGestures(
                              onDragStart = { total = 0f; fired = false },
                              onHorizontalDrag = { change, drag ->
                                  // Muse 网页里横滑归网页，不抢手势
                                  if (!(useMuse && !showSettings &&
                                      peerChat == null)) {
                                  total += drag; change.consume()
                                  // 拖够距离立刻触发，不等松手：
                                  // 面板跟着手指节奏滑出来，不显得迟钝
                                  if (!fired && total > 110f) {
                                      fired = true; showSidebar = true
                                  } else if (!fired && total < -110f) {
                                      fired = true
                                      when {
                                          showSidebar -> showSidebar = false
                                          showSettings -> {
                                              showSettings = false
                                              peerChat = null
                                          }
                                          zone == "work" -> {
                                              zone = "chat"; openWorkId = null
                                          }
                                      }
                                  }
                                  }
                              }
                          )
                      }
              ) {
                val currentWallpaper = wallpaperFor(
                    if (showSettings) "settings" else "chat")
                WallpaperLayer(currentWallpaper, wallpaperBlur, wallpaperDim,
                    Modifier.fillMaxSize())
                val isTablet = maxWidth >= 600.dp
                val compactHeight = maxHeight < 520.dp
                // 主界面 Column 内容拆三段小 lambda，顺序不变；
                // 定义在 BoxWithConstraints 内，才能捕获 isTablet/compactHeight。
                // 主界面：顶部栏与聊天/工作胶囊
                val mainTopBar: @Composable ColumnScope.() -> Unit = {
                    Spacer(Modifier.height(if (compactHeight) 4.dp else 8.dp))
                    // 顶部一行：左 ☰ 侧边栏（设置唯一入口在侧边栏），中间玻璃胶囊管模型，
                    // 右通话/回台面。不再有右上角 Aperio 头像，避免和侧边栏设置重复。
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.clip(RoundedCornerShape(14.dp))
                                .background(Color.White.copy(alpha = 0.8f))
                                .semantics { contentDescription = "打开侧边栏" }
                                .clickable { showSidebar = true }
                                .padding(horizontal = 14.dp, vertical = 6.dp)
                        ) { Text("☰", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                        Spacer(Modifier.width(10.dp))
                        // 原底部玻璃 Aperio 搬到顶部中间：胶囊显示模型+状态，点开模型配置/管理
                        // 顶部胶囊流光改静态渐变：常驻无限动画每帧重组+重绘
                        // 顶栏，是滑动卡顿的常驻税；静态同色不掉观感
                        Row(
                            Modifier.weight(1f)
                                .shadow(6.dp, RoundedCornerShape(999.dp))
                                .clip(RoundedCornerShape(999.dp))
                                .background(TopGlassBrush)
                                .border(1.5.dp, Color.White.copy(alpha = 0.95f),
                                    RoundedCornerShape(999.dp))
                                .semantics { contentDescription = "模型与思考程度" }
                                .clickable { showTopMenu = true }
                                .padding(horizontal = 14.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            val avatarBmp = appearanceImage("avatar")
                            if (avatarBmp != null) {
                                Image(avatarBmp, contentDescription = "头像",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(24.dp).clip(CircleShape)
                                        .border(1.dp, Color.White, CircleShape))
                            } else {
                                Box(Modifier.size(9.dp).clip(CircleShape)
                                    .background(if (busy || pending != null)
                                        BusyAmber else Accent))
                            }
                            Spacer(Modifier.width(8.dp))
                            // 上下文占用环：弧长=已用估算/实测上限，
                            // 上限未知只画灰环不编；点胶囊看详情
                            ContextRing(contextRatio, contextUsageText)
                            Spacer(Modifier.width(8.dp))
                            if (busy || pending != null || callActive) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    color = Accent, strokeWidth = 2.dp)
                                Spacer(Modifier.width(6.dp))
                            }
                            // 忙碌/通话时进度优先：状态放最前，不被模型名挤掉
                            Text(if (busy || pending != null || callActive)
                                "Aperio · " + statusText
                                else if (useMuse)
                                "Aperio · Muse 网页 · " + statusText
                                else if (useLocal)
                                "Aperio · 本地 " + localName.ifBlank { "模型" } +
                                    " · " + statusText
                                else "Aperio · " + profileName + " " +
                                model.ifBlank { "未填模型" } + " · 思考" +
                                ThinkingLevel.label(thinking) + " · " + statusText,
                                color = Ink,
                                fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                        }
                        Spacer(Modifier.width(10.dp))
                        if (showSettings) {
                            Box(
                                Modifier.clip(RoundedCornerShape(14.dp))
                                    .background(Color.White.copy(alpha = 0.8f))
                                    .clickable {
                                        showSettings = false; peerChat = null
                                    }
                                    .padding(horizontal = 16.dp, vertical = 6.dp)
                            ) { Text("回台面", color = Ink, fontSize = 13.sp) }
                        } else {
                            Box(
                                Modifier.clip(RoundedCornerShape(999.dp))
                                    .background(Color.White.copy(alpha = 0.85f))
                                    .semantics { contentDescription =
                                        if (callActive) "挂断通话" else "实时通话" }
                                    .clickable {
                                        if (callActive) endCall()
                                        else startCall()
                                    }
                                    .padding(horizontal = 14.dp, vertical = 6.dp)
                            ) { Text(if (callActive) "📞 通话中·挂断"
                                else "📞 通话", color = Ink, fontSize = 13.sp) }
                        }
                    }
                    // 通话中收起第二行腾地方给对话，挂断自动回来
                    if (!showSettings && !callActive) {
                        Spacer(Modifier.height(4.dp))
                        // 第二行左 Muse 网页一键切换、右聊天/工作小胶囊：
                        // 对话页顶部直接切入内嵌 Muse 网页，不用跑设备空间、
                        // 不扫码不走中转；已在 Muse 时点它切回普通模型
                        Row(Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Box(
                                Modifier.shadow(4.dp, RoundedCornerShape(999.dp))
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (useMuse)
                                        Brush.horizontalGradient(
                                            listOf(AccentLight, Accent))
                                        else Brush.horizontalGradient(listOf(
                                            Color.White.copy(alpha = 0.88f),
                                            Color.White.copy(alpha = 0.88f))))
                                    .border(1.dp,
                                        if (useMuse)
                                            Color.White.copy(alpha = 0.9f)
                                        else AccentLight,
                                        RoundedCornerShape(999.dp))
                                    .semantics {
                                        contentDescription = if (useMuse)
                                            "切回普通模型"
                                            else "切到 Muse 网页"
                                    }
                                    .clickable {
                                        if (useMuse) switchBackFromMuse()
                                        else switchToMuseChat()
                                    }.padding(horizontal = 14.dp,
                                        vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Row(verticalAlignment =
                                    Alignment.CenterVertically) {
                                    Box(Modifier.size(8.dp)
                                        .clip(CircleShape)
                                        .background(if (useMuse)
                                            Color.White
                                            else Color(0xFF58C98B)))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (useMuse)
                                        "☁ Muse 网页中 · 点回普通"
                                        else "☁ 切到 Muse 网页",
                                        color = if (useMuse) Color.White
                                            else Ink,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1)
                                }
                            }
                            Box(
                                Modifier.shadow(4.dp, RoundedCornerShape(999.dp))
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Brush.horizontalGradient(
                                        listOf(AccentLight, Accent)))
                                    .border(1.dp, Color.White.copy(alpha = 0.9f),
                                        RoundedCornerShape(999.dp))
                                    .semantics {
                                        contentDescription =
                                            if (zone == "chat") "打开工作列表" else "回聊天"
                                    }
                                    .clickable {
                                        if (zone == "chat") showWorkList = true
                                        else { zone = "chat"; openWorkId = null }
                                    }.padding(horizontal = 18.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(if (zone == "chat") "工作" else "聊天",
                                    color = Color.White, fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
                // 主界面：台面卡与上下文/多选/提示
                val mainStage: @Composable ColumnScope.() -> Unit = {
                    Spacer(Modifier.height(4.dp))
                    // 台面卡：聊天/工作/设置都在大圆角半透明白卡里，光轨时间轴贴卡内
                    val museCleanFull = useMuse && !showSettings &&
                        peerChat == null
                    Box(
                        if (museCleanFull) Modifier.weight(1f).fillMaxWidth()
                        else Modifier.weight(1f).fillMaxWidth()
                            .shadow(8.dp, RoundedCornerShape(28.dp))
                            .clip(RoundedCornerShape(28.dp))
                            .then(if (museCleanFull) Modifier else Modifier
                            .background(Brush.verticalGradient(listOf(
                                Color.White.copy(alpha = when {
                                    currentWallpaper != null && showSettings -> 0.84f
                                    currentWallpaper != null -> 0.68f
                                    showSettings -> 0.92f
                                    else -> 0.80f
                                }),
                                Color.White.copy(alpha = when {
                                    currentWallpaper != null && showSettings -> 0.76f
                                    currentWallpaper != null -> 0.54f
                                    showSettings -> 0.84f
                                    else -> 0.66f
                                }))))
                            .border(1.dp, Color.White.copy(alpha = 0.9f),
                                RoundedCornerShape(28.dp))
                            .padding(8.dp))
                    ) {
                        if (useMuse && !showSettings && peerChat == null) {
                            museWebStage(s)
                        }
                        else if (peerChat != null) { peerChatPage(s) }
                        else if (showSettings) { settingsContent(s) }
                        else if (zone == "work") {
                            WorkZone(
                                workPages, openWorkId,
                                onOpenLink = ::onMarkdownLink,
                                onCopyCode = ::onMarkdownCopyCode,
                                avatarBitmap = appearanceImage("avatar"),
                                userAvatarBitmap = appearanceImage("userAvatar"),
                                onOpen = { openWorkId = it },
                                onNew = { newWorkPage() },
                                onBack = { openWorkId = null },
                                onDelete = { id ->
                                    workPages = workPages.filter { it.id != id }
                                    store.saveWorkPages(workPages)
                                    openWorkId = null
                                },
                                onResume = { page ->
                                    when {
                                        busy -> notice = "正忙着，办完再带上下文回聊天"
                                        pending != null ->
                                            notice = "先确认或取消当前工具，再带上下文回聊天"
                                        // 不覆盖现有聊天：空聊天直接接上，有内容就把工作页上下文接在后面
                                        msgs.isEmpty() || msgs == page.context -> {
                                            msgs = page.context
                                            store.saveHistory(msgs)
                                            zone = "chat"; openWorkId = null
                                            notice = "已带入工作页「${page.title}」的上下文"
                                        }
                                        else -> {
                                            msgs = msgs +
                                                Msg("assistant",
                                                    "—— 已带入工作页「${page.title}」的上下文 ——") +
                                                page.context
                                            store.saveHistory(msgs)
                                            zone = "chat"; openWorkId = null
                                            notice = "已带入工作页上下文，原聊天保留在上面"
                                        }
                                    }
                                }
                            )
                        } else if (msgs.isEmpty() && !streamingActive) {
                            // 空状态大留白：一句话
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("直接说一句话就行",
                                        color = SubInk, fontSize = 14.sp,
                                        textAlign = TextAlign.Center)
                                }
                            }
                        } else {
                            // 光轨时间轴
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize().pointerInput(Unit) {
                                    // 只认双指缩放：单指不消费，滚动和边缘右滑不受影响
                                    awaitPointerEventScope {
                                        var prevDist = 0f
                                        while (true) {
                                            val event = awaitPointerEvent(PointerEventPass.Initial)
                                            val pressed = event.changes.filter { it.pressed }
                                            if (pressed.size >= 2) {
                                                val dist = (pressed[0].position -
                                                    pressed[1].position).getDistance()
                                                if (prevDist > 0f && dist > 0f) {
                                                    val zoom = dist / prevDist
                                                    if (zoom != 1f) {
                                                        // 量化步进：微小变化不触发整表重排；
                                                        // 写盘等松手一次，不逐帧写
                                                        val next = (chatFontScale * zoom)
                                                            .coerceIn(0.8f, 1.6f)
                                                        val quantized =
                                                            kotlin.math.round(next * 50f) / 50f
                                                        if (quantized != chatFontScale) {
                                                            chatFontScale = quantized
                                                        }
                                                    }
                                                    pressed.forEach { it.consume() }
                                                }
                                                prevDist = dist
                                            } else {
                                                if (prevDist > 0f) {
                                                    store.chatFontScale = chatFontScale
                                                }
                                                prevDist = 0f
                                            }
                                        }
                                    }
                                }
                            ) {
                                // 头像只取一次，不逐条查缓存；回调固定，
                                // 历史气泡参数不变就能跳过重组
                                val avatarBmp = appearanceImage("avatar")
                                val userAvatarBmp =
                                    appearanceImage("userAvatar")
                                // 历史窗口：只组合最近 N 条，更早的滚顶加载；
                                // key/下标/多选一律用全量下标，不错位
                                val histStart = historyStart()
                                if (histStart > 0) {
                                    item(key = "earlier",
                                        contentType = "earlier") {
                                        Text("↑ 还有 " + histStart +
                                            " 条更早记录，滚到顶自动加载，" +
                                            "或点这里加载",
                                            color = Accent, fontSize = 12.sp,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.fillMaxWidth()
                                                .clickable {
                                                    historyVisibleCount +=
                                                        minOf(60, histStart)
                                                }.padding(vertical = 8.dp))
                                    }
                                }
                                itemsIndexed(
                                    msgs.subList(histStart, msgs.size),
                                    key = { i, _ -> histStart + i },
                                    contentType = { _, m -> m.role }) { i, m ->
                                    val gi = histStart + i
                                    TimelineMsg(m, chatFontScale,
                                        avatarBitmap = avatarBmp,
                                        userAvatarBitmap = userAvatarBmp,
                                        selected = multiSelect &&
                                            gi in selectedMsgs,
                                        index = gi,
                                        onClick = ::onTimelineClick,
                                        onLongPress = ::onTimelineLongPress,
                                        onOpenLink = ::onMarkdownLink,
                                        onCopyCode = ::onMarkdownCopyCode)
                                }
                                if (streamingActive) {
                                    item(key = "streaming",
                                        contentType = "streaming") {
                                        // 只有这一格读 streamingText：
                                        // 每片只重组最后一气泡
                                        TimelineMsg(
                                            Msg(streamingRole,
                                                streamingText.orEmpty(),
                                                trace = streamingTrace),
                                            chatFontScale,
                                            avatarBitmap = avatarBmp,
                                            userAvatarBitmap = userAvatarBmp,
                                            live = true,
                                            onOpenLink = ::onMarkdownLink,
                                            onCopyCode = ::onMarkdownCopyCode)
                                    }
                                }
                            }
                        }
                    }
                    val nearContextLimit = remember(msgs, model) {
                        ContextBudget.nearLimit(msgs, model)
                    }
                    if (!showSettings && !useMuse && nearContextLimit) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                .background(Color(0xFFFFE9B8).copy(alpha = 0.85f))
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(ContextBudget.usageText(msgs, model) +
                                "，到上限可把核心导入工作区作前导，或重新新对话",
                                color = Ink, fontSize = 13.sp,
                                modifier = Modifier.weight(1f))
                            Text("选择处理", color = Accent, fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.clickable {
                                    if (busy || pending != null)
                                        notice = "正忙着，办完再处理上下文"
                                    else showContextLimit = true
                                }.padding(horizontal = 8.dp, vertical = 2.dp))
                        }
                    }
                    if (saveErrorText.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color(0xFFFFE3EC)
                                    .copy(alpha = 0.95f))
                                .border(1.dp, Coral.copy(alpha = 0.6f),
                                    RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("⚠ " + saveErrorText, color = Ink,
                                fontSize = 13.sp,
                                modifier = Modifier.weight(1f))
                            Text("知道了", color = Accent, fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.clickable {
                                    store.clearLastSaveError()
                                    saveErrorText = ""
                                }.padding(horizontal = 8.dp, vertical = 2.dp))
                        }
                    }
                    if (multiSelect) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                                .background(Color.White.copy(alpha = 0.95f))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Text("已选 " + selectedMsgs.size + " 条", color = Ink,
                                fontSize = 13.sp, modifier = Modifier.weight(1f))
                            Text("复制", color = Accent, fontSize = 13.sp,
                                modifier = Modifier.clickable {
                                    val text = selectedMsgs.sorted()
                                        .mapNotNull { msgs.getOrNull(it)?.text }
                                        .joinToString("\n\n")
                                    notice = if (copyClip(text))
                                        "已复制所选（含敏感内容，已标记敏感；" +
                                            "用完记得清剪贴板）"
                                    else "已复制所选"
                                }.padding(4.dp))
                            Text("转工作区", color = Accent, fontSize = 13.sp,
                                modifier = Modifier.clickable {
                                    if (busy || pending != null) {
                                        notice = "正忙着，办完再转工作区"
                                    } else if (selectedMsgs.isEmpty()) {
                                        notice = "先点选消息"
                                    } else {
                                        val ctxMsgs = selectedMsgs.sorted()
                                            .mapNotNull { msgs.getOrNull(it) }
                                        val page = WorkPage.create(
                                            id = nextWorkId(), title = "多选转入",
                                            context = ctxMsgs)
                                        workPages = (listOf(page) + workPages).take(50)
                                        store.saveWorkPages(workPages)
                                        multiSelect = false; selectedMsgs = emptySet()
                                        openWorkId = page.id; zone = "work"
                                    }
                                }.padding(4.dp))
                            Text("删除", color = Coral, fontSize = 13.sp,
                                modifier = Modifier.clickable {
                                    if (busy || pending != null) {
                                        notice = "正忙着，办完再删除"
                                    } else {
                                        msgs = msgs.filterIndexed { i, _ ->
                                            i !in selectedMsgs }
                                        store.saveHistory(msgs)
                                        multiSelect = false; selectedMsgs = emptySet()
                                        notice = "已删除所选"
                                    }
                                }.padding(4.dp))
                            Text("退出", color = Ink, fontSize = 13.sp,
                                modifier = Modifier.clickable {
                                    multiSelect = false; selectedMsgs = emptySet()
                                }.padding(4.dp))
                        }
                    }
                    // 发送失败重试条：原文保留、不重复追加；忙时/等确认时
                    // 不显示，防重复点。照片附件已清除的明说只重试文字
                    if (failedRetryText.isNotEmpty() && !busy &&
                        pending == null && !showSettings && !useMuse) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color(0xFFFFE3EC)
                                    .copy(alpha = 0.92f))
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Text("上一条发送失败：" +
                                failedRetryText.take(40) +
                                if (failedRetryHadImage)
                                    "（照片附件已清除，只重试文字）" else "",
                                color = Ink, fontSize = 13.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f))
                            Text("重试", color = Accent, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.clickable {
                                    if (!busy && pending == null) {
                                        val t = failedRetryText
                                        val fv = failedRetryFromVoice
                                        failedRetryText = ""
                                        send(fromVoice = fv, retryText = t)
                                    }
                                }.padding(6.dp))
                            Text("关闭", color = SubInk, fontSize = 13.sp,
                                modifier = Modifier.clickable {
                                    failedRetryText = ""
                                    failedRetryMsgText = ""
                                }.padding(6.dp))
                        }
                    }
                }
                // 主界面：底部输入浮岛
                val mainInputIsland: @Composable ColumnScope.() -> Unit = {
                    // 朗读状态不是 Compose 状态，轮询镜像：回复念完前
                    // 忙碌已结束，停止钮也要留着能停朗读
                    var speakingNow by remember {
                        mutableStateOf(false) }
                    LaunchedEffect(Unit) {
                        while (true) {
                            speakingNow = speaker.isSpeaking()
                            kotlinx.coroutines.delay(400L)
                        }
                    }
                    // 设置里收起输入浮岛腾地方，但忙碌时必须留着：停止钮任何时候都要够得着；
                    // Muse 网页自带输入框和附件按钮，AP2 输入浮岛收起不重复
                    if ((!showSettings || busy || speakingNow) &&
                        !(useMuse && !showSettings && peerChat == null)) {
                    Spacer(Modifier.height(8.dp))
                    // 通话中收起附件四格：通话条+附件+输入三层叠着
                    // 把对话挤没了（2026-12-17 真机截图），挂断恢复
                    if (!callActive) {
                    // 相机/照片/视频/文件四格等宽铺满：同一套浅蓝玻璃+同色图标圆
                    Row(Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("◎" to "相机", "▣" to "照片",
                            "▶" to "视频", "▤" to "文件")
                            .forEach { (icon, label) ->
                            Row(
                                Modifier.weight(1f)
                                    .shadow(4.dp, RoundedCornerShape(18.dp))
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(Brush.horizontalGradient(listOf(
                                        Color.White.copy(alpha = 0.92f), Color(0xFFD6EBFF))))
                                    .border(1.dp, Color.White.copy(alpha = 0.95f),
                                        RoundedCornerShape(18.dp))
                                    .clickable {
                                        // 忙着也能先添加，挂待发等下一句；
                                        // 以前忙/等确认直接挡住，看起来加不了
                                        when (label) {
                                            "相机" -> launchCamera()
                                            "照片" -> runCatching {
                                                photoLauncher.launch(arrayOf("image/*"))
                                            }.onFailure { notice = "打不开相册选择器" }
                                            "视频" -> runCatching {
                                                videoLauncher.launch(arrayOf("video/*"))
                                            }.onFailure { notice = "打不开视频选择器" }
                                            else -> runCatching {
                                                fileLauncher.launch(arrayOf("*/*"))
                                            }.onFailure { notice = "打不开文件选择器" }
                                        }
                                    }.padding(vertical = 9.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    Modifier.size(26.dp).clip(CircleShape)
                                        .background(Brush.linearGradient(
                                            listOf(AccentLight, Accent))),
                                    contentAlignment = Alignment.Center
                                ) { Text(icon, color = Color.White, fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold) }
                                Spacer(Modifier.width(7.dp))
                                Text(label, color = Ink, fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    }
                    if (pendingImageData.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                                .background(Color.White.copy(alpha = 0.9f))
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("已附照片：" + pendingImageName, color = Ink,
                                fontSize = 13.sp, modifier = Modifier.weight(1f))
                            Text("移除", color = Coral, fontSize = 13.sp,
                                modifier = Modifier.clickable {
                                    pendingImageData = ""; pendingImageName = ""
                                    pendingAttRecords = pendingAttRecords
                                        .filter { it.kind != "image" }
                                }.padding(6.dp))
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    if (pendingAttachData.isNotEmpty() ||
                        pendingFileText.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                                .background(Color.White.copy(alpha = 0.9f))
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("已附" +
                                (if (pendingAttachMime.startsWith("video/"))
                                    "视频" else "文件") + "：" +
                                pendingAttRecords.joinToString("、") {
                                    it.name }.ifBlank {
                                    pendingAttachName
                                        .ifBlank { pendingFileName } } +
                                "（" +
                                ((if (pendingAttachData.isNotEmpty())
                                    pendingAttachSize else pendingFileSize) /
                                    1024).coerceAtLeast(1) +
                                "KB）",
                                color = Ink, fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f))
                            Text("移除", color = Coral, fontSize = 13.sp,
                                modifier = Modifier.clickable {
                                    clearPendingAttachments()
                                }.padding(6.dp))
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    // 底部悬浮浮岛：停止圆钮+输入+语音/发送圆钮
                    Row(
                        Modifier.fillMaxWidth()
                            .shadow(10.dp, RoundedCornerShape(32.dp))
                            .clip(RoundedCornerShape(32.dp))
                            .background(Color.White.copy(alpha = 0.95f))
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (busy || speakingNow) Box(
                            Modifier.size(44.dp).clip(CircleShape)
                                .background(Coral)
                                .semantics { contentDescription = "停止" }
                                .clickable {
                                    // 只在朗读、没在忙：只停朗读，不动
                                    // 停止标记/历史，下一件事不受影响
                                    if (!busy) {
                                        speaker.stop()
                                        speakingNow = false
                                        notice = "已停止朗读"
                                        return@clickable
                                    }
                                    Stop.stop(); speaker.stop(); cancelStream(); toolGen++
                                    busy = false
                                    // 正在流的那条就地收尾并入历史，
                                    // 旧回调已被代次作废不会再改它；
                                    // 没在流时不动上一条回复（直达工具
                                    // 执行中点停，旧逻辑会误改上一气泡）
                                    if (streamingActive &&
                                        streamingRole == "assistant") {
                                        val last = streamingText.orEmpty()
                                        clearStreaming()
                                        msgs = msgs + assistantMsg(
                                            if (last.isBlank()) "已停止"
                                            else last + "\n（已停止）",
                                            "你点了停止")
                                        store.saveHistory(msgs)
                                    } else if (msgs.lastOrNull()?.role ==
                                        "assistant" &&
                                        msgs.last().text.startsWith("正在分析")) {
                                        // 大文件分段阶段占位还在 msgs 里
                                        val last = msgs.last().text
                                        msgs = msgs.dropLast(1) +
                                            assistantMsg(
                                                last + "\n（已停止）",
                                                "你点了停止")
                                        store.saveHistory(msgs)
                                    }
                                    syncWorkPageById(activeWorkId); activeWorkId = null
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(Modifier.size(13.dp).clip(RoundedCornerShape(3.dp)).background(Color.White))
                        }
                        // 恢复中发送禁用：占位明说、发送键变灰，
                        // 点按走 send() 明说未发送，输入不丢
                        val restoring = restoreBusy ||
                            store.isRestoring()
                        OutlinedTextField(
                            input, { input = it },
                            modifier = Modifier.weight(1f),
                            placeholder = { Text(
                                if (restoring) "正在恢复备份，恢复完再发…"
                                else if (busy) "回复中也能直接发补充…"
                                else if (zone == "work") "说个任务…"
                                else "问问 Aperio", color = SubInk) },
                            shape = RoundedCornerShape(24.dp),
                            singleLine = false, maxLines = 3
                        )
                        // 输入框右键：没字没照片是语音麦克风，填了字（打字或语音转的）自动变发送键
                        val showMic = input.isBlank() && pendingImageData.isEmpty() &&
                            pendingAttachData.isEmpty() &&
                            pendingFileText.isEmpty() &&
                            pending == null
                        Box(
                            Modifier.size(48.dp).clip(CircleShape)
                                .background(
                                    if (showMic) Brush.linearGradient(
                                        listOf(Color(0xFFD6EBFF), Color(0xFFBFE0FA)))
                                    else Brush.linearGradient(
                                        if (pending != null || restoring)
                                            listOf(AccentLight.copy(alpha = 0.45f),
                                                Accent.copy(alpha = 0.45f))
                                        else listOf(AccentLight, Accent)
                                    )
                                )
                                .semantics {
                                    contentDescription = when {
                                        voiceListening && !callActive ->
                                            "取消语音输入"
                                        showMic -> "语音输入"
                                        else -> "发送"
                                    }
                                }
                                .clickable { if (showMic) startVoice() else send() },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(when {
                                    voiceListening && !callActive -> "✕"
                                    showMic -> "🎤"
                                    else -> "↑"
                                },
                                color = if (showMic) Ink else Color.White,
                                fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    } else {
                        Spacer(Modifier.height(8.dp))
                    }
                }
                Column(
                    Modifier.fillMaxSize()
                        .padding(horizontal = if (isTablet) 32.dp else 16.dp)
                ) {
                    mainTopBar()
                    mainStage()
                    // 语音/通话条占位排版，不再浮在对话上盖住
                    // 最后一条消息：出现时聊天区自动缩短，
                    // 视口变矮的贴底逻辑会把最新消息滚出来
                    if ((voiceListening || callActive) &&
                        !showSettings) {
                        Spacer(Modifier.height(8.dp))
                        voiceCapsule(s)
                    }
                    mainInputIsland()
                }


                // notice 提示胶囊：全应用共用这一处渲染。
                // 以前 notice 只赋值从不显示（300 处赋值零渲染），
                // 点检查更新等操作看起来毫无反应；现在顶部浮出，
                // 按长度自动消失，点一下立刻关，进度更新会续时。
                if (notice.isNotEmpty()) {
                    val shownNotice = notice
                    val shownSeq = noticeSeq
                    LaunchedEffect(shownSeq) {
                        kotlinx.coroutines.delay(
                            (6000L + shownNotice.length * 80L)
                                .coerceAtMost(15000L))
                        if (noticeSeq == shownSeq) notice = ""
                    }
                    Box(
                        Modifier.align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp)
                            .padding(top = 104.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(shownNotice, color = Color.White,
                            fontSize = 13.sp,
                            modifier = Modifier
                                .shadow(6.dp, RoundedCornerShape(999.dp))
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0xE62E3A4A))
                                .clickable { notice = "" }
                                .padding(horizontal = 16.dp,
                                    vertical = 9.dp))
                    }
                }
                // 对话页左边缘右滑开侧边栏：只占边缘一条，不抢滚动/缩放/点击
                if (!showSidebar && !showSettings && zone == "chat" && !useMuse) {
                    Box(
                        Modifier.align(Alignment.CenterStart)
                            .fillMaxHeight().width(28.dp)
                            .padding(top = 84.dp, bottom = 140.dp)
                            .pointerInput(Unit) {
                                var total = 0f
                                detectHorizontalDragGestures(
                                    onDragStart = { total = 0f },
                                    onHorizontalDrag = { change, drag ->
                                        total += drag
                                        if (total > 24f) change.consume()
                                    },
                                    onDragEnd = { if (total > 72f) showSidebar = true }
                                )
                            }
                    )
                }
                // 侧边栏参考 AP1：设置固定最底部；系统入口收进设置，侧边栏放自定义快捷区
                // 模型配置只从顶部胶囊进，侧边栏不重复入口
                // 常驻调用，内部按 showSidebar 做滑入滑出动画
                sidebarContent(s)
                dialogContent(s)
                // 说话声音弹窗：通话条 ♪ 打开，调完点完成回去接着聊
                if (showVoiceSettings) {
                    AlertDialog(
                        onDismissRequest = { closeVoiceSettings() },
                        title = { Text("说话声音") },
                        text = {
                            Column(
                                Modifier.verticalScroll(
                                    rememberScrollState()),
                                verticalArrangement =
                                    Arrangement.spacedBy(8.dp)
                            ) { voiceSettingsControls(s) }
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                closeVoiceSettings()
                            }) { Text("完成") }
                        }
                    )
                }


                // 新建窗口：侧边栏单按钮点开选聊天/工作，选完弹窗隐藏
            }
            }
        }
    }

    /** 工作区：只放工作页和任务记录；工具卡不显示，通道/能力/权限/账号都在设置里，不占台面。 */
    @Composable
    private fun WorkZone(
        workPages: List<WorkPage>,
        openWorkId: Long?,
        onOpen: (Long) -> Unit,
        onNew: () -> Unit,
        onBack: () -> Unit,
        onDelete: (Long) -> Unit,
        onResume: (WorkPage) -> Unit,
        avatarBitmap: androidx.compose.ui.graphics.ImageBitmap? = null,
        userAvatarBitmap: androidx.compose.ui.graphics.ImageBitmap? = null,
        onOpenLink: ((String) -> Unit)? = null,
        onCopyCode: ((String) -> Unit)? = null
    ) {
        val openPage = workPages.firstOrNull { it.id == openWorkId }
        var confirmDelete by remember { mutableStateOf(false) }
      BoxWithConstraints(Modifier.fillMaxSize()) {
        // 平板铺满：宽屏多列排工作页/工具卡，手机两列，不挤也不留大片空白
        val columns = when {
            maxWidth >= 840.dp -> 4
            maxWidth >= 600.dp -> 3
            else -> 2
        }
        // 列表和每个工作页各自从顶部打开，不带着列表的滚动位置进详情
        val scroll = remember(openWorkId) {
            androidx.compose.foundation.ScrollState(0)
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (openPage != null) {
                // 工作页详情：带入的上下文原样在页里
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("‹ 工作区", color = Accent, fontSize = 15.sp,
                        modifier = Modifier.clickable { onBack() }.padding(horizontal = 4.dp, vertical = 8.dp))
                    Spacer(Modifier.weight(1f))
                    Text(openPage.createdAtText(), color = SubInk, fontSize = 12.sp)
                }
                Text(openPage.title, color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text("上下文 ${openPage.context.size} 条", color = SubInk, fontSize = 13.sp)
                openPage.context.forEach { m ->
                    TimelineMsg(m, avatarBitmap = avatarBitmap,
                        userAvatarBitmap = userAvatarBitmap,
                        onOpenLink = onOpenLink,
                        onCopyCode = onCopyCode)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { confirmDelete = true },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("删除工作页", color = Coral) }
                    Button(
                        onClick = { onResume(openPage) },
                        colors = ButtonDefaults.buttonColors(containerColor = Accent),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("带上下文回聊天") }
                }
                if (confirmDelete) {
                    Dialog(onDismissRequest = { confirmDelete = false }) {
                        Surface(shape = RoundedCornerShape(28.dp), color = Color.White,
                            modifier = Modifier.widthIn(max = 560.dp)) {
                            Column(
                                Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                                verticalArrangement = Arrangement.spacedBy(9.dp)
                            ) {
                                Text("删除工作页", color = Ink, fontSize = 18.sp,
                                    fontWeight = FontWeight.Bold)
                                Text("删除「${openPage.title}」？页里的上下文一起删，聊天区原对话不动。",
                                    color = SubInk, fontSize = 15.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = { confirmDelete = false },
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                                    Button(
                                        onClick = {
                                            confirmDelete = false
                                            onDelete(openPage.id)
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Coral),
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("删除") }
                                }
                            }
                        }
                    }
                }
                return@Column
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("工作页（重任务 / 长任务）", color = Ink, fontSize = 16.sp,
                    fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Box(
                    Modifier.clip(RoundedCornerShape(999.dp))
                        .background(Brush.horizontalGradient(listOf(AccentLight, Accent)))
                        .clickable { onNew() }
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) { Text("＋ 新建工作", color = Color.White, fontSize = 13.sp,
                    fontWeight = FontWeight.Bold) }
            }
            Text("点「新建工作」直接开一页，或在底部发一句话；聊天里强度大的也可长按转进来。",
                color = SubInk, fontSize = 13.sp)
            if (workPages.isEmpty()) {
                Text("还没有工作页。点上面「新建工作」，或聊天区长按一条选「转工作」。",
                    color = SubInk, fontSize = 14.sp)
            } else {
                workPages.chunked(columns).forEach { rowPages ->
                    Row(
                        Modifier.height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowPages.forEach { page ->
                            Column(
                                Modifier.weight(1f).fillMaxHeight()
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(Color(0xFFD6EBFF))
                                    .clickable { onOpen(page.id) }.padding(12.dp)
                            ) {
                                Text(page.title, color = Ink, fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold, maxLines = 2)
                                Spacer(Modifier.height(4.dp))
                                Text("${page.createdAtText()} · 上下文 ${page.context.size} 条",
                                    color = SubInk, fontSize = 13.sp)
                            }
                        }
                        repeat(columns - rowPages.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            // 任务学习/日志在设置→日志，不占工作台面
        }
      }
    }




    /**
     * 设备空间卡（借 AP1 视觉感觉，不照抄）：浅蓝水彩渐变底 + 白边 +
     * 轻阴影 + 大圆角，标题行带渐变状态点和光轨小弧，保留光轨台面。
     */
    @Composable
    private fun DeviceCard(
        title: String,
        tint: List<Color>,
        content: @Composable ColumnScope.() -> Unit
    ) {
        Column(
            Modifier.fillMaxWidth()
                .shadow(6.dp, RoundedCornerShape(26.dp))
                .clip(RoundedCornerShape(26.dp))
                .background(Brush.linearGradient(tint))
                .border(1.5.dp, Color.White.copy(alpha = 0.95f),
                    RoundedCornerShape(26.dp))
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val devicePrefs = remember {
                getSharedPreferences("lite", android.content.Context.MODE_PRIVATE) }
            var deviceExpanded by remember(title) {
                mutableStateOf(devicePrefs.getBoolean(
                    "section_expanded_device_" + title, true)) }
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(999.dp))
                    .clickable {
                        deviceExpanded = !deviceExpanded
                        devicePrefs.edit().putBoolean(
                            "section_expanded_device_" + title,
                            deviceExpanded).apply()
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(12.dp).clip(CircleShape)
                        .background(Brush.linearGradient(
                            listOf(AccentLight, Accent)))
                        .border(1.5.dp, Color.White, CircleShape)
                )
                Spacer(Modifier.width(9.dp))
                Text(title, color = Ink, fontSize = 16.sp,
                    fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                // 光轨小弧：和台面/图标同语言，只做点缀
                Canvas(Modifier.size(width = 44.dp, height = 14.dp)) {
                    drawArc(
                        color = Accent.copy(alpha = 0.55f),
                        startAngle = 180f, sweepAngle = 180f,
                        useCenter = false,
                        topLeft = Offset(2f, size.height * 0.15f),
                        size = Size(size.width - 4f, size.height * 1.5f),
                        style = Stroke(width = 3f))
                    drawCircle(Color(0xFFF49AC1), radius = 4f,
                        center = Offset(size.width - 5f, size.height * 0.9f))
                }
                Spacer(Modifier.width(8.dp))
                Text(if (deviceExpanded) "收起 ⌄" else "展开 ›",
                    color = Accent, fontSize = 13.sp,
                    fontWeight = FontWeight.Bold)
            }
            AnimatedVisibility(
                visible = deviceExpanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column(Modifier.padding(start = 2.dp, end = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    content()
                }
            }
        }
    }








    /** 分组卡：可收缩/展开，常用默认展开、次要默认收起，状态记住。 */
    @Composable
    private fun SectionCard(
        title: String, subtitle: String,
        colors: List<Color> = listOf(Color.White.copy(alpha = 0.92f), Color(0xFFEAF3FF)),
        content: @Composable ColumnScope.() -> Unit
    ) {
        val sectionPrefs = remember {
            getSharedPreferences("lite", android.content.Context.MODE_PRIVATE) }
        val defaultExpanded = title !in listOf(
            "本地模型", "添加代码插件", "旧插件已转代码",
            "终端方式", "运行设置",
            "任务学习", "任务日志")
        var expanded by remember(title) {
            mutableStateOf(sectionPrefs.getBoolean(
                "section_expanded_" + title, defaultExpanded)) }
        Column(
            Modifier.fillMaxWidth()
                .shadow(3.dp, RoundedCornerShape(20.dp))
                .clip(RoundedCornerShape(20.dp))
                .background(Brush.linearGradient(colors))
                .border(1.dp, Color(0xFFD6EBFF), RoundedCornerShape(20.dp))
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(999.dp))
                    .clickable {
                        expanded = !expanded
                        sectionPrefs.edit().putBoolean(
                            "section_expanded_" + title, expanded).apply()
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f).padding(start = 2.dp)) {
                    Text(title, color = Ink, fontSize = 15.sp,
                        fontWeight = FontWeight.Bold)
                    if (expanded && subtitle.isNotEmpty()) {
                        Text(subtitle, color = SubInk, fontSize = 12.sp)
                    }
                }
                Box(
                    Modifier.clip(RoundedCornerShape(999.dp))
                        .background(Color.White.copy(alpha = 0.75f))
                        .border(1.dp, Color.White.copy(alpha = 0.95f),
                            RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(if (expanded) "收起 ⌄" else "展开 ›",
                        color = Accent, fontSize = 13.sp,
                        fontWeight = FontWeight.Bold)
                }
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    content()
                }
            }
        }
    }







    /** 打开生成的图片/视频（相册 URI）；打不开明说，不静默没反应。 */
    private fun openGeneratedMedia(uriText: String, video: Boolean) {
        runCatching {
            startActivity(android.content.Intent(
                android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(uriText),
                    if (video) "video/*" else "image/*")
                addFlags(android.content.Intent
                    .FLAG_GRANT_READ_URI_PERMISSION)
            })
        }.onFailure {
            android.widget.Toast.makeText(this,
                "打不开，可能已从相册删除", android.widget.Toast.LENGTH_SHORT)
                .show()
        }
    }

    // 长回复分段渲染：整段一个 Text 时每来一片都要把全文重新排版，
    // 回复越长越卡。按换行切成约 360 字一段（边界只由前文决定，
    // 追加时已完成段落文字不变，Compose 直接跳过不重排），
    // 只有最后一段跟着流式更新。换行保留在段尾，版式和整段一致。
    /**
     * 长回复增量切段缓存：以前每来一片流式片段就把全文重新切段，
     * 每段都新分配字符串，回复越长越卡（O(n²)）。现在新文本是旧
     * 文本的续写时，已完成段落原样复用（同一字符串实例，Compose
     * 直接跳过重排），只从最后一段开头重切尾巴。
     */
    private inner class ReplyChunkCache {
        private var lastText: String = ""
        private var lastChunks: List<String> = emptyList()
        fun chunksFor(text: String): List<String> {
            if (text == lastText && lastChunks.isNotEmpty()) return lastChunks
            val out: List<String> = if (lastChunks.size > 1 &&
                text.length > lastText.length &&
                text.startsWith(lastText)) {
                val done = lastChunks.dropLast(1)
                val tailStart = done.sumOf { it.length }
                done + replyChunksStatic(text.substring(tailStart))
            } else replyChunksStatic(text)
            lastText = text; lastChunks = out
            return out
        }
    }



    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun TimelineMsg(m: Msg, fontScale: Float = 1f,
        avatarBitmap: androidx.compose.ui.graphics.ImageBitmap? = null,
        userAvatarBitmap: androidx.compose.ui.graphics.ImageBitmap? = null,
        // live=正在回复的流式气泡：过程摘要的用时要实时走秒，
        // 不能只算首末步时间差（等模型时没有新步，秒数会定死）
        live: Boolean = false,
        selected: Boolean = false,
        index: Int = -1,
        onClick: ((Int) -> Unit)? = null,
        onLongPress: ((Int) -> Unit)? = null,
        onOpenLink: ((String) -> Unit)? = null,
        onCopyCode: ((String) -> Unit)? = null) {
        val isUser = m.role == "user"
        val clickMod = if (onLongPress != null || onClick != null)
            Modifier.combinedClickable(
                onClick = { onClick?.invoke(index) },
                onLongClick = if (onLongPress == null) null
                    else ({ onLongPress.invoke(index) }))
        else Modifier
        if (m.role == "system") {
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp, horizontal = 18.dp),
                horizontalArrangement = Arrangement.Center) {
                Column(
                    Modifier.clip(RoundedCornerShape(14.dp))
                        .background(Color.White.copy(alpha = 0.88f))
                        .border(1.dp, Color.White.copy(alpha = 0.9f),
                            RoundedCornerShape(14.dp))
                        .then(clickMod)
                        .padding(horizontal = 13.dp, vertical = 9.dp)
                ) {
                    Text("前导", color = Accent, fontSize = 12.sp)
                    Text(m.text.ifEmpty { "…" }, color = Ink,
                        fontSize = (14 * fontScale).sp,
                        lineHeight = (20 * fontScale).sp)
                }
            }
            return
        }
        val bubbleShape = if (isUser)
            RoundedCornerShape(topStart = 17.dp, topEnd = 5.dp,
                bottomEnd = 17.dp, bottomStart = 17.dp)
        else
            RoundedCornerShape(topStart = 5.dp, topEnd = 17.dp,
                bottomEnd = 17.dp, bottomStart = 17.dp)
        val tailColor = when {
            selected -> Color(0xFFD6EBFF)
            isUser -> AccentLight
            else -> Color.White.copy(alpha = 0.96f)
        }
        // 不用 BoxWithConstraints：每条消息一次子布局测量，滚动进屏就卡；
        // 气泡上限按屏宽算，一次读配置即可
        val maxBubble = (androidx.compose.ui.platform.LocalConfiguration
            .current.screenWidthDp * 0.70f).dp
        Box(Modifier.fillMaxWidth().padding(vertical = 5.dp, horizontal = 2.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = if (isUser) Arrangement.End
                    else Arrangement.Start,
                verticalAlignment = Alignment.Top
            ) {
                if (!isUser) {
                    ChatAvatar(false, avatarBitmap)
                    BubbleTail(false, tailColor)
                }
                Column(
                    Modifier.widthIn(max = maxBubble)
                        .clip(bubbleShape)
                        .background(
                            if (selected) SelectedBubbleBrush
                            else if (isUser) UserBubbleBrush
                            else AssistantBubbleBrush)
                        .border(1.dp,
                            if (selected) Accent
                            else Color.White.copy(alpha = 0.85f), bubbleShape)
                        .then(clickMod)
                        .padding(horizontal = 13.dp, vertical = 9.dp)
                ) {
                    // 生成图片/视频结果带相册 URI 标记：图片直接在气泡里看，
                    // 视频点开播放，不用自己去相册翻文件名
                    // 正则只编一次（顶层常量）且没标记不扫：
                    // 以前每气泡每次重组新建两个 Regex，流式时逐片编译
                    val mediaMatch = if ("[生成" in m.text)
                        GeneratedMediaRegex.find(m.text) else null
                    val shownText = if (mediaMatch == null) m.text
                        else m.text.replace(GeneratedMediaStripRegex, "")
                    val chunkCache = remember { ReplyChunkCache() }
                    if (isUser) {
                        // 自己打的字原文照显，不把 ** 之类吃掉
                        for (chunk in chunkCache.chunksFor(
                            shownText.ifEmpty { "…" })) {
                            Text(chunk,
                                color = if (!selected) Color.White
                                    else Ink,
                                fontSize = (15 * fontScale).sp,
                                lineHeight = (21 * fontScale).sp)
                        }
                    } else {
                        // 回复富文本：标题/粗斜体/代码/列表/表格等
                        // 真渲染，不再露 ** ## 符号；流式未闭合
                        // 标记先按已生效显示不闪烁。选字复制仍在
                        // 长按弹窗（原文拖选），不与长按菜单抢手势。
                        MarkdownText(shownText.ifEmpty { "…" },
                            fontScale = fontScale,
                            streaming = live,
                            onOpenLink = onOpenLink,
                            onCopyCode = onCopyCode)
                    }
                    if (mediaMatch != null) {
                        val isVideo = mediaMatch.groupValues[1] == "视频"
                        val mediaUri = mediaMatch.groupValues[2]
                        Spacer(Modifier.height(8.dp))
                        if (!isVideo) {
                            var thumb by remember(mediaUri) {
                                mutableStateOf<androidx.compose.ui.graphics
                                    .ImageBitmap?>(null)
                            }
                            LaunchedEffect(mediaUri) {
                                AppExecutors.launch {
                                    val bmp = runCatching {
                                        val uri = Uri.parse(mediaUri)
                                        val bounds = android.graphics
                                            .BitmapFactory.Options()
                                            .apply { inJustDecodeBounds = true }
                                        contentResolver.openInputStream(uri)
                                            ?.use {
                                                android.graphics.BitmapFactory
                                                    .decodeStream(it, null, bounds)
                                            }
                                        var sample = 1
                                        while (bounds.outWidth /
                                            (sample * 2) >= 720) sample *= 2
                                        contentResolver.openInputStream(uri)
                                            ?.use {
                                                android.graphics.BitmapFactory
                                                    .decodeStream(it, null,
                                                        android.graphics
                                                            .BitmapFactory
                                                            .Options().apply {
                                                                inSampleSize =
                                                                    sample
                                                            })
                                            }
                                    }.getOrNull()
                                    if (bmp != null) runOnUiThread {
                                        thumb = bmp.asImageBitmap()
                                    }
                                }
                            }
                            val t = thumb
                            if (t != null) {
                                Image(t, contentDescription = "生成的图片",
                                    contentScale = ContentScale.FillWidth,
                                    modifier = Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable {
                                            openGeneratedMedia(mediaUri, false)
                                        })
                            } else {
                                Text("🖼 图片加载中…点开看",
                                    color = Accent, fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable {
                                        openGeneratedMedia(mediaUri, false)
                                    }.padding(vertical = 4.dp))
                            }
                        } else {
                            Text("▶ 打开生成的视频",
                                color = Accent, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(AccentLight.copy(alpha = 0.35f))
                                    .clickable {
                                        openGeneratedMedia(mediaUri, true)
                                    }
                                    .padding(horizontal = 12.dp,
                                        vertical = 7.dp))
                        }
                    }
                    // 结构化附件记录：重启后仍显示这条带了什么
                    if (m.attachments.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(attachmentsSummary(m.attachments),
                            color = SubInk, fontSize = 12.sp,
                            lineHeight = 16.sp)
                    }
                    // 回复时间+详细步骤进度：运行时自动展开，
                    // 当前步/这步耗时/下一步/工具 i/n 都在气泡里；
                    // 完成后收起，点摘要展开看每步时刻与耗时
                    if (!isUser && (m.at > 0L || m.trace.isNotBlank())) {
                        val steps = remember(m.trace) {
                            msgTraceSteps(m.trace) }
                        val clock = remember(m.at) {
                            if (m.at <= 0L) ""
                            else java.text.SimpleDateFormat(
                                "HH:mm:ss", java.util.Locale.CHINA)
                                .format(java.util.Date(m.at))
                        }
                        Spacer(Modifier.height(7.dp))
                        StepProgressBlock(steps, live, clock)
                    }
                }
                if (isUser) {
                    BubbleTail(true, tailColor)
                    ChatAvatar(true, userAvatarBitmap)
                }
            }
        }
    }

    @Volatile private var currentCall: Call? = null
    // 代次：停止/新请求后旧回调一律作废，防止旧回复串进新对话
    @Volatile private var streamGen = 0
    @Volatile private var toolGen = 0

    fun cancelStream() {
        streamGen++
        try { currentCall?.cancel() } catch (_: Exception) { }
        currentCall = null
        LocalEngine.stop()
    }

    /** 聊天和测试同一请求通路：地址归一、鉴权头一致。 */
    /** 系统浏览器授权页（Custom Tabs）：复用谷歌/GitHub 已登录状态；打不开返回 false 走内置兜底。 */
    private fun openCustomTab(url: String): Boolean = runCatching {
        CustomTabsIntent.Builder().setShowTitle(true).build()
            .launchUrl(this, Uri.parse(url))
        true
    }.getOrDefault(false)

    private fun modelRequest(base: String, key: String, body: JSONObject): Request =
        // Gemini AQ. Auth Key / 原生地址走 generateContent +
        // x-goog-api-key，绝不带 Bearer；Anthropic 官方地址/
        // sk-ant- 密钥+Claude 模型走 /v1/messages + x-api-key，
        // 同样不带 Bearer；其他供应商保持 OpenAI 兼容
        if (GeminiNative.isNative(base, key, body.optString("model"))) {
            GeminiNative.request(base, key, body)
        } else if (AnthropicNative.isNative(
                base, key, body.optString("model"))) {
            AnthropicNative.request(base, key, body)
        } else {
            Request.Builder()
                .url(chatCompletionsUrl(base))
                .header("Authorization", "Bearer " + key.trim())
                .post(body.toString()
                    .toRequestBody("application/json".toMediaType()))
                .build()
        }

    /** 接口错误：中文原因 + 服务商原始简短原因（400 等），不倒整段原文。 */
    private fun httpErrorText(code: Int, detail: String? = null): String {
        val base = "失败（" + code + "）：" + when {
            code == 400 -> "模型或请求不对"
            code == 401 || code == 403 -> "密钥不对或没权限"
            code == 404 -> "地址或模型不对"
            code == 408 -> "超时"
            code == 429 -> "额度用完或太频繁"
            code >= 500 -> "服务暂时出问题"
            else -> "请求失败"
        }
        if (code !in listOf(400, 404, 422, 429) || detail.isNullOrBlank()) return base
        val msg = try {
            val o = JSONObject(detail)
            o.optJSONObject("error")?.optString("message")?.trim()
                .takeUnless { it.isNullOrEmpty() }
                ?: o.optString("message").trim().takeUnless { it.isEmpty() }
                ?: o.optString("detail").trim().takeUnless { it.isEmpty() }
        } catch (_: Exception) { null }
            ?: detail.replace(Regex("Bearer\\s+\\S+"), "Bearer ***")
                .replace(Regex("sk-[A-Za-z0-9_-]{8,}"), "sk-***")
                .replace(Regex("AQ\\.[A-Za-z0-9_-]{8,}"), "AQ.***")
                .trim().take(160)
        val clean = msg.replace(Regex("\\s+"), " ").trim().take(160)
        return if (clean.isEmpty() || clean in base) base else base + "：" + clean
    }

    /** 验证 GitHub 令牌 / 自定义接口密钥能不能用，只读查询不改任何数据。 */
    private fun verifyAccount(
        type: String, id: String, secret: String,
        done: (String) -> Unit
    ) {
        AppExecutors.launch {
            val result = try {
                val req = Request.Builder()
                    .url("https://api.github.com/user")
                    .header("Authorization", "Bearer " + secret)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "Aperio").build()
                httpClient.newCall(req).execute().use { r ->
                    when {
                        r.isSuccessful -> {
                            val login = try {
                                JSONObject(SharedHttp.limitedTruncate(r, 256 * 1024))
                                    .optString("login")
                            } catch (_: Exception) { "" }
                            if (login.isEmpty()) "GitHub 令牌可用"
                            else if (id.isNotBlank() &&
                                !login.equals(id.trim(), true))
                                "令牌可用，但对应账号是 $login，和填的用户名对不上"
                            else "GitHub 账号可用（$login）"
                        }
                        r.code == 401 || r.code == 403 ->
                            "GitHub 令牌无效或已过期，重新生成一个"
                        r.code == 404 -> "GitHub 接口没找到，稍后再试"
                        else -> "验证失败（代码 ${r.code}），稍后再试"
                    }
                }
            } catch (_: Exception) {
                "连不上服务器验证：检查网络"
            }
            runOnUiThread { done(result) }
        }
    }

    private fun accountCapabilityNotes(store: Store): List<CapabilityItem> =
        listOf("github" to "账号·GitHub").map { (type, label) ->
            val ok = store.accountConfigured(type)
            CapabilityItem(label, ok,
                if (ok) "已保存登录信息" else "未登录，设置→账号里填")
        }

    private fun learningJson(records: List<TaskRecord>): String {
        val a = JSONArray()
        records.forEach {
            a.put(JSONObject().put("tool", it.toolName).put("intent", it.intent)
                .put("ok", it.ok).put("detail", it.detail).put("at", it.at)
                .put("app", it.appPackage).put("domain", it.domain)
                .put("verified", it.verified)
                .put("confidence", it.confidence)
                .put("misuse", it.misuseCount)
                .put("enabled", it.enabled)
                .put("lastVerifiedAt", it.lastVerifiedAt))
        }
        return a.toString()
    }

    private fun parseLearning(json: String): List<TaskRecord> = try {
        val a = JSONArray(json)
        List(a.length()) {
            val o = a.getJSONObject(it)
            TaskRecord(o.optString("tool"), o.optString("intent"),
                o.optBoolean("ok"), o.optString("detail"), o.optLong("at"),
                appPackage = o.optString("app"),
                domain = o.optString("domain"),
                verified = o.optBoolean("verified"),
                confidence = o.optInt("confidence"),
                misuseCount = o.optInt("misuse"),
                enabled = o.optBoolean("enabled", true),
                lastVerifiedAt = o.optLong("lastVerifiedAt"))
        }
    } catch (_: Exception) { emptyList() }

    private val httpClient: OkHttpClient by lazy {
        SharedHttp.base.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS) // 慢模型首字慢也不断
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    fun streamChat(
        store: Store, tools: List<Tool>, history: List<Msg>, heavy: Boolean = false,
        contextHint: String = "", imageDataUri: String = "", modelOverride: String = "",
        // 自动工具路由借另一份聊天配置说话时指定它（当前选中 toolcall 也能聊）；
        // suppressTools=路由已选过工具、聊天这步不再带 tools 防二次乱选
        chatProfile: AutoToolRouter.Resolved? = null,
        suppressTools: Boolean = false, toolPolicyOverride: String = "",
        // 限定词范围：通话传 VOICE，其余按 heavy 分工作/聊天
        qualifierScope: QualifierScope? = null,
        onChunk: (String) -> Unit, onDone: () -> Unit, onErr: (String) -> Unit,
        // 模型一次返回的全部 tool_calls：(工具名, 参数JSON) 列表，
        // 调用方逐个真执行（队列封顶），不许只执行第一个
        onToolCall: (List<Pair<String, String>>) -> Unit
    ) {
        // AP1 注入：目标/计划/编程/Skill/知识条目/环境（命中才带）
        val lastUserText = history.lastOrNull {
            it.role == "user" }?.text.orEmpty()
        val ap1Hint = runCatching {
            Ap1State.hintForModel(store.appContext(), lastUserText)
        }.getOrDefault("")
        // 限定词注入排在记忆（contextHint 里）前面：层级
        // 硬规矩 > 限定词 > 记忆，文案里已标明冲突怎么算。
        // 主聊天/工作区/通话/工具汇总/本地模型全走这里一处。
        val qualifierHint = runCatching {
            store.qualifierHint(
                qualifierScope ?: if (heavy) QualifierScope.WORK
                else QualifierScope.CHAT, lastUserText)
        }.getOrDefault("")
        val effContextHint = listOf(qualifierHint, contextHint, ap1Hint)
            .filter { it.isNotBlank() }.joinToString(" ")
        val effBase = chatProfile?.profile?.baseUrl ?: store.baseUrl
        val effKey = chatProfile?.apiKey(store) ?: store.apiKey
        val effModel = chatProfile?.profile?.model ?: store.model
        // 本地模型：真走本机推理，断网可用，不支持工具/图片就明说
        if (chatProfile == null && store.useLocalModel && modelOverride.isBlank()) {
            if (imageDataUri.isNotEmpty()) {
                onErr("本地模型看不了照片，换云端图片模型再发"); return
            }
            val gen = ++streamGen
            val system = (if (heavy)
                "你是 Aperio，在本机运行。回答简洁，先拆步骤，没完成就明说。"
                else "你是 Aperio，在本机运行。用中文简洁回答，失败明说。") +
                "严格执行用户指令：按用户说的原样办，对象/数量/时间/范围不擅自增删改，" +
                "没让做的不要自作主张扩大；用户说只做某件、不要某件、别做某件，严格照办。" +
                "多件事逐件办完逐件核对再汇报，哪件没办成明说哪件和原因，不许笼统说都好了。" +
                "听不懂或有两种理解且结果差别大时，先问一句确认，不要猜着执行；" +
                "差别不大时按最合理理解直接办并在回复里说明。用户中途补充或改口时，" +
                "把原要求和补充合并理解，以最新说法为准，不重复已完成的部分。" + 
                "你不能执行工具、不能打开应用、不能设提醒；用户要办事时" +
                "告诉他直接说触发词（如「打开微信」「明天7点提醒我」），" +
                "不要假装已经办了。" +
                (if (effContextHint.isEmpty()) "" else " " + effContextHint)
            // 本地模型同样不能被旧假调用历史带偏
            val cleanHistory = history.map { m ->
                if (m.role == "assistant") m.copy(
                    text = FakeToolCallGuard.sanitizeAssistantHistory(m.text))
                else m
            }
            // 本地模型逐 token 回调：合并成批再上界面，
            // 不逐字刷气泡（云端路径同样的节流，首批立刻出）
            val localPending = StringBuilder()
            var localLastFlushMs = 0L
            var localTotalLen = 0
            // 本地模型主路径共用假调用拦截：以前只有唤醒窗查，
            // 主聊天本地模型仿冒标注/假报完成直接上屏落盘
            val localFull = StringBuilder()
            var localFake = false
            var localEmitted = false
            var localHold = true
            val localLastUser = history.lastOrNull {
                it.role == "user" }?.text.orEmpty()
            var localTooLong = false
            fun flushLocal() {
                if (localPending.isEmpty() || localFake) return
                val text = localPending.toString()
                localPending.setLength(0)
                localLastFlushMs = System.currentTimeMillis()
                localEmitted = true
                runOnUiThread { if (gen == streamGen) onChunk(text) }
            }
            LocalEngine.chat(store.localModelPath, cleanHistory, system,
                onChunk = { chunk ->
                    if (localFull.length > AUDIT_MAX_STREAM_CHARS)
                        localTooLong = true
                    else localFull.append(chunk)
                    if (!localFake && FakeToolCallGuard.looksLike(
                            localFull.toString(), localLastUser)) {
                        localFake = true
                        localPending.setLength(0)
                    }
                    if (!localFake) {
                        localPending.append(chunk)
                        localTotalLen += chunk.length
                        if (localHold &&
                            (localFull.length >= 240 ||
                                (localFull.length >= 30 &&
                                    chunk.any { it in "。！？\n" })))
                            localHold = false
                        val interval = when {
                            localTotalLen < 1500 -> 66L
                            localTotalLen < 6000 -> 120L
                            localTotalLen < 15000 -> 200L
                            else -> 320L
                        }
                        if (!localHold &&
                            System.currentTimeMillis() -
                                localLastFlushMs >= interval)
                            flushLocal()
                    }
                },
                onDone = {
                    if (localTooLong) {
                        flushLocal()
                        runOnUiThread {
                            if (gen == streamGen) {
                                onChunk("\n\n（回复超过长度上限，已停止接收）")
                                onDone()
                            }
                        }
                    } else if (localFake) {
                        val correction = if (localEmitted)
                            "\n\n更正：上一段只是把工具写成文字，" +
                                "没有真正执行，也没有拿到结果。"
                        else FakeToolCallGuard.replacementFor(
                            localFull.toString())
                        runOnUiThread {
                            if (gen == streamGen) {
                                onChunk(correction); onDone()
                            }
                        }
                    } else {
                        flushLocal()
                        runOnUiThread {
                            if (gen == streamGen) onDone() }
                    }
                },
                onErr = { err ->
                    if (!localFake) flushLocal()
                    runOnUiThread { if (gen == streamGen) onErr(err) }
                })
            return
        }
        if (effKey.isBlank()) {
            onErr("请先在模型配置填 API 密钥（配置：" +
                (chatProfile?.profile?.name ?: store.profileName) + "）"); return
        }
        if (effModel.isBlank()) { onErr("请先在模型配置填模型名"); return }
        // https 混淆地址（https://a@b 等）用 HostGuard 拦，密钥不发
        if (!HostGuard.requireHttpsForKey(effBase, effKey)) {
            onErr(HostGuard.KEY_NOT_SENT_TEXT + "，请在模型配置检查"); return
        }
        val gen = ++streamGen
        // 自动判断：支持/未知带工具，纯聊天不带；未知模型报错说不支持就自动关重试一次并记住。
        // 反过来 toolcall 这类必须带 tools、或接口不支持流式，也各重试一次，不来回循环。
        fun attempt(withTools: Boolean, withThinking: Boolean = true,
            stream: Boolean = true, toolsRetryDone: Boolean = false,
            streamRetryDone: Boolean = false,
            transientRetryDone: Boolean = false,
            zeroRetryDone: Boolean = false,
            correctiveHint: String = "") {
        // 429/超时/连接失败且尚未输出任何 chunk/toolcall 时，
        // 退避约 2 秒自动重试一次（Retry-After 封顶 10 秒）；
        // 与 tools/stream/thinking 降级重试共用预算标记、互不无限循环；
        // Stop/代次取消后不重试（睡醒先核对代次）
        fun scheduleTransientRetry(delayMs: Long) {
            AppExecutors.launch {
                try { Thread.sleep(delayMs) } catch (_: Exception) { }
                if (gen == streamGen && !Stop.stopped) {
                    attempt(withTools, withThinking, stream,
                        toolsRetryDone = toolsRetryDone,
                        streamRetryDone = streamRetryDone,
                        transientRetryDone = true,
                        zeroRetryDone = zeroRetryDone,
                        correctiveHint = correctiveHint)
                }
            }
        }
        val effectiveModel = modelOverride.ifBlank { effModel }
        val nativeGemini = GeminiNative.isNative(
            effBase, effKey, effectiveModel)
        val nativeAnthropic = !nativeGemini &&
            AnthropicNative.isNative(effBase, effKey, effectiveModel)
        // Anthropic 流式逐行喂 StreamParser（tool_use 参数碎片
        // 拼齐才给整条调用）；finish() 收尾判定在读完后查
        val anthropicStream = if (nativeAnthropic)
            AnthropicNative.StreamParser() else null
        // 两家原生 Parsed 字段同形，统一映射成一份，
        // 下面的正文/工具/错误处理只写一遍
        fun nativeParsedOf(json: JSONObject?,
                           streamEvent: Boolean):
                GeminiNative.Parsed? = when {
            nativeGemini -> GeminiNative.parseResponse(json)
            nativeAnthropic -> {
                val p = if (streamEvent)
                    anthropicStream!!.feed(json)
                else AnthropicNative.parseResponse(json)
                GeminiNative.Parsed(p.text, p.reasoning,
                    p.calls.map {
                        GeminiNative.ToolCall(it.name, it.argsJson,
                            it.id)
                    }, p.error)
            }
            else -> null
        }
        // 思考程度只作用于主模型请求；通话语音模型不带思考参数，保通话快。
        // 借聊天配置说话时用那份配置自己的思考档位，不串当前配置的
        val thinkingBody = JSONObject()
        val thinkingHint = if (withThinking && modelOverride.isBlank())
            ThinkingSupport.apply(thinkingBody, effBase, effectiveModel,
                chatProfile?.profile?.thinking ?: store.thinkingLevel,
                if (chatProfile != null)
                    chatProfile.profile.caps.thinking ==
                        ModelCapabilities.NO
                else store.thinkingLearnedOff())
        else ""
        val toolVerdict = when {
            modelOverride.isNotBlank() -> store.modelToolVerdict(modelOverride)
            chatProfile != null -> when (chatProfile.profile.caps.tools) {
                ModelCapabilities.YES -> ModelToolSupport.Verdict.SUPPORTED
                ModelCapabilities.NO -> ModelToolSupport.Verdict.UNSUPPORTED
                else -> ModelToolSupport.verdict(effModel, null)
            }
            else -> store.modelToolVerdict()
        }
        // 工具规矩放系统提示最后：本次请求真带 tools 才许调用；
        // 纯聊天模型（如 glm-4-flash）必须明说办不了，绝不把调用写成正文。
        val toolPolicy = when {
            // 自动路由已选过/已执行工具时由调用方给准话术，
            // 不再套「纯聊天办不了」那套误导模型
            toolPolicyOverride.isNotEmpty() -> toolPolicyOverride
            withTools -> "需要办事时只能通过接口的 tool_calls 真正调用工具，" +
                "禁止在正文里写「工具·…」或声称正在调用来冒充；" +
                "禁止写「【直达执行·…】」标注，那是系统在工具真跑完后才加的；" +
                "删文件有 delete_files 工具真调用，不要说没有删文件工具；" +
                "生图有 generate_image、生视频有 generate_video 真调用，" +
                "用户要画图/来一张图/生成视频就调用它们，不要说生图/视频" +
                "工具没挂进来，也不要只回描述词冒充已生成；" +
                "没拿到工具结果前不要声称已完成。" +
                "用户一句话里有几件互相独立的事，就在同一次回复里" +
                "把几个工具都调用上（最多 8 个），不要只调用第一个" +
                "就停下；有先后依赖的才分步。"
            toolVerdict == ModelToolSupport.Verdict.UNSUPPORTED ->
                "当前模型是纯聊天模型，本次请求没有工具：你不能联网搜索、" +
                    "打开应用、读取本机状态或执行任何工具。禁止输出工具清单、" +
                    "禁止写「工具·…」、禁止声称正在调用或已经执行。" +
                    "用户要办事或查实时信息时，明说当前模型办不了，并请他说" +
                    "直达触发词（如「搜索…」「打开…」「生成图片 一只猫」" +
                    "「生成视频 海边日落」「查看附近的酒店」），" +
                    "生图/生视频工具在本机清单里、直达能真走，不要说没挂进来；" +
                    "或切换支持工具的模型；普通聊天正常回答。" +
                    "历史里若有把工具写成文字的旧回复，那是没有真正执行的，不要延续。"
            else -> "本次请求没有提供工具：不要写「工具·…」冒充调用，" +
                "不要声称正在搜索、打开或执行；需要实时信息或办事时明说这次办不了，" +
                "并给出直达触发词或切换模型建议。"
        }
        val arr = JSONArray()
        arr.put(JSONObject().put("role", "system").put("content",
            (if (heavy) "你是 Aperio，现在是工作区的重任务/长任务模式：先拆步骤，多步推进，每步验证结果，没完成就明说卡在哪，不要假装完成。工具直接执行，只有支付购买类、可能扣费的生成图片/视频等用户确认。"
            else if (withTools) "你是 Aperio，普通聊天全能力：能聊也能办事，需要时真调用工具，失败明说，不要假装成功。"
            else "你是 Aperio。用中文正常聊天，失败和办不了都明说，不要假装成功。") +
                (if (effContextHint.isEmpty()) "" else " $effContextHint") +
                (if (thinkingHint.isEmpty()) "" else " $thinkingHint") +
                " " + "严格执行用户指令：按用户说的原样办，对象/数量/时间/范围不擅自增删改，" +
                "没让做的不要自作主张扩大；用户说只做某件、不要某件、别做某件，严格照办。" +
                "多件事逐件办完逐件核对再汇报，哪件没办成明说哪件和原因，不许笼统说都好了。" +
                "听不懂或有两种理解且结果差别大时，先问一句确认，不要猜着执行；" +
                "差别不大时按最合理理解直接办并在回复里说明。用户中途补充或改口时，" +
                "把原要求和补充合并理解，以最新说法为准，不重复已完成的部分。" +
                (if (correctiveHint.isEmpty()) "" else " " + correctiveHint) +
                toolPolicy))
        val ap1Layers = runCatching {
            Ap1State.contextLayers(store.appContext())
        }.getOrDefault(0)
        val hist = historyForModel(history,
            maxMsgs = if (ap1Layers > 0) ap1Layers * 2 else 400,
            maxChars = ContextBudget.limitChars(modelOverride.ifBlank { effModel }))
        hist.forEachIndexed { i, it ->
            if (imageDataUri.isNotEmpty() && i == hist.lastIndex && it.role == "user") {
                // 附照片：文字+图片一起给图片模型（OpenAI 兼容 image_url 格式）
                val parts = JSONArray()
                parts.put(JSONObject().put("type", "text").put("text", it.text))
                val img = JSONObject().put("url", imageDataUri)
                parts.put(JSONObject().put("type", "image_url").put("image_url", img))
                arr.put(JSONObject().put("role", it.role).put("content", parts))
            } else {
                arr.put(JSONObject().put("role", it.role).put("content", it.text))
            }
        }
        val bodyObj = JSONObject().put("model", effectiveModel).put("messages", arr)
            .put("stream", stream)
        // 原生思考参数（thinking/reasoning_effort/enable_thinking 等）并进请求体
        val thinkingKeys = thinkingBody.keys()
        while (thinkingKeys.hasNext()) {
            val k = thinkingKeys.next(); bodyObj.put(k, thinkingBody.opt(k))
        }
        if (withTools) bodyObj.put("tools", toolsJson(tools))
        val req = modelRequest(effBase, effKey, bodyObj)
        val call = httpClient.newCall(req)
        currentCall = call
        call.enqueue(object : Callback {
            override fun onFailure(c: Call, e: IOException) {
                if (gen != streamGen || Stop.stopped || c.isCanceled()) return
                // 连接失败/超时：还没输出过任何内容，退避 2 秒重试一次
                if (!transientRetryDone) {
                    scheduleTransientRetry(2_000L)
                    return
                }
                runOnUiThread {
                    if (gen == streamGen) onErr(
                        "网络失败：连不上模型接口，检查网络或接口地址" +
                            "（已自动重试一次仍失败）")
                }
            }

            override fun onResponse(c: Call, r: Response) {
              // 成功流式路径以前不关响应，连接回不了池、下一轮重握手；
              // use{} 保证读完/[DONE]/停止/报错都关（已发出的 chunk 是字符串）
              r.use {
                if (!r.isSuccessful) {
                    val detail = try { SharedHttp.limitedTruncate(r, 8192).take(500) } catch (_: Exception) { null }
                    if (gen != streamGen) return
                    // 限流/超时且尚未输出：退避重试一次，
                    // Retry-After 秒数封顶 10 秒、下限 2 秒
                    if ((r.code == 429 || r.code == 408) &&
                        !transientRetryDone && !Stop.stopped &&
                        !c.isCanceled()) {
                        val retryAfterSec = r.header("Retry-After")
                            ?.trim()?.toLongOrNull()
                        scheduleTransientRetry(
                            ((retryAfterSec ?: 2L) * 1000L)
                                .coerceIn(2_000L, 10_000L))
                        return
                    }
                    // 模型不支持工具：自动关掉、记住、不用工具重试一次，用户无感
                    if (withTools && !toolsRetryDone && !Stop.stopped &&
                        ModelToolSupport.looksLikeToolsUnsupported(r.code, detail)
                    ) {
                        if (chatProfile == null) store.learnToolSupport(false)
                        attempt(false, withThinking, stream,
                            toolsRetryDone = true,
                            streamRetryDone = streamRetryDone,
                            transientRetryDone = transientRetryDone,
                            zeroRetryDone = zeroRetryDone,
                            correctiveHint = correctiveHint)
                        return
                    }
                    // toolcall 这类必须带 tools：带上重试一次，不误报模型不对
                    if (!withTools && !toolsRetryDone && !Stop.stopped &&
                        ModelToolSupport.looksLikeToolsRequired(r.code, detail)
                    ) {
                        attempt(true, withThinking, stream,
                            toolsRetryDone = true,
                            streamRetryDone = streamRetryDone,
                            transientRetryDone = transientRetryDone,
                            zeroRetryDone = zeroRetryDone,
                            correctiveHint = correctiveHint)
                        return
                    }
                    // 接口不支持流式：关流式重试一次，整段 JSON 照样解析
                    if (stream && !streamRetryDone && !Stop.stopped &&
                        ModelToolSupport.looksLikeStreamUnsupported(
                            r.code, detail)
                    ) {
                        if (chatProfile == null) store.learnStreamOff()
                        attempt(withTools, withThinking, stream = false,
                            toolsRetryDone = toolsRetryDone,
                            streamRetryDone = true,
                            transientRetryDone = transientRetryDone,
                            zeroRetryDone = zeroRetryDone,
                            correctiveHint = correctiveHint)
                        return
                    }
                    // 思考参数被接口拒绝：记住并停传重试一次，不让档位把聊天弄坏
                    if (withThinking && thinkingBody.length() > 0 && !Stop.stopped &&
                        ThinkingSupport.looksLikeThinkingUnsupported(r.code, detail)
                    ) {
                        if (chatProfile == null) store.learnThinkingOff()
                        attempt(withTools, false, stream,
                            toolsRetryDone = toolsRetryDone,
                            streamRetryDone = streamRetryDone,
                            transientRetryDone = transientRetryDone,
                            zeroRetryDone = zeroRetryDone,
                            correctiveHint = correctiveHint)
                        return
                    }
                    runOnUiThread {
                        if (gen == streamGen) onErr(httpErrorText(r.code, detail) +
                            (if ((r.code == 429 || r.code == 408) &&
                                transientRetryDone)
                                "（已自动重试一次仍失败）" else "") +
                            if (imageDataUri.isNotEmpty())
                                "。附了照片要用图片模型（如 glm-4v-flash），纯聊天/工具模型看不了图"
                            else "")
                    }
                    return
                }
                if (!stream) {
                    // 关流式重试的整段 JSON：正文和 tool_calls 同样解析，不丢工具
                    val raw = try {
                        SharedHttp.limitedTruncate(r, 2 * 1024 * 1024)
                    } catch (_: Exception) { "" }
                    val nativeParsed = nativeParsedOf(
                        runCatching { JSONObject(raw) }.getOrNull(),
                        streamEvent = false)
                    val message = if (nativeGemini ||
                        nativeAnthropic) null else runCatching {
                        JSONObject(raw).getJSONArray("choices")
                            .getJSONObject(0).getJSONObject("message")
                    }.getOrNull()
                    val content = nativeParsed?.text
                        ?: (message?.opt("content") as? String).orEmpty()
                    val calls = message?.optJSONArray("tool_calls")
                    // 全部 tool_calls 都收下逐个执行，不只取第一个
                    val toolCalls: List<Pair<String, String>> =
                        if (nativeParsed != null)
                            nativeParsed.calls.map { it.name to it.argsJson }
                        else if (calls != null) (0 until calls.length())
                            .map { calls.optJSONObject(it).toolCallParts() }
                            .filter { it.first.isNotEmpty() }
                        else emptyList()
                    if (toolCalls.isNotEmpty() && withTools &&
                        chatProfile == null)
                        store.learnToolSupport(true)
                    // 带真工具结果汇总时模型复述「已删除 N 个」是
                    // 真的，不按假声称拦（传豁免标记给检测）
                    val summaryMode =
                        "工具已逐个真正执行" in contextHint
                    val lastUser = history.lastOrNull {
                        it.role == "user" }?.text.orEmpty()
                    val zeroVerdict = ZeroActionGuard.verdict(
                        lastUser, content, toolCalls.size,
                        summaryMode = summaryMode,
                        alreadyRetried = zeroRetryDone,
                        withTools = withTools)
                    if (zeroVerdict ==
                        ZeroActionGuard.Verdict.REJECT_RETRY &&
                        !Stop.stopped && !c.isCanceled()) {
                        // 零动作假完成第一次：不上屏，带纠正令真重试一次
                        attempt(withTools, withThinking, stream,
                            toolsRetryDone = toolsRetryDone,
                            streamRetryDone = streamRetryDone,
                            transientRetryDone = transientRetryDone,
                            zeroRetryDone = true,
                            correctiveHint = ZeroActionGuard.retryHint)
                        return
                    }
                    runOnUiThread {
                        if (gen != streamGen) return@runOnUiThread
                        when {
                            Stop.stopped || c.isCanceled() -> onDone()
                            toolCalls.isNotEmpty() &&
                                !auditToolCallsExecutable(withTools,
                                    toolCalls.size) -> onErr(
                                "本轮没带工具，模型却返回了 tool_calls，" +
                                    "未执行；需要办事请切换支持工具的模型" +
                                    "或说直达触发词")
                            toolCalls.any {
                                auditToolArgTooLong(it.second) } -> onErr(
                                "模型返回的工具参数超过 " +
                                    AUDIT_MAX_TOOL_ARG_CHARS +
                                    " 字上限，未截断、未执行；" +
                                    "把要求拆小一点再试")
                            toolCalls.isNotEmpty() -> {
                                // 带 tool_calls 的前言含完成式是
                                // 预先假报，丢弃不上屏
                                if (content.isNotBlank() &&
                                    !FakeToolCallGuard.looksLike(
                                        content, lastUser) &&
                                    !FakeToolCallGuard
                                        .containsCompletionClaim(
                                            content, lastUser))
                                    onChunk(content)
                                onToolCall(toolCalls)
                            }
                            content.isBlank() -> onErr(
                                nativeParsed?.error?.takeIf {
                                    it.isNotBlank()
                                } ?: "模型没返回内容，换个说法或检查模型配置")
                            zeroVerdict ==
                                ZeroActionGuard.Verdict.HANDOFF ->
                                onChunk(ZeroActionGuard.handoffText(
                                    zeroRetryDone, withTools))
                            FakeToolCallGuard.looksLike(content,
                                lastUser, allowClaim = summaryMode) ->
                                onChunk(FakeToolCallGuard.replacementFor(content))
                            else -> { onChunk(content); onDone() }
                        }
                    }
                    return
                }
                // 流式 tool_calls 按 index 分组攒：每个 index 是一个
                // 工具，名字/参数分片各自拼回，全部逐个执行；
                // 以前只攒 index 0，其余工具被丢掉
                // 分组键优先调用 id（有些接口不给 index），没有再用
                // index；LinkedHashMap 保持到达顺序即执行顺序
                val streamCallNames = mutableMapOf<String, String>()
                val streamCallArgs = mutableMapOf<String, StringBuilder>()
                val streamCallArgsOverflow = mutableSetOf<String>()
                val streamStartedAt = System.currentTimeMillis()
                var streamLimitError = ""
                val nativeCalls = mutableListOf<Pair<String, String>>()
                // 片段合并：50~140ms 一批再抛给界面，所有调用路径
                // （聊天/工作/通话/浮窗）都不再逐 token 换整个列表；
                // 结束/工具调用/报错前先 flush，尾巴不丢、顺序不变
                val pendingChunk = StringBuilder()
                var lastChunkFlushMs = 0L
                // 假工具调用拦截：无工具请求先攒一小段再上屏，
                // 认出「工具·…」冒充调用就整段扣下，结束时换成明说未执行；
                // 已上屏后才露馅的，扣下后半段并追加更正，不让假结果留着。
                val fullReply = StringBuilder()
                var fakeToolText = false
                var nextFakeCheckAt = 0
                var emittedChunk = false
                // 带工具的模型也会仿冒【直达执行·…】假报完成，
                // 首片一律先扣一小段查过再上屏（见下面放行条件）
                var holdInitialChunk = true
                val summaryMode =
                    "工具已逐个真正执行" in contextHint
                val lastUserText = history.lastOrNull {
                    it.role == "user" }?.text.orEmpty()
                fun flushChunk() {
                    if (pendingChunk.isEmpty()) return
                    val text = pendingChunk.toString()
                    pendingChunk.setLength(0)
                    lastChunkFlushMs = System.currentTimeMillis()
                    emittedChunk = true
                    runOnUiThread { if (gen == streamGen) onChunk(text) }
                }
                var nativeError = ""
                val nativeCallSeen = mutableSetOf<String>()
                // 接口无视 stream=true 直接回整段 JSON 时攒下来，读完按非流式解析，
                // 不然正文和 tool_calls 全被当非 SSE 行丢掉、只剩空气泡
                val rawJson = StringBuilder()
                try {
                    r.body?.source()?.let { src ->
                        while (!src.exhausted() && !Stop.stopped && gen == streamGen) {
                            if (System.currentTimeMillis() - streamStartedAt >
                                AUDIT_MAX_STREAM_MS) {
                                streamLimitError = "回复超过时长上限（10 分钟），" +
                                    "已停止接收，未执行工具"
                                break
                            }
                            val line = src.readUtf8Line() ?: break
                            if (line.length > 1024 * 1024) {
                                streamLimitError = "模型返回单行数据过大，" +
                                    "已停止接收，未执行工具"
                                break
                            }
                            if (!line.startsWith("data:")) {
                                if (line.isNotBlank() &&
                                    rawJson.length < 2 * 1024 * 1024)
                                    rawJson.append(line)
                                continue
                            }
                            val data = line.removePrefix("data:").trim()
                            if (data == "[DONE]") break
                            try {
                                val dataJson = JSONObject(data)
                                val nativeParsed = nativeParsedOf(
                                    dataJson, streamEvent = true)
                                if (nativeParsed != null &&
                                    nativeParsed.error.isNotBlank()) {
                                    nativeError = nativeParsed.error
                                }
                                val delta = if (nativeGemini ||
                                    nativeAnthropic) null else
                                    dataJson.getJSONArray("choices")
                                        .getJSONObject(0)
                                        .getJSONObject("delta")
                                // content 有时不是文字（如图片结构），不是文字就不往气泡里倒
                                val content = nativeParsed?.text
                                    ?: delta?.opt("content") as? String ?: ""
                                if (content.isNotEmpty()) {
                                    if (fullReply.length + content.length >
                                        AUDIT_MAX_STREAM_CHARS) {
                                        streamLimitError =
                                            "回复超过长度上限（" +
                                                AUDIT_MAX_STREAM_CHARS +
                                                " 字），已停止接收，未执行工具"
                                        break
                                    }
                                    fullReply.append(content)
                                    // 假调用检测每攒 32 字查一次（结束再
                                    // 全查兜底）：以前逐 token 对尾巴
                                    // 800 字跑三组正则，白吃 CPU
                                    if (!fakeToolText &&
                                        (fullReply.length >= nextFakeCheckAt ||
                                            // 【开头可能是仿冒直达标注，
                                            // 逐片查，不等 32 字抽查间隔
                                            fullReply.startsWith("【"))) {
                                        nextFakeCheckAt =
                                            fullReply.length + 32
                                        if (FakeToolCallGuard.looksLike(
                                                fullReply.takeLast(1600)
                                                    .toString(),
                                                lastUserText,
                                                allowClaim = summaryMode)) {
                                            fakeToolText = true
                                            pendingChunk.setLength(0)
                                        }
                                    }
                                    if (!fakeToolText) {
                                        pendingChunk.append(content)
                                        // 首句说完且没露馅就放行流式，
                                        // 不为防假调用把正常回复攒成整段
                                        if (holdInitialChunk &&
                                            (fullReply.length >= 240 ||
                                                // 带 tools 时前言可能
                                                // 预先假报完成，扣到
                                                // 第一句说完查过再放行；
                                                // 无 tools 攒够 12 字且
                                                // 不是标注开头就放行
                                                (!withTools &&
                                                    fullReply.length >= 12 &&
                                                    !fullReply.startsWith("【")) ||
                                                (fullReply.length >= 30 &&
                                                    content.any {
                                                        it in "。！？\n"
                                                    })))
                                            holdInitialChunk = false
                                        // 合并间隔随回复变长放宽：
                                        // 短回复 50ms 跟手，长回复
                                        // 90/140ms，少刷整段文本布局
                                        // 间隔对齐帧节奏并随长度放宽：
                                        // 50ms 一刷长文排版跟不上帧，
                                        // 66/120/200ms 肉眼仍是流式，
                                        // 主线程少一半排版+滚动测量
                                        val flushInterval = when {
                                            fullReply.length < 1500 -> 66L
                                            fullReply.length < 6000 -> 120L
                                            fullReply.length < 15000 -> 200L
                                            else -> 320L
                                        }
                                        if (!holdInitialChunk &&
                                            System.currentTimeMillis() -
                                                lastChunkFlushMs >=
                                                flushInterval)
                                            flushChunk()
                                    }
                                }
                                if (nativeParsed != null) {
                                    // 原生 functionCall 一次给全参数，
                                    // 几个全收；同一调用在后续片
                                    // 重复出现只算一次
                                    nativeParsed.calls.forEach { call ->
                                        val signature = call.id + "\n" +
                                            call.name + "\n" +
                                            call.argsJson
                                        if (!nativeCallSeen.add(signature)) {
                                            return@forEach
                                        }
                                        if (call.name.isNotEmpty())
                                            nativeCalls +=
                                                call.name to call.argsJson
                                    }
                                }
                                val calls = delta?.optJSONArray("tool_calls")
                                if (calls != null) {
                                    for (ci in 0 until calls.length()) {
                                        val callObj = calls.getJSONObject(ci)
                                        val callId =
                                            callObj.cleanToolString("id")
                                        val idx = if (callId.isNotEmpty())
                                            "id:" + callId
                                        else "idx:" +
                                            callObj.optInt("index", ci)
                                        // 每个调用各攒各的，全部执行
                                        // 后续片 name 常是 JSON null，清洗后为空，
                                        // 不覆盖第一片真名；名字被拆片发时拼回去
                                        val (n, a) = callObj.toolCallParts()
                                        val curName =
                                            streamCallNames[idx].orEmpty()
                                        if (n.isNotEmpty())
                                            streamCallNames[idx] = when {
                                                curName.isEmpty() ||
                                                    n == curName -> n
                                                n.startsWith(curName) -> n
                                                curName.startsWith(n) ->
                                                    curName
                                                else -> curName + n
                                            }
                                        else if (idx !in streamCallNames)
                                            streamCallNames[idx] = ""
                                        val argsBuf = streamCallArgs
                                            .getOrPut(idx) { StringBuilder() }
                                        // 参数分片两种发法都认：增量片
                                        // 拼上，累积整段就替换不重复拼
                                        val curArgs = argsBuf.toString()
                                        if (a.isNotEmpty() &&
                                            argsBuf.length + a.length >
                                                AUDIT_MAX_TOOL_ARG_CHARS &&
                                            !a.startsWith(curArgs))
                                            streamCallArgsOverflow += idx
                                        if (a.isNotEmpty() &&
                                            argsBuf.length <
                                                AUDIT_MAX_TOOL_ARG_CHARS) when {
                                            curArgs.isEmpty() ->
                                                argsBuf.append(a)
                                            a == curArgs ||
                                                curArgs.startsWith(a) -> Unit
                                            a.startsWith(curArgs) -> {
                                                argsBuf.setLength(0)
                                                argsBuf.append(a)
                                            }
                                            else -> argsBuf.append(a)
                                        }
                                    }
                                }
                            } catch (_: Exception) { }
                        }
                    }
                } catch (_: Exception) {
                    // 还没输出 chunk/toolcall 就断线：退避重试一次；
                    // 已输出过的不重试，防重复回复/重复计费
                    if (!transientRetryDone && !emittedChunk &&
                        fullReply.isEmpty() && nativeCalls.isEmpty() &&
                        streamCallNames.values.all { it.isEmpty() } &&
                        gen == streamGen && !Stop.stopped &&
                        !c.isCanceled()) {
                        scheduleTransientRetry(2_000L)
                        return
                    }
                    if (!fakeToolText) flushChunk()
                    if (gen == streamGen && !Stop.stopped && !c.isCanceled()) {
                        runOnUiThread {
                            if (gen == streamGen) onErr("读取回复失败：网络中断，稍后再试")
                        }
                    }
                    return
                }
                // 整段 JSON 兜底：SSE 一行没解析出东西时，按非流式 message 解析
                if (nativeCalls.isEmpty() &&
                    streamCallNames.values.all { it.isEmpty() } &&
                    fullReply.isEmpty() && rawJson.isNotEmpty()) {
                    val nativeParsed = nativeParsedOf(runCatching {
                        JSONObject(rawJson.toString())
                    }.getOrNull(), streamEvent = false)
                    if (nativeParsed != null &&
                        nativeParsed.error.isNotBlank()) {
                        nativeError = nativeParsed.error
                    }
                    val message = if (nativeGemini ||
                        nativeAnthropic) null else runCatching {
                        JSONObject(rawJson.toString()).getJSONArray("choices")
                            .getJSONObject(0).getJSONObject("message")
                    }.getOrNull()
                    val content = nativeParsed?.text
                        ?: (message?.opt("content") as? String).orEmpty()
                    if (content.isNotEmpty()) {
                        fullReply.append(content)
                        if (FakeToolCallGuard.looksLike(content,
                                lastUserText, allowClaim = summaryMode))
                            fakeToolText = true
                        else pendingChunk.append(content)
                    }
                    if (nativeParsed != null) {
                        nativeParsed.calls.forEach { call ->
                            if (call.name.isNotEmpty())
                                nativeCalls += call.name to call.argsJson
                        }
                    }
                    val calls = message?.optJSONArray("tool_calls")
                    if (calls != null) for (ci in 0 until calls.length()) {
                        val callObj = calls.optJSONObject(ci) ?: continue
                        val (n, a) = callObj.toolCallParts()
                        if (n.isNotEmpty()) {
                            streamCallNames["idx:" + ci] = n
                            streamCallArgs.getOrPut("idx:" + ci) {
                                StringBuilder() }.append(a)
                        }
                    }
                }
                // Anthropic 流收尾判定：max_tokens 截断/refusal
                // 拒绝/流中 error 时，已收到的工具调用可能不完整，
                // 一律不执行并明说（finish error 判定）
                val anthropicFinishError =
                    anthropicStream?.finish()?.error.orEmpty()
                if (anthropicFinishError.isNotBlank() &&
                    nativeError.isBlank())
                    nativeError = anthropicFinishError
                // 本轮全部工具调用（按到达顺序），逐个执行
                val toolCalls: List<Pair<String, String>> =
                    if (nativeCalls.isNotEmpty()) nativeCalls.toList()
                    else streamCallNames.entries
                        .filter { it.value.isNotEmpty() }
                        .map { it.value to
                            streamCallArgs[it.key]?.toString().orEmpty() }
                // 结束全量查一次假调用（流中是窗口抽查，
                // 只查尾巴会漏掉前段的假标注/假完成式）
                if (!fakeToolText && fullReply.isNotEmpty() &&
                    FakeToolCallGuard.looksLike(
                        fullReply.toString(), lastUserText,
                        allowClaim = summaryMode))
                    fakeToolText = true
                // 真 tool_calls 到了才算模型支持工具；带了 tools 却只回
                // 假调用文字的未知模型，记住不支持，下次不再带工具试错。
                if (toolCalls.isNotEmpty() && withTools &&
                    chatProfile == null) store.learnToolSupport(true)
                else if (fakeToolText && withTools && chatProfile == null &&
                    toolVerdict == ModelToolSupport.Verdict.UNKNOWN &&
                    !FakeToolCallGuard.hasFalseToolScope(
                        fullReply.toString()) && !zeroRetryDone)
                    store.learnToolSupport(false)
                val zeroVerdict = ZeroActionGuard.verdict(
                    lastUserText, fullReply.toString(), toolCalls.size,
                    summaryMode = summaryMode,
                    alreadyRetried = zeroRetryDone,
                    withTools = withTools)
                if (zeroVerdict ==
                    ZeroActionGuard.Verdict.REJECT_RETRY &&
                    !emittedChunk && !Stop.stopped && !c.isCanceled() &&
                    streamLimitError.isEmpty() &&
                    anthropicFinishError.isBlank()) {
                    // 还没上屏的零动作假完成：整段扣下，带纠正令重试
                    pendingChunk.setLength(0)
                    attempt(withTools, withThinking, stream,
                        toolsRetryDone = toolsRetryDone,
                        streamRetryDone = streamRetryDone,
                        transientRetryDone = transientRetryDone,
                        zeroRetryDone = true,
                        correctiveHint = ZeroActionGuard.retryHint)
                    return
                }
                if (zeroVerdict == ZeroActionGuard.Verdict.HANDOFF &&
                    toolCalls.isEmpty() && !Stop.stopped &&
                    !c.isCanceled()) {
                    pendingChunk.setLength(0)
                    val correction = if (emittedChunk)
                        "\n\n更正：" + ZeroActionGuard.handoffText(
                            zeroRetryDone, withTools)
                    else ZeroActionGuard.handoffText(
                        zeroRetryDone, withTools)
                    runOnUiThread {
                        if (gen == streamGen) onChunk(correction)
                    }
                } else if (toolCalls.isNotEmpty()) {
                    // 真调用已到：假文字前言扣下不展示，正常前言照常上屏
                    if (fakeToolText) pendingChunk.setLength(0) else flushChunk()
                } else if (fakeToolText) {
                    pendingChunk.setLength(0)
                    if (!Stop.stopped && !c.isCanceled()) {
                        val correction = if (emittedChunk)
                            "\n\n更正：" +
                                FakeToolCallGuard.replacementFor(
                                    fullReply.toString())
                        else FakeToolCallGuard.replacementFor(
                            fullReply.toString())
                        runOnUiThread {
                            if (gen == streamGen) onChunk(correction)
                        }
                    }
                } else flushChunk()
                runOnUiThread {
                    if (gen == streamGen) when {
                        Stop.stopped || c.isCanceled() -> onDone()
                        streamLimitError.isNotEmpty() -> {
                            onChunk("\n\n（" + streamLimitError + "）")
                            onDone()
                        }
                        anthropicFinishError.isNotBlank() &&
                            toolCalls.isNotEmpty() ->
                            onErr(anthropicFinishError)
                        toolCalls.isNotEmpty() &&
                            !auditToolCallsExecutable(withTools,
                                toolCalls.size) -> onErr(
                            "本轮没带工具，模型却返回了 tool_calls，" +
                                "未执行；需要办事请切换支持工具的模型" +
                                "或说直达触发词")
                        streamCallArgsOverflow.isNotEmpty() ||
                            toolCalls.any {
                                auditToolArgTooLong(it.second) } -> onErr(
                            "模型返回的工具参数超过 " +
                                AUDIT_MAX_TOOL_ARG_CHARS +
                                " 字上限，未截断、未执行；" +
                                "把要求拆小一点再试")
                        toolCalls.isNotEmpty() -> onToolCall(toolCalls)
                        nativeError.isNotBlank() &&
                            fullReply.isEmpty() -> onErr(nativeError)
                        anthropicFinishError.isNotBlank() -> {
                            // 有正文但被截断/拒绝收尾：正文照常，
                            // 尾巴明说没说完，不假装完整
                            onChunk("\n\n（" + anthropicFinishError +
                                "）")
                            onDone()
                        }
                        else -> onDone()
                    }
                }
              }
            }
        })
        }
        // 附照片时不带工具：图片模型多半不支持工具调用，带了只会报错。
        // 自动路由聊天步 suppressTools：工具已由选工具模型选过，不再带。
        attempt(!suppressTools && modelOverride.isBlank() &&
            imageDataUri.isEmpty() &&
            if (chatProfile != null)
                ModelToolSupport.verdict(effModel, null) !=
                    ModelToolSupport.Verdict.UNSUPPORTED &&
                    chatProfile.profile.caps.tools != ModelCapabilities.NO
            else store.modelToolsAuto(),
            // 学过这家接口不支持流式就直接非流式（借配置说话时不套当前配置的学习结果）
            stream = chatProfile != null || !store.streamLearnedOff())
    }
}
