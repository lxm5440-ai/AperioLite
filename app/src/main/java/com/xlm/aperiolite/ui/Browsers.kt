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
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.net.URLEncoder

/**
 * 两个互相独立的内置浏览器（2026-12-16 用户要求：通用一个、Muse 一个）。
 *
 * 独立靠的是两个进程 + WebView 数据目录后缀：各自的登录 Cookie、网页存储、
 * 缓存、历史互不相通，通用浏览器里登的账号不会串到 Muse 浏览器，反之亦然。
 * 登录状态落盘保存（CookieManager.flush），关掉重开还在，不用每次重登；
 * 重开还会回到上次停留的页面。想清掉时菜单里「清除登录与缓存」只清当前这一个。
 */
class GeneralBrowserActivity : BaseBrowserActivity() {
    override val dataSuffix = "general"
    override val prefsName = "browser_general"
    override val homeUrl = "https://www.bing.com/"
    override val titleText = "通用浏览器"
    override val trustedMicHost: String? = null
}

class MuseBrowserActivity : BaseBrowserActivity() {
    override val dataSuffix = "muse"
    override val prefsName = "browser_muse"
    override val homeUrl = "https://muse.ai"
    override val titleText = "Muse 网页"
    // Muse 网页语音要用麦克风：只给 muse.ai 域名放行，其他站点一律拒绝
    override val trustedMicHost = "muse.ai"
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
        // 回到上次停留的页面；没记录（第一次）打开主页
        val last = prefs.getString(KEY_LAST_URL, "").orEmpty()
        web?.loadUrl(if (last.startsWith("http")) last else homeUrl)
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
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode =
                WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.saveFormData = false
            // 去掉 WebView 标识，免得登录页把内置浏览器拦下来
            settings.userAgentString =
                settings.userAgentString.replace("; wv", "")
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
                prefs.edit().putString(KEY_LAST_URL, url).apply()
            }
            // 登录 Cookie 立刻落盘，杀进程/重启也不丢
            CookieManager.getInstance().flush()
            refreshNav()
        }

        override fun onReceivedError(view: WebView?,
            request: WebResourceRequest?, error: WebResourceError?) {
            if (request?.isForMainFrame == true) {
                toast("网页打不开，检查网络（Muse 网页要开代理）")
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
            val intent = fileChooserParams?.createIntent()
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
                requestPermissions(
                    arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int,
        permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_MIC) return
        val req = pendingMicRequest
        pendingMicRequest = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            req?.grant(arrayOf(
                PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        } else {
            req?.deny()
            toast("没给麦克风权限，网页语音用不了")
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
        web?.url?.let { prefs.edit().putString(KEY_LAST_URL, it).apply() }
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
        private const val REQ_MIC = 7101
    }
}
