package com.xlm.aperiolite.core

// 2026-12-23 重架构第一步：自 Core.kt 机械搬移（同包，行为不变）。

/**
 * 经验记忆纯逻辑：把一次真工具结果归到「应用 × 功能域」，
 * 只有真成功且结果不带未核实/失败标记才算已验证经验。
 * 认不出应用就留空、认不出功能域归「其他」，不猜包名。
 */
object ExperienceMemoryLogic {
    private val packageRe = Regex(
        "\\b([a-z][a-z0-9_]*(?:\\.[a-z][a-z0-9_]*){2,})\\b")
    private val knownApps = listOf(
        "微信" to "com.tencent.mm", "QQ音乐" to "com.tencent.qqmusic",
        "QQ" to "com.tencent.mobileqq", "支付宝" to "com.eg.android.AlipayGphone",
        "淘宝" to "com.taobao.taobao", "京东" to "com.jingdong.app.mall",
        "抖音" to "com.ss.android.ugc.aweme", "哔哩哔哩" to "tv.danmaku.bili",
        "B站" to "tv.danmaku.bili", "高德" to "com.autonavi.minimap",
        "百度地图" to "com.baidu.BaiduMap", "美团" to "com.sankuai.meituan",
        "饿了么" to "me.ele", "网易云音乐" to "com.netease.cloudmusic",
        "小红书" to "com.xingin.xhs", "微博" to "com.sina.weibo",
        "拼多多" to "com.xunmeng.pinduoduo", "浏览器" to "browser",
        "文件管理器" to "files", "设置" to "settings", "相机" to "camera",
        "相册" to "gallery", "电话" to "dialer", "短信" to "sms")

    fun appOf(intent: String, detail: String = ""): String {
        val text = intent + " " + detail
        packageRe.find(text)?.groupValues?.getOrNull(1)?.let {
            if (!it.startsWith("com.xlm.aperiolite")) return it
        }
        return knownApps.firstOrNull { it.first in text }?.second.orEmpty()
    }

    fun appLabel(appPackage: String): String = when {
        appPackage.isBlank() -> "本机"
        appPackage == "browser" -> "浏览器"
        appPackage == "files" -> "文件管理器"
        appPackage == "settings" -> "设置"
        appPackage == "camera" -> "相机"
        appPackage == "gallery" -> "相册"
        appPackage == "dialer" -> "电话"
        appPackage == "sms" -> "短信"
        else -> knownApps.firstOrNull { it.second == appPackage }
            ?.first ?: appPackage
    }

    fun domainOf(toolName: String, intent: String,
                 appPackage: String = ""): String {
        val t = (toolName + " " + intent).lowercase()
        fun has(vararg words: String) = words.any { it in t }
        return when {
            has("pay", "purchase", "order", "checkout", "支付", "付款",
                "下单", "购买", "买") -> "购物支付"
            has("message", "send", "chat", "sms", "mail", "发送", "发给",
                "发微信", "消息", "短信", "邮件") -> "消息"
            has("search", "web", "browser", "http", "搜索", "查一下",
                "网页", "链接") -> "搜索浏览器"
            has("file", "delete", "copy", "move", "zip", "office",
                "文件", "删除", "复制", "移动", "压缩", "文档") -> "文件"
            has("image", "video", "media", "photo", "music", "generate",
                "图片", "视频", "照片", "音乐", "生图", "生成") -> "媒体"
            has("map", "location", "navigate", "route", "地图", "导航",
                "位置", "路线") -> "导航位置"
            has("setting", "permission", "wifi", "bluetooth", "brightness",
                "设置", "权限", "亮度", "蓝牙") -> "系统设置"
            has("open_app", "launch", "app_", "打开", "启动", "卸载",
                "安装") -> "应用操作"
            has("reminder", "schedule", "calendar", "todo", "提醒",
                "日程", "待办") -> "提醒日程"
            has("screen", "click", "tap", "swipe", "accessibility",
                "屏幕", "点击", "滑动", "无障碍") -> "屏幕操作"
            appPackage.isNotBlank() -> "应用操作"
            else -> "其他"
        }
    }

    /** 成功回写验证：ok 只是门票，结果带未核实/失败字样不算验证。 */
    fun verifiedSuccess(ok: Boolean, detail: String): Boolean {
        if (!ok || detail.isBlank()) return false
        return listOf("未核实", "未执行", "失败", "没找到", "无法",
            "报错", "未确认", "没确认", "确认不了", "没办成",
            "结果未知", "已停止", "已取消", "没法确认", "不能确认")
            .none { it in detail }
    }

    fun confidenceOf(ok: Boolean, detail: String): Int = when {
        !verifiedSuccess(ok, detail) -> 0
        listOf("已验证", "回读", "核对", "已确认", "校验", "复核")
            .any { it in detail } -> 90
        listOf("成功", "完成", "已删除", "已发送", "已打开", "已保存",
            "打开了", "已存到", "已复制", "已打包", "关了")
            .any { it in detail } -> 80
        else -> 65
    }

    fun keyOf(appPackage: String, domain: String): String =
        appPackage.ifBlank { "local" } + "|" + domain.ifBlank { "其他" }
}
