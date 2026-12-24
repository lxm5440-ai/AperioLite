package com.xlm.aperiolite.ui

import com.xlm.aperiolite.core.AppLog

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.Window
import android.view.WindowManager

/**
 * 高刷新率（120Hz）：全仓以前没人给窗口设 preferredDisplayModeId，
 * 系统按默认/省电策略跑，界面只有 60Hz。给每个窗口把「同分辨率
 * 下最高刷新率」的模式写进窗口参数，系统才切高刷。
 * 只选同分辨率：不为高刷把 WQHD+ 偷偷降成 FHD+（分辨率变了界面
 * 会糊、会重排）；当前分辨率没有更高刷（如 WQHD+ 只有 60）就不
 * 动，用户在系统设置切 FHD+ 后自然拿到 120。60Hz 设备同理不动。
 * 任何异常都吞掉，绝不因刷率崩界面。
 */
internal object DisplayRefresh {

    /** 纯逻辑用的模式快照，单测不碰 Android 的 Display.Mode。 */
    internal data class ModeInfo(val id: Int, val width: Int,
        val height: Int, val refreshRate: Float)

    /**
     * 选要请求的模式 id；null = 不动。规则：
     * 同分辨率里挑最高刷；最高刷仍是 60 档（<=60.5，含 59.94
     * 标称抖动）不切，60Hz 设备不乱动；不降刷（当前比可选的
     * 还高时不动）；当前已是最高刷也照样写 id 把模式钉住，
     * 免得别的窗口/自适应策略把刷率拉回 60。数据异常不动。
     */
    internal fun pickModeId(current: ModeInfo?,
            supported: List<ModeInfo>): Int? {
        if (current == null || current.width <= 0 ||
            current.height <= 0 || !current.refreshRate.isFinite() ||
            current.refreshRate <= 0f) return null
        val best = supported.filter {
            it.width == current.width && it.height == current.height &&
                it.refreshRate.isFinite() && it.refreshRate > 0f
        }.maxWithOrNull(compareBy<ModeInfo> { it.refreshRate }
            .thenBy { -it.id }) ?: return null
        if (best.refreshRate <= 60.5f) return null
        if (best.refreshRate < current.refreshRate - 0.5f) return null
        return best.id
    }

    fun applyTo(activity: Activity) {
        runCatching {
            val display = if (Build.VERSION.SDK_INT >= 30)
                activity.display
            else @Suppress("DEPRECATION")
                activity.windowManager?.defaultDisplay
            applyTo(activity.window, display)
        }.onFailure { AppLog.swallowed("DisplayRefresh", it) }
    }

    fun applyTo(params: WindowManager.LayoutParams,
            context: Context) {
        runCatching { applyToParams(params, defaultDisplay(context)) }
            .onFailure { AppLog.swallowed("DisplayRefresh", it) }
    }

    /** AssistPanel 会话窗这类直接拿到 Window 的入口。 */
    fun applyTo(window: Window?, context: Context) {
        runCatching { applyTo(window, defaultDisplay(context)) }
            .onFailure { AppLog.swallowed("DisplayRefresh", it) }
    }

    private fun defaultDisplay(context: Context): Display? =
        context.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)

    private fun applyTo(window: Window?, display: Display?) {
        val w = window ?: return
        val attrs = w.attributes ?: return
        if (applyToParams(attrs, display)) w.attributes = attrs
    }

    private fun applyToParams(params: WindowManager.LayoutParams,
            display: Display?): Boolean {
        val d = display ?: return false
        val cur = d.mode ?: return false
        val id = pickModeId(cur.toInfo(),
            d.supportedModes?.map { it.toInfo() }.orEmpty())
            ?: return false
        if (params.preferredDisplayModeId == id) return false
        params.preferredDisplayModeId = id
        return true
    }

    private fun Display.Mode.toInfo() = ModeInfo(
        modeId, physicalWidth, physicalHeight, refreshRate)
}
