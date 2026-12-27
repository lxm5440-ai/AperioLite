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
/**
 * 通用内置浏览器前台壳（:browser_general 进程）：
 * 不再自己创建/销毁 WebView，而是绑定同进程的 [BrowserHostService]，
 * 将后台正在运行的同一个 WebView 实例挂载到前台容器，保持页面 DOM、
 * Cookie、WebStorage 和登录状态完全一致。离开时仅解除绑定并挂回后台容器。
 */
class GeneralBrowserActivity : ComponentActivity(), BrowserHostService.HostUiListener {

    private var hostService: BrowserHostService? = null
    private var serviceBound = false
    private var webContainer: android.widget.FrameLayout? = null
    private var addressBar: EditText? = null
    private var progressBar: ProgressBar? = null
    private var backBtn: TextView? = null
    private var forwardBtn: TextView? = null
    private var takeoverBtn: TextView? = null
    private var needUserBanner: LinearLayout? = null
    private var needUserText: TextView? = null
    private var tabStateVersion by mutableStateOf(0)
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooser = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = fileCallback
        fileCallback = null
        cb?.onReceiveValue(
            WebChromeClient.FileChooserParams.parseResult(
                result.resultCode, result.data
            )
        )
    }

    private val serviceConnection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName?, binder: android.os.IBinder?) {
            val svc = (binder as? BrowserHostService.LocalBinder)?.service() ?: return
            hostService = svc
            mountFromHost(svc)
        }

        override fun onServiceDisconnected(name: android.content.ComponentName?) {
            hostService = null
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DisplayRefresh.applyTo(this)
        runCatching { WebView.setDataDirectorySuffix(BrowserHostService.DATA_SUFFIX) }
            .onFailure { AppLog.swallowed("Browsers.suffix", it) }
        title = "通用浏览器"
        setContentView(buildUi())
        ensureHostStartedAndBound()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        ensureHostStartedAndBound()
    }

    override fun onStart() {
        super.onStart()
        ensureHostStartedAndBound()
    }

    override fun onStop() {
        hostService?.detachToBackground(this)
        super.onStop()
    }

    override fun onDestroy() {
        hostService?.detachToBackground(this)
        if (serviceBound) {
            runCatching { unbindService(serviceConnection) }
                .onFailure { AppLog.swallowed("Browsers.unbind", it) }
            serviceBound = false
        }
        hostService = null
        fileCallback?.onReceiveValue(null)
        fileCallback = null
        super.onDestroy()
    }

    private fun ensureHostStartedAndBound() {
        val svcIntent = Intent(this, BrowserHostService::class.java)
        BrowserAutomation.startHostService(this, svcIntent)
        val existing = BrowserHostService.instance
        if (existing != null) {
            hostService = existing
            mountFromHost(existing)
        }
        if (!serviceBound) {
            serviceBound = runCatching {
                bindService(svcIntent, serviceConnection, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
        }
    }

    private fun mountFromHost(svc: BrowserHostService) {
        val container = webContainer ?: return
        svc.attachTo(container, this)
        val curUrl = svc.getCurrentUrl()
        if (curUrl.isNotEmpty()) addressBar?.setText(curUrl)
        refreshNav()
        refreshTakeoverLabel()
        tabStateVersion++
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

        val strip = ComposeView(this).apply {
            setContent {
                @Suppress("UNUSED_EXPRESSION") tabStateVersion
                val svc = hostService
                if (svc != null) {
                    val tm = svc.getTabManager()
                    BrowserTabStrip(
                        tabs = tm.tabs(),
                        currentId = tm.currentTab()?.id,
                        onSelect = { id ->
                            tm.switchTo(id)?.let {
                                svc.loadUrl(it.tab.url)
                                svc.saveBrowserState()
                                tabStateVersion++
                            }
                        },
                        onClose = { id ->
                            val out = tm.closeTab(id)
                            if (out?.newCurrentId == null) {
                                tm.newTab(BrowserHostService.HOME_URL)
                                svc.loadUrl(BrowserHostService.HOME_URL)
                            } else {
                                tm.currentTab()?.let { svc.loadUrl(it.url) }
                            }
                            svc.saveBrowserState()
                            tabStateVersion++
                        },
                        onNewTab = {
                            tm.newTab(BrowserHostService.HOME_URL)
                            svc.loadUrl(BrowserHostService.HOME_URL)
                            svc.saveBrowserState()
                            tabStateVersion++
                        }
                    )
                }
            }
        }
        root.addView(strip)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val back = navButton("←") { hostService?.goBack() }
        val forward = navButton("→") { hostService?.goForward() }
        backBtn = back; forwardBtn = forward
        bar.addView(back)
        bar.addView(forward)
        bar.addView(navButton("↻") { hostService?.reload() })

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
            setOnFocusChangeListener { _, has -> if (has) selectAll() }
        }
        addressBar = address
        bar.addView(address, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(navButton("⌂") { hostService?.loadUrl(BrowserHostService.HOME_URL) })

        takeoverBtn = navButton(
            if (BrowserAutomation.isManualTakeover(this)) "交回 AP" else "手动接管"
        ) {
            toggleTakeover()
        }.also { bar.addView(it) }

        bar.addView(navButton("⋯") { showMenu() })
        bar.addView(navButton("✕") { finish() })
        root.addView(bar)

        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(255, 244, 229))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
        }
        val bText = TextView(this).apply {
            setTextColor(Color.rgb(180, 83, 9))
            textSize = 12f
        }
        needUserText = bText
        banner.addView(bText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val continueBtn = TextView(this).apply {
            text = "已处理，继续"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.rgb(217, 119, 6))
            }
            setOnClickListener { handoffNow() }
        }
        banner.addView(continueBtn)
        needUserBanner = banner
        root.addView(banner, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        progressBar = progress
        root.addView(progress, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(3)
        ))

        val container = android.widget.FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
        }
        webContainer = container
        root.addView(container, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        return root
    }

    private fun toggleTakeover() {
        val enabled = !BrowserAutomation.isManualTakeover(this)
        if (enabled) {
            if (BrowserAutomation.setManualTakeover(this, true)) {
                refreshTakeoverLabel()
                toast("已暂停自动操作。当前正在执行的单步可能完成，之后不会继续派发。")
            } else toast("接管状态保存失败，请重试")
        } else {
            handoffNow()
        }
    }

    private fun handoffNow() {
        val svc = hostService ?: run {
            toast("后台浏览器连接中，请稍后重试")
            return
        }
        toast("正在读取当前网页并交回 AP…")
        svc.handoffToAp { ok, msg ->
            runOnUiThread {
                refreshTakeoverLabel()
                if (ok) needUserBanner?.visibility = View.GONE
                toast(msg)
            }
        }
    }

    private fun refreshTakeoverLabel() {
        takeoverBtn?.text = if (BrowserAutomation.isManualTakeover(this)) "交回 AP" else "手动接管"
    }

    private fun openInput(raw: String) {
        val input = raw.trim()
        if (input.isEmpty()) return
        val url = when {
            input.startsWith("http://") || input.startsWith("https://") -> input
            !input.contains(' ') && input.contains('.') -> "https://$input"
            else -> "https://www.bing.com/search?q=" + URLEncoder.encode(input, "UTF-8")
        }
        addressBar?.clearFocus()
        hideKeyboard()
        hostService?.loadUrl(url)
    }

    private fun showMenu() {
        val items = arrayOf("浏览历史", "复制当前链接", "用系统浏览器打开", "清除登录与缓存")
        AlertDialog.Builder(this)
            .setTitle("通用浏览器")
            .setItems(items) { _, which ->
                val url = hostService?.getCurrentUrl().orEmpty()
                when (which) {
                    0 -> showHistory()
                    1 -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("链接", url))
                        toast("链接已复制")
                    }
                    2 -> {
                        val ok = url.isNotEmpty() && runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        }.isSuccess
                        if (!ok) toast("打不开系统浏览器")
                    }
                    3 -> {
                        hostService?.clearAllDataAndReload {
                            tabStateVersion++
                            toast("已清除，要重新登录了")
                        }
                    }
                }
            }
            .show()
    }

    private fun showHistory() {
        val svc = hostService ?: return
        val view = ComposeView(this).apply {
            setContent {
                @Suppress("UNUSED_EXPRESSION") tabStateVersion
                BrowserHistoryList(
                    entries = svc.getBrowserHistory().entries(),
                    onOpen = { e ->
                        svc.getTabManager().currentTab()?.let { t ->
                            svc.getTabManager().updatePage(t.id, e.title, e.url)
                        }
                        svc.loadUrl(e.url)
                        svc.saveBrowserState()
                        tabStateVersion++
                    },
                    onClear = {
                        svc.getBrowserHistory().clear()
                        svc.saveBrowserState()
                        tabStateVersion++
                        toast("浏览历史已清除")
                    }
                )
            }
        }
        AlertDialog.Builder(this)
            .setTitle("浏览历史")
            .setView(view)
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun refreshNav() {
        val ink = Color.rgb(36, 52, 71)
        val sub = Color.rgb(170, 188, 208)
        backBtn?.setTextColor(if (hostService?.canGoBack() == true) ink else sub)
        forwardBtn?.setTextColor(if (hostService?.canGoForward() == true) ink else sub)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(addressBar?.windowToken, 0)
    }

    private fun toast(text: String) =
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (hostService?.canGoBack() == true) hostService?.goBack()
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ---------- BrowserHostService.HostUiListener ----------

    override fun onPageStarted(url: String) {
        runOnUiThread {
            if (url.isNotEmpty()) addressBar?.setText(url)
            refreshNav()
        }
    }

    override fun onPageFinished(url: String, title: String) {
        runOnUiThread {
            if (url.isNotEmpty()) addressBar?.setText(url)
            refreshNav()
            tabStateVersion++
        }
    }

    override fun onProgressChanged(progress: Int) {
        runOnUiThread {
            progressBar?.apply {
                this.progress = progress
                visibility = if (progress in 1..99) View.VISIBLE else View.GONE
            }
        }
    }

    override fun onStateChanged(state: BrowserAutomation.TaskState) {
        runOnUiThread {
            refreshTakeoverLabel()
            if (state.needUser) {
                needUserText?.text = state.needUserReason.ifBlank { "需要你处理登录或验证码" }
                needUserBanner?.visibility = View.VISIBLE
            } else {
                needUserBanner?.visibility = View.GONE
            }
        }
    }

    override fun onDownloadRequested(url: String, userAgent: String?, contentDisposition: String?, mime: String?) {
        val name = safeDownloadName(URLUtil.guessFileName(url, contentDisposition, mime))
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setTitle(name)
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            if (!userAgent.isNullOrEmpty()) addRequestHeader("User-Agent", userAgent)
            CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
        }
        val dm = getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        val ok = dm != null && runCatching { dm.enqueue(request) }.isSuccess
        toast(if (ok) "开始下载到「下载」文件夹" else "下载打不开")
    }

    override fun onShowFileChooser(
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: WebChromeClient.FileChooserParams?
    ): Boolean {
        fileCallback?.onReceiveValue(null)
        fileCallback = filePathCallback
        val intent = FilePickers.webChooserIntent(this, fileChooserParams)
        val ok = intent != null && runCatching { fileChooser.launch(intent) }.isSuccess
        if (!ok) {
            fileCallback = null
            filePathCallback?.onReceiveValue(null)
            toast("打不开文件选择")
        }
        return true
    }

    override fun onNotice(message: String) {
        runOnUiThread { toast(message) }
    }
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
        intent.removeFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        )
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        return intent
    }
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in setOf("tel", "sms", "smsto", "mailto", "geo", "market"))
        return null
    return Intent(Intent.ACTION_VIEW, uri)
}

/** 下载文件名只留末段：Content-Disposition 里塞 ../ 不许穿越下载目录。 */
internal fun safeDownloadName(name: String): String =
    name.substringAfterLast('/').substringAfterLast('\\')
        .filter { it.code >= 32 }.trim()
        .ifEmpty { "download" }.take(120)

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
