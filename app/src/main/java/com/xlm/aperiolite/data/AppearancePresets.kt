package com.xlm.aperiolite.data

// 外观预设存储独立于 Store，避免核心存储类持续膨胀。
// 使用相同 SharedPreferences 键，保持已保存预设兼容。

data class AppearancePresetItem(val name: String, val summary: String, val savedAt: Long)

/** 整套外观预设保存 / 列表 / 一键切换 / 删除。 */
data class AppearancePresetItem(val name: String, val summary: String, val savedAt: Long)
fun Store.listAppearancePresets(): List<AppearancePresetItem> {
        val raw = (sp.getString("appearance_presets_json", "{}") ?: "{}")
        val root = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<AppearancePresetItem>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val o = root.optJSONObject(k) ?: continue
            out.add(AppearancePresetItem(
                name = k,
                summary = o.optString("summary", "自定义外观"),
                savedAt = o.optLong("savedAt", 0L)
            ))
        }
        return out.sortedByDescending { it.savedAt }
    }
fun Store.saveAppearancePreset(nameRaw: String): Boolean {
        val name = nameRaw.trim().take(24)
        if (name.isEmpty()) return false
        val root = runCatching { org.json.JSONObject((sp.getString("appearance_presets_json", "{}") ?: "{}")) }
            .getOrDefault(org.json.JSONObject())
        val obj = org.json.JSONObject().apply {
            put("theme", theme)
            put("dotUseAppTheme", dotUseAppTheme)
            put("dotTint", dotTint)
            put("dotCustomColor", dotCustomColor)
            put("dotAccentColor", dotAccentColor)
            put("dotStyle", dotStyle)
            put("dotImageShape", dotImageShape)
            put("dotImageRing", dotImageRing)
            put("dotSize", dotSize)
            put("dotOpacity", dotOpacity.toDouble())
            put("dotGlow", dotGlow.toDouble())
            put("dotMotion", dotMotion.toDouble())
            put("dotCoreScale", dotCoreScale.toDouble())
            put("bubbleStyle", bubbleStyle)
            put("bubbleOpacity", bubbleOpacity.toDouble())
            put("userBubbleColor", userBubbleColor)
            put("aiBubbleColor", aiBubbleColor)
            put("bubbleTextMode", bubbleTextMode)
            put("bubbleTextColor", bubbleTextColor)
            put("bubbleBorderEnabled", bubbleBorderEnabled)
            put("wallpaperMode", wallpaperMode)
            put("wallpaperBlur", wallpaperBlur.toDouble())
            put("wallpaperDim", wallpaperDim.toDouble())
            put("summary", "$theme · $bubbleStyle · ${(bubbleOpacity * 100).toInt()}%")
            put("savedAt", System.currentTimeMillis())
        }
        root.put(name, obj)
        return sp.edit().putString("appearance_presets_json", root.toString()).commit()
    }
fun Store.applyAppearancePreset(name: String): Boolean {
        val root = runCatching { org.json.JSONObject((sp.getString("appearance_presets_json", "{}") ?: "{}")) }
            .getOrNull() ?: return false
        val o = root.optJSONObject(name) ?: return false
        theme = o.optString("theme", theme)
        dotUseAppTheme = o.optBoolean("dotUseAppTheme", dotUseAppTheme)
        dotTint = o.optString("dotTint", dotTint)
        dotCustomColor = o.optString("dotCustomColor", dotCustomColor)
        dotAccentColor = o.optString("dotAccentColor", dotAccentColor)
        dotStyle = o.optString("dotStyle", dotStyle)
        dotImageShape = o.optString("dotImageShape", dotImageShape)
        dotImageRing = o.optBoolean("dotImageRing", dotImageRing)
        dotSize = o.optInt("dotSize", dotSize)
        dotOpacity = o.optDouble("dotOpacity", dotOpacity.toDouble()).toFloat()
        dotGlow = o.optDouble("dotGlow", dotGlow.toDouble()).toFloat()
        dotMotion = o.optDouble("dotMotion", dotMotion.toDouble()).toFloat()
        dotCoreScale = o.optDouble("dotCoreScale", dotCoreScale.toDouble()).toFloat()
        bubbleStyle = o.optString("bubbleStyle", bubbleStyle)
        bubbleOpacity = o.optDouble("bubbleOpacity", bubbleOpacity.toDouble()).toFloat()
        userBubbleColor = o.optString("userBubbleColor", userBubbleColor)
        aiBubbleColor = o.optString("aiBubbleColor", aiBubbleColor)
        bubbleTextMode = o.optString("bubbleTextMode", bubbleTextMode)
        bubbleTextColor = o.optString("bubbleTextColor", bubbleTextColor)
        bubbleBorderEnabled = o.optBoolean("bubbleBorderEnabled", bubbleBorderEnabled)
        wallpaperMode = o.optString("wallpaperMode", wallpaperMode)
        wallpaperBlur = o.optDouble("wallpaperBlur", wallpaperBlur.toDouble()).toFloat()
        wallpaperDim = o.optDouble("wallpaperDim", wallpaperDim.toDouble()).toFloat()
        return true
    }
fun Store.deleteAppearancePreset(name: String): Boolean {
        val root = runCatching { org.json.JSONObject((sp.getString("appearance_presets_json", "{}") ?: "{}")) }
            .getOrNull() ?: return false
        if (!root.has(name)) return false
        root.remove(name)
        return sp.edit().putString("appearance_presets_json", root.toString()).commit()
    }
