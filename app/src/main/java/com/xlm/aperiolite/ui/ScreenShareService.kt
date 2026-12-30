package com.xlm.aperiolite.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Base64
import com.xlm.aperiolite.core.AppLog
import java.io.ByteArrayOutputStream
import kotlin.math.max

class ScreenShareService : Service() {
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var lastFrameAt = 0L
    private var paused = false
    private var screenOffReceiver: BroadcastReceiver? = null
    private var topGlowView: android.view.View? = null
    private var topGlowAnimator: android.animation.ValueAnimator? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            android.widget.Toast.makeText(
                this, "已结束屏幕共享", android.widget.Toast.LENGTH_SHORT
            ).show()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_TOGGLE_PAUSE) {
            paused = !paused
            ScreenShareSession.latestImageDataUri = ""
            ScreenShareSession.active = !paused
            if (!paused) {
                lastFrameAt = 0L
                showTopGlow()
            } else {
                hideTopGlow()
            }
            updateNotification()
            android.widget.Toast.makeText(
                this,
                if (paused) "屏幕共享已暂停" else "● 已继续屏幕共享",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") (intent?.getParcelableExtra(EXTRA_RESULT_DATA) as? Intent)
        if (resultCode != android.app.Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startAsForeground()
            val manager = getSystemService(MediaProjectionManager::class.java)
            projection = manager.getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("系统没有返回屏幕共享授权")
            val metrics = if (Build.VERSION.SDK_INT >= 30)
                getSystemService(android.view.WindowManager::class.java).currentWindowMetrics.bounds
            else @Suppress("DEPRECATION") (resources.displayMetrics.let {
                android.graphics.Rect(0, 0, it.widthPixels, it.heightPixels)
            })
            val width = metrics.width().coerceAtLeast(1)
            val height = metrics.height().coerceAtLeast(1)
            val density = resources.displayMetrics.densityDpi
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
            screenOffReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: android.content.Context?, intent: Intent?) {
                    if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                        stopCapture()
                        stopSelf()
                    }
                }
            }
            val screenOffFilter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenOffReceiver, screenOffFilter,
                    android.content.Context.RECEIVER_NOT_EXPORTED)
            } else registerReceiver(screenOffReceiver, screenOffFilter)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopCapture()
                    stopSelf()
                }
            }, android.os.Handler(mainLooper))
            display = projection?.createVirtualDisplay(
                "AperioScreenShare", width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader?.surface, null, null
            )
            reader?.setOnImageAvailableListener({ source ->
                if (paused) { source.acquireLatestImage()?.close(); return@setOnImageAvailableListener }
                val now = System.currentTimeMillis()
                if (now - lastFrameAt < FRAME_INTERVAL_MS) {
                    source.acquireLatestImage()?.close()
                    return@setOnImageAvailableListener
                }
                val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val encoded = imageToDataUri(image)
                    if (encoded.isNotEmpty()) {
                        ScreenShareSession.latestImageDataUri = encoded
                        ScreenShareSession.lastFrameAt = now
                        ScreenShareSession.active = true
                        lastFrameAt = now
                    }
                } catch (t: Throwable) {
                    AppLog.swallowed("ScreenShare", t)
                } finally {
                    image.close()
                }
            }, android.os.Handler(mainLooper))
            ScreenShareSession.active = true
            showTopGlow()
            android.widget.Toast.makeText(
                this,
                "● 已开启屏幕共享（可点「说话」边看边问，通知栏可停止）",
                android.widget.Toast.LENGTH_LONG
            ).show()
            return START_NOT_STICKY
        } catch (t: Throwable) {
            AppLog.swallowed("ScreenShare", t)
            stopCapture()
            stopSelf()
            return START_NOT_STICKY
        }
    }

    private fun imageToDataUri(image: Image): String {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride
        val raw = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(buffer)
        val cropped = Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
        if (cropped !== raw) raw.recycle()
        val scale = minOf(1f, 1280f / max(cropped.width, cropped.height).toFloat())
        val scaled = if (scale < 1f) Bitmap.createScaledBitmap(
            cropped, (cropped.width * scale).toInt().coerceAtLeast(1),
            (cropped.height * scale).toInt().coerceAtLeast(1), true
        ) else cropped
        if (scaled !== cropped) cropped.recycle()
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 68, out)
        scaled.recycle()
        return "data:image/jpeg;base64," +
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun startAsForeground() {
        val channelId = "aperio_screen_share"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(
                channelId, "屏幕共享", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Aperio 正在共享屏幕给 AI" })
        }
        val stop = PendingIntent.getService(
            this, 7731, Intent(this, ScreenShareService::class.java)
                .setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val notification = if (Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, channelId)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        val built = notification
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Aperio 正在共享屏幕")
            .setContentText("发送消息时，最新屏幕画面会附加给 AI")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(
                null, "结束共享", stop
            ).build())
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, built,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(NOTIFICATION_ID, built)
        updateNotification()
    }

    private fun updateNotification() {
        val channelId = "aperio_screen_share"
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val stop = PendingIntent.getService(this, 7731, Intent(this, ScreenShareService::class.java).setAction(ACTION_STOP), flags)
        val toggle = PendingIntent.getService(this, 7732, Intent(this, ScreenShareService::class.java).setAction(ACTION_TOGGLE_PAUSE), flags)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channelId) else Notification.Builder(this)
        val n = builder.setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(if (paused) "Aperio 屏幕共享已暂停" else "Aperio 正在共享屏幕")
            .setContentText(if (paused) "暂停期间不会采集屏幕画面" else "发送消息时附加最新屏幕画面")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, if (paused) "继续共享" else "暂停共享", toggle).build())
            .addAction(Notification.Action.Builder(null, "结束共享", stop).build()).build()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
    }

    private fun showTopGlow() {
        if (topGlowView != null) return
        if (Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(this)) return
        runCatching {
            val wm = getSystemService(android.view.WindowManager::class.java) ?: return
            val barHeight = (4 * resources.displayMetrics.density).toInt().coerceAtLeast(3)
            val drawable = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    android.graphics.Color.parseColor("#0038BDF8"),
                    android.graphics.Color.parseColor("#FF38BDF8"),
                    android.graphics.Color.parseColor("#FF818CF8"),
                    android.graphics.Color.parseColor("#FFF472B6"),
                    android.graphics.Color.parseColor("#00F472B6")
                )
            )
            val view = android.view.View(this).apply {
                background = drawable
                alpha = 0.85f
            }
            val type = if (Build.VERSION.SDK_INT >= 26)
                android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION")
                android.view.WindowManager.LayoutParams.TYPE_PHONE
            val lp = android.view.WindowManager.LayoutParams(
                android.view.WindowManager.LayoutParams.MATCH_PARENT,
                barHeight,
                type,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
                x = 0
                y = 0
                // Android 12+ only permits touch-through for untrusted overlays when
                // the WINDOW alpha is within the system obscuring-opacity limit.
                alpha = 0.79f
            }
            wm.addView(view, lp)
            topGlowView = view
            topGlowAnimator = android.animation.ValueAnimator.ofFloat(0.55f, 1f).apply {
                duration = 1600L
                repeatMode = android.animation.ValueAnimator.REVERSE
                repeatCount = android.animation.ValueAnimator.INFINITE
                addUpdateListener { anim ->
                    topGlowView?.alpha = anim.animatedValue as Float
                }
                start()
            }
        }.onFailure { AppLog.swallowed("ScreenShareService", it) }
    }

    private fun hideTopGlow() {
        runCatching { topGlowAnimator?.cancel() }.onFailure { AppLog.swallowed("ScreenShareService", it) }
        topGlowAnimator = null
        topGlowView?.let { v ->
            runCatching {
                getSystemService(android.view.WindowManager::class.java)?.removeView(v)
            }.onFailure { AppLog.swallowed("ScreenShareService", it) }
        }
        topGlowView = null
    }

    private fun stopCapture() {
        hideTopGlow()
        ScreenShareSession.clear()
        screenOffReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
            .onFailure { AppLog.swallowed("ScreenShareService", it) }
        }
        screenOffReceiver = null
        runCatching { reader?.setOnImageAvailableListener(null, null) }
            .onFailure { AppLog.swallowed("ScreenShareService", it) }
        runCatching { display?.release() }
            .onFailure { AppLog.swallowed("ScreenShareService", it) }
        runCatching { reader?.close() }
            .onFailure { AppLog.swallowed("ScreenShareService", it) }
        runCatching { projection?.stop() }
            .onFailure { AppLog.swallowed("ScreenShareService", it) }
        display = null
        reader = null
        projection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.xlm.aperiolite.action.STOP_SCREEN_SHARE"
        const val ACTION_TOGGLE_PAUSE = "com.xlm.aperiolite.action.TOGGLE_SCREEN_SHARE_PAUSE"
        const val EXTRA_RESULT_CODE = "screen_result_code"
        const val EXTRA_RESULT_DATA = "screen_result_data"
        private const val NOTIFICATION_ID = 7730
        private const val FRAME_INTERVAL_MS = 1200L
    }
}
