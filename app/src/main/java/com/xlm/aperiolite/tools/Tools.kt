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
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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

/** 给模型看的工具清单（OpenAI 兼容 tools 格式）。 */
fun toolsJson(tools: List<Tool>): JSONArray {
    val arr = JSONArray()
    tools.filter { it.available() }.forEach { t ->
        arr.put(
            JSONObject().put("type", "function").put(
                "function", JSONObject()
                    .put("name", t.nameEn)
                    .put("description", t.description)
                    .put("parameters", JSONObject(t.paramsSchema))
            )
        )
    }
    return arr
}

/** 模型工具调用转回直达文本，走同一道确认闸门。识别不了返回 null。 */
fun toolFromModelCall(tools: List<Tool>, nameEn: String, argsJson: String): Pair<Tool, String>? {
    val tool = tools.firstOrNull { it.nameEn == nameEn } ?: return null
    val a = try { JSONObject(argsJson) } catch (_: Exception) { JSONObject() }
    val text = when (nameEn) {
        "open_app" -> "打开" + a.optString("app")
        "set_alarm" -> {
            val day = when (a.optInt("day_offset", 0)) { 1 -> "明天"; 2 -> "后天"; else -> "" }
            "$day${a.optInt("hour")}点${a.optInt("minute")}分闹钟"
        }
        "weather" -> a.optString("city") + "今天天气怎么样"
        "oral_record" -> "口腔录入 " + a.optString("text")
        else -> return null
    }
    if (text.isBlank() || text == "打开" || text == "口腔录入 ") return null
    return tool to text
}

private val CONCEPT_WORDS = listOf("怎么形成", "原理", "为什么", "是什么", "系统怎么", "历史")

class OpenAppTool : Tool {
    override val name = "开应用"
    override val nameEn = "open_app"
    override val description = "按应用名字打开手机上已安装的应用"
    override val paramsSchema =
        """{"type":"object","properties":{"app":{"type":"string","description":"应用名字"}},"required":["app"]}"""

    override fun match(t: String): Boolean {
        val s = t.trim()
        return listOf("打开", "开启", "启动").any { s.startsWith(it) && s.removePrefix(it).trim().isNotEmpty() }
    }

    private fun appName(t: String) =
        listOf("打开", "开启", "启动").fold(t.trim()) { acc, p -> acc.removePrefix(p) }.trim()

    override fun describe(t: String) = "打开应用「${appName(t)}」"

    override fun run(ctx: Context, t: String): ToolResult {
        val name = appName(t)
        if (name.isEmpty()) return ToolResult(false, "没听清要打开哪个应用")
        val pm = ctx.packageManager
        // 清单已声明 QUERY_ALL_PACKAGES（自用），Android 11+ 也能看到全部应用
        val apps = try { pm.getInstalledApplications(0) } catch (e: Exception) {
            return ToolResult(false, "读取应用列表失败：${e.message}")
        }
        val launchable = apps.filter { pm.getLaunchIntentForPackage(it.packageName) != null }
        val app = launchable.firstOrNull { pm.getApplicationLabel(it).toString() == name }
            ?: launchable.firstOrNull { pm.getApplicationLabel(it).toString().contains(name) }
            ?: return ToolResult(false, "没找到应用「$name」，确认装了且名字没说错")
        val label = pm.getApplicationLabel(app).toString()
        val intent = pm.getLaunchIntentForPackage(app.packageName)
            ?: return ToolResult(false, "应用「$label」打不开")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            ToolResult(true, "已打开 $label")
        } catch (e: Exception) {
            ToolResult(false, "打开「$label」失败：${e.message}")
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
    when {
        listOf("下午", "晚上", "今晚", "夜里", "傍晚").any { it in t } -> if (hour < 12) hour += 12
        "中午" in t -> if (hour in 1..10) hour += 12
        listOf("凌晨", "早上", "上午", "清晨").any { it in t } -> if (hour == 12) hour = 0
    }
    val dayOffset = when {
        "后天" in t -> 2
        "明天" in t || "明早" in t || "明晚" in t -> 1
        else -> 0
    }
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

    override fun match(t: String) = "闹钟" in t && parseAlarm(t) != null

    override fun describe(t: String): String {
        val spec = parseAlarm(t) ?: return "设置闹钟：$t（时间没听清）"
        return "设置闹钟：${fmtTime(alarmTarget(spec))}"
    }

    override fun run(ctx: Context, t: String): ToolResult {
        val spec = parseAlarm(t) ?: return ToolResult(false, "没听清闹钟时间，请说清几点几分")
        val target = alarmTarget(spec)
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val exactAllowed = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        if (exactAllowed) {
            return try {
                val fire = PendingIntent.getBroadcast(
                    ctx, (target.timeInMillis % Int.MAX_VALUE).toInt(),
                    Intent(ctx, AlarmReceiver::class.java)
                        .putExtra("label", fmtTime(target) + " 闹钟"),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val show = PendingIntent.getActivity(
                    ctx, 0,
                    Intent(ctx, Class.forName("com.xlm.aperiolite.ui.MainActivity"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                am.setAlarmClock(AlarmManager.AlarmClockInfo(target.timeInMillis, show), fire)
                ToolResult(true, "闹钟已设置：${fmtTime(target)}，到点 AP2 会响铃提醒")
            } catch (e: Exception) {
                ToolResult(false, "设置闹钟失败：${e.message}")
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
            ToolResult(
                true,
                "未授权精确闹钟，已交给系统时钟设 ${spec.hour}:${"%02d".format(spec.minute)}，" +
                    "日期以系统时钟为准（想设明天请在系统设置里给 AP2 开「闹钟和提醒」权限）"
            )
        } catch (e: Exception) {
            ToolResult(false, "找不到时钟应用，闹钟没设上：${e.message}")
        }
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val label = intent.getStringExtra("label") ?: "闹钟"
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel("ap2_alarm", "AP2 闹钟", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val open = PendingIntent.getActivity(
            ctx, 1,
            Intent(ctx, Class.forName("com.xlm.aperiolite.ui.MainActivity"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(ctx, "ap2_alarm")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("AP2 闹钟")
            .setContentText(label)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .setAutoCancel(true)
            .build()
        try { nm.notify((System.currentTimeMillis() % 100000).toInt(), n) } catch (_: Exception) { }
    }
}

private val http = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .build()

private fun getJson(url: String): JSONObject {
    http.newCall(Request.Builder().url(url).build()).execute().use { r ->
        if (!r.isSuccessful) throw IllegalStateException("接口返回 " + r.code)
        return JSONObject(r.body?.string() ?: throw IllegalStateException("接口没返回内容"))
    }
}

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
        if (CONCEPT_WORDS.any { it in t }) return false
        return listOf(
            "天气怎么样", "天气如何", "查天气", "今天天气", "明天天气", "后天天气",
            "现在天气", "天气怎样", "会下雨吗", "下雨吗", "多少度"
        ).any { it in t }
    }

    private fun cityOf(t: String): String {
        var s = t
        listOf(
            "今天", "明天", "后天", "现在", "查一下", "查询", "查", "天气怎么样", "天气如何",
            "天气怎样", "天气", "会下雨吗", "下雨吗", "多少度", "请", "帮我", "看看", "的", "了",
            "？", "?", "。", "，", ","
        ).forEach { s = s.replace(it, "") }
        s = s.trim()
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
            val placeName = place.optString("name", city)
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
            val sb = StringBuilder()
            sb.append("$placeName$dayName：${wmoText(dCode)}，${tMin.toInt()}~${tMax.toInt()}℃")
            if (rain >= 0) sb.append("，下雨概率 $rain%")
            if (dayIdx == 0) {
                val cur = fc.getJSONObject("current")
                sb.append(
                    "。现在 ${wmoText(cur.getInt("weather_code"))} ${cur.getDouble("temperature_2m").toInt()}℃" +
                        "，体感 ${cur.getDouble("apparent_temperature").toInt()}℃" +
                        "，湿度 ${cur.getInt("relative_humidity_2m")}%"
                )
            }
            ToolResult(true, sb.toString())
        } catch (e: Exception) {
            ToolResult(false, "查天气失败（网络或接口问题）：${e.message}")
        }
    }
}

/**
 * 口腔录入：写入应用私有目录收件箱（追加 JSONL，org.json 正确转义，不覆盖旧记录）。
 * 与口腔登记的交接方式待用户确认，确认前不假装已录入登记。
 */
class OralTool : Tool {
    override val name = "口腔录入"
    override val nameEn = "oral_record"
    override val description = "把一句话口腔就诊记录写入收件箱"
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"记录原文"}},"required":["text"]}"""

    override fun match(t: String): Boolean {
        val s = t.trim()
        return s.startsWith("口腔录入") || s.startsWith("录入口腔") || s.startsWith("口腔登记") ||
            ("口腔" in s && "录入" in s)
    }

    private fun content(t: String) = t.trim()
        .removePrefix("口腔录入").removePrefix("录入口腔").removePrefix("口腔登记").trim()

    override fun describe(t: String) =
        "写入腔收件箱（私有目录，等待与口腔登记交接确认）：${content(t)}"

    override fun run(ctx: Context, t: String): ToolResult {
        val text = content(t)
        if (text.isEmpty()) return ToolResult(false, "没听清录入内容，请把姓名、牙位、项目说全")
        return try {
            val file = File(ctx.filesDir, "oral-inbox.jsonl")
            val line = JSONObject()
                .put("id", System.currentTimeMillis())
                .put(
                    "time",
                    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                        .format(Calendar.getInstance().time)
                )
                .put("text", text)
                .put("source", "AP2")
                .toString()
            file.appendText(line + "\n", Charsets.UTF_8)
            val count = file.readLines(Charsets.UTF_8).count { it.isNotBlank() }
            ToolResult(true, "已写入腔收件箱（共 $count 条待交接），与口腔登记的交接方式确认后自动导入")
        } catch (e: Exception) {
            ToolResult(false, "写入收件箱失败：${e.message}")
        }
    }
}

interface AccountTool : Tool

fun defaultTools(defaultCity: () -> String = { "" }): List<Tool> =
    listOf(OpenAppTool(), AlarmTool(), WeatherTool(defaultCity), OralTool())

/** 工具执行统一套 try/catch：任何工具抛异常都变成明说的失败，不闪退。 */
fun runToolSafely(tool: Tool, ctx: Context, text: String): ToolResult =
    try {
        tool.run(ctx, text)
    } catch (e: Exception) {
        ToolResult(false, "「${tool.name}」执行失败：${e.message ?: e.javaClass.simpleName}")
    }
