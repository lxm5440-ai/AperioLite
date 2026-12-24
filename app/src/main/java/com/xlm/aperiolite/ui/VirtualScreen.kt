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
import com.xlm.aperiolite.core.ServiceGuard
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
        @Volatile private var instance: VirtualScreenService? = null

        /**
         * 外部操作/截屏前藏虚拟屏小窗：不然注入滑动会
         * 打在小窗自己身上、截图会截到小窗。藏了返回
         * true，完事调 showAfterExternal 恢复并刷新。
         */
        fun hideForExternal(): Boolean {
            val inst = instance ?: return false
            if (!running) return false
            // 主线程直接藏（截屏马上开始不等人），
            // 后台线程投递主线程藏
            if (android.os.Looper.myLooper() ==
                    android.os.Looper.getMainLooper())
                inst.hidePanel()
            else inst.main.post { inst.hidePanel() }
            return true
        }
        fun showAfterExternal() {
            val inst = instance ?: return
            if (!running) return
            inst.main.postDelayed({ inst.refresh() }, 350)
        }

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

    override fun onStartCommand(intent: Intent?, flags: Int,
                                startId: Int): Int =
        ServiceGuard.guard("VirtualScreen", START_NOT_STICKY) {
            onStartCommandInner()
        }

    private fun onStartCommandInner(): Int {
        instance = this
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
            text = "虚拟屏 · 点画面操作，可喊小欧边问"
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
                            // FIT_CENTER 有黑边：按实际显示
                            // 区域换算，点黑边不操作不点错
                            val from = VirtualScreenLogic
                                .mapTouch(downX, downY,
                                    v.width, v.height,
                                    shotW, shotH)
                            val to = VirtualScreenLogic
                                .mapTouch(e.x, e.y,
                                    v.width, v.height,
                                    shotW, shotH)
                            if (from == null || to == null) {
                                setStatus("点在画面外，没操作；" +
                                    "点画面里面就行")
                            } else if (VirtualScreenLogic
                                    .isSwipe(e.x - downX,
                                        e.y - downY)) {
                                performSwipe(from.first,
                                    from.second, to.first,
                                    to.second)
                            } else {
                                performTap(to.first, to.second)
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
            setOnClickListener {
                ServiceGuard.guardUnit("VirtualScreen") { action() }
            }
        }
        val row = LinearLayout(this).apply {
            addView(btn("上滑") { performCenterSwipe("上滑") })
            addView(btn("下滑") { performCenterSwipe("下滑") })
            addView(btn("刷新") { refresh() })
        }
        val row2 = LinearLayout(this).apply {
            addView(btn("返回") { performBack() })
            addView(btn("接管并关闭") { stopSelf() })
        }
        panel.addView(title); panel.addView(img); panel.addView(st)
        panel.addView(row); panel.addView(row2)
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
            DisplayRefresh.applyTo(this, this@VirtualScreenService); x = 12; y = (dm.heightPixels * 0.10f).toInt()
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
        if (!ServiceGuard.safeAddView("VirtualScreen", wm,
                panel, params)) {
            // 加窗失败清半截引用，不留假运行状态挡下次打开
            root = null; image = null; status = null
            running = false; stopSelf(); return START_NOT_STICKY
        }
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

    /** 小窗按钮上滑/下滑：按真屏尺寸中心滑动，和
     *  操作接入应用同一口径，做完自动刷新画面。 */
    private fun performCenterSwipe(action: String) {
        val dm = resources.displayMetrics
        val cmd = VirtualScreenLogic.swipeCommand(action,
            dm.widthPixels, dm.heightPixels) ?: return
        val pts = VirtualScreenLogic.swipePoints(action,
            dm.widthPixels, dm.heightPixels) ?: return
        perform(cmd, action) {
            it.swipe(pts[0], pts[1], pts[2], pts[3]) }
    }

    private fun performBack() = perform(
        "input keyevent 4", "返回"
    ) { it.global(AccessibilityService.GLOBAL_ACTION_BACK) }

    /**
     * 真截屏：先藏小窗，通道择优根 → Shizuku（screencap），
     * 都没有/失败才用无障碍 takeScreenshot（Android 11+）。
     * 截完把小窗显示回来；失败明说，点画面可重试。
     */
    fun refresh() {
        ServiceGuard.guardUnit("VirtualScreen") { refreshInner() }
    }

    private fun refreshInner() {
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
        setStatus("正在看当前应用 · $channelLabel 通道 · " +
            "点画面操作，喊小欧可边问")
    }

    override fun onDestroy() {
        ServiceGuard.guardUnit("VirtualScreen") { onDestroyInner() }
    }

    private fun onDestroyInner() {
        running = false
        if (instance === this) instance = null
        main.removeCallbacksAndMessages(null)
        ServiceGuard.safeRemoveView("VirtualScreen", wm, root)
        root = null; image = null; status = null
        val bmp = shownBmp; shownBmp = null
        ServiceGuard.guardUnit("VirtualScreen") { bmp?.recycle() }
        super.onDestroy()
    }
}

/** 虚拟屏小窗纯逻辑：触摸坐标换算、滑动判定、按钮滑动。 */
object VirtualScreenLogic {
    /**
     * FIT_CENTER 显示区域换算：截图按比例居中显示，
     * 黑边区域返回 null 不操作；画面内点换算成真屏
     * 坐标。旧版直接按视图宽高比例换，黑边越大点得
     * 越偏。
     */
    fun mapTouch(x: Float, y: Float, viewW: Int, viewH: Int,
                 shotW: Int, shotH: Int): Pair<Float, Float>? {
        if (viewW <= 0 || viewH <= 0 || shotW <= 0 ||
            shotH <= 0) return null
        val scale = minOf(viewW.toFloat() / shotW,
            viewH.toFloat() / shotH)
        val dispW = shotW * scale
        val dispH = shotH * scale
        val left = (viewW - dispW) / 2f
        val top = (viewH - dispH) / 2f
        if (x < left || x > left + dispW ||
            y < top || y > top + dispH) return null
        return ((x - left) / scale).coerceIn(0f,
            shotW.toFloat()) to
            ((y - top) / scale).coerceIn(0f, shotH.toFloat())
    }

    fun isSwipe(dx: Float, dy: Float,
                threshold: Float = 60f): Boolean =
        abs(dx) > threshold || abs(dy) > threshold

    /** 中心滑动四点（真屏坐标），与操作接入应用同口径。 */
    fun swipePoints(action: String, w: Int, h: Int):
            FloatArray? {
        if (w <= 0 || h <= 0) return null
        val cx = w / 2f; val cy = h / 2f
        val dx = w * 0.32f; val dy = h * 0.30f
        return when (action) {
            "上滑", "刷下一个" ->
                floatArrayOf(cx, cy + dy, cx, cy - dy)
            "下滑", "刷上一个" ->
                floatArrayOf(cx, cy - dy, cx, cy + dy)
            "左滑" -> floatArrayOf(cx + dx, cy, cx - dx, cy)
            "右滑" -> floatArrayOf(cx - dx, cy, cx + dx, cy)
            else -> null
        }
    }

    fun swipeCommand(action: String, w: Int, h: Int): String? {
        val p = swipePoints(action, w, h) ?: return null
        return "input swipe " + p.joinToString(" ") {
            it.roundToInt().toString() } + " 260"
    }
}
