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
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.ServiceGuard
import com.xlm.aperiolite.ui.MainActivity

/** 多久没界面心跳算保活孤儿：远大于 5 分钟静默自动挂断。 */
internal const val CALL_STALE_ALIVE_MS = 30 * 60_000L

/** 纯判定：没心跳记录（0）不算超时，刚启动别误杀。 */
internal fun callAliveStale(lastAliveAt: Long, now: Long): Boolean =
    lastAliveAt > 0L && now - lastAliveAt > CALL_STALE_ALIVE_MS

/**
 * 通话保活：用户切到别的应用边找边问时，麦克风识别、播报和模型请求
 * 还在主界面对象里跑；没有前台服务，系统很容易把进程当后台应用清掉。
 * 这里只负责前台麦克风服务和通知栏挂断，不自己录音、不自己截屏。
 */
class CallKeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int,
                                startId: Int): Int =
        ServiceGuard.guard("CallKeepAliveService",
            START_NOT_STICKY) {
            onStartCommandInner(intent)
        }

    private fun onStartCommandInner(intent: Intent?): Int {
        // 先真进前台再走任何早退分支：被 startForegroundService
        // 拉起却没调 startForeground 就 stopSelf，系统到点抛
        // ForegroundServiceDidNotStartInTime 直接崩进程
        // （无通话自停/挂断分支以前正是这样裸退）。
        screenOn = intent?.getBooleanExtra(EXTRA_SCREEN_ON,
            screenOn) ?: screenOn
        status = intent?.getStringExtra(EXTRA_STATUS)
            ?.takeIf { it.isNotBlank() } ?: status
        val foregroundOk = ServiceGuard.startForegroundGuarded(
            this, "CallKeepAliveService", NOTIFICATION_ID,
            buildNotice(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        if (!foregroundOk) {
            // 个别 ROM 不给麦克风前台服务时不拖垮通话：主界面里
            // 仍能聊，切后台可能被系统清掉。立刻停服，不挂着
            // 等系统到点崩进程。
            logFailure("start_foreground_failed")
            stopSelf()
            return START_NOT_STICKY
        }
        // 无通话自停：进程被杀后系统重启服务（intent 为空）或
        // 通话已挂断后迟到的启动，onHangup 已不在，说明没有
        // 真通话在跑——立刻停，不挂着麦克风前台服务不走
        if (intent?.action != ACTION_HANGUP &&
            (intent == null || onHangup == null)) {
            ServiceGuard.stopForegroundGuarded(this,
                "CallKeepAliveService")
            stopSelf()
            return START_NOT_STICKY
        }
        instance = this
        lastAliveAt = System.currentTimeMillis()
        scheduleAliveCheck()
        if (intent?.action == ACTION_HANGUP) {
            CallBargeIn.release(this, bargeToken)
            val cb = onHangup
            onHangup = null
            // 回调不在（通话已结束）也把待命叫回来，
            // 不留通话让开标志挂着二次唤不醒
            if (cb == null) WakeService.releaseStandbyForCall(this)
            runCatching { cb?.invoke() }
                .onFailure { logFailure("hangup_callback_failed", it) }
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }.onFailure { AppLog.swallowed("CallKeepAliveService", it) }
            stopSelf()
            return START_NOT_STICKY
        }
        // 通话音频模式+打断监听：生成/播报中说话立刻停播转听。
        // 按令牌持有：主界面也持有一份（provider/handler 在它
        // 那边），这边释放不掐主界面的，全部释放才停监听
        CallBargeIn.acquire(this, bargeToken, callMode = true)
        // 不 sticky：进程死了通话对象也没了，重启保活只会
        // 挂一个没通话的麦克风前台服务
        return START_NOT_STICKY
    }

    private val aliveHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    private val aliveCheck = Runnable {
        ServiceGuard.guardUnit("CallKeepAliveService") {
            aliveCheckInner()
        }
    }

    private fun aliveCheckInner() {
        // 通话对象没了（挂断回调被清）就自停，不等界面来 stop；
        // 插话持有+待命让开一并放，不留麦克风前台服务
        if (onHangup == null) {
            CallBargeIn.release(this, bargeToken)
            WakeService.releaseStandbyForCall(this)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }.onFailure { AppLog.swallowed("CallKeepAliveService", it) }
            stopSelf()
        } else if (callAliveStale(lastAliveAt,
                System.currentTimeMillis())) {
            // 界面长时间没再 update（状态同步）多半是界面已被
            // 销毁、只剩保活孤儿挂着麦克风前台服务：清掉挂断
            // 回调免得 isCallActive 假报通话中，再自停。超时
            // 取 30 分钟远大于静默自动挂断的 5 分钟，真通话
            // 每轮听/想/说都会 update，不会误杀。
            logFailure("alive_stale_self_stop")
            onHangup = null
            CallBargeIn.release(this, bargeToken)
            // 保活孤儿自停也要把待命叫回来并撤前台服务，
            // 不留麦克风前台服务和通话让开标志挂着
            WakeService.releaseStandbyForCall(this)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }.onFailure { AppLog.swallowed("CallKeepAliveService", it) }
            stopSelf()
        } else scheduleAliveCheck()
    }

    private fun scheduleAliveCheck() {
        aliveHandler.removeCallbacks(aliveCheck)
        aliveHandler.postDelayed(aliveCheck, 60_000L)
    }

    override fun onDestroy() {
        ServiceGuard.guardUnit("CallKeepAliveService") {
            CallBargeIn.release(this, bargeToken)
            // 没真通话才放待命：系统单杀保活服务、主界面
            // 通话还在时放待命会回来和通话双开占麦
            if (onHangup == null)
                WakeService.releaseStandbyForCall(this)
        }
        aliveHandler.removeCallbacks(aliveCheck)
        if (instance === this) instance = null
        ServiceGuard.guardUnit("CallKeepAliveService") {
            super.onDestroy()
        }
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
            .setContentText(com.xlm.aperiolite.data.FakeToolCallGuard
                .stripDirectLabels(status).trim()
                .ifBlank { "一直听，5 分钟没声音自动挂断" })
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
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

        // 打断监听持有令牌（进程级一份，保活服务重建不换）
        private val bargeToken = Any()
        @Volatile private var instance: CallKeepAliveService? = null
        @Volatile private var onHangup: (() -> Unit)? = null
        @Volatile private var screenOn = false
        @Volatile private var status = ""
        // 界面最近一次 start/update 的时刻，aliveCheck 超时自检用
        @Volatile private var lastAliveAt = 0L

        // 失败日志节流：同事件 60 秒最多一条，只记事件名/异常
        // 类名，不记通话状态文案等正文
        private val logLock = Any()
        private val lastLogAt = HashMap<String, Long>()

        private fun logFailure(event: String, error: Throwable? = null) {
            val now = System.currentTimeMillis()
            synchronized(logLock) {
                if (now - (lastLogAt[event] ?: 0L) < 60_000L) return
                lastLogAt[event] = now
            }
            AppLog.log("通话保活", "event=" + event +
                (error?.let { " error=" + it.javaClass.simpleName } ?: ""))
        }

        /** 真通话在不在：挂断回调还在就是通话没结束。
         *  唤醒待命靠它区分「真让开」和「卡住的让开残留」。 */
        fun isCallActive(): Boolean = onHangup != null

        fun start(ctx: Context, screenOn: Boolean, status: String,
                  onHangup: () -> Unit) {
            this.onHangup = onHangup
            this.screenOn = screenOn
            this.status = status
            lastAliveAt = System.currentTimeMillis()
            val intent = Intent(ctx, CallKeepAliveService::class.java)
                .putExtra(EXTRA_SCREEN_ON, screenOn)
                .putExtra(EXTRA_STATUS, status)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) {
                    ctx.startForegroundService(intent)
                } else ctx.startService(intent)
            }.onFailure { logFailure("service_start_failed", it) }
        }

        fun update(ctx: Context, screenOn: Boolean, status: String) {
            this.screenOn = screenOn
            this.status = status
            // 已在跑就直接刷新通知，不反复 startForegroundService 抢时序；
            // 没跑起来（被 ROM 拦过）也不在这里硬拉，免得后台启动被拒刷日志。
            lastAliveAt = System.currentTimeMillis()
            val inst = instance ?: return
            runCatching {
                inst.getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIFICATION_ID, inst.buildNotice())
            }.onFailure { logFailure("notice_update_failed", it) }
        }

        fun stop(ctx: Context) {
            CallBargeIn.release(ctx, bargeToken)
            onHangup = null
            runCatching {
                ctx.stopService(Intent(ctx, CallKeepAliveService::class.java))
            }.onFailure { AppLog.swallowed("CallKeepAliveService", it) }
        }
    }
}
