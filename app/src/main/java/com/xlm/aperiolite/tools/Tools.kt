package com.xlm.aperiolite.tools

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.AlarmClock
import androidx.core.app.NotificationCompat
import com.xlm.aperiolite.core.Stop
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit

/** 工具结果带成败：失败必须明说，不许假装成功。 */
data class ToolResult(val ok: Boolean, val text: String)

enum class Risk { SAFE, CONFIRM, BLOCK }

/**
 * 所有能力统一形状。第一层直达路由用 match/describe/run；
 * 第二层模型工具调用用 nameEn/description/paramsSchema，共用同一接口。
 * run 在后台线程执行（可能联网/写文件），实现里不要碰 UI。
 * 注：不做工作区分组（用户明确不要，多余，不吸收上游这一项）。
 */
interface Tool {
    val name: String
    val nameEn: String
    val description: String
    val paramsSchema: String
    val risk: Risk get() = Risk.CONFIRM
    fun available(): Boolean = true
    fun match(text: String): Boolean
    fun describe(text: String): String
    fun run(ctx: Context, text: String): ToolResult
}

/**
 * 工具安全包装：插件工具任何一处抛异常（名字/风险/匹配/说明/执行）
 * 都只影响它自己，不拖闪退、不拖垮整次聊天。风险读不出来时按
 * 「需确认」处理（宁可多问一句，不可免确认直跑）。
 * 直达路由、模型调用、插件注册返回的都是包装后的工具。
 */
class SafeTool(private val delegate: Tool) : Tool {
    override val name: String
        get() = try { delegate.name.ifBlank { "未知工具" } } catch (_: Exception) { "未知工具" }
    override val nameEn: String
        get() = try { delegate.nameEn } catch (_: Exception) { "" }
    override val description: String
        get() = try { delegate.description } catch (_: Exception) { "" }
    override val paramsSchema: String
        get() = try { delegate.paramsSchema } catch (_: Exception) { "{}" }
    override val risk: Risk
        get() = try { delegate.risk } catch (_: Exception) { Risk.CONFIRM }
    override fun available(): Boolean =
        try { delegate.available() } catch (_: Exception) { false }
    override fun match(text: String): Boolean =
        try { delegate.match(text) } catch (_: Exception) { false }
    override fun describe(text: String): String =
        try { delegate.describe(text).ifBlank { "执行「$name」" } }
        catch (_: Exception) { "执行「$name」" }
    override fun run(ctx: Context, text: String): ToolResult =
        try { delegate.run(ctx, text) }
        catch (_: Exception) { ToolResult(false, "「$name」执行失败，未完成，稍后再试") }
}

fun Tool.safe(): Tool = if (this is SafeTool) this else SafeTool(this)

/**
 * 确认闸门判定（界面层接线用）：安全工具可直达执行、普通工具先确认、
 * 禁止级直接拒绝。执行层 runToolSafely 还会再复查一遍禁止/可用/停止，
 * 界面漏判也不会真执行。
 */
enum class GateDecision { RUN_DIRECT, NEED_CONFIRM, REFUSED }

fun gateDecision(tool: Tool): GateDecision = when (tool.safe().risk) {
    Risk.SAFE -> GateDecision.RUN_DIRECT
    Risk.CONFIRM -> GateDecision.NEED_CONFIRM
    Risk.BLOCK -> GateDecision.REFUSED
}

/** 给模型看的工具清单（OpenAI 兼容 tools 格式）。 */
fun toolsJson(tools: List<Tool>): JSONArray {
    val arr = JSONArray()
    val seen = mutableSetOf<String>()
    tools.map { it.safe() }
        // 禁止级不进模型清单，免得模型反复想调；重名只留第一个
        .filter { it.available() && it.risk != Risk.BLOCK }
        .forEach { t ->
            if (!Regex("[a-zA-Z0-9_-]{1,64}").matches(t.nameEn)) return@forEach
            if (!seen.add(t.nameEn)) return@forEach
            // 单个工具参数说明写坏只跳过它，不拖垮整次聊天
            val schema = try { JSONObject(t.paramsSchema) } catch (_: Exception) { return@forEach }
            arr.put(
                JSONObject().put("type", "function").put(
                    "function", JSONObject()
                        .put("name", t.nameEn)
                        .put("description", t.description)
                        .put("parameters", schema)
                )
            )
        }
    return arr
}

/** 模型工具调用转回直达文本，走同一道确认闸门。识别不了返回 null。 */
fun toolFromModelCall(tools: List<Tool>, nameEn: String, argsJson: String): Pair<Tool, String>? {
    val tool = tools.map { it.safe() }.firstOrNull { it.nameEn == nameEn } ?: return null
    val a = try { JSONObject(argsJson) } catch (_: Exception) { JSONObject() }
    fun clean(s: String, max: Int) =
        s.replace(Regex("[\\r\\n]+"), " ").trim().take(max)
    val text = when (nameEn) {
        "open_app" -> {
            val app = clean(a.optString("app"), 30)
            if (app.isEmpty()) return null
            "打开$app"
        }
        "set_alarm" -> {
            if (!a.has("hour")) return null
            val hour = a.optInt("hour", -1); val minute = a.optInt("minute", 0)
            val offset = a.optInt("day_offset", 0)
            // 日期偏移超范围不默默当今天，识别不了就明说未执行
            if (hour !in 0..23 || minute !in 0..59 || offset !in 0..2) return null
            val day = when (offset) { 1 -> "明天"; 2 -> "后天"; else -> "" }
            "$day${hour}点${minute}分闹钟"
        }
        "weather" -> clean(a.optString("city"), 30) + "今天天气怎么样"
        // 插件工具走通用形状：优先取 text/query/input 字段，没有就把参数原文交给插件自己解析
        else -> listOf("text", "query", "input")
            .firstNotNullOfOrNull { clean(a.optString(it), 2000).takeIf { s -> s.isNotEmpty() } }
            ?: argsJson.trim().take(2000)
    }
    if (text.isBlank() || text == "打开") return null
    return tool to text
}

// 问原理/问方式/假设句不是办事指令，三工具共用这一道防误触发
private val CONCEPT_WORDS = listOf(
    "怎么形成", "原理", "为什么", "为何", "是什么", "什么意思",
    "系统怎么", "历史", "怎么", "如何", "能不能", "可不可以",
    "是否", "会不会", "步骤", "教程", "区别"
)

class OpenAppTool : Tool {
    override val name = "开应用"
    override val nameEn = "open_app"
    override val description = "按应用名字打开手机上已安装的应用"
    override val paramsSchema =
        """{"type":"object","properties":{"app":{"type":"string","description":"应用名字"}},"required":["app"]}"""

    override fun match(t: String): Boolean {
        // 问原理/问方式/否定句不是开应用，别乱弹确认
        if (t.trim().length > 40) return false
        if (CONCEPT_WORDS.any { it in t } || "方式" in t) return false
        if (listOf("不要", "别打开", "不用", "无需", "取消").any { it in t }) return false
        return appName(t).isNotEmpty()
    }

    private fun appName(t: String): String {
        var s = t.trim()
        // 礼貌/意愿前缀可叠加（「麻烦你帮我打开…」），循环剥到动词为止
        var changed = true
        while (changed) {
            changed = false
            listOf(
                "请帮我", "麻烦你", "帮我", "请你", "麻烦", "请", "我想", "我要",
                "帮忙", "给我", "替我", "现在", "马上", "立刻"
            ).forEach {
                if (s.startsWith(it)) { s = s.removePrefix(it).trim(); changed = true }
            }
        }
        val verb = listOf("打开", "开启", "启动").firstOrNull { s.startsWith(it) }
            ?: return ""
        s = s.removePrefix(verb).trim()
        listOf("一下", "下").forEach { s = s.removePrefix(it).trim() }
        s = s.trimEnd('。', '！', '？', '.', '!', '?', '，', ',', '、')
            .removeSuffix("谢谢").removeSuffix("看一下").removeSuffix("看看")
            .removeSuffix("一下").removeSuffix("吧").removeSuffix("呢").trim()
        // 名字里带分句/从属说法，多半是「打开微信的通知」这类整句，不是应用名。
        // 不禁「里」字：「阿里云盘」这类真应用名带里，禁了会漏触发。
        if (s.isEmpty() || s.length > 20) return ""
        if (s.any { it in "，。；：、？?！!" }) return ""
        if (listOf("的", "打开", "开启", "启动").any { it in s }) return ""
        return s
    }

    override fun describe(t: String): String {
        val name = appName(t)
        return if (name.isEmpty()) "打开应用（没听清名字：${t.trim().take(30)}）"
        else "打开应用「$name」"
    }

    override fun run(ctx: Context, t: String): ToolResult {
        val name = appName(t)
        if (name.isEmpty()) return ToolResult(false, "没听清要打开哪个应用")
        val pm = ctx.packageManager
        // 清单已声明 QUERY_ALL_PACKAGES（自用），Android 11+ 也能看到全部应用
        val apps = try { pm.getInstalledApplications(0) } catch (_: Exception) {
            return ToolResult(false, "读取应用列表失败，稍后再试")
        }
        // 名字只查一遍；单个应用标签读不出来只跳过它
        val launchable = apps.mapNotNull { app ->
            try {
                if (pm.getLaunchIntentForPackage(app.packageName) == null) null
                else app to pm.getApplicationLabel(app).toString()
            } catch (_: Exception) { null }
        }.filter { it.second.isNotBlank() }
        // 全名精确命中优先；只说一部分时，唯一包含才认。
        // 多个都包含（如「地图」对上好几个）不明说猜一个，列出来让用户说全名；
        // 单字只认全名，免得「打开微」乱认微博/微信。
        val exact = launchable.filter { it.second == name }
        val partial = if (name.length >= 2)
            launchable.filter { name in it.second } else emptyList()
        val hit = when {
            exact.size == 1 -> exact[0]
            exact.size > 1 -> return ToolResult(false,
                "有 ${exact.size} 个应用都叫「$name」，AP2 分不清，没打开")
            partial.size == 1 -> partial[0]
            partial.size > 1 -> return ToolResult(false,
                "「$name」对上多个应用：" +
                    partial.take(5).joinToString("、") { it.second } +
                    "，说全名再打开，没打开")
            else -> return ToolResult(false, "没找到应用「$name」，确认装了且名字没说错")
        }
        val app = hit.first; val label = hit.second
        val intent = pm.getLaunchIntentForPackage(app.packageName)
            ?: return ToolResult(false, "应用「$label」打不开")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            ToolResult(true, "已打开 $label")
        } catch (_: Exception) {
            ToolResult(false, "打开「$label」失败，这个应用可能被停用了")
        }
    }
}

data class AlarmSpec(val hour: Int, val minute: Int, val dayOffset: Int)

private fun cnNum(s: String): Int? {
    s.toIntOrNull()?.let { return it }
    val digits = mapOf(
        '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9
    )
    if (s == "十") return 10
    val ten = s.indexOf('十')
    if (ten >= 0) {
        val tens = if (ten == 0) 1 else digits[s[ten - 1]] ?: return null
        val ones = if (ten == s.lastIndex) 0 else digits[s[ten + 1]] ?: return null
        return tens * 10 + ones
    }
    return if (s.length == 1) digits[s[0]] else null
}

/** 解析「明天晚上7点半」「后天早上七点三十分」这类说法。 */
fun parseAlarm(t: String): AlarmSpec? {
    val m = Regex("""(\d{1,2}|[零一二两三四五六七八九十]{1,3})\s*[:：点时]\s*(半|\d{1,2}|[零一二两三四五六七八九十]{1,3})?\s*分?""")
        .find(t) ?: return null
    var hour = cnNum(m.groupValues[1]) ?: return null
    val minute = when (val g = m.groupValues[2]) {
        "" -> 0
        "半" -> 30
        else -> cnNum(g) ?: return null
    }
    if (hour !in 0..23 || minute !in 0..59) return null
    var nightMidnight = false
    when {
        listOf("晚上", "今晚", "明晚", "夜里").any { it in t } ->
            if (hour == 12) { hour = 0; nightMidnight = true }
            else if (hour < 12) hour += 12
        listOf("下午", "傍晚").any { it in t } -> if (hour < 12) hour += 12
        "中午" in t -> if (hour in 1..10) hour += 12
        listOf("凌晨", "早上", "上午", "清晨", "明早", "今早", "明晨").any { it in t } -> if (hour == 12) hour = 0
    }
    var dayOffset = when {
        "后天" in t -> 2
        "明天" in t || "明早" in t || "明晚" in t -> 1
        else -> 0
    }
    // 「明天晚上12点」是明天夜里结束的零点，即后天 0 点，不是明天 0 点。
    // 没说日期的「今晚12点」由 alarmTarget 的已过顺延处理，不在这里加。
    if (nightMidnight && dayOffset > 0) dayOffset += 1
    return AlarmSpec(hour, minute, dayOffset)
}

/** 目标时刻：没说日期且今天已过，顺延到明天（最近一次）。 */
fun alarmTarget(spec: AlarmSpec): Calendar {
    val c = Calendar.getInstance()
    c.add(Calendar.DAY_OF_YEAR, spec.dayOffset)
    c.set(Calendar.HOUR_OF_DAY, spec.hour)
    c.set(Calendar.MINUTE, spec.minute)
    c.set(Calendar.SECOND, 0)
    c.set(Calendar.MILLISECOND, 0)
    if (spec.dayOffset == 0 && c.timeInMillis <= System.currentTimeMillis()) {
        c.add(Calendar.DAY_OF_YEAR, 1)
    }
    return c
}

private fun fmtTime(c: Calendar): String =
    SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(c.time)

class AlarmTool : Tool {
    override val name = "闹钟"
    override val nameEn = "set_alarm"
    override val description = "设置闹钟，hour 为 24 小时制，day_offset 0 今天 1 明天 2 后天"
    override val paramsSchema =
        """{"type":"object","properties":{"hour":{"type":"integer"},"minute":{"type":"integer"},"day_offset":{"type":"integer"}},"required":["hour","minute"]}"""

    override fun match(t: String): Boolean {
        val s = t.trim()
        if (s.length > 40 || parseAlarm(s) == null) return false
        // 取消/关闭/删除/改期/诉说没响/提问都不是新建闹钟。
        // 尤其「取消7点闹钟」绝不能反手再设一个；改期目前不支持，
        // 交给模型明说，不默默新建第二个。
        if (listOf(
                "取消", "删除", "关掉", "关闭", "停掉", "不要", "别定", "别设",
                "不用", "没响", "不响", "响了", "查看", "有哪些", "为什么",
                "怎么", "如何", "改到", "改成", "修改", "推迟", "提前到",
                "昨天", "昨晚", "刚才", "已经"
            ).any { it in s }) return false
        if ("闹钟" in s) return true
        // 没说「闹钟」二字但明确要叫醒/提醒的，也走闹钟（确认卡明说时间）
        return listOf("提醒我", "叫我", "喊我", "叫醒我").any { it in s }
    }

    override fun describe(t: String): String {
        val spec = parseAlarm(t) ?: return "设置闹钟：$t（时间没听清）"
        val once = if (listOf("每天", "每日", "每周", "工作日").any { it in t })
            "（只设这一次，重复闹钟请在系统时钟里设）" else ""
        return "设置闹钟：${fmtTime(alarmTarget(spec))}$once"
    }

    override fun run(ctx: Context, t: String): ToolResult {
        val spec = parseAlarm(t) ?: return ToolResult(false, "没听清闹钟时间，请说清几点几分")
        val target = alarmTarget(spec)
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return ToolResult(false, "系统闹钟服务不可用，闹钟没设上")
        val exactAllowed = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        if (exactAllowed) {
            return try {
                val fire = PendingIntent.getBroadcast(
                    ctx, (target.timeInMillis % Int.MAX_VALUE).toInt(),
                    Intent(ctx, AlarmReceiver::class.java)
                        .putExtra("label", fmtTime(target) + " 闹钟"),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                // 打开 AP2 的入口用系统启动意图，不写死界面类名，类改名也不崩
                val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ?: Intent(Intent.ACTION_MAIN).setPackage(ctx.packageName)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val show = PendingIntent.getActivity(
                    ctx, 0, launch,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                am.setAlarmClock(AlarmManager.AlarmClockInfo(target.timeInMillis, show), fire)
                // 通知权限没给时到点可能一声不响，设置成功也要明说这个风险
                val notifyWarn = if (Build.VERSION.SDK_INT >= 33 &&
                    ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) "。但通知权限还没给，到点可能不响，请在系统设置→应用→AP2→通知里打开"
                else ""
                ToolResult(true, "闹钟已设置：${fmtTime(target)}，到点 AP2 会响铃提醒$notifyWarn")
            } catch (_: Exception) {
                ToolResult(false, "设置闹钟失败，请检查系统设置里 AP2 的「闹钟和提醒」权限")
            }
        }
        // 没授权精确闹钟：交给系统时钟，并明说日期以时钟为准
        return try {
            val i = Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, spec.hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, spec.minute)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            val wantDay = when (spec.dayOffset) {
                0 -> "今天"; 1 -> "明天"; 2 -> "后天"; else -> "${spec.dayOffset} 天后"
            }
            ToolResult(
                true,
                "未授权精确闹钟，已交给系统时钟设 ${spec.hour}:${"%02d".format(spec.minute)}，" +
                    "但系统时钟只认最近一次，你要的「$wantDay」日期不保证" +
                    "（想按日期设，请在系统设置里给 AP2 开「闹钟和提醒」权限）"
            )
        } catch (_: Exception) {
            ToolResult(false, "找不到时钟应用，闹钟没设上")
        }
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val label = (intent.getStringExtra("label") ?: "闹钟").take(60)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            // 新通道编号：旧通道若已被建成无声，改不了设置，只能换新通道
            // 明确给闹钟铃声+震动，不能指望默认通知声叫醒人
            val channel = NotificationChannel(
                "ap2_alarm_v2", "AP2 闹钟", NotificationManager.IMPORTANCE_HIGH
            ).apply {
                val alarmUri = android.media.RingtoneManager.getDefaultUri(
                    android.media.RingtoneManager.TYPE_ALARM
                ) ?: android.media.RingtoneManager.getDefaultUri(
                    android.media.RingtoneManager.TYPE_NOTIFICATION
                )
                if (alarmUri != null) setSound(
                    alarmUri,
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 500, 300, 500)
            }
            try { nm.createNotificationChannel(channel) } catch (_: Exception) { }
        }
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            ?: Intent(Intent.ACTION_MAIN).setPackage(ctx.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val open = PendingIntent.getActivity(
            ctx, 1, launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        fun build(fullScreen: Boolean) = NotificationCompat.Builder(ctx, "ap2_alarm_v2")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("AP2 闹钟")
            .setContentText(label)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .apply { if (fullScreen) setFullScreenIntent(open, true) }
            .setAutoCancel(true)
            .build()
        val id = (System.currentTimeMillis() % 100000).toInt()
        // 新系统没给全屏提醒权限时退回普通高优先通知，闹钟不能一声不响
        try { nm.notify(id, build(true)) }
        catch (_: Exception) {
            try { nm.notify(id, build(false)) } catch (_: Exception) { }
        }
    }
}

private val http = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .build()

/**
 * 天气联网可真停止：请求登记在册，用户点停止立刻取消在飞的请求，
 * 不等 15 秒超时；两次请求之间也自查停止令牌。
 * 响应封顶 256KB，接口返回异常大内容不撑爆内存。
 */
private object WeatherHttp {
    private val inFlight = java.util.concurrent.CopyOnWriteArraySet<Call>()
    init { Stop.addListener { inFlight.forEach { try { it.cancel() } catch (_: Exception) { } } } }

    fun getJson(url: String): JSONObject {
        if (Stop.shouldAbort()) throw IllegalStateException("已停止")
        val call = http.newCall(
            Request.Builder().url(url).header("User-Agent", "AperioLite").build()
        )
        inFlight += call
        try {
            if (Stop.shouldAbort()) { call.cancel(); throw IllegalStateException("已停止") }
            call.execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("接口返回 " + r.code)
                val body = r.peekBody(256L * 1024).string()
                if (body.isBlank()) throw IllegalStateException("接口没返回内容")
                return JSONObject(body)
            }
        } finally {
            inFlight -= call
        }
    }
}

private fun getJson(url: String): JSONObject = WeatherHttp.getJson(url)

private fun wmoText(code: Int): String = when (code) {
    0 -> "晴"
    1, 2 -> "多云"
    3 -> "阴"
    45, 48 -> "雾"
    51, 53, 55 -> "毛毛雨"
    61, 63, 65 -> "雨"
    66, 67 -> "冻雨"
    71, 73, 75, 77 -> "雪"
    80, 81, 82 -> "阵雨"
    85, 86 -> "阵雪"
    95 -> "雷阵雨"
    96, 99 -> "雷阵雨伴冰雹"
    else -> "天气代码 $code"
}

/** 天气实接 Open-Meteo 免费接口（免密钥）：城市名查坐标再查天气。 */
class WeatherTool(private val defaultCity: () -> String = { "" }) : Tool {
    override val name = "天气"
    override val nameEn = "weather"
    override val description = "查某城市今天/明天天气"
    override val paramsSchema =
        """{"type":"object","properties":{"city":{"type":"string","description":"城市名"}},"required":["city"]}"""
    override val risk: Risk = Risk.SAFE

    override fun match(t: String): Boolean {
        val s = t.trim()
        if (s.length > 30) return false
        // 天气专用概念词表：不能含「怎么/如何」，「天气怎么样/如何」正是查天气
        if (listOf(
                "为什么", "为何", "是什么", "原理", "历史", "形成",
                "不要", "别查", "不用", "无需", "故事", "小说", "电影", "游戏"
            ).any { it in s }) return false
        if (listOf(
                "天气怎么样", "天气如何", "天气怎样", "查天气", "查一下天气",
                "看天气", "天气情况", "天气预报", "会下雨吗", "下雨吗", "会不会下雨"
            ).any { it in s }) return true
        // 「今天天气」这类短句单独说也算查；「今天天气不错啊」是感叹不查
        val bare = s.trimEnd('？', '?', '。', '！', '!', '呢', '吗')
        if (bare.endsWith("天气") && bare.length <= 12) return true
        // 「多少度」太容易误伤（空调/体温/水温）：要有天气语境，
        // 或短句且不带电器/身体词（如「罗甸多少度」「外面多少度」）
        if ("多少度" in s) {
            if (listOf(
                    "空调", "体温", "发烧", "水温", "手机", "电脑", "烤箱",
                    "冰箱", "热水器", "油温", "合适", "应该", "最好"
                ).any { it in s }) return false
            if (listOf("天气", "气温", "外面", "室外", "今天", "明天", "后天", "现在")
                    .any { it in s }) return true
            if (s.length <= 10) return true
        }
        return false
    }

    private fun cityOf(t: String): String {
        // 只剥头尾的说法，不删中间的字，免得把城市名本身删坏
        var s = t.trim().trimEnd('？', '?', '。', '，', ',', '！', '!')
        var changed = true
        while (changed) {
            changed = false
            listOf("请帮我", "帮我", "请", "查一下", "查询", "查", "看看",
                "今天", "明天", "后天", "现在", "当地", "外面", "室外").forEach {
                if (s.startsWith(it)) { s = s.removePrefix(it).trim(); changed = true }
            }
            // 「罗甸县今天天气怎么样」：时间词在城市后面也要剥掉
            listOf("天气怎么样", "天气如何", "天气怎样", "会不会下雨", "会下雨吗",
                "下雨吗", "多少度", "天气预报", "天气情况", "天气",
                "今天", "明天", "后天", "现在", "当地", "外面", "室外", "那边", "这里",
                "的", "了").forEach {
                if (s.endsWith(it)) { s = s.removeSuffix(it).trim(); changed = true }
            }
        }
        return if (s.length in 2..10) s else defaultCity().trim()
    }

    override fun describe(t: String): String {
        val city = cityOf(t)
        return if (city.isEmpty()) "查天气（还没定城市）" else "查 $city 天气"
    }

    override fun run(ctx: Context, t: String): ToolResult {
        val city = cityOf(t)
        if (city.isEmpty()) {
            return ToolResult(false, "不知道查哪个城市：说「罗甸县天气怎么样」，或在设置里填常用城市")
        }
        val dayIdx = when { "后天" in t -> 2; "明天" in t -> 1; else -> 0 }
        val dayName = listOf("今天", "明天", "后天")[dayIdx]
        return try {
            val enc = URLEncoder.encode(city, "UTF-8")
            val geo = getJson(
                "https://geocoding-api.open-meteo.com/v1/search?name=$enc&count=1&language=zh&format=json"
            )
            val results = geo.optJSONArray("results")
            if (results == null || results.length() == 0) {
                return ToolResult(false, "没查到城市「$city」，换个说法试试")
            }
            val place = results.getJSONObject(0)
            val lat = place.getDouble("latitude")
            val lon = place.getDouble("longitude")
            // 同名城市只取第一个结果：把所属地区报出来，查错地方用户能看出来
            val admin = place.optString("admin1").trim()
            val baseName = place.optString("name", city)
            val placeName = if (admin.isNotEmpty() && admin != baseName)
                "$baseName（$admin）" else baseName
            val fc = getJson(
                "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                    "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m" +
                    "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                    "&forecast_days=3&timezone=auto"
            )
            val daily = fc.getJSONObject("daily")
            val dCode = daily.getJSONArray("weather_code").getInt(dayIdx)
            val tMax = daily.getJSONArray("temperature_2m_max").getDouble(dayIdx)
            val tMin = daily.getJSONArray("temperature_2m_min").getDouble(dayIdx)
            val rain = daily.optJSONArray("precipitation_probability_max")?.optInt(dayIdx, -1) ?: -1
            fun deg(v: Double) = kotlin.math.round(v).toInt()
            val sb = StringBuilder()
            sb.append("$placeName$dayName：${wmoText(dCode)}，${deg(tMin)}~${deg(tMax)}℃")
            if (rain >= 0) sb.append("，下雨概率 $rain%")
            if (dayIdx == 0) {
                val cur = fc.getJSONObject("current")
                sb.append(
                    "。现在 ${wmoText(cur.getInt("weather_code"))} ${deg(cur.getDouble("temperature_2m"))}℃" +
                        "，体感 ${deg(cur.getDouble("apparent_temperature"))}℃" +
                        "，湿度 ${cur.getInt("relative_humidity_2m")}%"
                )
            }
            ToolResult(true, sb.toString())
        } catch (_: Exception) {
            if (Stop.shouldAbort()) ToolResult(false, "已停止，天气没查完")
            else ToolResult(false, "查天气失败：网络连不上或天气接口暂时不可用，稍后再试")
        }
    }
}

/** 核心工具只有开应用/闹钟/天气（Open-Meteo 免费接口保留）；口腔录入已从核心拿掉，以后走 Plugin 接口接插件，不进核心。 */
fun defaultTools(defaultCity: () -> String = { "" }): List<Tool> =
    listOf(OpenAppTool(), AlarmTool(), WeatherTool(defaultCity))

/**
 * 工具执行统一入口（最后一道闸，界面漏判也不真执行）：
 * 禁止级拒绝、当前不可用拒绝、已点停止拒绝；执行线程绑定停止令牌，
 * 工具内部可用 Stop.shouldAbort() 自查，用户停止后马上发新任务
 * 也不会让旧工具「复活」。任何异常都变成明说的失败，不闪退。
 */
fun runToolSafely(tool: Tool, ctx: Context, text: String): ToolResult {
    val t = tool.safe()
    if (t.risk == Risk.BLOCK)
        return ToolResult(false, "「${t.name}」属于禁止操作，AP2 不执行")
    if (!t.available())
        return ToolResult(false, "「${t.name}」当前不可用，未执行")
    if (Stop.stopped)
        return ToolResult(false, "已停止，「${t.name}」未执行")
    Stop.bindCurrent()
    return try {
        t.run(ctx, text)
    } catch (_: Exception) {
        if (Stop.shouldAbort()) ToolResult(false, "已停止，「${t.name}」未完成")
        else ToolResult(false, "「${t.name}」执行失败，未完成，稍后再试")
    } finally {
        Stop.unbindCurrent()
    }
}
