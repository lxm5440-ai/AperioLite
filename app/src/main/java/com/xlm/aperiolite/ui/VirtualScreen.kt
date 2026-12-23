package com.xlm.aperiolite.ui

import android.accessibilityservice.AccessibilityService
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.Channel
import com.xlm.aperiolite.core.ChannelPolicy
import com.xlm.aperiolite.tools.ApAccessibilityService
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 虚拟屏：流光玻璃小窗里显示当前屏幕真截图，点截图任意位置 = 真点那个位置。
 * 通道按已授权自动择优：根 → Shizuku（screencap + input 注入）→ 无障碍
 * （takeScreenshot + 手势），不强制开无障碍；一条都没有明说，不显示假画面。
 * 截屏/点按/滑动/返回前先把小窗藏起来，免得截到自己、点到自己，完了再显示。
 * 按钮只留「返回 / 接管并关闭」：接管即关掉虚拟屏，用户自己操作
 * （原「接管」「停止」做同一件事，已合并成一个，不放重复按钮）。
 */
class VirtualScreenService : Service() {
    companion object {
        @Volatile var running = false

        /** 现在有没有一条能用的已授权通道（只看现成的，不弹窗）。 */
        fun channelReady(): Boolean =
            ChannelPolicy.bestShellChannel() != null ||
                ApAccessibilityService.instance != null

        fun start(ctx: Context): Pair<Boolean, String> {
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(ctx))
                return false to "悬浮窗没开，虚拟屏浮不出来：先去设置→权限开启悬浮窗"
            // 没现成通道但有根环境也先打开：截屏线程会后台验一次 su，
            // 以前授权过就静默恢复；真没有通道时小窗里明说卡在哪。
            if (!channelReady() && !ChannelPolicy.rootEnvironmentPresent(ctx))
                return false to "虚拟屏需要一条已授权通道：根、Shizuku、无障碍任一" +
                    "去设置→权限开启一条，不用全开"
            return runCatching {
                ctx.startService(Intent(ctx, VirtualScreenService::class.java))
                true to "虚拟屏已打开：点画面真点按，点「接管并关闭」关掉它自己操作"
            }.getOrElse { false to "虚拟屏启动失败，未打开" }
        }
        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, VirtualScreenService::class.java)) }.onFailure { AppLog.swallowed("VirtualScreen", it) }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var root: LinearLayout? = null
    private var image: ImageView? = null
    private var status: TextView? = null
    private var shotW = 0
    private var shotH = 0
    private var downX = 0f
    private var downY = 0f
    @Volatile private var capturing = false
    @Volatile private var acting = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) { refresh(); return START_STICKY }
        running = true
        wm = getSystemService(WindowManager::class.java)
        val dm = resources.displayMetrics
        val w = (dm.widthPixels * 0.72f).toInt()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 14, 18, 14)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xE6DFF2FF.toInt(), 0xE6FFE3EC.toInt(),
                    0xE6DFF7E8.toInt())).apply {
                cornerRadius = 36f
                setStroke(2, Color.WHITE)
            }
        }
        val title = TextView(this).apply {
            text = "虚拟屏 · 点画面操作"
            textSize = 14f; setTextColor(0xFF1D3557.toInt())
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0x22000000)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (dm.heightPixels * 0.42f).toInt())
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; true }
                    MotionEvent.ACTION_UP -> {
                        if (shotW == 0 || shotH == 0) {
                            refresh() // 还没截到图时点画面 = 重试截屏
                        } else {
                            val sx = shotW.toFloat() / v.width
                            val sy = shotH.toFloat() / v.height
                            if (abs(e.x - downX) > 60 || abs(e.y - downY) > 60) {
                                performSwipe(downX * sx, downY * sy, e.x * sx, e.y * sy)
                            } else {
                                performTap(e.x * sx, e.y * sy)
                            }
                        }
                        true
                    }
                    else -> true
                }
            }
        }
        val st = TextView(this).apply {
            text = "正在截取当前屏幕…"; textSize = 12f
            setTextColor(0xFF5A6B84.toInt())
        }
        fun btn(label: String, action: () -> Unit) = Button(this).apply {
            text = label; textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { action() }
        }
        val row = LinearLayout(this).apply {
            addView(btn("返回") { performBack() })
            addView(btn("接管并关闭") { stopSelf() })
        }
        panel.addView(title); panel.addView(img); panel.addView(st)
        panel.addView(row)
        // 拖标题移动小窗
        val params = WindowManager.LayoutParams(
            w, WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 12; y = (dm.heightPixels * 0.10f).toInt()
        }
        var dragX = 0f; var dragY = 0f; var startX = 0; var startY = 0
        title.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragX = e.rawX; dragY = e.rawY
                    startX = params.x; startY = params.y; true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (startX - (e.rawX - dragX)).toInt()
                    params.y = (startY + (e.rawY - dragY)).toInt()
                    runCatching { wm?.updateViewLayout(panel, params) }.onFailure { AppLog.swallowed("VirtualScreen", it) }
                    true
                }
                else -> true
            }
        }
        root = panel; image = img; status = st
        runCatching { wm?.addView(panel, params) }
            .onFailure { running = false; stopSelf(); return START_NOT_STICKY }
        refresh()
        return START_STICKY
    }

    private fun setStatus(t: String) { status?.text = t }
    private fun showPanel() { root?.visibility = View.VISIBLE }
    private fun hidePanel() { root?.visibility = View.INVISIBLE }

    /**
     * 真操作统一走这里：先藏小窗（不然注入的点按会打在小窗自己身上），
     * 通道择优根 → Shizuku 用 input 注入，都没有才用无障碍手势；
     * 做完刷新截图（截的时候小窗仍藏着，画面干净）。
     */
    private fun perform(shellCmd: String, label: String,
                        a11yAction: (ApAccessibilityService) -> Boolean) {
        if (acting || capturing) return
        acting = true
        hidePanel()
        main.postDelayed({
            AppExecutors.launch("virtual-perform") {
                val ok = try {
                if (ChannelPolicy.bestShellChannel() == null &&
                    ApAccessibilityService.instance == null)
                    ChannelPolicy.tryRestoreRoot(this)
                if (ChannelPolicy.bestShellChannel() != null) {
                    ChannelPolicy.runShell(shellCmd).first
                } else {
                    val svc = ApAccessibilityService.instance
                    var done = false
                    if (svc != null) {
                        val latch = java.util.concurrent.CountDownLatch(1)
                        main.post { done = runCatching { a11yAction(svc) }
                            .getOrDefault(false); latch.countDown() }
                        latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    done
                }
                } catch (e: Exception) {
                    // 以前抛异常杀进程；现在记日志并走失败状态，
                    // acting 不复位小窗就永远点不动
                    AppLog.log("虚拟屏", "操作异常：" +
                        e.javaClass.simpleName)
                    false
                }
                acting = false
                main.post {
                    setStatus(if (ok) "已$label" else
                        "${label}失败：根/Shizuku/无障碍都没授权或没执行成功")
                    main.postDelayed({ refresh() }, 450)
                }
            }
        }, 160)
    }

    private fun performTap(x: Float, y: Float) = perform(
        "input tap ${x.roundToInt()} ${y.roundToInt()}", "点按") { it.tap(x, y) }

    private fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float) = perform(
        "input swipe ${x1.roundToInt()} ${y1.roundToInt()} " +
            "${x2.roundToInt()} ${y2.roundToInt()} 260", "滑动"
    ) { it.swipe(x1, y1, x2, y2) }

    private fun performBack() = perform(
        "input keyevent 4", "返回"
    ) { it.global(AccessibilityService.GLOBAL_ACTION_BACK) }

    /**
     * 真截屏：先藏小窗，通道择优根 → Shizuku（screencap），
     * 都没有/失败才用无障碍 takeScreenshot（Android 11+）。
     * 截完把小窗显示回来；失败明说，点画面可重试。
     */
    fun refresh() {
        if (capturing || acting) return
        capturing = true
        hidePanel()
        main.postDelayed({
            AppExecutors.launch("virtual-refresh") {
              try {
                if (ChannelPolicy.bestShellChannel() == null &&
                    ApAccessibilityService.instance == null)
                    ChannelPolicy.tryRestoreRoot(this)
                val shot = ChannelPolicy.captureScreenPng()
                if (shot != null) {
                    val (channel, bytes) = shot
                    // 先读尺寸再采样解码到约 720 宽：不整屏全分辨率
                    // 解码占内存，缩放也在后台做完，主线程只贴图
                    val decoded = runCatching {
                        val bounds = BitmapFactory.Options()
                            .apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(
                            bytes, 0, bytes.size, bounds)
                        var sample = 1
                        while (bounds.outWidth / (sample * 2) >= 720) {
                            sample *= 2
                        }
                        val opts = BitmapFactory.Options()
                            .apply { inSampleSize = sample }
                        val raw = BitmapFactory.decodeByteArray(
                            bytes, 0, bytes.size, opts)
                        if (raw == null) null else Triple(
                            scaleTo720(raw), bounds.outWidth, bounds.outHeight)
                    }.getOrNull()
                    main.post {
                        capturing = false
                        if (decoded == null) {
                            showPanel(); setStatus("截图解不开，点画面重试")
                        } else showShot(decoded.first, channel.label,
                            decoded.second, decoded.third)
                    }
                } else {
                    main.post { captureByAccessibility() }
                }
              } catch (e: Exception) {
                AppLog.log("虚拟屏", "截图异常：" +
                    e.javaClass.simpleName)
                main.post {
                    capturing = false
                    showPanel(); setStatus("截图失败，点画面重试")
                }
              }
            }
        }, 160)
    }

    private fun captureByAccessibility() {
        val svc = ApAccessibilityService.instance
        if (svc == null) {
            capturing = false; showPanel()
            setStatus("没有已授权通道：根/Shizuku/无障碍任一去设置→权限开启，点画面重试")
            return
        }
        if (Build.VERSION.SDK_INT < 30) {
            capturing = false; showPanel()
            setStatus("这台系统太旧且根/Shizuku 没授权，截不了图")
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
                    runCatching { result.hardwareBuffer.close() }.onFailure { AppLog.swallowed("VirtualScreen", it) }
                    if (bmp == null) {
                        capturing = false
                        showPanel(); setStatus("截图失败，点画面重试")
                    } else {
                        // 缩放挪后台，主线程不做整屏图处理
                        val ow = bmp.width; val oh = bmp.height
                        AppExecutors.launch("virtual-scale") {
                            try {
                                val shown = scaleTo720(bmp)
                                main.post {
                                    capturing = false
                                    showShot(shown,
                                        Channel.ACCESSIBILITY.label, ow, oh)
                                }
                            } catch (e: Exception) {
                                AppLog.log("虚拟屏", "截图缩放异常：" +
                                    e.javaClass.simpleName)
                                main.post {
                                    capturing = false
                                    showPanel()
                                    setStatus("截图失败，点画面重试")
                                }
                            }
                        }
                    }
                }
                override fun onFailure(errorCode: Int) {
                    capturing = false; showPanel()
                    setStatus("截图失败（系统拒绝），点画面重试")
                }
            })
    }

    private var shownBmp: Bitmap? = null

    /** 后台把显示图压到 720 宽，原图随手回收。 */
    private fun scaleTo720(bmp: Bitmap): Bitmap {
        if (bmp.width <= 720) return bmp
        val h = (bmp.height * 720f / bmp.width).roundToInt()
            .coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bmp, 720, h, true)
        if (scaled !== bmp) runCatching { bmp.recycle() }.onFailure { AppLog.swallowed("VirtualScreen", it) }
        return scaled
    }

    /** 显示截图：原图尺寸留作点按坐标换算，显示图已在后台压好。 */
    private fun showShot(bmp: Bitmap, channelLabel: String,
                         origW: Int = bmp.width, origH: Int = bmp.height) {
        shotW = origW; shotH = origH
        val old = shownBmp
        shownBmp = bmp
        image?.setImageBitmap(bmp)
        if (old != null && old !== bmp && !old.isRecycled) {
            runCatching { old.recycle() }.onFailure { AppLog.swallowed("VirtualScreen", it) }
        }
        showPanel()
        val pkg = ApAccessibilityService.lastPackage
        setStatus((if (pkg.isNotEmpty()) "当前：$pkg · " else "") +
            "$channelLabel 通道 · 点画面操作")
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        root?.let { runCatching { wm?.removeView(it) }.onFailure { AppLog.swallowed("VirtualScreen", it) } }
        root = null; image = null; status = null
        super.onDestroy()
    }
}
