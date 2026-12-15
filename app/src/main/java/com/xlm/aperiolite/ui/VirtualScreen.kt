package com.xlm.aperiolite.ui

import android.accessibilityservice.AccessibilityService
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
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
import com.xlm.aperiolite.tools.ApAccessibilityService
import kotlin.math.abs

/**
 * 虚拟屏：流光玻璃小窗里显示当前屏幕真截图（无障碍 takeScreenshot），
 * 点截图任意位置 = 真点那个位置；上滑/下滑/返回/桌面真执行；
 * 「接管」关掉虚拟屏，用户自己操作原应用；「停止」立刻关。
 * 没开无障碍或没悬浮窗权限时明说，不显示假画面。
 */
class VirtualScreenService : Service() {
    companion object {
        @Volatile var running = false
        fun start(ctx: Context): Pair<Boolean, String> {
            if (ApAccessibilityService.instance == null) return false to
                "无障碍没开，虚拟屏看不到真画面：先去设置→权限开启 Aperio 无障碍"
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(ctx))
                return false to "悬浮窗没开，虚拟屏浮不出来：先去设置→权限开启悬浮窗"
            return runCatching {
                ctx.startService(Intent(ctx, VirtualScreenService::class.java))
                true to "虚拟屏已打开：点画面真点按，接管就关掉它自己操作"
            }.getOrElse { false to "虚拟屏启动失败，未打开" }
        }
        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, VirtualScreenService::class.java)) }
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
                        val svc = ApAccessibilityService.instance
                        if (svc == null || shotW == 0) {
                            setStatus("无障碍已关，操作不了")
                        } else if (abs(e.x - downX) > 60 || abs(e.y - downY) > 60) {
                            val sx = shotW.toFloat() / v.width
                            val sy = shotH.toFloat() / v.height
                            svc.swipe(downX * sx, downY * sy, e.x * sx, e.y * sy)
                            setStatus("已滑动"); refreshDelayed()
                        } else {
                            val sx = shotW.toFloat() / v.width
                            val sy = shotH.toFloat() / v.height
                            svc.tap(e.x * sx, e.y * sy)
                            setStatus("已点按"); refreshDelayed()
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
        val row1 = LinearLayout(this).apply {
            addView(btn("刷新") { refresh() })
            addView(btn("上滑") { swipeScreen(up = true) })
            addView(btn("下滑") { swipeScreen(up = false) })
            addView(btn("返回") {
                ApAccessibilityService.instance?.global(
                    AccessibilityService.GLOBAL_ACTION_BACK)
                setStatus("已返回"); refreshDelayed()
            })
        }
        val row2 = LinearLayout(this).apply {
            addView(btn("桌面") {
                ApAccessibilityService.instance?.global(
                    AccessibilityService.GLOBAL_ACTION_HOME)
                setStatus("已回桌面"); refreshDelayed()
            })
            addView(btn("接管") { stopSelf() })
            addView(btn("停止") { stopSelf() })
        }
        panel.addView(title); panel.addView(img); panel.addView(st)
        panel.addView(row1); panel.addView(row2)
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
                    runCatching { wm?.updateViewLayout(panel, params) }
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
    private fun refreshDelayed() { main.postDelayed({ refresh() }, 700) }

    private fun swipeScreen(up: Boolean) {
        val svc = ApAccessibilityService.instance ?: run {
            setStatus("无障碍已关，操作不了"); return
        }
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val y1 = dm.heightPixels * if (up) 0.72f else 0.30f
        val y2 = dm.heightPixels * if (up) 0.30f else 0.72f
        svc.swipe(cx, y1, cx, y2)
        setStatus(if (up) "已上滑" else "已下滑")
        refreshDelayed()
    }

    /** 真截图：无障碍 takeScreenshot（Android 11+），旧系统明说不支持。 */
    fun refresh() {
        val svc = ApAccessibilityService.instance ?: run {
            setStatus("无障碍没开，看不到真画面"); return
        }
        if (Build.VERSION.SDK_INT < 30) {
            setStatus("这台系统太旧，虚拟屏截不了图")
            // 退而显示读屏文字，不假装是画面
            setStatus("当前屏幕：" + svc.screenText().take(8).joinToString(" / "))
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
                    runCatching { result.hardwareBuffer.close() }
                    if (bmp == null) { setStatus("截图失败，点刷新重试"); return }
                    shotW = bmp.width; shotH = bmp.height
                    image?.setImageBitmap(bmp)
                    setStatus("当前：" + ApAccessibilityService.lastPackage
                        .ifEmpty { "屏幕" } + " · 点画面操作")
                }
                override fun onFailure(errorCode: Int) {
                    setStatus("截图失败（系统拒绝），点刷新重试")
                }
            })
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        root?.let { runCatching { wm?.removeView(it) } }
        root = null; image = null; status = null
        super.onDestroy()
    }
}
