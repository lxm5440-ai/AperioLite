package com.xlm.aperiolite.ui

import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.SafeWebView

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import java.io.ByteArrayOutputStream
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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.ComposeView
import com.xlm.aperiolite.browser.BrowserHistory
import com.xlm.aperiolite.browser.BrowserStateCodec
import com.xlm.aperiolite.browser.BrowserTab
import com.xlm.aperiolite.browser.TabManager
import com.xlm.aperiolite.browser.HistoryEntry
import com.xlm.aperiolite.browser.tabDisplayTitle
import com.xlm.aperiolite.core.BrowserAutomation
import com.xlm.aperiolite.core.BrowserSecretProvider
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 通用内置浏览器：独立进程 + 自己的 WebView 数据目录，登录不串。
 * Muse 网页内嵌已去掉（改走直控），这里不再有 Muse 专用浏览器。
 * 登录 Cookie 落盘保存，关掉重开还在；重开回到上次停留的页面。
 */
class GeneralBrowserActivity : BaseBrowserActivity() {
    override val dataSuffix = "general"
    override val prefsName = "browser_general"
    override val homeUrl = "https://www.bing.com/"
    override val titleText = "通用浏览器"
    // 模型网页自动化只走通用浏览器（自己的登录态）
    override val automationEnabled = true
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

abstract class BaseBrowserActivity : ComponentActivity() {
    protected abstract val dataSuffix: String
    protected abstract val prefsName: String
    protected abstract val homeUrl: String
    protected abstract val titleText: String
    /** 模型网页自动化宿主开关：通用浏览器开。 */
    protected open val automationEnabled: Boolean = false

    private var web: WebView? = null
    private var browserHostLease: BrowserAutomation.HostLease? = null
    private var backgroundWebPaused = false
    // 自动化状态：页面加载标记（等加载完再读）、忙标记（一条一条做）、
    // 敏感值只存内存（命令文件里没有），用完/超时即删，不落盘不回显
    private var pageLoading = false
    private var lastPreviewCaptureMs = 0L

    private fun captureAndSavePreview(target: WebView?, force: Boolean = false) {
        if (!automationEnabled || target == null) return
        val now = System.currentTimeMillis()
        if (!force && now - lastPreviewCaptureMs < 800L) return
        val w = target.width
        val h = target.height
        if (w <= 0 || h <= 0) return
        lastPreviewCaptureMs = now
        val url = target.url.orEmpty()
        val title = target.title.orEmpty()
        val maxW = 540
        val scale = if (w > maxW) maxW.toFloat() / w.toFloat() else 1f
        val tw = (w * scale).toInt().coerceAtLeast(1)
        val th = (h * scale).toInt().coerceIn(1, 900)
        val bmp = runCatching {
            val b = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            c.drawColor(Color.WHITE)
            c.scale(scale, scale)
            target.draw(c)
            b
        }.getOrNull() ?: return
        val appCtx = applicationContext
        AppExecutors.launch {
            try {
                val out = ByteArrayOutputStream()
                if (bmp.compress(Bitmap.CompressFormat.JPEG, 78, out)) {
                    BrowserAutomation.savePreview(appCtx, out.toByteArray(), url, title)
                }
            } catch (e: Throwable) {
                AppLog.swallowed("Browsers.preview", e)
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }
    private var pageLoadError: String? = null
    private var automationBusy = false
    private var automationDestroyed = false
    private val sensitiveValues = mutableMapOf<String, String>()
    private val automationHandler = Handler(Looper.getMainLooper())
    // 自动化轮询自适应退避（2026-12-24 性能攒批）：命令
    // 正常经 Intent 拉起浏览器送达，onNewIntent/onResume
    // 立刻查队列，轮询只是兜底。以前每 500ms 在主线程
    // listFiles 扫命令目录，浏览器开着就一直扫。现在有
    // 待办/等敏感值时保持 500ms，空闲逐次退避到 4 秒
    // （命令超时 25 秒起，兜底延迟不影响执行），切后台
    // 直接停轮询，回前台立刻查一次再恢复。
    private var automationIdleStreak = 0
    private val automationPoll = object : Runnable {
        override fun run() {
            if (automationDestroyed) return
            // 手动接管期间完全停止轮询，避免每 500ms 空扫队列。
            // 用户点击“交回 AP”时 startAutomationPoll() 会重新启动。
            if (BrowserAutomation.isManualTakeover(this@BaseBrowserActivity))
                return
            val waiting = if (!automationBusy)
                processNextAutomation() else true
            automationIdleStreak = if (waiting) 0
                else automationIdleStreak + 1
            val delayMs = when {
                waiting -> 500L
                automationIdleStreak >= 3 -> 4_000L
                automationIdleStreak == 2 -> 2_000L
                else -> 1_000L
            }
            automationHandler.postDelayed(this, delayMs)
        }
    }

    /** 恢复轮询：先立刻查一次队列，再按退避节奏轮询。 */
    private fun startAutomationPoll() {
        if (!automationEnabled || automationDestroyed) return
        automationHandler.removeCallbacks(automationPoll)
        automationIdleStreak = 0
        // Activity 重建/回前台不能绕过持久化的手动接管状态。
        if (BrowserAutomation.isManualTakeover(this)) return
        automationHandler.post(automationPoll)
    }
    // 多标签/历史（单 WebView 切标签重载，逻辑在 TabManager；
    // 状态存现有 prefs，重启恢复标签与历史）
    private var tabManager = TabManager()
    private var browserHistory = BrowserHistory()
    private var tabStateVersion by mutableStateOf(0)
    private fun saveBrowserState() {
        prefs.edit().putString(KEY_BROWSER_STATE,
            BrowserStateCodec.encode(tabManager, browserHistory))
            .apply()
        tabStateVersion++
    }
    private fun loadTabUrl(url: String) {
        web?.loadUrl(if (url.startsWith("http")) url else homeUrl)
    }
    private var addressBar: EditText? = null
    private var progressBar: ProgressBar? = null
    private var backBtn: TextView? = null
    private var forwardBtn: TextView? = null
    private var takeoverBtn: TextView? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null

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
        DisplayRefresh.applyTo(this)
        // 必须在本进程创建任何 WebView 之前设数据目录后缀，
        // 两个浏览器进程各用各的目录，登录状态才真正分开
        runCatching { WebView.setDataDirectorySuffix(dataSuffix) }.onFailure { AppLog.swallowed("Browsers", it) }
        if (automationEnabled) browserHostLease = BrowserAutomation.acquireHostLease(this)
        title = titleText
        val decoded = BrowserStateCodec.decode(
            prefs.getString(KEY_BROWSER_STATE, null))
        tabManager = decoded.first
        browserHistory = decoded.second
        if (tabManager.tabs().isEmpty())
            tabManager.newTab(homeUrl)
        setContentView(buildUi())
        // 回到上次停留的页面；没记录（第一次）打开主页
        val cur = tabManager.currentTab()?.url.orEmpty()
        val last = prefs.getString(KEY_LAST_URL, "").orEmpty()
        web?.loadUrl(when {
            cur.startsWith("http") -> cur
            last.startsWith("http") -> last
            else -> homeUrl
        })
        if (automationEnabled) {
            captureAutomationIntent(intent)
            BrowserAutomation.cleanup(this)
            startAutomationPoll()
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
        // 兼容旧版 Intent，但新版敏感值只经 BrowserSecretProvider 内存 IPC 交付。
        intent.removeExtra(BrowserAutomation.EXTRA_SENSITIVE_VALUE)
        intent.removeExtra(BrowserAutomation.EXTRA_CMD_ID)
        val pending = BrowserAutomation.peekPending(this)
        if (pending == null || pending.id != id || !pending.sensitive) return
        BrowserSecretProvider.take(this, id)?.let { value ->
            if (sensitiveValues.size > 8) sensitiveValues.clear()
            sensitiveValues[id] = value
        }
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
        if (automationEnabled) {
            takeoverBtn = navButton(
                if (BrowserAutomation.isManualTakeover(this)) "交回 AP" else "手动接管"
            ) {
                val enabled = !BrowserAutomation.isManualTakeover(this)
                if (enabled) {
                    if (BrowserAutomation.setManualTakeover(this, true)) {
                        takeoverBtn?.text = "交回 AP"
                        toast("已暂停自动操作。当前正在执行的单步可能完成，之后不会继续派发。")
                    } else toast("接管状态保存失败，请重试")
                } else {
                    // 先保持接管闸门关闭状态，读取并保存快照成功后才解除闸门。
                    // 这样新命令不会抢在快照落盘前进入 WebView。
                    toast("正在读取当前网页并交回 AP…")
                    readSnapshot { snap ->
                        val snapshotText = if (snap != null) {
                            BrowserAutomation.formatSnapshot(
                                snap, "用户手动接管后当前网页快照（请据此重新规划）：")
                        } else {
                            "用户已交回浏览器，但本次未能读取页面正文。" +
                                "当前网址：" + web?.url.orEmpty() +
                                "；标题：" + web?.title.orEmpty() +
                                "。请重新读取页面后再操作。"
                        }
                        val stored = BrowserAutomation.saveHandoffSnapshot(
                            this, snapshotText)
                        if (stored && BrowserAutomation.setManualTakeover(this, false)) {
                            takeoverBtn?.text = "手动接管"
                            toast("已交回 AP，当前网页状态已同步。")
                            startAutomationPoll()
                        } else {
                            toast("页面快照或交回状态保存失败，自动操作仍保持暂停，请重试。")
                        }
                    }
                }
            }.also { bar.addView(it) }
        }
        bar.addView(navButton("⋯") { showMenu() })
        bar.addView(navButton("✕") { finish() })
        val strip = ComposeView(this).apply {
            setContent {
                @Suppress("UNUSED_EXPRESSION") tabStateVersion
                BrowserTabStrip(
                    tabs = tabManager.tabs(),
                    currentId = tabManager.currentTab()?.id,
                    onSelect = { id ->
                        tabManager.switchTo(id)?.let {
                            loadTabUrl(it.tab.url)
                            saveBrowserState()
                        }
                    },
                    onClose = { id ->
                        val out = tabManager.closeTab(id)
                        if (out?.newCurrentId == null) {
                            tabManager.newTab(homeUrl)
                            loadTabUrl(homeUrl)
                        } else {
                            tabManager.currentTab()?.let {
                                loadTabUrl(it.url) }
                        }
                        saveBrowserState()
                    },
                    onNewTab = {
                        tabManager.newTab(homeUrl)
                        loadTabUrl(homeUrl)
                        saveBrowserState()
                    })
            }
        }
        root.addView(strip)
        root.addView(bar)

        val progress = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        progressBar = progress
        root.addView(progress, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(3)))

        // 安全基线统一走 SafeWebView 浏览器档（JS/DOM 存储
        // 开、文件与 content 访问关、混合内容兼容、表单
        // 不存）；下面只留本浏览器自己的显示与登录设置
        val wv = SafeWebView.create(
            this, SafeWebView.Profile.BROWSER).apply {
            // WebSQL 数据库：老站点登录态有用，通用浏览器
            // 原先就开着，保留；内嵌网页档不跟着放宽
            @Suppress("DEPRECATION")
            settings.databaseEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.textZoom = 100
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.mediaPlaybackRequiresUserGesture = false
            // 去掉 WebView 标识（; wv 和 Version/4.0 都是），
            // 免得登录页把内置浏览器拦下来/按 WebView 降级
            settings.userAgentString = settings.userAgentString
                .replace("; wv", "").replace("Version/4.0 ", "")
            // 记住登录：接受 Cookie（含第三方，登录跳转要用），落盘保存
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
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
                }.onFailure { AppLog.swallowed("Browsers", it) }
                setContentView(buildUi())
                val last = prefs.getString(KEY_LAST_URL, "").orEmpty()
                val restore = last.startsWith("http")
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
                prefs.edit().putString(KEY_LAST_URL, url).apply()
                tabManager.currentTab()?.let { t ->
                    tabManager.updatePage(t.id,
                        view?.title.orEmpty(), url)
                }
                browserHistory.record(url, view?.title.orEmpty())
                saveBrowserState()
            }
            // 登录 Cookie 立刻落盘，杀进程/重启也不丢
            CookieManager.getInstance().flush()
            // 通用浏览器记控制台日志，供 browser_console 查报错
            if (automationEnabled) {
                view?.evaluateJavascript(
                    BrowserAutomation.consoleHookJs(), null)
                automationHandler.postDelayed({
                    if (!automationDestroyed) captureAndSavePreview(view)
                }, 350L)
            }
            refreshNav()
        }

        override fun onReceivedError(view: WebView?,
            request: WebResourceRequest?, error: WebResourceError?) {
            if (request?.isForMainFrame == true) {
                pageLoading = false
                pageLoadError = "网页打不开，检查网络"
                toast("网页打不开，检查网络")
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
            // 通用浏览器不给任何站点麦克风/摄像头（与去掉 Muse
            // 专用浏览器前一致：只有 Muse 域名曾放行麦克风）
            request?.deny()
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
        val items = arrayOf("浏览历史", "复制当前链接",
            "用系统浏览器打开", "清除登录与缓存")
        AlertDialog.Builder(this)
            .setTitle(titleText)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showHistory()
                    1 -> {
                        val url = web?.url.orEmpty()
                        val cm = getSystemService(
                            Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("链接", url))
                        toast("链接已复制")
                    }
                    2 -> {
                        val url = web?.url.orEmpty()
                        val ok = url.isNotEmpty() && runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        }.isSuccess
                        if (!ok) toast("打不开系统浏览器")
                    }
                    3 -> confirmClear()
                }
            }
            .show()
    }

    /** 浏览历史：点条目在当前标签打开，可清除。 */
    private fun showHistory() {
        val view = ComposeView(this).apply {
            setContent {
                @Suppress("UNUSED_EXPRESSION") tabStateVersion
                BrowserHistoryList(
                    entries = browserHistory.entries(),
                    onOpen = { e ->
                        tabManager.currentTab()?.let { t ->
                            tabManager.updatePage(t.id,
                                e.title, e.url)
                        }
                        loadTabUrl(e.url)
                        saveBrowserState()
                    },
                    onClear = {
                        browserHistory.clear()
                        saveBrowserState()
                        toast("浏览历史已清除")
                    })
            }
        }
        AlertDialog.Builder(this)
            .setTitle("浏览历史")
            .setView(view)
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 清通用浏览器的登录/缓存（点清除直达，不二次确认）。 */
    private fun confirmClear() {
        run {
                WebStorage.getInstance().deleteAllData()
                web?.apply {
                    clearCache(true)
                    clearHistory()
                    clearFormData()
                }
                browserHistory.clear()
                prefs.edit().remove(KEY_LAST_URL).apply()
                saveBrowserState()
                // 等 Cookie 真清完再回主页，不读到旧登录态假装清了
                CookieManager.getInstance().removeAllCookies {
                    CookieManager.getInstance().flush()
                    runOnUiThread {
                        web?.loadUrl(homeUrl)
                        toast("已清除，要重新登录了")
                    }
                }
        }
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

    // Activity 被聊天页/其他应用盖住时，只要自动化队列还有工作，
    // 暂不调用 WebView.onPause()：它会暂停网页 JS 定时器/加载；
    // 同时后台继续消费已入队命令并更新卡片预览。空闲时仍按系统
    // 生命周期暂停，避免无任务时长期占用资源。
    private val backgroundAutomationPreview = object : Runnable {
        override fun run() {
            if (automationDestroyed) return
            if (BrowserAutomation.isManualTakeover(this@BaseBrowserActivity)) {
                BrowserAutomationKeepAliveService.stop(this@BaseBrowserActivity)
                if (!backgroundWebPaused) web?.onPause()
                backgroundWebPaused = true
                return
            }
            val hasWork = automationBusy ||
                BrowserAutomation.peekPending(this@BaseBrowserActivity) != null
            if (hasWork) {
                BrowserAutomationKeepAliveService.start(this@BaseBrowserActivity)
                if (backgroundWebPaused) web?.onResume()
                backgroundWebPaused = false
                if (!automationBusy) processNextAutomation()
                captureAndSavePreview(web, force = true)
                automationHandler.postDelayed(this, 1_200L)
            } else {
                BrowserAutomationKeepAliveService.stop(this@BaseBrowserActivity)
                if (!backgroundWebPaused) web?.onPause()
                backgroundWebPaused = true
                // Activity 仍在任务栈中时持续低频守候；普通命令入队不必拉前台。
                automationHandler.postDelayed(this, 1_000L)
            }
        }
    }

    override fun onPause() {
        val watchInBackground = automationEnabled &&
            !BrowserAutomation.isManualTakeover(this)
        if (watchInBackground) {
            // Activity 仍存活时在后台守候新命令；有任务才恢复 WebView 并启动前台服务。
            automationHandler.removeCallbacks(automationPoll)
            automationHandler.removeCallbacks(backgroundAutomationPreview)
            backgroundWebPaused = false
            automationHandler.post(backgroundAutomationPreview)
        } else {
            automationHandler.removeCallbacks(automationPoll)
            automationHandler.removeCallbacks(backgroundAutomationPreview)
            web?.onPause()
            backgroundWebPaused = true
        }
        captureAndSavePreview(web, force = true)
        web?.url?.let {
            prefs.edit().putString(KEY_LAST_URL, it).apply()
        }
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        automationHandler.removeCallbacks(backgroundAutomationPreview)
        BrowserAutomationKeepAliveService.stop(this)
        backgroundWebPaused = false
        web?.onResume()
        startAutomationPoll()
    }

    override fun onDestroy() {
        automationDestroyed = true
        automationHandler.removeCallbacks(backgroundAutomationPreview)
        automationHandler.removeCallbacks(automationPoll)
        BrowserAutomationKeepAliveService.stop(this)
        browserHostLease?.close()
        browserHostLease = null
        sensitiveValues.clear()
        fileCallback?.onReceiveValue(null)
        fileCallback = null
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
     * 返回 true = 有待办（在等敏感值/已认领执行），轮询
     * 保持 500ms；false = 队列空，轮询可退避降频。
     */
    private fun processNextAutomation(): Boolean {
        if (!automationEnabled || automationDestroyed) return false
        if (automationBusy) return true
        // 手动接管优先于队列认领：用户操作期间不向 WebView 派发新命令。
        if (BrowserAutomation.isManualTakeover(this)) return true
        val cmd = BrowserAutomation.peekPending(this) ?: return false
        if (cmd.sensitive && !sensitiveValues.containsKey(cmd.id)) {
            BrowserSecretProvider.take(this, cmd.id)?.let {
                sensitiveValues[cmd.id] = it
            }
        }
        if (cmd.sensitive && !sensitiveValues.containsKey(cmd.id)) {
            if (System.currentTimeMillis() - cmd.createdAt < 4_000) return true
            // Fail closed: never execute a sensitive fill with an empty value.
            if (BrowserAutomation.claim(this, cmd)) {
                BrowserAutomation.writeResult(this, cmd.id, false,
                    "敏感值未能从浏览器进程内存安全通道取回，已取消填写")
                BrowserAutomation.finishClaim(this, cmd.id)
                BrowserSecretProvider.clear(this, cmd.id)
            }
            return true
        }
        if (!BrowserAutomation.claim(this, cmd)) return true
        automationBusy = true
        val finish = { ok: Boolean, text: String,
                       url: String, title: String ->
            // 敏感值不落盘：结果文本里若混入原值先打码，表单数据清掉
            val secret = sensitiveValues[cmd.id]
            val safeText = if (cmd.sensitive && !secret.isNullOrEmpty())
                text.replace(secret, "***") else text
            val humanGate = listOf("验证码", "人机验证", "安全验证", "登录后", "请登录", "扫码登录", "身份验证", "访问受限", "captcha", "verify you are human", "sign in to continue")
                .any { safeText.contains(it, ignoreCase = true) }
            if (humanGate) BrowserAutomation.setNeedUser(this,
                "网页要求登录或验证")
            else if (cmd.action == "read" && ok)
                BrowserAutomation.clearNeedUser(this)
            BrowserAutomation.writeResult(this, cmd.id, ok, safeText,
                url, title)
            BrowserAutomation.finishClaim(this, cmd.id)
            sensitiveValues.remove(cmd.id)
            if (cmd.sensitive) BrowserSecretProvider.clear(this, cmd.id)
            if (cmd.sensitive) runCatching { web?.clearFormData() }.onFailure { AppLog.swallowed("Browsers", it) }
            automationBusy = false
            // 队列里可能已排着下一条：立刻接上，不等轮询
            // 退避周期；post 出去免同步连环认领递归
            if (!automationDestroyed &&
                !BrowserAutomation.isManualTakeover(this)) automationHandler.post {
                if (!automationBusy && !automationDestroyed &&
                    !BrowserAutomation.isManualTakeover(this))
                    processNextAutomation()
            }
        }
        if (BrowserAutomation.isCancelled(this, cmd.id)) {
            finish(false, "命令已取消，未执行", web?.url.orEmpty(), "")
            return true
        }
        if (web == null) {
            finish(false, "通用浏览器还没准备好，未执行", "", "")
            return true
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
        return true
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
        private const val KEY_BROWSER_STATE = "browser_state"
    }
}

// ---------- 多标签/历史 Compose 组件（逻辑在 browser/TabManager.kt） ----------

/**
 * 标签条 + 历史列表：已接进 BaseBrowserActivity（buildUi 顶部
 * 标签条、菜单「浏览历史」、「清除登录与缓存」一并清历史，
 * 状态存 prefs 的 browser_state）。宿主是单 WebView：切标签
 * 在同一个 WebView 里按网址重载，模型见 browser/TabManager.kt
 * 头注；真做每标签一个 WebView 的池要连自动化/下载/文件选择/
 * 崩溃重建一起改并真机验，不在本批。组件本身无状态
 * （历史搜索词除外），截图测试可直接渲染。
 */

/** 标签条：横向可滑，标题截断，当前标签高亮，每标签可关，
 *  末尾「＋」新建。只剩一个标签时也显示关闭钮，关掉最后一个
 *  后怎么办（关浏览器/开主页）由宿主决定。 */
@Composable
fun BrowserTabStrip(
    tabs: List<BrowserTab>,
    currentId: Long?,
    onSelect: (Long) -> Unit,
    onClose: (Long) -> Unit,
    onNewTab: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ink = ComposeColor(0xFF111827)
    val sub = ComposeColor(0xFF6E8298)
    val accent = ComposeColor(0xFF2F7FD6)
    Row(
        modifier.fillMaxWidth()
            .background(ComposeColor(0xFFEEF6FF))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        for (tab in tabs) {
            val selected = tab.id == currentId
            Row(
                Modifier.clip(RoundedCornerShape(14.dp))
                    .background(
                        if (selected) ComposeColor.White
                        else ComposeColor(0xFFDCECFB))
                    .border(
                        1.dp,
                        if (selected) accent
                        else ComposeColor(0xFFBEDCF8),
                        RoundedCornerShape(14.dp))
                    .clickable { onSelect(tab.id) }
                    .padding(start = 10.dp, end = 4.dp,
                        top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    tabDisplayTitle(tab),
                    fontSize = 13.sp,
                    color = if (selected) ink else sub,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 110.dp))
                Box(
                    Modifier.size(22.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .clickable { onClose(tab.id) },
                    contentAlignment = Alignment.Center
                ) {
                    Text("✕", fontSize = 11.sp, color = sub)
                }
            }
        }
        Box(
            Modifier.size(30.dp)
                .clip(RoundedCornerShape(15.dp))
                .background(ComposeColor.White)
                .border(1.dp, ComposeColor(0xFFBEDCF8),
                    RoundedCornerShape(15.dp))
                .clickable { onNewTab() },
            contentAlignment = Alignment.Center
        ) {
            Text("＋", fontSize = 16.sp, color = accent)
        }
    }
}

/** 历史列表：顶部搜索框（按标题/网址过滤，规则与
 *  BrowserHistory.search 一致），条目最新在前由宿主传入顺序
 *  保证；点条目回调 onOpen，底部「清除历史」回调 onClear
 *  （确认弹窗由宿主负责，组件不自作主张删）。 */
@Composable
fun BrowserHistoryList(
    entries: List<HistoryEntry>,
    onOpen: (HistoryEntry) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ink = ComposeColor(0xFF111827)
    val sub = ComposeColor(0xFF6E8298)
    val accent = ComposeColor(0xFF2F7FD6)
    var query by remember { mutableStateOf("") }
    val shown = remember(entries, query) {
        val q = query.trim()
        if (q.isEmpty()) entries else entries.filter {
            it.title.contains(q, ignoreCase = true) ||
                it.url.contains(q, ignoreCase = true)
        }
    }
    val timeFormat = remember {
        SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
    }
    Column(modifier.fillMaxWidth().padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("浏览历史", fontSize = 17.sp, color = ink,
                modifier = Modifier.weight(1f))
            if (entries.isNotEmpty()) {
                Text("清除历史", fontSize = 14.sp, color = accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onClear() }
                        .padding(horizontal = 8.dp, vertical = 4.dp))
            }
        }
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("搜标题或网址", fontSize = 14.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        if (shown.isEmpty()) {
            Text(
                if (entries.isEmpty()) "还没有浏览记录"
                else "没搜到，换个词试试",
                fontSize = 14.sp, color = sub,
                modifier = Modifier.padding(vertical = 18.dp))
        } else {
            Column(
                Modifier.heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                for (entry in shown) {
                    Column(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onOpen(entry) }
                            .padding(horizontal = 8.dp, vertical = 7.dp)
                    ) {
                        Text(entry.displayTitle, fontSize = 15.sp,
                            color = ink, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        Row {
                            Text(entry.url, fontSize = 12.sp,
                                color = sub, maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                timeFormat.format(Date(entry.visitedAt)),
                                fontSize = 12.sp, color = sub)
                        }
                    }
                }
            }
        }
    }
}
