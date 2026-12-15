package com.xlm.aperiolite.ui

import android.Manifest
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.xlm.aperiolite.core.MuseRelay
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.Store
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 流光玻璃悬浮光点，三段状态：
 * 贴边半隐藏（只露一小条）→ 点一下弹出完整小光点 → 再点打开小窗。
 * 小窗可收回边缘；不操作自动贴边。拖动时底部出现取消区，拖进去松手隐藏，
 * 之后可从通知或设置重新开启。长按说话，任务状态在小窗里看。
 */
class FloatingDotService : Service() {
    private enum class Mode { EDGE, DOT, PANEL }

    private val handler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var root: FrameLayout? = null
    private var orb: GlassOrbView? = null
    private var panel: LinearLayout? = null
    private var statusView: TextView? = null
    private var bodyView: TextView? = null
    private var inputView: EditText? = null
    private var cancelZone: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var cancelParams: WindowManager.LayoutParams? = null
    private var mode = Mode.EDGE
    private var sideRight = true
    private var anchorY = 320
    private var appForeground = false
    private var animator: ValueAnimator? = null
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var sending = false
    private var destroyed = false

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()
    private val screenW: Int get() = resources.displayMetrics.widthPixels
    private val screenH: Int get() = resources.displayMetrics.heightPixels

    // 光点做小：完整 40dp；贴边只露约 10dp 宽、44dp 高的一小条，不挡屏幕
    private val dotSize get() = dp(40)
    private val edgeW get() = dp(12)
    private val edgeH get() = dp(46)
    private val panelW get() = min(dp(292), screenW - dp(24))
    private val panelH get() = min(dp(318), screenH - dp(120))

    private val idleRunnable = Runnable {
        if (!appForeground && !listening && !sending) showEdge(animated = true)
    }
    private val statusRunnable = object : Runnable {
        override fun run() {
            refreshStatus()
            if (!destroyed) handler.postDelayed(this, 2_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_FOREGROUND) {
            appForeground = intent.getBooleanExtra(EXTRA_FOREGROUND, false)
            if (appForeground) {
                handler.removeCallbacks(idleRunnable)
                stopListening()
                root?.visibility = View.GONE
                hideCancelZone()
            } else {
                root?.visibility = View.VISIBLE
                // 回后台先贴边半隐藏，不挡当前应用
                if (root != null) showEdge(animated = false)
            }
            return START_STICKY
        }
        if (root != null) {
            root?.visibility = if (appForeground) View.GONE else View.VISIBLE
            return START_STICKY
        }
        val prefs = getSharedPreferences("lite", MODE_PRIVATE)
        sideRight = prefs.getBoolean(KEY_SIDE_RIGHT, true)
        anchorY = prefs.getInt(KEY_ANCHOR_Y, dp(300))
        if (!createOverlay()) {
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        handler.post(statusRunnable)
        return START_STICKY
    }

    private fun createOverlay(): Boolean {
        val manager = getSystemService(WindowManager::class.java) ?: return false
        wm = manager
        val frame = FrameLayout(this)
        val glass = GlassOrbView(this).apply {
            contentDescription = "Aperio 悬浮光点"
            isClickable = true
        }
        val mini = buildPanel()
        frame.addView(mini, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        frame.addView(glass, FrameLayout.LayoutParams(dotSize, dotSize))
        root = frame
        orb = glass
        panel = mini

        val lp = WindowManager.LayoutParams(
            edgeW, edgeH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = edgeX()
            y = clampY(anchorY, edgeH)
        }
        params = lp
        attachDrag(glass, fromPanel = false)
        return runCatching { manager.addView(frame, lp) }
            .onSuccess {
                mode = Mode.EDGE
                applyModeVisuals()
                refreshStatus()
            }
            .isSuccess
    }

    private fun buildPanel(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(12))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    Color.argb(232, 244, 250, 255),
                    Color.argb(218, 214, 235, 255),
                    Color.argb(224, 255, 227, 236)
                )
            ).apply {
                cornerRadius = dp(24).toFloat()
                setStroke(max(1, dp(1)), Color.argb(190, 255, 255, 255))
            }
            elevation = dp(10).toFloat()
            visibility = View.GONE
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Aperio"
            setTextColor(Color.rgb(36, 52, 71))
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        }
        val status = TextView(this).apply {
            text = "待命"
            setTextColor(Color.rgb(90, 120, 150))
            textSize = 12f
            setPadding(dp(8), 0, dp(6), 0)
            maxLines = 1
        }
        statusView = status
        header.addView(title)
        header.addView(status, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(smallButton("收起") { showEdge(animated = true) })
        header.addView(smallButton("×") { stopSelf() })
        attachDrag(header, fromPanel = true)
        box.addView(header)

        val body = TextView(this).apply {
            text = "点说话，或打字发给 Muse。"
            setTextColor(Color.rgb(52, 70, 92))
            textSize = 14f
            setLineSpacing(0f, 1.18f)
            setPadding(dp(2), dp(10), dp(2), dp(10))
        }
        bodyView = body
        box.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val input = EditText(this).apply {
            hint = "说一句或打字…"
            setTextColor(Color.rgb(36, 52, 71))
            setHintTextColor(Color.argb(150, 90, 120, 150))
            textSize = 14f
            maxLines = 2
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.argb(190, 255, 255, 255))
                setStroke(max(1, dp(1)), Color.argb(150, 145, 199, 242))
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                    scheduleIdle()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            setOnFocusChangeListener { _, has -> if (has) scheduleIdle() }
        }
        inputView = input
        box.addView(input, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(9), 0, 0)
        }
        actions.addView(actionButton("🎙 说话") { startListening() },
            LinearLayout.LayoutParams(0, dp(38), 1f))
        actions.addView(actionButton("发送") { sendFromPanel() },
            LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                leftMargin = dp(8)
            })
        actions.addView(actionButton("打开 Aperio") {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }, LinearLayout.LayoutParams(0, dp(38), 1.15f).apply {
            leftMargin = dp(8)
        })
        box.addView(actions)
        return box
    }

    private fun smallButton(text: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(47, 120, 190))
            textSize = 13f
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.argb(150, 255, 255, 255))
                setStroke(max(1, dp(1)), Color.argb(130, 255, 255, 255))
            }
            setOnClickListener { onClick() }
        }

    private fun actionButton(text: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.argb(225, 91, 168, 230),
                    Color.argb(225, 143, 199, 242))
            ).apply {
                cornerRadius = dp(19).toFloat()
                setStroke(max(1, dp(1)), Color.argb(180, 255, 255, 255))
            }
            setOnClickListener { onClick() }
        }

    // ---------- 三段状态 ----------
    private fun edgeX(): Int = if (sideRight) screenW - edgeW else 0
    private fun dotX(): Int = if (sideRight) screenW - dotSize - dp(6) else dp(6)
    private fun panelX(): Int = if (sideRight) screenW - panelW - dp(8) else dp(8)
    private fun clampY(y: Int, h: Int): Int =
        y.coerceIn(dp(36), max(dp(36), screenH - h - dp(36)))

    private fun showEdge(animated: Boolean) {
        if (root == null) return
        mode = Mode.EDGE
        moveTo(edgeX(), clampY(anchorY, edgeH), edgeW, edgeH, animated)
        applyModeVisuals()
    }

    private fun showDot() {
        mode = Mode.DOT
        moveTo(dotX(), clampY(anchorY, dotSize), dotSize, dotSize, true)
        applyModeVisuals()
        scheduleIdle()
    }

    private fun showPanel(keepY: Int? = null) {
        mode = Mode.PANEL
        val y = clampY(keepY ?: (anchorY - dp(40)), panelH)
        moveTo(panelX(), y, panelW, panelH, true)
        applyModeVisuals()
        refreshStatus()
        scheduleIdle()
    }

    private fun applyModeVisuals() {
        val lp = params ?: return
        // 只有小窗需要键盘焦点；光点/贴边不抢焦点
        lp.flags = if (mode == Mode.PANEL) {
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        }
        panel?.visibility = if (mode == Mode.PANEL) View.VISIBLE else View.GONE
        orb?.apply {
            visibility = if (mode == Mode.PANEL) View.GONE else View.VISIBLE
            edgeMode = mode == Mode.EDGE
            sideRight = this@FloatingDotService.sideRight
            layoutParams = FrameLayout.LayoutParams(
                if (mode == Mode.EDGE) edgeW else dotSize,
                if (mode == Mode.EDGE) edgeH else dotSize
            )
            invalidate()
        }
        root?.let { runCatching { wm?.updateViewLayout(it, lp) } }
    }

    private fun moveTo(x: Int, y: Int, w: Int, h: Int, animated: Boolean) {
        val lp = params ?: return
        val view = root ?: return
        animator?.cancel()
        if (!animated) {
            lp.x = x; lp.y = y; lp.width = w; lp.height = h
            runCatching { wm?.updateViewLayout(view, lp) }
            return
        }
        val sx = lp.x; val sy = lp.y; val sw = lp.width; val sh = lp.height
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                lp.x = (sx + (x - sx) * t).toInt()
                lp.y = (sy + (y - sy) * t).toInt()
                lp.width = (sw + (w - sw) * t).toInt()
                lp.height = (sh + (h - sh) * t).toInt()
                runCatching { wm?.updateViewLayout(view, lp) }
            }
            start()
        }
    }

    private fun scheduleIdle() {
        handler.removeCallbacks(idleRunnable)
        // 完整光点 4 秒没点就贴边；小窗 25 秒没操作收回
        val delay = if (mode == Mode.PANEL) 25_000L else 4_000L
        handler.postDelayed(idleRunnable, delay)
    }

    private fun saveAnchor() {
        getSharedPreferences("lite", MODE_PRIVATE).edit()
            .putBoolean(KEY_SIDE_RIGHT, sideRight)
            .putInt(KEY_ANCHOR_Y, anchorY)
            .apply()
    }

    // ---------- 拖动 / 点击 / 长按 ----------
    private fun attachDrag(view: View, fromPanel: Boolean) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var longPressed = false
        var inCancel = false
        val longPress = Runnable {
            longPressed = true
            if (!fromPanel) {
                if (mode == Mode.EDGE) showDot()
                startListening()
            }
        }
        view.setOnTouchListener { _, e ->
            val lp = params ?: return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX; downRawY = e.rawY
                    startX = lp.x; startY = lp.y
                    moved = false; longPressed = false; inCancel = false
                    handler.removeCallbacks(idleRunnable)
                    animator?.cancel()
                    if (!fromPanel) handler.postDelayed(longPress, 480)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    if (abs(dx) + abs(dy) > dp(7)) {
                        if (!moved) {
                            moved = true
                            handler.removeCallbacks(longPress)
                            showCancelZone()
                        }
                        if (!fromPanel && mode == Mode.EDGE) {
                            // 贴边时先拉出来变完整光点，再跟手拖
                            mode = Mode.DOT
                            lp.width = dotSize; lp.height = dotSize
                            lp.x = (e.rawX - dotSize / 2).toInt()
                            lp.y = (e.rawY - dotSize / 2).toInt()
                            applyModeVisuals()
                        } else {
                            lp.x = startX + dx.toInt()
                            lp.y = startY + dy.toInt()
                        }
                        lp.x = lp.x.coerceIn(-lp.width / 2, screenW - lp.width / 2)
                        lp.y = lp.y.coerceIn(0, screenH - dp(30))
                        root?.let { runCatching { wm?.updateViewLayout(it, lp) } }
                        inCancel = isInCancelZone(e.rawX, e.rawY)
                        updateCancelZone(inCancel)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPress)
                    hideCancelZone()
                    if (e.actionMasked == MotionEvent.ACTION_UP && moved && inCancel) {
                        hideByDragCancel()
                        return@setOnTouchListener true
                    }
                    if (!moved && !longPressed &&
                        e.actionMasked == MotionEvent.ACTION_UP) {
                        when {
                            fromPanel -> scheduleIdle()
                            mode == Mode.EDGE -> showDot()      // 第一下：退出隐藏
                            mode == Mode.DOT -> showPanel()     // 第二下：打开小窗
                            else -> showEdge(animated = true)
                        }
                    } else if (moved) {
                        sideRight = lp.x + lp.width / 2 >= screenW / 2
                        anchorY = clampY(lp.y, edgeH)
                        saveAnchor()
                        if (fromPanel || mode == Mode.PANEL) showPanel(keepY = lp.y)
                        else showDot()
                    } else if (!longPressed) {
                        scheduleIdle()
                    }
                    true
                }
                else -> false
            }
        }
    }

    // ---------- 底部取消区 ----------
    private fun showCancelZone() {
        if (cancelZone != null) return
        val manager = wm ?: return
        val size = dp(76)
        val view = TextView(this).apply {
            text = "×\n松手隐藏"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            background = cancelBg(active = false)
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - size) / 2
            y = screenH - size - dp(28)
        }
        cancelZone = view
        cancelParams = lp
        runCatching { manager.addView(view, lp) }
            .onFailure { cancelZone = null; cancelParams = null }
    }

    private fun cancelBg(active: Boolean) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(if (active) Color.argb(235, 255, 92, 82)
            else Color.argb(190, 70, 84, 104))
        setStroke(max(1, dp(1)), Color.argb(210, 255, 255, 255))
    }

    private fun isInCancelZone(rawX: Float, rawY: Float): Boolean {
        val lp = cancelParams ?: return false
        val cx = lp.x + lp.width / 2f
        val cy = lp.y + lp.height / 2f
        val r = lp.width * 0.72f
        return abs(rawX - cx) < r && abs(rawY - cy) < r
    }

    private fun updateCancelZone(active: Boolean) {
        cancelZone?.apply {
            background = cancelBg(active)
            val s = if (active) 1.14f else 1f
            scaleX = s; scaleY = s
        }
    }

    private fun hideCancelZone() {
        cancelZone?.let { runCatching { wm?.removeView(it) } }
        cancelZone = null
        cancelParams = null
    }

    /** 拖到取消区松手：隐藏光点，发通知，点通知或去设置可重新开启。 */
    private fun hideByDragCancel() {
        postReopenNotification()
        stopSelf()
    }

    private fun postReopenNotification() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "Aperio 悬浮光点",
                NotificationManager.IMPORTANCE_LOW))
        }
        val openIntent = PendingIntent.getActivity(
            this, 41,
            Intent(this, MainActivity::class.java)
                .putExtra(EXTRA_REOPEN_DOT, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Aperio 光点已隐藏")
            .setContentText("点这里重新开启悬浮光点")
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    // ---------- 长按说话 ----------
    private fun startListening() {
        if (listening || sending) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            showPanel()
            setBody("还没给麦克风权限。打开 Aperio，在权限页允许麦克风后再长按说话。")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showPanel()
            setBody("本机没有可用的语音识别服务，先打字吧。")
            return
        }
        showPanel()
        handler.removeCallbacks(idleRunnable)
        listening = true
        setStatus("正在听…")
        setBody("说吧，听完自动发给 Muse。")
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    listening = false
                    setStatus("待命")
                    setBody("没听清，再点说话试一次。")
                    scheduleIdle()
                }
                override fun onResults(results: Bundle?) {
                    listening = false
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (text.isEmpty()) {
                        setBody("没听清，再点说话试一次。")
                        scheduleIdle()
                    } else {
                        inputView?.setText(text)
                        sendFromPanel()
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotEmpty()) inputView?.setText(text)
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            })
        }
    }

    private fun stopListening() {
        if (!listening) return
        listening = false
        runCatching { recognizer?.cancel() }
    }

    // ---------- 小窗发送 / 任务状态 ----------
    private fun sendFromPanel() {
        val text = inputView?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty() || sending) return
        val store = Store(this)
        if (!MuseRelay.isPaired(store)) {
            setBody("Muse 还没配对好。打开 Aperio 到设备空间连接 Muse，配对后小窗就能直接发。")
            scheduleIdle()
            return
        }
        sending = true
        handler.removeCallbacks(idleRunnable)
        setStatus("已发给 Muse，等回复…")
        setBody("你：" + text)
        inputView?.setText("")
        Thread {
            val (ok, result) = MuseRelay.ask(store, text, isStopped = { destroyed })
            handler.post {
                sending = false
                if (destroyed) return@post
                setStatus(if (ok) "已回复" else "待命")
                setBody(result)
                if (mode != Mode.PANEL && !appForeground) showDot()
                scheduleIdle()
            }
        }.start()
    }

    private fun refreshStatus() {
        if (listening || sending) return
        val store = runCatching { Store(this) }.getOrNull() ?: return
        val inbox = runCatching { store.loadNodeInbox() }.getOrNull()
        var latestStatus = ""
        var latestResult = ""
        if (inbox != null && inbox.length() > 0) {
            val t = inbox.optJSONObject(inbox.length() - 1)
            latestStatus = t?.optString("status").orEmpty()
            latestResult = t?.optString("result").orEmpty()
        }
        val text = when {
            Stop.stopped -> "已停止"
            latestStatus.contains("待") || latestStatus.contains("处理") ->
                "任务处理中…"
            latestResult.isNotEmpty() -> "有回复"
            MuseRelay.isPaired(store) -> "待命 · Muse 已连"
            else -> "待命"
        }
        setStatus(text)
        orb?.busy = text.contains("处理中")
        orb?.invalidate()
    }

    private fun setStatus(text: String) {
        statusView?.text = text
    }

    private fun setBody(text: String) {
        bodyView?.text = text
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        anchorY = clampY(anchorY, edgeH)
        when (mode) {
            Mode.EDGE -> showEdge(animated = false)
            Mode.DOT -> showDot()
            Mode.PANEL -> showPanel()
        }
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        animator?.cancel()
        stopListening()
        recognizer?.destroy()
        recognizer = null
        hideCancelZone()
        root?.let { runCatching { wm?.removeView(it) } }
        root = null
        orb = null
        panel = null
        running = false
        super.onDestroy()
    }

    companion object {
        @Volatile var running = false
        private const val ACTION_FOREGROUND = "com.xlm.aperiolite.DOT_FOREGROUND"
        private const val EXTRA_FOREGROUND = "foreground"
        const val EXTRA_REOPEN_DOT = "reopen_floating_dot"
        private const val KEY_SIDE_RIGHT = "floating_side_right"
        private const val KEY_ANCHOR_Y = "floating_anchor_y"
        private const val CHANNEL_ID = "ap2_floating_dot"
        private const val NOTIFICATION_ID = 4101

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

/** 流光玻璃光点：半透明渐变 + 高光 + 细白边，贴边时只画一小条玻璃。 */
private class GlassOrbView(ctx: Context) : View(ctx) {
    var edgeMode = true
    var sideRight = true
    var busy = false
    private var phase = 0f
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val shine = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 255, 255, 255)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        phase = (phase + 0.012f) % 1f
        val shift = (phase - 0.5f) * w * 1.6f
        fill.shader = LinearGradient(
            -w * 0.4f + shift, 0f, w * 1.4f + shift, h,
            intArrayOf(
                Color.argb(150, 170, 225, 255),
                Color.argb(205, 91, 168, 230),
                Color.argb(175, 255, 190, 220),
                Color.argb(215, 120, 205, 255)
            ),
            floatArrayOf(0f, 0.42f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        stroke.color = Color.argb(220, 255, 255, 255)
        stroke.strokeWidth = max(1f, w * 0.035f)

        if (edgeMode) {
            // 贴边小条：靠屏幕外侧圆角小、内侧圆角大，只露一截玻璃
            val r = h / 2f
            val rect = RectF(1f, 2f, w - 1f, h - 2f)
            path.reset()
            if (sideRight) {
                path.moveTo(rect.right, rect.top)
                path.lineTo(rect.left + r * 0.55f, rect.top)
                path.quadTo(rect.left, rect.top, rect.left, rect.top + r * 0.55f)
                path.lineTo(rect.left, rect.bottom - r * 0.55f)
                path.quadTo(rect.left, rect.bottom,
                    rect.left + r * 0.55f, rect.bottom)
                path.lineTo(rect.right, rect.bottom)
            } else {
                path.moveTo(rect.left, rect.top)
                path.lineTo(rect.right - r * 0.55f, rect.top)
                path.quadTo(rect.right, rect.top, rect.right, rect.top + r * 0.55f)
                path.lineTo(rect.right, rect.bottom - r * 0.55f)
                path.quadTo(rect.right, rect.bottom,
                    rect.right - r * 0.55f, rect.bottom)
                path.lineTo(rect.left, rect.bottom)
            }
            path.close()
            canvas.drawPath(path, fill)
            canvas.drawPath(path, stroke)
            // 一道竖向流光
            shine.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(Color.argb(0, 255, 255, 255),
                    Color.argb(190, 255, 255, 255),
                    Color.argb(0, 255, 255, 255)),
                null, Shader.TileMode.CLAMP)
            val sx = if (sideRight) w * 0.34f else w * 0.66f
            canvas.drawRoundRect(
                RectF(sx - w * 0.10f, h * 0.16f, sx + w * 0.10f, h * 0.84f),
                w * 0.12f, w * 0.12f, shine)
            if (busy) drawBusyDot(canvas, w / 2f, h * 0.20f, w * 0.16f)
        } else {
            val cx = w / 2f
            val cy = h / 2f
            val radius = min(w, h) / 2f - stroke.strokeWidth
            canvas.drawCircle(cx, cy, radius, fill)
            // 玻璃高光
            shine.shader = RadialGradient(
                cx - radius * 0.38f, cy - radius * 0.45f, radius * 0.85f,
                intArrayOf(Color.argb(215, 255, 255, 255),
                    Color.argb(70, 255, 255, 255),
                    Color.argb(0, 255, 255, 255)),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, radius, shine)
            // 流光弧
            stroke.color = Color.argb(190, 255, 255, 255)
            canvas.drawArc(
                RectF(cx - radius * 0.78f, cy - radius * 0.78f,
                    cx + radius * 0.78f, cy + radius * 0.78f),
                -130f + phase * 360f, 95f, false, stroke)
            stroke.color = Color.argb(225, 255, 255, 255)
            canvas.drawCircle(cx, cy, radius, stroke)
            textPaint.textSize = w * 0.42f
            val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText("A", cx, baseline, textPaint)
            if (busy) drawBusyDot(canvas, cx + radius * 0.62f,
                cy - radius * 0.62f, radius * 0.20f)
        }
        // 流光动画只在可见时低频刷新
        if (visibility == VISIBLE) postInvalidateDelayed(90)
    }

    private fun drawBusyDot(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(240, 255, 196, 107)
        }
        canvas.drawCircle(cx, cy, max(2f, r), p)
    }
}
