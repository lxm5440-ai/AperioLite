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
import android.view.WindowInsets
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
    private var userBubble: TextView? = null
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
    private var imeBottomInset = 0

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()
    private val screenW: Int get() = resources.displayMetrics.widthPixels
    private val screenH: Int get() = resources.displayMetrics.heightPixels

    // 云朵光点做小：完整云 54x38dp；贴边只露一截云边（16x34dp），不挡屏幕
    private val dotW get() = dp(54)
    private val dotH get() = dp(38)
    private val edgeW get() = dp(16)
    private val edgeH get() = dp(34)
    private val panelW get() = min(dp(308), screenW - dp(24))
    private val panelH get() = min(dp(372), screenH - dp(110))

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
        // 点小窗/光点外面自动收回贴边：窗外点击以 ACTION_OUTSIDE 送到根视图
        frame.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                onOutsideTouch(e)
                true
            } else false
        }
        // 记键盘高度，点键盘打字不算“点外面”，免得误收小窗
        if (Build.VERSION.SDK_INT >= 30) {
            frame.setOnApplyWindowInsetsListener { _, insets ->
                imeBottomInset = insets.getInsets(WindowInsets.Type.ime()).bottom
                insets
            }
        }
        val glass = GlassOrbView(this).apply {
            contentDescription = "Aperio 悬浮云朵"
            isClickable = true
        }
        val mini = buildPanel()
        frame.addView(mini, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        frame.addView(glass, FrameLayout.LayoutParams(dotW, dotH))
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
                    Color.argb(238, 248, 252, 255),
                    Color.argb(224, 205, 232, 255),
                    Color.argb(232, 255, 214, 233)
                )
            ).apply {
                cornerRadius = dp(28).toFloat()
                setStroke(max(1, dp(1)), Color.argb(190, 255, 255, 255))
            }
            elevation = dp(10).toFloat()
            visibility = View.GONE
            // 窗内空白处点击自己吃掉，不穿透到下面的应用
            isClickable = true
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // 预览图式页眉：小云朵头像 + 名字 + 在线状态
        header.addView(GlassOrbView(this).apply {
            edgeMode = false
            contentDescription = "小云朵"
        }, LinearLayout.LayoutParams(dp(48), dp(34)))
        val titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, dp(4), 0)
        }
        titleBox.addView(TextView(this).apply {
            text = "小云朵"
            setTextColor(Color.rgb(36, 52, 71))
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        })
        val status = TextView(this).apply {
            text = "在线 · 陪你一起 ☁"
            setTextColor(Color.rgb(90, 140, 110))
            textSize = 11f
            maxLines = 1
        }
        statusView = status
        titleBox.addView(status)
        header.addView(titleBox, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(smallButton("收起") { showEdge(animated = true) })
        header.addView(smallButton("×") { stopSelf() })
        attachDrag(header, fromPanel = true)
        box.addView(header)

        // 气泡对话：左白气泡（小云朵）+ 右蓝粉气泡（你），像预览图
        val chatCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        val body = TextView(this).apply {
            text = "嗨~ 我是小云朵 ☁\n点说话，或打字发给我。"
            setTextColor(Color.rgb(52, 70, 92))
            textSize = 14f
            setLineSpacing(0f, 1.18f)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = bubbleBg(mine = false)
        }
        bodyView = body
        chatCol.addView(body, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.START
            rightMargin = dp(36)
        })
        val mine = TextView(this).apply {
            setTextColor(Color.rgb(40, 58, 84))
            textSize = 14f
            setLineSpacing(0f, 1.18f)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = bubbleBg(mine = true)
            visibility = View.GONE
        }
        userBubble = mine
        chatCol.addView(mine, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.END
            leftMargin = dp(36)
            topMargin = dp(8)
        })
        box.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(chatCol)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // 快捷小胶囊（预览图同款），点一下直接发
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(8))
        }
        listOf("陪我聊会天", "讲个故事吧", "今天有点累").forEachIndexed { i, t ->
            chips.addView(smallButton(t) {
                inputView?.setText(t)
                sendFromPanel()
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                if (i > 0) leftMargin = dp(6)
            })
        }
        box.addView(chips)

        val input = EditText(this).apply {
            hint = "跟小云朵说点什么…"
            setTextColor(Color.rgb(36, 52, 71))
            setHintTextColor(Color.argb(150, 90, 120, 150))
            textSize = 14f
            maxLines = 2
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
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
        val circleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        circleRow.addView(actionButton("◎ 圈选翻译") {
            // 先收回贴边，免得小窗被截进圈选画面
            showEdge(animated = true)
            handler.postDelayed({
                val (ok, msg) = CircleTranslateService.start(this)
                if (!ok) { showPanel(); setBody(msg) }
            }, 450)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(38)))
        box.addView(circleRow)
        return box
    }

    /** 对话气泡底：左白右蓝粉，一角小圆角当气泡尾。 */
    private fun bubbleBg(mine: Boolean) = GradientDrawable(
        GradientDrawable.Orientation.LEFT_RIGHT,
        if (mine) intArrayOf(Color.argb(235, 190, 226, 255),
            Color.argb(235, 255, 205, 228))
        else intArrayOf(Color.argb(242, 255, 255, 255),
            Color.argb(228, 240, 248, 255))
    ).apply {
        val r = dp(18).toFloat()
        val tail = dp(5).toFloat()
        cornerRadii = if (mine)
            floatArrayOf(r, r, r, r, tail, tail, r, r)
        else
            floatArrayOf(r, r, r, r, r, r, tail, tail)
        setStroke(max(1, dp(1)), Color.argb(170, 255, 255, 255))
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
                intArrayOf(Color.argb(235, 91, 168, 230),
                    Color.argb(235, 190, 170, 245),
                    Color.argb(235, 255, 170, 205))
            ).apply {
                cornerRadius = dp(19).toFloat()
                setStroke(max(1, dp(1)), Color.argb(180, 255, 255, 255))
            }
            setOnClickListener { onClick() }
        }

    // ---------- 三段状态 ----------
    private fun edgeX(): Int = if (sideRight) screenW - edgeW else 0
    private fun dotX(): Int = if (sideRight) screenW - dotW - dp(4) else dp(4)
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
        moveTo(dotX(), clampY(anchorY, dotH), dotW, dotH, true)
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
        // 只有小窗需要键盘焦点；光点/贴边不抢焦点。
        // 小窗/完整光点时监听窗外点击（点外面收回贴边），贴边时不监听。
        lp.flags = when (mode) {
            Mode.PANEL -> WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            Mode.DOT -> WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            Mode.EDGE -> WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        }
        panel?.visibility = if (mode == Mode.PANEL) View.VISIBLE else View.GONE
        orb?.apply {
            visibility = if (mode == Mode.PANEL) View.GONE else View.VISIBLE
            edgeMode = mode == Mode.EDGE
            sideRight = this@FloatingDotService.sideRight
            layoutParams = FrameLayout.LayoutParams(
                if (mode == Mode.EDGE) edgeW else dotW,
                if (mode == Mode.EDGE) edgeH else dotH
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

    /** 点在小窗/完整光点外面：自动收回贴边。点键盘打字不收。 */
    private fun onOutsideTouch(e: MotionEvent) {
        if (appForeground || mode == Mode.EDGE) return
        if (mode == Mode.PANEL) {
            // 键盘弹着时，落在键盘区域的点击是打字，不是点外面
            val imeTop = when {
                imeBottomInset > 0 -> screenH - imeBottomInset
                inputView?.hasFocus() == true -> screenH - dp(320)
                else -> screenH
            }
            if (e.rawY >= imeTop) return
        }
        handler.removeCallbacks(idleRunnable)
        showEdge(animated = true)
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
                            lp.width = dotW; lp.height = dotH
                            lp.x = (e.rawX - dotW / 2).toInt()
                            lp.y = (e.rawY - dotH / 2).toInt()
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
        userBubble?.apply { this.text = text; visibility = View.VISIBLE }
        setBody("小云朵在想…")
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
            MuseRelay.isPaired(store) -> "在线 · 陪你一起 ☁"
            else -> "在线 · 陪你一起 ☁"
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

/** 云朵流光玻璃：几团圆弧拼成云形，半透明蓝粉渐变+高光+细白边；
 *  贴边时整朵云往屏幕外移，只露一截云边，点一下整朵弹出。 */
private class GlassOrbView(ctx: Context) : View(ctx) {
    var edgeMode = true
    var sideRight = true
    var busy = false
    private var phase = 0f
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val shine = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    /** 云形路径：在 (x,y,w,h) 盒子里用大小圆团+平底拼一朵云。 */
    private fun cloudPath(x: Float, y: Float, w: Float, h: Float): Path {
        path.reset()
        val base = y + h * 0.92f
        // 从左下平底起，逆时针绕云团：左小团→中大团→右团→右下
        path.moveTo(x + w * 0.18f, base)
        path.arcTo(RectF(x, y + h * 0.38f, x + w * 0.42f, base),
            90f, 180f, false)                                   // 左团
        path.arcTo(RectF(x + w * 0.24f, y, x + w * 0.76f, y + h * 0.88f),
            180f, 180f, false)                                  // 中大团
        path.arcTo(RectF(x + w * 0.58f, y + h * 0.30f, x + w, base),
            180f, 270f, false)                                  // 右团绕到底，平底收口
        path.lineTo(x + w * 0.18f, base)
        path.close()
        return path
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        phase = (phase + 0.012f) % 1f
        // 贴边：把整朵云按完整尺寸画、往屏幕外推，只露云边一截
        val cloudW = if (edgeMode) h * 1.55f else w - 3f
        val cloudH = if (edgeMode) h - 4f else h - 3f
        val cx0 = when {
            !edgeMode -> 1.5f
            sideRight -> w - cloudW * 0.30f   // 云身在屏外，左云边露出来
            else -> -cloudW * 0.70f           // 云身在屏外，右云边露出来
        }
        // 桌宠式轻轻上下浮动
        val bob = if (edgeMode) 0f
            else (Math.sin(phase * Math.PI * 2) * cloudH * 0.045).toFloat()
        val cy0 = (h - cloudH) / 2f + bob
        val shift = (phase - 0.5f) * cloudW * 1.4f
        fill.shader = LinearGradient(
            cx0 - cloudW * 0.3f + shift, cy0,
            cx0 + cloudW * 1.3f + shift, cy0 + cloudH,
            intArrayOf(
                Color.argb(165, 205, 238, 255),
                Color.argb(205, 110, 185, 242),
                Color.argb(180, 255, 195, 225),
                Color.argb(215, 140, 215, 255)
            ),
            floatArrayOf(0f, 0.42f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        stroke.color = Color.argb(225, 255, 255, 255)
        stroke.strokeWidth = max(1f, cloudH * 0.045f)
        val cloud = cloudPath(cx0, cy0, cloudW, cloudH)
        // 柔光晕：云后一圈蓝粉光，桌宠陪伴感
        shine.shader = RadialGradient(
            cx0 + cloudW * 0.5f, cy0 + cloudH * 0.55f, cloudW * 0.72f,
            intArrayOf(Color.argb(90, 150, 210, 255),
                Color.argb(45, 255, 180, 220),
                Color.argb(0, 255, 180, 220)),
            floatArrayOf(0f, 0.65f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx0 + cloudW * 0.5f, cy0 + cloudH * 0.55f,
            cloudW * 0.72f, shine)
        canvas.drawPath(cloud, fill)
        // 玻璃高光：云顶一团柔光，裁在云形里
        canvas.save()
        canvas.clipPath(cloud)
        shine.shader = RadialGradient(
            cx0 + cloudW * 0.38f, cy0 + cloudH * 0.22f, cloudW * 0.55f,
            intArrayOf(Color.argb(220, 255, 255, 255),
                Color.argb(70, 255, 255, 255),
                Color.argb(0, 255, 255, 255)),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(cx0, cy0, cx0 + cloudW, cy0 + cloudH, shine)
        // 底部一抹粉色流光，随 phase 慢慢流动
        shine.shader = LinearGradient(
            cx0 + shift, cy0 + cloudH, cx0 + cloudW + shift, cy0 + cloudH * 0.4f,
            intArrayOf(Color.argb(0, 255, 180, 220),
                Color.argb(120, 255, 180, 220),
                Color.argb(0, 255, 180, 220)),
            null, Shader.TileMode.CLAMP)
        canvas.drawRect(cx0, cy0, cx0 + cloudW, cy0 + cloudH, shine)
        canvas.restore()
        canvas.drawPath(cloud, stroke)
        if (!edgeMode) drawFace(canvas, cx0, cy0, cloudW, cloudH)
        if (busy) {
            val bx = if (edgeMode) w / 2f else cx0 + cloudW * 0.78f
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(240, 255, 196, 107)
            }
            canvas.drawCircle(bx, cy0 + cloudH * 0.24f,
                max(2f, cloudH * 0.11f), p)
        }
        // 流光动画只在可见时低频刷新
        if (isShown) postInvalidateDelayed(90)
    }

    /** 桌宠脸：闭眼弯弯 + 粉腮红 + 小嘴 + 星光点缀（预览图同款）。 */
    private fun drawFace(canvas: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(200, 70, 90, 120)
            style = Paint.Style.STROKE
            strokeWidth = max(1.2f, h * 0.05f)
            strokeCap = Paint.Cap.ROUND
        }
        val eyeY = y + h * 0.58f
        val eyeR = w * 0.055f
        // 两只闭眼：向下弯的小弧
        canvas.drawArc(RectF(x + w * 0.34f - eyeR, eyeY - eyeR,
            x + w * 0.34f + eyeR, eyeY + eyeR), 15f, 150f, false, ink)
        canvas.drawArc(RectF(x + w * 0.62f - eyeR, eyeY - eyeR,
            x + w * 0.62f + eyeR, eyeY + eyeR), 15f, 150f, false, ink)
        // 小嘴
        canvas.drawArc(RectF(x + w * 0.455f, y + h * 0.60f,
            x + w * 0.505f, y + h * 0.68f), 20f, 140f, false, ink)
        // 粉腮红
        val cheek = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(110, 255, 150, 190)
        }
        canvas.drawOval(RectF(x + w * 0.20f, y + h * 0.60f,
            x + w * 0.32f, y + h * 0.72f), cheek)
        canvas.drawOval(RectF(x + w * 0.64f, y + h * 0.60f,
            x + w * 0.76f, y + h * 0.72f), cheek)
        // 星光：右上和左上各一颗四角星，随流光闪
        val tw = 0.55f + 0.45f * Math.sin(phase * Math.PI * 2).toFloat()
        val star = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb((200 * tw).toInt(), 255, 255, 255)
        }
        fun sparkle(cx: Float, cy: Float, r: Float) {
            val sp = Path()
            sp.moveTo(cx, cy - r); sp.lineTo(cx + r * 0.28f, cy - r * 0.28f)
            sp.lineTo(cx + r, cy); sp.lineTo(cx + r * 0.28f, cy + r * 0.28f)
            sp.lineTo(cx, cy + r); sp.lineTo(cx - r * 0.28f, cy + r * 0.28f)
            sp.lineTo(cx - r, cy); sp.lineTo(cx - r * 0.28f, cy - r * 0.28f)
            sp.close()
            canvas.drawPath(sp, star)
        }
        sparkle(x + w * 0.86f, y + h * 0.20f, h * 0.13f)
        sparkle(x + w * 0.12f, y + h * 0.30f, h * 0.09f)
    }
}
