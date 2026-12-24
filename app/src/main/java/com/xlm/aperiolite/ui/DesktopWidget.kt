package com.xlm.aperiolite.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.xlm.aperiolite.R
import com.xlm.aperiolite.core.InternalIntent
import com.xlm.aperiolite.core.ServiceGuard
import com.xlm.aperiolite.data.Store

/**
 * 桌面小组件（2026-12-16 重做）：输入文字 / 打开 AP / 说话 / 圈选翻译，
 * 下面一排是用户可编辑的快捷指令（复用侧边栏快捷，前 4 个）。
 * 不要 Muse 按钮（用户明确去掉，还不如直接打开 AP）。
 * 快捷在侧边栏长按编辑/删除/排序，或设置→桌面小组件里改，
 * 保存后自动刷新桌面，不用重新添加小组件。无新依赖，不增包体积。
 *
 * 输入文字：RemoteViews 不支持 EditText，桌面上没法直接打字，
 * 点输入条弹一个小窗（WidgetInputActivity）打字发送，
 * 发完直接进 AP 对话自动发送，和主界面输入框同一条路。
 */
class DesktopWidget : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray
    ) {
        ServiceGuard.guardUnit("DesktopWidget") {
            ids.forEach { id ->
                ServiceGuard.guardUnit("DesktopWidget") {
                    manager.updateAppWidget(id, buildViews(context))
                }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        ServiceGuard.guardUnit("DesktopWidget") {
            onReceiveInner(context, intent)
        }
    }

    private fun onReceiveInner(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_CIRCLE) {
            val (ok, msg) = CircleTranslateService.start(context)
            if (!ok) Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
        if (intent.action == ACTION_WAKE_VOICE) {
            // 小组件说话走底部窗，不拉主界面；没悬浮窗
            // 权限才进主界面并明说
            val shown = FloatingDotService
                .showWakePanel(context, "") &&
                FloatingDotService.startWakeListening(context)
            if (!shown) {
                Toast.makeText(context,
                    WakeLaunchLogic.mainFallbackText(),
                    Toast.LENGTH_LONG).show()
                context.startActivity(InternalIntent.attach(
                    context,
                    Intent(context, MainActivity::class.java))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(MainActivity.EXTRA_WAKE_NO_OVERLAY,
                        true)
                    .putExtra(MainActivity.EXTRA_WAKE_LISTEN,
                        true))
            }
        }
    }

    private fun buildViews(context: Context): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_aperio)
        fun activityIntent(target: Class<*>, request: Int,
                           configure: Intent.() -> Unit = {}): PendingIntent {
            val intent = Intent(context, target)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .apply(configure)
            // 带内部令牌：没令牌 Main 只打开不执行（防外部注入）；
            // 令牌持久存私有 prefs，小组件旧 PendingIntent 不失效
            if (target == MainActivity::class.java)
                InternalIntent.attach(context, intent)
            return PendingIntent.getActivity(
                context, request, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
        }
        // 打开 AP：右上胶囊直达主界面
        views.setOnClickPendingIntent(
            R.id.widget_open,
            activityIntent(MainActivity::class.java, 101))
        // 输入条：弹小窗打字发送
        views.setOnClickPendingIntent(
            R.id.widget_input,
            activityIntent(WidgetInputActivity::class.java, 105))
        views.setOnClickPendingIntent(
            R.id.widget_voice,
            PendingIntent.getBroadcast(
                context, 102,
                Intent(context, DesktopWidget::class.java)
                    .setAction(ACTION_WAKE_VOICE),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE))
        views.setOnClickPendingIntent(
            R.id.widget_circle,
            PendingIntent.getBroadcast(
                context, 103,
                Intent(context, DesktopWidget::class.java)
                    .setAction(ACTION_CIRCLE),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE))

        // 可编辑快捷：侧边栏快捷前 4 个，只显示标题不挤字；
        // 空位点开编辑，不放假入口
        val shortcuts = runCatching { Store(context).loadShortcuts() }
            .getOrDefault(emptyList()).take(4)
        val slotIds = listOf(
            R.id.widget_shortcut_1, R.id.widget_shortcut_2,
            R.id.widget_shortcut_3, R.id.widget_shortcut_4)
        slotIds.forEachIndexed { i, viewId ->
            val sc = shortcuts.getOrNull(i)
            if (sc != null) {
                views.setTextViewText(viewId, sc.title)
                views.setOnClickPendingIntent(
                    viewId,
                    activityIntent(MainActivity::class.java, 110 + i) {
                        putExtra(MainActivity.EXTRA_SHORTCUT_ID, sc.id)
                    })
            } else {
                views.setTextViewText(viewId, "＋ 快捷")
                views.setOnClickPendingIntent(
                    viewId,
                    activityIntent(MainActivity::class.java, 120 + i) {
                        putExtra(MainActivity.EXTRA_EDIT_SHORTCUTS, true)
                    })
            }
        }
        return views
    }

    companion object {
        private const val ACTION_CIRCLE =
            "com.xlm.aperiolite.WIDGET_CIRCLE_TRANSLATE"
        private const val ACTION_WAKE_VOICE =
            "com.xlm.aperiolite.WIDGET_WAKE_VOICE"

        /**
         * 快捷保存后刷新所有桌面小组件。
         * 返回真刷新到的小组件个数；0 = 桌面还没添加，-1 = 刷新失败。
         * 调用方据此据实提示，不假报已刷新。
         */
        fun refresh(context: Context): Int = runCatching {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, DesktopWidget::class.java))
            if (ids.isNotEmpty()) {
                DesktopWidget().onUpdate(context, manager, ids)
            }
            ids.size
        }.getOrDefault(-1)
    }
}

/**
 * 小组件输入小窗：点桌面输入条弹出，打字后发送直接进 AP 自动发。
 * 也能顺手打开 AP 或改说话。半透明底，点卡片外/返回就关，不进最近任务。
 */
class WidgetInputActivity : ComponentActivity() {

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    private fun pill(text: String, primary: Boolean,
                     onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(Color.parseColor("#243447"))
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(18), 0, dp(18), 0)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                if (primary) intArrayOf(
                    Color.parseColor("#BFE2FF"),
                    Color.parseColor("#DCCFF8"),
                    Color.parseColor("#FFD3E6"))
                else intArrayOf(
                    Color.parseColor("#B3FFFFFF"),
                    Color.parseColor("#B3FFFFFF"))
            ).apply {
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.WHITE)
            }
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun openMain(configure: Intent.() -> Unit = {}) {
        startActivity(InternalIntent.attach(this,
            Intent(this, MainActivity::class.java))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply(configure))
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DisplayRefresh.applyTo(this)
        val ink = Color.parseColor("#243447")

        val input = EditText(this).apply {
            hint = "输入文字…"
            setHintTextColor(Color.parseColor("#7A8CA3"))
            setTextColor(ink)
            textSize = 16f
            maxLines = 4
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6FFFFFF"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.WHITE)
            }
        }
        fun send() {
            val text = input.text?.toString()?.trim().orEmpty()
            if (text.isEmpty()) {
                Toast.makeText(this, "先输入文字", Toast.LENGTH_SHORT)
                    .show()
                return
            }
            // 发送走底部窗办完，不拉主界面；没悬浮窗权限
            // 才进主界面并明说
            val shown = FloatingDotService
                .showWakePanel(this, text) &&
                FloatingDotService.wakeCommandFinal(this, text)
            if (shown) finish()
            else {
                Toast.makeText(this,
                    WakeLaunchLogic.mainFallbackText(),
                    Toast.LENGTH_LONG).show()
                openMain {
                    putExtra(MainActivity.EXTRA_WAKE_NO_OVERLAY,
                        true)
                    putExtra(MainActivity.EXTRA_WAKE_TEXT, text)
                }
            }
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                send(); true
            } else false
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    Color.parseColor("#F2F9FF"),
                    Color.parseColor("#D8ECFF"),
                    Color.parseColor("#FFE3F0"))
            ).apply {
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.WHITE)
            }
            isClickable = true
            addView(TextView(this@WidgetInputActivity).apply {
                text = "☁  发给 Aperio"
                textSize = 16f
                setTextColor(ink)
                paint.isFakeBoldText = true
                includeFontPadding = false
            })
            addView(input, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) })
            addView(LinearLayout(this@WidgetInputActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(pill("打开 AP", false) { openMain() },
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)))
                addView(pill("🎙 说话", false) {
                    val shown = FloatingDotService
                        .showWakePanel(this@WidgetInputActivity,
                            "") &&
                        FloatingDotService.startWakeListening(
                            this@WidgetInputActivity)
                    if (shown) finish()
                    else {
                        Toast.makeText(this@WidgetInputActivity,
                            WakeLaunchLogic.mainFallbackText(),
                            Toast.LENGTH_LONG).show()
                        openMain {
                            putExtra(MainActivity
                                .EXTRA_WAKE_NO_OVERLAY, true)
                            putExtra(MainActivity
                                .EXTRA_WAKE_LISTEN, true)
                        }
                    }
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)
                ).apply { marginStart = dp(8) })
                addView(android.view.View(this@WidgetInputActivity),
                    LinearLayout.LayoutParams(0, 1, 1f))
                addView(pill("发送", true) { send() },
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)))
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) })
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setBackgroundColor(Color.parseColor("#33000000"))
            isClickable = true
            setOnClickListener { finish() }
            addView(card, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        setContentView(root)

        // 一打开就聚焦并弹键盘，直接打字
        input.requestFocus()
        window.setSoftInputMode(
            android.view.WindowManager.LayoutParams
                .SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                android.view.WindowManager.LayoutParams
                    .SOFT_INPUT_ADJUST_RESIZE)
        input.post {
            (getSystemService(INPUT_METHOD_SERVICE)
                as? InputMethodManager)
                ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }
}
