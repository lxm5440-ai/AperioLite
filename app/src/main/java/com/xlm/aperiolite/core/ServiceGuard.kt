package com.xlm.aperiolite.core

import android.app.Notification
import android.app.Service
import android.content.Context
import android.os.Build
import android.view.View
import android.view.WindowManager

/**
 * 服务/悬浮窗/系统回调入口兜底（2026-12-23 崩溃类攒批）：
 * v183 底部窗用两次后系统弹「Aperio 意外停止」——入口回调
 * （onStartCommand/onShow/onHandleAssist/识别与朗读回调/点击）
 * 里任何未捕获 Exception 都会直接杀进程，用户只能清缓存。
 * 这里统一三件事：
 * 1) [guard] 包入口：Exception 记 AppLog 后走回退值，不崩；
 *    Error（OOM 等）不吞，吞了只会变成更难查的僵死。
 * 2) 前台服务进前台：[startForegroundGuarded] 失败返回
 *    false 由调用方立刻停服——被 startForegroundService
 *    拉起却始终没进前台，系统到点抛
 *    ForegroundServiceDidNotStartInTime 直接崩进程，
 *    早退分支也必须先真调一次 startForeground 再停。
 * 3) WindowManager 增/删/改布局容错：窗已拆/权限被收/
 *    token 失效时抛 BadToken/IllegalArgument，统一回
 *    false 不崩，调用方按失败收尾不假报成功。
 */
object ServiceGuard {

    /** 入口兜底：异常记日志走 [fallback]，绝不往系统回调外抛。 */
    inline fun <T> guard(tag: String, fallback: T,
                         block: () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            AppLog.swallowed(tag, e)
            fallback
        }

    /** 无返回值入口兜底。 */
    inline fun guardUnit(tag: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            AppLog.swallowed(tag, e)
        }
    }

    /** 每个进程都装崩溃日志：服务/助手/无障碍先于主界面
     *  拉起进程时也留得下崩溃现场（幂等，重复调只更新上下文）。 */
    fun installCrashLog(ctx: Context) {
        runCatching { CrashLog.install(ctx) }
            .onFailure { AppLog.swallowed("ServiceGuard", it) }
    }

    /**
     * 真调 startForeground（带类型失败再退无类型调一次：
     * 个别 ROM 对麦克风类型更严，无类型走清单声明类型）。
     * 两次都失败返回 false，调用方必须立刻 stopSelf，
     * 不能挂着等系统到点崩进程。
     */
    fun startForegroundGuarded(
        service: Service, tag: String, id: Int,
        notice: Notification, type: Int? = null
    ): Boolean {
        if (type != null && Build.VERSION.SDK_INT >= 29) {
            val typed = runCatching {
                service.startForeground(id, notice, type)
            }
            if (typed.isSuccess) return true
            AppLog.swallowed(tag, typed.exceptionOrNull()
                ?: IllegalStateException("startForeground typed"))
        }
        val plain = runCatching {
            service.startForeground(id, notice)
        }
        if (plain.isFailure) {
            AppLog.swallowed(tag, plain.exceptionOrNull()
                ?: IllegalStateException("startForeground"))
        }
        return plain.isSuccess
    }

    /** 撤前台容错：没进过前台时个别 ROM 抛，不许拖住停服。 */
    fun stopForegroundGuarded(service: Service, tag: String) {
        runCatching {
            service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
        }.onFailure { AppLog.swallowed(tag, it) }
    }

    /** 加窗容错：失败回 false，调用方清引用/停服，不留半截窗。 */
    fun safeAddView(tag: String, wm: WindowManager?,
                    view: View,
                    lp: WindowManager.LayoutParams): Boolean {
        if (wm == null) return false
        val r = runCatching { wm.addView(view, lp) }
        if (r.isFailure) {
            AppLog.swallowed(tag, r.exceptionOrNull()
                ?: IllegalStateException("addView"))
        }
        return r.isSuccess
    }

    /** 拆窗容错：窗不在/已拆时抛 IllegalArgument，吞掉记日志。 */
    fun safeRemoveView(tag: String, wm: WindowManager?,
                       view: View?) {
        if (wm == null || view == null) return
        runCatching { wm.removeView(view) }
            .onFailure { AppLog.swallowed(tag, it) }
    }

    /** 改窗布局容错：窗已拆时 update 抛错，回 false 不崩。 */
    fun safeUpdateView(tag: String, wm: WindowManager?,
                       view: View?,
                       lp: WindowManager.LayoutParams?): Boolean {
        if (wm == null || view == null || lp == null) return false
        val r = runCatching { wm.updateViewLayout(view, lp) }
        if (r.isFailure) {
            AppLog.swallowed(tag, r.exceptionOrNull()
                ?: IllegalStateException("updateViewLayout"))
        }
        return r.isSuccess
    }
}
