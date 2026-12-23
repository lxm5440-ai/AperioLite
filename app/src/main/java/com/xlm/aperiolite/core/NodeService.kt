package com.xlm.aperiolite.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * 节点前台服务：承载 [NodeServer] 常驻。
 * 以前节点只靠普通常驻通知，切后台进程被系统清掉就悄悄断了；
 * 现在开节点同时拉前台服务（dataSync 类型），通知带「停止」，
 * 地址变了刷新通知，节点意外失效服务自停并保留失效通知。
 * 启停入口给界面层：[start]/[stop]/[isRunning]，
 * 返回文案与原来 NodeServer.start 一致，界面换调用对象即可。
 */
class NodeService : Service() {

    @Volatile private var hosting = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int,
                                startId: Int): Int =
        ServiceGuard.guard("NodeService", START_NOT_STICKY) {
            onStartCommandInner(intent)
        }

    private fun onStartCommandInner(intent: Intent?): Int {
        instance = this
        // 先真进前台再走停止/没跑起来早退：被
        // startForegroundService 拉起却没调 startForeground
        // 就 stopSelf，系统到点抛 DidNotStartInTime 崩进程
        val ok = ServiceGuard.startForegroundGuarded(
            this, "NodeService", NOTIFICATION_ID, buildNotice(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (intent?.action == ACTION_STOP) {
            ServiceGuard.guardUnit("NodeService") {
                NodeServer.stop()
            }
            ServiceGuard.stopForegroundGuarded(this, "NodeService")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!NodeServer.running) {
            // 节点没真起来（没局域网/端口占用）不硬撑前台服务假装常驻
            ServiceGuard.stopForegroundGuarded(this, "NodeService")
            stopSelf()
            return START_NOT_STICKY
        }
        NodeServer.onHostedStateChanged = { refreshOrStop() }
        NodeServer.setHostedByService(true)
        if (!ok) {
            // 个别 ROM 不给前台服务：节点本身继续跑（退回普通常驻
            // 通知），不因为保活失败把用户刚开的节点关掉
            NodeServer.setHostedByService(false)
            NodeServer.onHostedStateChanged = null
            stopSelf()
            return START_NOT_STICKY
        }
        hosting = true
        // 不粘性重启：进程被杀后系统别自己把节点服务拉回来
        // （节点监听要用户明确开启，重启后 NodeServer 也没跑）
        return START_NOT_STICKY
    }

    /** NodeServer 状态变化：还活着刷新地址通知，停了/失效了自停。 */
    private fun refreshOrStop() {
        if (!NodeServer.running) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }.onFailure { AppLog.swallowed("NodeService", it) }
            stopSelf()
            return
        }
        if (!hosting) return
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildNotice())
        }.onFailure { AppLog.swallowed("NodeService", it) }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户划掉应用：节点一并停，不留没人管的监听
        ServiceGuard.guardUnit("NodeService") {
            if (hosting && NodeServer.running) NodeServer.stop()
        }
        stopSelf()
        ServiceGuard.guardUnit("NodeService") {
            super.onTaskRemoved(rootIntent)
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        NodeServer.onHostedStateChanged = null
        NodeServer.setHostedByService(false)
        // 服务被系统回收/用户划掉时节点一并停，不留没通知的监听
        val wasHosting = hosting
        hosting = false
        ServiceGuard.guardUnit("NodeService") {
            if (wasHosting && NodeServer.running) NodeServer.stop()
        }
        ServiceGuard.guardUnit("NodeService") { super.onDestroy() }
    }

    private fun buildNotice(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager?.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "节点服务", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "节点服务常驻，可从通知停止" })
        }
        // 点通知回应用（用类名不 import ui，避免 core->ui 耦合）
        val open = PendingIntent.getActivity(
            this, NOTIFICATION_ID,
            Intent().setClassName(packageName,
                "com.xlm.aperiolite.ui.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, NOTIFICATION_ID + 1,
            Intent(this, NodeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)
        val addrs = NodeServer.lanAddresses().joinToString("、")
            .ifEmpty { "局域网地址待确认" }
        val text = "端口 " + NodeServer.PORT + " · 局域网 " + addrs +
            "。用完点停止或在设备空间关闭。"
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Aperio 节点服务已开启")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                "停止", stop)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "ap2_node_server"
        private const val NOTIFICATION_ID = 8766
        private const val ACTION_STOP = "com.xlm.aperiolite.NODE_STOP"

        @Volatile private var instance: NodeService? = null

        fun isRunning(): Boolean = NodeServer.running

        /**
         * 开节点 + 拉前台服务托管。先同步真开 NodeServer
         * （绑定失败立刻明说，文案同旧入口），成功才拉服务；
         * 服务没拉起节点仍开着，但明说保活没成。
         */
        fun start(ctx: Context): String {
            val msg = NodeServer.start(ctx)
            if (!NodeServer.running) return msg
            val intent = Intent(ctx, NodeService::class.java)
            val launched = runCatching {
                if (Build.VERSION.SDK_INT >= 26) {
                    ctx.startForegroundService(intent)
                } else ctx.startService(intent)
            }.isSuccess
            return if (launched) msg
            else msg + "（前台保活没拉起，切后台可能被系统清掉）"
        }

        /** 停节点 + 撤前台服务。通知栏「停止」走同一条。 */
        fun stop(ctx: Context) {
            NodeServer.stop()
            runCatching {
                ctx.stopService(Intent(ctx, NodeService::class.java))
            }.onFailure { AppLog.swallowed("NodeService", it) }
        }
    }
}
