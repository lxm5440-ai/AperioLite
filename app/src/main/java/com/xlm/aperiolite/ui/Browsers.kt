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
        // 干净全屏：无滚动条/边缘拉伸光晕，像应用内页面不像浏览器。
        // 底色必须不透明（与网页同为白）：透明底在部分 ROM 上动态内容
        // （消息列表）不重绘，只剩头像和输入框、中间一片空白，
        // 发出去的消息也看不见（2026-12-16 真机截图）。
        web.setBackgroundColor(Color.WHITE)
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null)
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
        if (!prefs.getBoolean("web_cache_fix_54", false)) {
            web.clearCache(true)
            prefs.edit().putBoolean("web_cache_fix_54", true).apply()
        }
        // JS 定时器/实时连接别处于暂停态，否则新消息不推、发了不显示
        web.resumeTimers()
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = object : WebViewClient() {
            // 空白自愈只自动重试一次，防坏页面/断网时无限刷新
            var blankRetried = false
            var homeReloadAt = 0L

            override fun onPageStarted(
                view: WebView?, url: String?,
                favicon: android.graphics.Bitmap?
            ) {
                onLoadState(true)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?, request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (url.startsWith("http://") ||
                    url.startsWith("https://")) return false
                val intent = if (url.startsWith("intent://")) {
                    runCatching {
                        Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                    }.getOrNull()
                } else Intent(Intent.ACTION_VIEW, Uri.parse(url))
                if (intent != null &&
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
                // 整页空白自愈（2026-12-16 真机：连对话框都消失、
                // 只剩白屏）：页面报完成 6 秒后正文仍为空，说明
                // 网页脚本没跑起来，清缓存自动重载一次；再空白就
                // 交给宿主显示「重新加载」，不无限刷、不假装在加载
                val v = view ?: return
                if (!blankRetried && isMusePage(url)) {
                    v.postDelayed({
                        if (!v.isAttachedToWindow || blankRetried) {
                            return@postDelayed
                        }
                        v.evaluateJavascript(
                            "(document.body?document.body.innerText" +
                                ".trim().length:0)") { r ->
                            val len = r?.trim()?.toIntOrNull() ?: -1
                            if (len == 0 && v.isAttachedToWindow) {
                                blankRetried = true
                                onNotice("Muse 页空白，正在自动重载")
                                onLoadState(true)
                                v.clearCache(true)
                                v.reload()
                            }
                        }
                    }, 6000)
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
            val name = URLUtil.guessFileName(url, disposition, mime)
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

    private var web: WebView? = null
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
                if (!prefs.getBoolean("web_cache_fix_54", false)) {
                    clearCache(true)
                    prefs.edit().putBoolean("web_cache_fix_54", true).apply()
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
            // 电话/邮件/唤起应用等交给系统；打不开就明说，不装没事
            val intent = if (url.startsWith("intent://")) {
                runCatching { Intent.parseUri(url, Intent.URI_INTENT_SCHEME) }
                    .getOrNull()
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
            }
            if (intent != null) {
                val ok = runCatching { startActivity(intent) }.isSuccess
                if (!ok) toast("这个链接打不开")
            }
            return true
        }

        override fun onPageStarted(view: WebView?, url: String?,
            favicon: android.graphics.Bitmap?) {
            if (!url.isNullOrEmpty()) addressBar?.setText(url)
            refreshNav()
        }

        override fun onPageFinished(view: WebView?, url: String?) {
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
            if (trustedMicHost != null) {
                // 与内嵌版一致：确保在跑并重绘一帧，防消息区空白
                view?.onResume()
                view?.resumeTimers()
                view?.invalidate()
                // 整页空白自愈：完成 6 秒正文仍空，清缓存重载一次
                val v = view
                if (v != null && !blankRetried &&
                    MuseWeb.isMusePage(url)) {
                    v.postDelayed({
                        if (!v.isAttachedToWindow || blankRetried) {
                            return@postDelayed
                        }
                        v.evaluateJavascript(
                            "(document.body?document.body.innerText" +
                                ".trim().length:0)") { r ->
                            if ((r?.trim()?.toIntOrNull() ?: -1) == 0 &&
                                v.isAttachedToWindow) {
                                blankRetried = true
                                toast("Muse 页空白，正在自动重载")
                                v.clearCache(true)
                                v.reload()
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
        val name = URLUtil.guessFileName(url, contentDisposition, mime)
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

    companion object {
        private const val KEY_LAST_URL = "last_url"
    }
}
