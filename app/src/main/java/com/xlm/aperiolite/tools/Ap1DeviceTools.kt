package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppExecutors

import com.xlm.aperiolite.core.AppLog

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.Geocoder
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.provider.Settings
import com.xlm.aperiolite.core.ChannelPolicy
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.LogRedact
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.device.BluetoothHub
import com.xlm.aperiolite.device.BluetoothLogic
import com.xlm.aperiolite.device.BtIntent
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexAp1DeviceTools1 by lazy { Regex("「(.+?)」") }
private val cachedRegexAp1DeviceTools2 by lazy { Regex("(\\d+)\\s+[,，]?\\s*(\\d+)") }
private val cachedRegexAp1DeviceTools3 by lazy { Regex("[\\w\\-\\u4e00-\\u9fa5（）()]+\\.apk") }
private val cachedRegexAp1DeviceTools4 by lazy { Regex("(\\d+)\\s*分钟") }
private val cachedRegexAp1DeviceTools5 by lazy { Regex("(\\d+)\\s*秒") }
private val cachedRegexAp1DeviceTools6 by lazy { Regex("^(-?\\d+)") }
private val cachedRegexAp1DeviceTools7 by lazy { Regex("会话\\s*「?([^」\\s]+)?」?\\s*里执行[:：]?\\s*(.+)",
                RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexAp1DeviceTools8 by lazy { Regex("选「?(.+?)」?$") }

/**
 * AP1 设备侧补齐：精细 UI 操作 / 应用管理 / 定位 / 系统设置白名单 /
 * 蓝牙管理 / 交互式终端会话 / 主动消息。
 * UI 操作守 AP2 规矩：只操作已接入且授权 operate 的应用，
 * 或系统界面；未接入不乱点。
 */

private fun foregroundPkgNow(): String {
    val svc = ApAccessibilityService.instance
    val win = runCatching {
        svc?.rootInActiveWindow?.packageName?.toString()
    }.getOrNull().orEmpty()
    return if (win.isNotBlank() && win != "com.android.systemui") win
        else ApAccessibilityService.lastPackage
}

private fun uiOperateAllowed(ctx: Context): String? {
    val pkg = foregroundPkgNow()
    if (pkg.isBlank()) return "读不到当前前台应用，没办"
    if (pkg == ctx.packageName) return null
    val conn = Store(ctx).connectedApp(pkg)
        ?: return "当前应用还没接入（包名 $pkg），先去设置→应用接入" +
            "打开并授权操作，没办"
    if (conn.level != "operate")
        return "「${conn.label}」只授权了打开/小窗，没授权操作，没办"
    return null
}

private fun uiTool() = Ap1Tool(
    "精细界面操作", "ui_operate",
    "精细 UI 操作（已接入应用内）：点坐标/双击/长按/输入文字/按键/" +
        "等元素出现/滚动找元素/看窗口。" +
        "例：点坐标 500 800；长按「确定」；输入文字 你好；等「加载完成」出现；滚动找「设置」",
    listOf("点坐标", "双击", "长按", "输入文字", "等元素", "滚动找",
        "看窗口", "按键"),
    Risk.CONFIRM, contentBody = true
) { ctx, text ->
    val t = text.trim()
    val svc = ApAccessibilityService.instance
    when {
        "看窗口" in t || "窗口列表" in t -> {
            if (svc == null) ToolResult(false,
                "无障碍没开，看不到窗口列表。去设置→权限开启无障碍")
            else {
                val wins = svc.windowTitles()
                if (wins.isEmpty()) ToolResult(true,
                    "当前前台：" + foregroundPkgNow() +
                        "（窗口标题读不到）")
                else ToolResult(true, "当前窗口共 " + wins.size +
                    " 个：\n" + wins.joinToString("\n") { "- " + it })
            }
        }
        else -> {
            uiOperateAllowed(ctx)?.let {
                return@Ap1Tool ToolResult(false, it)
            }
            when {
                "输入文字" in t || "填入" in t -> {
                    var value = t.substringAfter("输入文字", "")
                        .ifBlank { t.substringAfter("填入", "") }
                        .trim().trim('：', ':', '「', '」', ' ')
                    if (value.isBlank()) ToolResult(false,
                        "还差要输入什么，告诉我输入什么就行，未输入")
                    else if (svc == null) ToolResult(false,
                        "无障碍没开，输入不了。去设置→权限开启无障碍")
                    else {
                        val ok = svc.setFocusedText(value)
                        if (ok) ToolResult(true,
                            "已输入「" + value.take(60) + "」")
                        else ToolResult(false,
                            "没找到已聚焦的输入框，或输入后对不上，" +
                                "没确认输入。先点一下输入框再说")
                    }
                }
                "等" in t && "出现" in t -> {
                    val target = cachedRegexAp1DeviceTools1.find(t)
                        ?.groupValues?.get(1)
                        ?: t.substringAfter("等").substringBefore("出现")
                            .trim().trim('「', '」', ' ')
                    if (target.isBlank() || svc == null)
                        ToolResult(false,
                            "还差要等什么，或无障碍没开，未等待；告诉我等什么就行")
                    else {
                        val deadline = System.currentTimeMillis() + 15000
                        var found = false
                        while (System.currentTimeMillis() < deadline) {
                            if (Stop.shouldAbort()) break
                            if (svc.findBounds(target) != null) {
                                found = true; break
                            }
                            Thread.sleep(400)
                        }
                        if (found) ToolResult(true,
                            "「$target」已出现")
                        else ToolResult(false,
                            "等了15秒「$target」没出现")
                    }
                }
                "滚动找" in t -> {
                    val target = cachedRegexAp1DeviceTools1.find(t)
                        ?.groupValues?.get(1)
                        ?: t.substringAfter("滚动找").trim()
                            .trim('「', '」', ' ')
                    if (target.isBlank() || svc == null)
                        ToolResult(false,
                            "还差要找什么，或无障碍没开，未滚动；告诉我找什么就行")
                    else {
                        val dm = ctx.resources.displayMetrics
                        var found = svc.findBounds(target) != null
                        var swipes = 0
                        while (!found && swipes < 6 &&
                            !Stop.shouldAbort()) {
                            svc.swipe(dm.widthPixels / 2f,
                                dm.heightPixels * 0.75f,
                                dm.widthPixels / 2f,
                                dm.heightPixels * 0.3f)
                            swipes++
                            Thread.sleep(600)
                            found = svc.findBounds(target) != null
                        }
                        if (found) ToolResult(true,
                            "滚动 " + swipes + " 次找到「$target」")
                        else ToolResult(false,
                            "滚动 " + swipes + " 次没找到「$target」")
                    }
                }
                "按键" in t || "按" in t && listOf("返回键", "主页键",
                    "回车", "删除键", "最近任务").any { it in t } -> {
                    val (label, keyCode, a11yAction) = when {
                        "主页" in t -> Triple("主页键", 3,
                            AccessibilityService.GLOBAL_ACTION_HOME)
                        "最近" in t -> Triple("最近任务键", 187,
                            AccessibilityService.GLOBAL_ACTION_RECENTS)
                        "回车" in t -> Triple("回车键", 66, -1)
                        "删除" in t -> Triple("删除键", 67, -1)
                        else -> Triple("返回键", 4,
                            AccessibilityService.GLOBAL_ACTION_BACK)
                    }
                    val ok = if (ChannelPolicy.bestShellChannel() != null)
                        ChannelPolicy.runShell(
                            "input keyevent $keyCode").first
                    else if (a11yAction >= 0)
                        svc?.global(a11yAction) == true
                    else false
                    if (ok) ToolResult(true, "已按$label")
                    else ToolResult(false,
                        "按$label 失败：需要根/Shizuku/无障碍任一通道")
                }
                "长按" in t -> {
                    val target = cachedRegexAp1DeviceTools1.find(t)
                        ?.groupValues?.get(1)
                    val coords = cachedRegexAp1DeviceTools2
                        .find(t)
                    when {
                        target != null && svc != null -> {
                            val b = svc.findBounds(target)
                            if (b == null) ToolResult(false,
                                "当前屏幕没找到「$target」，未长按")
                            else if (svc.longPress(
                                    b.centerX().toFloat(),
                                    b.centerY().toFloat()))
                                ToolResult(true, "已长按「$target」")
                            else ToolResult(false, "长按手势没完成")
                        }
                        coords != null && svc != null -> {
                            val x = coords.groupValues[1].toFloat()
                            val y = coords.groupValues[2].toFloat()
                            if (svc.longPress(x, y))
                                ToolResult(true,
                                    "已长按坐标 " + x.toInt() + "," +
                                        y.toInt())
                            else ToolResult(false, "长按手势没完成")
                        }
                        else -> ToolResult(false,
                            "没长按：还差要长按什么，或无障碍没开，告诉我长按哪个就行")
                    }
                }
                "双击" in t || "点坐标" in t -> {
                    val coords = cachedRegexAp1DeviceTools2
                        .find(t)
                    val target = cachedRegexAp1DeviceTools1.find(t)
                        ?.groupValues?.get(1)
                    val point = when {
                        coords != null -> coords.groupValues[1].toFloat() to
                            coords.groupValues[2].toFloat()
                        target != null && svc != null ->
                            svc.findBounds(target)?.let {
                                it.centerX().toFloat() to
                                    it.centerY().toFloat()
                            }
                        else -> null
                    }
                    if (point == null || svc == null)
                        ToolResult(false,
                            "还差要点哪里，或无障碍没开/元素没找到，未点击；告诉我点哪个就行")
                    else {
                        val ok = if ("双击" in t)
                            svc.tap(point.first, point.second) &&
                                svc.tap(point.first, point.second)
                        else svc.tap(point.first, point.second)
                        if (ok) ToolResult(true,
                            (if ("双击" in t) "已双击" else "已点击") +
                                " " + point.first.toInt() + "," +
                                point.second.toInt())
                        else ToolResult(false, "点击手势没完成")
                    }
                }
                else -> ToolResult(false,
                    "没听清界面操作，没办成。告诉我点哪个、长按哪个、" +
                        "输入什么或往哪滑就行")
            }
        }
    }
}

private fun findApp(ctx: Context, name: String):
        Pair<String, String>? {
    val pm = ctx.packageManager
    val apps = runCatching { pm.getInstalledApplications(0) }
        .getOrDefault(emptyList())
    val labeled = apps.mapNotNull { app ->
        runCatching {
            app.packageName to pm.getApplicationLabel(app).toString()
        }.getOrNull()
    }
    val exact = labeled.filter { it.second == name || it.first == name }
    if (exact.size == 1) return exact[0]
    val partial = if (name.length >= 2)
        labeled.filter { name in it.second } else emptyList()
    return if (partial.size == 1) partial[0] else null
}

private fun appManagerTool() = Ap1Tool(
    "应用管理", "app_manager",
    "应用管理：列出已装应用/安装APK/卸载应用/停止应用。" +
        "例：列出已装应用；安装 Download/xxx.apk；卸载 微信；停止应用 微信",
    listOf("已装应用", "安装应用", "卸载", "停止应用", "强制停止"),
    Risk.CONFIRM, contentBody = true
) { ctx, text ->
    val t = text.trim()
    when {
        listOf("列出", "有哪些").any { it in t } -> {
            val pm = ctx.packageManager
            val apps = runCatching { pm.getInstalledApplications(0) }
                .getOrDefault(emptyList())
            val launchable = apps.mapNotNull { app ->
                runCatching {
                    if (pm.getLaunchIntentForPackage(
                            app.packageName) == null) null
                    else pm.getApplicationLabel(app).toString() +
                        "（" + app.packageName + "）"
                }.getOrNull()
            }.sorted()
            ToolResult(true, "可打开的应用共 " + launchable.size +
                " 个：\n" + launchable.take(80)
                    .joinToString("\n") { "- " + it } +
                if (launchable.size > 80)
                    "\n…（只列前80个）" else "")
        }
        "安装" in t -> {
            val path = ap1PathInText(t)
            val file = path?.let { ap1StorageFile(it) }
                ?: cachedRegexAp1DeviceTools3
                    .find(t)?.value?.let { ap1FindByName(ctx, it) }
            when {
                file == null || !file.isFile -> ToolResult(false,
                    "没找到要安装的 APK，未安装，告诉我文件路径就行")
                !file.name.lowercase().endsWith(".apk") ->
                    ToolResult(false, "这不是 APK 文件，未安装")
                Build.VERSION.SDK_INT >= 26 &&
                    !ctx.packageManager.canRequestPackageInstalls() -> {
                    runCatching {
                        ctx.startActivity(Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + ctx.packageName))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.onFailure { AppLog.swallowed("Ap1DeviceTools", it) }
                    ToolResult(false,
                        "还没允许 Aperio 安装应用，已打开系统授权页，" +
                            "允许后再说一次安装")
                }
                else -> {
                    // FileProvider 不再开整个外部存储：APK 先
                    // 复制到 cache/share 再交给安装器（上限放宽
                    // 到 1.5GB、5 分钟，超限明说不假装）
                    val uri = shareUriForFile(ctx, file,
                        maxBytes = 1536L * 1024 * 1024,
                        deadlineMs = 300_000)?.first
                    if (uri == null) ToolResult(false,
                        "APK 太大或复制失败，没法交给系统安装器，未安装")
                    else {
                        val intent = Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri,
                                "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        val ok = runCatching {
                            ctx.startActivity(intent)
                        }.isSuccess
                        if (ok) ToolResult(true,
                            "已打开系统安装器装「" + file.name +
                                "」，在安装器里点安装确认")
                        else ToolResult(false, "系统安装器打不开，未安装")
                    }
                }
            }
        }
        "卸载" in t -> {
            var name = t.substringAfter("卸载").trim()
                .trim('「', '」', '：', ':', ' ')
            val hit = findApp(ctx, name)
            if (hit == null) ToolResult(false,
                "没找到应用「$name」（或名字对上多个），未卸载")
            else if (hit.first == ctx.packageName)
                ToolResult(false, "不能卸载 Aperio 自己")
            else {
                val ok = runCatching {
                    ctx.startActivity(Intent(Intent.ACTION_DELETE,
                        Uri.parse("package:" + hit.first))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.isSuccess
                if (ok) ToolResult(true,
                    "已打开系统卸载页「" + hit.second +
                        "」，在页面里点卸载确认")
                else ToolResult(false, "系统卸载页打不开，未卸载")
            }
        }
        listOf("停止应用", "强制停止", "停掉", "停止").none {
            it in t } -> ToolResult(false,
            "没看懂要对应用做什么，没办成。告诉我是列出、安装、" +
                "卸载还是停止哪个应用就行")
        else -> {
            var name = t
            listOf("停止应用", "强制停止", "停掉", "停止").forEach {
                name = name.replace(it, " ")
            }
            name = name.trim().trim('「', '」', '：', ':', ' ')
            val hit = findApp(ctx, name)
            when {
                hit == null -> ToolResult(false,
                    "没找到应用「$name」，未停止")
                hit.first == ctx.packageName ->
                    ToolResult(false, "不能停止 Aperio 自己")
                ChannelPolicy.bestShellChannel() == null ->
                    ToolResult(false,
                        "停止应用需要根或 Shizuku 通道，都没授权，未停止")
                else -> {
                    val (ok, out) = ChannelPolicy.runShell(
                        "am force-stop " + hit.first)
                    if (!ok) ToolResult(false,
                        "停止「" + hit.second + "」失败：" + out.take(160))
                    else {
                        Thread.sleep(500)
                        val (_, pidOut) = ChannelPolicy.runShell(
                            "pidof " + hit.first)
                        if (pidOut.trim().isEmpty()) ToolResult(true,
                            "已停止应用「" + hit.second + "」，进程已不在")
                        else ToolResult(false,
                            "已发停止「" + hit.second +
                                "」，但进程还在，没确认停掉")
                    }
                }
            }
        }
    }
}

private fun locationTool() = Ap1Tool(
    "我的位置", "device_location",
    "查手机当前位置（经纬度/精度）。例：我在哪；查位置",
    listOf("我在哪", "查位置", "当前位置", "我的位置"),
    Risk.SAFE
) { ctx, _ ->
    val granted = ctx.checkSelfPermission(
        Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED ||
        ctx.checkSelfPermission(
            Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    if (!granted) {
        runCatching {
            ctx.startActivity(Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { AppLog.swallowed("Ap1DeviceTools", it) }
        ToolResult(false,
            "还没给 Aperio 定位权限，已打开应用设置页，" +
                "在权限里打开位置后再问")
    } else {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE)
            as? LocationManager
        if (lm == null) ToolResult(false, "定位服务不可用")
        else {
            val providers = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.FUSED_PROVIDER)
                .filter { runCatching {
                    lm.isProviderEnabled(it)
                }.getOrDefault(false) }
            var best: Location? = providers.mapNotNull { p ->
                runCatching { lm.getLastKnownLocation(p) }.getOrNull()
            }.maxByOrNull { it.time }
            val freshEnough = best != null &&
                System.currentTimeMillis() - best.time < 120_000
            if (!freshEnough && providers.isNotEmpty() &&
                Build.VERSION.SDK_INT >= 30) {
                val latch = CountDownLatch(1)
                var got: Location? = null
                runCatching {
                    lm.getCurrentLocation(providers.first(), null,
                        ctx.mainExecutor) { loc ->
                            got = loc; latch.countDown()
                        }
                }.onFailure { AppLog.swallowed("Ap1DeviceTools", it) }
                latch.await(10, TimeUnit.SECONDS)
                if (got != null) best = got
            }
            val loc = best
            if (loc == null) ToolResult(false,
                "拿不到位置：定位可能关了或在室内没信号，" +
                    "打开定位开关到窗边再试")
            else {
                val ageSec = (System.currentTimeMillis() - loc.time) / 1000
                val place = runCatching {
                    if (!Geocoder.isPresent()) null
                    else {
                        @Suppress("DEPRECATION")
                        val addr = Geocoder(ctx, Locale.CHINA)
                            .getFromLocation(loc.latitude, loc.longitude, 1)
                            ?.firstOrNull()
                        if (addr == null) null
                        else listOfNotNull(
                            addr.adminArea,
                            addr.locality?.takeIf { it != addr.adminArea },
                            addr.subLocality,
                            addr.thoroughfare
                        ).filter { it.isNotBlank() }.joinToString("")
                            .ifBlank { addr.getAddressLine(0) }
                    }
                }.getOrNull()?.takeIf { it.isNotBlank() }
                val head = if (place != null) "当前位置：$place（纬度 "
                    else "当前位置：纬度 "
                val tail = if (place != null) "）" else ""
                ToolResult(true, head +
                    "%.6f".format(loc.latitude) + "，经度 " +
                    "%.6f".format(loc.longitude) +
                    "，精度约 " + loc.accuracy.toInt() + " 米" +
                    (if (ageSec > 60) "，" + (ageSec / 60) +
                        "分钟前" else "，刚刚") + tail)
            }
        }
    }
}

private fun systemSettingTool() = Ap1Tool(
    "系统设置项", "system_setting",
    "查/改系统设置白名单项：息屏时间、字体大小、屏幕旋转。" +
        "例：息屏时间改成2分钟；字体大小调大；查息屏时间",
    listOf("息屏时间", "灭屏时间", "字体大小", "屏幕旋转", "自动旋转"),
    Risk.CONFIRM
) { ctx, text ->
    val t = text.trim()
    val cr = ctx.contentResolver
    val canWrite = Settings.System.canWrite(ctx)
    fun needWrite(): ToolResult {
        runCatching {
            ctx.startActivity(Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { AppLog.swallowed("Ap1DeviceTools", it) }
        return ToolResult(false,
            "还没允许 Aperio 修改系统设置，已打开授权页，允许后再说一次")
    }
    when {
        "息屏" in t || "灭屏" in t -> {
            val cur = runCatching {
                Settings.System.getInt(cr,
                    Settings.System.SCREEN_OFF_TIMEOUT)
            }.getOrDefault(-1)
            val minutes = cachedRegexAp1DeviceTools4.find(t)
                ?.groupValues?.get(1)?.toIntOrNull()
            val seconds = cachedRegexAp1DeviceTools5.find(t)
                ?.groupValues?.get(1)?.toIntOrNull()
            when {
                minutes == null && seconds == null -> ToolResult(true,
                    "当前息屏时间：" +
                        if (cur < 0) "读不到"
                        else (cur / 1000).toString() + " 秒")
                !canWrite -> needWrite()
                else -> {
                    val ms = (minutes?.times(60) ?: seconds ?: 60) * 1000
                    val ok = runCatching {
                        Settings.System.putInt(cr,
                            Settings.System.SCREEN_OFF_TIMEOUT, ms)
                    }.getOrDefault(false)
                    val back = runCatching {
                        Settings.System.getInt(cr,
                            Settings.System.SCREEN_OFF_TIMEOUT)
                    }.getOrDefault(-1)
                    if (ok && back == ms) ToolResult(true,
                        "息屏时间已改成 " + (ms / 1000) + " 秒")
                    else ToolResult(false, "息屏时间没改成，系统可能拦了")
                }
            }
        }
        "字体" in t -> {
            val cur = runCatching {
                Settings.System.getFloat(cr,
                    Settings.System.FONT_SCALE)
            }.getOrDefault(1f)
            val target = when {
                "大" in t -> (cur + 0.15f).coerceAtMost(1.6f)
                "小" in t -> (cur - 0.15f).coerceAtLeast(0.7f)
                "恢复" in t || "默认" in t -> 1f
                else -> null
            }
            when {
                target == null -> ToolResult(true,
                    "当前字体缩放：" + "%.2f".format(cur) +
                        "。说「字体调大/调小/恢复默认」修改")
                !canWrite -> needWrite()
                else -> {
                    val ok = runCatching {
                        Settings.System.putFloat(cr,
                            Settings.System.FONT_SCALE, target)
                    }.getOrDefault(false)
                    if (ok) ToolResult(true,
                        "字体大小已调到 " + "%.2f".format(target))
                    else ToolResult(false, "字体大小没改成，系统可能拦了")
                }
            }
        }
        else -> {
            val cur = runCatching {
                Settings.System.getInt(cr,
                    Settings.System.ACCELEROMETER_ROTATION)
            }.getOrDefault(-1)
            val want = when {
                listOf("关", "锁定", "竖屏").any { it in t } -> 0
                listOf("开", "自动").any { it in t } -> 1
                else -> null
            }
            when {
                want == null -> ToolResult(true,
                    "屏幕自动旋转当前：" +
                        if (cur == 1) "开着" else "关着")
                !canWrite -> needWrite()
                else -> {
                    val ok = runCatching {
                        Settings.System.putInt(cr,
                            Settings.System.ACCELEROMETER_ROTATION, want)
                    }.getOrDefault(false)
                    if (ok) ToolResult(true,
                        "屏幕自动旋转已" + if (want == 1) "打开" else "关闭")
                    else ToolResult(false, "没改成，系统可能拦了")
                }
            }
        }
    }
}

/**
 * 蓝牙管理（升级现有工具，不另造）：扫描附近设备（15 秒自动停）/
 * 连接耳机等设备 / 已配对列表 / 连接状态，真执行走 BluetoothHub。
 * 标 Risk.SAFE 是为了「耳机连上了吗」这类查询疑问句能直达；
 * 扫描/连接是动作，靠 BluetoothLogic.parseIntent 在 match 层
 * 拦纯疑问/否定（怎么连接/连接耳机吗/不要扫蓝牙都不触发），
 * 模型层 bluetooth_manage 不在只读白名单、计划模式只读名单
 * 已移除，疑问句模型调用同样拦。打开/关闭蓝牙仍归开关工具。
 */
private class BluetoothTool : Tool {
    override val name = "蓝牙管理"
    override val nameEn = "bluetooth_manage"
    override val description =
        "蓝牙：扫描附近设备（15秒自动停）/连接蓝牙耳机等设备/" +
            "看已配对列表/连接状态。例：扫蓝牙；连接蓝牙耳机；" +
            "蓝牙配对了哪些；耳机连上了吗"
    override val paramsSchema =
        "{\"type\":\"object\",\"properties\":{\"text\":" +
            "{\"type\":\"string\",\"description\":" +
            "\"完整中文指令，如「扫蓝牙」「连接蓝牙耳机」" +
            "「连接蓝牙 小米耳机」\"}},\"required\":[\"text\"]}"
    override val risk = Risk.SAFE

    override fun match(text: String): Boolean =
        BluetoothLogic.parseIntent(text) != BtIntent.None

    override fun describe(text: String) = "执行「$name」：" +
        LogRedact.redact(text).take(120)

    override fun run(ctx: Context, text: String): ToolResult {
        // 模型可能传 JSON 形状，取 text 字段再解析意图
        val inner = if (text.trim().startsWith("{")) {
            runCatching {
                org.json.JSONObject(text.trim()).optString("text")
            }.getOrDefault(text)
        } else text
        return when (val intent = BluetoothLogic.parseIntent(inner)) {
            BtIntent.Scan -> BluetoothHub.scan(ctx)
                .let { ToolResult(it.ok, it.text) }
            is BtIntent.Connect -> BluetoothHub.connect(ctx, intent.target)
                .let { ToolResult(it.ok, it.text) }
            BtIntent.ListBonded -> BluetoothHub.bondedDevices(ctx)
                .let { ToolResult(it.ok, it.text) }
            BtIntent.Status -> BluetoothHub.statusText(ctx)
                .let { ToolResult(it.ok, it.text) }
            BtIntent.None -> ToolResult(false,
                "没听清蓝牙要办什么，没办成。告诉我是扫描、连接" +
                    "还是看已配对就行")
        }
    }
}

private fun bluetoothTool(): Tool = BluetoothTool()

/* ================= 交互式终端会话 ================= */

private object TerminalSessions {
    class Session(val proc: Process) {
        val out = StringBuilder()
        @Volatile var lastUse = System.currentTimeMillis()
        val reader: Thread = AppExecutors.newDaemonThread(
            "ap1-term-session") {
            runCatching {
                proc.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(2048)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        synchronized(out) {
                            out.append(buf, 0, n)
                            if (out.length > 60000)
                                out.delete(0, out.length - 60000)
                        }
                    }
                }
            }.onFailure { AppLog.swallowed("Ap1DeviceTools", it) }
        }.apply { start() }
    }

    val sessions = ConcurrentHashMap<String, Session>()

    /** 空闲超过 10 分钟的会话回收（进程+读线程），防长驻泄漏。 */
    const val IDLE_MS = 10 * 60 * 1000L

    fun reapIdle(now: Long = System.currentTimeMillis()): Int {
        var reaped = 0
        sessions.entries.removeAll { (_, sess) ->
            val idle = now - sess.lastUse > IDLE_MS
            if (idle || !sess.proc.isAlive) {
                runCatching { sess.proc.destroyForcibly() }.onFailure { AppLog.swallowed("Ap1DeviceTools", it) }
                reaped++
                true
            } else false
        }
        return reaped
    }

    fun open(ctx: Context, name: String): Session? {
        reapIdle()
        sessions[name]?.let {
            if (it.proc.isAlive) {
                it.lastUse = System.currentTimeMillis()
                return it
            }
            sessions.remove(name)
        }
        if (sessions.size >= 3) return null
        val proc = runCatching {
            ProcessBuilder("/system/bin/sh")
                .directory(
                    android.os.Environment
                        .getExternalStoragePublicDirectory(
                            android.os.Environment.DIRECTORY_DOWNLOADS)
                        .takeIf { it.isDirectory } ?: ctx.filesDir)
                .redirectErrorStream(true)
                .apply {
                    environment()["HOME"] = ctx.filesDir.absolutePath
                    environment()["TMPDIR"] = ctx.cacheDir.absolutePath
                    environment()["PATH"] =
                        "/system/bin:/system/xbin:/vendor/bin:" +
                            (environment()["PATH"] ?: "")
                }.start()
        }.getOrNull() ?: return null
        val s = Session(proc)
        sessions[name] = s
        return s
    }

    fun drain(s: Session, waitMs: Long): String {
        val deadline = System.currentTimeMillis() + waitMs
        var lastLen = -1
        while (System.currentTimeMillis() < deadline) {
            val len = synchronized(s.out) { s.out.length }
            if (len == lastLen && len > 0) break
            lastLen = len
            Thread.sleep(200)
        }
        return synchronized(s.out) {
            val text = s.out.toString()
            s.out.setLength(0)
            text
        }
    }

    /**
     * 等退出码标记出现（命令真跑完的证据）或超时/进程死。
     * 返回 (标记前输出, 退出码)；退出码 null = 没等到，
     * 调用方必须报未确认成功，不许假成功。
     */
    fun drainUntilExit(s: Session, marker: String,
                       waitMs: Long): Pair<String, Int?> {
        val deadline = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < deadline) {
            val snap = synchronized(s.out) { s.out.toString() }
            val idx = snap.indexOf(marker)
            if (idx >= 0) {
                val tail = snap.substring(idx + marker.length)
                val code = cachedRegexAp1DeviceTools6.find(tail)
                    ?.groupValues?.get(1)?.toIntOrNull()
                if (code != null) {
                    synchronized(s.out) { s.out.setLength(0) }
                    return snap.substring(0, idx)
                        .trimEnd('\n', '\r') to code
                }
            }
            if (!s.proc.isAlive) break
            Thread.sleep(150)
        }
        val rest = synchronized(s.out) {
            val text = s.out.toString()
            s.out.setLength(0)
            text
        }
        return rest to null
    }
}

private fun terminalSessionTool() = Ap1Tool(
    "终端会话", "terminal_session",
    "长驻终端会话（cd/export 保留）：开会话/在会话里执行/关会话/列会话。" +
        "例：开终端会话 工作；在会话工作里执行 pwd；关终端会话 工作",
    listOf("终端会话", "会话里执行"),
    Risk.CONFIRM, contentBody = true
) { ctx, text ->
    val t = text.trim()
    when {
        listOf("列", "有哪些").any { it in t } &&
            "执行" !in t -> {
            TerminalSessions.reapIdle()
            val names = TerminalSessions.sessions.keys.toList()
            if (names.isEmpty()) ToolResult(true,
                "没有开着的终端会话。说「开终端会话 工作」开一个")
            else ToolResult(true, "开着的终端会话 " + names.size +
                " 个：" + names.joinToString("、"))
        }
        "关" in t && "执行" !in t -> {
            val name = t.substringAfter("会话").trim()
                .trim('「', '」', '：', ':', ' ')
                .ifBlank { "默认" }
            val s = TerminalSessions.sessions.remove(name)
            if (s == null) ToolResult(false,
                "没有叫「$name」的终端会话")
            else {
                runCatching {
                    s.proc.outputStream.write("exit\n".toByteArray())
                    s.proc.outputStream.flush()
                }.onFailure { AppLog.swallowed("Ap1DeviceTools", it) }
                Thread.sleep(300)
                if (s.proc.isAlive) s.proc.destroyForcibly()
                ToolResult(true, "终端会话「$name」已关")
            }
        }
        "执行" in t -> {
            val m = cachedRegexAp1DeviceTools7.find(t)
            val name = m?.groupValues?.get(1)?.ifBlank { "默认" }
                ?: "默认"
            val cmd = m?.groupValues?.get(2)?.trim().orEmpty()
            if (cmd.isBlank()) ToolResult(false,
                "没执行：还没说跑什么命令，告诉我命令就跑")
            else {
                val danger = TerminalEngine.dangerOf(cmd)
                if (danger.first == TerminalEngine.Danger.BLOCKED)
                    ToolResult(false, danger.second)
                else {
                    val s = TerminalSessions.open(ctx, name)
                    if (s == null) ToolResult(false,
                        "终端会话开不起来（最多同时3个）")
                    else {
                        s.lastUse = System.currentTimeMillis()
                        // 上一条的后续输出不静默丢，带进本次结果
                        val leftover = TerminalSessions.drain(s, 100)
                        // 退出码标记：命令后 echo 标记+$?，等到
                        // 标记才算真跑完并拿到退出码（审计：
                        // 原来无输出也报成功，是假成功）
                        val marker = "__AP_EXIT_" +
                            System.nanoTime().toString(36) + "__"
                        val ok = runCatching {
                            s.proc.outputStream.write(
                                (cmd + "\necho " + marker +
                                    "\$?\n").toByteArray())
                            s.proc.outputStream.flush()
                        }.isSuccess
                        if (!ok) {
                            TerminalSessions.sessions.remove(name)
                            runCatching { s.proc.destroyForcibly() }.onFailure { AppLog.swallowed("Ap1DeviceTools", it) }
                            ToolResult(false,
                                "命令没送进会话，会话可能已死，" +
                                    "已回收，重新开会话再试")
                        } else {
                            val (out, code) =
                                TerminalSessions.drainUntilExit(
                                    s, marker, 8000)
                            s.lastUse = System.currentTimeMillis()
                            val body = (if (leftover.isNotBlank())
                                "（上一条后续输出）\n" +
                                    leftover.take(2000) + "\n"
                                else "") + out
                            val shown = body.take(6000) +
                                if (body.length > 6000)
                                    "\n…（输出太长，只显示前6000字，" +
                                        "共 " + body.length + " 字）"
                                else ""
                            when {
                                code == null && !s.proc.isAlive -> {
                                    TerminalSessions.sessions
                                        .remove(name)
                                    ToolResult(false,
                                        "会话「$name」执行「" +
                                            cmd.take(80) +
                                            "」后进程已退出" +
                                            "（可能执行了 exit），" +
                                            "没确认成功，会话已回收。" +
                                            "输出：\n" + shown
                                                .ifBlank { "（无输出）" })
                                }
                                code == null -> ToolResult(false,
                                    "会话「$name」执行「" +
                                        cmd.take(80) +
                                        "」8秒内没回退出码，" +
                                        "可能还在跑，没确认成功；" +
                                        "会话保留着，稍后再执行" +
                                        "空命令看后续。输出：\n" +
                                        shown.ifBlank { "（暂无输出）" })
                                code == 0 -> ToolResult(true,
                                    "会话「$name」执行「" +
                                        cmd.take(80) +
                                        "」完成（退出码 0）输出：\n" +
                                        shown.ifBlank { "（无输出）" })
                                else -> ToolResult(false,
                                    "会话「$name」执行「" +
                                        cmd.take(80) +
                                        "」失败（退出码 " + code +
                                        "）输出：\n" +
                                        shown.ifBlank { "（无输出）" })
                            }
                        }
                    }
                }
            }
        }
        listOf("开", "新建", "创建", "启动").none { it in t } ->
            ToolResult(false,
                "没看懂要对终端会话做什么，没办成。" +
                    "告诉我是开、关、列出，还是在哪个会话里跑什么命令")
        else -> {
            val name = t.substringAfter("会话").trim()
                .trim('「', '」', '：', ':', ' ')
                .ifBlank { "默认" }
            val s = TerminalSessions.open(ctx, name)
            if (s == null) ToolResult(false,
                "终端会话开不起来（最多同时3个，先关一个）")
            else ToolResult(true, "终端会话「$name」已开（目录 Download，" +
                "cd/export 会保留）。说「在会话" + name +
                "里执行 pwd」试试")
        }
    }
}

object Ap1DeviceTools {
    fun packs(): List<Pair<PluginManifest, Plugin>> = listOf(
        ap1Pack("ap1_ui", "精细界面操作", listOf(uiTool()),
            "AP1自动操作：点/双击/长按/输入/等元素/滚动找"),
        ap1Pack("ap1_app_manager", "应用管理",
            listOf(appManagerTool(), appSnapshotWatchTool()),
            "AP1系统工具：列应用/装APK/卸载/停止+" +
                "应用快照对比/关注清单"),
        ap1Pack("ap1_location", "定位", listOf(locationTool()),
            "AP1定位：查当前位置"),
        ap1Pack("ap1_system_setting", "系统设置项",
            listOf(systemSettingTool()),
            "AP1系统设置白名单：息屏/字体/旋转"),
        ap1Pack("ap1_bluetooth", "蓝牙管理", listOf(bluetoothTool()),
            "AP1蓝牙：扫描附近设备/连接耳机/配对列表与状态"),
        ap1Pack("ap1_terminal_session", "终端会话",
            listOf(terminalSessionTool()),
            "AP1交互式终端：长驻会话保留目录与变量"),
        browserDeepPack()
    )
}

/* ================= 浏览器深度操作 ================= */

private class BrowserExtraTool(
    override val name: String, override val nameEn: String,
    override val description: String, private val keys: List<String>,
    private val action: String
) : Tool {
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"目标元素文字或指令原文"},"selector":{"type":"string","description":"CSS选择器，可选"},"value":{"type":"string","description":"JS代码/选项/按键名，按工具而定"}},"required":["text"]}"""
    override val risk = Risk.CONFIRM

    override fun match(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 4000) return false
        if (listOf("不要", "别", "不用").any { s.startsWith(it) })
            return false
        if (listOf("怎么", "如何", "教程", "什么意思", "有什么用")
                .any { it in s }) return false
        return keys.any { it in s }
    }

    // 网页填表/JS 原文可能带密码令牌，describe 先脱敏
    override fun describe(text: String) = "执行「$name」：" +
        LogRedact.redact(text).take(120)

    override fun run(ctx: Context, text: String): ToolResult {
        if (paymentConfirmNeeded(nameEn, text))
            return ToolResult(false,
                "这一步碰到付款/下单，先确认付款再执行，没办成")
        // 已确认的付款标记不进参数解析（统一标记处理）
        val cleanText = stripPaymentMarker(text)
        val params = if (cleanText.trim().startsWith("{"))
            runCatching {
                org.json.JSONObject(cleanText.trim())
            }.getOrNull()
        else null
        val targetText = params?.optString("text").orEmpty()
            .ifBlank { cleanText.trim() }
        val selector = params?.optString("selector").orEmpty()
        var value = params?.optString("value").orEmpty()
        var target = targetText
        when (action) {
            "eval" -> {
                if (value.isBlank()) {
                    value = targetText
                        .substringAfter("执行JS", "")
                        .substringAfter("运行JS", "")
                        .substringAfter("网页JS", "")
                        .trim().trim('：', ':', ' ')
                }
                if (value.isBlank()) return ToolResult(false,
                    "没给出要执行的 JS 代码，没办成")
                target = ""
            }
            "press" -> {
                if (value.isBlank()) value = when {
                    "回车" in targetText -> "Enter"
                    "退出" in targetText || "Esc" in targetText -> "Escape"
                    "Tab" in targetText -> "Tab"
                    "下" in targetText -> "ArrowDown"
                    "上" in targetText -> "ArrowUp"
                    else -> "Enter"
                }
                target = ""
            }
            "select" -> {
                if (value.isBlank()) {
                    val m = cachedRegexAp1DeviceTools8.find(targetText)
                    value = m?.groupValues?.get(1)?.trim().orEmpty()
                    target = ""
                }
                if (value.isBlank()) return ToolResult(false,
                    "还差要选哪个选项，告诉我选哪个就行，未选择")
            }
            "wait" -> {
                target = cachedRegexAp1DeviceTools1.find(targetText)
                    ?.groupValues?.get(1)
                    ?: targetText.substringAfter("等网页")
                        .substringBefore("出现").trim()
                        .trim('「', '」', ' ')
                if (target.isBlank()) return ToolResult(false,
                    "还差要等什么出现，告诉我等什么就行，未等待")
            }
            "hover" -> {
                target = cachedRegexAp1DeviceTools1.find(targetText)
                    ?.groupValues?.get(1)
                    ?: targetText.substringAfter("悬停").trim()
                        .trim('「', '」', ' ')
            }
        }
        val out = com.xlm.aperiolite.core.BrowserAutomation.execute(
            ctx, action, targetText = target, selector = selector,
            value = value)
        return ToolResult(out.ok, out.text)
    }
}

internal fun browserDeepPack(): Pair<PluginManifest, Plugin> =
    ap1Pack("ap1_browser_deep", "浏览器深度操作", listOf(
        BrowserExtraTool("网页执行JS", "browser_eval",
            "在通用浏览器当前页执行 JS 并返回结果，如 document.title",
            listOf("执行JS", "运行JS", "网页JS"), "eval"),
        BrowserExtraTool("网页悬停", "browser_hover",
            "悬停网页元素触发下拉菜单。例：网页悬停「更多」",
            listOf("网页悬停", "悬停网页"), "hover"),
        BrowserExtraTool("网页选下拉", "browser_select",
            "选网页下拉框选项。例：网页选「北京」",
            listOf("网页选", "选下拉"), "select"),
        BrowserExtraTool("等网页元素", "browser_wait",
            "等网页文字出现（最多20秒）。例：等网页「加载完成」出现",
            listOf("等网页"), "wait"),
        BrowserExtraTool("网页按键", "browser_press",
            "在网页里按键：回车/退出/Tab/方向键。例：网页按回车",
            listOf("网页按"), "press"),
        BrowserExtraTool("网页控制台", "browser_console",
            "看网页控制台报错和最近网络请求。例：看网页报错",
            listOf("网页报错", "网页控制台", "控制台日志"), "console")
    ), "AP1浏览器深度：JS/悬停/下拉/等待/按键/控制台")
