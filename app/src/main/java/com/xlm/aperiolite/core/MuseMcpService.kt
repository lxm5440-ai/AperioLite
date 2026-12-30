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
import com.xlm.aperiolite.tools.MuseMcpServer
import com.xlm.aperiolite.tools.MuseMcpTokenStore
import com.xlm.aperiolite.tools.MuseMcpTsnetBridge
import com.xlm.aperiolite.tools.MuseMcpTunnel

/**
 * Foreground service hosting the standalone inbound [MuseMcpServer] on 127.0.0.1:18790.
 *
 * Completely isolated from [NodeService] / [NodeServer] (port 8765) so LAN device link
 * and PC pairing are never affected. Disabled by default and never auto-restarts after
 * process kill (START_NOT_STICKY).
 */
class MuseMcpService : Service() {

    @Volatile private var hosting = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        ServiceGuard.guard("MuseMcpService", START_NOT_STICKY) {
            onStartCommandInner(intent)
        }

    private fun onStartCommandInner(intent: Intent?): Int {
        val ok = ServiceGuard.startForegroundGuarded(
            this, "MuseMcpService", NOTIFICATION_ID, buildNotice(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        if (intent?.action == ACTION_STOP) {
            ServiceGuard.guardUnit("MuseMcpService") {
                MuseMcpTokenStore.setEnabled(this, false)
                MuseMcpTsnetBridge.stop()
                MuseMcpServer.stop()
            }
            ServiceGuard.stopForegroundGuarded(this, "MuseMcpService")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!MuseMcpServer.running || !MuseMcpTokenStore.state(this).enabled) {
            ServiceGuard.stopForegroundGuarded(this, "MuseMcpService")
            stopSelf()
            return START_NOT_STICKY
        }
        MuseMcpServer.onStateChanged = { refreshOrStop() }
        if (!ok) {
            MuseMcpServer.onStateChanged = null
            stopSelf()
            return START_NOT_STICKY
        }
        hosting = true
        return START_NOT_STICKY
    }

    private fun refreshOrStop() {
        if (!MuseMcpServer.running) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                .onFailure { AppLog.swallowed("MuseMcpService", it) }
            stopSelf()
            return
        }
        if (!hosting) return
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildNotice())
        }.onFailure { AppLog.swallowed("MuseMcpService", it) }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        ServiceGuard.guardUnit("MuseMcpService") {
            if (hosting && MuseMcpServer.running) { MuseMcpTsnetBridge.stop(); MuseMcpServer.stop() }
        }
        stopSelf()
        ServiceGuard.guardUnit("MuseMcpService") { super.onTaskRemoved(rootIntent) }
    }

    override fun onDestroy() {
        MuseMcpServer.onStateChanged = null
        val wasHosting = hosting
        hosting = false
        ServiceGuard.guardUnit("MuseMcpService") {
            if (wasHosting && MuseMcpServer.running) { MuseMcpTsnetBridge.stop(); MuseMcpServer.stop() }
        }
        ServiceGuard.guardUnit("MuseMcpService") { super.onDestroy() }
    }

    private fun buildNotice(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "AP MCP 服务", NotificationManager.IMPORTANCE_LOW
                ).apply { description = "独立 MCP 服务（127.0.0.1:${MuseMcpServer.PORT}），可从通知停止" }
            )
        }
        val open = PendingIntent.getActivity(
            this, NOTIFICATION_ID,
            Intent().setClassName(packageName, "com.xlm.aperiolite.ui.MainActivity")
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, NOTIFICATION_ID + 1,
            Intent(this, MuseMcpService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val tunnel = MuseMcpTunnel.status(this, MuseMcpServer.running)
        val text = if (tunnel.tunnelConfigured) {
            "本地 ${MuseMcpTunnel.LOCAL_HOST}:${MuseMcpTunnel.LOCAL_PORT} · 公网 HTTPS 入口已配置。"
        } else {
            "本地 ${MuseMcpTunnel.LOCAL_HOST}:${MuseMcpTunnel.LOCAL_PORT} · 待配置 Tailscale Funnel HTTPS。"
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Aperio MCP 服务已开启")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stop)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "ap2_muse_mcp_server"
        private const val NOTIFICATION_ID = 18790
        private const val ACTION_STOP = "com.xlm.aperiolite.MUSE_MCP_STOP"

        fun isRunning(): Boolean = MuseMcpServer.running

        fun start(ctx: Context): String {
            val app = ctx.applicationContext
            val tokenState = MuseMcpTokenStore.state(app)
            if (!tokenState.hasToken) {
                val created = MuseMcpTokenStore.revealOrCreate(app)
                    ?: return "访问令牌生成失败，无法启动 MCP 服务"
                if (created.isBlank()) return "访问令牌生成失败，无法启动 MCP 服务"
            }
            if (!MuseMcpTokenStore.setEnabled(app, true)) {
                return "无法启用 MCP 服务状态"
            }
            val msg = MuseMcpServer.start(app)
            if (!MuseMcpServer.running) {
                MuseMcpTokenStore.setEnabled(app, false)
                return msg
            }
            MuseMcpTsnetBridge.start(app, MuseMcpServer.PORT)
            val intent = Intent(app, MuseMcpService::class.java)
            val launched = runCatching {
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent)
                else app.startService(intent)
            }.isSuccess
            return if (launched) msg else "$msg（前台保活未拉起，切后台可能被系统回收）"
        }

        fun stop(ctx: Context) {
            val app = ctx.applicationContext
            MuseMcpTokenStore.setEnabled(app, false)
            MuseMcpTsnetBridge.stop()
            MuseMcpServer.stop()
            runCatching { app.stopService(Intent(app, MuseMcpService::class.java)) }
                .onFailure { AppLog.swallowed("MuseMcpService", it) }
        }
    }
}
