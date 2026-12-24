package com.xlm.aperiolite.voice

import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.xlm.aperiolite.core.UiBridge

// 从 WakeService.kt 拆出（2026-12-24 攒批）：待命通知构建与
// 状态文案，以 WakeService 扩展函数形式放同包文件；类内调用点
// 写法不变。所需字段/常量在 WakeService 里改 internal（只读的
// companion 状态仍 private set），逻辑逐字未动。

/** 待命通知统一构建：状态文案怎么变，「暂停唤醒」按钮都在，
 *  不用进应用就能关（麦克风指示点吓人时一键停）。 */
internal fun WakeService.buildStandbyNotice(
        text: String): Notification {
    val open = PendingIntent.getActivity(this, 0,
        UiBridge.mainIntent(this),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val pause = PendingIntent.getService(this, 73,
        Intent(this, WakeService::class.java).setAction(WakeService.ACTION_PAUSE),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    // 重置走前台服务 PendingIntent：服务已被系统杀掉时点它也能拉起
    val resetIntent =
        Intent(this, WakeService::class.java).setAction(WakeService.ACTION_RESET)
    val reset = if (Build.VERSION.SDK_INT >= 26)
        PendingIntent.getForegroundService(this, 76, resetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)
    else PendingIntent.getService(this, 76, resetIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    // 通知文字先报当前状态（待命/确认中/通话让开/暂停到几点），
    // 卡住时一眼看出卡在哪一步，再跟具体说明
    val state = currentStateLabel()
    lastNoticeState = state
    return NotificationCompat.Builder(this, "ap2_wake")
        .setSmallIcon(android.R.drawable.ic_btn_speak_now)
        .setContentTitle("Aperio 待命")
        .setContentText("$state · $text")
        .setContentIntent(open).setOngoing(true)
        .setOnlyAlertOnce(true)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .addAction(android.R.drawable.ic_media_pause, "暂停唤醒", pause)
        .addAction(android.R.drawable.ic_menu_rotate, "重置", reset)
        .build()
}

/** 当前状态一句话（通知栏显示）：待命/确认中/通话让开/暂停到几点。 */
internal fun WakeService.currentStateLabel(): String =
    WakeStandbyLogic.stateLabel(
        running = WakeService.running, checking = checking.get(),
        heldForCall = WakeService.standbyHeldForCall,
        suppressUntil = effectiveSuppressUntil(),
        penaltyUntil = penaltyUntil,
        threadAlive = thread?.isAlive == true,
        sessionHeld = WakeService.sessionHeld(),
        bargeBlocked = WakeService.bargeBlocked,
        now = System.currentTimeMillis())
