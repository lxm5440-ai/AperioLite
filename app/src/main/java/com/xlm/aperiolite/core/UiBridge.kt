package com.xlm.aperiolite.core

import android.app.ActivityManager
import android.content.Context
import android.content.Intent

/**
 * 核心与界面解耦契约（2026-12-23 本地攒批，未构建；
 * 借 Operit2「核心不依赖界面」的思路自研，不换栈、
 * 不搬它的代码）。
 *
 * 以前 core 反向 import ui/voice 的具体类：权限守护
 * 直接引用悬浮云朵服务与唤醒服务、唤醒服务直接引用
 * 主界面的 Intent 附加键。核心层因此和界面实现绑死，
 * 改界面类名/拆文件都要连核心一起动。
 *
 * 本文件把跨层约定收口到 core 一处，界面层只依赖
 * core、core 不再依赖界面实现：
 * - 约定字符串（附加键/动作/组件类名）只在这里定义
 *   一份，取值与旧代码逐字相同，旧保存/旧 Intent
 *   照常认，不改协议。
 * - 拉起服务走类名 Intent（组件名是清单契约，本来
 *   就写在 AndroidManifest 里），不 import 服务类。
 * - 需要界面活实例才能办的事（藏悬浮窗截屏、唤醒
 *   胶囊窗内直达）走钩子注册：界面层启动时注册，
 *   core 只认钩子接口。钩子没注册时有明说兜底，
 *   不假装办了（见各函数注释）。
 *
 * 待接线（界面批在改 MainActivity/FloatingDot，
 * 本批不撞热文件）：FloatingDotService 启动时调
 * [registerHooks] 注册四钩子、销毁时 [clearHooks]；
 * 注册前 withOverlayHidden 走兜底（不藏窗直接截，
 * 与「悬浮窗没开」时旧行为一致，但窗开着时会截到
 * 胶囊——注册后即恢复旧行为，此为明说残留）。
 * CallScreenCapture 改走本桥与注册同批做，避免
 * 先切后注册的空窗期。
 */
object UiBridge {

    /* ---------- 约定字符串（取值与旧代码逐字相同） ---------- */

    /** 主界面附加键：唤醒只喊词、进主界面听一句。 */
    const val EXTRA_WAKE_LISTEN = "wake_listen"

    /** 主界面/悬浮窗附加键：唤醒已听完的指令文字。 */
    const val EXTRA_WAKE_TEXT = "wake_text"

    /** 主界面附加键：没悬浮窗权限才进主界面，进来明说。 */
    const val EXTRA_WAKE_NO_OVERLAY = "wake_no_overlay"

    /** 悬浮窗附加键：前台/后台状态告知。 */
    const val EXTRA_FOREGROUND = "foreground"

    const val ACTION_DOT_FOREGROUND =
        "com.xlm.aperiolite.DOT_FOREGROUND"
    const val ACTION_DOT_WAKE_PANEL =
        "com.xlm.aperiolite.DOT_WAKE_PANEL"
    const val ACTION_DOT_WAKE_LISTEN =
        "com.xlm.aperiolite.DOT_WAKE_LISTEN"
    const val ACTION_DOT_WAKE_FINAL =
        "com.xlm.aperiolite.DOT_WAKE_FINAL"
    const val ACTION_DOT_CALL =
        "com.xlm.aperiolite.DOT_CALL"
    const val ACTION_DOT_STOP_TASK =
        "com.xlm.aperiolite.DOT_STOP_TASK"

    /** 组件类名 = 清单契约，只认名字不 import 类。 */
    const val MAIN_ACTIVITY_CLASS =
        "com.xlm.aperiolite.ui.MainActivity"
    const val FLOATING_SERVICE_CLASS =
        "com.xlm.aperiolite.ui.FloatingDotService"
    const val WAKE_SERVICE_CLASS =
        "com.xlm.aperiolite.voice.WakeService"

    /* ---------- 界面活实例钩子 ---------- */

    /**
     * 界面层注册的活实例能力。core 只认这组函数，
     * 不认悬浮窗怎么画、胶囊怎么展开。
     */
    class Hooks(
        /** 悬浮云朵是否在跑（活实例自报，最准）。 */
        val floatingRunning: () -> Boolean,
        /** 截屏前藏悬浮窗，截完调 restore 恢复。 */
        val withOverlayHidden:
            (block: (restore: () -> Unit) -> Unit) -> Unit,
        /** 唤醒指令已听完：交胶囊窗展开回答。 */
        val wakeCommandFinal: (Context, String) -> Boolean,
        /** 唤醒只喊词：胶囊窗接着听一句。 */
        val startWakeListening: (Context) -> Boolean,
        /** 唤醒命中弹胶囊（带实时文字）。 */
        val showWakePanel: (Context, String) -> Boolean,
        /** 唤醒实时文字刷进胶囊。 */
        val updateWakePartial: (Context, String) -> Unit
    )

    @Volatile private var hooks: Hooks? = null

    /** 界面层启动时注册（重复注册以最新为准）。 */
    fun registerHooks(h: Hooks) { hooks = h }

    /** 界面层销毁时注销，防 core 拿着已销毁实例。 */
    fun clearHooks() { hooks = null }

    /** 钩子是否已注册（诊断/单测用，不冒充已接线）。 */
    fun hooksRegistered(): Boolean = hooks != null

    /* ---------- 拉起/探活（类名 Intent，不 import 类） ---------- */

    fun floatingIntent(ctx: Context, action: String? = null,
                       wakeText: String? = null): Intent =
        Intent().setClassName(ctx.packageName,
            FLOATING_SERVICE_CLASS).apply {
            if (action != null) setAction(action)
            if (wakeText != null)
                putExtra(EXTRA_WAKE_TEXT, wakeText)
        }

    fun wakeServiceIntent(ctx: Context): Intent =
        Intent().setClassName(ctx.packageName,
            WAKE_SERVICE_CLASS)

    /** 主界面 Intent（通知点开用，标志/附加键调用方加）。 */
    fun mainIntent(ctx: Context): Intent =
        Intent().setClassName(ctx.packageName,
            MAIN_ACTIVITY_CLASS)

    /** 主界面唤醒 Intent（内部令牌由调用方 attach）。 */
    fun mainWakeIntent(ctx: Context, cmd: String): Intent =
        Intent().setClassName(ctx.packageName,
            MAIN_ACTIVITY_CLASS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply {
                if (cmd.isNotBlank())
                    putExtra(EXTRA_WAKE_TEXT, cmd)
                else putExtra(EXTRA_WAKE_LISTEN, true)
            }

    /**
     * 服务是否在跑：钩子自报优先；没钩子查系统
     * （Android 8+ getRunningServices 只返回本应用
     * 服务，正合用）；查不到按没跑算——调用方随后
     * startService，重复拉起走 onStartCommand 刷新，
     * 不重复建窗（旧行为同理靠 running 标志防重，
     * 这里是等价兜底不是新语义）。
     */
    fun serviceRunning(ctx: Context, className: String): Boolean {
        if (className == FLOATING_SERVICE_CLASS) {
            hooks?.let { h ->
                return runCatching { h.floatingRunning() }
                    .getOrDefault(false)
            }
        }
        return runCatching {
            val am = ctx.getSystemService(
                Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return false
            @Suppress("DEPRECATION")
            am.getRunningServices(50).any {
                it.service.className == className
            }
        }.getOrDefault(false)
    }

    fun floatingRunning(ctx: Context): Boolean =
        serviceRunning(ctx, FLOATING_SERVICE_CLASS)

    fun wakeRunning(ctx: Context): Boolean =
        serviceRunning(ctx, WAKE_SERVICE_CLASS)

    /** 按原开关拉回悬浮云朵（权限守护用）。 */
    fun startFloating(ctx: Context): Boolean = runCatching {
        ctx.startService(floatingIntent(ctx)); true
    }.onFailure { AppLog.swallowed("UiBridge", it) }
        .getOrDefault(false)

    /** 按原开关拉回唤醒服务（前台服务，同旧拉法）。 */
    fun startWake(ctx: Context): Boolean = runCatching {
        ctx.startForegroundService(wakeServiceIntent(ctx)); true
    }.onFailure { AppLog.swallowed("UiBridge", it) }
        .getOrDefault(false)

    /* ---------- 活实例能力（钩子优先、兜底明说） ---------- */

    /**
     * 截屏前藏悬浮窗。钩子没注册时不藏直接截
     * （与悬浮窗没开时旧行为一致）；窗开着又没
     * 注册会截到胶囊，注册接线后恢复——见文件头
     * 待接线说明，不假装已藏。
     */
    fun withOverlayHidden(
        block: (restore: () -> Unit) -> Unit) {
        val h = hooks
        if (h == null) {
            AppLog.log("UiBridge",
                "悬浮窗钩子未注册，截屏未藏窗")
            block {}
            return
        }
        h.withOverlayHidden(block)
    }

    /**
     * 唤醒指令交胶囊窗。钩子没注册时走动作 Intent
     * 拉服务（服务 onStartCommand 本就认这个动作、
     * 指令文字在附加键里），起不来返回 false 让
     * 调用方走主界面兜底，不假装弹了。
     */
    fun wakeCommandFinal(ctx: Context, text: String): Boolean {
        hooks?.let { h ->
            return runCatching { h.wakeCommandFinal(ctx, text) }
                .getOrDefault(false)
        }
        // 唤醒动作必须前台服务拉起：普通 startService 后台
        // 被系统拒、或服务起来进不了麦克风前台被到点崩
        return runCatching {
            ctx.startForegroundService(floatingIntent(ctx,
                ACTION_DOT_WAKE_FINAL, text)); true
        }.getOrDefault(false)
    }

    /** 唤醒只喊词、胶囊接着听。兜底同上走动作 Intent。 */
    fun startWakeListening(ctx: Context): Boolean {
        hooks?.let { h ->
            return runCatching { h.startWakeListening(ctx) }
                .getOrDefault(false)
        }
        return runCatching {
            ctx.startForegroundService(floatingIntent(ctx,
                ACTION_DOT_WAKE_LISTEN)); true
        }.getOrDefault(false)
    }
}
