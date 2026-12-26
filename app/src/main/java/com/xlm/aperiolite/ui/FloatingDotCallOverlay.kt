package com.xlm.aperiolite.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.View
import com.xlm.aperiolite.core.AppLog

/** 通话悬浮胶囊与光点前后台切换协调器。 */
internal object FloatingDotCallOverlay {
    @Volatile var active = false
        private set
    @Volatile var screenOn = false
        private set
    @Volatile var status = ""
        private set
    @Volatile var onToggleScreen: (() -> Unit)? = null
        private set
    @Volatile var onHangup: (() -> Unit)? = null
        private set

    fun show(ctx: Context, screenOn: Boolean, status: String,
             onToggleScreen: () -> Unit, onHangup: () -> Unit): Boolean {
        if (Build.VERSION.SDK_INT >= 23 &&
            !android.provider.Settings.canDrawOverlays(ctx)) return false
        active = true
        this.screenOn = screenOn
        this.status = WakeAnswerLogic.stripLabels(status)
        this.onToggleScreen = onToggleScreen
        this.onHangup = onHangup
        val inst = FloatingDotService.instance
        if (inst != null && !inst.destroyed && inst.root != null) {
            inst.handler.post {
                inst.mode = FloatingDotService.Mode.CALL
                inst.refreshCallSheet()
                if (inst.appForeground) {
                    inst.applyModeVisuals()
                    inst.root?.visibility = View.GONE
                } else inst.showCallSheet()
            }
            return true
        }
        return runCatching {
            ctx.startForegroundService(Intent(ctx, FloatingDotService::class.java)
                .setAction(FloatingDotService.ACTION_CALL_OVERLAY)
                .putExtra("foreground", true))
            true
        }.getOrDefault(false)
    }

    fun update(screenOn: Boolean, status: String) {
        if (!active) return
        this.screenOn = screenOn
        this.status = WakeAnswerLogic.stripLabels(status)
        val inst = FloatingDotService.instance ?: return
        inst.handler.post { inst.refreshCallSheet() }
    }

    fun hide() {
        active = false
        onToggleScreen = null
        onHangup = null
        val inst = FloatingDotService.instance ?: return
        inst.handler.post { inst.hideCallSheetInternal() }
    }

    fun reset() {
        active = false
        onToggleScreen = null
        onHangup = null
    }

    fun withOverlayHidden(inst: FloatingDotService?,
                          block: (restore: () -> Unit) -> Unit) {
        if (inst == null || inst.root == null ||
            inst.root?.visibility != View.VISIBLE) {
            block {}
            return
        }
        inst.handler.post {
            inst.root?.visibility = View.INVISIBLE
            inst.handler.postDelayed({
                block {
                    inst.handler.post {
                        if (!inst.destroyed && inst.root != null) {
                            inst.root?.visibility =
                                if (inst.appForeground &&
                                    inst.mode == FloatingDotService.Mode.CALL) View.GONE
                                else View.VISIBLE
                        }
                    }
                }
            }, 180L)
        }
    }

    fun setAppForeground(ctx: Context, foreground: Boolean) {
        if (!FloatingDotService.running) return
        runCatching {
            ctx.startService(Intent(ctx, FloatingDotService::class.java).apply {
                action = "com.xlm.aperiolite.DOT_FOREGROUND"
                putExtra("foreground", foreground)
            })
        }.onFailure { AppLog.swallowed("FloatingDot", it) }
    }
}
