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
import com.xlm.aperiolite.voice.WakeService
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
    private var chatScroll: ScrollView? = null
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
    private var listenGen = 0
    private var lastListenPartial = ""
    // 唤醒进来的这一轮：云朵窗实时显示说话文字，听完按原模型去向发送
    private var wakeMode = false
    private var wakeRetryLeft = 0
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
            if (!appForeground && mode != Mode.EDGE) refreshStatus()
            if (!destroyed) handler.postDelayed(this, 4_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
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
                if (root != null && !wakeMode) showEdge(animated = false)
            }
            return START_STICKY
        }
        val wakeAction = intent?.action == ACTION_WAKE_PANEL ||
            intent?.action == ACTION_WAKE_LISTEN ||
            intent?.action == ACTION_WAKE_FINAL
        if (root == null) {
            val prefs = getSharedPreferences("lite", MODE_PRIVATE)
            sideRight = prefs.getBoolean(KEY_SIDE_RIGHT, true)
            anchorY = prefs.getInt(KEY_ANCHOR_Y, dp(300))
            if (!createOverlay()) {
                // 云朵窗起不来（没悬浮窗权限等）：唤醒指令不静默丢，
                // 带文字进主界面直接发，没指令就让主界面听一句
                if (wakeAction) runCatching {
                    val cmd = intent?.getStringExtra(EXTRA_WAKE_TEXT)
                        .orEmpty().ifBlank { pendingWakePartial }
                    startActivity(Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .apply {
                            if (cmd.isNotBlank()) putExtra(
                                MainActivity.EXTRA_WAKE_TEXT, cmd)
                            else putExtra(
                                MainActivity.EXTRA_WAKE_LISTEN, true)
                        })
                }
                stopSelf()
                return START_NOT_STICKY
            }
            running = true
            handler.post(statusRunnable)
        }
        if (wakeAction) {
            appForeground = false
            root?.visibility = View.VISIBLE
            when (intent?.action) {
                ACTION_WAKE_PANEL -> showWakePanelInternal(pendingWakePartial)
                ACTION_WAKE_LISTEN -> startListening(wake = true, retry = 1)
                ACTION_WAKE_FINAL -> {
                    showWakePanelInternal(pendingWakePartial)
                    dispatchWakeFinalInternal(
                        intent.getStringExtra(EXTRA_WAKE_TEXT).orEmpty())
                }
            }
            return START_STICKY
        }
        root?.visibility = if (appForeground) View.GONE else View.VISIBLE
        return START_STICKY
    }

    private fun createOverlay(): Boolean {
        val manager = getSystemService(WindowManager::class.java) ?: return false
        wm = manager
        val frame = FrameLayout(this).apply {
            // 窗口底必须全透明，不然云朵后面衬一块方框
            setBackgroundColor(Color.TRANSPARENT)
        }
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
            setBackgroundColor(Color.TRANSPARENT)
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
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(chatCol)
        }
        chatScroll = scroll
        box.addView(scroll, LinearLayout.LayoutParams(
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
        circleRow.addView(actionButton("◎ 圈选翻译/搜索") {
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
        // 正在听时点外面：停听并恢复唤醒待命，不让麦克风悬着
        if (listening) stopListening()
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

    private var cancelBgNormal: GradientDrawable? = null
    private var cancelBgActive: GradientDrawable? = null
    private var lastCancelActive: Boolean? = null

    private fun updateCancelZone(active: Boolean) {
        if (lastCancelActive == active && cancelZone?.background != null) {
            return
        }
        lastCancelActive = active
        cancelZone?.apply {
            background = if (active) {
                cancelBgActive ?: cancelBg(true).also { cancelBgActive = it }
            } else {
                cancelBgNormal ?: cancelBg(false).also { cancelBgNormal = it }
            }
            val s = if (active) 1.14f else 1f
            scaleX = s; scaleY = s
        }
    }

    private fun hideCancelZone() {
        lastCancelActive = null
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

    // ---------- 长按说话 / 唤醒听一句 ----------
    /** 唤醒命中先弹云朵窗：实时文字进右气泡，不等主界面拉起来。 */
    private fun showWakePanelInternal(partial: String) {
        wakeMode = true
        handler.removeCallbacks(idleRunnable)
        showPanel()
        handler.removeCallbacks(idleRunnable)
        setStatus("小欧在听…")
        setBody("说吧，文字会实时显示，听完自动发。")
        userBubble?.apply {
            text = partial.ifBlank { "小欧小欧 ✓" }
            visibility = View.VISIBLE
        }
        if (partial.isNotBlank()) inputView?.setText(partial)
        scrollChatToBottom()
    }

    private fun updateWakePartialInternal(text: String) {
        if (!wakeMode) return
        if (text.isNotBlank()) {
            userBubble?.apply { this.text = text; visibility = View.VISIBLE }
            inputView?.setText(text)
            inputView?.setSelection(text.length)
            scrollChatToBottom()
        }
    }

    private fun scrollChatToBottom() {
        chatScroll?.post { chatScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    /** 唤醒听完的去向不变：当前选 Muse 就在小窗发，否则交主界面
     *  按当前模型/工具发送，不因为换了窗口就改道。 */
    private fun dispatchWakeFinalInternal(text: String) {
        val clean = text.trim()
        wakeMode = false
        if (clean.isEmpty()) {
            setBody("没听清，再喊「小欧小欧」试一次。")
            WakeService.resumeStandby()
            scheduleIdle()
            return
        }
        userBubble?.apply { this.text = clean; visibility = View.VISIBLE }
        inputView?.setText(clean)
        val store = Store(this)
        if (store.useMuseModel && MuseRelay.isPaired(store)) {
            sendFromPanel()
        } else {
            setStatus("听到了")
            setBody("正在发给 Aperio…")
            runCatching {
                startActivity(Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(MainActivity.EXTRA_WAKE_TEXT, clean))
            }.onFailure {
                setBody("打开 Aperio 失败，这句还在输入框里，点发送发给 Muse 或打开 Aperio 再说。")
                WakeService.resumeStandby()
            }
            handler.postDelayed({
                if (!appForeground && !listening && !sending)
                    showEdge(animated = true)
            }, 900L)
        }
    }

    private fun startListening(wake: Boolean = false, retry: Int = 0) {
        if (sending) return
        wakeMode = wake
        wakeRetryLeft = retry
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            showPanel()
            setBody("还没给麦克风权限。打开 Aperio，在权限页允许麦克风后再说话。")
            if (wake) { wakeMode = false; WakeService.resumeStandby() }
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showPanel()
            setBody("本机没有可用的语音识别服务，先打字吧。")
            if (wake) { wakeMode = false; WakeService.resumeStandby() }
            return
        }
        showPanel()
        handler.removeCallbacks(idleRunnable)
        if (listening) {
            listenGen++
            runCatching { recognizer?.cancel() }
        }
        listening = true
        lastListenPartial = ""
        setStatus(if (wake) "小欧在听…" else "正在听…")
        setBody(if (wake) "说吧，文字会实时显示，听完自动发。"
            else "说吧，听完自动发给 Muse。")
        userBubble?.apply { text = "🎤 正在听…"; visibility = View.VISIBLE }
        scrollChatToBottom()
        val myGen = ++listenGen
        // 复用识别器实例：每轮销毁重建要重新绑定，点说话后迟迟没反应；
        // 只有识别忙才销毁。唤醒确认刚取消的识别也留 250ms 让麦克风释放
        val sr = recognizer ?: try {
            SpeechRecognizer.createSpeechRecognizer(this)
                .also { recognizer = it }
        } catch (_: Exception) {
            listening = false
            setBody("语音识别启动失败，先打字吧。")
            if (wake) { wakeMode = false; WakeService.resumeStandby() }
            scheduleIdle()
            return
        }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                if (myGen != listenGen) return
                listening = false
                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                    runCatching { recognizer?.destroy() }; recognizer = null
                }
                // 临时文字已有了就当结果，不让用户重说
                val partial = lastListenPartial.trim()
                if (partial.isNotEmpty()) {
                    onListenFinal(partial)
                    return
                }
                setStatus("待命")
                setBody(when (error) {
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        "识别要联网，这会儿连不上，先打字吧。"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        "没给麦克风权限，去权限页开启后再说。"
                    else -> "没听清，再点说话试一次。"
                })
                if (wakeMode) { wakeMode = false; WakeService.resumeStandby() }
                scheduleIdle()
            }
            override fun onResults(results: Bundle?) {
                if (myGen != listenGen) return
                listening = false
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                    .ifEmpty { lastListenPartial.trim() }
                onListenFinal(text)
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (myGen != listenGen) return
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                if (text.isNotEmpty() && text != lastListenPartial) {
                    lastListenPartial = text
                    // 实时文字进右气泡，看得见自己说了什么
                    userBubble?.apply {
                        this.text = text; visibility = View.VISIBLE
                    }
                    inputView?.setText(text)
                    inputView?.setSelection(text.length)
                    scrollChatToBottom()
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val start = Runnable {
            if (myGen != listenGen || destroyed) return@Runnable
            runCatching {
                sr.startListening(
                    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                        // 说完停顿约 0.9 秒收尾，不等系统长静默（迟钝感来源）
                        putExtra(RecognizerIntent
                            .EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                            900L)
                        putExtra(RecognizerIntent
                            .EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                            600L)
                        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE,
                            packageName)
                    })
            }.onFailure {
                if (myGen == listenGen) {
                    listening = false
                    setBody("语音识别启动失败，先打字吧。")
                    if (wakeMode) {
                        wakeMode = false; WakeService.resumeStandby()
                    }
                    scheduleIdle()
                }
            }
        }
        if (wake) handler.postDelayed(start, 250L) else start.run()
    }

    private fun onListenFinal(raw: String) {
        var text = raw.trim()
        if (wakeMode) {
            // 用户连着唤醒词一起说时，去掉开头唤醒词只留指令
            text = text.replace(
                Regex("^(小欧|小鸥|小偶|小哦|小喔|晓欧|小欧儿|小欧欧)+" +
                    "[，。！？、,.!? ]*"), "").trim()
            if (text.isEmpty()) {
                if (wakeRetryLeft > 0) {
                    setStatus("小欧在听…")
                    setBody("我在，说吧。")
                    handler.postDelayed(
                        { startListening(wake = true, retry = wakeRetryLeft - 1) },
                        250L)
                } else {
                    wakeMode = false
                    setBody("没听到要办的事，再喊「小欧小欧」试一次。")
                    WakeService.resumeStandby()
                    scheduleIdle()
                }
                return
            }
            dispatchWakeFinalInternal(text)
        } else if (text.isEmpty()) {
            setBody("没听清，再点说话试一次。")
            scheduleIdle()
        } else {
            inputView?.setText(text)
            sendFromPanel()
        }
    }

    private fun stopListening() {
        if (!listening && !wakeMode) return
        listenGen++
        listening = false
        runCatching { recognizer?.cancel() }
        if (wakeMode) {
            wakeMode = false
            WakeService.resumeStandby()
        }
    }

    // ---------- 小窗发送 / 任务状态 ----------
    private fun sendFromPanel() {
        val text = inputView?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty() || sending) return
        val store = Store(this)
        if (!MuseRelay.isPaired(store)) {
            setBody("Muse 还没配对好。打开 Aperio 到设备空间连接 Muse，配对后小窗就能直接发。")
            WakeService.resumeStandby()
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
                WakeService.resumeStandby()
                if (mode != Mode.PANEL && !appForeground) showDot()
                scheduleIdle()
            }
        }.start()
    }

    private val statusStore by lazy { runCatching { Store(this) }.getOrNull() }

    private fun refreshStatus() {
        if (listening || sending) return
        val store = statusStore ?: return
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
        val nowBusy = text.contains("处理中")
        if (orb?.busy != nowBusy) {
            orb?.busy = nowBusy
            orb?.invalidate()
        }
    }

    private fun setStatus(text: String) {
        if (statusView?.text?.toString() != text) statusView?.text = text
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
        if (instance === this) instance = null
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
        @Volatile private var instance: FloatingDotService? = null
        @Volatile private var pendingWakePartial = ""
        private const val ACTION_FOREGROUND = "com.xlm.aperiolite.DOT_FOREGROUND"
        private const val ACTION_WAKE_PANEL = "com.xlm.aperiolite.DOT_WAKE_PANEL"
        private const val ACTION_WAKE_LISTEN = "com.xlm.aperiolite.DOT_WAKE_LISTEN"
        private const val ACTION_WAKE_FINAL = "com.xlm.aperiolite.DOT_WAKE_FINAL"
        private const val EXTRA_WAKE_TEXT = "wake_text"
        private const val EXTRA_FOREGROUND = "foreground"
        const val EXTRA_REOPEN_DOT = "reopen_floating_dot"
        private const val KEY_SIDE_RIGHT = "floating_side_right"
        private const val KEY_ANCHOR_Y = "floating_anchor_y"
        private const val CHANNEL_ID = "ap2_floating_dot"
        private const val NOTIFICATION_ID = 4101

        /** 唤醒命中弹云朵窗。没悬浮窗权限/起不来返回 false，
         *  唤醒服务走原来的全屏通知+主界面兜底，不假装弹了。 */
        fun showWakePanel(ctx: Context, partial: String): Boolean {
            if (android.os.Build.VERSION.SDK_INT >= 23 &&
                !android.provider.Settings.canDrawOverlays(ctx)) return false
            pendingWakePartial = partial
            val inst = instance
            if (inst != null && inst.root != null) {
                if (inst.appForeground) return false
                inst.handler.post {
                    inst.appForeground = false
                    inst.root?.visibility = View.VISIBLE
                    inst.showWakePanelInternal(partial)
                }
                return true
            }
            return runCatching {
                ctx.startService(Intent(ctx, FloatingDotService::class.java)
                    .setAction(ACTION_WAKE_PANEL))
                true
            }.getOrDefault(false)
        }

        /** 唤醒同一轮识别的实时文字刷进云朵窗右气泡。 */
        fun updateWakePartial(ctx: Context, text: String) {
            pendingWakePartial = text
            val inst = instance ?: return
            inst.handler.post { inst.updateWakePartialInternal(text) }
        }

        /** 唤醒只喊了词、没带指令：云朵窗接着听一句。 */
        fun startWakeListening(ctx: Context): Boolean {
            val inst = instance
            if (inst != null && inst.root != null) {
                if (inst.appForeground) return false
                inst.handler.post {
                    inst.appForeground = false
                    inst.root?.visibility = View.VISIBLE
                    inst.startListening(wake = true, retry = 1)
                }
                return true
            }
            return runCatching {
                ctx.startService(Intent(ctx, FloatingDotService::class.java)
                    .setAction(ACTION_WAKE_LISTEN))
                true
            }.getOrDefault(false)
        }

        /** 唤醒同一轮已听完指令：交云朵窗按原去向发送。 */
        fun wakeCommandFinal(ctx: Context, text: String): Boolean {
            pendingWakePartial = text
            val inst = instance
            if (inst != null && inst.root != null) {
                if (inst.appForeground) return false
                inst.handler.post {
                    inst.appForeground = false
                    inst.root?.visibility = View.VISIBLE
                    inst.showWakePanelInternal(text)
                    inst.dispatchWakeFinalInternal(text)
                }
                return true
            }
            return runCatching {
                ctx.startService(Intent(ctx, FloatingDotService::class.java)
                    .setAction(ACTION_WAKE_FINAL)
                    .putExtra(EXTRA_WAKE_TEXT, text))
                true
            }.getOrDefault(false)
        }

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
    // 每帧复用，不在 onDraw 里新建 Paint/Path/RectF/颜色数组造 GC 压力
    private val tmpRect = RectF()
    private val sparklePath = Path()
    private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 70, 90, 120)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val cheekPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 255, 150, 190)
    }
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val busyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(240, 255, 196, 107)
    }
    private val fillColors = intArrayOf(
        Color.argb(165, 205, 238, 255), Color.argb(205, 110, 185, 242),
        Color.argb(180, 255, 195, 225), Color.argb(215, 140, 215, 255))
    private val fillStops = floatArrayOf(0f, 0.42f, 0.72f, 1f)
    private val glowColors = intArrayOf(
        Color.argb(80, 150, 210, 255), Color.argb(36, 255, 180, 220),
        Color.argb(0, 255, 180, 220))
    private val shineColors = intArrayOf(
        Color.argb(220, 255, 255, 255), Color.argb(70, 255, 255, 255),
        Color.argb(0, 255, 255, 255))
    private val flowColors = intArrayOf(
        Color.argb(0, 255, 180, 220), Color.argb(120, 255, 180, 220),
        Color.argb(0, 255, 180, 220))
    private val glowStops = floatArrayOf(0f, 0.6f, 1f)
    private val shineStops = floatArrayOf(0f, 0.45f, 1f)

    /** 云形路径：在 (x,y,w,h) 盒子里用大小圆团+平底拼一朵云。 */
    private fun cloudPath(x: Float, y: Float, w: Float, h: Float): Path {
        path.reset()
        val base = y + h * 0.92f
        // 从左下平底起，逆时针绕云团：左小团→中大团→右团→右下
        path.moveTo(x + w * 0.18f, base)
        tmpRect.set(x, y + h * 0.38f, x + w * 0.42f, base)
        path.arcTo(tmpRect, 90f, 180f, false)                   // 左团
        tmpRect.set(x + w * 0.24f, y, x + w * 0.76f, y + h * 0.88f)
        path.arcTo(tmpRect, 180f, 180f, false)                  // 中大团
        tmpRect.set(x + w * 0.58f, y + h * 0.30f, x + w, base)
        path.arcTo(tmpRect, 180f, 270f, false)                  // 右团绕到底，平底收口
        path.lineTo(x + w * 0.18f, base)
        path.close()
        return path
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        if (!edgeMode) phase = (phase + 0.012f) % 1f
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
            fillColors, fillStops,
            Shader.TileMode.CLAMP
        )
        stroke.color = Color.argb(225, 255, 255, 255)
        stroke.strokeWidth = max(1f, cloudH * 0.045f)
        val cloud = cloudPath(cx0, cy0, cloudW, cloudH)
        // 柔光晕：云后一圈蓝粉光，桌宠陪伴感。半径必须在视图边界内
        // 淡到全透明：以前光晕比窗口大、被窗口矩形硬切，云朵后面
        // 衬出一块半透明方框（2026-12-16 用户截图）。贴边时云心
        // 靠近窗口边，光晕自动收小到看不见，宁可没光晕不要方框
        val glowCx = cx0 + cloudW * 0.5f
        val glowCy = cy0 + cloudH * 0.55f
        val glowR = minOf(glowCx, w - glowCx, glowCy, h - glowCy)
        if (glowR > 2f) {
            shine.shader = RadialGradient(
                glowCx, glowCy, glowR,
                glowColors, glowStops, Shader.TileMode.CLAMP)
            canvas.drawCircle(glowCx, glowCy, glowR, shine)
        }
        canvas.drawPath(cloud, fill)
        // 玻璃高光：云顶一团柔光，裁在云形里
        canvas.save()
        canvas.clipPath(cloud)
        shine.shader = RadialGradient(
            cx0 + cloudW * 0.38f, cy0 + cloudH * 0.22f, cloudW * 0.55f,
            shineColors, shineStops, Shader.TileMode.CLAMP)
        canvas.drawRect(cx0, cy0, cx0 + cloudW, cy0 + cloudH, shine)
        // 底部一抹粉色流光，随 phase 慢慢流动
        shine.shader = LinearGradient(
            cx0 + shift, cy0 + cloudH, cx0 + cloudW + shift, cy0 + cloudH * 0.4f,
            flowColors, null, Shader.TileMode.CLAMP)
        canvas.drawRect(cx0, cy0, cx0 + cloudW, cy0 + cloudH, shine)
        canvas.restore()
        canvas.drawPath(cloud, stroke)
        if (!edgeMode) drawFace(canvas, cx0, cy0, cloudW, cloudH)
        if (busy) {
            val bx = if (edgeMode) w / 2f else cx0 + cloudW * 0.78f
            canvas.drawCircle(bx, cy0 + cloudH * 0.24f,
                max(2f, cloudH * 0.11f), busyPaint)
        }
        // 流光动画只在完整云朵可见时低频刷新；贴边静止，
        // 不为一截云边每 90ms 重绘渐变抢帧耗电
        if (isShown && !edgeMode) postInvalidateDelayed(140)
    }

    /** 桌宠脸：闭眼弯弯 + 粉腮红 + 小嘴 + 星光点缀（预览图同款）。 */
    private fun drawFace(canvas: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val ink = inkPaint.apply { strokeWidth = max(1.2f, h * 0.05f) }
        val eyeY = y + h * 0.58f
        val eyeR = w * 0.055f
        // 两只闭眼：向下弯的小弧
        tmpRect.set(x + w * 0.34f - eyeR, eyeY - eyeR,
            x + w * 0.34f + eyeR, eyeY + eyeR)
        canvas.drawArc(tmpRect, 15f, 150f, false, ink)
        tmpRect.set(x + w * 0.62f - eyeR, eyeY - eyeR,
            x + w * 0.62f + eyeR, eyeY + eyeR)
        canvas.drawArc(tmpRect, 15f, 150f, false, ink)
        // 小嘴
        tmpRect.set(x + w * 0.455f, y + h * 0.60f,
            x + w * 0.505f, y + h * 0.68f)
        canvas.drawArc(tmpRect, 20f, 140f, false, ink)
        // 粉腮红
        tmpRect.set(x + w * 0.20f, y + h * 0.60f,
            x + w * 0.32f, y + h * 0.72f)
        canvas.drawOval(tmpRect, cheekPaint)
        tmpRect.set(x + w * 0.64f, y + h * 0.60f,
            x + w * 0.76f, y + h * 0.72f)
        canvas.drawOval(tmpRect, cheekPaint)
        // 星光：右上和左上各一颗四角星，随流光闪
        val tw = 0.55f + 0.45f * Math.sin(phase * Math.PI * 2).toFloat()
        val star = starPaint.apply {
            color = Color.argb((200 * tw).toInt(), 255, 255, 255)
        }
        fun sparkle(cx: Float, cy: Float, r: Float) {
            val sp = sparklePath.apply { reset() }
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
