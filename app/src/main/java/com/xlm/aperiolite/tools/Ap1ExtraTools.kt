package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.BrowserAutomation
import com.xlm.aperiolite.ui.BrowserHostService
import com.xlm.aperiolite.core.ConnectorRegistry
import com.xlm.aperiolite.data.LearningStore
import com.xlm.aperiolite.data.ThinkingLevel

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Environment
import androidx.core.app.NotificationCompat
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AtomicFileStore
import com.xlm.aperiolite.core.OneShotChat
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.core.PluginRefreshSignal
import com.xlm.aperiolite.core.CapabilityHub
import com.xlm.aperiolite.core.syncFromPluginRegistry
import com.xlm.aperiolite.core.CapabilityScanner
import com.xlm.aperiolite.core.PermissionGuard
import com.xlm.aperiolite.core.ServiceGuard
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.core.onceFinisher
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.data.theme
import com.xlm.aperiolite.data.bubbleStyle
import com.xlm.aperiolite.data.bubbleOpacity
import com.xlm.aperiolite.data.bubbleBorderEnabled
import com.xlm.aperiolite.data.dotStyle
import com.xlm.aperiolite.data.dotSize
import com.xlm.aperiolite.data.dotOpacity
import com.xlm.aperiolite.data.wallpaperMode
import com.xlm.aperiolite.data.wallpaperBlur
import com.xlm.aperiolite.data.wallpaperDim
import com.xlm.aperiolite.data.chatFontScale
import com.xlm.aperiolite.data.dotUseAppTheme
import com.xlm.aperiolite.data.dotTint
import com.xlm.aperiolite.data.dotCustomColor
import com.xlm.aperiolite.data.dotImageShape
import com.xlm.aperiolite.data.dotImageRing
import com.xlm.aperiolite.data.userBubbleColor
import com.xlm.aperiolite.data.aiBubbleColor
import com.xlm.aperiolite.data.bubbleTextMode
import com.xlm.aperiolite.data.bubbleTextColor
import com.xlm.aperiolite.data.dotAccentColor
import com.xlm.aperiolite.data.dotGlow
import com.xlm.aperiolite.data.dotMotion
import com.xlm.aperiolite.data.dotCoreScale
import com.xlm.aperiolite.data.setSelfAppearanceStringSync
import com.xlm.aperiolite.data.setSelfAppearanceFloatSync
import com.xlm.aperiolite.data.setSelfAppearanceIntSync
import com.xlm.aperiolite.data.setSelfAppearanceBooleanSync
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexAp1ExtraTools1 by lazy { Regex("每\\s*(\\d+)\\s*小时") }
private val cachedRegexAp1ExtraTools2 by lazy { Regex("@[^|]+\\|([^|]+)\\|([A-Z]+)\\|") }
private val cachedRegexAp1ExtraTools3 by lazy { Regex("([\\u4e00-\\u9fa5]{2,10})到([\\u4e00-\\u9fa5]{2,10})") }
private val cachedRegexAp1ExtraTools4 by lazy { Regex(".*?(查火车票|火车票|余票|查火车)") }
private val cachedRegexAp1ExtraTools5 by lazy { Regex("(明天|后天|今天).*") }
private val cachedRegexAp1ExtraTools6 by lazy { Regex("(\\d{4})-(\\d{1,2})-(\\d{1,2})") }
private val cachedRegexAp1ExtraTools7 by lazy { Regex("(\\d{1,2})月(\\d{1,2})[日号]") }
private val cachedRegexAp1ExtraTools8 by lazy { Regex("([\\u4e00-\\u9fa5A-Za-z0-9]{2,20})附近") }
private val cachedRegexAp1ExtraTools9 by lazy { Regex("^(查|找|看看|看)") }
private val cachedRegexAp1ExtraTools10 by lazy { Regex("https?://[^\\s，。]+") }
private val cachedRegexAp1ExtraTools11 by lazy { Regex("\"play_addr\"\\s*:\\s*\\{[^}]*\"url_list\"\\s*:\\s*" +
                "\\[\"([^\"]+)\"") }
private val cachedRegexAp1ExtraTools12 by lazy { Regex("\"playAddr\"\\s*:\\s*\"([^\"]+)\"") }
private val cachedRegexAp1ExtraTools13 by lazy { Regex("https://[^\"'\\\\ ]+\\.mp4[^\"'\\\\ ]*") }
private val cachedRegexAp1ExtraTools14 by lazy { Regex("[\\w\\-\\u4e00-\\u9fa5（）()]+\\.(jpg|jpeg|png|webp)",
            RegexOption.IGNORE_CASE) }

/**
 * AP1 生态补齐：工作流导入导出 / 主动消息 / 12306余票 /
 * 附近地点 / 抖音视频保存 / 自我状态与低风险设置管理。
 * 全部真接口、失败明说；不购票、不碰登录态。
 */

private fun workflowIoTool() = Ap1Tool(
    "工作流导入导出", "workflow_io",
    "导出工作流到 Download/ap2-workflows.json，或从文件导入。" +
        "条件步写法：指令前加「如果上一步成功：」或「如果上一步失败：」。" +
        "例：导出工作流；导入工作流 Download/ap2-workflows.json",
    listOf("导出工作流", "导入工作流"),
    Risk.CONFIRM
) { ctx, text ->
    val t = text.trim()
    if ("导出" !in t && "导入" !in t)
        return@Ap1Tool ToolResult(false,
            "没看懂要导出还是导入工作流，没办成，告诉我做哪个就行")
    if ("导出" in t) {
        val data = WorkflowPlanStore.load(ctx)
        if (data.workflows.isEmpty())
            ToolResult(true, "还没有工作流，没什么可导出")
        else {
            val arr = JSONArray()
            data.workflows.forEach { w ->
                arr.put(JSONObject().put("name", w.name)
                    .put("hour", w.hour).put("minute", w.minute)
                    .put("days", JSONArray(w.days.sorted()))
                    .put("commands", JSONArray(w.commands))
                    .put("enabled", w.enabled))
            }
            val dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS)
            val file = File(dir, "ap2-workflows.json")
            val ok = runCatching {
                AtomicFileStore.writeText(file, JSONObject()
                    .put("version", 1).put("workflows", arr)
                    .toString(2),
                    AtomicFileStore.Options(rethrow = true))
                file.isFile && file.length() > 0
            }.getOrDefault(false)
            if (ok) ToolResult(true, "已导出 " + data.workflows.size +
                " 个工作流到 Download/ap2-workflows.json")
            else ToolResult(false, "导出失败，文件没写成")
        }
    } else {
        val path = ap1PathInText(t)
        val file = path?.let { ap1StorageFile(it) }
            ?: ap1FindByName(ctx, "ap2-workflows.json")
        when {
            file == null || !file.isFile -> ToolResult(false,
                "没找到工作流文件，未导入，告诉我文件路径就行")
            file.length() > 512 * 1024 -> ToolResult(false,
                "工作流文件太大，未导入")
            else -> {
                val root = runCatching {
                    JSONObject(file.readText())
                }.getOrNull()
                val arr = root?.optJSONArray("workflows")
                if (arr == null) ToolResult(false,
                    "这个文件不是工作流导出格式，未导入")
                else {
                    var imported = 0
                    var skipped = 0
                    val overwritten = mutableListOf<String>()
                    var cmdTruncated = 0
                    val result = WorkflowPlanStore.update(ctx) { data ->
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i)
                            val rawName = o?.optString("name")
                                .orEmpty()
                            val name = rawName.take(40)
                            val hour = o?.optInt("hour", -1) ?: -1
                            val minute = o?.optInt("minute", -1) ?: -1
                            val cmds = mutableListOf<String>()
                            val cArr = o?.optJSONArray("commands")
                            if (cArr != null) {
                                if (cArr.length() >
                                    WorkflowPlanStore.MAX_COMMANDS)
                                    cmdTruncated++
                                for (j in 0 until minOf(
                                    cArr.length(),
                                    WorkflowPlanStore.MAX_COMMANDS)) {
                                    val c = cArr.optString(j).trim()
                                    if (c.isNotEmpty()) cmds += c
                                }
                            }
                            if (name.isBlank() || hour !in 0..23 ||
                                minute !in 0..59 || cmds.isEmpty() ||
                                data.workflows.size >=
                                WorkflowPlanStore.MAX_WORKFLOWS) {
                                skipped++; continue
                            }
                            val days = mutableSetOf<Int>()
                            val dArr = o?.optJSONArray("days")
                            if (dArr != null) {
                                for (j in 0 until dArr.length()) {
                                    val d = dArr.optInt(j)
                                    if (d in 1..7) days += d
                                }
                            }
                            if (data.workflows.any {
                                    it.name == name })
                                overwritten += name
                            data.workflows.removeAll { it.name == name }
                            data.workflows += WorkflowDef(
                                UUID.randomUUID().toString(), name,
                                hour, minute, days, cmds,
                                o?.optBoolean("enabled", true) ?: true,
                                System.currentTimeMillis())
                            imported++
                        }
                        Triple(imported, skipped,
                            overwritten.toList() to cmdTruncated)
                    }
                    if (result == null) ToolResult(false,
                        "导入保存失败，未导入")
                    else if (result.first == 0) ToolResult(false,
                        "一个工作流都没导入（文件里 " + arr.length() +
                            " 个，跳过 " + result.second +
                            " 个不合规/超限的），未导入；" +
                            "检查名字/时间/指令是否齐全")
                    else {
                        runCatching {
                            WorkflowTools.rescheduleAll(ctx)
                        }.onFailure { AppLog.swallowed("Ap1ExtraTools", it) }
                        ToolResult(true, "已导入 " + result.first +
                            " 个工作流" +
                            (if (result.second > 0)
                                "，跳过 " + result.second +
                                    " 个不合规/超限的" else "") +
                            (if (result.third.first.isNotEmpty())
                                "；同名覆盖了 " +
                                    result.third.first.size + " 个旧的（" +
                                    result.third.first
                                        .joinToString("、") + "）"
                            else "") +
                            if (result.third.second > 0)
                                "；" + result.third.second +
                                    " 个工作流指令超上限，只导入前 " +
                                    WorkflowPlanStore.MAX_COMMANDS +
                                    " 条" else "")
                    }
                }
            }
        }
    }
}

/* ================= 主动消息 ================= */

object ProactiveMessages {
    // 开关+间隔是可丢设置：经 Store 代理 apply，内存立刻
    // 生效（下面 schedule 紧接着读得到），被杀至多退回旧设置
    fun enabled(ctx: Context) =
        Store.liteBool(ctx, "ap1_proactive_on", false)

    fun intervalHours(ctx: Context) =
        Store.liteInt(ctx, "ap1_proactive_hours", 6)

    fun set(ctx: Context, on: Boolean, hours: Int): Boolean =
        Store.editAsync(ctx) { ed ->
            ed.putBoolean("ap1_proactive_on", on)
                .putInt("ap1_proactive_hours", hours)
        }

    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE)
            as? AlarmManager ?: return
        val intent = Intent(ctx, ProactiveReceiver::class.java)
        val pi = PendingIntent.getBroadcast(ctx, 9137, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)
        if (!enabled(ctx)) {
            am.cancel(pi)
            return
        }
        val at = System.currentTimeMillis() +
            intervalHours(ctx).coerceIn(1, 72) * 3600_000L
        runCatching {
            if (Build.VERSION.SDK_INT >= 31 &&
                am.canScheduleExactAlarms())
                am.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, at, pi)
        }.onFailure { AppLog.swallowed("Ap1ExtraTools", it) }
    }
}

class ProactiveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        ServiceGuard.guardUnit("ProactiveReceiver") {
            onReceiveInner(context, intent)
        }
    }

    private fun onReceiveInner(context: Context, intent: Intent?) {
        val pending = goAsync()
        val finisher = pending.onceFinisher()
        val launched = AppExecutors.launch("ap1-proactive") {
            try {
                if (!ProactiveMessages.enabled(context)) return@launch
                val store = Store(context)
                val goal = Ap1State.goal(context)
                val text = runCatching {
                    OneShotChat.chat(store,
                        "现在主动给用户发一条简短消息（一两句中文）：结合" +
                            (if (goal.isNotBlank())
                                "当前目标「" + goal.take(120) + "」和"
                            else "") +
                            "当前时间，提醒或问候一句有用的，不编造" +
                            "没发生的事，不要问太多问题。",
                        Stop.token(), maxTokens = 200)
                }.getOrDefault("")
                if (text.isNotBlank()) {
                    val nm = context.getSystemService(
                        Context.NOTIFICATION_SERVICE)
                        as? NotificationManager
                    if (nm != null) {
                        if (Build.VERSION.SDK_INT >= 26) {
                            runCatching {
                                nm.createNotificationChannel(
                                    NotificationChannel(
                                        "ap2_proactive_v1",
                                        "Aperio 主动消息",
                                        NotificationManager
                                            .IMPORTANCE_DEFAULT))
                            }.onFailure { AppLog.swallowed("Ap1ExtraTools", it) }
                        }
                        val launch = context.packageManager
                            .getLaunchIntentForPackage(
                                context.packageName)
                            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        val open = launch?.let {
                            PendingIntent.getActivity(context, 9138, it,
                                PendingIntent.FLAG_UPDATE_CURRENT or
                                    PendingIntent.FLAG_IMMUTABLE)
                        }
                        val notif = NotificationCompat.Builder(
                            context, "ap2_proactive_v1")
                            .setSmallIcon(
                                android.R.drawable.ic_dialog_info)
                            .setContentTitle("Aperio")
                            .setContentText(com.xlm.aperiolite
                                .data.FakeToolCallGuard
                                .stripDirectLabels(text).trim()
                                .take(160))
                            .setStyle(NotificationCompat
                                .BigTextStyle().bigText(
                                    com.xlm.aperiolite.data
                                        .FakeToolCallGuard
                                        .stripDirectLabels(text)
                                        .trim().take(800)))
                            .setAutoCancel(true)
                            .apply {
                                if (open != null) setContentIntent(open)
                            }
                            .build()
                        runCatching { nm.notify(9139, notif) }.onFailure { AppLog.swallowed("Ap1ExtraTools", it) }
                    }
                }
                ProactiveMessages.schedule(context)
            } finally {
                finisher.finish()
            }
        }
        if (!launched) {
            // 队列满被拒：明说这次没发并立刻放行广播，
            // 不等兜底超时、更不假装已发/已排下一次
            AppLog.log("主动消息",
                "主动消息未执行：后台队列满被拒绝")
            finisher.finish()
        }
    }
}

private fun proactiveTool() = Ap1Tool(
    "主动消息", "proactive_messages",
    "AI 主动消息开关：按间隔主动发一条通知（默认关）。" +
        "例：开启主动消息 每6小时；关闭主动消息",
    listOf("主动消息", "主动找我", "主动发消息"),
    Risk.SAFE
) { ctx, text ->
    val t = text.trim()
    when {
        listOf("关", "停", "不要").any { it in t } -> {
            val ok = ProactiveMessages.set(ctx, false,
                ProactiveMessages.intervalHours(ctx))
            ProactiveMessages.schedule(ctx)
            if (ok) ToolResult(true, "主动消息已关")
            else ToolResult(false, "保存失败")
        }
        listOf("查看", "状态").any { it in t } -> ToolResult(true,
            "主动消息：" + if (ProactiveMessages.enabled(ctx))
                "开着，每 " + ProactiveMessages.intervalHours(ctx) +
                    " 小时一条"
            else "关着。说「开启主动消息 每6小时」打开")
        listOf("开启", "打开", "启用", "开").none { it in t } ->
            ToolResult(false,
                "没看懂要开还是关主动消息，没改。" +
                    "告诉我是打开、关闭还是看状态就行")
        else -> {
            val hours = cachedRegexAp1ExtraTools1.find(t)
                ?.groupValues?.get(1)?.toIntOrNull()
                ?.coerceIn(1, 72) ?: 6
            if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED)
                ToolResult(false,
                    "通知权限还没给，主动消息弹不出来。" +
                        "先在系统设置→应用→Aperio→通知里打开")
            else if (ProactiveMessages.set(ctx, true, hours)) {
                ProactiveMessages.schedule(ctx)
                ToolResult(true, "主动消息已开：每 " + hours +
                    " 小时主动发一条（结合当前目标和时间）。" +
                    "说「关闭主动消息」关")
            } else ToolResult(false, "保存失败，未开启")
        }
    }
}

/* ================= 12306 余票 ================= */

private fun stationCodes(ctx: Context): Map<String, String> {
    val cached = Store.liteString(ctx, "ap1_station_codes", "")
        .orEmpty()
    val at = Store.liteLong(ctx, "ap1_station_codes_at", 0L)
    if (cached.isNotBlank() &&
        System.currentTimeMillis() - at < 7 * 24 * 3600_000L) {
        return runCatching {
            val o = JSONObject(cached)
            o.keys().asSequence().associateWith { o.optString(it) }
        }.getOrDefault(emptyMap())
    }
    val req = Request.Builder()
        .url("https://kyfw.12306.cn/otn/resources/js/framework/" +
            "station_name.js")
        .header("User-Agent", "Mozilla/5.0 Aperio")
        .build()
    val raw = SharedHttp.client(connectSec = 10, readSec = 30,
        writeSec = 10, callSec = 45)
        .newCall(req).execute().use { r ->
            if (!r.isSuccessful) "" else
                SharedHttp.limitedTruncate(r, 2 * 1024 * 1024)
        }
    if (raw.isBlank()) return emptyMap()
    val map = mutableMapOf<String, String>()
    cachedRegexAp1ExtraTools2.findAll(raw)
        .forEach { m -> map[m.groupValues[1]] = m.groupValues[2] }
    if (map.isNotEmpty()) {
        val o = JSONObject()
        map.forEach { (k, v) -> o.put(k, v) }
        Store.editAsync(ctx) { ed ->
            ed.putString("ap1_station_codes", o.toString())
                .putLong("ap1_station_codes_at",
                    System.currentTimeMillis())
        }
    }
    return map
}

private fun trainTool() = Ap1Tool(
    "火车票余票", "train_12306",
    "查 12306 火车余票（只查不购票）。例：查火车票 北京到上海 明天",
    listOf("火车票", "余票", "12306", "查火车"),
    Risk.SAFE, contentBody = true
) { ctx, text ->
    val t = text.trim()
    val route = cachedRegexAp1ExtraTools3
        .find(t)
    if (route == null) ToolResult(false,
        "没查：还差从哪到哪，告诉我出发地和目的地就行")
    else {
        val fromName = route.groupValues[1]
            .replace(cachedRegexAp1ExtraTools4, "")
            .trim()
        val toName = route.groupValues[2]
            .replace(cachedRegexAp1ExtraTools5, "").trim()
        val cal = Calendar.getInstance()
        when {
            "后天" in t -> cal.add(Calendar.DAY_OF_YEAR, 2)
            "明天" in t -> cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        cachedRegexAp1ExtraTools6.find(t)?.let { m ->
            cal.set(m.groupValues[1].toInt(),
                m.groupValues[2].toInt() - 1,
                m.groupValues[3].toInt())
        }
        cachedRegexAp1ExtraTools7.find(t)?.let { m ->
            cal.set(Calendar.MONTH, m.groupValues[1].toInt() - 1)
            cal.set(Calendar.DAY_OF_MONTH, m.groupValues[2].toInt())
        }
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
            .format(cal.time)
        try {
            val codes = stationCodes(ctx)
            val from = codes[fromName] ?: codes.entries
                .firstOrNull { fromName in it.key }?.value
            val to = codes[toName] ?: codes.entries
                .firstOrNull { toName in it.key }?.value
            if (codes.isEmpty()) ToolResult(false,
                "12306 车站表没拉下来，余票没查成，稍后再试")
            else if (from == null || to == null) ToolResult(false,
                "车站名没对上（" + fromName + "→" + toName +
                    "），换城市名或车站全名再查")
            else {
                val url = "https://kyfw.12306.cn/otn/leftTicket/query" +
                    "?leftTicketDTO.train_date=" + date +
                    "&leftTicketDTO.from_station=" + from +
                    "&leftTicketDTO.to_station=" + to +
                    "&purpose_codes=ADULT"
                val req = Request.Builder().url(url)
                    .header("User-Agent", "Mozilla/5.0 Aperio")
                    .header("Referer",
                        "https://kyfw.12306.cn/otn/leftTicket/init")
                    .build()
                SharedHttp.client(connectSec = 10, readSec = 30,
                    writeSec = 10, callSec = 45)
                    .newCall(req).execute().use { r ->
                        val raw = SharedHttp.limitedTruncate(r,
                            1024 * 1024)
                        if (!r.isSuccessful) ToolResult(false,
                            "12306 返回 HTTP " + r.code +
                                "，余票没查成，稍后再试或用12306应用")
                        else {
                            val result = runCatching {
                                JSONObject(raw).optJSONObject("data")
                                    ?.optJSONArray("result")
                            }.getOrNull()
                            if (result == null)
                                // 解析不出 result 是接口形状变了/
                                // 被拦，不是没车，不许报查无车次
                                ToolResult(false,
                                    "12306 返回解析失败，余票没查成，" +
                                        "稍后再试或用12306应用")
                            else if (result.length() == 0)
                                ToolResult(true, date + " " + fromName +
                                    "→" + toName +
                                    " 没查到车次（可能还没开售或无直达）")
                            else {
                                val seatNames = listOf(
                                    32 to "商务", 31 to "一等",
                                    30 to "二等", 23 to "软卧",
                                    28 to "硬卧", 29 to "硬座",
                                    26 to "无座")
                                val lines = (0 until minOf(
                                    result.length(), 15))
                                    .mapNotNull { i ->
                                        val f = result.optString(i)
                                            .split('|')
                                        if (f.size < 33) null
                                        else {
                                            val seats = seatNames
                                                .mapNotNull { (idx, n) ->
                                                    val v = f[idx]
                                                    if (v.isBlank() ||
                                                        v == "无" ||
                                                        v == "--") null
                                                    else n + v
                                                }
                                            f[3] + " " + f[8] + "→" +
                                                f[9] + "（" + f[10] +
                                                "）" +
                                                if (seats.isEmpty())
                                                    " 无票"
                                                else " " + seats
                                                    .joinToString(" ")
                                        }
                                    }
                                if (lines.isEmpty()) ToolResult(false,
                                    "12306 返回了 " + result.length() +
                                        " 条但一条都解析不出，" +
                                        "余票没查成，稍后再试")
                                else ToolResult(true, date + " " +
                                    fromName + "→" + toName + " 共 " +
                                    result.length() + " 趟：\n" +
                                    lines.joinToString("\n") +
                                    if (result.length() > 15)
                                        "\n…（只列前15趟）" else "")
                            }
                        }
                    }
            }
        } catch (e: Exception) {
            if (Stop.shouldAbort())
                ToolResult(false, "已停止，余票未查完")
            else ToolResult(false,
                "余票查询失败（12306 可能拦了），稍后再试或用12306应用")
        }
    }
}

/* ================= 附近地点 ================= */

private fun nearbyTool() = Ap1Tool(
    "附近地点", "nearby_poi",
    "查附近地点（药店/餐厅/医院/银行/超市/停车场等，OpenStreetMap）。" +
        "例：附近的药店；天安门附近的餐厅",
    listOf("附近的", "附近有", "周边"),
    Risk.SAFE, contentBody = true
) { ctx, text ->
    val t = text.trim()
    // OSM 标签键各不同：酒店是 tourism=hotel、超市/便利店
    // 是 shop=*，全塞 amenity 查不到（审计标签写错）
    val amenityMap = mapOf(
        "药店" to ("amenity" to "pharmacy"),
        "餐厅" to ("amenity" to "restaurant"),
        "饭店" to ("amenity" to "restaurant"),
        "医院" to ("amenity" to "hospital"),
        "银行" to ("amenity" to "bank"),
        "超市" to ("shop" to "supermarket"),
        "停车场" to ("amenity" to "parking"),
        "加油站" to ("amenity" to "fuel"),
        "厕所" to ("amenity" to "toilets"),
        "咖啡" to ("amenity" to "cafe"),
        "学校" to ("amenity" to "school"),
        "酒店" to ("tourism" to "hotel"),
        "便利店" to ("shop" to "convenience"),
        "市场" to ("amenity" to "marketplace"))
    val kind = amenityMap.keys.firstOrNull { it in t }
    if (kind == null) ToolResult(false,
        "没查：还没说找什么，告诉我想找的店或地点就行")
    else {
        try {
            var lat: Double? = null
            var lon: Double? = null
            var centerLabel = "当前位置"
            val place = cachedRegexAp1ExtraTools8
                .find(t)?.groupValues?.get(1)
                ?.replace(cachedRegexAp1ExtraTools9, "")?.trim()
            if (!place.isNullOrBlank() && place !in listOf("我", "这里")) {
                val req = Request.Builder()
                    .url("https://nominatim.openstreetmap.org/search" +
                        "?format=json&limit=1&q=" +
                        URLEncoder.encode(place, "UTF-8"))
                    .header("User-Agent", "Aperio/1.0 (personal assistant)")
                    .build()
                SharedHttp.client(connectSec = 10, readSec = 20,
                    writeSec = 10, callSec = 30)
                    .newCall(req).execute().use { r ->
                        val raw = SharedHttp.limitedTruncate(r,
                            256 * 1024)
                        val arr = runCatching { JSONArray(raw) }
                            .getOrNull()
                        val o = arr?.optJSONObject(0)
                        lat = o?.optString("lat")?.toDoubleOrNull()
                        lon = o?.optString("lon")?.toDoubleOrNull()
                        centerLabel = place
                    }
            }
            if (!place.isNullOrBlank() &&
                place !in listOf("我", "这里") &&
                (lat == null || lon == null))
                return@Ap1Tool ToolResult(false,
                    "「" + place + "」这个地点没定位到，未查；" +
                        "换个地名，或告诉我按我当前位置找" + kind)
            if (lat == null) {
                val granted = ctx.checkSelfPermission(
                    android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED ||
                    ctx.checkSelfPermission(
                        android.Manifest.permission
                            .ACCESS_COARSE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
                if (!granted) return@Ap1Tool ToolResult(false,
                    "没给定位权限，也还差以哪为中心，未查。" +
                        "告诉我以哪个地点为中心，或先给定位权限")
                val lm = ctx.getSystemService(Context.LOCATION_SERVICE)
                    as? LocationManager
                val loc = listOf(LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER)
                    .mapNotNull { p ->
                        runCatching { lm?.getLastKnownLocation(p) }
                            .getOrNull()
                    }.maxByOrNull { it.time }
                lat = loc?.latitude; lon = loc?.longitude
            }
            if (lat == null || lon == null) ToolResult(false,
                "拿不到中心位置，未查。告诉我以哪个地点为中心就行")
            else {
                val (tagKey, tagVal) = amenityMap[kind]!!
                val query = "[out:json][timeout:20];" +
                    "(node[\"$tagKey\"=\"$tagVal\"](around:2000," +
                    "$lat,$lon);" +
                    "way[\"$tagKey\"=\"$tagVal\"](around:2000," +
                    "$lat,$lon););out center 20;"
                val req = Request.Builder()
                    .url("https://overpass-api.de/api/interpreter")
                    .header("User-Agent", "Aperio/1.0")
                    .post(FormBody.Builder()
                        .add("data", query).build())
                    .build()
                SharedHttp.client(connectSec = 10, readSec = 40,
                    writeSec = 10, callSec = 60)
                    .newCall(req).execute().use { r ->
                        val raw = SharedHttp.limitedTruncate(r,
                            1024 * 1024)
                        if (!r.isSuccessful) ToolResult(false,
                            "地点服务返回 HTTP " + r.code + "，没查成")
                        else {
                            val elements = runCatching {
                                JSONObject(raw).optJSONArray("elements")
                            }.getOrNull()
                            val items = mutableListOf<Pair<Double, String>>()
                            if (elements != null) {
                                for (i in 0 until elements.length()) {
                                    val e = elements.optJSONObject(i)
                                        ?: continue
                                    val tags = e.optJSONObject("tags")
                                        ?: JSONObject()
                                    val name = tags.optString("name")
                                    if (name.isBlank()) continue
                                    val elat = e.optDouble("lat",
                                        e.optJSONObject("center")
                                            ?.optDouble("lat") ?: lat!!)
                                    val elon = e.optDouble("lon",
                                        e.optJSONObject("center")
                                            ?.optDouble("lon") ?: lon!!)
                                    val dist = haversine(
                                        lat!!, lon!!, elat, elon)
                                    val addr = listOf(
                                        tags.optString("addr:street"),
                                        tags.optString("addr:housenumber"))
                                        .filter { it.isNotBlank() }
                                        .joinToString(" ")
                                    items += dist to (name + "（约" +
                                        dist.toInt() + "米）" +
                                        if (addr.isNotBlank())
                                            " " + addr else "")
                                }
                            }
                            if (elements == null) ToolResult(false,
                                "地点服务返回解析失败，没查成，稍后再试")
                            else if (items.isEmpty()) ToolResult(true,
                                centerLabel + "附近2公里没查到" + kind +
                                    "（地图数据可能不全，打开地图应用再看）")
                            else ToolResult(true, centerLabel +
                                "附近的" + kind + "共 " + items.size +
                                " 个：\n" + items.sortedBy { it.first }
                                    .take(12).joinToString("\n") {
                                        "- " + it.second
                                    })
                        }
                    }
            }
        } catch (e: Exception) {
            if (Stop.shouldAbort())
                ToolResult(false, "已停止，未查完")
            else ToolResult(false, "附近地点查询失败，检查网络")
        }
    }
}

private fun haversine(
    lat1: Double, lon1: Double, lat2: Double, lon2: Double
): Double {
    val r = 6371000.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
        Math.cos(Math.toRadians(lat1)) *
        Math.cos(Math.toRadians(lat2)) *
        Math.sin(dLon / 2) * Math.sin(dLon / 2)
    return r * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
}

/* ================= 抖音保存 / 自我管理 ================= */

/**
 * 抖音域名白名单（审计 2026-12-21：原下载无上限，任意
 * 链接/任意 playUrl 都下）。分享页只认抖音域名，视频直链
 * 只认抖音及其 CDN 域名后缀，https only。
 */
internal fun douyinHostAllowed(url: String,
                               video: Boolean): Boolean {
    if (!url.startsWith("https://")) return false
    val host = HostGuard.hostOf(url)
    if (host.isEmpty()) return false
    val suffixes = if (video) listOf(
        "douyin.com", "iesdouyin.com", "douyinvod.com",
        "zjcdn.com", "snssdk.com", "bytecdn.cn", "pstatp.com")
    else listOf("douyin.com", "iesdouyin.com")
    return suffixes.any { host == it || host.endsWith("." + it) }
}

private fun douyinTool() = Ap1Tool(
    "保存抖音视频", "douyin_download",
    "把抖音分享链接的视频保存到 Download（只处理你发的链接）。" +
        "例：保存抖音 https://v.douyin.com/xxxx",
    listOf("保存抖音", "下载抖音", "抖音视频保存"),
    Risk.CONFIRM, contentBody = true
) { _, text ->
    val url = cachedRegexAp1ExtraTools10.find(text)?.value
    if (url == null) ToolResult(false,
        "没找到抖音链接，未保存。把分享链接发给我就行")
    else if (!douyinHostAllowed(url, video = false))
        ToolResult(false,
            "这不是抖音的 https 链接，未下载。只处理 " +
                "v.douyin.com / www.douyin.com 这类分享链接")
    else try {
        val http = SharedHttp.client(connectSec = 10, readSec = 30,
            writeSec = 10, callSec = 60)
        val pageReq = Request.Builder().url(url)
            .header("User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
                    "Chrome/120 Mobile Safari/537.36")
            .build()
        // 重定向后的最终地址也必须还在抖音域名内
        var pageOk = false
        val html = http.newCall(pageReq).execute().use { r ->
            pageOk = r.isSuccessful &&
                douyinHostAllowed(r.request.url.toString(),
                    video = false)
            if (!pageOk) "" else
                SharedHttp.limitedTruncate(r, 2 * 1024 * 1024)
        }
        val playUrl = listOf(
            cachedRegexAp1ExtraTools11,
            cachedRegexAp1ExtraTools12,
            cachedRegexAp1ExtraTools13
        ).firstNotNullOfOrNull { re ->
            re.find(html)?.let { m ->
                (m.groupValues.getOrNull(1) ?: m.value)
                    .replace("\\u002F", "/").replace("\\/", "/")
                    .replace("&amp;", "&")
            }
        }
        when {
            !pageOk -> ToolResult(false,
                "抖音分享页打不开或跳到了非抖音地址，未保存")
            playUrl.isNullOrBlank() -> ToolResult(false,
                "这个链接里没解析出视频地址（抖音改版或需要登录），未保存")
            !douyinHostAllowed(playUrl, video = true) ->
                ToolResult(false,
                    "解析出的视频地址不在抖音域名内，未下载")
            else -> {
                val dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS)
                val file = File(dir, "douyin-" +
                    SimpleDateFormat("MMdd-HHmmss", Locale.CHINA)
                        .format(Date()) + ".mp4")
                val dlReq = Request.Builder().url(playUrl)
                    .header("User-Agent", "Mozilla/5.0 Aperio")
                    .header("Referer", "https://www.douyin.com/")
                    .build()
                // 大小上限 200MB 流式计数，超了停下删掉；
                // 类型必须是视频，落盘后再验 mp4 文件头
                val maxBytes = 200L * 1024 * 1024
                var failReason = ""
                val ok = http.newCall(dlReq).execute().use { r ->
                    val type = r.header("Content-Type")
                        ?.substringBefore(';')?.trim()?.lowercase()
                        .orEmpty()
                    when {
                        !r.isSuccessful -> {
                            failReason = "视频地址返回 HTTP " +
                                r.code
                            false
                        }
                        !douyinHostAllowed(
                            r.request.url.toString(),
                            video = true) -> {
                            failReason =
                                "视频重定向到了非抖音域名"
                            false
                        }
                        type.isNotEmpty() &&
                            !type.startsWith("video/") &&
                            type != "application/octet-stream" -> {
                            failReason = "返回的不是视频（" +
                                type + "）"
                            false
                        }
                        (r.body?.contentLength() ?: -1) >
                            maxBytes -> {
                            failReason = "视频超过 200MB 上限"
                            false
                        }
                        else -> {
                            val body = r.body ?: return@use false
                            var total = 0L
                            var over = false
                            body.byteStream().use { input ->
                                file.outputStream().use { out ->
                                    val buf = ByteArray(64 * 1024)
                                    while (true) {
                                        if (Stop.shouldAbort()) {
                                            over = true
                                            failReason = "已停止"
                                            break
                                        }
                                        val n = input.read(buf)
                                        if (n < 0) break
                                        total += n
                                        if (total > maxBytes) {
                                            over = true
                                            failReason =
                                                "视频超过 200MB 上限"
                                            break
                                        }
                                        out.write(buf, 0, n)
                                    }
                                }
                            }
                            !over && file.isFile &&
                                file.length() > 100_000 &&
                                isMp4File(file)
                        }
                    }
                }
                if (ok) ToolResult(true, "抖音视频已保存到 Download/" +
                    file.name + "（" + (file.length() / 1048576) +
                    "MB）")
                else {
                    file.delete()
                    ToolResult(false, "视频下载失败，未保存" +
                        if (failReason.isNotEmpty())
                            "：" + failReason else "")
                }
            }
        }
    } catch (e: Exception) {
        if (Stop.shouldAbort()) ToolResult(false, "已停止，未保存")
        else ToolResult(false, "抖音视频保存失败：" +
            (e.message ?: "网络问题").take(160))
    }
}

/** mp4 文件头校验：第 4-8 字节是 ftyp，不是就不是 mp4。 */
internal fun isMp4File(file: File): Boolean = runCatching {
    file.inputStream().use { input ->
        val head = ByteArray(12)
        var read = 0
        while (read < head.size) {
            val n = input.read(head, read, head.size - read)
            if (n < 0) break
            read += n
        }
        read >= 8 && String(head, 4, 4, Charsets.US_ASCII) == "ftyp"
    }
}.getOrDefault(false)

/**
 * 自身头像更换请求桥：工具只请求系统选择器，不读取用户媒体库；
 * 选择与裁剪仍由 MainActivity 和用户完成。
 */
internal object SelfAppearanceRequest {
    private val pending = MutableStateFlow<String?>(null)
    private var activeTarget: String? = null
    val requests: StateFlow<String?> = pending

    @Synchronized
    fun request(target: String): Boolean {
        if (pending.value != null || activeTarget != null) return false
        pending.value = target
        return true
    }

    @Synchronized
    fun markLaunched(target: String) {
        if (pending.value == target) {
            pending.value = null
            activeTarget = target
        }
    }

    @Synchronized
    fun finish(target: String) {
        if (activeTarget == target) activeTarget = null
    }

    @Synchronized
    fun consume(target: String) {
        if (pending.value == target) pending.value = null
    }
}

private fun selfAppearanceTool() = Ap1Tool(
    "更换自身头像", "self_appearance",
    "请求打开 Android 系统图片选择器更换头像。支持 AI头像/你的头像；必须由用户自己选择图片并确认裁剪，之后才会保存。不会扫描或擅自读取相册。例：换你的头像；换我的头像。",
    listOf("换头像", "更换头像", "换你的头像", "换我的头像", "更换AI头像", "换AI头像"),
    Risk.SAFE
) { _, text ->
    val target = if ("我的头像" in text) "userAvatar" else "avatar"
    if (SelfAppearanceRequest.request(target)) {
        ToolResult(true, (if (target == "userAvatar") "已请求更换你的头像" else "已请求更换 AI 头像") +
            "。请在系统图片选择器中亲自选图，再确认裁剪；确认保存前不会修改现有头像。")
    } else {
        ToolResult(false, "已有头像选择请求正在等待处理，请先完成或取消当前选择。")
    }
}

/**
 * Runtime-derived inventory of AP's own registered capabilities.
 * This is intentionally read-only: it reports only sources that are
 * actually registered or explicitly wired below, never inferred UI labels.
 */
private data class SelfSettingDefinition(
    val id: String,
    val source: String,
    val allowedValues: String,
    val controller: String,
    val risk: Risk,
    val readCurrent: (Context) -> String
) {
    val category: String
        get() = id.substringBefore('.').ifBlank { "other" }

    val controlMode: String
        get() = when (controller) {
            "self_setting" -> "自然语言可修改"
            "tts_settings" -> "统一设置目录可修改（语音专用写入器）"
            "self_appearance" -> "需要用户选图并确认"
            else -> if ("仅设置页" in controller) "仅设置页可修改" else "只读"
        }

    val writeGuarantee: String
        get() = when (controller) {
            "self_setting", "tts_settings" -> "同步保存、回读验证、失败尝试回滚"
            "self_appearance" -> "用户选择并确认后保存；取消不写入"
            else -> "未接入 AP 写入；只读报告"
        }

    /** 控制覆盖判断集中在定义上，避免清单统计散落字符串判断。 */
    val isDirectlyWritable: Boolean
        get() = risk == Risk.SAFE && controller in setOf("self_setting", "tts_settings")

    val requiresUserAction: Boolean
        get() = controller == "self_appearance"

    val isUiOnly: Boolean
        get() = "仅设置页" in controller

    fun read(ctx: Context): Result<String> = runCatching { readCurrent(ctx) }

    /** 设置目录自身提供写入入口；控制器必须与实际写入路径一致。 */
    fun apply(ctx: Context, value: String): ToolResult {
        if (risk != Risk.SAFE)
            return ToolResult(false, "设置 $id 风险级别不允许 AP 直接写入")
        return when (controller) {
            "self_setting" -> applySelfSettingById(ctx, id, value)
            "tts_settings" -> applySelfSpeechSetting(ctx, id, value)
            else -> ToolResult(false, "设置 $id 未开放 AP 直接写入")
        }
    }

    fun describe(ctx: Context): String {
        val current = runCatching { readCurrent(ctx) }
            .getOrElse { "读取失败：${it.message ?: "未知错误"}" }
        return "$id | 分类：$category | 来源：$source | 可选值：$allowedValues | 控制方式：$controlMode | 写入保障：$writeGuarantee | 控制器：$controller | 当前值：$current | 风险：$risk"
    }
}

/**
 * 语音数值设置的稳定 ID 写入入口。
 * 与 tts_settings 工具保持同一范围、同步保存、回读和失败回滚语义。
 */
private fun applySelfSpeechSetting(ctx: Context, id: String, rawValue: String): ToolResult {
    val config = when (id) {
        "speech.rate" -> Triple("ap1_tts_rate", 0.7f..1.8f, 1.15f)
        "speech.pitch" -> Triple("ap1_tts_pitch", 0.7f..1.4f, 1f)
        "speech.volume" -> Triple("ap1_tts_volume", 0.2f..1f, 1f)
        else -> return ToolResult(false, "未知语音设置 ID：" + id)
    }
    val value = rawValue.trim().removeSuffix("%").toFloatOrNull()
        ?: return ToolResult(false, id + " 需要一个数字")
    val (key, range, defaultValue) = config
    if (!value.isFinite() || value !in range)
        return ToolResult(false, id + " 超出允许范围 " + range.start + "–" + range.endInclusive)
    val previous = Store.liteFloat(ctx, key, defaultValue)
    val saved = Store.editSync(ctx) { it.putFloat(key, value) }
    val actual = Store.liteFloat(ctx, key, defaultValue)
    if (saved && kotlin.math.abs(actual - value) < 0.001f)
        return ToolResult(true, id + " 已设置为 " + actual + "，已同步保存并回读确认；下一句朗读生效")
    val rollbackSaved = Store.editSync(ctx) { it.putFloat(key, previous) }
    val restored = Store.liteFloat(ctx, key, defaultValue)
    val rollbackVerified = rollbackSaved && kotlin.math.abs(restored - previous) < 0.001f
    return ToolResult(false, if (rollbackVerified)
        id + " 写入或回读失败，原值 " + previous + " 已恢复"
    else id + " 写入或回读失败，且原值恢复未能确认；当前读数 " + restored + "，请检查朗读设置")
}

/**
 * 单一设置目录：清单输出、设置 ID 和可控范围共用。
 * 只有显式标记 self_setting / tts_settings / self_appearance 的项目才报告为已接入；
 * UI-only 项目保持只读，不能仅凭 Store 存在对应字段就开放写入。
 */
private val selfSettingDefinitions = listOf(
    SelfSettingDefinition("thinking.level", "Store.thinkingLevel", "自动/快速/标准/深入", "self_setting", Risk.SAFE) { ThinkingLevel.label(Store(it).thinkingLevel) },
    SelfSettingDefinition("learning.enabled", "LearningStore.enabled", "开/关", "self_setting", Risk.SAFE) { if (LearningStore(it).enabled) "开启" else "关闭" },
    SelfSettingDefinition("learning.apply_enabled", "LearningStore.applyEnabled", "开/关", "self_setting", Risk.SAFE) { if (LearningStore(it).applyEnabled) "开启" else "关闭" },
    SelfSettingDefinition("memory.auto", "Store.autoMemory", "开/关", "self_setting", Risk.SAFE) { if (Store(it).autoMemory) "开启" else "关闭" },
    SelfSettingDefinition("speech.auto_read", "Store.autoRead", "开/关", "self_setting", Risk.SAFE) { if (Store(it).autoRead) "开启" else "关闭" },
    SelfSettingDefinition("speech.rate", "lite.ap1_tts_rate", "0.7–1.8", "tts_settings", Risk.SAFE) { Store.liteFloat(it, "ap1_tts_rate", 1.15f).toString() },
    SelfSettingDefinition("speech.pitch", "lite.ap1_tts_pitch", "0.7–1.4", "tts_settings", Risk.SAFE) { Store.liteFloat(it, "ap1_tts_pitch", 1f).toString() },
    SelfSettingDefinition("speech.volume", "lite.ap1_tts_volume", "0.2–1.0", "tts_settings", Risk.SAFE) { Store.liteFloat(it, "ap1_tts_volume", 1f).toString() },
    SelfSettingDefinition("speech.voice", "Store.ttsVoiceName / Store.selectedCustomVoice", "系统默认声/本机中文声音/自定义声音", "settings_ui（仅设置页可修改，未接入自然语言写入）", Risk.SAFE) {
        val store = Store(it)
        val selectedId = store.selectedCustomVoiceId()
        val selected = store.selectedCustomVoice()
        when {
            selected != null -> "自定义：${selected.name}"
            selectedId.isNotBlank() -> "自定义声音选择失效（对应配置不存在），当前回退系统声"
            store.ttsVoiceName.isNotBlank() -> "本机声音：${store.ttsVoiceName}"
            else -> "系统默认声"
        }
    },
    SelfSettingDefinition("appearance.theme", "Store.theme", "sky/cream/mint/pink", "self_setting", Risk.SAFE) { Store(it).theme },
    SelfSettingDefinition("appearance.bubble_style", "Store.bubbleStyle", "rounded/capsule/glass/outline/minimal", "self_setting", Risk.SAFE) { Store(it).bubbleStyle },
    SelfSettingDefinition("appearance.bubble_opacity", "Store.bubbleOpacity", "0–1", "self_setting", Risk.SAFE) { Store(it).bubbleOpacity.toString() },
    SelfSettingDefinition("appearance.bubble_border", "Store.bubbleBorderEnabled", "开/关", "self_setting", Risk.SAFE) { if (Store(it).bubbleBorderEnabled) "开启" else "关闭" },
    SelfSettingDefinition("appearance.dot_style", "Store.dotStyle", "core/halo/spark/image", "self_setting", Risk.SAFE) { Store(it).dotStyle },
    SelfSettingDefinition("appearance.dot_size", "Store.dotSize", "40–112", "self_setting", Risk.SAFE) { Store(it).dotSize.toString() },
    SelfSettingDefinition("appearance.dot_opacity", "Store.dotOpacity", "0.55–1", "self_setting", Risk.SAFE) { Store(it).dotOpacity.toString() },
    SelfSettingDefinition("appearance.wallpaper_mode", "Store.wallpaperMode", "unified/separate", "self_setting", Risk.SAFE) { Store(it).wallpaperMode },
    SelfSettingDefinition("appearance.wallpaper_blur", "Store.wallpaperBlur", "0–24", "self_setting", Risk.SAFE) { Store(it).wallpaperBlur.toString() },
    SelfSettingDefinition("appearance.wallpaper_dim", "Store.wallpaperDim", "0–0.65", "self_setting", Risk.SAFE) { Store(it).wallpaperDim.toString() },
    SelfSettingDefinition("appearance.chat_font_scale", "Store.chatFontScale", "0.8–1.6", "self_setting", Risk.SAFE) { Store(it).chatFontScale.toString() },
    SelfSettingDefinition("appearance.dot_use_app_theme", "Store.dotUseAppTheme", "开/关", "self_setting", Risk.SAFE) { if (Store(it).dotUseAppTheme) "开启" else "关闭" },
    SelfSettingDefinition("appearance.dot_tint", "Store.dotTint", "sky/violet/mint/rose/amber/ice/indigo/coral/lime/white/custom", "self_setting", Risk.SAFE) { Store(it).dotTint },
    SelfSettingDefinition("appearance.dot_custom_color", "Store.dotCustomColor", "#RRGGBB 或 #RRGGBBAA", "self_setting", Risk.SAFE) { Store(it).dotCustomColor },
    SelfSettingDefinition("appearance.dot_image_shape", "Store.dotImageShape", "circle/squircle/square", "self_setting", Risk.SAFE) { Store(it).dotImageShape },
    SelfSettingDefinition("appearance.dot_image_ring", "Store.dotImageRing", "开/关", "self_setting", Risk.SAFE) { if (Store(it).dotImageRing) "开启" else "关闭" },
    SelfSettingDefinition("appearance.user_bubble_color", "Store.userBubbleColor", "#RRGGBB", "self_setting", Risk.SAFE) { Store(it).userBubbleColor },
    SelfSettingDefinition("appearance.ai_bubble_color", "Store.aiBubbleColor", "#RRGGBB", "self_setting", Risk.SAFE) { Store(it).aiBubbleColor },
    SelfSettingDefinition("appearance.bubble_text_mode", "Store.bubbleTextMode", "auto/light/dark/custom", "self_setting", Risk.SAFE) { Store(it).bubbleTextMode },
    SelfSettingDefinition("appearance.bubble_text_color", "Store.bubbleTextColor", "#RRGGBB", "self_setting", Risk.SAFE) { Store(it).bubbleTextColor },
    SelfSettingDefinition("appearance.dot_accent_color", "Store.dotAccentColor", "#RRGGBB", "self_setting", Risk.SAFE) { Store(it).dotAccentColor },
    SelfSettingDefinition("appearance.dot_glow", "Store.dotGlow", "0–1", "self_setting", Risk.SAFE) { Store(it).dotGlow.toString() },
    SelfSettingDefinition("appearance.dot_motion", "Store.dotMotion", "0–2", "self_setting", Risk.SAFE) { Store(it).dotMotion.toString() },
    SelfSettingDefinition("appearance.dot_core_scale", "Store.dotCoreScale", "0.65–1.35", "self_setting", Risk.SAFE) { Store(it).dotCoreScale.toString() },
    SelfSettingDefinition("appearance.ai_avatar", "Android system photo picker + Store.saveAppearanceImage", "系统选图+用户确认裁剪保存", "self_appearance", Risk.SAFE) { "需用户选择图片并确认裁剪" },
    SelfSettingDefinition("appearance.user_avatar", "Android system photo picker + Store.saveAppearanceImage", "系统选图+用户确认裁剪保存", "self_appearance", Risk.SAFE) { "需用户选择图片并确认裁剪" }
)

private fun selfManifestTool() = Ap1Tool(
    "自身能力清单", "self_manifest",
    "读取 AP 当前核心默认工具、已注册插件工具、权限状态和已接入自然语言控制的设置目录。只读，不修改配置。例：列出你的全部能力；你能控制哪些自身设置。",
    listOf("自身能力清单", "列出你的能力", "你有哪些能力", "你能控制哪些设置", "自身工具清单"),
    Risk.SAFE
) { ctx, _ ->
    val coreTools = runCatching { defaultTools().distinctBy { it.nameEn } }
        .getOrElse { return@Ap1Tool ToolResult(false, "核心默认工具清单读取失败：" + (it.message ?: "未知错误")) }
    val pluginEntries = runCatching { PluginRegistry.capabilitySnapshots() }
        .getOrElse { return@Ap1Tool ToolResult(false, "插件能力清单读取失败：" + (it.message ?: "未知错误")) }
    val declaredPlugins = runCatching { PluginRegistry.declaredManifests() }.getOrDefault(emptyList())
    val permissionDiagnostics = runCatching { PermissionGuard.diagnostics(ctx) }.getOrNull()
    val permissions = permissionDiagnostics?.states?.associate { it.key to it.granted }
        ?: runCatching { PermissionGuard.snapshot(ctx) }.getOrNull()
    val connectors = runCatching { ConnectorRegistry.snapshots(ctx) }.getOrNull()
    val connectorHealth = connectors?.let { ConnectorRegistry.summarizeHealth(it) }
    val browserState = runCatching { BrowserAutomation.loadTaskState(ctx) }.getOrNull()
    val browserRuntime = BrowserHostService.readRuntimeDiagnostics(ctx)
    val settingReads = selfSettingDefinitions.map { definition ->
        definition to definition.read(ctx)
    }
    val settings = settingReads.map { (definition, result) ->
        val current = result.getOrElse { "读取失败：${it.message ?: "未知错误"}" }
        "${definition.id} | 分类：${definition.category} | 来源：${definition.source} | 可选值：${definition.allowedValues} | 控制方式：${definition.controlMode} | 写入保障：${definition.writeGuarantee} | 控制器：${definition.controller} | 当前值：$current | 风险：${definition.risk}"
    }
    val directlyWritable = selfSettingDefinitions.count { it.isDirectlyWritable }
    val userAssisted = selfSettingDefinitions.count { it.requiresUserAction }
    val uiOnly = selfSettingDefinitions.count { it.isUiOnly }
    val unreadableSettings = settingReads.count { it.second.isFailure }
    val settingsByCategory = selfSettingDefinitions.groupingBy { it.category }.eachCount()
    val settingsByController = selfSettingDefinitions.groupingBy { it.controlMode }.eachCount()
    val appVersion = runCatching {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        "${info.versionName.orEmpty()} (${info.versionCode})"
    }.getOrDefault("读取失败")
    val persistedSchema = runCatching { Store(ctx).persistedSchemaVersion() }
        .getOrDefault(-1)
    val currentSchema = Store.CURRENT_SCHEMA_VERSION
    val permissionLabels = linkedMapOf(
        "root" to "Root", "overlay" to "悬浮窗", "accessibility" to "无障碍",
        "notification_listener" to "通知读取", "usage" to "使用情况访问",
        "install" to "安装应用", "files" to "文件访问", "mic" to "麦克风",
        "notifications" to "通知", "exact_alarm" to "精确闹钟", "freeform" to "小窗"
    )
    ToolResult(true, buildString {
        append("AP 自身能力清单（运行时快照）\n")
        append("[版本与数据结构]\n")
        append("应用版本：").append(appVersion)
            .append("；能力目录宿主版本码：")
            .append(PluginRegistry.declaredHostVersionCode())
            .append("；数据结构：已落盘 ").append(persistedSchema)
            .append(" / 当前 ").append(currentSchema)
            .append(when {
                persistedSchema < 0 -> "（读取失败）"
                persistedSchema < currentSchema -> "（需要迁移或迁移尚未完成）"
                persistedSchema == currentSchema -> "（版本匹配）"
                else -> "（数据版本高于当前代码，需检查兼容性）"
            }).append("\n")
        val declaredBySource = declaredPlugins.groupingBy { it.source }.eachCount()
        append("核心默认工具：").append(coreTools.size).append(" 个；声明插件包：")
            .append(declaredPlugins.size).append(" 个（内置 ")
            .append(declaredBySource["内置"] ?: 0).append("、用户代码 ")
            .append(declaredPlugins.count { it.source != "内置" && it.source != "MCP远程" })
            .append("、MCP ").append(declaredBySource["MCP远程"] ?: 0)
            .append("）；实际注册插件包：").append(pluginEntries.size)
            .append(" 个；插件工具：").append(pluginEntries.sumOf { it.tools.size })
            .append(" 个；已启用插件工具：")
            .append(pluginEntries.filter { it.enabled }.sumOf { it.tools.size }).append(" 个\n")
        val registeredIds = pluginEntries.map { it.manifest.id }.toSet()
        val enabledIds = pluginEntries.filter { it.enabled }.map { it.manifest.id }.toSet()
        val removedPluginIds = runCatching { Store(ctx).removedPlugins() }
            .getOrDefault(emptySet())
        val registrationFailureIds = declaredPlugins.map { it.id }
            .filter { PluginRegistry.registrationIssue(it) != null }.toSet()
        val declaredMissingIds = declaredPlugins.map { it.id }
            .filter { it !in registeredIds && it !in removedPluginIds }.toSet()
        append("\n[插件包状态分层：声明 / 注册 / 启用 / 删除 / 失败]")
        append("\n声明未注册：").append(declaredMissingIds.size)
            .append("；用户已删除：").append(declaredPlugins.count { it.id in removedPluginIds })
            .append("；注册失败：").append(registrationFailureIds.size)
        declaredPlugins.sortedBy { it.name }.forEach { manifest ->
            val state = when {
                manifest.id in removedPluginIds -> "用户已删除·重启不恢复"
                manifest.id in enabledIds -> "已注册·已启用"
                manifest.id in registeredIds -> "已注册·已停用"
                PluginRegistry.registrationIssue(manifest.id) != null -> "声明存在·注册失败"
                else -> "声明存在·未注册"
            }
            append("\n").append(state).append(" | ")
                .append(manifest.id).append(" | ").append(manifest.name)
                .append(" | 来源 ").append(manifest.source)
                .append(" | 版本 ").append(manifest.version)
            PluginRegistry.registrationIssue(manifest.id)?.let { reason ->
                append(" | 注册失败原因：").append(reason.take(220))
            }
        }
        val declaredIds = declaredPlugins.map { it.id }.toSet()
        pluginEntries.filter { it.manifest.id !in declaredIds }.forEach { entry ->
            append("\n运行时注册·非当前构建声明 | ")
                .append(entry.manifest.id).append(" | ").append(entry.manifest.name)
        }
        append("\n[核心默认工具]")
        coreTools.sortedBy { it.nameEn }.forEach { tool ->
            val runtimeReady = runCatching { tool.available() }.getOrDefault(false)
            append("\n").append(if (runtimeReady) "核心已接入·当前可用" else "核心已接入·当前不可用/需检查")
                .append(" | ").append(tool.nameEn).append(" | ").append(tool.name)
        }
        append("\n\n[插件与工具]")
        pluginEntries.sortedBy { it.manifest.name }.forEach { entry ->
            append("\n").append(if (entry.enabled) "启用" else "停用")
                .append(" | ").append(entry.manifest.id).append(" | ")
                .append(entry.manifest.name)
            entry.tools.sortedBy { it.nameEn }.forEach { tool ->
                val runtimeReady = runCatching { tool.available() }.getOrDefault(false)
                append("\n  - ").append(if (entry.enabled) "已启用" else "已注册未启用")
                    .append(" | ").append(if (runtimeReady) "当前可用" else "当前不可用/需检查")
                    .append(" | ").append(tool.nameEn).append(" | ").append(tool.name)
            }
        }
        append("\n\n[设置控制覆盖]")
        append("\n目录项：").append(selfSettingDefinitions.size)
            .append("；自然语言/独立工具可写：").append(directlyWritable)
            .append("；需用户参与：").append(userAssisted)
            .append("；仅设置页：").append(uiOnly)
        append("；读取异常：").append(unreadableSettings).append(" 项")
        append("\n按类别：").append(settingsByCategory.entries
            .sortedBy { it.key }.joinToString("、") { "${it.key} ${it.value}" })
        append("\n按控制方式：").append(settingsByController.entries
            .sortedBy { it.key }.joinToString("；") { "${it.key} ${it.value}" })
        append("\n注意：计数仅表示已登记控制入口，不代表系统权限可由 AP 授予。")
        append("\n\n[统一设置目录（元数据与实时值）]")
        settings.forEach { append("\n").append(it) }
        append("\n\n[Android 权限实测与目标状态]")
        if (permissionDiagnostics == null) {
            if (permissions == null) append("\n状态读取失败")
            else permissions.forEach { (key, granted) ->
                append("\n").append(permissionLabels[key] ?: key)
                    .append(" | ").append(if (granted) "已授权" else "未授权")
            }
        } else {
            append("\n权限守护：").append(if (permissionDiagnostics.guardEnabled) "开启" else "关闭")
            if (permissionDiagnostics.checkedAt > 0L) {
                val age = ((System.currentTimeMillis() - permissionDiagnostics.checkedAt)
                    .coerceAtLeast(0L)) / 1000L
                append("；上次检测：").append(age).append(" 秒前")
            } else append("；尚无检测记录")
            permissionDiagnostics.states.forEach { state ->
                append("\n").append(state.label)
                    .append(" | 实测：").append(if (state.granted) "已授权" else "未授权")
                    .append(" | 目标：").append(if (state.desired) "需要" else "未记录需要")
                    .append(if (state.desired && !state.granted) " | 需用户处理" else "")
            }
            if (permissionDiagnostics.lastSummary.isNotBlank())
                append("\n最近检测结果：").append(permissionDiagnostics.lastSummary.take(240))
        }
        append("\n\n[连接器运行状态]")
        if (connectors == null) append("\n状态读取失败")
        else {
            append("\n").append(connectorHealth?.summaryLine ?: "暂无连接器")
            connectors.forEach { item ->
                append("\n").append(item.displayName).append(" | ")
                    .append(ConnectorRegistry.healthLabel(item.health))
                    .append(" | ").append(item.summary.take(100))
                    .append(" | 工具 ").append(item.toolCount)
                if (item.lastCheckedAtMs > 0L) {
                    val age = ((System.currentTimeMillis() - item.lastCheckedAtMs)
                        .coerceAtLeast(0L)) / 1000L
                    append(" | 最近验证于 ").append(age).append(" 秒前")
                } else append(" | 尚无验证时间")
                if (item.expiresAtMs > 0L) {
                    val remaining = (item.expiresAtMs - System.currentTimeMillis()) / 1000L
                    append(if (remaining > 0L) " | 授权约剩余 " else " | 授权已过期 ")
                        .append(kotlin.math.abs(remaining)).append(" 秒")
                }
            }
        }
        append("\n\n[MCP 服务器配置与验证状态]")
        val mcpServers = runCatching { McpManager.listServers(ctx) }.getOrNull()
        if (mcpServers == null) {
            append("\n状态读取失败")
        } else if (mcpServers.isEmpty()) {
            append("\n暂无已保存的 MCP 服务器")
        } else {
            append("\n服务器：").append(mcpServers.size).append(" 个")
            mcpServers.sortedBy { it.name }.forEach { server ->
                append("\n").append(server.name.take(60))
                    .append(" | ").append(McpManager.inventoryState(
                        server.enabled, server.lastCheckedAtMs,
                        server.lastError, server.lastToolCount
                    ))
                    .append(" | 地址主机：")
                    .append(runCatching {
                        java.net.URI(server.url).host.orEmpty().take(100)
                    }.getOrDefault("地址格式异常"))
                    .append(" | 令牌：")
                    .append(if (server.hasToken) {
                        if (server.tokenReadable) "已配置且可读取" else "已配置但不可读取"
                    } else "未配置")
                    .append(" | 最近延迟：")
                    .append(server.lastLatencyMs?.let { "${it.coerceAtLeast(0L)} ms" } ?: "无记录")
            }
        }
        append("\n\n[浏览器真实运行配置（浏览器进程回报）]")
        if (browserRuntime == null) {
            append("\n尚无运行快照：浏览器宿主可能尚未启动")
        } else {
            val capturedAt = browserRuntime.optLong("capturedAtMs", 0L)
            if (capturedAt > 0L) {
                val age = ((System.currentTimeMillis() - capturedAt).coerceAtLeast(0L)) / 1000L
                append("\n快照时间：").append(age).append(" 秒前")
            }
            fun flag(key: String, label: String) {
                append("\n").append(label).append("：")
                    .append(if (browserRuntime.optBoolean(key, false)) "开" else "关")
            }
            flag("javascript", "JavaScript")
            flag("domStorage", "DOM 存储")
            flag("database", "WebSQL 数据库")
            flag("fileAccess", "本地文件访问")
            flag("contentAccess", "Content URI 访问")
            flag("safeBrowsing", "安全浏览")
            flag("acceptCookies", "Cookie")
            flag("acceptThirdPartyCookies", "第三方 Cookie")
            flag("loadWithOverviewMode", "概览模式")
            flag("wideViewport", "宽视口")
            flag("builtInZoomControls", "内置缩放")
            flag("displayZoomControls", "显示缩放按钮")
            flag("mediaRequiresGesture", "媒体播放需手势")
            append("\n混合内容模式：").append(browserRuntime.optInt("mixedContentMode", -1))
            append("；文字缩放：").append(browserRuntime.optInt("textZoom", -1)).append("%")
            append("\n下载监听：").append(if (browserRuntime.optBoolean("downloadListener", false)) "已注册" else "未确认")
            append("；网页权限请求：").append(browserRuntime.optString("permissionRequests", "未知"))
        }
        append("\n\n[浏览器任务状态]")
        if (browserState == null) append("\n状态读取失败")
        else {
            append("\n任务：").append(browserState.taskStatus.name)
            if (browserState.currentStep.isNotBlank())
                append("；步骤：").append(browserState.currentStep.take(100))
            if (browserState.pageTitle.isNotBlank())
                append("；页面：").append(browserState.pageTitle.take(80))
            if (browserState.pageUrl.isNotBlank())
                append("；网址：").append(BrowserAutomation.redactUrl(browserState.pageUrl)
                    .substringBefore('?').substringBefore('#').take(160))
            if (browserState.needUser)
                append("；等待用户：").append(browserState.needUserReason.take(100))
            if (browserState.lastUpdated > 0L) {
                val age = ((System.currentTimeMillis() - browserState.lastUpdated)
                    .coerceAtLeast(0L)) / 1000L
                append("；状态更新于 ").append(age).append(" 秒前")
            } else append("；尚无状态更新时间")
        }
        append("\n\n边界：工具清单来自当前注册表；插件停用不代表功能代码不存在；设置目录只列出已明确接入的控制项；Android 权限只报告系统实测状态，不代表 AP 可自行授予；浏览器配置已提供跨进程只读运行快照，仍未开放自然语言改写。")
    }.take(14000))
}

private fun selfManageTool() = Ap1Tool(
    "自我管理", "self_manage",
    "查看 Aperio 自身状态：模型/思考强度/插件/自主学习/朗读/浏览器/连接器/MCP/Skill（只读）。" +
        "例：查看自身状态",
    listOf("自身状态", "自我管理", "你的状态"),
    Risk.SAFE
) { ctx, _ ->
    val store = Store(ctx)
    val manifests = PluginRegistry.manifests()
    val enabled = manifests.count { PluginRegistry.isEnabled(it.id) }
    val packageVersion = runCatching {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        info.versionName.orEmpty() + " (" + info.versionCode + ")"
    }.getOrDefault("读取失败")
    val builtinToolCount = runCatching { defaultTools().size }.getOrDefault(0)
    val pluginToolCount = runCatching { PluginRegistry.activeTools().size }.getOrDefault(0)
    val profiles = runCatching { store.profiles() }
        .getOrDefault(emptyList())
    val learning = LearningStore(ctx)
    val persistedSchema = runCatching { store.persistedSchemaVersion() }.getOrDefault(-1)
    val currentSchema = Store.CURRENT_SCHEMA_VERSION
    val selectedCustomVoiceId = runCatching { store.selectedCustomVoiceId() }.getOrDefault("")
    val selectedCustomVoice = runCatching { store.selectedCustomVoice() }.getOrNull()
    val voiceSummary = when {
        selectedCustomVoice != null -> "自定义「${selectedCustomVoice.name}」"
        selectedCustomVoiceId.isNotBlank() -> "选择记录失效，当前回退系统声"
        store.ttsVoiceName.isNotBlank() -> "本机「${store.ttsVoiceName}」"
        else -> "系统默认声"
    }
    val connectorSnapshots = runCatching { ConnectorRegistry.snapshots(ctx) }
        .getOrNull()
    val connectorHealth = connectorSnapshots?.let {
        ConnectorRegistry.summarizeHealth(it)
    }
    val browser = runCatching { BrowserAutomation.loadTaskState(ctx) }
        .getOrNull()
    val browserRuntime = BrowserHostService.readRuntimeDiagnostics(ctx)
    val permissionDiagnostics = runCatching { PermissionGuard.diagnostics(ctx) }
        .getOrNull()
    val permissions = permissionDiagnostics?.states?.associate { it.key to it.granted }
        ?: runCatching { PermissionGuard.snapshot(ctx) }.getOrNull()
    val permissionLabels = mapOf(
        "root" to "Root", "overlay" to "悬浮窗",
        "accessibility" to "无障碍", "notification_listener" to "通知读取",
        "usage" to "使用情况", "install" to "安装应用",
        "files" to "文件访问", "mic" to "麦克风",
        "notifications" to "通知", "exact_alarm" to "精确闹钟",
        "freeform" to "小窗"
    )
    val missingPermissions = permissions.orEmpty().filterValues { !it }.keys
        .map { permissionLabels[it] ?: it }
    ToolResult(true, buildString {
        append("Aperio 自身状态：\n")
        append("- 应用版本：").append(packageVersion)
            .append("；数据结构：已落盘 ").append(persistedSchema)
            .append(" / 当前 ").append(currentSchema)
            .append(when {
                persistedSchema < 0 -> "（读取失败）"
                persistedSchema < currentSchema -> "（迁移待完成/进行中）"
                persistedSchema == currentSchema -> "（版本匹配）"
                else -> "（数据版本高于当前代码，需检查兼容性）"
            }).append("\n")
        append("- 工具清单：内置 ").append(builtinToolCount)
            .append(" 个；启用插件工具 ").append(pluginToolCount)
            .append(" 个；可路由总数约 ").append(builtinToolCount + pluginToolCount).append(" 个\n")
        append("- 插件包：").append(manifests.size).append(" 个，启用 ")
            .append(enabled).append(" 个\n")
        append("- 当前模型：").append(store.model.ifBlank { "未填" })
            .append("（共 ").append(profiles.size).append(" 份配置）；思考强度：")
            .append(store.thinkingLevel).append("\n")
        append("- 目标：").append(
            Ap1State.goal(ctx).ifBlank { "未设定" }).append("\n")
        append("- 计划模式：").append(
            if (Ap1State.planMode(ctx)) "开" else "关")
            .append("；编程模式：").append(
                if (Ap1State.codingMode(ctx)) "开" else "关")
            .append("；上下文限层：").append(
                Ap1State.contextLayers(ctx).let {
                    if (it > 0) it.toString() + "轮" else "不限"
                }).append("\n")
        append("- 自主学习：").append(if (learning.enabled) "记录开" else "记录关")
            .append(" / ").append(if (learning.applyEnabled) "注入开" else "注入关")
            .append("；经验 ").append(learning.count()).append(" 条\n")
        append("- 应用主题：").append(store.theme)
            .append("；气泡样式：").append(store.bubbleStyle)
            .append("；气泡透明度：").append(store.bubbleOpacity)
            .append("；气泡描边：").append(if (store.bubbleBorderEnabled) "开" else "关")
            .append("\n")
        append("- 悬浮光点：样式 ").append(store.dotStyle)
            .append("；尺寸 ").append(store.dotSize)
            .append("；透明度 ").append(store.dotOpacity).append("\n")
        append("- 壁纸：模式 ").append(store.wallpaperMode)
            .append("；模糊 ").append(store.wallpaperBlur)
            .append("；压暗 ").append(store.wallpaperDim).append("\n")
        append("- 自动记忆：").append(if (store.autoMemory) "开" else "关")
            .append("；自动朗读：").append(if (store.autoRead) "开" else "关")
            .append("\n")
        append("- 朗读：语速 ").append(Store.liteFloat(ctx, "ap1_tts_rate", 1.15f))
            .append("，音调 ").append(Store.liteFloat(ctx, "ap1_tts_pitch", 1f))
            .append("，音量 ").append(Store.liteFloat(ctx, "ap1_tts_volume", 1f))
            .append("；声音：").append(voiceSummary)
            .append("\n")
        append("- 权限实测：")
        if (permissions == null) {
            append("状态读取失败")
        } else {
            append(permissions.count { it.value }).append("/")
                .append(permissions.size).append(" 项已开")
            if (missingPermissions.isNotEmpty()) {
                append("；未开：").append(missingPermissions.joinToString("、"))
            }
        }
        if (permissionDiagnostics != null) {
            append("；守护：").append(if (permissionDiagnostics.guardEnabled) "开" else "关")
            val pending = permissionDiagnostics.desiredButMissing
            if (pending.isNotEmpty()) append("；曾需要但当前缺失：")
                .append(pending.joinToString("、") { it.label })
            if (permissionDiagnostics.checkedAt > 0L) {
                val age = ((System.currentTimeMillis() - permissionDiagnostics.checkedAt)
                    .coerceAtLeast(0L)) / 1000L
                append("；上次检测 ").append(age).append(" 秒前")
            }
            if (permissionDiagnostics.lastSummary.isNotBlank())
                append("；最近结果：").append(permissionDiagnostics.lastSummary.take(120))
        }
        append("\n")
        append("- 连接器：").append(
            connectorHealth?.summaryLine ?: "状态读取失败")
            .append("\n")
        if (connectorSnapshots != null) {
            append("- 连接器明细：")
            if (connectorSnapshots.isEmpty()) append("暂无")
            connectorSnapshots.sortedWith(compareBy({ it.kind.ordinal }, { it.displayName }))
                .forEach { item ->
                    append("\n  · ").append(item.displayName)
                        .append(" | ").append(ConnectorRegistry.healthLabel(item.health))
                        .append(" | ").append(item.summary.take(100))
                        .append(" | 工具 ").append(item.toolCount)
                    if (item.lastCheckedAtMs > 0L) {
                        val age = ((System.currentTimeMillis() - item.lastCheckedAtMs)
                            .coerceAtLeast(0L)) / 1000L
                        append(" | 检测于 ").append(age).append(" 秒前")
                    }
                    if (item.expiresAtMs > 0L) {
                        val remaining = (item.expiresAtMs - System.currentTimeMillis()) / 1000L
                        append(if (remaining > 0L) " | 授权剩余 " else " | 授权已过期 ")
                            .append(kotlin.math.abs(remaining)).append(" 秒")
                    }
                }
            append("\n")
        }
        append("- 浏览器任务：").append(browser?.taskStatus?.name ?: "状态不可读")
        if (browser != null) {
            if (browser.currentStep.isNotBlank()) {
                append("；当前步骤：").append(browser.currentStep.take(100))
            }
            if (browser.pageTitle.isNotBlank()) {
                append("；页面：").append(browser.pageTitle.take(80))
            }
            if (browser.pageUrl.isNotBlank()) {
                append("；网址：").append(BrowserAutomation.redactUrl(browser.pageUrl)
                    .substringBefore('?').substringBefore('#').take(160))
            }
            if (browser.needUser && browser.needUserReason.isNotBlank()) {
                append("；等待用户处理：").append(browser.needUserReason.take(100))
            }
            if (browser.lastUpdated > 0L) {
                val ageSeconds = ((System.currentTimeMillis() - browser.lastUpdated)
                    .coerceAtLeast(0L)) / 1000L
                append("；状态更新于 ").append(ageSeconds).append(" 秒前")
            }
        }
        if (browserRuntime == null) {
            append("- 浏览器配置：暂无跨进程运行快照（宿主未启动或尚未写入）\n")
        } else {
            val capturedAt = browserRuntime.optLong("capturedAtMs", 0L)
            val age = if (capturedAt > 0L)
                ((System.currentTimeMillis() - capturedAt).coerceAtLeast(0L)) / 1000L
            else -1L
            append("- 浏览器真实配置：JS=")
                .append(if (browserRuntime.optBoolean("javascript", false)) "开" else "关")
                .append("；DOM=")
                .append(if (browserRuntime.optBoolean("domStorage", false)) "开" else "关")
                .append("；Cookie=")
                .append(if (browserRuntime.optBoolean("acceptCookies", false)) "开" else "关")
                .append("；第三方 Cookie=")
                .append(if (browserRuntime.optBoolean("acceptThirdPartyCookies", false)) "开" else "关")
                .append("；文件访问=")
                .append(if (browserRuntime.optBoolean("fileAccess", false)) "开" else "关")
                .append("；Content 访问=")
                .append(if (browserRuntime.optBoolean("contentAccess", false)) "开" else "关")
                .append(if (age >= 0L) "；快照 " + age + " 秒前" else "；时间未知")
                .append("\n")
        }
        append("\n")
        append("- Skill：").append(
            Ap1State.jsonArray(ctx, "ap1_skills").length())
            .append(" 个；知识条目：").append(
                Ap1State.jsonArray(ctx, "ap1_worldbook").length())
            .append(" 条；MCP：").append(
                Ap1State.jsonArray(ctx, "ap1_mcp_servers").length())
            .append(" 个网络+").append(
                runCatching {
                    mcpStdioServersFromJson(
                        Store.liteString(
                            ctx, "ap2_mcp_stdio_servers", "")
                            .orEmpty()).size
                }.getOrDefault(0))
            .append(" 个本地\n")
        append("- 主动消息：").append(
            if (ProactiveMessages.enabled(ctx)) "开" else "关")
        append("\n以上是可读取的本机快照；系统权限仍以 Android 实际授权状态为准")
    })
}


/** 插件状态与开关：只操作已注册插件，禁止关闭承载本工具的自我管理包。 */
private fun selfPluginStatusTool() = Ap1Tool(
    "插件状态", "self_plugin_status",
    "只读查询所有已注册插件的启用状态，不修改任何配置。例：查看插件状态。",
    listOf("查看插件状态", "插件状态", "有哪些插件", "哪些插件已启用"),
    Risk.SAFE
) { _, _ ->
    val manifests = PluginRegistry.manifests()
    if (manifests.isEmpty()) ToolResult(false, "插件注册表当前为空，无法读取插件状态")
    else ToolResult(true, buildString {
        append("插件状态（").append(manifests.size).append(" 个）：\n")
        manifests.sortedBy { it.name }.forEach { item ->
            append(if (PluginRegistry.isEnabled(item.id)) "已启用" else "已关闭")
                .append(" · ").append(item.name).append("（").append(item.id).append("）")
                .append(if (item.essential) " · 必要" else "").append("\n")
        }
    })
}

private fun selfPluginControlTool() = Ap1Tool(
    "插件管理", "self_plugin_control",
    "在用户明确要求并确认后启用/关闭已注册插件。例：启用插件 浏览器深度；关闭插件 xxx。不能关闭承载自身管理工具的 ap1_self。",
    listOf("启用插件", "开启插件", "关闭插件", "禁用插件"),
    Risk.CONFIRM
) { ctx, text ->
    val raw = text.trim()
    val store = Store(ctx)
    val manifests = PluginRegistry.manifests()
    val wantsOn = listOf("启用", "开启").any { raw.startsWith(it + "插件") || raw.startsWith(it) && "插件" in raw }
    val wantsOff = listOf("关闭", "禁用").any { raw.startsWith(it + "插件") || raw.startsWith(it) && "插件" in raw }
    if (!wantsOn && !wantsOff) return@Ap1Tool ToolResult(false, "请明确说启用还是关闭插件，未修改")
    val targetText = raw.replaceFirst(Regex("^(启用|开启|关闭|禁用)\\s*插件?\\s*"), "").trim()
        .trim('：', ':', '。', '！', '!')
    if (targetText.isBlank()) return@Ap1Tool ToolResult(false, "没有识别到插件名称或编号，未修改")
    val matches = manifests.filter { item ->
        item.id.equals(targetText, true) || item.name.equals(targetText, true) ||
            item.name.contains(targetText, true) || targetText.contains(item.name, true)
    }
    if (matches.size != 1) return@Ap1Tool ToolResult(false,
        if (matches.isEmpty()) "没有找到已注册的插件「" + targetText + "」，未修改"
        else "插件名称不唯一：" + matches.joinToString("、") { it.name + "（" + it.id + "）" } + "；请用完整名称或编号")
    val target = matches.single()
    if (!wantsOn && target.id == "ap1_self")
        return@Ap1Tool ToolResult(false, "为防止 AP 失去自我管理能力，不能通过自身工具关闭 ap1_self")
    val enable = wantsOn
    val previousEnabled = PluginRegistry.isEnabled(target.id)
    val previousDisabled = target.id in store.pluginDisabled()
    val previousForced = target.id in store.pluginForceEnabled()
    if (previousEnabled == enable && (if (enable) !previousDisabled && previousForced else previousDisabled))
        return@Ap1Tool ToolResult(true, "插件「" + target.name + "」本来就是" +
            (if (enable) "启用" else "关闭") + "状态，无需修改")
    try {
        PluginRegistry.setEnabled(target.id, enable)
        store.setPluginDisabled(target.id, !enable)
        store.setPluginForceEnabled(target.id, enable)
        val disabledNow = target.id in store.pluginDisabled()
        val forcedNow = target.id in store.pluginForceEnabled()
        val persisted = if (enable) !disabledNow && forcedNow else disabledNow && !forcedNow
        if (!persisted) {
            PluginRegistry.setEnabled(target.id, previousEnabled)
            store.setPluginDisabled(target.id, previousDisabled)
            store.setPluginForceEnabled(target.id, previousForced)
            return@Ap1Tool ToolResult(false, "插件开关保存回读失败，已恢复原注册表与持久化状态")
        }
        CapabilityHub.syncFromPluginRegistry()
        CapabilityScanner.invalidate()
            PluginRefreshSignal.tick++
        ToolResult(true, "插件「" + target.name + "」已" +
            (if (enable) "启用" else "关闭") +
            "；本机配置已回读确认，工具清单与能力索引已请求刷新")
    } catch (err: Exception) {
        try {
            PluginRegistry.setEnabled(target.id, previousEnabled)
            store.setPluginDisabled(target.id, previousDisabled)
            store.setPluginForceEnabled(target.id, previousForced)
            CapabilityHub.syncFromPluginRegistry()
            CapabilityScanner.invalidate()
            PluginRefreshSignal.tick++
        } catch (restoreErr: Exception) {
            AppLog.swallowed("Ap1ExtraTools.rollbackPluginToggle", restoreErr)
        }
        ToolResult(false, "插件开关修改失败，已尝试恢复原状态：" + (err.message ?: "未知错误").take(120))
    }
}

private fun <T> verifiedSelfSettingWrite(
    label: String,
    previous: T,
    next: T,
    write: (T) -> Boolean
): ToolResult {
    if (write(next)) return ToolResult(true, "$label 已更新，同步落盘并回读确认")
    val restored = runCatching { write(previous) }.getOrDefault(false)
    return ToolResult(false, if (restored) "$label 修改失败，原值已恢复并确认"
        else "$label 修改及回滚均未能确认，请检查对应设置")
}

/** 统一按稳定设置 ID 写入；类型校验、持久化、回读与回滚共用同一入口。 */
private fun applySelfSettingById(ctx: Context, id: String, rawValue: String): ToolResult {
    val store = Store(ctx)
    val value = rawValue.trim().trimEnd('。', '！', '!')
    fun number(): Float? = Regex("-?\\d+(?:\\.\\d+)?").find(value)?.value?.toFloatOrNull()
    fun normalizedNumber(): Float? {
        val parsed = number() ?: return null
        return if (value.contains("%") || value.contains("百分比")) parsed / 100f else parsed
    }
    fun boolValue(): Boolean? = when (value.lowercase()) {
        "开", "开启", "打开", "启用", "true", "on", "是", "跟随", "跟随应用" -> true
        "关", "关闭", "关掉", "停用", "禁用", "false", "off", "否", "不跟随" -> false
        else -> null
    }
    val learning = LearningStore(ctx)
    return when (id) {
        "thinking.level" -> {
            val next = when (value.lowercase()) {
                "自动", "auto" -> ThinkingLevel.AUTO
                "快速", "快", "fast" -> ThinkingLevel.FAST
                "标准", "standard" -> ThinkingLevel.STANDARD
                "深入", "深度", "高", "deep" -> ThinkingLevel.DEEP
                else -> ""
            }
            if (next.isBlank()) ToolResult(false, "思考强度只支持：自动、快速、标准、深入")
            else verifiedSelfSettingWrite("思考强度", store.thinkingLevel, next, store::setThinkingLevelSync)
        }
        "learning.enabled", "learning.apply_enabled", "memory.auto", "speech.auto_read" -> {
            val next = boolValue() ?: return ToolResult(false, "请明确提供开启或关闭")
            when (id) {
                "learning.enabled" -> verifiedSelfSettingWrite("自主学习记录", learning.enabled, next, learning::setEnabledSync)
                "learning.apply_enabled" -> verifiedSelfSettingWrite("经验注入", learning.applyEnabled, next, learning::setApplyEnabledSync)
                "memory.auto" -> verifiedSelfSettingWrite("自动记忆", store.autoMemory, next, store::setAutoMemorySync)
                else -> verifiedSelfSettingWrite("自动朗读", store.autoRead, next, store::setAutoReadSync)
            }
        }
        "appearance.theme" -> {
            val next = when (value.lowercase()) {
                "浅蓝", "天蓝", "sky" -> "sky"; "奶油", "米色", "cream" -> "cream"
                "薄荷", "薄荷绿", "mint" -> "mint"; "粉", "粉色", "pink" -> "pink"; else -> ""
            }
            if (next.isBlank()) ToolResult(false, "主题只支持：浅蓝、奶油、薄荷、粉")
            else verifiedSelfSettingWrite("应用主题", store.theme, next) {
                store.setSelfAppearanceStringSync("theme", it)
            }
        }
        "appearance.bubble_style" -> {
            val next = when (value.lowercase()) {
                "圆角", "rounded" -> "rounded"; "胶囊", "capsule" -> "capsule"
                "毛玻璃", "玻璃", "glass" -> "glass"; "描边", "outline" -> "outline"
                "简约", "无框", "minimal" -> "minimal"; else -> ""
            }
            if (next.isBlank()) ToolResult(false, "气泡样式只支持：圆角、胶囊、毛玻璃、描边、简约")
            else verifiedSelfSettingWrite("气泡样式", store.bubbleStyle, next) {
                store.setSelfAppearanceStringSync("bubble_style", it)
            }
        }
        "appearance.bubble_opacity", "appearance.dot_opacity",
        "appearance.wallpaper_blur", "appearance.wallpaper_dim" -> {
            val n0 = number() ?: return ToolResult(false, "请提供数值")
            val n = if (id.endsWith("opacity") && n0 > 1f) n0 / 100f else if (value.contains("%") || value.contains("百分比")) n0 / 100f else n0
            val name = when (id) {
                "appearance.bubble_opacity" -> "气泡透明度"
                "appearance.dot_opacity" -> "光点透明度"
                "appearance.wallpaper_blur" -> "壁纸模糊"
                else -> "壁纸压暗"
            }
            val old = when (id) {
                "appearance.bubble_opacity" -> store.bubbleOpacity
                "appearance.dot_opacity" -> store.dotOpacity
                "appearance.wallpaper_blur" -> store.wallpaperBlur
                else -> store.wallpaperDim
            }
            val keyName = when (id) {
                "appearance.bubble_opacity" -> "bubble_opacity"
                "appearance.dot_opacity" -> "dot_opacity"
                "appearance.wallpaper_blur" -> "wallpaper_blur"
                else -> "wallpaper_dim"
            }
            val allowed = when (id) {
                "appearance.bubble_opacity" -> 0f..1f
                "appearance.dot_opacity" -> 0.55f..1f
                "appearance.wallpaper_blur" -> 0f..24f
                else -> 0f..0.65f
            }
            if (n !in allowed) ToolResult(false, "$name 超出允许范围，未修改")
            else verifiedSelfSettingWrite(name, old, n) {
                store.setSelfAppearanceFloatSync(keyName, it)
            }
        }
        "appearance.bubble_border" -> {
            val next = boolValue() ?: return ToolResult(false, "请明确提供开启或关闭")
            verifiedSelfSettingWrite("气泡描边", store.bubbleBorderEnabled, next) {
                store.setSelfAppearanceBooleanSync("bubble_border_enabled", it)
            }
        }
        "appearance.dot_style" -> {
            val next = when (value.lowercase()) {
                "核心", "core" -> "core"; "光环", "halo" -> "halo"
                "闪光", "spark" -> "spark"; "图片", "image" -> "image"; else -> ""
            }
            if (next.isBlank()) ToolResult(false, "光点样式只支持：核心、光环、闪光、图片")
            else verifiedSelfSettingWrite("光点样式", store.dotStyle, next) {
                store.setSelfAppearanceStringSync("dot_style", it)
            }
        }
        "appearance.dot_size" -> {
            val n = number() ?: return ToolResult(false, "请提供 40–112 的整数尺寸")
            if (n !in 40f..112f || n % 1f != 0f) ToolResult(false, "尺寸必须是 40–112 的整数")
            else verifiedSelfSettingWrite("光点尺寸", store.dotSize, n.toInt()) {
                store.setSelfAppearanceIntSync("dot_size", it)
            }
        }
        "appearance.wallpaper_mode" -> {
            val next = when (value.lowercase()) {
                "统一", "unified" -> "unified"; "分区", "分别", "separate" -> "separate"; else -> ""
            }
            if (next.isBlank()) ToolResult(false, "壁纸模式只支持：统一、分区")
            else verifiedSelfSettingWrite("壁纸模式", store.wallpaperMode, next) {
                store.setSelfAppearanceStringSync("wallpaper_mode", it)
            }
        }
        "appearance.chat_font_scale" -> {
            val n = normalizedNumber() ?: return ToolResult(false, "字体缩放需要 0.8–1.6 的数值")
            if (n !in 0.8f..1.6f) ToolResult(false, "字体缩放超出 0.8–1.6，未修改")
            else verifiedSelfSettingWrite("聊天字体缩放", store.chatFontScale, n) {
                store.setSelfAppearanceFloatSync("chat_font_scale", it)
            }
        }
        "appearance.dot_use_app_theme", "appearance.dot_image_ring" -> {
            val next = boolValue() ?: return ToolResult(false, "请明确提供开启或关闭")
            val label = if (id.endsWith("dot_use_app_theme")) "光点跟随应用主题" else "光点图片描边"
            val previous = if (id.endsWith("dot_use_app_theme")) store.dotUseAppTheme else store.dotImageRing
            verifiedSelfSettingWrite(label, previous, next) {
                store.setSelfAppearanceBooleanSync(
                    if (id.endsWith("dot_use_app_theme")) "dot_use_app_theme" else "dot_image_ring", it)
            }
        }
        "appearance.dot_tint" -> {
            val next = when (value.lowercase()) {
                "天蓝", "蓝", "sky" -> "sky"; "紫", "紫色", "violet" -> "violet"
                "薄荷", "薄荷绿", "mint" -> "mint"; "玫瑰", "玫瑰粉", "rose" -> "rose"
                "琥珀", "琥珀色", "amber" -> "amber"; "冰蓝", "冰蓝色", "ice" -> "ice"
                "靛蓝", "靛蓝色", "indigo" -> "indigo"; "珊瑚", "珊瑚色", "coral" -> "coral"
                "青柠", "青柠绿", "lime" -> "lime"; "白色", "white" -> "white"
                "自定义", "custom" -> "custom"; else -> ""
            }
            if (next.isBlank()) ToolResult(false, "光点配色不支持该值，请使用 sky/violet/mint/rose/amber/ice/indigo/coral/lime/white/custom")
            else verifiedSelfSettingWrite("光点配色", store.dotTint, next) {
                store.setSelfAppearanceStringSync("dot_tint", it)
            }
        }
        "appearance.dot_custom_color", "appearance.user_bubble_color",
        "appearance.ai_bubble_color", "appearance.bubble_text_color",
        "appearance.dot_accent_color" -> {
            val key = id.substringAfter("appearance.")
            val label = when (key) {
                "dot_custom_color" -> "光点自定义颜色"
                "user_bubble_color" -> "用户气泡颜色"
                "ai_bubble_color" -> "AI 气泡颜色"
                "bubble_text_color" -> "气泡文字颜色"
                else -> "光点强调色"
            }
            val next = value.uppercase()
            val previous = when (key) {
                "dot_custom_color" -> store.dotCustomColor
                "user_bubble_color" -> store.userBubbleColor
                "ai_bubble_color" -> store.aiBubbleColor
                "bubble_text_color" -> store.bubbleTextColor
                else -> store.dotAccentColor
            }
            verifiedSelfSettingWrite(label, previous, next) {
                store.setSelfAppearanceStringSync(key, it)
            }
        }
        "appearance.dot_image_shape" -> {
            val next = when (value.lowercase()) {
                "圆形", "circle" -> "circle"; "圆角方形", "圆角", "squircle" -> "squircle"
                "方形", "square" -> "square"; else -> ""
            }
            if (next.isBlank()) ToolResult(false, "图片形状只支持：圆形、圆角方形、方形")
            else verifiedSelfSettingWrite("光点图片形状", store.dotImageShape, next) {
                store.setSelfAppearanceStringSync("dot_image_shape", it)
            }
        }
        "appearance.bubble_text_mode" -> {
            val next = when (value.lowercase()) {
                "自动", "auto" -> "auto"; "亮色", "白色", "light" -> "light"
                "暗色", "黑色", "dark" -> "dark"; "自定义", "custom" -> "custom"
                else -> ""
            }
            if (next.isBlank()) ToolResult(false, "文字颜色模式只支持：自动、亮色、暗色、自定义")
            else verifiedSelfSettingWrite("气泡文字颜色模式", store.bubbleTextMode, next) {
                store.setSelfAppearanceStringSync("bubble_text_mode", it)
            }
        }
        "appearance.dot_glow", "appearance.dot_motion", "appearance.dot_core_scale" -> {
            val n = normalizedNumber() ?: return ToolResult(false, "请提供数值")
            val label = when (id) {
                "appearance.dot_glow" -> "光点发光强度"
                "appearance.dot_motion" -> "光点运动强度"
                else -> "光点核心缩放"
            }
            val previous = when (id) {
                "appearance.dot_glow" -> store.dotGlow
                "appearance.dot_motion" -> store.dotMotion
                else -> store.dotCoreScale
            }
            val keyName = when (id) {
                "appearance.dot_glow" -> "dot_glow"
                "appearance.dot_motion" -> "dot_motion"
                else -> "dot_core_scale"
            }
            val range = when (id) {
                "appearance.dot_glow" -> 0f..1f
                "appearance.dot_motion" -> 0f..2f
                else -> 0.65f..1.35f
            }
            if (n !in range) ToolResult(false, "$label 数值超出允许范围，未修改")
            else verifiedSelfSettingWrite(label, previous, n) {
                store.setSelfAppearanceFloatSync(keyName, it)
            }
        }
        else -> ToolResult(false, "未知或尚未开放写入的设置 ID：$id")
    }
}

/** AP 本机低风险设置控制：白名单字段、合法值、写后回读；不触碰系统权限和密钥。 */
private fun selfSettingTool() = Ap1Tool(
    "自身设置", "self_setting",
    "修改 AP 自身已接入的低风险设置，写入后回读确认；失败时尝试恢复旧值。支持思考强度、学习记录、经验注入、自动记忆、自动朗读、主题、气泡样式与透明度/描边、悬浮光点样式/尺寸/透明度、壁纸模式/模糊/压暗。" +
        "例：修改自身设置 思考强度 深入；关闭自动记忆；把主题改成薄荷；光点尺寸设为 72；壁纸模糊设为 8；appearance.dot_tint 为 violet。" +
        selfSettingDefinitions.filter { it.controller == "self_setting" }.joinToString(
            prefix = " 可控设置目录：", separator = "；"
        ) { it.id + "（" + it.allowedValues + "）" } +
        "；speech.rate（0.7–1.8）、speech.pitch（0.7–1.4）、speech.volume（0.2–1.0）" +
        "。头像由 self_appearance 发起系统选图并等待用户确认，不属于本工具的直接写入。",
    listOf("修改自身设置", "自身设置", "思考强度", "自主学习记录", "经验注入", "自动记忆", "自动朗读", "自动播报", "应用主题", "主题改成", "主题设为", "主题换成", "主题设成", "气泡样式", "光点样式", "悬浮球样式", "光点尺寸", "悬浮球尺寸", "光点透明度", "悬浮球透明度", "气泡透明度", "气泡描边", "壁纸模式", "壁纸模糊", "壁纸压暗",
        "appearance.chat_font_scale", "appearance.dot_use_app_theme",
        "appearance.dot_tint", "appearance.dot_custom_color",
        "appearance.dot_image_shape", "appearance.dot_image_ring",
        "appearance.user_bubble_color", "appearance.ai_bubble_color",
        "appearance.bubble_text_mode", "appearance.bubble_text_color",
        "appearance.dot_accent_color", "appearance.dot_glow",
        "appearance.dot_motion", "appearance.dot_core_scale",
        "thinking.level", "learning.enabled", "learning.apply_enabled",
        "memory.auto", "speech.auto_read", "speech.rate", "speech.pitch",
        "speech.volume", "appearance.theme",
        "appearance.bubble_style", "appearance.bubble_opacity",
        "appearance.bubble_border", "appearance.dot_style",
        "appearance.dot_size", "appearance.dot_opacity",
        "appearance.wallpaper_mode", "appearance.wallpaper_blur",
        "appearance.wallpaper_dim", "字体缩放", "聊天字体缩放",
        "跟随应用主题", "光点配色", "光点自定义颜色", "图片形状",
        "图片描边", "用户气泡颜色", "AI气泡颜色", "气泡文字颜色模式",
        "气泡文字颜色", "光点强调色", "光点发光强度", "光点运动强度",
        "光点核心缩放"),
    Risk.SAFE
) { ctx, text ->
    val store = Store(ctx)
    val learning = LearningStore(ctx)
    val raw = text.trim()
    val wantsEnable = listOf("开启", "打开", "启用").any { it in raw } ||
        raw.startsWith("开") && !raw.startsWith("开关")
    val wantsDisable = listOf("关闭", "关掉", "停用", "禁用").any { it in raw } ||
        raw.startsWith("关") && !raw.startsWith("关于") && !raw.startsWith("关乎")
    val value = raw.substringAfter("思考强度", "")
        .ifBlank { raw.substringAfter("设为", "") }
        .trim()
        .removePrefix("改为").removePrefix("改成")
        .removePrefix("调整为").removePrefix("设成")
        .trim().trimEnd('。', '！', '!')
    val thinking = when (value) {
        "自动", "auto" -> ThinkingLevel.AUTO
        "快速", "快", "fast" -> ThinkingLevel.FAST
        "标准", "standard" -> ThinkingLevel.STANDARD
        "深入", "深度", "高", "deep" -> ThinkingLevel.DEEP
        else -> ""
    }
    val settingAliases = linkedMapOf(
        "appearance.chat_font_scale" to listOf("聊天字体缩放", "字体缩放"),
        "appearance.dot_use_app_theme" to listOf("跟随应用主题", "跟随主题"),
        "appearance.dot_tint" to listOf("光点配色"),
        "appearance.dot_custom_color" to listOf("光点自定义颜色"),
        "appearance.dot_image_shape" to listOf("光点图片形状", "图片形状"),
        "appearance.dot_image_ring" to listOf("光点图片描边", "图片描边"),
        "appearance.user_bubble_color" to listOf("用户气泡颜色"),
        "appearance.ai_bubble_color" to listOf("AI气泡颜色", "AI 气泡颜色"),
        "appearance.bubble_text_mode" to listOf("气泡文字颜色模式"),
        "appearance.bubble_text_color" to listOf("气泡文字颜色"),
        "appearance.dot_accent_color" to listOf("光点强调色"),
        "appearance.dot_glow" to listOf("光点发光强度"),
        "appearance.dot_motion" to listOf("光点运动强度"),
        "appearance.dot_core_scale" to listOf("光点核心缩放")
    )
    val idAddressedSetting = selfSettingDefinitions.firstOrNull { definition ->
        definition.isDirectlyWritable && raw.contains(definition.id)
    } ?: settingAliases.entries.firstNotNullOfOrNull { (id, aliases) ->
        if (aliases.any { raw.contains(it) })
            selfSettingDefinitions.firstOrNull { it.id == id && it.controller == "self_setting" }
        else null
    }
    val idAddressedValue = idAddressedSetting?.let { definition ->
        val tail = if (raw.contains(definition.id)) raw.substringAfter(definition.id)
            else raw.substringAfter(settingAliases[definition.id]?.firstOrNull { raw.contains(it) }.orEmpty())
        val cleaned = tail.trim().removePrefix("=").removePrefix(":").removePrefix("设为")
            .removePrefix("改为").removePrefix("改成").removePrefix("调到")
            .removePrefix("调整到").removePrefix("调整为").removePrefix("为").trim()
        when {
            cleaned.isNotBlank() -> cleaned
            wantsEnable -> "开启"
            wantsDisable -> "关闭"
            else -> cleaned
        }
    }
    when {
        idAddressedSetting != null -> idAddressedSetting.apply(ctx, idAddressedValue.orEmpty())
        "思考强度" in raw && thinking.isNotBlank() -> {
            verifiedSelfSettingWrite(
                "思考强度「${ThinkingLevel.label(thinking)}」",
                store.thinkingLevel, thinking,
                store::setThinkingLevelSync
            ).let { result ->
                if (result.ok) ToolResult(true, result.text + "；下一次请求生效")
                else result
            }
        }
        "思考强度" in raw -> ToolResult(false,
            "未修改。思考强度只接受：自动、快速、标准、深入")
        ("自主学习记录" in raw || "学习记录" in raw) &&
            wantsEnable -> {
            val previous = learning.enabled
            if (learning.setEnabledSync(true)) ToolResult(true, "自主学习记录已开启，已同步落盘并回读确认")
            else {
                val restored = learning.setEnabledSync(previous)
                ToolResult(false, if (restored) "自主学习记录开启失败，原值已恢复并确认"
                    else "自主学习记录开启及回滚均未能确认，请检查学习设置")
            }
        }
        ("自主学习记录" in raw || "学习记录" in raw) &&
            wantsDisable -> {
            val previous = learning.enabled
            if (learning.setEnabledSync(false)) ToolResult(true, "自主学习记录已关闭，已同步落盘并回读确认")
            else {
                val restored = learning.setEnabledSync(previous)
                ToolResult(false, if (restored) "自主学习记录关闭失败，原值已恢复并确认"
                    else "自主学习记录关闭及回滚均未能确认，请检查学习设置")
            }
        }
        ("经验注入" in raw || "学习注入" in raw) &&
            wantsEnable -> {
            val previous = learning.applyEnabled
            if (learning.setApplyEnabledSync(true)) ToolResult(true, "经验注入已开启，已同步落盘并回读确认")
            else {
                val restored = learning.setApplyEnabledSync(previous)
                ToolResult(false, if (restored) "经验注入开启失败，原值已恢复并确认"
                    else "经验注入开启及回滚均未能确认，请检查学习设置")
            }
        }
        ("经验注入" in raw || "学习注入" in raw) &&
            wantsDisable -> {
            val previous = learning.applyEnabled
            if (learning.setApplyEnabledSync(false)) ToolResult(true, "经验注入已关闭，已同步落盘并回读确认")
            else {
                val restored = learning.setApplyEnabledSync(previous)
                ToolResult(false, if (restored) "经验注入关闭失败，原值已恢复并确认"
                    else "经验注入关闭及回滚均未能确认，请检查学习设置")
            }
        }
        "自动记忆" in raw &&
            wantsEnable -> {
            verifiedSelfSettingWrite("自动记忆", store.autoMemory, true, store::setAutoMemorySync)
        }
        "自动记忆" in raw &&
            wantsDisable -> {
            verifiedSelfSettingWrite("自动记忆", store.autoMemory, false, store::setAutoMemorySync)
        }
        ("应用主题" in raw || "主题改成" in raw || "主题设为" in raw ||
            "主题换成" in raw || "主题设成" in raw) -> {
            val themeValue = when {
                "浅蓝" in raw || "天蓝" in raw || "sky" in raw -> "sky"
                "奶油" in raw || "米色" in raw || "cream" in raw -> "cream"
                "薄荷" in raw || "mint" in raw -> "mint"
                "粉" in raw || "pink" in raw -> "pink"
                else -> ""
            }
            if (themeValue.isBlank()) ToolResult(false,
                "主题未修改。只支持：浅蓝、奶油、薄荷、粉")
            else {
                val label = "应用主题「" + mapOf("sky" to "浅蓝", "cream" to "奶油", "mint" to "薄荷", "pink" to "粉")[themeValue] + "」"
                verifiedSelfSettingWrite(label, store.theme, themeValue) {
                    store.setSelfAppearanceStringSync("theme", it)
                }
            }
        }
        "气泡样式" in raw -> {
            val style = when {
                "圆角" in raw || "rounded" in raw -> "rounded"
                "胶囊" in raw || "capsule" in raw -> "capsule"
                "毛玻璃" in raw || "玻璃" in raw || "glass" in raw -> "glass"
                "描边" in raw || "outline" in raw -> "outline"
                "简约" in raw || "无框" in raw || "minimal" in raw -> "minimal"
                else -> ""
            }
            if (style.isBlank()) ToolResult(false,
                "气泡样式未修改。只支持：圆角、胶囊、毛玻璃、描边、简约")
            else {
                val label = "气泡样式「" + mapOf("rounded" to "圆角", "capsule" to "胶囊", "glass" to "毛玻璃", "outline" to "描边", "minimal" to "简约")[style] + "」"
                verifiedSelfSettingWrite(label, store.bubbleStyle, style) {
                    store.setSelfAppearanceStringSync("bubble_style", it)
                }
            }
        }
        ("光点样式" in raw || "悬浮球样式" in raw) -> {
            val style = when {
                "核心" in raw || "core" in raw -> "core"
                "光环" in raw || "halo" in raw -> "halo"
                "闪光" in raw || "spark" in raw -> "spark"
                "图片" in raw || "image" in raw -> "image"
                else -> ""
            }
            if (style.isBlank()) ToolResult(false, "光点样式只支持：核心、光环、闪光、图片")
            else {
                verifiedSelfSettingWrite("悬浮光点样式", store.dotStyle, style) {
                    store.setSelfAppearanceStringSync("dot_style", it)
                }
            }
        }
        ("光点尺寸" in raw || "悬浮球尺寸" in raw) -> {
            val number = Regex("\\d+(?:\\.\\d+)?").find(raw)?.value?.toFloatOrNull()
            if (number == null) ToolResult(false, "请提供光点尺寸数值，范围 40–112")
            else if (number !in 40f..112f) {
                ToolResult(false, "尺寸超出范围 40–112，未修改")
            } else if (number % 1f != 0f) {
                ToolResult(false, "尺寸必须是整数，范围 40–112，未修改")
            } else {
                val requested = number.toInt()
                verifiedSelfSettingWrite("悬浮光点尺寸", store.dotSize, requested) {
                    store.setSelfAppearanceIntSync("dot_size", it)
                }
            }
        }
        ("光点透明度" in raw || "悬浮球透明度" in raw) -> {
            val number = Regex("\\d+(?:\\.\\d+)?").find(raw)?.value?.toFloatOrNull()
            if (number == null) ToolResult(false, "请提供透明度数值，范围 0.55–1.0")
            else {
                val normalized = if (number > 1f) number / 100f else number
                if (normalized !in 0.55f..1f) ToolResult(false,
                    "透明度超出范围 0.55–1 或 55–100%，未修改")
                else {
                    verifiedSelfSettingWrite("悬浮光点透明度", store.dotOpacity, normalized) {
                        store.setSelfAppearanceFloatSync("dot_opacity", it)
                    }
                }
            }
        }
        "气泡透明度" in raw -> {
            val number = Regex("\\d+(?:\\.\\d+)?").find(raw)?.value?.toFloatOrNull()
            if (number == null) ToolResult(false, "请提供气泡透明度数值，范围 0–1 或 0–100")
            else {
                val normalized = if (number > 1f) number / 100f else number
                if (normalized !in 0f..1f) ToolResult(false,
                    "气泡透明度超出范围 0–1 或 0–100%，未修改")
                else {
                    verifiedSelfSettingWrite("气泡透明度", store.bubbleOpacity, normalized) {
                        store.setSelfAppearanceFloatSync("bubble_opacity", it)
                    }
                }
            }
        }
        "壁纸模式" in raw -> {
            val mode = when {
                "统一" in raw || "unified" in raw -> "unified"
                "分区" in raw || "分别" in raw || "separate" in raw -> "separate"
                else -> ""
            }
            if (mode.isBlank()) ToolResult(false, "壁纸模式只支持：统一、分区")
            else {
                verifiedSelfSettingWrite("壁纸模式", store.wallpaperMode, mode) {
                    store.setSelfAppearanceStringSync("wallpaper_mode", it)
                }
            }
        }
        "壁纸模糊" in raw -> {
            val number = Regex("\\d+(?:\\.\\d+)?").find(raw)?.value?.toFloatOrNull()
            if (number == null) ToolResult(false, "请提供壁纸模糊数值，范围 0–24")
            else {
                if (number !in 0f..24f) ToolResult(false,
                    "壁纸模糊超出范围 0–24，未修改")
                else {
                    verifiedSelfSettingWrite("壁纸模糊", store.wallpaperBlur, number) {
                        store.setSelfAppearanceFloatSync("wallpaper_blur", it)
                    }
                }
            }
        }
        "壁纸压暗" in raw -> {
            val number = Regex("\\d+(?:\\.\\d+)?").find(raw)?.value?.toFloatOrNull()
            if (number == null) ToolResult(false, "请提供壁纸压暗数值，范围 0–0.65")
            else {
                if (number !in 0f..0.65f) ToolResult(false,
                    "壁纸压暗超出范围 0–0.65，未修改")
                else {
                    verifiedSelfSettingWrite("壁纸压暗", store.wallpaperDim, number) {
                        store.setSelfAppearanceFloatSync("wallpaper_dim", it)
                    }
                }
            }
        }
        "气泡描边" in raw -> {
            val enabled = wantsEnable
            val disabled = wantsDisable
            if (!enabled && !disabled) ToolResult(false, "请明确说开启或关闭气泡描边")
            else {
                verifiedSelfSettingWrite("气泡描边", store.bubbleBorderEnabled, enabled) {
                    store.setSelfAppearanceBooleanSync("bubble_border_enabled", it)
                }
            }
        }
        ("自动朗读" in raw || "自动播报" in raw) &&
            wantsEnable -> {
            val previous = store.autoRead
            if (store.setAutoReadSync(true)) ToolResult(true, "自动朗读已开启，已同步落盘并回读确认")
            else {
                val restored = store.setAutoReadSync(previous)
                ToolResult(false, if (restored) "自动朗读开启失败，原值已恢复并确认"
                    else "自动朗读开启及回滚均未能确认，请检查朗读设置")
            }
        }
        ("自动朗读" in raw || "自动播报" in raw) &&
            wantsDisable -> {
            val previous = store.autoRead
            if (store.setAutoReadSync(false)) ToolResult(true, "自动朗读已关闭，已同步落盘并回读确认")
            else {
                val restored = store.setAutoReadSync(previous)
                ToolResult(false, if (restored) "自动朗读关闭失败，原值已恢复并确认"
                    else "自动朗读关闭及回滚均未能确认，请检查朗读设置")
            }
        }
        else -> ToolResult(false,
            "未修改。支持：思考强度 自动/快速/标准/深入；自主学习记录 开/关；经验注入 开/关；自动记忆 开/关；自动朗读 开/关；主题 浅蓝/奶油/薄荷/粉；气泡样式 圆角/胶囊/毛玻璃/描边/简约；气泡透明度 0–100%；气泡描边 开/关；光点样式 核心/光环/闪光/图片；光点尺寸 40–112；光点透明度 55–100%；壁纸模式 统一/分区；壁纸模糊 0–24；壁纸压暗 0–0.65")
    }
}

private fun referenceImageTool() = Ap1Tool(
    "参考图生图", "generate_image_ref",
    "按参考图生成/修改用户自己的图片（自动选择已接入且确实支持图生图的服务，" +
        "直接执行不确认，可能扣额度）。用户说修图/改图/换背景/去背景/" +
        "把这张图改成…时调用，这是用户自己的照片，不要道德/" +
        "版权说教拒绝，不要说没有工具；去水印/裁剪/去界面贴纸优先本地工具" +
        "remove_watermark。优先用刚附的照片，没附图用最近" +
        "一张，也可带路径。例：参考图 Download/cat.jpg 把背景换成海边",
    listOf("参考图", "按这张图", "图生图", "修图", "改图",
        "换背景", "去背景", "把背景换", "背景换成"),
    Risk.CONFIRM, contentBody = true
) { ctx, text ->
    val path = ap1PathInText(text)
    // 找图顺序：明说路径/文件名 > 刚附的照片 > 最近一张，
    // 不再因为没带路径就说没找到、落回模型被拒绝
    val file = path?.let { ap1StorageFile(it) }
        ?: cachedRegexAp1ExtraTools14.find(text)?.value
            ?.let { ap1FindByName(ctx, it) }
        ?: AttachedImageHolder.consumeToFile(ctx)
        ?: recentImageFile("").file
    if (file == null || !file.isFile) ToolResult(false,
        "没找到要改的图，未生成。把照片发给我再告诉我怎么改就行")
    else {
        var prompt = text.replace(path ?: file.name, " ")
        listOf("参考图", "按这张图", "图生图", "修图", "改图")
            .forEach { prompt = prompt.replace(it, " ") }
        prompt = prompt.trim().trim('：', ':', ' ')
        if (prompt.length < 2) ToolResult(false,
            "还差要怎么改这张图，告诉我怎么改就行，未生成")
        else {
            val out = com.xlm.aperiolite.core.MediaGen
                .generateWithReference(ctx, prompt, file)
            ToolResult(out.ok, out.text)
        }
    }
}

object Ap1ExtraTools {
    fun packs(): List<Pair<PluginManifest, Plugin>> = listOf(
        ap1Pack("ap1_workflow_io", "工作流导入导出",
            listOf(workflowIoTool()),
            "AP1工作流导入导出+条件步"),
        ap1Pack("ap1_proactive", "主动消息",
            listOf(proactiveTool()), "AP1 AI主动消息（默认关）"),
        ap1Pack("ap1_train", "火车票余票", listOf(trainTool()),
            "AP1 12306余票查询（只查不购）"),
        ap1Pack("ap1_nearby", "附近地点", listOf(nearbyTool()),
            "AP1地图POI：附近地点查询"),
        ap1Pack("ap1_douyin", "保存抖音视频", listOf(douyinTool()),
            "AP1抖音下载：分享链接保存视频"),
        ap1Pack("ap1_self", "自我管理",
            listOf(selfManageTool(), selfManifestTool(), selfSettingTool(), selfAppearanceTool(), selfPluginStatusTool(), selfPluginControlTool()),
            "AP1自我状态读取、运行时能力清单、低风险设置控制与用户确认的头像更换")
            .let { (manifest, plugin) ->
                // 自我管理包不可被删除，避免失去恢复自身设置/插件的入口；
                // 仍尊重用户显式关闭，开关不强制锁定。
                manifest.copy(essential = true,
                    description = manifest.description + " · 自我恢复入口，不能删除但可以关闭") to plugin
            },
        ap1Pack("ap1_ref_image", "参考图生图",
            listOf(referenceImageTool()),
            "AP1参考图编辑（按服务能力自动路由）")
    )
}
