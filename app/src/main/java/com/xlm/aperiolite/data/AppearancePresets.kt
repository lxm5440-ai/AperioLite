package com.xlm.aperiolite.data

// 外观预设持久化从 Store 拆出，避免主存储类重新突破源码规模门禁。
// 与 Store 共用同一 SharedPreferences 文件及键名，兼容既有数据。

// ---------- 整套外观预设（可保存多套并一键切换） ----------
fun Store.saveAppearancePreset(name: String): Boolean {
    val clean = name.trim().take(24)
    if (clean.isEmpty()) return false
    val root = runCatching {
        org.json.JSONObject(sp.getString("appearance_presets_json", "{}") ?: "{}")
    }.getOrDefault(org.json.JSONObject())
    val item = org.json.JSONObject().apply {
        put("theme", theme)
        put("bubbleStyle", bubbleStyle)
        put("bubbleOpacity", bubbleOpacity)
        put("userBubbleColor", userBubbleColor)
        put("aiBubbleColor", aiBubbleColor)
        put("wallpaperBlur", wallpaperBlur)
        put("wallpaperDim", wallpaperDim)
        put("dotStyle", dotStyle)
        put("dotSize", dotSize)
        put("dotOpacity", dotOpacity)
        put("dotUseAppTheme", dotUseAppTheme)
        put("dotCustomColor", dotCustomColor)
        put("dotAccentColor", dotAccentColor)
    }
    root.put(clean, item)
    sp.edit().putString("appearance_presets_json", root.toString()).apply()
    return true
}

fun Store.listAppearancePresets(): List<String> {
    val root = runCatching {
        org.json.JSONObject(sp.getString("appearance_presets_json", "{}") ?: "{}")
    }.getOrDefault(org.json.JSONObject())
    val out = mutableListOf<String>()
    val it = root.keys()
    while (it.hasNext()) out.add(it.next())
    return out
}

fun Store.applyAppearancePreset(name: String): Boolean {
    val root = runCatching {
        org.json.JSONObject(sp.getString("appearance_presets_json", "{}") ?: "{}")
    }.getOrDefault(org.json.JSONObject())
    val item = root.optJSONObject(name) ?: return false
    theme = item.optString("theme", theme)
    bubbleStyle = item.optString("bubbleStyle", bubbleStyle)
    bubbleOpacity = item.optDouble("bubbleOpacity", bubbleOpacity.toDouble()).toFloat()
    userBubbleColor = item.optString("userBubbleColor", userBubbleColor)
    aiBubbleColor = item.optString("aiBubbleColor", aiBubbleColor)
    wallpaperBlur = item.optDouble("wallpaperBlur", wallpaperBlur.toDouble()).toFloat()
    wallpaperDim = item.optDouble("wallpaperDim", wallpaperDim.toDouble()).toFloat()
    dotStyle = item.optString("dotStyle", dotStyle)
    dotSize = item.optInt("dotSize", dotSize)
    dotOpacity = item.optDouble("dotOpacity", dotOpacity.toDouble()).toFloat()
    dotUseAppTheme = item.optBoolean("dotUseAppTheme", dotUseAppTheme)
    dotCustomColor = item.optString("dotCustomColor", dotCustomColor)
    dotAccentColor = item.optString("dotAccentColor", dotAccentColor)
    return true
}

fun Store.deleteAppearancePreset(name: String) {
    val root = runCatching {
        org.json.JSONObject(sp.getString("appearance_presets_json", "{}") ?: "{}")
    }.getOrDefault(org.json.JSONObject())
    root.remove(name)
    sp.edit().putString("appearance_presets_json", root.toString()).apply()
}

// ---------- 外观预设导出 / 导入（换机/备份可直接复用） ----------
fun Store.exportAppearancePresetsJson(): String =
    sp.getString("appearance_presets_json", "{}") ?: "{}"

fun Store.importAppearancePresetsJson(rawJson: String): Int {
    val incoming = runCatching { org.json.JSONObject(rawJson.trim()) }.getOrNull() ?: return 0
    val current = runCatching {
        org.json.JSONObject(sp.getString("appearance_presets_json", "{}") ?: "{}")
    }.getOrDefault(org.json.JSONObject())
    var count = 0
    val keys = incoming.keys()
    while (keys.hasNext()) {
        val k = keys.next()
        val v = incoming.optJSONObject(k)
        if (k.isNotBlank() && v != null) {
            current.put(k, v)
            count++
        }
    }
    if (count > 0) {
        sp.edit().putString("appearance_presets_json", current.toString()).apply()
    }
    return count
}
