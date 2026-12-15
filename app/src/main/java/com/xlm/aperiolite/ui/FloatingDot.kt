package com.xlm.aperiolite.ui

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.abs

/** 悬浮光点：拖动移位，点开 AP2，长按关闭。需用户先在系统设置允许悬浮窗。 */
class FloatingDotService : Service() {
    private var wm: WindowManager? = null
    private var dot: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_FOREGROUND) {
            // AP2 在前台时藏起光点，不挡内容；切后台再出现
            dot?.visibility = if (intent.getBooleanExtra(EXTRA_FOREGROUND, false))
                View.GONE else View.VISIBLE
            return START_STICKY
        }
        if (dot != null) return START_STICKY
        val manager = getSystemService(WindowManager::class.java)
        wm = manager
        val size = (56 * resources.displayMetrics.density).toInt()
        val view = TextView(this).apply {
            text = "AP2"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(47, 143, 214))
                setStroke((2 * resources.displayMetrics.density).toInt(),
                    Color.argb(200, 255, 255, 255))
            }
        }
        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24; y = 320
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var moved = false
        view.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = params.x; startY = params.y; moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt()
                    val dy = (e.rawY - downY).toInt()
                    if (abs(dx) + abs(dy) > 12) moved = true
                    params.x = startX + dx; params.y = startY + dy
                    runCatching { manager.updateViewLayout(view, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        startActivity(Intent(this, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    true
                }
                else -> false
            }
        }
        view.setOnLongClickListener { stopSelf(); true }
        runCatching { manager.addView(view, params) }
            .onSuccess { dot = view; running = true }
            .onFailure { stopSelf() }
        return START_STICKY
    }

    override fun onDestroy() {
        dot?.let { runCatching { wm?.removeView(it) } }
        dot = null; running = false
        super.onDestroy()
    }

    companion object {
        @Volatile var running = false
        private const val ACTION_FOREGROUND = "com.xlm.aperiolite.DOT_FOREGROUND"
        private const val EXTRA_FOREGROUND = "foreground"

        fun setAppForeground(ctx: Context, foreground: Boolean) {
            if (!running) return
            runCatching {
                ctx.startService(Intent(ctx, FloatingDotService::class.java).apply {
                    action = ACTION_FOREGROUND
                    putExtra(EXTRA_FOREGROUND, foreground)
                })
            }
        }
    }
}
