package com.xlm.aperiolite.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import android.widget.Toast
import com.xlm.aperiolite.R
import com.xlm.aperiolite.data.Store

/**
 * 桌面小组件：云朵 Aperio + 说话/圈选翻译/Muse 网页固定入口，
 * 下面一排是用户可编辑的快捷指令（复用侧边栏快捷，前 4 个）。
 * 快捷在侧边栏长按编辑/删除/排序，或设置→桌面小组件里改，
 * 保存后自动刷新桌面，不用重新添加小组件。无新依赖，不增包体积。
 */
class DesktopWidget : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray
    ) {
        ids.forEach { id -> manager.updateAppWidget(id, buildViews(context)) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_CIRCLE) {
            val (ok, msg) = CircleTranslateService.start(context)
            if (!ok) Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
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
            return PendingIntent.getActivity(
                context, request, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
        }
        views.setOnClickPendingIntent(
            R.id.widget_header,
            activityIntent(MainActivity::class.java, 101))
        views.setOnClickPendingIntent(
            R.id.widget_voice,
            activityIntent(MainActivity::class.java, 102) {
                putExtra(MainActivity.EXTRA_WAKE_LISTEN, true)
            })
        views.setOnClickPendingIntent(
            R.id.widget_circle,
            PendingIntent.getBroadcast(
                context, 103,
                Intent(context, DesktopWidget::class.java)
                    .setAction(ACTION_CIRCLE),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE))
        views.setOnClickPendingIntent(
            R.id.widget_muse,
            activityIntent(MuseBrowserActivity::class.java, 104))

        // 可编辑快捷：侧边栏快捷前 4 个；空位点开编辑，不放假入口
        val shortcuts = runCatching { Store(context).loadShortcuts() }
            .getOrDefault(emptyList()).take(4)
        val slotIds = listOf(
            R.id.widget_shortcut_1, R.id.widget_shortcut_2,
            R.id.widget_shortcut_3, R.id.widget_shortcut_4)
        slotIds.forEachIndexed { i, viewId ->
            val sc = shortcuts.getOrNull(i)
            if (sc != null) {
                val icon = when (sc.kind) {
                    "app" -> sc.title.take(1)
                    "script" -> "▦"
                    else -> "⌘"
                }
                views.setTextViewText(viewId, icon + " " + sc.title)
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
        views.setTextViewText(
            R.id.widget_hint,
            if (shortcuts.isEmpty()) "点 ＋ 快捷添加，侧边栏长按可编辑"
            else "快捷在侧边栏长按编辑 · 前 4 个上桌面")
        return views
    }

    companion object {
        private const val ACTION_CIRCLE =
            "com.xlm.aperiolite.WIDGET_CIRCLE_TRANSLATE"

        /** 快捷保存后刷新所有桌面小组件，没添加时静默跳过。 */
        fun refresh(context: Context) {
            runCatching {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(
                    ComponentName(context, DesktopWidget::class.java))
                if (ids.isNotEmpty()) {
                    DesktopWidget().onUpdate(context, manager, ids)
                }
            }
        }
    }
}
