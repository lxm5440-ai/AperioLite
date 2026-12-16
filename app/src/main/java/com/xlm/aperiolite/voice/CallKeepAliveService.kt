package com.xlm.aperiolite.voice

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
import com.xlm.aperiolite.ui.MainActivity

/**
 * 通话保活：用户切到别的应用边找边问时，麦克风识别、播报和模型请求
 * 还在主界面对象里跑；没有前台服务，系统很容易把进程当后台应用清掉。
 * 这里只负责前台麦克风服务和通知栏挂断，不自己录音、不自己截屏。
 */
class CallKeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        if (intent?.action == ACTION_HANGUP) {
            val cb = onHangup
            onHangup = null
            runCatching { cb?.invoke() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        screenOn = intent?.getBooleanExtra(EXTRA_SCREEN_ON, screenOn) ?: screenOn
        status = intent?.getStringExtra(EXTRA_STATUS)?.takeIf { it.isNotBlank() }
            ?: status
        val notice = buildNotice()
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notice,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, notice)
            }
        }.onFailure {
            // 个别 ROM 不给麦克风前台服务时不拖垮通话：主界面里仍能聊，
            // 切后台可能被系统清掉，状态文案会由主界面照常显示。
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun buildNotice(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager?.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "Aperio 通话", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "通话中保持麦克风和看屏可用" })
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val hangup = PendingIntent.getService(
            this, 1,
            Intent(this, CallKeepAliveService::class.java)
                .setAction(ACTION_HANGUP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val title = if (screenOn) "Aperio 通话中 · 看屏开" else "Aperio 通话中"
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(status.ifBlank { "一直听，5 分钟没声音自动挂断" })
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                "挂断", hangup)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "ap2_call"
        private const val NOTIFICATION_ID = 4201
        private const val ACTION_HANGUP = "com.xlm.aperiolite.CALL_HANGUP"
        private const val EXTRA_SCREEN_ON = "screen_on"
        private const val EXTRA_STATUS = "status"

        @Volatile private var instance: CallKeepAliveService? = null
        @Volatile private var onHangup: (() -> Unit)? = null
        @Volatile private var screenOn = false
        @Volatile private var status = ""

        fun start(ctx: Context, screenOn: Boolean, status: String,
                  onHangup: () -> Unit) {
            this.onHangup = onHangup
            this.screenOn = screenOn
            this.status = status
            val intent = Intent(ctx, CallKeepAliveService::class.java)
                .putExtra(EXTRA_SCREEN_ON, screenOn)
                .putExtra(EXTRA_STATUS, status)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) {
                    ctx.startForegroundService(intent)
                } else ctx.startService(intent)
            }
        }

        fun update(ctx: Context, screenOn: Boolean, status: String) {
            this.screenOn = screenOn
            this.status = status
            // 已在跑就直接刷新通知，不反复 startForegroundService 抢时序；
            // 没跑起来（被 ROM 拦过）也不在这里硬拉，免得后台启动被拒刷日志。
            val inst = instance ?: return
            runCatching {
                inst.getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIFICATION_ID, inst.buildNotice())
            }
        }

        fun stop(ctx: Context) {
            onHangup = null
            runCatching {
                ctx.stopService(Intent(ctx, CallKeepAliveService::class.java))
            }
        }
    }
}
