package com.xlm.aperiolite.ui
import com.xlm.aperiolite.data.*

import android.graphics.Color
import android.widget.FrameLayout
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.data.Store

/**
 * 悬浮光点尺寸、颜色、透明度和主题继承逻辑。
 * 从 FloatingDotService 拆出，避免服务控制器继续膨胀。
 */
internal val FloatingDotService.density: Float
    get() = resources.displayMetrics.density

private val FloatingDotService.fontScale: Float
    get() = resources.configuration.fontScale.coerceIn(1f, 1.4f)

internal val FloatingDotService.dotW: Int get() = dp(dotBaseSize)
internal val FloatingDotService.dotH: Int get() = dp(dotBaseSize)
internal val FloatingDotService.edgeW: Int
    get() = dp((dotBaseSize * 0.62f).toInt().coerceIn(32, 54))
internal val FloatingDotService.edgeH: Int
    get() = dp((dotBaseSize * 0.94f).toInt().coerceIn(52, 80))
internal fun FloatingDotService.textDp(v: Int): Int =
    (v * density * fontScale).toInt()
internal val FloatingDotService.panelW: Int
    get() = maxOf(dp(240), screenW - dp(16))
internal val FloatingDotService.panelMaxH: Int
    get() = maxOf(dp(280), screenH - dp(110))
internal val FloatingDotService.panelH: Int
    get() {
        val saved = getSharedPreferences("lite", android.content.Context.MODE_PRIVATE)
            .getInt("dot_panel_h", 0)
        val h = if (saved > 0) saved
            else minOf(textDp(380), maxOf(dp(280), screenH * 46 / 100))
        return h.coerceIn(dp(280), panelMaxH)
    }
internal fun FloatingDotService.savePanelHeight(h: Int) {
    getSharedPreferences("lite", android.content.Context.MODE_PRIVATE)
        .edit().putInt("dot_panel_h", h).apply()
}
internal val FloatingDotService.wakeW: Int get() = screenW - dp(16)
internal val FloatingDotService.wakeCapsuleH: Int get() = textDp(106)
internal val FloatingDotService.wakeExpandedH: Int
    get() = minOf(textDp(440), maxOf(dp(300), screenH * 46 / 100))
        .coerceAtMost(maxOf(dp(220), screenH - dp(48)))

internal fun FloatingDotService.loadDotAppearance() {
    val prefs = Store(this)
    dotBaseSize = prefs.dotSize
    dotOpacity = prefs.dotOpacity
    dotStyle = prefs.dotStyle
    orb?.apply {
        glowStrength = prefs.dotGlow
        motionSpeed = prefs.dotMotion
        coreScale = prefs.dotCoreScale
    }
    val key = if (prefs.dotUseAppTheme) prefs.theme else prefs.dotTint
    dotTintColor = if (key == "custom") {
        runCatching { Color.parseColor(prefs.dotCustomColor) }
            .getOrDefault(Color.rgb(64, 160, 255))
    } else when (key) {
        "cream", "amber" -> Color.rgb(230, 160, 65)
        "mint" -> Color.rgb(54, 184, 145)
        "pink", "rose" -> Color.rgb(235, 105, 157)
        "violet" -> Color.rgb(150, 116, 235)
        "ice" -> Color.rgb(125, 220, 245)
        "indigo" -> Color.rgb(92, 104, 220)
        "coral" -> Color.rgb(255, 125, 105)
        "lime" -> Color.rgb(165, 210, 85)
        "white" -> Color.rgb(235, 242, 255)
        else -> Color.rgb(64, 160, 255)
    }
    val accentColor = runCatching {
        Color.parseColor(prefs.dotAccentColor)
    }.getOrDefault(Color.rgb(184, 230, 255))
    val existingOrbBmp = orb?.customImage?.takeIf { !it.isRecycled }
    val orbFile = prefs.appearanceFile("orb")?.takeIf { it.exists() && it.length() > 0L }
    val customOrbBmp = orbFile?.let { f ->
        runCatching {
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(f.absolutePath, opts)
            var sample = 1
            while (opts.outWidth / (sample * 2) >= 320 && opts.outHeight / (sample * 2) >= 320) sample *= 2
            android.graphics.BitmapFactory.decodeFile(
                f.absolutePath,
                android.graphics.BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
                }
            )
        }.getOrNull()
    } ?: if (dotStyle == "image" && orbFile != null) existingOrbBmp else null
    orb?.apply {
        tintColor = dotTintColor
        this.accentColor = accentColor
        opacity = dotOpacity
        style = dotStyle
        glowStrength = prefs.dotGlow
        motionSpeed = prefs.dotMotion
        coreScale = prefs.dotCoreScale
        customImage = customOrbBmp
        imageShape = prefs.dotImageShape
        imageRing = prefs.dotImageRing
        invalidate()
    }
    // 小窗、唤醒胶囊、通话窗里的光点跟主光点用同一套外观
    orb?.let { main -> root?.let { mirrorOrb(main, it) } }
}

private fun mirrorOrb(main: GlassOrbView, v: android.view.View) {
    if (v is GlassOrbView && v !== main) {
        v.tintColor = main.tintColor
        v.accentColor = main.accentColor
        v.style = main.style
        v.glowStrength = main.glowStrength
        v.motionSpeed = main.motionSpeed
        v.coreScale = main.coreScale
        v.customImage = main.customImage
        v.imageShape = main.imageShape
        v.imageRing = main.imageRing
        v.invalidate()
    } else if (v is android.view.ViewGroup) {
        for (i in 0 until v.childCount) mirrorOrb(main, v.getChildAt(i))
    }
}

internal fun FloatingDotService.refreshDotAppearance() {
    loadDotAppearance()
    val view = orb ?: return
    val childLp = view.layoutParams as? FrameLayout.LayoutParams
    if (childLp != null) {
        childLp.width = dotW
        childLp.height = dotH
        view.layoutParams = childLp
    }
    val lp = params ?: return
    when (mode) {
        FloatingDotService.Mode.EDGE -> {
            lp.width = edgeW; lp.height = edgeH
            lp.y = clampY(anchorY, edgeH)
        }
        FloatingDotService.Mode.DOT -> { lp.width = dotW; lp.height = dotH }
        else -> return
    }
    val overlay = root ?: return
    runCatching { wm?.updateViewLayout(overlay, lp) }
        .onFailure { AppLog.swallowed("FloatingDot", it) }
}

/** Curated, high-contrast floating orb presets for user customization. */
data class OrbAppearancePreset(
    val id: String,
    val label: String,
    val tintHex: String,
    val accentHex: String,
    val glow: Float,
    val motion: Float,
    val coreScale: Float
)

object OrbAppearancePresets {
    val ALL: List<OrbAppearancePreset> = listOf(
        OrbAppearancePreset("aurora", "极光青蓝", "#40A0FF", "#B8E6FF", glow = 0.78f, motion = 1.0f, coreScale = 1.0f),
        OrbAppearancePreset("obsidian", "曜石紫光", "#7C5CFF", "#D9CCFF", glow = 0.85f, motion = 1.15f, coreScale = 0.96f),
        OrbAppearancePreset("minimal", "极简雾白", "#E8EFFB", "#FFFFFF", glow = 0.45f, motion = 0.65f, coreScale = 0.92f),
        OrbAppearancePreset("ember", "暖阳珊瑚", "#FF7D69", "#FFD4C4", glow = 0.72f, motion = 0.95f, coreScale = 1.04f)
    )

    fun byId(id: String): OrbAppearancePreset =
        ALL.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) } ?: ALL.first()

    /** Clamp custom appearance parameters so the orb never vanishes or crowds other apps. */
    fun clampSizeDp(sizeDp: Int): Int = sizeDp.coerceIn(38, 72)
    fun clampOpacity(opacity: Float): Float = opacity.coerceIn(0.45f, 1.0f)
    fun clampGlow(glow: Float): Float = glow.coerceIn(0.0f, 1.0f)
    fun clampMotion(motion: Float): Float = motion.coerceIn(0.3f, 1.8f)
}
