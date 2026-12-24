package com.xlm.aperiolite.ui

import com.xlm.aperiolite.core.ErrorText

import com.xlm.aperiolite.core.SharedHttp

import android.accessibilityservice.AccessibilityService
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.StaticLayout
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.text.method.ArrowKeyMovementMethod
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.StyleSpan
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.Text as MlText
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.ServiceGuard
import com.xlm.aperiolite.core.ChannelHealth
import com.xlm.aperiolite.core.ChannelHealthLogic
import com.xlm.aperiolite.core.ChannelPolicy
import com.xlm.aperiolite.core.OneShotChat
import com.xlm.aperiolite.core.OneShotException
import com.xlm.aperiolite.core.translateFailureText
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.ModelRole
import com.xlm.aperiolite.data.ModelRoles
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.data.chatCompletionsUrl
import com.xlm.aperiolite.tools.ApAccessibilityService
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min
import java.net.URLEncoder

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexCircleTranslate1 by lazy { Regex("\\s+") }
private val cachedRegexCircleTranslate2 by lazy { Regex("(?i)^[\\w.\\- ]+\\.(rar|zip|apk|xapk|pdf|docx?|xlsx?|pptx?|mp4|mp3|jpg|png)$") }
private val cachedRegexCircleTranslate3 by lazy { Regex("&#(\\d+);") }
private val cachedRegexCircleTranslate4 by lazy { Regex("<[^>]+>") }
private val cachedRegexCircleTranslate5 by lazy { Regex("<item>(.*?)</item>",
            setOf(RegexOption.DOT_MATCHES_ALL)) }

/**
 * 圈选翻译：助手面板（长按底部横条唤起）里的入口，或悬浮球小窗触发。
 * 通道择优截当前屏（根 → Shizuku → 无障碍，不强制无障碍）→ 手指圈选
 * 松手轨迹自动吸附成方框（四角拖动调大小、框内拖动移位、调完重识别，
 * 框上方「选择文本」胶囊可选字复制）→
 * 本机 OCR 识别文字（图片不上传）→ 只把文字发给翻译模型在线
 * 翻译（不走谷歌）：绑了翻译角色且不是智谱免费路就走绑定模型
 * （分批并行不变、每批整段返回），没绑定走已配好的智谱免费
 * glm-4-flash 流式出字 → 译文按 OCR 段落框原位盖回
 * 原文位置（像谷歌翻译整页那样，底色取原气泡色，点屏幕切换原文），
 * 底部只留复制/原文译文/再圈/搜索/关闭小条；没框可盖时才退回卡片。
 * 识别器截屏后预热、同次服务内复用、
 * 销毁释放不常驻；网络连接共享、译文流式出字。
 * 没通道/没悬浮窗、没配智谱密钥都明说。
 */
class CircleTranslateService : Service() {
    companion object {
        @Volatile var running = false
        const val EXTRA_FAST_CAPTURE = "fast_capture"
        /** [fastCapture] 光点松手/小窗按钮入口：触发界面已瞬间收起，
         *  只等一帧就截，不再固定等 180ms；助手/桌面入口界面退下
         *  需要时间，保持原等待免得把触发界面截进去。 */
        fun start(ctx: Context, fastCapture: Boolean = false):
            Pair<Boolean, String> {
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(ctx))
                return false to "悬浮窗没开，圈选层浮不出来：先去设置→权限开启悬浮窗"
            val hasChannel = ChannelPolicy.bestShellChannel() != null ||
                ApAccessibilityService.instance != null
            if (!hasChannel && !ChannelPolicy.rootEnvironmentPresent(ctx))
                return false to "圈选需要一条已授权通道截屏：根、Shizuku、" +
                    "无障碍任一去设置→权限开启一条，不用全开"
            if (Build.VERSION.SDK_INT < 30 &&
                ChannelPolicy.bestShellChannel() == null &&
                !ChannelPolicy.rootEnvironmentPresent(ctx))
                return false to "这台系统太旧且根/Shizuku 没授权，截不了屏"
            return runCatching {
                ctx.startService(Intent(ctx, CircleTranslateService::class.java)
                    .putExtra(EXTRA_FAST_CAPTURE, fastCapture))
                true to "圈住文字，翻译或搜索"
            }.getOrElse { false to "圈选翻译启动失败，未打开" }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var root: FrameLayout? = null
    private var shot: Bitmap? = null
    private var hint: TextView? = null
    private var card: LinearLayout? = null
    private var topBar: LinearLayout? = null
    // 卡片放哪头：方框在下半屏时卡片去顶部，免得盖住方框下沿
    // 和底下按钮（真机反馈方框下面的点不了）；上半屏照旧放底部
    private var cardAtTop = false
    // 无原位译文时「原文/译文」在卡片里来回切，别点了没反应
    private var cardShowingOriginal = false
    private var cardBody: TextView? = null
    private var cardScroll: ScrollView? = null
    private var copySearchChip: TextView? = null
    private var lastSearchText = ""
    private var dimView: View? = null
    private var overlay: InPlaceOverlayView? = null
    private var drawView: CircleDrawView? = null
    // 框内 OCR 原文（选择文本用，含中文行，不只是待翻段落）
    private var lastOcrText = ""
    private var showTranslated = true
    @Volatile private var inPlaceSession = 0
    private var lastOriginal = ""
    private var lastTranslated = ""
    private var busy = false
    // OCR 预热标记 + 进度提示（识别/翻译/搜索期间顶栏文案动起来，
    // 用户知道在干活不是卡死；忙完自动停，不覆盖最终文案）
    @Volatile private var ocrWarmed = false
    // 整页 OCR 预跑缓存：圈选层出来后空闲时先识别整屏，
    // 用户点「整页翻译」直接用，不再点了才等 OCR
    private var wholeOcrResult: MlText? = null
    private var wholeOcrScale = 1f
    private var wholeOcrFor: Bitmap? = null
    private var wholeOcrInFlight = false
    private var wholePagePending = false
    // 智谱地址/密钥本次服务内缓存：分批并行翻译不每批重读配置解密
    @Volatile private var cachedZhipu: Pair<String, String>? = null
    // 翻译绑定路由判定本次服务内缓存：分批并行不每批重解析，
    // 一次圈选/整页全程走同一条路（改绑定要关掉圈选层重开）
    @Volatile private var cachedBoundRoute: Boolean? = null
    private var lastOverlayInvalidateAt = 0L
    private var progressLabel = ""
    private var progressTick = 0
    private val progressRunnable = object : Runnable {
        override fun run() {
            if (!busy || !running) return
            progressTick = (progressTick + 1) % 4
            hint?.text = progressLabel + "…" + "·".repeat(progressTick)
            main.postDelayed(this, 450)
        }
    }

    private fun startProgress(label: String) {
        progressLabel = label
        progressTick = 0
        hint?.text = label + "…"
        main.removeCallbacks(progressRunnable)
        main.postDelayed(progressRunnable, 450)
    }

    private fun stopProgress() {
        main.removeCallbacks(progressRunnable)
    }

    /**
     * 截屏后预热 OCR：圈选层显示的同时后台建识别器并跑一张
     * 小图把模型加载完，用户圈完松手直接识别，不再等首次加载。
     * 只在本次服务内预热一次，销毁照常释放，不常驻。
     */
    private fun prewarmOcr() {
        if (ocrWarmed) return
        ocrWarmed = true
        AppExecutors.launch("circle-prewarm") {
            try {
                val tiny = Bitmap.createBitmap(16, 16,
                    Bitmap.Config.ARGB_8888)
                tiny.eraseColor(Color.WHITE)
                recognizer.process(InputImage.fromBitmap(tiny, 0))
                    .addOnCompleteListener { tiny.recycle() }
            } catch (e: Exception) {
                // 预热失败允许下次重试，异常由 launch 记日志
                ocrWarmed = false
                throw e
            }
        }
    }
    // 识别器截屏后后台预热（prewarmOcr），不常驻；
    // 同一次服务内复用（每次新建要重新加载模型），
    // 服务销毁时释放（见 onDestroy，没建过就不建）。
    private val recognizerDelegate = lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }
    private val recognizer by recognizerDelegate
    // 网络客户端取共享缓存派生 client，与全应用共享连接池
    private val http by lazy {
        SharedHttp.client(connectSec = 10, readSec = 60, writeSec = 30)
    }
    // 同一段文字再圈直接出译文，不重复等网络（键归一+
    // 条数/字数双封顶，见 CircleTranslateCache）
    private val translateCache = CircleTranslateCache()

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int,
                                startId: Int): Int =
        ServiceGuard.guard("CircleTranslate", START_NOT_STICKY) {
            onStartCommandInner(intent)
        }

    private fun onStartCommandInner(intent: Intent?): Int {
        if (running) return START_STICKY
        running = true
        wm = getSystemService(WindowManager::class.java)
        // OCR 预热与截屏并行：模型加载不占松手到出层的时间，
        // 用户圈完直接识别；用完随服务销毁释放，不常驻
        prewarmOcr()
        // 光点入口已瞬间贴边，只等一帧（40ms）让窗口更新落到
        // 画面上就截；其它入口等触发界面退下（180ms）免得截进自己。
        // 以前光点还要先等 450ms 动画+180ms，松手半秒多没反应
        val fast = intent?.getBooleanExtra(EXTRA_FAST_CAPTURE, false) == true
        main.postDelayed({
            ServiceGuard.guardUnit("CircleTranslate") { capture() }
        }, if (fast) 40L else 180L)
        return START_STICKY
    }

    /**
     * 截屏择快：无障碍截图是系统直出位图，不起 su 进程、不编解
     * PNG，通常比根/Shizuku 的 screencap 快一截，圈选优先走它；
     * 它刚失败过（冷却期）且有 shell 通道时先走 shell。
     * 任一通道失败自动退另一条，不因为择快把截屏弄没。
     * 成败记 ChannelHealth，与通话看屏共用同一份记忆。
     */
    private fun capture() {
        val a11y = ApAccessibilityService.instance
        val a11yUsable = a11y != null && Build.VERSION.SDK_INT >= 30
        val shellUsable = ChannelPolicy.bestShellChannel() != null ||
            ChannelPolicy.rootEnvironmentPresent(this)
        val now = System.currentTimeMillis()
        val a11yCooling = ChannelHealthLogic.shouldSkip(
            ChannelHealth.lastFailAt(this, "shot_a11y"),
            ChannelHealth.lastOkAt(this, "shot_a11y"), now)
        if (a11yUsable && !(a11yCooling && shellUsable)) {
            captureByAccessibility(fallbackToShell = shellUsable)
        } else {
            captureByShell(fallbackToA11y = a11yUsable)
        }
    }

    private fun captureByShell(fallbackToA11y: Boolean) {
        AppExecutors.launch("circle-capture") {
          try {
            if (ChannelPolicy.bestShellChannel() == null &&
                ApAccessibilityService.instance == null)
                ChannelPolicy.tryRestoreRoot(this)
            val bytes = ChannelPolicy.captureScreenPng()?.second
            val bmp = bytes?.let {
                runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    .getOrNull()
            }
            ChannelHealth.record(this, "shot_shell", bmp != null,
                if (bmp == null) "截屏无数据/解码失败" else "")
            main.post {
                if (bmp != null) {
                    shot = bmp; showCircleLayer(bmp)
                } else if (fallbackToA11y) {
                    captureByAccessibility(fallbackToShell = false)
                } else captureFailed()
            }
          } catch (e: Exception) {
            // 以前抛异常杀进程；现在记日志并退无障碍截，不挂死在无界面
            AppLog.log("圈选翻译", "截屏异常：" +
                e.javaClass.simpleName)
            ChannelHealth.record(this, "shot_shell", false,
                e.javaClass.simpleName)
            main.post {
                if (fallbackToA11y)
                    captureByAccessibility(fallbackToShell = false)
                else captureFailed()
            }
          }
        }
    }

    private fun captureFailed() {
        toast("截图失败，再试一次；不行检查根/Shizuku/无障碍授权")
        stopSelf()
    }

    private fun captureByAccessibility(fallbackToShell: Boolean) {
        val svc = ApAccessibilityService.instance
        if (svc == null || Build.VERSION.SDK_INT < 30) {
            if (fallbackToShell) captureByShell(fallbackToA11y = false)
            else {
                toast("没有已授权通道：根/Shizuku/无障碍任一去设置→权限开启")
                stopSelf()
            }
            return
        }
        svc.takeScreenshot(0, mainExecutor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(
                    result: AccessibilityService.ScreenshotResult) {
                    val bmp = runCatching {
                        Bitmap.wrapHardwareBuffer(
                            result.hardwareBuffer, result.colorSpace)
                            ?.copy(Bitmap.Config.ARGB_8888, false)
                    }.getOrNull()
                    runCatching { result.hardwareBuffer.close() }.onFailure { AppLog.swallowed("CircleTranslate", it) }
                    ChannelHealth.record(this@CircleTranslateService,
                        "shot_a11y", bmp != null,
                        if (bmp == null) "截图转图失败" else "")
                    if (bmp == null) {
                        if (fallbackToShell)
                            captureByShell(fallbackToA11y = false)
                        else captureFailed()
                        return
                    }
                    shot = bmp
                    showCircleLayer(bmp)
                }
                override fun onFailure(errorCode: Int) {
                    ChannelHealth.record(this@CircleTranslateService,
                        "shot_a11y", false, "系统拒绝截图 code=$errorCode")
                    if (fallbackToShell)
                        captureByShell(fallbackToA11y = false)
                    else captureFailed()
                }
            })
    }

    private fun showCircleLayer(bmp: Bitmap) {
        val frame = FrameLayout(this)
        val img = ImageView(this).apply {
            setImageBitmap(bmp)
            scaleType = ImageView.ScaleType.FIT_XY
        }
        frame.addView(img, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        // 压暗一层，圈选轨迹看得清；原位翻译出来后撤掉，整屏原亮度
        val dim = View(this).apply {
            setBackgroundColor(Color.argb(70, 10, 25, 45))
        }
        dimView = dim
        frame.addView(dim, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        // 原位译文层盖在截图上、方框层之下；平时隐藏不挡圈选，
        // 整页翻译没方框时点它切换原文/译文
        val ov = InPlaceOverlayView(this) { toggleInPlace() }.apply {
            visibility = View.GONE
        }
        overlay = ov
        frame.addView(ov, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        // 圈选/方框层在译文层之上：松手轨迹自动吸附成方框，
        // 四角拖动调大小、框内拖动移位、框上方「选择文本」胶囊；
        // 点框（不拖）切换原文/译文，框外落手直接重圈
        val draw = CircleDrawView(
            this,
            onBoxSettled = { rect, vw, vh -> onCircled(rect, vw, vh) },
            onSelectText = { selectText() },
            onBoxTap = { toggleInPlace() },
            isBusy = { busy },
            isOverlayShown = {
                overlay?.visibility == View.VISIBLE &&
                    overlay?.items?.isNotEmpty() == true
            })
        drawView = draw
        frame.addView(draw, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(10), dp(10))
            background = glassBg()
            // 吃掉顶栏空白处的触摸，别穿透到圈选层误起一圈
            isClickable = true
        }
        topBar = top
        val h = TextView(this).apply {
            text = "圈住文字，翻译或搜索"
            setTextColor(Color.rgb(36, 52, 71)); textSize = 15f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = Typeface.DEFAULT_BOLD
        }
        hint = h
        top.addView(h, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(chip("整页翻译") { wholePage() })
        top.addView(chip("取消") { stopSelf() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) }
        })
        frame.addView(top, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP
            leftMargin = dp(14); rightMargin = dp(14)
            topMargin = topBarTopMargin()
        })

        val bottom = buildCard()
        card = bottom
        frame.addView(bottom, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM
            leftMargin = dp(12); rightMargin = dp(12)
            // 抬离底部手势横条，按钮别贴着手势区点不动
            bottomMargin = dp(36)
        })

        root = frame
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
            .also { DisplayRefresh.applyTo(it, this) }
        val added = ServiceGuard.safeAddView(
            "CircleTranslate", wm, frame, params)
        if (!added) {
            root = null
            toast("圈选层打不开，检查悬浮窗权限"); stopSelf()
        } else run {
                prewarmOcr()
                // 层出来 900ms 还没忙（没在圈/没在翻）就预跑整页
                // OCR：点了整页直接出段落；正在圈选就不抢 CPU
                main.postDelayed({
                    if (running && !busy && drawView?.isDrawing() != true)
                        prepareWholePageOcr()
                }, 900L)
            }
    }

    /** 顶栏上边距：至少42dp，状态栏/挖孔更高时再往下让，
     *  不和状态栏挤在一起。 */
    private fun topBarTopMargin(): Int {
        val id = resources.getIdentifier(
            "status_bar_height", "dimen", "android")
        val h = if (id > 0) resources.getDimensionPixelSize(id) else 0
        return max(dp(42), h + dp(10))
    }

    private fun glassBg() = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(Color.argb(238, 244, 250, 255),
            Color.argb(228, 214, 235, 255),
            Color.argb(232, 255, 227, 236))).apply {
        cornerRadius = dp(22).toFloat()
        setStroke(max(1, dp(1)), Color.argb(200, 255, 255, 255))
    }

    private fun chip(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(47, 120, 190)); textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        // 触摸高度至少 44dp，底下按钮好点中
        minHeight = dp(44)
        isClickable = true
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(dp(10), dp(10), dp(10), dp(10))
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(Color.argb(190, 255, 255, 255))
            setStroke(max(1, dp(1)), Color.argb(150, 145, 199, 242))
        }
        setOnClickListener { onClick() }
    }

    /** 中文卡片：原文+译文，可复制、再圈、关闭。
     *  按钮两排等宽全露出来——旧版一排横滑，搜索原文只露半个、
     *  关闭整个挤出屏幕外，看着像点不了；卡片本体吃触摸，
     *  点卡片空白不再穿透到圈选层误起一圈。 */
    private fun buildCard(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = glassBg()
            visibility = View.GONE
            isClickable = true
        }
        val body = TextView(this).apply {
            setTextColor(Color.rgb(36, 52, 71)); textSize = 15f
            setLineSpacing(0f, 1.25f)
            setTextIsSelectable(true)
        }
        cardBody = body
        // 正文多高卡多高（封顶可滚）：旧版固定 300dp 高，
        // 短译文也占一大块，把方框下半截全盖住
        val scroll = MaxHeightScrollView(this,
            min(dp(260), resources.displayMetrics.heightPixels / 3)).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        }
        cardScroll = scroll
        box.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT))
        fun rowOf(vararg chips: TextView): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            chips.forEachIndexed { i, c ->
                c.layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (i > 0) leftMargin = dp(8) }
                row.addView(c)
            }
            return row
        }
        box.addView(rowOf(
            chip("复制译文") {
                if (lastTranslated.isEmpty()) {
                    toast("还没有译文，先圈住文字"); return@chip
                }
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(
                    ClipData.newPlainText("译文", lastTranslated))
                toast("译文已复制")
            },
            chip("复制原文") {
                val src = lastOcrText.ifEmpty { lastOriginal }
                if (src.isEmpty()) {
                    toast("还没有原文，先圈住文字"); return@chip
                }
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("原文", src))
                toast("原文已复制")
            },
            chip("原文/译文") { toggleInPlace() },
            chip("再圈一次") {
                if (busy) { toast("正在处理，等一下再圈"); return@chip }
                clearInPlace()
                drawView?.clearBox()
                lastOcrText = ""
                lastSearchText = ""
                copySearchChip?.visibility = View.GONE
                card?.visibility = View.GONE
                hint?.text = "圈住文字，翻译或搜索"
            }))
        val copySearch = chip("复制结果") {
            if (lastSearchText.isEmpty()) {
                toast("还没有搜索结果"); return@chip
            }
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(
                ClipData.newPlainText("搜索结果", lastSearchText))
            toast("搜索结果已复制")
        }.apply { visibility = View.GONE }
        copySearchChip = copySearch
        box.addView(rowOf(
            chip("搜索原文") { searchOriginal() },
            copySearch,
            chip("关闭") { stopSelf() }))
        return box
    }

    /** 卡片放方框对面那头：框在下半屏卡去顶部（顶栏下方），
     *  框在上半屏卡回底部；按钮永远不被方框/手势条压住。 */
    private fun placeCard() {
        val c = card ?: return
        val lp = c.layoutParams as? FrameLayout.LayoutParams ?: return
        if (cardAtTop) {
            lp.gravity = Gravity.TOP
            // 按顶栏实际高度让位：旧固定104dp在顶栏变高
            // （大字体/高状态栏）时会和顶栏重叠
            lp.topMargin = topBarTopMargin() +
                (topBar?.height?.takeIf { it > 0 } ?: dp(64)) + dp(8)
            lp.bottomMargin = 0
        } else {
            lp.gravity = Gravity.BOTTOM
            lp.topMargin = 0; lp.bottomMargin = dp(36)
        }
        c.layoutParams = lp
        c.bringToFront()
        topBar?.bringToFront()
    }

    private fun showCard(text: String) {
        copySearchChip?.visibility = View.GONE
        // 普通卡恢复可选字移动方式，搜索卡才用链接点击方式
        cardBody?.movementMethod = ArrowKeyMovementMethod.getInstance()
        cardBody?.text = text
        cardScroll?.visibility = View.VISIBLE
        card?.visibility = View.VISIBLE
        placeCard()
    }

    /** 打开搜索结果链接：先关圈选层免得悬浮层盖住浏览器；
     *  没浏览器能打开就把链接复制下来明说，不假装跳了。 */
    private fun openSearchUrl(url: String) {
        val ok = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        if (ok) stopSelf() else {
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("链接", url))
            toast("打不开链接，已复制")
        }
    }

    private fun copySearchUrl(url: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("链接", url))
        toast("链接已复制")
    }

    /**
     * 搜索结果卡：标题和链接都能点开跳转，每条带「复制链接」，
     * 底部「复制结果」整份复制；正文仍可长按选字。
     * 以前整卡纯文本，链接看得见点不动、也复制不了单条。
     */
    private fun showSearchCard(q: String, hits: List<CircleSearchHit>) {
        val sb = SpannableStringBuilder()
        sb.append("搜索「").append(q).append("」：\n")
        sb.append("点标题或链接打开 · 点「复制链接」复制单条\n")
        for (hit in hits) {
            sb.append("\n")
            val titleStart = sb.length
            sb.append(hit.title)
            sb.setSpan(object : ClickableSpan() {
                override fun onClick(w: View) = openSearchUrl(hit.url)
                override fun updateDrawState(ds: TextPaint) {
                    ds.color = Color.rgb(47, 120, 190)
                    ds.isUnderlineText = false
                }
            }, titleStart, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), titleStart, sb.length,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (hit.desc.isNotEmpty()) sb.append("\n").append(hit.desc)
            sb.append("\n")
            val urlStart = sb.length
            sb.append(hit.url)
            sb.setSpan(object : ClickableSpan() {
                override fun onClick(w: View) = openSearchUrl(hit.url)
                override fun updateDrawState(ds: TextPaint) {
                    ds.color = Color.rgb(47, 120, 190)
                    ds.isUnderlineText = true
                }
            }, urlStart, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append("  ")
            val copyStart = sb.length
            sb.append("复制链接")
            sb.setSpan(object : ClickableSpan() {
                override fun onClick(w: View) = copySearchUrl(hit.url)
                override fun updateDrawState(ds: TextPaint) {
                    ds.color = Color.rgb(47, 120, 190)
                    ds.isUnderlineText = false
                    ds.typeface = Typeface.DEFAULT_BOLD
                }
            }, copyStart, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append("\n")
        }
        lastSearchText = CircleSearchLogic.plainText(q, hits)
        copySearchChip?.visibility = View.VISIBLE
        cardBody?.movementMethod = LinkMovementMethod.getInstance()
        cardBody?.text = sb
        cardScroll?.visibility = View.VISIBLE
        card?.visibility = View.VISIBLE
        placeCard()
        cardScroll?.scrollTo(0, 0)
    }

    /** 原位翻译时只剩按钮小条，不再占一大块卡片。 */
    private fun showActionBar() {
        cardScroll?.visibility = View.GONE
        card?.visibility = View.VISIBLE
        placeCard()
    }

    private fun toggleInPlace() {
        val ov = overlay
        if (ov == null || ov.items.isEmpty()) {
            // 没原位译文（基本中文/卡片翻译）：卡片里切原文/译文，
            // 以前直接返回，按钮看着像点不了
            val orig = lastOriginal.ifEmpty { lastOcrText }
            if (orig.isEmpty() && lastTranslated.isEmpty()) {
                toast("先圈住文字，再切原文/译文"); return
            }
            cardShowingOriginal = !cardShowingOriginal
            if (cardShowingOriginal)
                showCard("原文：\n" + orig)
            else if (lastTranslated.isEmpty() ||
                lastTranslated == orig)
                showCard("原文：\n" + orig + "\n\n基本是中文，不用翻。")
            else showCard("译文：\n" + lastTranslated)
            hint?.text = if (cardShowingOriginal) "原文" else "译文"
            return
        }
        showTranslated = !showTranslated
        ov.showTranslated = showTranslated
        ov.invalidate()
        hint?.text = if (showTranslated) "已原位翻译 · 点屏幕看原文"
            else "原文 · 点屏幕看译文"
    }

    /**
     * 选择文本（框上方胶囊）：框内 OCR 原文进底部卡片，
     * 卡片文字本身可长按选字复制（setTextIsSelectable），
     * 也可点「复制原文」整段复制。没识别到就明说，不给空卡。
     */
    private fun selectText() {
        if (busy) { toast("正在识别，等一下"); return }
        val text = lastOcrText.ifEmpty { lastOriginal }.trim()
        if (text.isEmpty()) {
            showCard("框里还没识别到文字。拖角把框调大一点，或再圈一次。")
            return
        }
        hint?.text = "选择文本 · 长按选字复制"
        showCard("选择文本（长按选字，或点复制原文）：\n\n" + text)
    }

    private fun clearInPlace() {
        inPlaceSession++
        showTranslated = true
        overlay?.apply {
            items = emptyList(); showTranslated = true
            visibility = View.GONE; invalidate()
        }
        dimView?.visibility = View.VISIBLE
    }

    private fun onCircled(viewRect: RectF, viewW: Int, viewH: Int) {
        if (busy) return
        val bmp = shot ?: return
        // 框在下半屏：卡片去顶部，别盖方框下沿和底下按钮
        cardAtTop = CircleCardLogic.cardAtTop(
            viewRect.centerY(), viewH.toFloat())
        cardShowingOriginal = false
        val dm = resources.displayMetrics
        // 按圈选层实际尺寸映射回截图（截图含导航栏时 displayMetrics
        // 可能不含，用层尺寸才不偏）；层尺寸拿不到才退回 displayMetrics
        val baseW = if (viewW > 0) viewW else dm.widthPixels
        val baseH = if (viewH > 0) viewH else dm.heightPixels
        val sx = bmp.width.toFloat() / baseW
        val sy = bmp.height.toFloat() / baseH
        var left = (viewRect.left * sx).toInt()
        var top = (viewRect.top * sy).toInt()
        var right = (viewRect.right * sx).toInt()
        var bottom = (viewRect.bottom * sy).toInt()
        // 框已按轨迹自适应，这里只兜底贴边裁剩的极小框：
        // 哪维太小扩哪维，不再两维一起撑成 260×120dp 把邻字圈进来
        if (right - left < dp(36)) {
            val cx = (left + right) / 2
            left = cx - dp(70); right = cx + dp(70)
        }
        if (bottom - top < dp(24)) {
            val cy = (top + bottom) / 2
            top = cy - dp(32); bottom = cy + dp(32)
        }
        left = left.coerceIn(0, bmp.width - 1)
        top = top.coerceIn(0, bmp.height - 1)
        right = right.coerceIn(left + 1, bmp.width)
        bottom = bottom.coerceIn(top + 1, bmp.height)
        busy = true
        clearInPlace()
        startProgress("正在本机识别")
        showCard("正在本机识别文字…")
        // 裁剪+缩放挪后台：整屏大图在触摸回调里处理会卡住松手那一帧
        AppExecutors.launch("circle-crop") {
          try {
            val crop = runCatching {
                Bitmap.createBitmap(bmp, left, top, right - left, bottom - top)
            }.getOrNull()
            if (crop == null) {
                main.post {
                    busy = false
                    if (running) showCard("圈选区域不对，再圈一次")
                }
                return@launch
            }
            // 圈得很大时缩小再识别，文字够清又快；小圈保持原图保小字
            val ocrBmp = if (crop.width > 1600) {
                val scale = 1600f / crop.width
                runCatching { Bitmap.createScaledBitmap(crop, 1600,
                    (crop.height * scale).toInt().coerceAtLeast(1), true) }
                    .getOrDefault(crop)
            } else crop
            // OCR 图相对裁剪图的缩放，段落框要乘回去才对得上原位置
            val ocrScale = if (ocrBmp.width > 0)
                crop.width.toFloat() / ocrBmp.width else 1f
            main.post {
                if (!running) { busy = false; return@post }
                recognizeCircled(ocrBmp, left, top, right, bottom, ocrScale)
            }
          } catch (e: Exception) {
            AppLog.log("圈选翻译", "裁剪异常：" +
                e.javaClass.simpleName)
            main.post {
                busy = false
                if (running) showCard("识别失败，再圈一次")
            }
          }
        }
    }

    private fun recognizeCircled(ocrBmp: Bitmap,
                                 left: Int, top: Int,
                                 right: Int, bottom: Int,
                                 ocrScale: Float) {
        recognizer.process(InputImage.fromBitmap(ocrBmp, 0))
            .addOnSuccessListener { result ->
                val lines = result.textBlocks.flatMap { it.lines }
                    .sortedWith(compareBy({ it.boundingBox?.top ?: 0 },
                        { it.boundingBox?.left ?: 0 }))
                    .map { it.text.trim() }.filter { it.isNotEmpty() }
                var text = lines.joinToString("\n").trim()
                if (text.isEmpty()) {
                    // 图片里没字时，用无障碍读圈内界面文字兜底（同样只在本机）
                    text = ApAccessibilityService.instance
                        ?.textInBounds(Rect(left, top, right, bottom))
                        .orEmpty().joinToString("\n").trim()
                }
                lastOcrText = text
                val blocks = extractBlocks(result, ocrScale, left, top)
                when {
                    blocks.isNotEmpty() -> translateInPlace(blocks)
                    text.isEmpty() -> {
                        busy = false
                        hint?.text = "圈住文字，翻译或搜索"
                        showCard("没识别到文字。圈大一点，或圈文字本身再试。")
                    }
                    // 没框可盖（无障碍兜底）或基本是中文：退回卡片
                    !InPlaceTranslateLogic.needsTranslation(text) -> {
                        busy = false
                        lastOriginal = text; lastTranslated = text
                        hint?.text = "圈选翻译"
                        showCard("原文：\n" + text + "\n\n基本是中文，不用翻。")
                    }
                    else -> translate(text)
                }
            }
            .addOnFailureListener {
                busy = false
                hint?.text = "圈住文字，翻译或搜索"
                showCard("本机识别失败，再圈一次试试。")
            }
    }

    /**
     * OCR 段落框 → 原位块（截图坐标）。按段落不按视觉行：
     * 一句话被折成两行时整段一起翻、一起盖，语序和排版都对。
     * 基本是中文/纯数字时间的段落不盖，原文照常露着。
     */
    private fun extractBlocks(result: MlText, ocrScale: Float,
                              offsetX: Int, offsetY: Int): List<InPlaceBlock> {
        val bmp = shot ?: return emptyList()
        val out = ArrayList<InPlaceBlock>()
        for (block in result.textBlocks) {
            val lines = block.lines.sortedWith(
                compareBy({ it.boundingBox?.top ?: 0 },
                    { it.boundingBox?.left ?: 0 }))
            val original = lines.map { it.text.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" ").replace(cachedRegexCircleTranslate1, " ").trim()
            if (!InPlaceTranslateLogic.needsTranslation(original)) continue
            // 段落框用行框并集，自己算不依赖段落框字段
            var box: Rect? = null
            for (l in lines) l.boundingBox?.let {
                box = if (box == null) Rect(it) else box!!.apply { union(it) }
            }
            val boxRect = box ?: continue
            val rect = RectF(
                offsetX + boxRect.left * ocrScale,
                offsetY + boxRect.top * ocrScale,
                offsetX + boxRect.right * ocrScale,
                offsetY + boxRect.bottom * ocrScale)
            // 状态栏那截（时间/电量）不盖；太小的框盖了也看不清
            if (rect.bottom < dp(36)) continue
            if (rect.width() < dp(18) || rect.height() < dp(10)) continue
            rect.left = rect.left.coerceIn(0f, bmp.width.toFloat())
            rect.top = rect.top.coerceIn(0f, bmp.height.toFloat())
            rect.right = rect.right.coerceIn(rect.left + 1, bmp.width.toFloat())
            rect.bottom = rect.bottom.coerceIn(rect.top + 1, bmp.height.toFloat())
            val heights = lines.mapNotNull { it.boundingBox?.height() }
                .map { it * ocrScale }.sorted()
            val lineH = if (heights.isEmpty())
                rect.height() / max(1, lines.size)
            else heights[heights.size / 2]
            if (out.any { it.original == original &&
                    kotlin.math.abs(it.box.top - rect.top) < dp(6) }) continue
            out.add(InPlaceBlock(original, rect, lineH))
            if (out.size >= 60) break
        }
        return out.sortedWith(compareBy({ it.box.top }, { it.box.left }))
    }

    /** 段落底色：沿框内侧边缘采样取中位，气泡什么色译文底就什么色。 */
    private fun sampleBg(bmp: Bitmap, box: RectF): Int {
        val inset = min(10f, box.height() * 0.18f).coerceAtLeast(2f)
        val xs = ArrayList<Int>(); val ys = ArrayList<Int>()
        var x = box.left + inset
        while (x <= box.right - inset) { xs.add(x.toInt()); x += max(8f, box.width() / 12f) }
        var y = box.top + inset
        while (y <= box.bottom - inset) { ys.add(y.toInt()); y += max(8f, box.height() / 6f) }
        if (xs.isEmpty()) xs.add(box.centerX().toInt())
        if (ys.isEmpty()) ys.add(box.centerY().toInt())
        val rs = ArrayList<Int>(); val gs = ArrayList<Int>(); val bs = ArrayList<Int>()
        fun take(px: Int, py: Int) {
            if (px !in 0 until bmp.width || py !in 0 until bmp.height) return
            val c = runCatching { bmp.getPixel(px, py) }.getOrNull() ?: return
            rs.add(Color.red(c)); gs.add(Color.green(c)); bs.add(Color.blue(c))
        }
        for (px in xs) {
            take(px, (box.top + inset).toInt())
            take(px, (box.bottom - inset).toInt())
        }
        for (py in ys) {
            take((box.left + inset).toInt(), py)
            take((box.right - inset).toInt(), py)
        }
        if (rs.isEmpty()) return Color.WHITE
        fun med(v: List<Int>) = v.sorted()[v.size / 2]
        return Color.rgb(med(rs), med(gs), med(bs))
    }

    /**
     * 原位翻译：先把每段位置用原底色盖住（翻译中…），
     * 编号批量发模型，流式回来一段盖一段；漏段拆半/逐段补，
     * 不让一段没翻就整页退回卡片。全失败才退回卡片明说。
     */
    private fun translateInPlace(blocks: List<InPlaceBlock>) {
        val bmp = shot ?: return
        val session = ++inPlaceSession
        for (b in blocks) {
            b.bg = sampleBg(bmp, b.box)
            b.fg = InPlaceTranslateLogic.textColorFor(b.bg)
            b.translated = translateCache[b.original]
        }
        lastOriginal = blocks.joinToString("\n") { it.original }
        lastTranslated = blocks.mapNotNull { it.translated }
            .joinToString("\n")
        busy = true
        showTranslated = true
        dimView?.visibility = View.GONE
        overlay?.apply {
            items = blocks; bmpW = bmp.width; bmpH = bmp.height
            showTranslated = true; visibility = View.VISIBLE; invalidate()
        }
        showActionBar()
        if (blocks.all { it.translated != null }) {
            busy = false
            hint?.text = "已原位翻译 · 点屏幕看原文"
            return
        }
        startProgress("正在原位翻译")
        AppExecutors.launch("circle-inplace") {
          try {
            // 重复原文（同名按钮等）只翻一次，翻完同步给同文段
            val pending = blocks.filter { it.translated == null }
                .distinctBy {
                    InPlaceTranslateLogic.cacheKey(it.original) }
            // 分批并行：旧版一批等完才发下一批，整页 40 段要等
            // 三轮请求串行；现在最多 4 批同时发（40 段切 4 批
            // 一波发完，首批小、顶部先出），流式回来一段盖
            // 一段。免费接口限流（429）的批等 800ms 单独重试
            // 一次，不整页失败
            val ranges = InPlaceTranslateLogic.planChunks(
                pending.map { it.original.length })
            val errors = java.util.Collections
                .synchronizedList(ArrayList<String>())
            val latch = java.util.concurrent.CountDownLatch(ranges.size)
            // 独立池跑分批：外层已占共享 io 池一条线程等 latch，
            // 分批再投回同一池，4 条核心线程被外层/长活占满时
            // 分批只能排队（队列没满不扩线程）互相等死。独立
            // 固定 4 线程池与外层解耦，用完 finally 关池。
            val chunkPool = AppExecutors.newFixed(
                4, "circle-inplace-chunk")
            try {
            for (range in ranges) {
                try {
                chunkPool.execute {
                    try {
                        run {
                            if (session == inPlaceSession && running) {
                                val chunk = pending.subList(
                                    range.first, range.last + 1)
                                var err = translateChunk(
                                    chunk, session, 0)
                                if (err != null &&
                                    "太频繁" in err &&
                                    session == inPlaceSession &&
                                    running) {
                                    Thread.sleep(800)
                                    // 重试只发还没翻到的段
                                    val left = chunk.filter {
                                        it.translated == null }
                                    if (left.isNotEmpty())
                                        err = translateChunk(
                                            left, session, 0)
                                    else err = null
                                }
                                if (err != null) errors.add(err)
                            }
                        }
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } catch (e: Exception) { AppLog.swallowed("CircleTranslate", e);
                        // 分批内部异常明说成这批失败，不只靠
                        // 线程池日志、界面还以为在翻
                        errors.add("翻译失败：分批处理异常，再试一次")
                    } finally { latch.countDown() }
                }
                } catch (e: java.util.concurrent
                    .RejectedExecutionException) { AppLog.swallowed("CircleTranslate", e);
                    // 投递被拒（池已关等）：这批明说失败并计数，
                    // 不让 latch 傻等到超时才发现没跑
                    errors.add("翻译失败：分批任务未执行，再试一次")
                    latch.countDown()
                }
            }
            // 有超时等：某批网络卡死（流式细水长流 readTimeout
            // 不触发这类）不能把 busy/进度条永久挂住；超时先按
            // 已翻到的段出结果，没翻到的明说超时。180 秒与
            // OneShotChat 默认 callTimeout 同档，正常整页远用不到
            val finished = latch.await(180,
                java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) errors.add(
                "翻译超时：有几段没翻完，稍后再试")
            } finally {
                // 正常跑完关池无副作用；超时中断排队/重试中的批，
                // 已在网络读上的批靠 readTimeout 自行结束，
                // 迟到结果仍受 session 校验，不串新一轮
                chunkPool.shutdownNow()
            }
            var error: String? = errors.firstOrNull()
            // 同文段同步译文（重复段没单独发请求）
            val byOriginal = blocks.mapNotNull { b ->
                b.translated?.let {
                    InPlaceTranslateLogic.cacheKey(b.original) to it }
            }.toMap()
            for (b in blocks) if (b.translated == null)
                b.translated = byOriginal[
                    InPlaceTranslateLogic.cacheKey(b.original)]
            if (blocks.all { it.translated != null }) error = null
            main.post {
                if (session != inPlaceSession || !running) return@post
                busy = false
                stopProgress()
                val done = blocks.count { it.translated != null }
                for (b in blocks) b.translated?.let {
                    translateCache[b.original] = it
                }
                lastTranslated = blocks.mapNotNull { it.translated }
                    .joinToString("\n")
                overlay?.invalidate()
                when {
                    done == 0 -> {
                        clearInPlace()
                        hint?.text = "圈住文字，翻译或搜索"
                        showCard("原文：\n" + lastOriginal + "\n\n" +
                            (error ?: "翻译失败，再试一次"))
                    }
                    done < blocks.size -> hint?.text =
                        "原位翻译 " + done + "/" + blocks.size +
                            " 段 · 点屏幕看原文"
                    else -> hint?.text = "已原位翻译 · 点屏幕看原文"
                }
            }
          } catch (e: Exception) {
            AppLog.log("圈选翻译", "原位翻译异常：" +
                e.javaClass.simpleName)
            main.post {
                if (session != inPlaceSession || !running) return@post
                busy = false
                stopProgress()
                showCard("原位翻译失败，再试一次")
            }
          }
        }
    }

    /** 一批编号翻译；返回错误文案，null=这批都翻到了。后台线程调用。 */
    private fun translateChunk(chunk: List<InPlaceBlock>,
                               session: Int, depth: Int): String? {
        if (chunk.isEmpty()) return null
        if (chunk.size == 1) {
            val one = chunk[0]
            val (text, failed) = runCatching {
                chatSync(
                    "你是翻译。把用户给的文字译成简体中文，只输出译文，不要解释、不要加引号。人名、专有名词、链接、数字保留原文。原文已是中文就原样输出。",
                    one.original, 1024)
            }.getOrElse {
                ("翻译失败：" + ErrorText.of(it, "网络不通，检查网络再试")) to true
            }
            if (failed) return text
            applyTranslated(session, one, text)
            return null
        }
        val (raw, failed) = runCatching {
            chatSync(
                "你是翻译。用户给多段文字，每段以【编号】开头。逐段译成简体中文，严格按原编号逐段输出，每段一行、只输出【编号】译文，不要解释、不要合并或拆分段落。人名、专有名词、链接、数字保留原文。原文已是中文就原样输出。",
                InPlaceTranslateLogic.numberedPrompt(chunk.map { it.original }),
                3072,
                onPartial = { partial ->
                    val parsed = InPlaceTranslateLogic.parseNumbered(partial)
                    main.post {
                        if (session != inPlaceSession || !running)
                            return@post
                        for ((n, t) in parsed) {
                            chunk.getOrNull(n - 1)?.let {
                                if (it.translated == null && t.isNotBlank())
                                    it.translated = t
                            }
                        }
                        lastTranslated = overlay?.items
                            ?.mapNotNull { it.translated }
                            ?.joinToString("\n").orEmpty()
                        // 并行多批流式回调合并重绘：100ms 内只画
                        // 一次，终局有无条件 invalidate 兜底
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastOverlayInvalidateAt >= 100) {
                            lastOverlayInvalidateAt = nowMs
                            overlay?.invalidate()
                        }
                    }
                })
        }.getOrElse {
            ("翻译失败：" + ErrorText.of(it, "网络不通，检查网络再试")) to true
        }
        if (failed) return raw
        val parsed = InPlaceTranslateLogic.parseNumbered(raw)
        for ((n, t) in parsed) chunk.getOrNull(n - 1)?.let {
            if (t.isNotBlank()) applyTranslated(session, it, t, post = false)
        }
        main.post { if (session == inPlaceSession) overlay?.invalidate() }
        val missing = chunk.filter { it.translated == null }
        if (missing.isEmpty()) return null
        // 编号全没对上多半是模型没照格式：拆半重试，别整批放弃
        if (missing.size == chunk.size && depth < 3) {
            val mid = chunk.size / 2
            val e1 = translateChunk(chunk.subList(0, mid), session, depth + 1)
            val e2 = translateChunk(
                chunk.subList(mid, chunk.size), session, depth + 1)
            return e1 ?: e2
        }
        var error: String? = null
        for (b in missing) {
            if (session != inPlaceSession || !running) break
            translateChunk(listOf(b), session, depth + 1)?.let {
                if (error == null) error = it
            }
        }
        return if (chunk.all { it.translated != null }) null
            else error ?: "有几段没翻成"
    }

    private fun applyTranslated(session: Int, block: InPlaceBlock,
                                text: String, post: Boolean = true) {
        val clean = text.trim().trim('"', '“', '”')
        if (clean.isEmpty()) return
        if (post) {
            main.post {
                if (session != inPlaceSession || !running) return@post
                block.translated = clean
                overlay?.invalidate()
            }
        } else block.translated = clean
    }

    /** 只把识别出的文字发给翻译模型（绑定优先，没绑定智谱免费），不上传图片、不走谷歌。 */
    private fun translate(original: String) {
        lastOriginal = original
        lastTranslated = ""
        translateCache[original]?.let { cached ->
            busy = false; lastTranslated = cached
            hint?.text = "圈选翻译"
            showCard("原文：\n" + original + "\n\n译文：\n" + cached)
            return
        }
        startProgress("正在翻译")
        showCard("原文：\n" + original + "\n\n翻译中…")
        AppExecutors.launch("circle-translate") {
            // 流式出字：译文边生成边显示，不等整段回来
            val result = runCatching {
                translateSync(original, onPartial = { partial ->
                    main.post {
                        if (running) showCard(
                            "原文：\n" + original + "\n\n译文：\n" + partial)
                    }
                })
            }.getOrElse { e -> "翻译失败：" + ErrorText.of(e, "网络不通，检查网络再试") }
            main.post {
                busy = false
                if (!running) return@post
                hint?.text = "圈选翻译"
                if (result.startsWith("翻译失败") ||
                    result.startsWith("还没配")) {
                    showCard("原文：\n" + original + "\n\n" + result)
                } else {
                    lastTranslated = result
                    translateCache[original] = result
                    showCard("原文：\n" + original + "\n\n译文：\n" + result)
                }
            }
        }
    }

    private fun translateSync(original: String,
        onPartial: (String) -> Unit = {}): String =
        chatSync(
            "你是翻译。把用户给的文字译成简体中文，只输出译文，不要解释、不要加引号。原文已是中文就原样输出。",
            original.take(6000), 2048, onPartial).first

    /**
     * 这次圈选/整页走不走绑定模型：绑了翻译角色且绑定配置
     * 不是智谱免费路（glm-4-flash）才走绑定；没绑定、绑的
     * 就是智谱免费、绑定失效退自动选，都走原智谱流式路，
     * 行为与改版前一致。判定结果本次服务内缓存；走绑定或
     * 绑定失效退回时记一行日志明说，不悄悄换路。后台线程调用。
     */
    private fun useBoundTranslateRoute(): Boolean {
        cachedBoundRoute?.let { return it }
        val resolution = Store(this)
            .resolveModelRole(ModelRole.TRANSLATE)
        val use = InPlaceTranslateLogic.useBoundRoute(
            resolution.source,
            resolution.candidate?.baseUrl.orEmpty(),
            resolution.effectiveModel)
        if (use || resolution.note.isNotEmpty()) {
            AppLog.log("圈选翻译", resolution.statusText() +
                if (use) "；圈选/整页走绑定模型分批翻译（每批整段返回）"
                else "；圈选/整页走智谱免费流式路")
        }
        cachedBoundRoute = use
        return use
    }

    /**
     * 翻译模型一次请求；返回 (正文或错误文案, 是否失败)。
     * 绑定路走 OneShotChat 按翻译角色解析（Claude/Gemini 原生
     * 协议也接），提示词/编号分批/maxTokens 与免费路同一套，
     * 只是非流式每批整段返回（分批并行不变，首批小先出）；
     * 失败明说原因，不悄悄退回免费路假装用了绑定。
     * 没绑定走下面原智谱 glm-4-flash 流式路，完全不变。
     */
    private fun chatSync(system: String, user: String, maxTokens: Int,
        onPartial: (String) -> Unit = {},
        stream: Boolean = true): Pair<String, Boolean> {
        if (useBoundTranslateRoute()) {
            return try {
                // token 传 null：圈选是独立入口，不吃主聊天任务的
                // 停止标记；关圈选层靠 session 作废结果
                OneShotChat.chat(Store(this), user, null,
                    system = system, maxTokens = maxTokens,
                    role = ModelRole.TRANSLATE,
                    temperature = 0.2) to false
            } catch (e: OneShotException) {
                translateFailureText(e.message) to true
            } catch (e: Exception) {
                translateFailureText(ErrorText.of(e,
                    "检查网络再试")) to true
            }
        }
        // 本次服务内缓存：整页分批并行不每批重读配置/解密密钥
        val found = cachedZhipu ?: run {
            val store = Store(this)
            // 优先用已配好的智谱配置（哪怕当前选的是别的模型），密钥不外泄
            // 智谱主机精确匹配：子串冒充（evil/bigmodel.cn 等）不认
            val zhipu = store.profiles().firstOrNull {
                HostGuard.isZhipu(it.baseUrl) &&
                    store.profileApiKey(it.id).isNotBlank()
            }
            val pair = when {
                zhipu != null ->
                    zhipu.baseUrl to store.profileApiKey(zhipu.id)
                HostGuard.isZhipu(store.baseUrl) &&
                    store.apiKey.isNotBlank() ->
                    store.baseUrl to store.apiKey
                else -> null
            }
            if (pair != null) cachedZhipu = pair
            pair
        }
        if (found == null) {
            return "还没配智谱密钥：打开 Aperio→模型配置，填智谱免费密钥后再圈选翻译" to true
        }
        val base = found.first
        val key = found.second
        // https 密钥闸门：地址不是真 https 就不带密钥发
        if (!HostGuard.requireHttpsForKey(
                chatCompletionsUrl(base), key)) {
            return ("翻译失败：" + HostGuard.KEY_NOT_SENT_TEXT +
                "，去模型配置把智谱地址改成 https") to true
        }
        val body = JSONObject()
            .put("model", "glm-4-flash")
            .put("stream", stream)
            .put("temperature", 0.2)
            .put("max_tokens", maxTokens)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system")
                    .put("content", system))
                .put(JSONObject().put("role", "user")
                    .put("content", user)))
        val req = Request.Builder()
            .url(chatCompletionsUrl(base))
            .header("Authorization", "Bearer " + key.trim())
            .post(body.toString()
                .toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) {
                val detail = runCatching {
                    SharedHttp.limitedTruncate(r, 8192)
                }.getOrDefault("")
                // 通用降级（与主聊天 streamChat 同一规矩）：接口
                // 明确拒绝流式就关流式重试一次，整段 JSON 照样解析，
                // 不让「不支持流式」这类 400 直接变翻译失败
                if (stream && r.code == 400 &&
                    ("stream" in detail.lowercase())) {
                    return chatSync(system, user, maxTokens,
                        onPartial, stream = false)
                }
                return ("翻译失败（" + r.code + "）：" + when (r.code) {
                    401, 403 -> "智谱密钥不对或没权限，去模型配置检查"
                    429 -> "免费额度太频繁，稍后再试"
                    404 -> "智谱地址不对，去模型配置检查"
                    else -> "智谱服务暂时出问题，稍后再试"
                }) to true
            }
            // 流式返回：逐行读增量，攒出译文并实时回调显示；
            // 服务端若没走流式（整段 JSON），同样能解析出译文
            val sb = StringBuilder()
            var lastShown = 0L
            val source = r.body?.source()
                ?: return "翻译失败：模型没返回译文，再圈一次" to true
            while (!source.exhausted()) {
                val line = source.readUtf8Line() ?: break
                val data = line.trim().removePrefix("data:").trim()
                if (data.isEmpty() || data == "[DONE]") continue
                val delta = runCatching {
                    val choice = JSONObject(data).getJSONArray("choices")
                        .getJSONObject(0)
                    choice.optJSONObject("delta")?.optString("content")
                        ?.takeIf { it.isNotEmpty() }
                        ?: choice.optJSONObject("message")
                            ?.optString("content").orEmpty()
                }.getOrDefault("")
                if (delta.isEmpty()) continue
                sb.append(delta)
                val now = System.currentTimeMillis()
                if (now - lastShown > 120) {
                    lastShown = now
                    onPartial(sb.toString())
                }
            }
            val content = sb.toString().trim()
            return if (content.isEmpty())
                "翻译失败：模型没返回译文，再圈一次" to true
            else content to false
        }
    }

    /** 搜圈住的文字：必应结果显示在卡片里，标题/链接可点开、
     *  单条可复制链接、整份可复制结果；不走谷歌。 */
    private fun searchOriginal() {
        val q = lastOriginal.ifEmpty { lastOcrText }
            .replace("\n", " ").trim().take(120)
        if (q.isEmpty()) { showCard("先圈住文字，再点搜索原文"); return }
        if (busy) { toast("正在处理，等一下再搜"); return }
        busy = true
        startProgress("正在搜索")
        showCard("搜索「" + q + "」中…")
        AppExecutors.launch("circle-search") {
            val hits = runCatching {
                val req = Request.Builder()
                    .url("https://www.bing.com/search?format=rss&q=" +
                        URLEncoder.encode(q, "UTF-8"))
                    .header("User-Agent", "Mozilla/5.0 Aperio").build()
                val body = http.newCall(req).execute().use {
                    if (!it.isSuccessful) "" else SharedHttp.limitedTruncate(it, 512 * 1024)
                }
                CircleSearchLogic.parseHits(body)
            }.getOrNull()
            main.post {
                busy = false
                if (!running) return@post
                hint?.text = "圈选搜索"
                when {
                    hits == null -> showCard("搜索失败，检查网络再试")
                    hits.isEmpty() -> showCard("没搜到「" + q + "」，换个圈法再试")
                    else -> showSearchCard(q, hits)
                }
            }
        }
    }

    /**
     * 整页翻译：不圈选，直接识别当前整屏，译文逐段原位盖回。
     * OCR 已在圈选层空闲时预跑（prepareWholePageOcr），
     * 点这里通常直接拿结果进翻译，不再等识别那几秒。
     */
    private fun wholePage() {
        if (busy) { toast("正在处理，等一下"); return }
        val bmp = shot ?: return
        cardAtTop = false
        cardShowingOriginal = false
        busy = true
        clearInPlace()
        drawView?.clearBox()
        startProgress("正在识别整页")
        showCard("正在识别整页文字…")
        val cached = wholeOcrResult
        if (cached != null && wholeOcrFor === bmp) {
            handleWholeOcrResult(cached, wholeOcrScale)
        } else {
            wholePagePending = true
            prepareWholePageOcr()
        }
    }

    /**
     * 预跑/实跑整页 OCR（同一条路）：整屏缩到宽 1200 识别
     * （旧 1400，ML Kit 在 1200 宽小字仍够清、快一截；
     * 缩放关过滤，OCR 不吃平滑质量）。结果按截图缓存，
     * 没点整页时失败静默（用户可能在圈选，不打扰），
     * 点了整页在等时失败才明说。
     */
    private fun prepareWholePageOcr() {
        val bmp = shot ?: return
        if (wholeOcrInFlight) return
        if (wholeOcrResult != null && wholeOcrFor === bmp) return
        wholeOcrInFlight = true
        AppExecutors.launch("circle-wholepage") {
          try {
            val ocrBmp = if (bmp.width > 1200) {
                val scale = 1200f / bmp.width
                runCatching { Bitmap.createScaledBitmap(bmp, 1200,
                    (bmp.height * scale).toInt().coerceAtLeast(1), false) }
                    .getOrDefault(bmp)
            } else bmp
            val ocrScale = if (ocrBmp.width > 0)
                bmp.width.toFloat() / ocrBmp.width else 1f
            main.post {
                if (!running) {
                    wholeOcrInFlight = false; return@post
                }
                recognizer.process(InputImage.fromBitmap(ocrBmp, 0))
                    .addOnSuccessListener { result ->
                        wholeOcrInFlight = false
                        wholeOcrResult = result
                        wholeOcrScale = ocrScale
                        wholeOcrFor = bmp
                        if (wholePagePending) {
                            wholePagePending = false
                            handleWholeOcrResult(result, ocrScale)
                        }
                    }
                    .addOnFailureListener {
                        wholeOcrInFlight = false
                        if (wholePagePending) {
                            wholePagePending = false
                            busy = false
                            stopProgress()
                            hint?.text = "圈住文字，翻译或搜索"
                            showCard("整页识别失败，再试一次。")
                        }
                    }
            }
          } catch (e: Exception) {
            AppLog.log("圈选翻译", "整页识别准备异常：" +
                e.javaClass.simpleName)
            main.post {
                wholeOcrInFlight = false
                if (wholePagePending) {
                    wholePagePending = false
                    busy = false
                    stopProgress()
                    if (running) showCard("整页识别失败，再试一次")
                }
            }
          }
        }
    }

    private fun handleWholeOcrResult(result: MlText, ocrScale: Float) {
        val lines = result.textBlocks.flatMap { it.lines }
            .sortedWith(compareBy({ it.boundingBox?.top ?: 0 },
                { it.boundingBox?.left ?: 0 }))
            .map { it.text.trim() }.filter { it.isNotEmpty() }
        var text = lines.joinToString("\n").trim()
        if (text.isEmpty()) {
            text = ApAccessibilityService.instance?.screenText()
                .orEmpty().joinToString("\n").trim()
        }
        lastOcrText = text
        val blocks = extractBlocks(result, ocrScale, 0, 0)
        when {
            blocks.isNotEmpty() -> translateInPlace(blocks)
            text.isEmpty() -> {
                busy = false
                stopProgress()
                hint?.text = "圈住文字，翻译或搜索"
                showCard("整页没识别到文字，圈选局部再试。")
            }
            !InPlaceTranslateLogic.needsTranslation(text) -> {
                busy = false
                stopProgress()
                lastOriginal = text; lastTranslated = text
                hint?.text = "整页翻译"
                showCard("这页基本是中文，不用翻。")
            }
            else -> translate(text.take(6000))
        }
    }

    private fun toast(text: String) {
        main.post { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }
    }

    override fun onDestroy() {
        ServiceGuard.guardUnit("CircleTranslate") { onDestroyInner() }
    }

    private fun onDestroyInner() {
        running = false
        busy = false
        ocrWarmed = false
        stopProgress()
        main.removeCallbacksAndMessages(null)
        ServiceGuard.safeRemoveView("CircleTranslate", wm, root)
        inPlaceSession++
        root = null; card = null; cardBody = null; hint = null
        cardScroll = null; dimView = null; overlay = null; drawView = null
        wholeOcrResult = null; wholeOcrFor = null
        wholeOcrInFlight = false; wholePagePending = false
        val bmp = shot; shot = null
        ServiceGuard.guardUnit("CircleTranslate") { bmp?.recycle() }
        // 只关真建过的识别器：没用过就别在销毁时反而把它建出来
        if (recognizerDelegate.isInitialized()) {
            runCatching { recognizer.close() }.onFailure { AppLog.swallowed("CircleTranslate", it) }
        }
        super.onDestroy()
    }
}

/** 一段原位译文：框是截图坐标，底色/字色按原气泡采样。 */
internal class InPlaceBlock(
    val original: String,
    val box: RectF,
    val lineHeight: Float,
    var translated: String? = null,
    var bg: Int = Color.WHITE,
    var fg: Int = Color.BLACK
) {
    // 排版缓存：流式刷新整层重绘时，没变的段不重建 StaticLayout
    // （整页几十段每帧重排是主线程发涩的主因）
    var cachedLayout: StaticLayout? = null
    var cachedText: String? = null
    var cachedAvailW = -1
    var cachedRectH = -1f
    var cachedDrawH = 0f
}

/**
 * 圈选译文缓存（纯逻辑可单测）：访问序 LRU，条数+总字数
 * 双封顶。旧版只留 24 条，整页 40 段翻完前面的已被挤掉，
 * 再圈同一页大半重翻；现在 160 条够整页几轮复用，长文
 * 单条再大也被总字数封顶挤出，不无限涨内存。
 * 键先归一（见 cacheKey）：OCR 两次识别同一句常差空格/
 * 换行，原文逐字当键命中率白白漏掉一截。
 */
internal class CircleTranslateCache(
    private val maxEntries: Int = 160,
    private val maxChars: Int = 120_000
) {
    private val map = LinkedHashMap<String, String>(16, 0.75f, true)
    private var totalChars = 0

    val size: Int get() = map.size

    operator fun get(original: String): String? =
        map[InPlaceTranslateLogic.cacheKey(original)]

    operator fun set(original: String, translated: String) {
        val key = InPlaceTranslateLogic.cacheKey(original)
        if (key.isEmpty() || translated.isEmpty()) return
        map.remove(key)?.let { totalChars -= key.length + it.length }
        map[key] = translated
        totalChars += key.length + translated.length
        val it = map.entries.iterator()
        while ((map.size > maxEntries || totalChars > maxChars) &&
            it.hasNext()) {
            val e = it.next()
            // 刚放进去的这条不挤（单条超封顶也留着用一次）
            if (e.key == key && map.size == 1) break
            totalChars -= e.key.length + e.value.length
            it.remove()
        }
    }
}

/** 原位翻译纯逻辑：要不要翻、编号批量拼/拆、底色配字色、绑定路由判定。 */
internal object InPlaceTranslateLogic {
    private val cacheKeyWsRe = Regex("\\s+")
    private val numberedMarkRe =
        Regex("(?:【|\\[)\\s*(\\d{1,3})\\s*(?:】|\\])")

    /** 缓存键归一：首尾空白去掉、内部空白/换行压成一个空格。 */
    fun cacheKey(original: String): String =
        original.trim().replace(cacheKeyWsRe, " ")

    /**
     * 圈选/整页走不走绑定模型：只有真绑了翻译角色、且绑定
     * 配置不是智谱免费路（智谱地址 + glm-4-flash）才走绑定
     * 非流式分批；没绑定（自动选智谱免费）、绑的就是智谱
     * 免费、绑定失效退自动选，都走原智谱流式路不退化速度。
     * 智谱主机精确匹配，冒充域名不算免费路。
     */
    fun useBoundRoute(source: ModelRoles.Source, baseUrl: String,
                      effectiveModel: String): Boolean =
        source == ModelRoles.Source.BOUND &&
            !(HostGuard.isZhipu(baseUrl) &&
                effectiveModel.trim() == "glm-4-flash")


    /** 基本是中文、纯数字时间、纯符号的不盖，原文露着更清楚。 */
    fun needsTranslation(text: String): Boolean {
        val t = text.trim()
        // 话题标签、文件名盖了只会遮住原样信息，不翻
        if (t.startsWith("#") && !t.contains(' ')) return false
        if (cachedRegexCircleTranslate2
                .matches(t)) return false
        var latin = 0; var cjk = 0
        for (c in text) {
            when {
                c in 'A'..'Z' || c in 'a'..'z' ||
                    c in 'À'..'ɏ' -> latin++
                c in '一'..'鿿' -> cjk++
            }
        }
        return latin >= 2 && latin * 2 >= cjk
    }

    /**
     * 整页翻译分批计划（纯逻辑）：首批小（页面顶部先出译文），
     * 后续批大一点减请求数；每批段数/字数双上限。
     * 返回每批的 [start, end) 下标区间，覆盖全部不重不漏。
     */
    fun planChunks(lengths: List<Int>, firstMaxBlocks: Int = 8,
                   maxBlocks: Int = 14, maxChars: Int = 3000):
        List<IntRange> {
        val out = ArrayList<IntRange>()
        var i = 0
        while (i < lengths.size) {
            val limit = if (out.isEmpty()) firstMaxBlocks else maxBlocks
            var chars = 0
            var j = i
            while (j < lengths.size && j - i < limit &&
                (j == i || chars + lengths[j] <= maxChars)) {
                chars += lengths[j]; j++
            }
            out.add(i until j)
            i = j
        }
        return out
    }

    fun numberedPrompt(texts: List<String>): String =
        texts.mapIndexed { i, t -> "【" + (i + 1) + "】" + t }
            .joinToString("\n")

    /** 拆【编号】译文；编号对不上/没编号的段不编造，留给上层补翻。 */
    fun parseNumbered(raw: String): Map<Int, String> {
        // 流式每 120ms 解析一次：正则提为常量不逐次编译
        val marks = numberedMarkRe.findAll(raw).toList()
        if (marks.isEmpty()) return emptyMap()
        val out = LinkedHashMap<Int, String>()
        for ((idx, m) in marks.withIndex()) {
            val n = m.groupValues[1].toIntOrNull() ?: continue
            val from = m.range.last + 1
            val to = if (idx + 1 < marks.size) marks[idx + 1].range.first
                else raw.length
            val t = raw.substring(from, to).trim()
                .trim('"', '“', '”').trim()
            if (t.isNotEmpty() && n !in out) out[n] = t
        }
        return out
    }

    fun luminance(color: Int): Double {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
    }

    fun textColorFor(bg: Int): Int =
        if (luminance(bg) > 0.6) 0xFF1B2733.toInt()
        else 0xFFFFFFFF.toInt()
}

/**
 * 原位译文层：每段译文盖回原文框，底色取原气泡色，
 * 字号按原行高、放不下自动缩小并在框内折行；
 * 点一下切换原文/译文（由服务处理）。
 */
private class InPlaceOverlayView(
    ctx: Context, private val onTap: () -> Unit
) : View(ctx) {
    var items: List<InPlaceBlock> = emptyList()
    var bmpW = 1
    var bmpH = 1
    var showTranslated = true
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1f
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private var downX = 0f; private var downY = 0f; private var downAt = 0L
    private val tmpRect = RectF()
    private val tmpBg = RectF()

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y
                downAt = System.currentTimeMillis()
            }
            MotionEvent.ACTION_UP -> {
                val moved = kotlin.math.hypot(e.x - downX, e.y - downY)
                if (moved < 28f &&
                    System.currentTimeMillis() - downAt < 450) onTap()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!showTranslated || items.isEmpty() ||
            width == 0 || height == 0) return
        val sx = width.toFloat() / max(1, bmpW)
        val sy = height.toFloat() / max(1, bmpH)
        val density = resources.displayMetrics.density
        val padX = 5f * density
        val padY = 3f * density
        for (item in items) {
            val translated = item.translated
            // 译文和原文一样（人名等）不盖，原文照常露着
            if (translated != null && translated == item.original) continue
            val rect = tmpRect.apply {
                set(item.box.left * sx, item.box.top * sy,
                    item.box.right * sx, item.box.bottom * sy)
            }
            val text = translated ?: "…"
            // 缓存键用原框宽；实际排版宽窄框会加宽（见下）
            val baseAvailW = max(24, (rect.width()).toInt())
            // 排版缓存命中（文字/框宽/框高没变）直接复用
            val cached = item.cachedLayout
            val layout: StaticLayout
            val drawH: Float
            if (cached != null && item.cachedText == text &&
                item.cachedAvailW == baseAvailW &&
                item.cachedRectH == rect.height()) {
                layout = cached
                drawH = item.cachedDrawH
            } else {
                var size = (item.lineHeight * sy * 0.80f)
                    .coerceIn(11f * density, 30f * density)
                // 窄框先加宽再排：旧版按原框宽排，30dp宽的框
                // 中文一字一行竖排、底框封顶后文字溢出盖邻段。
                // 短译文按字数估宽（封顶76dp），长译文在窄框里
                // 逐步加宽到至多2.4倍框宽/140dp起步上限内，
                // 都不超过屏宽留边
                val viewCapW = max(baseAvailW,
                    width - (16f * density).toInt())
                val maxAvailW = if (rect.width() < 140f * density)
                    min(viewCapW, max((140f * density).toInt(),
                        (rect.width() * 2.4f).toInt()))
                else baseAvailW
                var availW = max(baseAvailW, min(maxAvailW,
                    min((76f * density).toInt(),
                        (text.length * size).toInt())))
                var built = buildLayout(text, size, availW, item.fg,
                    translated == null)
                while (built.height > rect.height() * 1.30f &&
                    availW < maxAvailW) {
                    availW = min(maxAvailW, max(
                        availW + (24f * density).toInt(),
                        (availW * 1.5f).toInt()))
                    built = buildLayout(text, size, availW, item.fg,
                        translated == null)
                }
                // 加宽到顶还高：再缩字，缩到下限还高就把底框撑高
                while (built.height > rect.height() * 1.30f &&
                    size > 10f * density) {
                    size = max(10f * density, size * 0.88f)
                    built = buildLayout(text, size, availW, item.fg,
                        translated == null)
                }
                // 仍超出底框上限：限行省略号收尾，不溢出盖邻段；
                // 全文在复制译文/点看原文里都在
                val maxLines = max(1,
                    (rect.height() * 1.9f / (size * 1.18f)).toInt())
                if (built.lineCount > maxLines)
                    built = buildLayout(text, size, availW, item.fg,
                        translated == null, maxLines)
                layout = built
                drawH = max(rect.height(),
                    min(layout.height + padY * 2, rect.height() * 1.9f))
                item.cachedLayout = layout
                item.cachedText = text
                item.cachedAvailW = baseAvailW
                item.cachedRectH = rect.height()
                item.cachedDrawH = drawH
            }
            // 底框按实际排版宽撑开并夹回屏内（贴边段不半截出屏），
            // 文字跟底框走，不再按原框左沿画到框外
            val bgW = layout.width + padX * 2
            val bgLeft = (rect.centerX() - bgW / 2f).coerceIn(
                2f * density,
                max(2f * density, width - bgW - 2f * density))
            val bgTop = (rect.centerY() - drawH / 2f).coerceIn(
                2f * density,
                max(2f * density, height - drawH - 2f * density))
            val bgRect = tmpBg.apply {
                set(bgLeft, bgTop, bgLeft + bgW, bgTop + drawH)
            }
            fill.color = item.bg
            fill.alpha = if (translated == null) 205 else 246
            canvas.drawRoundRect(bgRect, 8f * density, 8f * density, fill)
            stroke.color = item.fg; stroke.alpha = 36
            canvas.drawRoundRect(bgRect, 8f * density, 8f * density, stroke)
            canvas.save()
            canvas.translate(bgLeft + padX,
                bgTop + (drawH - layout.height) / 2f)
            layout.draw(canvas)
            canvas.restore()
        }
    }

    private fun buildLayout(text: String, size: Float, widthPx: Int,
                            color: Int, center: Boolean,
                            maxLines: Int = 0): StaticLayout {
        textPaint.textSize = size
        textPaint.color = color
        textPaint.typeface = Typeface.DEFAULT
        val builder = StaticLayout.Builder
            .obtain(text, 0, text.length, textPaint, widthPx)
            .setAlignment(
                if (center) Layout.Alignment.ALIGN_CENTER
                else Layout.Alignment.ALIGN_NORMAL)
            // 均衡断行：窄框末行不剩单个字孤零零竖着
            .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
            .setLineSpacing(0f, 1.05f)
            .setIncludePad(false)
        if (maxLines > 0) builder.setMaxLines(maxLines)
            .setEllipsize(android.text.TextUtils.TruncateAt.END)
        return builder.build()
    }
}

/** 卡片放哪头（纯逻辑）：方框中心在下半屏，卡片去顶部，
 *  不盖方框下沿/底下按钮；框在上半屏或尺寸未知，卡回底部。 */
internal object CircleCardLogic {
    fun cardAtTop(boxCenterY: Float, viewH: Float): Boolean =
        viewH > 0f && boxCenterY > viewH * 0.55f
}

/** 正文限高滚动：短文卡片跟着矮，长文封顶在里面滚，
 *  不再固定占 300dp 把方框下半截盖住。 */
private class MaxHeightScrollView(
    ctx: Context, private val maxH: Int) : ScrollView(ctx) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        super.onMeasure(widthSpec,
            MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
    }
}

/** 搜索结果一条（纯逻辑，方便单测）。 */
internal data class CircleSearchHit(
    val title: String, val desc: String, val url: String)

/** 必应 RSS 结果解析（纯逻辑）：只留 http/https 链接、按链接去重、
 *  标题空了拿链接兜底，卡片上每条都能点开/复制。 */
internal object CircleSearchLogic {
    fun parseHits(body: String, limit: Int = 5): List<CircleSearchHit> {
        fun clean(x: String): String {
            var t = x.trim()
            if (t.startsWith("<![CDATA[") && t.endsWith("]]>"))
                t = t.removePrefix("<![CDATA[").removeSuffix("]]>")
            // 先解实体再去标签：摘要里的 &lt;b&gt; 解完是标签，
            // 顺序反了会把 <b> 原样显示在卡片上；&amp; 最后解，
            // 免得 &amp;lt; 被二次解成 <
            t = cachedRegexCircleTranslate3.replace(t) { m ->
                m.groupValues[1].toIntOrNull()
                    ?.takeIf { it in 32..0x10FFFF }
                    ?.let { String(Character.toChars(it)) } ?: ""
            }
            t = t.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&apos;", "'")
                .replace("&amp;", "&")
            return t.replace(cachedRegexCircleTranslate4, "")
                .replace(cachedRegexCircleTranslate1, " ").trim()
        }
        val seen = HashSet<String>()
        // 先切单条再在条内取字段：整串一条正则时，没摘要的那条
        // 会把下一条的摘要串过来
        fun field(block: String, tag: String): String =
            Regex("<" + tag + ">(.*?)</" + tag + ">",
                setOf(RegexOption.DOT_MATCHES_ALL))
                .find(block)?.groupValues?.get(1).orEmpty()
        return cachedRegexCircleTranslate5
            .findAll(body)
            .map { m ->
                val block = m.groupValues[1]
                val url = clean(field(block, "link"))
                CircleSearchHit(
                    title = clean(field(block, "title")).ifEmpty { url },
                    desc = clean(field(block, "description")).take(160),
                    url = url)
            }
            .filter { (it.url.startsWith("https://") ||
                it.url.startsWith("http://")) && seen.add(it.url) }
            .take(limit)
            .toList()
    }

    /** 整份复制用的纯文本（标题/摘要/链接齐全）。 */
    fun plainText(q: String, hits: List<CircleSearchHit>): String =
        "搜索「" + q + "」：\n\n" + hits.joinToString("\n\n") { h ->
            h.title + (if (h.desc.isNotEmpty()) "\n" + h.desc else "") +
                "\n" + h.url
        }
}

/** 方框坐标（纯逻辑用，不依赖 Android RectF，方便单测）。 */
internal data class BoxF(val left: Float, val top: Float,
                         val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    fun contains(x: Float, y: Float) =
        x in left..right && y in top..bottom
}

/** 自动方框纯逻辑：轨迹吸附、拖角缩放、框内移位、胶囊定位。 */
internal object SelectionBoxLogic {
    /**
     * 轨迹外框 → 方框：四边外扩 pad 让文字不贴边；
     * 只是点了一下/圈太小就以中心扩到最小框；最后夹进屏幕。
     */
    fun snap(bounds: BoxF, pad: Float, minW: Float, minH: Float,
             viewW: Float, viewH: Float): BoxF {
        var l = bounds.left - pad; var t = bounds.top - pad
        var r = bounds.right + pad; var b = bounds.bottom + pad
        if (r - l < minW) {
            val cx = (l + r) / 2; l = cx - minW / 2; r = cx + minW / 2
        }
        if (b - t < minH) {
            val cy = (t + b) / 2; t = cy - minH / 2; b = cy + minH / 2
        }
        return clamp(BoxF(l, t, r, b), viewW, viewH)
    }

    /**
     * 按用户圈的轨迹自适应方框（纯逻辑）：
     * - 框大小/长宽比跟着圈走：小圈小框、长条圈长条框、高窄圈
     *   高窄框，不再一律撑到旧版写死的 240×96dp 最小框；
     * - 轨迹点够多时用 IQR 围栏剔离群点，起笔/收笔拖出的一小截
     *   尾巴（少数离群点）不把框撑大一截；
     * - 只是点了一下（轨迹几乎没展开）才以落点扩 [tapW]×[tapH]；
     * - 划线/下划线（一维展开、一维没展开）只把没展开的那维
     *   扩到 [minW]/[minH]，另一维照轨迹，不整框放大。
     */
    fun adaptive(points: List<Pair<Float, Float>>, pad: Float,
                 minW: Float, minH: Float, tapW: Float, tapH: Float,
                 viewW: Float, viewH: Float): BoxF {
        if (points.isEmpty())
            return snap(BoxF(viewW / 2, viewH / 2, viewW / 2, viewH / 2),
                0f, tapW, tapH, viewW, viewH)
        // 离群尾巴剔除（IQR 围栏）：起笔/收笔拖出的一小截在
        // 主圈分布之外，剔掉不撑框；正常圈/矩形/划线的点都在
        // 围栏内，边界照轨迹极值不缩水。点太少不剔。
        fun axisBounds(values: List<Float>): Pair<Float, Float> {
            val sorted = values.sorted()
            if (sorted.size < 24) return sorted.first() to sorted.last()
            fun q(f: Float) = sorted[((sorted.size - 1) * f).toInt()]
            val q1 = q(0.25f); val q3 = q(0.75f)
            val iqr = q3 - q1
            if (iqr <= 0f) return sorted.first() to sorted.last()
            val lo = q1 - 1.5f * iqr; val hi = q3 + 1.5f * iqr
            val kept = sorted.filter { it in lo..hi }
            return if (kept.isEmpty()) sorted.first() to sorted.last()
                else kept.first() to kept.last()
        }
        val (l, r) = axisBounds(points.map { it.first })
        val (t, b) = axisBounds(points.map { it.second })
        val bounds = BoxF(l, t, r, b)
        // 点按：两维都没展开，按落点扩一框找字
        if (bounds.width < minW * 0.35f && bounds.height < minH * 0.5f) {
            val cx = (bounds.left + bounds.right) / 2
            val cy = (bounds.top + bounds.bottom) / 2
            return clamp(BoxF(cx - tapW / 2, cy - tapH / 2,
                cx + tapW / 2, cy + tapH / 2), viewW, viewH)
        }
        return snap(bounds, pad, minW, minH, viewW, viewH)
    }

    /** 夹进屏幕：先平移保大小，实在比屏幕大才裁边。 */
    fun clamp(box: BoxF, viewW: Float, viewH: Float): BoxF {
        var l = box.left; var t = box.top
        var r = box.right; var b = box.bottom
        if (r - l >= viewW) { l = 0f; r = viewW }
        else {
            if (l < 0f) { r -= l; l = 0f }
            if (r > viewW) { l -= r - viewW; r = viewW }
        }
        if (b - t >= viewH) { t = 0f; b = viewH }
        else {
            if (t < 0f) { b -= t; t = 0f }
            if (b > viewH) { t -= b - viewH; b = viewH }
        }
        return BoxF(l, t, r, b)
    }

    /** 落点在哪个角的把手内：0左上 1右上 2左下 3右下，-1不在。 */
    fun cornerAt(box: BoxF, x: Float, y: Float, radius: Float): Int {
        val corners = listOf(
            box.left to box.top, box.right to box.top,
            box.left to box.bottom, box.right to box.bottom)
        var best = -1; var bestD = radius
        for ((i, c) in corners.withIndex()) {
            val d = kotlin.math.hypot(x - c.first, y - c.second)
            if (d <= bestD) { bestD = d; best = i }
        }
        return best
    }

    /** 拖角缩放：对应两边跟手指走，最小尺寸和屏幕边界都守住。 */
    fun resize(box: BoxF, corner: Int, x: Float, y: Float,
               minW: Float, minH: Float,
               viewW: Float, viewH: Float): BoxF {
        var l = box.left; var t = box.top
        var r = box.right; var b = box.bottom
        when (corner) {
            0 -> { l = x; t = y }
            1 -> { r = x; t = y }
            2 -> { l = x; b = y }
            3 -> { r = x; b = y }
        }
        l = l.coerceIn(0f, viewW); r = r.coerceIn(0f, viewW)
        t = t.coerceIn(0f, viewH); b = b.coerceIn(0f, viewH)
        if (r - l < minW) {
            if (corner == 0 || corner == 2) l = r - minW else r = l + minW
        }
        if (b - t < minH) {
            if (corner == 0 || corner == 1) t = b - minH else b = t + minH
        }
        return clamp(BoxF(l, t, r, b), viewW, viewH)
    }

    /** 框内拖动移位：大小不变，夹进屏幕。 */
    fun move(box: BoxF, dx: Float, dy: Float,
             viewW: Float, viewH: Float): BoxF =
        clamp(BoxF(box.left + dx, box.top + dy,
            box.right + dx, box.bottom + dy), viewW, viewH)

    /**
     * 「选择文本」胶囊位置：居中贴在框上方，框太靠顶就放框下方；
     * 左右夹进屏幕不溢出。
     */
    fun pillRect(box: BoxF, pillW: Float, pillH: Float, gap: Float,
                 viewW: Float, viewH: Float): BoxF {
        val cx = (box.left + box.right) / 2
        var l = cx - pillW / 2
        l = l.coerceIn(4f, max(4f, viewW - pillW - 4f))
        var t = box.top - gap - pillH
        if (t < 4f) t = box.bottom + gap
        t = t.coerceIn(4f, max(4f, viewH - pillH - 4f))
        return BoxF(l, t, l + pillW, t + pillH)
    }
}

/**
 * 手指圈选层（像谷歌即圈即搜）：手指画圈时只显示轨迹、不出方框，
 * 松手后才按全部轨迹自适应定框（小圈小框、长条长条框）
 * 并立刻识别翻译；方框四角把手拖动调大小、框内拖动移位，
 * 调完松手按新框重新识别；框上方「选择文本」胶囊点开可选字复制；
 * 点框不拖切换原文/译文；框外落手直接重圈。
 * 识别/翻译忙时不接受调整，免得框和内容对不上。
 * 整页翻译没方框时不挡译文层点按（返回 false 交给下层）。
 *
 * 跟手速度：MOVE 收全部历史采样点（快圈不丢极值点、框不缩水），
 * 画圈时只重绘轨迹脏区不整屏 invalidate（底下是整屏截图，
 * 整屏重绘是画圈发涩的主因）；onDraw 不新建 Paint/集合。
 */
private class CircleDrawView(
    ctx: Context,
    private val onBoxSettled: (RectF, Int, Int) -> Unit,
    private val onSelectText: () -> Unit,
    private val onBoxTap: () -> Unit,
    private val isBusy: () -> Boolean,
    private val isOverlayShown: () -> Boolean
) : View(ctx) {
    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val path = Path()
    private val bounds = RectF()
    // 全部轨迹点（历史采样也在内）：松手按它算自适应框
    private val points = ArrayList<Pair<Float, Float>>(256)
    private var drawing = false
    private var box: BoxF? = null
    // 拖动状态：-2 没拖，-1 移位，0..3 拖角
    private var dragCorner = -2
    private var downX = 0f; private var downY = 0f
    private var lastX = 0f; private var lastY = 0f
    private var downAt = 0L
    private var boxAtDown: BoxF? = null
    // 上一帧脏区：新脏区与它并集一起重绘，旧轨迹不残影
    private val dirty = Rect()
    private val tmpRect = RectF()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.rgb(64, 170, 255)
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 16f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.argb(90, 255, 255, 255)
    }
    private val boxStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = Color.argb(230, 255, 255, 255)
    }
    private val dimPaint = Paint().apply {
        color = Color.argb(46, 10, 25, 45)
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(5f)
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val handleGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(9f)
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(140, 64, 170, 255)
    }
    private val pillFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 255, 255, 255)
    }
    private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(36, 52, 71)
        textSize = dp(14f)
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val pillW by lazy { pillText.measureText("选择文本") + dp(36f) }

    fun isDrawing(): Boolean = drawing

    fun clearBox() {
        box = null; drawing = false; dragCorner = -2
        points.clear(); path.reset(); invalidate()
    }

    private fun pillRectOf(b: BoxF): BoxF =
        SelectionBoxLogic.pillRect(
            b, pillW, dp(36f), dp(10f),
            width.toFloat(), height.toFloat())

    /** 轨迹 → 自适应框（只在松手时算，画圈中不出框）：
     *  pad 6dp、最小 52×40dp（只兜底，不撑大正常圈）、
     *  点按才扩 180×72dp。旧版最小 240×96dp 是框不跟圈的主因。 */
    private fun adaptiveBox(): BoxF = SelectionBoxLogic.adaptive(
        points, pad = dp(6f), minW = dp(52f), minH = dp(40f),
        tapW = dp(180f), tapH = dp(72f),
        viewW = width.toFloat(), viewH = height.toFloat())

    private fun addPoint(x: Float, y: Float) {
        points.add(x to y)
        bounds.union(x, y)
        // 中点二次曲线平滑，快画不折线
        path.quadTo(lastX, lastY, (lastX + x) / 2, (lastY + y) / 2)
        lastX = x; lastY = y
    }

    /** 只重绘轨迹脏区（与上一帧并集），不整屏重绘。 */
    private fun invalidateStroke() {
        val m = dp(14f)
        tmpRect.set(bounds.left - m, bounds.top - m,
            bounds.right + m, bounds.bottom + m)
        val now = Rect(
            tmpRect.left.toInt(), tmpRect.top.toInt(),
            tmpRect.right.toInt(), tmpRect.bottom.toInt())
        if (!dirty.isEmpty) now.union(dirty)
        dirty.set(now)
        invalidate(now)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val b = box
        // 整页原位翻译没方框：不挡译文层点按切换原文
        if (b == null && !drawing && isOverlayShown()) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (isBusy()) return true
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                downAt = System.currentTimeMillis()
                boxAtDown = b
                if (b != null) {
                    if (pillRectOf(b).contains(e.x, e.y)) {
                        dragCorner = -3 // 点胶囊，松手触发选择文本
                        return true
                    }
                    val corner = SelectionBoxLogic.cornerAt(
                        b, e.x, e.y, dp(36f))
                    if (corner >= 0) { dragCorner = corner; return true }
                    if (b.contains(e.x, e.y)) { dragCorner = -1; return true }
                }
                // 框外（或还没框）：开始画圈，旧框先撤
                box = null; dragCorner = -2
                drawing = true
                points.clear(); points.add(e.x to e.y)
                path.reset(); path.moveTo(e.x, e.y)
                bounds.set(e.x, e.y, e.x, e.y)
                dirty.setEmpty()
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val cur = box
                when {
                    drawing -> {
                        // 历史采样全收：快圈时系统把多个点打包在一个
                        // MOVE 里，只取当前点会丢圈的极值、框缩水
                        for (i in 0 until e.historySize)
                            addPoint(e.getHistoricalX(i),
                                e.getHistoricalY(i))
                        addPoint(e.x, e.y)
                        // 画圈中只画轨迹、不出方框（用户定），
                        // 松手才按全部轨迹自适应定框；也不为算框
                        // 拖慢跟手
                        invalidateStroke()
                    }
                    cur != null && dragCorner >= 0 -> {
                        box = SelectionBoxLogic.resize(
                            cur, dragCorner, e.x, e.y,
                            dp(52f), dp(36f),
                            width.toFloat(), height.toFloat())
                        invalidate()
                    }
                    cur != null && dragCorner == -1 -> {
                        box = SelectionBoxLogic.move(
                            cur, e.x - lastX, e.y - lastY,
                            width.toFloat(), height.toFloat())
                        invalidate()
                    }
                }
                if (!drawing) { lastX = e.x; lastY = e.y }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val cancelled =
                    e.actionMasked == MotionEvent.ACTION_CANCEL
                when {
                    drawing -> {
                        drawing = false
                        if (!cancelled) {
                            points.add(e.x to e.y)
                            // 按全部轨迹自适应定框，立刻按框识别
                            val snapped = adaptiveBox()
                            box = snapped
                            path.reset()
                            invalidate()
                            onBoxSettled(
                                RectF(snapped.left, snapped.top,
                                    snapped.right, snapped.bottom),
                                width, height)
                        } else {
                            path.reset(); invalidate()
                        }
                        points.clear()
                    }
                    dragCorner == -3 -> {
                        if (!cancelled) onSelectText()
                    }
                    dragCorner >= 0 || dragCorner == -1 -> {
                        val cur = box; val before = boxAtDown
                        val moved = kotlin.math.hypot(
                            e.x - downX, e.y - downY)
                        when {
                            cancelled -> { box = before; invalidate() }
                            cur != null && before != null &&
                                cur != before && moved > dp(6f) ->
                                // 调完松手按新框重新识别翻译
                                onBoxSettled(
                                    RectF(cur.left, cur.top,
                                        cur.right, cur.bottom),
                                    width, height)
                            // 点框不拖：切换原文/译文
                            dragCorner == -1 &&
                                System.currentTimeMillis() - downAt < 450 ->
                                onBoxTap()
                        }
                    }
                }
                dragCorner = -2; boxAtDown = null
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (drawing) {
            // 画圈中只有轨迹，方框松手后才出现
            canvas.drawPath(path, glow)
            canvas.drawPath(path, paint)
        }
        val b = box ?: return
        tmpRect.set(b.left, b.top, b.right, b.bottom)
        // 框外轻压暗，框内保持原亮度，选中范围一眼看清
        canvas.drawRect(0f, 0f, width.toFloat(), b.top, dimPaint)
        canvas.drawRect(0f, b.bottom, width.toFloat(),
            height.toFloat(), dimPaint)
        canvas.drawRect(0f, b.top, b.left, b.bottom, dimPaint)
        canvas.drawRect(b.right, b.top, width.toFloat(), b.bottom,
            dimPaint)
        canvas.drawRoundRect(tmpRect, dp(10f), dp(10f), boxStroke)
        // 四角 L 形把手（谷歌同款样式）：蓝光晕垫底、白把手在上
        val arm = dp(26f)
        drawHandle(canvas, b.left, b.top, arm, arm)
        drawHandle(canvas, b.right, b.top, -arm, arm)
        drawHandle(canvas, b.left, b.bottom, arm, -arm)
        drawHandle(canvas, b.right, b.bottom, -arm, -arm)
        // 「选择文本」胶囊
        val pill = pillRectOf(b)
        tmpRect.set(pill.left, pill.top, pill.right, pill.bottom)
        canvas.drawRoundRect(tmpRect, pill.height / 2,
            pill.height / 2, pillFill)
        val baseline = pill.top + pill.height / 2 -
            (pillText.descent() + pillText.ascent()) / 2
        canvas.drawText("选择文本",
            (pill.left + pill.right) / 2, baseline, pillText)
    }

    private fun drawHandle(canvas: Canvas, cx: Float, cy: Float,
                           dx: Float, dy: Float) {
        canvas.drawLine(cx, cy, cx + dx, cy, handleGlow)
        canvas.drawLine(cx, cy, cx, cy + dy, handleGlow)
        canvas.drawLine(cx, cy, cx + dx, cy, handlePaint)
        canvas.drawLine(cx, cy, cx, cy + dy, handlePaint)
    }
}

/**
 * 默认助手入口：用户把 Aperio 设为默认助手后，长按底部横条/主页键
 * 系统调这里，进问当前屏幕面板（AssistPanel，含圈搜翻译入口）。
 * 没设为默认助手时圈选仍用悬浮球小窗触发。
 */
class CircleAssistantService : VoiceInteractionService()

class CircleAssistantSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        ServiceGuard.installCrashLog(this)
        return CircleAssistantSession(this)
    }
}

/**
 * 助手会话本体在 AssistPanel.kt（问当前屏幕面板，圈搜翻译
 * 是面板里的一个入口）；这里只保留系统清单里登记的类名
 * 接线，不再一唤起就直达圈选。
 */
class CircleAssistantSession(ctx: Context) : AssistPanelSession(ctx)

/** 助手服务要求的识别服务占位：圈选翻译不用它，真语音走系统识别。 */
class CircleRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent?, callback: Callback?) {
        runCatching { callback?.error(SpeechRecognizer.ERROR_CLIENT) }.onFailure { AppLog.swallowed("CircleTranslate", it) }
    }
    override fun onCancel(callback: Callback?) {
        ServiceGuard.guardUnit("CircleTranslate") {
            callback?.error(SpeechRecognizer.ERROR_CLIENT)
        }
    }
    override fun onStopListening(callback: Callback?) {
        ServiceGuard.guardUnit("CircleTranslate") {
            callback?.error(SpeechRecognizer.ERROR_CLIENT)
        }
    }
}
