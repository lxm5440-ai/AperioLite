package com.xlm.aperiolite.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.Uri
import android.net.http.SslError
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.util.AtomicFile
import android.widget.FrameLayout
import androidx.core.app.NotificationCompat
import com.xlm.aperiolite.browser.BrowserHistory
import com.xlm.aperiolite.browser.BrowserStateCodec
import com.xlm.aperiolite.browser.TabManager
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.BrowserAutomation
import com.xlm.aperiolite.core.SafeWebView
import com.xlm.aperiolite.core.ServiceGuard
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.io.File

/**
 * 独立后台 WebView 宿主服务（运行在 :browser_general 进程）。
 *
 * 核心职责：
 * 1. 独占持有唯一的长期运行 WebView、Cookie、WebStorage、TabManager、BrowserHistory 和自动化队列。
 * 2. 利用 App 已有的 SYSTEM_ALERT_WINDOW 权限，在后台通过不可见悬浮窗容器承载 WebView，
 *    使其不依赖聊天页面或浏览器 Activity 的生命周期。
 * 3. 前台 GeneralBrowserActivity 通过 bindService 连接本宿主，直接挂载同一个 WebView 实例；
 *    离开浏览器时只解除 UI 绑定并挂回后台容器，绝不销毁 WebView 或重新加载 URL。
 * 4. 实时发布任务状态（TaskState）和节流压缩后的网页截图，并通过广播通知聊天卡片立即刷新。
 * 5. 自动检测登录/验证码/短信验证/拦截场景：暂停任务、保存状态、标记 NEED_USER 并更新卡片，
 *    绝不强制跳转全屏浏览器。
 */
class BrowserHostService : Service() {

    interface HostUiListener {
        fun onPageStarted(url: String)
        fun onPageFinished(url: String, title: String)
        fun onProgressChanged(progress: Int)
        fun onStateChanged(state: BrowserAutomation.TaskState)
        fun onDownloadRequested(url: String, userAgent: String?, contentDisposition: String?, mime: String?)
        fun onShowFileChooser(
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: WebChromeClient.FileChooserParams?
        ): Boolean
        fun onNotice(message: String)
    }

    inner class LocalBinder : Binder() {
        fun service(): BrowserHostService = this@BrowserHostService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs get() = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

    private var windowManager: WindowManager? = null
    private var overlayContainer: FrameLayout? = null
    private var overlayAdded = false
    private var web: WebView? = null
    private var uiListener: HostUiListener? = null
    private var attachedContainer: ViewGroup? = null
    private var isAttachedToActivity = false

    private var tabManager = TabManager()
    private var browserHistory = BrowserHistory()

    private var pageLoading = false
    private var pageLoadError: String? = null
    private var automationBusy = false
    private var serviceDestroyed = false
    private var automationIdleStreak = 0
    private var lastPreviewCaptureMs = 0L
    private var previewInFlight = false
    private val sensitiveValues = mutableMapOf<String, String>()

    private val automationPoll = object : Runnable {
        override fun run() {
            if (serviceDestroyed) return
            if (BrowserAutomation.isManualTakeover(this@BrowserHostService)) {
                return
            }
            val waiting = if (!automationBusy) processNextAutomation() else true
            automationIdleStreak = if (waiting) 0 else automationIdleStreak + 1
            val delayMs = when {
                waiting -> 450L
                automationIdleStreak >= 3 -> 4_000L
                automationIdleStreak == 2 -> 2_000L
                else -> 1_000L
            }
            mainHandler.postDelayed(this, delayMs)
        }
    }

    private val periodicScreenshot = object : Runnable {
        override fun run() {
            if (serviceDestroyed) return
            val state = BrowserAutomation.loadTaskState(this@BrowserHostService)
            if (state.taskStatus == BrowserAutomation.TaskStatus.RUNNING && !BrowserAutomation.isManualTakeover(this@BrowserHostService)) {
                captureAndSavePreview(force = false)
                mainHandler.postDelayed(this, PERIODIC_SCREENSHOT_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // 必须在本进程创建任何 WebView 之前设数据目录后缀
        runCatching { WebView.setDataDirectorySuffix(DATA_SUFFIX) }
            .onFailure { AppLog.swallowed("BrowserHostService.suffix", it) }

        ensureNotificationChannel()
        startForegroundCompat(buildNotification("后台浏览器已就绪", false))

        val decoded = BrowserStateCodec.decode(prefs.getString(KEY_BROWSER_STATE, null))
        tabManager = decoded.first
        browserHistory = decoded.second
        if (tabManager.tabs().isEmpty()) tabManager.newTab(HOME_URL)

        windowManager = getSystemService(WindowManager::class.java)
        ensureOverlayContainer()
        ensureWebView()
        BrowserAutomation.cleanup(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat(
            buildNotification(
                BrowserAutomation.loadTaskState(this).currentStep.ifBlank { "后台浏览器运行中" },
                BrowserAutomation.loadTaskState(this).needUser
            )
        )
        val action = intent?.getStringExtra(BrowserAutomation.EXTRA_HOST_ACTION)
        captureAutomationIntent(intent)
        when (action) {
            BrowserAutomation.HOST_ACTION_RESUME -> {
                BrowserAutomation.clearNeedUser(this)
                startAutomationPoll()
                startPeriodicScreenshots()
                publishState { cur ->
                    cur.copy(
                        taskStatus = BrowserAutomation.TaskStatus.IDLE,
                        currentStep = "已恢复，等待继续执行",
                        needUser = false,
                        needUserReason = "",
                        lastUpdated = System.currentTimeMillis()
                    )
                }
            }
            BrowserAutomation.HOST_ACTION_STOP -> {
                stopPeriodicScreenshots()
                mainHandler.removeCallbacks(automationPoll)
                sensitiveValues.clear()
                captureAndSavePreview(force = true)
            }
            else -> {
                ensureWebView()
                startAutomationPoll()
                if (BrowserAutomation.loadTaskState(this).taskStatus == BrowserAutomation.TaskStatus.RUNNING) {
                    startPeriodicScreenshots()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        serviceDestroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        sensitiveValues.clear()
        removeOverlaySafely()
        web?.apply {
            stopLoading()
            (parent as? ViewGroup)?.removeView(this)
            destroy()
        }
        web = null
        attachedContainer = null
        uiListener = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---------- 对外提供给 GeneralBrowserActivity 的挂载/控制接口 ----------

    fun getTabManager(): TabManager = tabManager
    fun getBrowserHistory(): BrowserHistory = browserHistory
    fun getWebView(): WebView? = web
    fun isPageLoading(): Boolean = pageLoading
    fun getCurrentUrl(): String = web?.url.orEmpty()
    fun getCurrentTitle(): String = web?.title.orEmpty()
    fun canGoBack(): Boolean = web?.canGoBack() == true
    fun canGoForward(): Boolean = web?.canGoForward() == true

    fun saveBrowserState() {
        prefs.edit()
            .putString(KEY_BROWSER_STATE, BrowserStateCodec.encode(tabManager, browserHistory))
            .apply()
    }

    fun loadUrl(url: String) {
        val target = if (url.startsWith("http")) url else HOME_URL
        ensureWebView().loadUrl(target)
    }

    fun goBack() {
        if (web?.canGoBack() == true) web?.goBack()
    }

    fun goForward() {
        if (web?.canGoForward() == true) web?.goForward()
    }

    fun reload() {
        web?.reload()
    }

    fun clearAllDataAndReload(onDone: () -> Unit) {
        WebStorage.getInstance().deleteAllData()
        web?.apply {
            clearCache(true)
            clearHistory()
            clearFormData()
        }
        browserHistory.clear()
        prefs.edit().remove(KEY_LAST_URL).apply()
        saveBrowserState()
        CookieManager.getInstance().removeAllCookies {
            CookieManager.getInstance().flush()
            mainHandler.post {
                web?.loadUrl(HOME_URL)
                onDone()
            }
        }
    }

    /**
     * 将后台正在运行的同一个 WebView 挂载到前台浏览器容器，
     * 不重建 WebView、不重新加载 URL、不丢失登录态和 DOM。
     */
    fun attachTo(container: ViewGroup, listener: HostUiListener): WebView {
        uiListener = listener
        val wv = ensureWebView()
        (wv.parent as? ViewGroup)?.removeView(wv)
        container.removeAllViews()
        container.addView(
            wv,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        attachedContainer = container
        isAttachedToActivity = true
        wv.visibility = View.VISIBLE
        wv.alpha = 1f
        wv.onResume()
        wv.resumeTimers()
        listener.onStateChanged(BrowserAutomation.loadTaskState(this))
        return wv
    }

    /**
     * 前台离开时只解除界面绑定并放回不可见后台悬浮容器，不销毁、不暂停 WebView。
     */
    fun detachToBackground(listener: HostUiListener?) {
        if (listener != null && uiListener !== listener) return
        uiListener = null
        val wv = web
        if (wv != null) {
            captureAndSavePreview(force = true)
            // Release any WebView/input focus before moving it into the invisible host.
            wv.clearFocus()
            runCatching {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(wv.windowToken, 0)
            }.onFailure { AppLog.swallowed("BrowserHostService.hideIme", it) }
            (wv.parent as? ViewGroup)?.removeView(wv)
            attachedContainer = null
            isAttachedToActivity = false
            attachWebViewToBackground(wv)
        } else {
            attachedContainer = null
            isAttachedToActivity = false
        }
        CookieManager.getInstance().flush()
    }

    /** 手动接管后交回 AP：先拍快照保存，再解除接管闸门并恢复轮询。 */
    fun handoffToAp(onDone: (Boolean, String) -> Unit) {
        readSnapshot { snap ->
            val snapshotText = if (snap != null) {
                BrowserAutomation.formatSnapshot(
                    snap, "用户手动接管后当前网页快照（请据此重新规划）："
                )
            } else {
                "用户已交回浏览器，但本次未能读取页面正文。" +
                    "当前网址：" + getCurrentUrl() +
                    "；标题：" + getCurrentTitle() +
                    "。请重新读取页面后再操作。"
            }
            val stored = BrowserAutomation.saveHandoffSnapshot(this, snapshotText)
            if (stored && BrowserAutomation.setManualTakeover(this, false)) {
                BrowserAutomation.clearNeedUser(this)
                startAutomationPoll()
                onDone(true, "已交回 AP，当前网页状态已同步。")
            } else {
                onDone(false, "页面快照或交回状态保存失败，自动操作仍保持暂停，请重试。")
            }
        }
    }

    fun startAutomationPoll() {
        if (serviceDestroyed) return
        mainHandler.removeCallbacks(automationPoll)
        automationIdleStreak = 0
        if (BrowserAutomation.isManualTakeover(this)) return
        mainHandler.post(automationPoll)
    }

    private fun startPeriodicScreenshots() {
        mainHandler.removeCallbacks(periodicScreenshot)
        mainHandler.postDelayed(periodicScreenshot, PERIODIC_SCREENSHOT_MS)
    }

    private fun stopPeriodicScreenshots() {
        mainHandler.removeCallbacks(periodicScreenshot)
    }

    // ---------- 不可见悬浮窗容器 + 唯一 WebView 生命周期 ----------

    private fun ensureOverlayContainer() {
        if (overlayContainer != null) return
        val dm = resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(360)
        val h = dm.heightPixels.coerceAtLeast(640)
        overlayContainer = FrameLayout(this).apply {
            // 完全透明但保持 VISIBLE 和真实布局尺寸，不显示浏览器小窗；确保 Chromium 渲染管线、JS 定时器和截图正常运作
            alpha = 0f
            setBackgroundColor(Color.WHITE)
            layoutParams = ViewGroup.LayoutParams(w, h)
        }
        tryMountOverlay()
    }

    private fun tryMountOverlay() {
        val container = overlayContainer ?: return
        if (overlayAdded) return
        val canDraw = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
        if (!canDraw) {
            layoutOffscreen(container)
            return
        }
        val dm = resources.displayMetrics
        val lp = WindowManager.LayoutParams(
            dm.widthPixels.coerceAtLeast(360),
            dm.heightPixels.coerceAtLeast(640),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            // Android 12+ bases FLAG_NOT_TOUCHABLE pass-through on the WINDOW alpha,
            // not View.alpha. The old View.alpha=0f left this full-screen overlay at
            // window alpha=1f and could block touches in other apps (e.g. Google sign-in).
            alpha = 0f
        }
        overlayAdded = ServiceGuard.safeAddView("BrowserHostService", windowManager, container, lp)
        if (!overlayAdded) layoutOffscreen(container)
    }

    private fun layoutOffscreen(container: View) {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(360)
        val h = dm.heightPixels.coerceAtLeast(640)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, w, h)
    }

    private fun removeOverlaySafely() {
        val container = overlayContainer ?: return
        if (overlayAdded) {
            ServiceGuard.safeRemoveView("BrowserHostService", windowManager, container)
            overlayAdded = false
        }
    }

    private fun ensureWebView(): WebView {
        web?.let { return it }
        val wv = SafeWebView.create(applicationContext, SafeWebView.Profile.BROWSER).apply {
            @Suppress("DEPRECATION")
            settings.databaseEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.textZoom = 100
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.mediaPlaybackRequiresUserGesture = false
            settings.userAgentString = settings.userAgentString
                .replace("; wv", "").replace("Version/4.0 ", "")
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = HostWebClient()
            webChromeClient = HostWebChrome()
            setDownloadListener { url, userAgent, contentDisposition, mime, _ ->
                uiListener?.onDownloadRequested(url, userAgent, contentDisposition, mime)
                    ?: run {
                        uiListener?.onNotice("请先打开浏览器下载文件")
                    }
            }
        }
        persistRuntimeDiagnostics(wv)
        web = wv
        if (!isAttachedToActivity) attachWebViewToBackground(wv)
        val cur = tabManager.currentTab()?.url.orEmpty()
        val last = prefs.getString(KEY_LAST_URL, "").orEmpty()
        wv.loadUrl(
            when {
                cur.startsWith("http") -> cur
                last.startsWith("http") -> last
                else -> HOME_URL
            }
        )
        return wv
    }

    /**
     * 将浏览器进程中的真实 WebSettings 快照写入共享偏好。
     * AP 主进程可只读获取；不依赖跨进程 static instance。
     */
    private fun persistRuntimeDiagnostics(wv: WebView) {
        runCatching {
            val settings = wv.settings
            val cookies = CookieManager.getInstance()
            val snapshot = JSONObject().apply {
                put("capturedAtMs", System.currentTimeMillis())
                put("javascript", settings.javaScriptEnabled)
                put("domStorage", settings.domStorageEnabled)
                put("database", settings.databaseEnabled)
                put("fileAccess", settings.allowFileAccess)
                put("contentAccess", settings.allowContentAccess)
                put("safeBrowsing", settings.safeBrowsingEnabled)
                put("mixedContentMode", settings.mixedContentMode)
                put("loadWithOverviewMode", settings.loadWithOverviewMode)
                put("wideViewport", settings.useWideViewPort)
                put("textZoom", settings.textZoom)
                put("builtInZoomControls", settings.builtInZoomControls)
                put("displayZoomControls", settings.displayZoomControls)
                put("mediaRequiresGesture", settings.mediaPlaybackRequiresUserGesture)
                put("acceptCookies", cookies.acceptCookie())
                put("acceptThirdPartyCookies", cookies.acceptThirdPartyCookies(wv))
                put("downloadListener", true)
                put("permissionRequests", "deny")
            }
            val atomic = AtomicFile(File(filesDir, RUNTIME_DIAGNOSTICS_FILE))
            var output: FileOutputStream? = null
            try {
                output = atomic.startWrite()
                output.write(snapshot.toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
                atomic.finishWrite(output)
                output = null
            } catch (error: Throwable) {
                output?.let { atomic.failWrite(it) }
                throw error
            }
        }.onFailure { AppLog.swallowed("BrowserHostService.diagnostics", it) }
    }

    private fun attachWebViewToBackground(wv: WebView) {
        val container = overlayContainer ?: run {
            ensureOverlayContainer()
            overlayContainer ?: return
        }
        tryMountOverlay()
        (wv.parent as? ViewGroup)?.removeView(wv)
        container.removeAllViews()
        container.addView(
            wv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        if (!overlayAdded) layoutOffscreen(container)
        wv.onResume()
        wv.resumeTimers()
    }

    // ---------- 截图（节流 + 压缩 + 异步落盘） ----------

    fun captureAndSavePreview(force: Boolean = false) {
        val target = web ?: return
        val now = System.currentTimeMillis()
        if (!force && (previewInFlight || now - lastPreviewCaptureMs < MIN_PREVIEW_INTERVAL_MS)) return
        val w = if (target.width > 0) target.width else resources.displayMetrics.widthPixels.coerceAtLeast(360)
        val h = if (target.height > 0) target.height else resources.displayMetrics.heightPixels.coerceAtLeast(640)
        if (target.width <= 0 || target.height <= 0) {
            target.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
            )
            target.layout(0, 0, w, h)
        }
        lastPreviewCaptureMs = now
        previewInFlight = true
        val url = target.url.orEmpty()
        val title = target.title.orEmpty()
        val scale = if (w > MAX_PREVIEW_W) MAX_PREVIEW_W.toFloat() / w.toFloat() else 1f
        val tw = (w * scale).toInt().coerceAtLeast(1)
        val th = (h * scale).toInt().coerceIn(1, MAX_PREVIEW_H)
        val bmp = runCatching {
            val b = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            c.drawColor(Color.WHITE)
            c.scale(scale, scale)
            target.draw(c)
            b
        }.getOrNull()
        if (bmp == null) {
            previewInFlight = false
            return
        }
        val appCtx = applicationContext
        AppExecutors.launch {
            try {
                val out = ByteArrayOutputStream()
                if (bmp.compress(Bitmap.CompressFormat.JPEG, PREVIEW_JPEG_QUALITY, out)) {
                    val bytes = out.toByteArray()
                    if (bytes.size <= MAX_PREVIEW_BYTES) {
                        BrowserAutomation.savePreview(appCtx, bytes, url, title)
                    }
                }
            } catch (e: Throwable) {
                AppLog.swallowed("BrowserHostService.preview", e)
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
                previewInFlight = false
            }
        }
    }

    // ---------- 状态与通知 ----------

    private fun publishState(transform: (BrowserAutomation.TaskState) -> BrowserAutomation.TaskState) {
        val next = BrowserAutomation.updateTaskState(this, transform)
        mainHandler.post { uiListener?.onStateChanged(next) }
        updateNotification(
            next.currentStep.ifBlank { "后台浏览器运行中" },
            next.needUser
        )
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "后台浏览器任务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持网页自动化在后台运行并显示当前步骤"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String, needUser: Boolean): Notification {
        val openIntent = Intent(this, GeneralBrowserActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val openPending = PendingIntent.getActivity(
            this, 1001, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, BrowserHostService::class.java)
            .putExtra(BrowserAutomation.EXTRA_HOST_ACTION, BrowserAutomation.HOST_ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 1002, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle(if (needUser) "浏览器需要你处理" else "Aperio 后台浏览器")
            .setContentText(text.take(120))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, "打开浏览器", openPending)
            .addAction(0, "停止", stopPending)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        }.onFailure { AppLog.swallowed("BrowserHostService.fg", it) }
    }

    private fun updateNotification(text: String, needUser: Boolean) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIF_ID, buildNotification(text, needUser))
        }.onFailure { AppLog.swallowed("BrowserHostService.notify", it) }
    }

    // ---------- 自动化执行器（从 Activity 迁移至后台宿主） ----------

    private fun captureAutomationIntent(intent: Intent?) {
        val id = intent?.getStringExtra(BrowserAutomation.EXTRA_CMD_ID) ?: return
        val value = intent.getStringExtra(BrowserAutomation.EXTRA_SENSITIVE_VALUE) ?: return
        intent.removeExtra(BrowserAutomation.EXTRA_SENSITIVE_VALUE)
        intent.removeExtra(BrowserAutomation.EXTRA_CMD_ID)
        val pending = BrowserAutomation.peekPending(this)
        if (pending == null || pending.id != id || !pending.sensitive) return
        if (sensitiveValues.size > 8) sensitiveValues.clear()
        sensitiveValues[id] = value
    }

    private fun checkAndHandleNeedUser(snap: JSONObject?): String? {
        val reason = BrowserAutomation.detectNeedUserReason(snap) ?: return null
        // 检测到登录/验证码/二次验证：不销毁网页、不强跳浏览器，只暂停并通知卡片
        BrowserAutomation.setManualTakeover(this, true)
        BrowserAutomation.setNeedUser(this, reason)
        stopPeriodicScreenshots()
        captureAndSavePreview(force = true)
        updateNotification(reason, true)
        uiListener?.onNotice(reason)
        return reason
    }

    private fun processNextAutomation(): Boolean {
        if (serviceDestroyed || automationBusy) return automationBusy
        if (BrowserAutomation.isManualTakeover(this)) return true
        val cmd = BrowserAutomation.peekPending(this) ?: return false
        if (cmd.sensitive && !sensitiveValues.containsKey(cmd.id) &&
            System.currentTimeMillis() - cmd.createdAt < 4_000
        ) return true
        if (!BrowserAutomation.claim(this, cmd)) return true

        automationBusy = true
        startPeriodicScreenshots()
        val stepText = when (cmd.action) {
            "open" -> "正在打开：${BrowserAutomation.redactUrl(cmd.url)}"
            "click" -> "正在点击：${cmd.targetText.ifBlank { cmd.selector }.take(40)}"
            "fill" -> if (cmd.sensitive) "正在填写敏感字段" else "正在填写：${cmd.targetText.ifBlank { cmd.selector }.take(40)}"
            "scroll" -> "正在滚动页面"
            "read" -> "正在读取当前页面"
            "back" -> "正在返回上一页"
            "reload" -> "正在刷新页面"
            "wait" -> "正在等待：${cmd.targetText.take(40)}"
            else -> "正在执行：${cmd.action}"
        }
        publishState { cur ->
            cur.copy(
                taskId = cmd.id,
                currentStep = stepText,
                taskStatus = BrowserAutomation.TaskStatus.RUNNING,
                pageUrl = if (cmd.action == "open") BrowserAutomation.redactUrl(cmd.url) else cur.pageUrl,
                needUser = false,
                needUserReason = "",
                lastUpdated = System.currentTimeMillis()
            )
        }

        val finish = { ok: Boolean, text: String, url: String, title: String ->
            val secret = sensitiveValues[cmd.id]
            val safeText = if (cmd.sensitive && !secret.isNullOrEmpty()) text.replace(secret, "***") else text
            BrowserAutomation.writeResult(this, cmd.id, ok, safeText, url, title)
            BrowserAutomation.finishClaim(this, cmd.id)
            sensitiveValues.remove(cmd.id)
            if (cmd.sensitive) runCatching { web?.clearFormData() }.onFailure { AppLog.swallowed("BrowserHostService.clearForm", it) }
            automationBusy = false
            captureAndSavePreview(force = true)

            val needUserNow = BrowserAutomation.loadNeedUser(this)
            if (needUserNow == null && !BrowserAutomation.isManualTakeover(this)) {
                publishState { cur ->
                    cur.copy(
                        taskId = cmd.id,
                        currentStep = safeText.lineSequence().firstOrNull().orEmpty().take(120)
                            .ifBlank { if (ok) "已完成当前步骤" else "当前步骤执行失败" },
                        taskStatus = if (ok) BrowserAutomation.TaskStatus.COMPLETED else BrowserAutomation.TaskStatus.FAILED,
                        pageUrl = url.ifBlank { cur.pageUrl },
                        pageTitle = title.ifBlank { cur.pageTitle },
                        lastUpdated = System.currentTimeMillis()
                    )
                }
            }
            if (!serviceDestroyed && !BrowserAutomation.isManualTakeover(this)) {
                mainHandler.post {
                    if (!automationBusy && !serviceDestroyed && !BrowserAutomation.isManualTakeover(this)) {
                        val hasNext = processNextAutomation()
                        if (!hasNext) stopPeriodicScreenshots()
                    }
                }
            } else {
                stopPeriodicScreenshots()
            }
            Unit
        }

        if (BrowserAutomation.isCancelled(this, cmd.id)) {
            finish(false, "命令已取消，未执行", getCurrentUrl(), getCurrentTitle())
            return true
        }
        val wv = ensureWebView()
        when (cmd.action) {
            "open" -> {
                pageLoading = true; pageLoadError = null
                wv.loadUrl(cmd.url)
                waitForLoad(30_000) { loaded ->
                    readSnapshot { snap ->
                        val err = pageLoadError
                        val needReason = if (err == null) checkAndHandleNeedUser(snap) else null
                        when {
                            err != null -> finish(
                                false,
                                "打开失败：$err。" + BrowserAutomation.formatSnapshot(snap, "当前页面："),
                                snapUrl(snap), snapTitle(snap)
                            )
                            needReason != null -> finish(
                                false,
                                "已打开页面，但需要你处理：$needReason。\n" +
                                    BrowserAutomation.formatSnapshot(snap, "当前页面："),
                                snapUrl(snap), snapTitle(snap)
                            )
                            !loaded -> finish(
                                false,
                                BrowserAutomation.formatSnapshot(
                                    snap,
                                    "已发出打开，但页面还没加载完，未确认打开成功，先读当前内容（可再说「读当前网页」）："
                                ),
                                snapUrl(snap), snapTitle(snap)
                            )
                            else -> finish(
                                true,
                                BrowserAutomation.formatSnapshot(snap, "已打开网页："),
                                snapUrl(snap), snapTitle(snap)
                            )
                        }
                    }
                }
            }
            "back" -> {
                if (!wv.canGoBack()) {
                    finish(false, "已经是第一页了，退不回去", getCurrentUrl(), getCurrentTitle())
                } else {
                    val beforeUrl = getCurrentUrl()
                    val beforeTitle = getCurrentTitle()
                    wv.goBack()
                    waitForLoad(15_000) { loaded ->
                        readSnapshot { snap ->
                            val changed = snapUrl(snap) != beforeUrl || snapTitle(snap) != beforeTitle
                            finish(
                                loaded && changed,
                                BrowserAutomation.formatSnapshot(
                                    snap,
                                    if (loaded && changed) "已返回上一页："
                                    else "已发出返回，但页面没确认变化，未确认返回成功，当前页面："
                                ),
                                snapUrl(snap), snapTitle(snap)
                            )
                        }
                    }
                }
            }
            "reload" -> {
                pageLoading = true; pageLoadError = null
                wv.reload()
                waitForLoad(20_000) { loaded ->
                    readSnapshot { snap ->
                        val needReason = if (pageLoadError == null) checkAndHandleNeedUser(snap) else null
                        finish(
                            loaded && pageLoadError == null && needReason == null,
                            BrowserAutomation.formatSnapshot(
                                snap,
                                when {
                                    pageLoadError != null -> "刷新失败：$pageLoadError。当前页面："
                                    needReason != null -> "已刷新，但需要你处理：$needReason。当前页面："
                                    !loaded -> "已发出刷新，但页面还没加载完，未确认刷新成功，当前页面："
                                    else -> "已刷新网页："
                                }
                            ),
                            snapUrl(snap), snapTitle(snap)
                        )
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
                            target.isNotBlank() && target in text -> finish(
                                true,
                                BrowserAutomation.formatSnapshot(snap, "「$target」已出现："),
                                snapUrl(snap), snapTitle(snap)
                            )
                            System.currentTimeMillis() >= deadline -> finish(
                                false,
                                BrowserAutomation.formatSnapshot(snap, "等了20秒「$target」没出现，当前页面："),
                                snapUrl(snap), snapTitle(snap)
                            )
                            else -> mainHandler.postDelayed({ check() }, 800)
                        }
                    }
                }
                check()
            }
            else -> runJsCommand(cmd, finish)
        }
        return true
    }

    private fun runJsCommand(
        cmd: BrowserAutomation.Command,
        finish: (Boolean, String, String, String) -> Unit
    ) {
        val value = if (cmd.sensitive) {
            sensitiveValues[cmd.id] ?: run {
                finish(false, "敏感内容没送到浏览器，未填写，请重试", getCurrentUrl(), getCurrentTitle())
                return
            }
        } else cmd.value
        val js = BrowserAutomation.buildJs(cmd, value) ?: run {
            finish(false, "不认识的网页动作「${cmd.action}」，未执行", getCurrentUrl(), getCurrentTitle())
            return
        }
        var beforeSnap: JSONObject? = null
        val start = {
            evalJs(js, 10_000) { result ->
                if (result == null) {
                    finish(
                        false,
                        "页面没回应（可能卡住或正在跳转），未确认执行结果，再说「读当前网页」看现在到哪一步",
                        getCurrentUrl(), getCurrentTitle()
                    )
                } else if (!result.optBoolean("ok")) {
                    val snap = result.optJSONObject("snapshot")
                    val needReason = checkAndHandleNeedUser(snap)
                    val headline = if (needReason != null) {
                        "需要你处理：$needReason。"
                    } else {
                        result.optString("error").ifBlank { "网页操作失败" }
                    }
                    finish(
                        false,
                        BrowserAutomation.formatSnapshot(snap, headline),
                        snapUrl(snap), snapTitle(snap)
                    )
                } else {
                    val headline = when (cmd.action) {
                        "click" -> "已点击「" + result.optString("clicked") + "」。"
                        "fill" -> buildString {
                            append("已填写「").append(result.optString("field")).append("」")
                            if (result.optBoolean("sensitiveDetected")) append("（密码框，内容不回显）")
                            if (result.optBoolean("formatted")) append("，页面把格式改了一下")
                            if (result.optBoolean("submitted")) append("，已发出提交（是否成功看下面页面，没变化就是没确认成功）")
                            append("。")
                        }
                        "scroll" -> "已滚动到 " + result.optInt("scrollY") + " / " + result.optInt("maxScroll") + "。"
                        "eval", "console" -> result.optString("evalResult").ifBlank { "执行完成（无返回值）" } + "\n"
                        "hover", "press" -> "已" + result.optString("clicked") + "。"
                        "select" -> "已选择「" + result.optString("field") + "」。"
                        else -> "当前网页："
                    }
                    val settleMs = if (cmd.action == "read") 0L else 900L
                    mainHandler.postDelayed({
                        waitForLoad(15_000) { loaded ->
                            readSnapshot { snap ->
                                val use = snap ?: result.optJSONObject("snapshot")
                                val needReason = if (cmd.action in listOf("click", "fill", "read")) {
                                    checkAndHandleNeedUser(use)
                                } else null
                                val note = if (!loaded || snap == null) "页面还在加载，可再说「读当前网页」确认。" else ""
                                val before = beforeSnap
                                val changed = before == null || use == null ||
                                    snapUrl(use) != snapUrl(before) ||
                                    snapTitle(use) != snapTitle(before) ||
                                    use.optString("text") != before.optString("text")
                                val submitted = cmd.action == "fill" && result.optBoolean("submitted")
                                val effectNote = when {
                                    needReason != null -> "需要你处理：$needReason。"
                                    cmd.action !in listOf("click", "fill") -> ""
                                    before == null -> ""
                                    changed -> "页面已变化。"
                                    cmd.action == "fill" && !submitted -> "页面正文没变化（填写已回读核对，未提交）。"
                                    else -> "页面没变化，未确认生效（可能被校验/登录拦住，看下面页面）。"
                                }
                                val effectOk = needReason == null && (
                                    before == null || changed ||
                                        (cmd.action == "fill" && !submitted) ||
                                        cmd.action !in listOf("click", "fill")
                                    )
                                finish(
                                    effectOk,
                                    BrowserAutomation.formatSnapshot(use, headline + effectNote + note),
                                    snapUrl(use), snapTitle(use)
                                )
                            }
                        }
                    }, settleMs)
                }
            }
        }
        when {
            cmd.action == "read" && pageLoading -> waitForLoad(10_000) { start() }
            cmd.action in listOf("click", "fill") -> readSnapshot { snap -> beforeSnap = snap; start() }
            else -> start()
        }
    }

    private fun snapUrl(snap: JSONObject?): String =
        snap?.optString("url").orEmpty().ifEmpty { getCurrentUrl() }

    private fun snapTitle(snap: JSONObject?): String =
        snap?.optString("title").orEmpty().ifEmpty { getCurrentTitle() }

    private fun readSnapshot(cb: (JSONObject?) -> Unit) {
        evalJs(BrowserAutomation.snapshotJs(), 8_000) { result ->
            cb(result?.optJSONObject("snapshot"))
        }
    }

    private fun evalJs(js: String, timeoutMs: Long, cb: (JSONObject?) -> Unit) {
        val wv = web ?: run { cb(null); return }
        var done = false
        val watchdog = Runnable {
            if (!done) { done = true; cb(null) }
        }
        mainHandler.postDelayed(watchdog, timeoutMs)
        runCatching {
            wv.evaluateJavascript(js) { raw ->
                if (!done) {
                    done = true
                    mainHandler.removeCallbacks(watchdog)
                    cb(BrowserAutomation.parseJsOutcome(raw))
                }
            }
        }.onFailure {
            if (!done) {
                done = true
                mainHandler.removeCallbacks(watchdog)
                cb(null)
            }
        }
    }

    private fun waitForLoad(timeoutMs: Long, cb: (Boolean) -> Unit) {
        val deadline = System.currentTimeMillis() + timeoutMs
        fun check() {
            when {
                serviceDestroyed -> cb(false)
                !pageLoading -> mainHandler.postDelayed({ cb(true) }, 700)
                System.currentTimeMillis() >= deadline -> cb(false)
                else -> mainHandler.postDelayed({ check() }, 250)
            }
        }
        check()
    }

    // ---------- WebViewClient / WebChromeClient ----------

    private inner class HostWebClient : WebViewClient() {
        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            mainHandler.post {
                val old = web
                web = null
                runCatching {
                    old?.stopLoading()
                    (old?.parent as? ViewGroup)?.removeView(old)
                    old?.destroy()
                }.onFailure { AppLog.swallowed("BrowserHostService.renderGone", it) }
                val newWv = ensureWebView()
                attachedContainer?.let { c ->
                    uiListener?.let { l -> attachTo(c, l) }
                }
                val last = prefs.getString(KEY_LAST_URL, "").orEmpty()
                newWv.loadUrl(if (last.startsWith("http")) last else HOME_URL)
                uiListener?.onNotice("网页刚才崩了，已自动重开")
            }
            return true
        }

        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val url = request?.url?.toString().orEmpty()
            if (url.startsWith("http://") || url.startsWith("https://")) return false
            if (request?.isForMainFrame != true || request.hasGesture() != true) return true
            val intent = safeExternalIntent(this@BrowserHostService, url)
            val ok = intent != null && runCatching {
                startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
            if (!ok) uiListener?.onNotice("这个链接打不开")
            return true
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            pageLoading = true
            pageLoadError = null
            if (!url.isNullOrEmpty()) {
                uiListener?.onPageStarted(url)
                publishState { cur ->
                    cur.copy(
                        pageUrl = BrowserAutomation.redactUrl(url),
                        currentStep = if (cur.taskStatus == BrowserAutomation.TaskStatus.RUNNING) {
                            "正在加载：${BrowserAutomation.redactUrl(url).take(60)}"
                        } else cur.currentStep,
                        lastUpdated = System.currentTimeMillis()
                    )
                }
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            pageLoading = false
            val title = view?.title.orEmpty()
            if (!url.isNullOrEmpty()) {
                prefs.edit().putString(KEY_LAST_URL, url).apply()
                tabManager.currentTab()?.let { t -> tabManager.updatePage(t.id, title, url) }
                browserHistory.record(url, title)
                saveBrowserState()
                uiListener?.onPageFinished(url, title)
            }
            CookieManager.getInstance().flush()
            view?.evaluateJavascript(BrowserAutomation.consoleHookJs(), null)
            mainHandler.postDelayed({
                if (!serviceDestroyed) captureAndSavePreview(force = true)
            }, 350L)
        }

        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
            if (request?.isForMainFrame == true) {
                pageLoading = false
                pageLoadError = "网页打不开，检查网络"
                uiListener?.onNotice("网页打不开，检查网络")
            }
        }

        override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
            handler?.cancel()
            uiListener?.onNotice("证书有问题，已拦下")
        }
    }

    private inner class HostWebChrome : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            uiListener?.onProgressChanged(newProgress)
        }

        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            val handled = uiListener?.onShowFileChooser(filePathCallback, fileChooserParams) ?: false
            if (!handled) {
                filePathCallback?.onReceiveValue(null)
            }
            return true
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            request?.deny()
        }
    }

    companion object {
        @Volatile
        var instance: BrowserHostService? = null

        const val DATA_SUFFIX = "general"
        const val PREFS_NAME = "browser_general"
        const val HOME_URL = "https://www.bing.com/"
        const val KEY_LAST_URL = "last_url"
        const val KEY_BROWSER_STATE = "browser_state"
        private const val RUNTIME_DIAGNOSTICS_FILE = "browser_runtime_diagnostics.json"

        /** 从浏览器独立进程原子文件读取只读快照，避免跨进程 SharedPreferences 缓存不一致。 */
        fun readRuntimeDiagnostics(ctx: Context): JSONObject? = runCatching {
            val atomic = AtomicFile(File(
                ctx.applicationContext.filesDir, RUNTIME_DIAGNOSTICS_FILE))
            atomic.openRead().bufferedReader(Charsets.UTF_8).use {
                JSONObject(it.readText())
            }
        }.getOrNull()

        private const val CHANNEL_ID = "browser_host_channel"
        private const val NOTIF_ID = 3901
        private const val MIN_PREVIEW_INTERVAL_MS = 1200L
        private const val PERIODIC_SCREENSHOT_MS = 2500L
        private const val MAX_PREVIEW_W = 480
        private const val MAX_PREVIEW_H = 854
        private const val PREVIEW_JPEG_QUALITY = 68
        private const val MAX_PREVIEW_BYTES = 256 * 1024
    }
}
