package com.xlm.aperiolite.ui

import android.Manifest
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.RenderProcessGoneDetail
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.xlm.aperiolite.core.BrowserAutomation
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 两个内置浏览器（2026-12-16 用户要求：通用一个、Muse 一个）。
 *
 * 通用浏览器独立进程 + 自己的 WebView 数据目录，登录不串。
 * Muse 网页与对话界面内嵌的 Muse 网页共用主进程和同一数据目录
 * （后缀 muse）：对话页登一次，设备空间/侧边栏打开 Muse 网页也是
 * 已登录，反之亦然。登录 Cookie 落盘保存，关掉重开还在，
 * 不用每次重登；重开回到上次停留的页面。
 */
class GeneralBrowserActivity : BaseBrowserActivity() {
    override val dataSuffix = "general"
    override val prefsName = "browser_general"
    override val homeUrl = "https://www.bing.com/"
    override val titleText = "通用浏览器"
    override val trustedMicHost: String? = null
    // 模型网页自动化只走通用浏览器（自己的登录态），不碰 Muse 网页
    override val automationEnabled = true
}

class MuseBrowserActivity : BaseBrowserActivity() {
    override val dataSuffix = MuseWeb.DATA_SUFFIX
    override val prefsName = MuseWeb.PREFS_NAME
    override val homeUrl = MuseWeb.HOME_URL
    override val titleText = "Muse 网页"
    // Muse 网页语音要用麦克风：只给 muse.ai 域名放行，其他站点一律拒绝
    override val trustedMicHost = "muse.ai"
}


/**
 * 网页非 http(s) 跳转净化：intent:// 能指定任意组件+带参数，
 * 恶意网页可借此唤起本应用 MainActivity 塞 wake_text 自动
 * 发送、或唤起别的应用内部页。一律：不许指定组件、不许指向
 * 本应用、剥掉 URI 授权标记、只留 BROWSABLE 唤起；
 * 普通协议只放行电话/短信/邮件/地图，file/content/javascript
 * 等直接拒。返回 null = 不打开。
 */
internal fun safeExternalIntent(ctx: Context, url: String): Intent? {
    if (url.startsWith("intent://")) {
        val intent = runCatching {
            Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
        }.getOrNull() ?: return null
        if (intent.component != null) return null
        if (intent.`package` == ctx.packageName) return null
        intent.selector = null
        intent.removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        return intent
    }
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in setOf(
            "tel", "sms", "smsto", "mailto", "geo", "market"))
        return null
    return Intent(Intent.ACTION_VIEW, uri)
}

/** 下载文件名只留末段：Content-Disposition 里塞 ../ 不许穿越下载目录。 */
internal fun safeDownloadName(name: String): String =
    name.substringAfterLast('/').substringAfterLast('\\')
        .filter { it.code >= 32 }.trim()
        .ifEmpty { "download" }.take(120)

/**
 * Muse 页「只剩外壳」判定（纯逻辑，方便单测）。
 * 2026-12-17 真机截图：标题卡（Muse+对话名）和输入框都在，
 * 中间消息区一片空白——正文文字只剩十几个字。旧自愈只认
 * 正文为 0，这种半死状态永远不触发、加载又已报完成，
 * 连重载按钮都不出现，用户只能对着空白干等。
 * 正常对话页（哪怕只有一问一答）正文都远超这个数；
 * 新对话的问候+建议也超过。阈值压低，宁可少误判。
 */
internal object MuseShellLogic {
    const val SHELL_MAX_TEXT = 40
    fun shellOnly(textLength: Int): Boolean =
        textLength in 0..SHELL_MAX_TEXT
}

/**
 * Muse 网页的共用配置：对话界面内嵌和独立 Muse 网页入口同一份，
 * 同一数据目录、同一登录状态。对话页不再走 GitHub 中转，
 * 直接显示网页端，回复秒回、附件走网页自带上传。
 */
object MuseWeb {
    const val HOME_URL = "https://muse.ai"
    const val PREFS_NAME = "browser_muse"
    const val DATA_SUFFIX = "muse"
    private const val KEY_LAST_URL = "last_url"

    /**
     * 必须在本进程创建任何 WebView 之前调用（MainActivity.onCreate
     * 第一件事、MuseBrowserActivity.onCreate）。已设过/已建过 WebView
     * 时系统会抛异常，吞掉即可——那种情况沿用已有目录，登录仍落盘。
     */
    fun prepareProcess() {
        runCatching { WebView.setDataDirectorySuffix(DATA_SUFFIX) }
    }

    /** 外壳自愈状态挂在 WebView tag 上，复用实例时也能接着用。 */
    private class ShellState {
        var retried = false
        var checkPending = false
        var generation = 0
        var errorPolls = 0
    }

    /**
     * 外壳自愈：页面报完成几秒后正文仍只有标题/输入框那点字
     * （消息区空白），清缓存自动重载一次；重载后还这样就明说
     * 并让宿主出「重新加载/回主页」胶囊，不无限刷。之后继续
     * 慢查几次，消息自己出来了就把报错胶囊撤掉（慢网络时
     * 消息可能迟到，不能把人挡在胶囊后面）。
     */
    private fun scheduleShellCheck(
        view: WebView,
        state: ShellState,
        onNotice: (String) -> Unit,
        onLoadState: (Boolean) -> Unit,
        onLoadError: (String) -> Unit,
        delayMs: Long
    ) {
        if (state.checkPending) return
        state.checkPending = true
        val gen = state.generation
        view.postDelayed({
            state.checkPending = false
            if (!view.isAttachedToWindow || gen != state.generation ||
                !isMusePage(view.url)) return@postDelayed
            view.evaluateJavascript(
                "(document.body?document.body.innerText" +
                    ".trim().length:0)") { r ->
                val len = r?.trim()?.toIntOrNull() ?: -1
                if (len < 0 || !view.isAttachedToWindow) {
                    return@evaluateJavascript
                }
                when {
                    !MuseShellLogic.shellOnly(len) -> {
                        state.errorPolls = 0
                        onLoadError("")
                    }
                    !state.retried -> {
                        state.retried = true
                        onNotice("Muse 页消息没出来，正在自动重载")
                        onLoadState(true)
                        view.clearCache(true)
                        view.reload()
                    }
                    else -> {
                        onLoadState(false)
                        onLoadError("Muse 页消息没加载出来，" +
                            "点重新加载或回主页")
                        if (state.errorPolls < 3) {
                            state.errorPolls++
                            scheduleShellCheck(view, state, onNotice,
                                onLoadState, onLoadError, 6_000)
                        }
                    }
                }
            }
        }, delayMs)
    }

    /**
     * 切回对话页复用旧实例时查一次：离开期间页面可能已半死
     * （只剩外壳），只 onResume 不会自己好。给一次自愈机会，
     * 健康页面什么都不做、不重载、不丢位置。
     */
    fun healIfShellOnly(
        view: WebView,
        onNotice: (String) -> Unit,
        onLoadError: (String) -> Unit
    ) {
        val state = view.tag as? ShellState ?: return
        state.retried = false
        state.errorPolls = 0
        view.requestLayout()
        view.invalidate()
        scheduleShellCheck(view, state, onNotice, {}, onLoadError, 2_500)
    }

    /**
     * 建一个可直接嵌进对话界面的 Muse 网页 WebView：
     * 记住登录（Cookie 含第三方、页面完成即落盘）、回到上次页面、
     * 文件上传/麦克风/下载都接好，失败明说不假装。
     * onFileChooser 返回 false 表示没能打开选择器；
     * onMicPermissionNeeded 由宿主申请 RECORD_AUDIO 后回调 pending 请求。
     */
    fun create(
        context: Context,
        onFileChooser: (Intent) -> Boolean,
        onMicPermissionNeeded: (PermissionRequest) -> Unit,
        onNotice: (String) -> Unit,
        onNavChanged: (Boolean) -> Unit = {},
        onLoadState: (Boolean) -> Unit = {},
        onLoadError: (String) -> Unit = {},
        onRenderGone: () -> Unit = {}
    ): WebView {
        prepareProcess()
        val prefs = context.getSharedPreferences(
            PREFS_NAME, Context.MODE_PRIVATE)
        val web = WebView(context)
        val shellState = ShellState()
        web.tag = shellState
        // 干净全屏：无滚动条/边缘拉伸光晕，像应用内页面不像浏览器。
        // 底色必须不透明（与网页同为白）：透明底在部分 ROM 上动态内容
        // （消息列表）不重绘，只剩头像和输入框、中间一片空白，
        // 发出去的消息也看不见（2026-12-16 真机截图）。
        web.setBackgroundColor(Color.WHITE)
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        web.overScrollMode = View.OVER_SCROLL_NEVER
        // 不强加硬件图层：WebView 本身已硬件加速，额外套一层
        // 在部分 ROM 上大面积滚动层（消息列表）不绘制，
        // 只剩固定的标题/输入框、中间空白（2026-12-17 真机）
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            // muse.ai 是移动网页应用：按页面自己的 viewport 排版，
            // 不要概览缩放（那是给桌面页的，会把消息区缩没/错位）；
            // 字号固定 100，不跟系统大字体把布局撑坏；应用式页面不给缩放
            loadWithOverviewMode = false
            useWideViewPort = true
            textZoom = 100
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            // allowContentAccess 保持默认开：文件选择器上传附件走 content://，关掉可能断上传
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            @Suppress("DEPRECATION")
            saveFormData = false
            // 去掉 WebView 标识（; wv 和 Version/4.0 都是），
            // 免得站点按 WebView 降级、实时消息不推
            userAgentString = userAgentString
                .replace("; wv", "").replace("Version/4.0 ", "")
        }
        // 旧版缓存的网页外壳可能与新版接口对不上、消息区空白：
        // 本版一次性清 HTTP 缓存（不清 Cookie/登录），之后照常缓存
        if (!prefs.getBoolean("web_cache_fix_136", false)) {
            web.clearCache(true)
            prefs.edit().putBoolean("web_cache_fix_136", true).apply()
        }
        // JS 定时器/实时连接别处于暂停态，否则新消息不推、发了不显示
        web.resumeTimers()
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = object : WebViewClient() {
            var homeReloadAt = 0L

            override fun onPageStarted(
                view: WebView?, url: String?,
                favicon: android.graphics.Bitmap?
            ) {
                // 新一页开始：旧页的外壳检查作废，别拿旧结果重载新页
                shellState.generation++
                shellState.checkPending = false
                onLoadState(true)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?, request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (url.startsWith("http://") ||
                    url.startsWith("https://")) return false
                // 非主框架/无手势的 intent 跳转一律拦（广告/脚本偷唤起应用）
                if (request?.isForMainFrame != true ||
                    request.hasGesture() != true) return true
                val intent = safeExternalIntent(context, url)
                if (intent == null ||
                    !runCatching { context.startActivity(intent) }.isSuccess) {
                    onNotice("这个链接打不开")
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                // 只记 muse.ai 自己的页面：登录跳转的中间页记下来，
                // 下次直接打开它就会只剩外壳、看不到消息
                if (isMusePage(url)) {
                    prefs.edit().putString(KEY_LAST_URL, url).apply()
                }
                // 登录 Cookie 立刻落盘，杀进程/重启也不丢
                CookieManager.getInstance().flush()
                // 页面好了就确保在跑并重绘一帧，防消息区停在空白
                view?.onResume()
                view?.resumeTimers()
                view?.invalidate()
                onNavChanged(view?.canGoBack() == true)
                onLoadState(false)
                // 外壳自愈：整页空白和「只剩标题+输入框、消息区
                // 空白」都算（旧版只认正文为 0，后者永远不触发）
                val v = view ?: return
                if (isMusePage(url)) {
                    scheduleShellCheck(v, shellState, onNotice,
                        onLoadState, onLoadError, 6_000)
                }
            }

            override fun onRenderProcessGone(
                view: WebView?, detail: RenderProcessGoneDetail?
            ): Boolean {
                // 网页渲染进程崩了（内存紧/脚本崩）：旧 WebView
                // 只剩白屏且永远恢复不了。返回 true 不让应用跟着崩，
                // 通知宿主销毁旧实例、建新的重新加载（登录在 Cookie
                // 里，不丢）。没这个处理时切走切回还是同一块白屏
                onLoadState(false)
                onRenderGone()
                return true
            }

            override fun onReceivedError(
                view: WebView?, request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    onLoadState(false)
                    onLoadError("Muse 网页打不开，检查网络（要开代理）")
                    onNotice("Muse 网页打不开，检查网络（要开代理）")
                }
            }

            override fun onReceivedHttpError(
                view: WebView?, request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                // 记下的旧页面失效（404/410 等）：回主页一次，
                // 不停在只剩头像和输入框的空壳页；主页本身报错不循环
                val code = errorResponse?.statusCode ?: 0
                val now = System.currentTimeMillis()
                // 只对真失效的旧页面（404/410）回主页；401/403 多半
                // 是登录流程，硬跳主页会和登录互相打架、页面闪白。
                // 30 秒内只跳一次，防主页也报错时来回循环白屏
                if (request?.isForMainFrame == true &&
                    (code == 404 || code == 410) &&
                    request.url?.toString() != HOME_URL &&
                    now - homeReloadAt > 30_000) {
                    homeReloadAt = now
                    prefs.edit().remove(KEY_LAST_URL).apply()
                    view?.loadUrl(HOME_URL)
                    onNotice("刚才的页面失效了，已回 Muse 主页")
                }
            }

            override fun onReceivedSslError(
                view: WebView?, handler: SslErrorHandler?,
                error: SslError?
            ) {
                handler?.cancel()
                onNotice("证书有问题，已拦下")
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                // 上一次回调没回填就先作废：留着旧回调会让网页
                // 附件按钮之后再点没反应（无法再添加文件）
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = filePathCallback
                val intent = FilePickers.webChooserIntent(
                    context, fileChooserParams)
                val ok = intent != null && onFileChooser(intent)
                if (!ok) {
                    pendingFileCallback = null
                    filePathCallback?.onReceiveValue(null)
                    onNotice("打不开文件选择")
                }
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                val req = request ?: return
                val host = req.origin?.host.orEmpty()
                val trusted = host == "muse.ai" ||
                    host.endsWith(".muse.ai")
                val wantsMic = req.resources.contains(
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                if (!trusted || !wantsMic) {
                    req.deny(); return
                }
                if (context.checkSelfPermission(
                        Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED) {
                    req.grant(arrayOf(
                        PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else onMicPermissionNeeded(req)
            }
        }
        web.setDownloadListener { url, userAgent, disposition, mime, _ ->
            val name = safeDownloadName(
                URLUtil.guessFileName(url, disposition, mime))
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(name)
                setNotificationVisibility(DownloadManager.Request
                    .VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, name)
                if (!userAgent.isNullOrEmpty()) {
                    addRequestHeader("User-Agent", userAgent)
                }
                CookieManager.getInstance().getCookie(url)?.let {
                    addRequestHeader("Cookie", it)
                }
            }
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE)
                as? DownloadManager
            val ok = dm != null &&
                runCatching { dm.enqueue(request) }.isSuccess
            onNotice(if (ok) "开始下载到「下载」文件夹"
                else "下载打不开")
        }
        // 只恢复 muse.ai 自己的页面；记下的是登录中间页/外站就回主页，
        // 主页会进当前对话，消息都在，不停在空壳页
        val last = prefs.getString(KEY_LAST_URL, "").orEmpty()
        web.loadUrl(if (isMusePage(last)) last else HOME_URL)
        return web
    }

    /** 是不是 muse.ai 自己的页面（登录/回调中间页不算）。 */
    fun isMusePage(url: String?): Boolean {
        if (url.isNullOrEmpty()) return false
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val host = uri.host.orEmpty()
        if (host != "muse.ai" && !host.endsWith(".muse.ai")) return false
        val path = uri.path.orEmpty().lowercase()
        return !path.contains("login") && !path.contains("auth") &&
            !path.contains("callback")
    }

    /** 网页文件上传的待回填回调，宿主选完文件后取走回填。 */
    var pendingFileCallback: ValueCallback<Array<Uri>>? = null
}

abstract class BaseBrowserActivity : ComponentActivity() {
    protected abstract val dataSuffix: String
    protected abstract val prefsName: String
    protected abstract val homeUrl: String
    protected abstract val titleText: String
    protected abstract val trustedMicHost: String?
    /** 模型网页自动化宿主开关：只有通用浏览器开，Muse 网页不开。 */
    protected open val automationEnabled: Boolean = false

    private var web: WebView? = null
    // 自动化状态：页面加载标记（等加载完再读）、忙标记（一条一条做）、
    // 敏感值只存内存（命令文件里没有），用完/超时即删，不落盘不回显
    private var pageLoading = false
    private var pageLoadError: String? = null
    private var automationBusy = false
    private var automationDestroyed = false
    private val sensitiveValues = mutableMapOf<String, String>()
    private val automationHandler = Handler(Looper.getMainLooper())
    private val automationPoll = object : Runnable {
        override fun run() {
            if (automationDestroyed) return
            if (!automationBusy) processNextAutomation()
            automationHandler.postDelayed(this, 500)
        }
    }
    private var addressBar: EditText? = null
    private var progressBar: ProgressBar? = null
    private var backBtn: TextView? = null
    private var forwardBtn: TextView? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingMicRequest: PermissionRequest? = null

    // ComponentActivity 没有可重写的 onRequestPermissionsResult
    // （签名对不上，CI 报 overrides nothing），权限走 ActivityResult 启动器
    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()) { granted ->
        val req = pendingMicRequest
        pendingMicRequest = null
        if (granted) {
            req?.grant(arrayOf(
                PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        } else {
            req?.deny()
            toast("没给麦克风权限，网页语音用不了")
        }
    }

    private val fileChooser = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()) { result ->
        val cb = fileCallback
        fileCallback = null
        cb?.onReceiveValue(
            WebChromeClient.FileChooserParams.parseResult(
                result.resultCode, result.data))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private val prefs get() = getSharedPreferences(prefsName, MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 必须在本进程创建任何 WebView 之前设数据目录后缀，
        // 两个浏览器进程各用各的目录，登录状态才真正分开
        runCatching { WebView.setDataDirectorySuffix(dataSuffix) }
        title = titleText
        setContentView(buildUi())
        // 回到上次停留的页面；没记录（第一次）打开主页。
        // Muse 网页只恢复 muse.ai 自己的页面，登录中间页回主页
        val last = prefs.getString(KEY_LAST_URL, "").orEmpty()
        val restore = last.startsWith("http") &&
            (trustedMicHost == null || MuseWeb.isMusePage(last))
        web?.loadUrl(if (restore) last else homeUrl)
        if (automationEnabled) {
            captureAutomationIntent(intent)
            BrowserAutomation.cleanup(this)
            automationHandler.post(automationPoll)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (automationEnabled) {
            captureAutomationIntent(intent)
            // 工具拉起前台时立刻看一眼队列，不等下个轮询周期
            if (!automationBusy) processNextAutomation()
        }
    }

    /** 敏感值只经 Intent 进内存，按命令号对号，用完即删。 */
    private fun captureAutomationIntent(intent: Intent?) {
        val id = intent?.getStringExtra(BrowserAutomation.EXTRA_CMD_ID)
            ?: return
        val value = intent.getStringExtra(
            BrowserAutomation.EXTRA_SENSITIVE_VALUE) ?: return
        // 用完立刻从 Intent 摘掉，防重投递/保存状态里留敏感值
        intent.removeExtra(BrowserAutomation.EXTRA_SENSITIVE_VALUE)
        intent.removeExtra(BrowserAutomation.EXTRA_CMD_ID)
        // 只认队列里真存在的敏感命令，外部塞的 intent 不种值
        val pending = BrowserAutomation.peekPending(this)
        if (pending == null || pending.id != id || !pending.sensitive)
            return
        if (sensitiveValues.size > 8) sensitiveValues.clear()
        sensitiveValues[id] = value
    }

    private fun buildUi(): View {
        val ink = Color.rgb(36, 52, 71)
        val sub = Color.rgb(110, 130, 152)
        fun navButton(label: String, onClick: () -> Unit): TextView =
            TextView(this).apply {
                text = label
                textSize = 18f
                gravity = Gravity.CENTER
                setTextColor(ink)
                setPadding(dp(9), dp(6), dp(9), dp(6))
                setOnClickListener { onClick() }
            }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(238, 246, 255))
            fitsSystemWindows = true
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val back = navButton("←") { if (web?.canGoBack() == true) web?.goBack() }
        val forward = navButton("→") {
            if (web?.canGoForward() == true) web?.goForward()
        }
        backBtn = back; forwardBtn = forward
        bar.addView(back)
        bar.addView(forward)
        bar.addView(navButton("↻") { web?.reload() })
        val address = EditText(this).apply {
            hint = "输入网址或搜索"
            textSize = 13f
            maxLines = 1
            setSingleLine(true)
            setTextColor(ink)
            setHintTextColor(sub)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.WHITE)
                setStroke(maxOf(1, dp(1)), Color.rgb(190, 220, 248))
            }
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    openInput(text?.toString().orEmpty())
                    true
                } else false
            }
            // 点地址栏全选，方便直接改/重输
            setOnFocusChangeListener { _, has -> if (has) selectAll() }
        }
        addressBar = address
        bar.addView(address, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(navButton("⌂") { web?.loadUrl(homeUrl) })
        bar.addView(navButton("⋯") { showMenu() })
        bar.addView(navButton("✕") { finish() })
        root.addView(bar)

        val progress = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        progressBar = progress
        root.addView(progress, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(3)))

        val wv = WebView(this).apply {
            // Muse 页同内嵌版：白底不透明、按页面 viewport 排版、
            // 不概览缩放，防消息区空白；通用浏览器保持桌面页概览
            if (trustedMicHost != null) setBackgroundColor(Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadWithOverviewMode = trustedMicHost == null
            settings.useWideViewPort = true
            settings.textZoom = 100
            settings.builtInZoomControls = trustedMicHost == null
            settings.displayZoomControls = false
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.mixedContentMode =
                WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.saveFormData = false
            // 去掉 WebView 标识（; wv 和 Version/4.0 都是），
            // 免得登录页把内置浏览器拦下来/按 WebView 降级
            settings.userAgentString = settings.userAgentString
                .replace("; wv", "").replace("Version/4.0 ", "")
            // 记住登录：接受 Cookie（含第三方，登录跳转要用），落盘保存
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            if (trustedMicHost != null) {
                // 与内嵌版同一份空白修复：旧缓存外壳一次性清掉
                // （不清 Cookie/登录），JS 定时器确保在跑
                if (!prefs.getBoolean("web_cache_fix_136", false)) {
                    clearCache(true)
                    prefs.edit().putBoolean("web_cache_fix_136", true).apply()
                }
                resumeTimers()
            }
            webViewClient = BrowserClient()
            webChromeClient = BrowserChrome()
            setDownloadListener { url, userAgent, contentDisposition, mime, _ ->
                download(url, userAgent, contentDisposition, mime)
            }
        }
        web = wv
        root.addView(wv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    private inner class BrowserClient : WebViewClient() {
        var blankRetried = false
        var homeReloadAt = 0L

        override fun onRenderProcessGone(
            view: WebView?, detail: RenderProcessGoneDetail?
        ): Boolean {
            // 渲染进程崩了旧 WebView 只剩白屏：销毁重建整个页面，
            // 登录 Cookie 还在，不让应用跟着崩
            runOnUiThread {
                val old = web
                web = null
                runCatching {
                    old?.stopLoading()
                    (old?.parent as? LinearLayout)?.removeView(old)
                    old?.destroy()
                }
                setContentView(buildUi())
                val last = prefs.getString(KEY_LAST_URL, "").orEmpty()
                val restore = last.startsWith("http") &&
                    (trustedMicHost == null || MuseWeb.isMusePage(last))
                web?.loadUrl(if (restore) last else homeUrl)
                toast("网页刚才崩了，已自动重开")
            }
            return true
        }

        override fun shouldOverrideUrlLoading(
            view: WebView?, request: WebResourceRequest?
        ): Boolean {
            val url = request?.url?.toString().orEmpty()
            if (url.startsWith("http://") || url.startsWith("https://")) {
                return false
            }
            // 非主框架/无手势的 intent 跳转一律拦（自动化/脚本偷唤起应用）
            if (request?.isForMainFrame != true ||
                request.hasGesture() != true) return true
            // 电话/邮件/唤起应用等交给系统（净化后）；打不开就明说
            val intent = safeExternalIntent(
                this@BaseBrowserActivity, url)
            val ok = intent != null &&
                runCatching { startActivity(intent) }.isSuccess
            if (!ok) toast("这个链接打不开")
            return true
        }

        override fun onPageStarted(view: WebView?, url: String?,
            favicon: android.graphics.Bitmap?) {
            pageLoading = true
            pageLoadError = null
            if (!url.isNullOrEmpty()) addressBar?.setText(url)
            refreshNav()
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            pageLoading = false
            if (!url.isNullOrEmpty()) {
                addressBar?.setText(url)
                // Muse 网页与对话内嵌共用这份记录：只记 muse.ai
                // 自己的页面，登录中间页记下来会让内嵌页只剩空壳
                if (trustedMicHost == null || MuseWeb.isMusePage(url)) {
                    prefs.edit().putString(KEY_LAST_URL, url).apply()
                }
            }
            // 登录 Cookie 立刻落盘，杀进程/重启也不丢
            CookieManager.getInstance().flush()
            // 通用浏览器记控制台日志，供 browser_console 查报错
            if (automationEnabled) {
                view?.evaluateJavascript(
                    BrowserAutomation.consoleHookJs(), null)
            }
            if (trustedMicHost != null) {
                // 与内嵌版一致：确保在跑并重绘一帧，防消息区空白
                view?.onResume()
                view?.resumeTimers()
                view?.invalidate()
                // 外壳自愈（与内嵌版同一判定）：完成 6 秒正文仍
                // 只有标题/输入框那点字，清缓存重载一次；还这样
                // 就明说，工具栏 ↻/⌂ 在手边，不无限刷
                val v = view
                if (v != null && MuseWeb.isMusePage(url)) {
                    v.postDelayed({
                        if (!v.isAttachedToWindow) return@postDelayed
                        v.evaluateJavascript(
                            "(document.body?document.body.innerText" +
                                ".trim().length:0)") { r ->
                            val len = r?.trim()?.toIntOrNull() ?: -1
                            if (MuseShellLogic.shellOnly(len) &&
                                v.isAttachedToWindow) {
                                if (!blankRetried) {
                                    blankRetried = true
                                    toast("Muse 页消息没出来，" +
                                        "正在自动重载")
                                    v.clearCache(true)
                                    v.reload()
                                } else {
                                    toast("Muse 页消息没加载出来，" +
                                        "点右上 ↻ 或 ⌂")
                                }
                            }
                        }
                    }, 6000)
                }
            }
            refreshNav()
        }

        override fun onReceivedError(view: WebView?,
            request: WebResourceRequest?, error: WebResourceError?) {
            if (request?.isForMainFrame == true) {
                pageLoading = false
                pageLoadError = "网页打不开，检查网络"
                toast("网页打不开，检查网络（Muse 网页要开代理）")
            }
        }

        override fun onReceivedHttpError(view: WebView?,
            request: WebResourceRequest?,
            errorResponse: WebResourceResponse?) {
            // Muse 记下的旧页面失效（404/410 等）：回主页一次，
            // 不停在只剩头像和输入框的空壳页；主页本身报错不循环
            val code = errorResponse?.statusCode ?: 0
            val now = System.currentTimeMillis()
            if (trustedMicHost != null &&
                request?.isForMainFrame == true &&
                (code == 404 || code == 410) &&
                request.url?.toString() != homeUrl &&
                now - homeReloadAt > 30_000) {
                homeReloadAt = now
                prefs.edit().remove(KEY_LAST_URL).apply()
                view?.loadUrl(homeUrl)
                toast("刚才的页面失效了，已回 Muse 主页")
            }
        }

        override fun onReceivedSslError(view: WebView?,
            handler: SslErrorHandler?, error: SslError?) {
            // 证书不对不硬闯，免得登录信息被截
            handler?.cancel()
            toast("证书有问题，已拦下")
        }
    }

    private inner class BrowserChrome : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            progressBar?.apply {
                progress = newProgress
                visibility = if (newProgress in 1..99) View.VISIBLE
                    else View.GONE
            }
        }

        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            fileCallback?.onReceiveValue(null)
            fileCallback = filePathCallback
            val intent = FilePickers.webChooserIntent(
                this@BaseBrowserActivity, fileChooserParams)
            val ok = intent != null &&
                runCatching { fileChooser.launch(intent) }.isSuccess
            if (!ok) {
                fileCallback = null
                filePathCallback?.onReceiveValue(null)
                toast("打不开文件选择")
            }
            return true
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            val req = request ?: return
            val host = req.origin?.host.orEmpty()
            val trusted = trustedMicHost != null &&
                (host == trustedMicHost || host.endsWith(".$trustedMicHost"))
            val wantsMic = req.resources.contains(
                PermissionRequest.RESOURCE_AUDIO_CAPTURE)
            if (!trusted || !wantsMic) {
                req.deny()
                return
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED) {
                // 只给麦克风这一项，摄像头等其它资源不连带放行
                req.grant(arrayOf(
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            } else {
                pendingMicRequest = req
                micPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    /** 地址栏输入：像网址就直达，不像就当搜索词。 */
    private fun openInput(raw: String) {
        val input = raw.trim()
        if (input.isEmpty()) return
        val url = when {
            input.startsWith("http://") || input.startsWith("https://") -> input
            !input.contains(' ') && input.contains('.') -> "https://$input"
            else -> "https://www.bing.com/search?q=" +
                URLEncoder.encode(input, "UTF-8")
        }
        addressBar?.clearFocus()
        hideKeyboard()
        web?.loadUrl(url)
    }

    private fun download(url: String, userAgent: String?,
        contentDisposition: String?, mime: String?) {
        val name = safeDownloadName(
            URLUtil.guessFileName(url, contentDisposition, mime))
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setTitle(name)
            setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(
                Environment.DIRECTORY_DOWNLOADS, name)
            if (!userAgent.isNullOrEmpty()) addRequestHeader("User-Agent", userAgent)
            CookieManager.getInstance().getCookie(url)?.let {
                addRequestHeader("Cookie", it)
            }
        }
        val dm = getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        val ok = dm != null && runCatching { dm.enqueue(request) }.isSuccess
        toast(if (ok) "开始下载到「下载」文件夹" else "下载打不开")
    }

    private fun showMenu() {
        val items = arrayOf("复制当前链接", "用系统浏览器打开", "清除登录与缓存")
        AlertDialog.Builder(this)
            .setTitle(titleText)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val url = web?.url.orEmpty()
                        val cm = getSystemService(
                            Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("链接", url))
                        toast("链接已复制")
                    }
                    1 -> {
                        val url = web?.url.orEmpty()
                        val ok = url.isNotEmpty() && runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        }.isSuccess
                        if (!ok) toast("打不开系统浏览器")
                    }
                    2 -> confirmClear()
                }
            }
            .show()
    }

    /** 只清当前这一个浏览器的登录/缓存，另一个不受影响。 */
    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("清除登录与缓存")
            .setMessage("只清「$titleText」这一个，另一个浏览器不受影响。" +
                "清完要重新登录，确定吗？")
            .setPositiveButton("清除") { _, _ ->
                WebStorage.getInstance().deleteAllData()
                web?.apply {
                    clearCache(true)
                    clearHistory()
                    clearFormData()
                }
                prefs.edit().remove(KEY_LAST_URL).apply()
                // 等 Cookie 真清完再回主页，不读到旧登录态假装清了
                CookieManager.getInstance().removeAllCookies {
                    CookieManager.getInstance().flush()
                    runOnUiThread {
                        web?.loadUrl(homeUrl)
                        toast("已清除，要重新登录了")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshNav() {
        val ink = Color.rgb(36, 52, 71)
        val sub = Color.rgb(170, 188, 208)
        backBtn?.setTextColor(if (web?.canGoBack() == true) ink else sub)
        forwardBtn?.setTextColor(if (web?.canGoForward() == true) ink else sub)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
            as? InputMethodManager
        imm?.hideSoftInputFromWindow(addressBar?.windowToken, 0)
    }

    private fun toast(text: String) =
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web?.canGoBack() == true) web?.goBack()
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onPause() {
        web?.onPause()
        // Muse 只记自己的页面：登录中间页记下来会让内嵌页打开空壳
        web?.url?.let {
            if (trustedMicHost == null || MuseWeb.isMusePage(it)) {
                prefs.edit().putString(KEY_LAST_URL, it).apply()
            }
        }
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        web?.onResume()
    }

    override fun onDestroy() {
        automationDestroyed = true
        automationHandler.removeCallbacks(automationPoll)
        sensitiveValues.clear()
        fileCallback?.onReceiveValue(null)
        fileCallback = null
        pendingMicRequest?.deny()
        pendingMicRequest = null
        web?.apply {
            stopLoading()
            (parent as? LinearLayout)?.removeView(this)
            destroy()
        }
        web = null
        super.onDestroy()
    }

    // ---------- 模型网页自动化宿主（仅通用浏览器） ----------

    /**
     * 轮询命令队列：一条一条做。敏感命令的值还没经 Intent 送到时
     * 先等（最多约 4 秒），送不到明说失败，不拿空值硬填。
     */
    private fun processNextAutomation() {
        if (!automationEnabled || automationBusy || automationDestroyed) return
        val cmd = BrowserAutomation.peekPending(this) ?: return
        if (cmd.sensitive && !sensitiveValues.containsKey(cmd.id) &&
            System.currentTimeMillis() - cmd.createdAt < 4_000) return
        if (!BrowserAutomation.claim(this, cmd)) return
        automationBusy = true
        val finish = { ok: Boolean, text: String,
                       url: String, title: String ->
            // 敏感值不落盘：结果文本里若混入原值先打码，表单数据清掉
            val secret = sensitiveValues[cmd.id]
            val safeText = if (cmd.sensitive && !secret.isNullOrEmpty())
                text.replace(secret, "***") else text
            BrowserAutomation.writeResult(this, cmd.id, ok, safeText,
                url, title)
            BrowserAutomation.finishClaim(this, cmd.id)
            sensitiveValues.remove(cmd.id)
            if (cmd.sensitive) runCatching { web?.clearFormData() }
            automationBusy = false
        }
        if (BrowserAutomation.isCancelled(this, cmd.id)) {
            finish(false, "命令已取消，未执行", web?.url.orEmpty(), "")
            return
        }
        if (web == null) {
            finish(false, "通用浏览器还没准备好，未执行", "", "")
            return
        }
        when (cmd.action) {
            "open" -> {
                pageLoading = true; pageLoadError = null
                web?.loadUrl(cmd.url)
                waitForLoad(30_000) { loaded ->
                    readSnapshot { snap ->
                        val err = pageLoadError
                        when {
                            err != null -> finish(false,
                                "打开失败：$err。" +
                                    BrowserAutomation.formatSnapshot(snap,
                                        "当前页面："),
                                snapUrl(snap), snapTitle(snap))
                            !loaded -> finish(false,
                                BrowserAutomation.formatSnapshot(snap,
                                    "已发出打开，但页面还没加载完，未确认打开成功，" +
                                        "先读当前内容（可再说「读当前网页」）："),
                                snapUrl(snap), snapTitle(snap))
                            else -> finish(true,
                                BrowserAutomation.formatSnapshot(snap,
                                    "已打开网页："),
                                snapUrl(snap), snapTitle(snap))
                        }
                    }
                }
            }
            "back" -> {
                if (web?.canGoBack() != true) {
                    finish(false, "已经是第一页了，退不回去",
                        web?.url.orEmpty(), "")
                } else {
                    val beforeUrl = web?.url.orEmpty()
                    val beforeTitle = web?.title.orEmpty()
                    web?.goBack()
                    waitForLoad(15_000) { loaded ->
                        readSnapshot { snap ->
                            val changed = snapUrl(snap) != beforeUrl ||
                                snapTitle(snap) != beforeTitle
                            finish(loaded && changed,
                                BrowserAutomation.formatSnapshot(snap,
                                    if (loaded && changed) "已返回上一页："
                                    else "已发出返回，但页面没确认变化，" +
                                        "未确认返回成功，当前页面："),
                                snapUrl(snap), snapTitle(snap))
                        }
                    }
                }
            }
            "reload" -> {
                pageLoading = true; pageLoadError = null
                web?.reload()
                waitForLoad(20_000) { loaded ->
                    readSnapshot { snap ->
                        finish(loaded && pageLoadError == null,
                            BrowserAutomation.formatSnapshot(snap,
                                when {
                                    pageLoadError != null ->
                                        "刷新失败：$pageLoadError。当前页面："
                                    !loaded ->
                                        "已发出刷新，但页面还没加载完，" +
                                            "未确认刷新成功，当前页面："
                                    else -> "已刷新网页："
                                }),
                            snapUrl(snap), snapTitle(snap))
                    }
                }
            }
            "wait" -> {
                val target = cmd.targetText
                val deadline = System.currentTimeMillis() + 20_000
                fun check() {
                    readSnapshot { snap ->
                        val text = snap?.optString("text").orEmpty()
                        when {
                            target.isNotBlank() && target in text ->
                                finish(true, BrowserAutomation
                                    .formatSnapshot(snap,
                                        "「" + target + "」已出现："),
                                    snapUrl(snap), snapTitle(snap))
                            System.currentTimeMillis() >= deadline ->
                                finish(false, BrowserAutomation
                                    .formatSnapshot(snap,
                                        "等了20秒「" + target +
                                            "」没出现，当前页面："),
                                    snapUrl(snap), snapTitle(snap))
                            else -> automationHandler.postDelayed(
                                { check() }, 800)
                        }
                    }
                }
                check()
            }
            else -> runJsCommand(cmd, finish)
        }
    }

    /** click/fill/scroll/read：JS 执行后等页面稳下来再复读快照。 */
    private fun runJsCommand(
        cmd: BrowserAutomation.Command,
        finish: (Boolean, String, String, String) -> Unit
    ) {
        val value = if (cmd.sensitive) {
            val v = sensitiveValues[cmd.id]
            if (v == null) {
                finish(false, "敏感内容没送到浏览器，未填写，请重试",
                    web?.url.orEmpty(), "")
                return
            }
            v
        } else cmd.value
        val js = BrowserAutomation.buildJs(cmd, value)
        if (js == null) {
            finish(false, "不认识的网页动作「${cmd.action}」，未执行",
                web?.url.orEmpty(), "")
            return
        }
        // 点击/填写前先拍快照，动作后比对页面到底变没变
        var beforeSnap: JSONObject? = null
        // 读当前网页时页面还在加载就先等一等，免得读到半截
        val start = {
            evalJs(js, 10_000) { result ->
                if (result == null) {
                    finish(false,
                        "页面没回应（可能卡住或正在跳转），未确认执行结果，" +
                            "再说「读当前网页」看现在到哪一步",
                        web?.url.orEmpty(), "")
                } else if (!result.optBoolean("ok")) {
                    val snap = result.optJSONObject("snapshot")
                    finish(false, BrowserAutomation.formatSnapshot(snap,
                        result.optString("error").ifBlank { "网页操作失败" }),
                        snapUrl(snap), snapTitle(snap))
                } else {
                    val headline = when (cmd.action) {
                        "click" -> "已点击「" +
                            result.optString("clicked") + "」。"
                        "fill" -> buildString {
                            append("已填写「")
                            append(result.optString("field"))
                            append("」")
                            if (result.optBoolean("sensitiveDetected"))
                                append("（密码框，内容不回显）")
                            if (result.optBoolean("formatted"))
                                append("，页面把格式改了一下")
                            if (result.optBoolean("submitted"))
                                append("，已发出提交（是否成功看下面页面，" +
                                    "没变化就是没确认成功）")
                            append("。")
                        }
                        "scroll" -> "已滚动到 " + result.optInt("scrollY") +
                            " / " + result.optInt("maxScroll") + "。"
                        "eval", "console" ->
                            result.optString("evalResult")
                                .ifBlank { "执行完成（无返回值）" } + "\n"
                        "hover", "press" ->
                            "已" + result.optString("clicked") + "。"
                        "select" -> "已选择「" +
                            result.optString("field") + "」。"
                        else -> "当前网页："
                    }
                    // 点击/提交可能跳转：等加载稳了复读，旧快照作废；
                    // 复读不到就用动作当下的快照并明说还在加载
                    val settleMs = if (cmd.action == "read") 0L else 900L
                    automationHandler.postDelayed({
                        waitForLoad(15_000) { loaded ->
                            readSnapshot { snap ->
                                val use = snap ?: result
                                    .optJSONObject("snapshot")
                                val note = if (!loaded || snap == null)
                                    "页面还在加载，可再说「读当前网页」确认。"
                                else ""
                                // 点击/提交只证明点了：和动作前快照
                                // 比 URL/标题/正文，没变化就明说
                                // 未确认生效，不让模型转述成成功
                                val before = beforeSnap
                                val changed = before == null || use == null ||
                                    snapUrl(use) != snapUrl(before) ||
                                    snapTitle(use) != snapTitle(before) ||
                                    use.optString("text") !=
                                        before.optString("text")
                                val submitted = cmd.action == "fill" &&
                                    result.optBoolean("submitted")
                                val effectNote = when {
                                    cmd.action !in listOf("click", "fill") -> ""
                                    before == null -> ""
                                    changed -> "页面已变化。"
                                    cmd.action == "fill" && !submitted ->
                                        "页面正文没变化（填写已回读核对，未提交）。"
                                    else -> "页面没变化，未确认生效" +
                                        "（可能被校验/登录拦住，看下面页面）。"
                                }
                                // 点击/提交后页面纹丝不动：动作发出了
                                // 但效果没证据，按未确认生效报失败，
                                // 不让汇总转述成办成了。纯填写已回读
                                // 核对值，不受正文没变化影响。
                                val effectOk = before == null || changed ||
                                    (cmd.action == "fill" && !submitted) ||
                                    cmd.action !in listOf("click", "fill")
                                finish(effectOk, BrowserAutomation
                                    .formatSnapshot(use,
                                        headline + effectNote + note),
                                    snapUrl(use), snapTitle(use))
                            }
                        }
                    }, settleMs)
                }
            }
        }
        when {
            cmd.action == "read" && pageLoading ->
                waitForLoad(10_000) { start() }
            cmd.action in listOf("click", "fill") ->
                readSnapshot { snap -> beforeSnap = snap; start() }
            else -> start()
        }
    }

    private fun snapUrl(snap: JSONObject?): String =
        snap?.optString("url").orEmpty().ifEmpty { web?.url.orEmpty() }

    private fun snapTitle(snap: JSONObject?): String =
        snap?.optString("title").orEmpty()

    private fun readSnapshot(cb: (JSONObject?) -> Unit) {
        evalJs(BrowserAutomation.snapshotJs(), 8_000) { result ->
            cb(result?.optJSONObject("snapshot"))
        }
    }

    /** JS 执行带看门狗：页面卡死/跳转中回调不回来也不无限等。 */
    private fun evalJs(js: String, timeoutMs: Long,
                       cb: (JSONObject?) -> Unit) {
        val wv = web
        if (wv == null) { cb(null); return }
        var done = false
        val watchdog = Runnable {
            if (!done) { done = true; cb(null) }
        }
        automationHandler.postDelayed(watchdog, timeoutMs)
        runCatching {
            wv.evaluateJavascript(js) { raw ->
                if (!done) {
                    done = true
                    automationHandler.removeCallbacks(watchdog)
                    cb(BrowserAutomation.parseJsOutcome(raw))
                }
            }
        }.onFailure {
            if (!done) {
                done = true
                automationHandler.removeCallbacks(watchdog)
                cb(null)
            }
        }
    }

    /**
     * 等页面加载完：onPageFinished 清标记后多等 700ms 让单页应用
     * 把内容渲染出来；超时也回调（loaded=false），由调用方明说，
     * 不无限等。没在加载直接回调。
     */
    private fun waitForLoad(timeoutMs: Long, cb: (Boolean) -> Unit) {
        val deadline = System.currentTimeMillis() + timeoutMs
        fun check() {
            when {
                automationDestroyed -> cb(false)
                !pageLoading -> automationHandler.postDelayed(
                    { cb(true) }, 700)
                System.currentTimeMillis() >= deadline -> cb(false)
                else -> automationHandler.postDelayed({ check() }, 250)
            }
        }
        check()
    }

    companion object {
        private const val KEY_LAST_URL = "last_url"
    }
}
