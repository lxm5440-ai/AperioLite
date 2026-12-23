package com.xlm.aperiolite.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.InternalIntent

/**
 * 后台任务状态记账+常驻通知（从 FloatingDotService companion
 * 拆出，AP 技术点2 本地攒批）：主界面任务与悬浮窗自有任务分开
 * 记账，任一在跑通知就在、带停止动作，空闲取消。状态仍是
 * 进程内单份（原 companion 字段整块搬来，语义不变）；光点
 * 停止钮刷新由调用方以 refreshPill 回调传入，不静态拖住服务。
 */
internal object FloatingTaskNotification {
    const val ACTION_STOP_TASK = "com.xlm.aperiolite.DOT_STOP_TASK"

    /** 通知文案判定（纯逻辑，可单测）：主任务优先，空标签给默认。 */
    fun labelFor(external: Boolean, externalLabel: String,
                 own: Boolean): String = when {
        // 通知只说人话：直达标注内部标记不进通知栏
        external -> com.xlm.aperiolite.data.FakeToolCallGuard
            .stripDirectLabels(externalLabel).trim()
            .ifBlank { "任务运行中…" }
        own -> "悬浮窗任务运行中…"
        else -> ""
    }

    /** 调主界面注册的停止回调（与主界面停止钮同一函数）。 */
    fun stopExternal() { onStopExternalTask?.invoke() }
    // 任务运行状态分开记账：主界面任务（busy 上报）与
    // 悬浮窗自有任务（sending 轮询），任一在跑就显示
    // 停止钮+后台任务通知，空闲全藏/取消
    @Volatile var externalTaskRunning = false
    @Volatile private var externalTaskLabel = ""
    @Volatile private var onStopExternalTask: (() -> Unit)? = null
    @Volatile private var ownTaskRunning = false
    @Volatile private var lastTaskNotifKey = ""
    private const val TASK_CHANNEL_ID = "ap2_task"
    // 与唤醒前台服务通知 4102 分开：同 ID 时任务通知会顶掉/
    // 取消前台服务通知，ROM 可能杀服务（2026-12-23 崩溃审计）。
    private const val TASK_NOTIFICATION_ID = 4103

    /**
     * 主界面上报任务状态：busy 变 true 注册停止回调
     * （与主界面停止钮同一函数），变 false 注销并收通知。
     * 界面销毁时也要报 false，不静态拖住已销毁界面。
     */
    fun report(ctx: Context, running: Boolean,
                        label: String, onStop: (() -> Unit)?,
                   refreshPill: () -> Unit) {
        externalTaskRunning = running
        externalTaskLabel = if (running) label else ""
        onStopExternalTask = if (running) onStop else null
        syncTaskNotification(ctx)
        refreshPill()
    }

    /** 悬浮窗自有任务状态（服务轮询同步，销毁时清）。 */
    fun setOwn(ctx: Context, running: Boolean) {
        if (ownTaskRunning == running) return
        ownTaskRunning = running
        syncTaskNotification(ctx)
    }

    /**
     * 后台任务通知：任务运行期间常驻（低重要性、不响），
     * 带「停止」动作直达停止令牌/主界面回调；空闲取消，
     * 不留僵尸通知。状态没变不重复 notify 刷通知栏。
     */
    private fun syncTaskNotification(ctx: Context) {
        val running = externalTaskRunning || ownTaskRunning
        val label = labelFor(externalTaskRunning,
            externalTaskLabel, ownTaskRunning)
        val key = if (running) "run:$label" else "idle"
        if (key == lastTaskNotifKey) return
        lastTaskNotifKey = key
        val app = ctx.applicationContext
        val manager = app.getSystemService(
            NotificationManager::class.java) ?: return
        if (!running) {
            runCatching { manager.cancel(TASK_NOTIFICATION_ID) }.onFailure { AppLog.swallowed("FloatingTaskNotification", it) }
            return
        }
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(
                TASK_CHANNEL_ID, "Aperio 任务",
                NotificationManager.IMPORTANCE_LOW).apply {
                description = "任务运行中可从通知栏停止"
            })
        }
        val openIntent = PendingIntent.getActivity(
            app, 43,
            InternalIntent.attach(app,
                Intent(app, MainActivity::class.java))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)
        val stopIntent = PendingIntent.getService(
            app, 44,
            Intent(app, FloatingDotService::class.java)
                .setAction(ACTION_STOP_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(app, TASK_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(app)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Aperio 任务运行中")
            .setContentText(label.take(80))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "停止", stopIntent)
            .build()
        runCatching {
            manager.notify(TASK_NOTIFICATION_ID, notification)
        }.onFailure { AppLog.swallowed("FloatingTaskNotification", it) }
    }
}
