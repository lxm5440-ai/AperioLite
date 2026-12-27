package com.xlm.aperiolite.ui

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
 * Keeps the dedicated :browser_general process important while an already
 * running WebView automation job is in the background. The WebView itself
 * remains owned by GeneralBrowserActivity; this service does not create a
 * second WebView or claim to survive Activity destruction.
 */
class BrowserAutomationKeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        createChannel()
        val openBrowser = PendingIntent.getActivity(
            this,
            7302,
            Intent(this, GeneralBrowserActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Aperio 网页任务正在后台运行")
            .setContentText("网页操作仍在继续；点击可打开当前浏览器")
            .setContentIntent(openBrowser)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "网页后台任务",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = "网页自动化在后台运行时显示" }
            )
        }
    }

    companion object {
        private const val CHANNEL_ID = "browser_automation_background"
        private const val NOTIFICATION_ID = 7301
        private const val ACTION_STOP = "com.xlm.aperiolite.action.STOP_BROWSER_KEEPALIVE"

        fun start(context: Context): Boolean = runCatching {
            val intent = Intent(context, BrowserAutomationKeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
            true
        }.getOrDefault(false)

        fun stop(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, BrowserAutomationKeepAliveService::class.java)
                        .setAction(ACTION_STOP)
                )
            }
        }
    }
}
