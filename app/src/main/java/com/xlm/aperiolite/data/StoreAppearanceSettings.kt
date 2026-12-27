package com.xlm.aperiolite.data

// Store 的外观偏好扩展，保留原 SharedPreferences 键及默认值。
private fun Store.appearanceString(key: String, default: String): String =
    sp.getString(key, default) ?: default
private fun Store.appearanceBoolean(key: String, default: Boolean): Boolean =
    sp.getBoolean(key, default)
private fun Store.appearanceInt(key: String, default: Int): Int =
    sp.getInt(key, default)

/** 主题：sky 浅蓝 / cream 奶油 / mint 薄荷 / pink 粉。 */
var Store.chatFontScale: Float
        get() = StoreLitePrefs.safeFloat(sp, "chat_font_scale", 1f, 0.8f, 1.6f)
        set(v) { StoreLitePrefs.putSafeFloat(sp, "chat_font_scale", v, 1f, 0.8f, 1.6f) }
var Store.theme: String
        get() = appearanceString("theme", "sky").ifEmpty { "sky" }
        set(v) { sp.edit().putString("theme", v.trim().take(20)).apply() }

    /** 悬浮光点外观：默认跟随应用主题，也允许独立配色、尺寸与透明度。 */
var Store.dotUseAppTheme: Boolean
        get() = appearanceBoolean("dot_use_app_theme", true)
        set(v) { sp.edit().putBoolean("dot_use_app_theme", v).apply() }
var Store.dotTint: String
        get() = appearanceString("dot_tint", "sky").takeIf {
            it in setOf("sky", "violet", "mint", "rose", "amber", "ice", "indigo", "coral", "lime", "white", "custom")
        } ?: "sky"
        set(v) { sp.edit().putString("dot_tint",
            if (v in setOf("sky", "violet", "mint", "rose", "amber", "ice", "indigo", "coral", "lime", "white", "custom"))
                v else "sky").apply() }
var Store.dotCustomColor: String
        get() = appearanceString("dot_custom_color", "#40A0FF").takeIf {
            it.matches(Regex("#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?"))
        } ?: "#40A0FF"
        set(v) {
            val safe = v.trim().uppercase().takeIf {
                it.matches(Regex("#[0-9A-F]{6}([0-9A-F]{2})?"))
            } ?: "#40A0FF"
            sp.edit().putString("dot_custom_color", safe).apply()
        }
var Store.dotStyle: String
        get() = appearanceString("dot_style", "halo").takeIf {
            it in setOf("core", "halo", "spark", "image")
        } ?: "halo"
        set(v) { sp.edit().putString("dot_style",
            if (v in setOf("core", "halo", "spark", "image")) v else "halo").apply() }
var Store.dotImageShape: String
        get() = appearanceString("dot_image_shape", "circle").takeIf {
            it in setOf("circle", "squircle", "square", "silhouette")
        } ?: "circle"
        set(v) { sp.edit().putString("dot_image_shape",
            if (v in setOf("circle", "squircle", "square", "silhouette")) v else "circle").apply() }
var Store.dotImageRing: Boolean
        get() = appearanceBoolean("dot_image_ring", true)
        set(v) { sp.edit().putBoolean("dot_image_ring", v).apply() }
    /** 对话气泡外观：圆角 / 胶囊 / 毛玻璃 / 描边 / 无框悬浮，支持透明度与色谱配色。 */
var Store.bubbleStyle: String
        get() = appearanceString("bubble_style", "rounded").takeIf {
            it in setOf("rounded", "capsule", "glass", "outline", "minimal")
        } ?: "rounded"
        set(v) { sp.edit().putString("bubble_style",
            if (v in setOf("rounded", "capsule", "glass", "outline", "minimal")) v else "rounded").apply() }
var Store.bubbleOpacity: Float
        get() = StoreLitePrefs.safeFloat(sp, "bubble_opacity", 0.86f, 0f, 1f)
        set(v) { StoreLitePrefs.putSafeFloat(sp, "bubble_opacity", v, 0.86f, 0f, 1f) }
var Store.userBubbleColor: String
        get() = appearanceString("user_bubble_color", "#E6F1FF").takeIf {
            it.matches(Regex("#[0-9A-Fa-f]{6}"))
        } ?: "#E6F1FF"
        set(v) {
            val safe = v.trim().uppercase().takeIf { it.matches(Regex("#[0-9A-F]{6}")) } ?: "#E6F1FF"
            sp.edit().putString("user_bubble_color", safe).apply()
        }
var Store.aiBubbleColor: String
        get() = appearanceString("ai_bubble_color", "#FFFFFF").takeIf {
            it.matches(Regex("#[0-9A-Fa-f]{6}"))
        } ?: "#FFFFFF"
        set(v) {
            val safe = v.trim().uppercase().takeIf { it.matches(Regex("#[0-9A-F]{6}")) } ?: "#FFFFFF"
            sp.edit().putString("ai_bubble_color", safe).apply()
        }
    /** 气泡文字颜色模式：auto 自动 / light 亮白 / dark 深黑 / custom 色谱自选。 */
var Store.bubbleTextMode: String
        get() = appearanceString("bubble_text_mode", "auto").takeIf {
            it in setOf("auto", "light", "dark", "custom")
        } ?: "auto"
        set(v) { sp.edit().putString("bubble_text_mode",
            if (v in setOf("auto", "light", "dark", "custom")) v else "auto").apply() }
var Store.bubbleTextColor: String
        get() = appearanceString("bubble_text_color", "#FFFFFF").takeIf {
            it.matches(Regex("#[0-9A-Fa-f]{6}"))
        } ?: "#FFFFFF"
        set(v) {
            val safe = v.trim().uppercase().takeIf { it.matches(Regex("#[0-9A-F]{6}")) } ?: "#FFFFFF"
            sp.edit().putString("bubble_text_color", safe).apply()
        }
    /** 是否显示气泡描边（无框悬浮下始终隐藏）。 */
var Store.bubbleBorderEnabled: Boolean
        get() = appearanceBoolean("bubble_border_enabled", true)
        set(v) { sp.edit().putBoolean("bubble_border_enabled", v).apply() }
var Store.dotAccentColor: String
        get() = appearanceString("dot_accent_color", "#B8E6FF").takeIf { it.matches(Regex("#[0-9A-Fa-f]{6}")) } ?: "#B8E6FF"
        set(v) { sp.edit().putString("dot_accent_color", v.trim().uppercase().takeIf { it.matches(Regex("#[0-9A-F]{6}")) } ?: "#B8E6FF").apply() }
var Store.dotSize: Int
        get() = appearanceInt("dot_size", 68).coerceIn(40, 112)
        set(v) { sp.edit().putInt("dot_size", v.coerceIn(40, 112)).apply() }
var Store.dotOpacity: Float
        get() = StoreLitePrefs.safeFloat(sp, "dot_opacity", 0.94f, 0.55f, 1f)
        set(v) { StoreLitePrefs.putSafeFloat(sp, "dot_opacity", v, 0.94f, 0.55f, 1f) }

var Store.dotGlow: Float
        get() = StoreLitePrefs.safeFloat(sp, "dot_glow", 0.72f, 0f, 1f)
        set(v) { StoreLitePrefs.putSafeFloat(sp, "dot_glow", v, 0.72f, 0f, 1f) }
var Store.dotMotion: Float
        get() = StoreLitePrefs.safeFloat(sp, "dot_motion", 1f, 0f, 2f)
        set(v) { StoreLitePrefs.putSafeFloat(sp, "dot_motion", v, 1f, 0f, 2f) }
var Store.dotCoreScale: Float
        get() = StoreLitePrefs.safeFloat(sp, "dot_core_scale", 1f, 0.65f, 1.35f)
        set(v) { StoreLitePrefs.putSafeFloat(sp, "dot_core_scale", v, 1f, 0.65f, 1.35f) }

    /** unified 一张图统一用；separate 对话/侧边栏/设置分别用。 */
var Store.wallpaperMode: String
        get() = appearanceString("wallpaper_mode", "unified").takeIf { it in setOf("unified", "separate") }
            ?: "unified"
        set(v) { sp.edit().putString("wallpaper_mode",
            if (v == "separate") "separate" else "unified").apply() }
var Store.wallpaperBlur: Float
        get() = StoreLitePrefs.safeFloat(sp, "wallpaper_blur", 0f, 0f, 24f)
        set(v) { StoreLitePrefs.putSafeFloat(sp, "wallpaper_blur", v, 0f, 0f, 24f) }
var Store.wallpaperDim: Float
        get() = StoreLitePrefs.safeFloat(sp, "wallpaper_dim", 0.12f, 0f, 0.65f)
        set(v) { StoreLitePrefs.putSafeFloat(sp, "wallpaper_dim", v, 0.12f, 0f, 0.65f) }
fun Store.wallpaperBlurFor(target: String): Float =
        if (wallpaperMode == "separate" && target in setOf("chat", "sidebar", "settings") &&
            sp.contains("wallpaper_blur_$target")) {
            StoreLitePrefs.safeFloat(sp, "wallpaper_blur_$target", wallpaperBlur, 0f, 24f)
        } else wallpaperBlur
fun Store.setWallpaperBlurFor(target: String, v: Float) {
        if (target in setOf("chat", "sidebar", "settings")) {
            StoreLitePrefs.putSafeFloat(sp, "wallpaper_blur_$target", v, 0f, 0f, 24f)
        } else wallpaperBlur = v
    }
fun Store.wallpaperDimFor(target: String): Float =
        if (wallpaperMode == "separate" && target in setOf("chat", "sidebar", "settings") &&
            sp.contains("wallpaper_dim_$target")) {
            StoreLitePrefs.safeFloat(sp, "wallpaper_dim_$target", wallpaperDim, 0f, 0.65f)
        } else wallpaperDim
fun Store.setWallpaperDimFor(target: String, v: Float) {
        if (target in setOf("chat", "sidebar", "settings")) {
            StoreLitePrefs.putSafeFloat(sp, "wallpaper_dim_$target", v, 0.12f, 0f, 0.65f)
        } else wallpaperDim = v
    }

/**
 * AP 自主管控专用的外观白名单同步写入。
 * 不接受任意 SharedPreferences key；每种类型都有独立范围和回读校验。
 */
fun Store.setSelfAppearanceStringSync(key: String, value: String): Boolean {
    val valid = when (key) {
        "theme" -> value in setOf("sky", "cream", "mint", "pink")
        "bubble_style" -> value in setOf("rounded", "capsule", "glass", "outline", "minimal")
        "dot_style" -> value in setOf("core", "halo", "spark", "image")
        "wallpaper_mode" -> value in setOf("unified", "separate")
        "dot_tint" -> value in setOf("sky", "violet", "mint", "rose", "amber", "ice", "indigo", "coral", "lime", "white", "custom")
        "dot_custom_color" -> value.matches(Regex("#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?"))
        "dot_image_shape" -> value in setOf("circle", "squircle", "square", "silhouette")
        "user_bubble_color", "ai_bubble_color", "bubble_text_color", "dot_accent_color" ->
            value.matches(Regex("#[0-9A-Fa-f]{6}"))
        "bubble_text_mode" -> value in setOf("auto", "light", "dark", "custom")
        else -> false
    }
    if (!valid) return false
    return runCatching {
        sp.edit().putString(key, value).commit() &&
            when (key) {
                "theme" -> theme == value
                "bubble_style" -> bubbleStyle == value
                "dot_style" -> dotStyle == value
                "wallpaper_mode" -> wallpaperMode == value
                "dot_tint" -> dotTint == value
                "dot_custom_color" -> dotCustomColor.equals(value, ignoreCase = true)
                "dot_image_shape" -> dotImageShape == value
                "user_bubble_color" -> userBubbleColor.equals(value, ignoreCase = true)
                "ai_bubble_color" -> aiBubbleColor.equals(value, ignoreCase = true)
                "bubble_text_color" -> bubbleTextColor.equals(value, ignoreCase = true)
                "dot_accent_color" -> dotAccentColor.equals(value, ignoreCase = true)
                "bubble_text_mode" -> bubbleTextMode == value
                else -> false
            }
    }.getOrDefault(false)
}

fun Store.setSelfAppearanceFloatSync(key: String, value: Float): Boolean {
    val range = when (key) {
        "bubble_opacity" -> 0f..1f
        "dot_opacity" -> 0.55f..1f
        "wallpaper_blur" -> 0f..24f
        "wallpaper_dim" -> 0f..0.65f
        "chat_font_scale" -> 0.8f..1.6f
        "dot_glow" -> 0f..1f
        "dot_motion" -> 0f..2f
        "dot_core_scale" -> 0.65f..1.35f
        else -> return false
    }
    if (!value.isFinite() || value !in range) return false
    return runCatching {
        sp.edit().putFloat(key, value).commit() &&
            when (key) {
                "bubble_opacity" -> kotlin.math.abs(bubbleOpacity - value) < 0.001f
                "dot_opacity" -> kotlin.math.abs(dotOpacity - value) < 0.001f
                "wallpaper_blur" -> kotlin.math.abs(wallpaperBlur - value) < 0.001f
                "wallpaper_dim" -> kotlin.math.abs(wallpaperDim - value) < 0.001f
                "chat_font_scale" -> kotlin.math.abs(chatFontScale - value) < 0.001f
                "dot_glow" -> kotlin.math.abs(dotGlow - value) < 0.001f
                "dot_motion" -> kotlin.math.abs(dotMotion - value) < 0.001f
                "dot_core_scale" -> kotlin.math.abs(dotCoreScale - value) < 0.001f
                else -> false
            }
    }.getOrDefault(false)
}

fun Store.setSelfAppearanceIntSync(key: String, value: Int): Boolean {
    if (key != "dot_size" || value !in 40..112) return false
    return runCatching {
        sp.edit().putInt(key, value).commit() && dotSize == value
    }.getOrDefault(false)
}

fun Store.setSelfAppearanceBooleanSync(key: String, value: Boolean): Boolean {
    if (key !in setOf("bubble_border_enabled", "dot_use_app_theme", "dot_image_ring")) return false
    return runCatching {
        sp.edit().putBoolean(key, value).commit() &&
            when (key) {
                "bubble_border_enabled" -> bubbleBorderEnabled == value
                "dot_use_app_theme" -> dotUseAppTheme == value
                "dot_image_ring" -> dotImageRing == value
                else -> false
            }
    }.getOrDefault(false)
}
