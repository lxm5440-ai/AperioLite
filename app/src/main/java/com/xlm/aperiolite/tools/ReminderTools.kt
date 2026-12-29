package com.xlm.aperiolite.tools

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.ChannelPolicy
import com.xlm.aperiolite.core.ServiceGuard
import com.xlm.aperiolite.core.onceFinisher
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.RestoreGate
import com.xlm.aperiolite.data.Store
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

// 从 Tools.kt 拆出（2026-12-24 攒批）：提醒/闹钟解析、提醒工具、
// 到点与开机恢复广播，包名与签名不变。
// 常量正则只编译一次：提醒时间、季度分钟与日期匹配共用缓存表达式。
private val cachedRegexTools7 by lazy { Regex("""(\d{1,2}|[零一二两三四五六七八九十]{1,3})\s*[:：点时]\s*(半|一刻|三刻|\d{1,2}|[零一二两三四五六七八九十]{1,3})?\s*分?""") }
private val reminderDateRegex by lazy { Regex("""(?:(\d{4})年)?(\d{1,2})月(\d{1,2})日""") }
private val reminderWeekdayRegex by lazy { Regex("""(?:(下)(?:周|星期|礼拜)|(?:周|星期|礼拜))([一二三四五六日天])""") }
private val cachedRegexTools8 by lazy { Regex(
        "([0-9]{1,4}|[零一二两三四五六七八九十百]{1,4})\\s*" +
            "(分钟|分|小时|钟头|天)后") }
private val cachedRegexTools9 by lazy { Regex("每(?:周|星期|礼拜)([日天一二三四五六])") }
private val cachedRegexTools10 by lazy { Regex("每(?:周|星期|礼拜)[日天一二三四五六]") }
private val cachedRegexTools11 by lazy { Regex(
        "(半个?小时|一刻钟|[0-9零一二两三四五六七八九十百]+\\s*" +
            "(?:分钟|分|小时|钟头|天))后") }
private val cachedRegexTools12 by lazy { Regex(
        "[0-9零一二三四五六七八九十百两]+\\s*(?:点|时)(?:\\s*(?:一刻|三刻|[0-9零一二三四五六七八九十]+\\s*分?|半))?") }
private val cachedRegexTools13 by lazy { Regex("[0-9]{1,2}[:：][0-9]{2}") }
private val cachedRegexTools14 by lazy { Regex("[\\s，。、；：:！!？?「」\"']+") }

data class AlarmSpec(val hour: Int, val minute: Int, val dayOffset: Int)

private const val STRUCTURED_REMINDER_PREFIX = "__AP2_REMINDER_JSON__:"

private fun structuredReminderArgs(text: String): JSONObject? {
    if (!text.startsWith(STRUCTURED_REMINDER_PREFIX)) return null
    return runCatching {
        JSONObject(text.removePrefix(STRUCTURED_REMINDER_PREFIX))
    }.getOrNull()
}

private fun structuredReminderTarget(args: JSONObject): Calendar? {
    val hour = args.optInt("hour", -1)
    val minute = args.optInt("minute", -1)
    val offset = args.optInt("day_offset", -1)
    if (hour !in 0..23 || minute !in 0..59 || offset !in 0..366)
        return null
    return Calendar.getInstance().apply {
        add(Calendar.DAY_OF_YEAR, offset)
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        if (offset == 0 && timeInMillis <= System.currentTimeMillis())
            add(Calendar.DAY_OF_YEAR, 1)
    }
}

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

/** 解析自然语言时间；无法识别的明确日期不降级成今天。 */
fun parseAlarm(t: String): AlarmSpec? {
    val m = cachedRegexTools7.find(t) ?: return null
    // 只读取第一个时间表达式之前的日期/时段语境，后面的事项备注
    // （例如「准备晚上的会」「买明天的票」）不能反向改写时间。
    val timeContext = t.substring(0, m.range.last + 1)
    var hour = cnNum(m.groupValues[1]) ?: return null
    val minute = when (m.groupValues[2]) {
        "" -> 0
        "半" -> 30
        "一刻" -> 15
        "三刻" -> 45
        else -> cnNum(m.groupValues[2]) ?: return null
    }
    if (hour !in 0..23 || minute !in 0..59) return null

    var dayOffset = when {
        "大后天" in timeContext -> 3
        "后天" in timeContext -> 2
        "明天" in timeContext || "明早" in timeContext || "明晚" in timeContext -> 1
        else -> 0
    }

    val weekday = reminderWeekdayRegex.find(timeContext)
    if (weekday != null) {
        val targetDow = when (weekday.groupValues[2]) {
            "日", "天" -> Calendar.SUNDAY
            "一" -> Calendar.MONDAY
            "二" -> Calendar.TUESDAY
            "三" -> Calendar.WEDNESDAY
            "四" -> Calendar.THURSDAY
            "五" -> Calendar.FRIDAY
            else -> Calendar.SATURDAY
        }
        val today = Calendar.getInstance()
        val currentWeekday = (today.get(Calendar.DAY_OF_WEEK) + 5) % 7
        val targetWeekday = (targetDow + 5) % 7
        val delta = (targetWeekday - currentWeekday + 7) % 7
        val nextWeek = weekday.groupValues[1] == "下"
        val alreadyPassedToday = delta == 0 &&
            (hour < today.get(Calendar.HOUR_OF_DAY) ||
                (hour == today.get(Calendar.HOUR_OF_DAY) &&
                    minute <= today.get(Calendar.MINUTE)))
        // 「下周」是下一周的星期几：周二说下周一是 6 天后，
        // 不是把本周剩余天数再加 7。
        val nextWeekOffset = (7 - currentWeekday) + targetWeekday
        dayOffset = if (nextWeek) nextWeekOffset
            else if (alreadyPassedToday) 7 else delta
    }

    val date = reminderDateRegex.find(timeContext)
    if (date != null) {
        val year = date.groupValues[1].toIntOrNull()
        val month = date.groupValues[2].toIntOrNull() ?: return null
        val day = date.groupValues[3].toIntOrNull() ?: return null
        val today = Calendar.getInstance()
        val target = (today.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (year != null) set(Calendar.YEAR, year)
            set(Calendar.MONTH, month - 1); set(Calendar.DAY_OF_MONTH, day)
        }
        if (runCatching { target.timeInMillis }.isFailure ||
            target.get(Calendar.MONTH) != month - 1 ||
            target.get(Calendar.DAY_OF_MONTH) != day) return null
        val base = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        if (year == null) {
            target.set(Calendar.HOUR_OF_DAY, hour)
            target.set(Calendar.MINUTE, minute)
            if (target.timeInMillis <= System.currentTimeMillis())
                target.add(Calendar.YEAR, 1)
        }
        target.set(Calendar.HOUR_OF_DAY, 0)
        target.set(Calendar.MINUTE, 0)
        target.set(Calendar.SECOND, 0)
        target.set(Calendar.MILLISECOND, 0)
        dayOffset = ((target.timeInMillis - base.timeInMillis) /
            TimeUnit.DAYS.toMillis(1)).toInt()
        if (dayOffset < 0) return null
    } else if (Regex("""(?:下周|下星期|下礼拜|\d{1,2}月|\d{4}年|\d{1,2}[/-]\d{1,2}|\d{4}[/-]\d{1,2}[/-]\d{1,2})""")
            .containsMatchIn(timeContext) && weekday == null) {
        // 日期表达存在但未能按支持格式解析，不能静默当今天。
        return null
    }

    val night = listOf("晚上", "今晚", "明晚", "夜里", "夜间").any { it in timeContext }
    when {
        night && hour in 1..5 -> {
            if (date == null && weekday == null) {
                when {
                    "大后天" in timeContext || "后天" in timeContext ||
                        "明天" in timeContext || "明晚" in timeContext -> dayOffset += 1
                    dayOffset == 0 -> dayOffset = 1
                }
            }
        }
        night && hour == 12 -> {
            hour = 0
            if (dayOffset == 0) dayOffset = 1 else dayOffset += 1
        }
        night && hour < 12 -> hour += 12
        listOf("下午", "傍晚").any { it in timeContext } -> if (hour < 12) hour += 12
        "中午" in timeContext -> if (hour in 1..10) hour += 12
        listOf("凌晨", "早上", "上午", "清晨", "明早", "今早", "明晨").any { it in timeContext } ->
            if (hour == 12) hour = 0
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

/** 是不是提醒：说了「提醒我/叫我」且没说「闹钟」。闹钟功能已去掉，不设闹钟。 */
fun isInternalReminder(t: String): Boolean =
    "闹钟" !in t &&
        listOf("提醒我", "叫我", "喊我", "叫醒我").any { it in t }

/**
 * 相对提醒：「10分钟后提醒我喝水」「半小时后叫我」「两小时后提醒我」。
 * 返回多少分钟后；认不出/超范围（1 分钟~7 天）返回 null。
 * 「10分钟后开会」没说提醒我不算（调用方再验提醒词）。
 */
fun parseRelativeReminderMinutes(t: String): Int? {
    val s = t.trim()
    if ("半小时后" in s || "半个小时后" in s) return 30
    if ("一刻钟后" in s) return 15
    val m = cachedRegexTools8.find(s) ?: return null
    val n = cnNum(m.groupValues[1]) ?: m.groupValues[1].toIntOrNull()
        ?: return null
    val minutes = when (m.groupValues[2]) {
        "分钟", "分" -> n
        "小时", "钟头" -> n * 60
        else -> n * 24 * 60
    }
    return minutes.takeIf { it in 1..7 * 24 * 60 }
}

/** 重复规律识别：提醒只设一次，识别到重复时明说。null = 没说重复。 */
fun alarmRepeatDays(t: String): List<Int>? {
    if (listOf("每天", "每日", "天天").any { it in t }) return listOf(
        Calendar.SUNDAY, Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
        Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY
    )
    if ("工作日" in t) return listOf(
        Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
        Calendar.THURSDAY, Calendar.FRIDAY
    )
    if ("周末" in t) return listOf(Calendar.SATURDAY, Calendar.SUNDAY)
    val m = cachedRegexTools9.find(t)
    if (m != null) return listOf(
        when (m.groupValues[1]) {
            "日", "天" -> Calendar.SUNDAY
            "一" -> Calendar.MONDAY
            "二" -> Calendar.TUESDAY
            "三" -> Calendar.WEDNESDAY
            "四" -> Calendar.THURSDAY
            "五" -> Calendar.FRIDAY
            else -> Calendar.SATURDAY
        }
    )
    if (listOf("每周", "每星期", "每礼拜").any { it in t }) return emptyList()
    return null
}

/** 提醒工具：AP2 内部精确定时 + 通知。闹钟功能已去掉，不设闹钟。 */
class ReminderTool : Tool {
    override val name = "提醒"
    override val nameEn = "set_reminder"
    override val risk = Risk.CONFIRM
    override val description =
        "设置 AP2 内部提醒，hour 为 24 小时制，day_offset 0 今天、1 明天、2 后天，" +
            "3 大后天，支持下周星期与明确月日（最多 366 天）；" +
            "只设一次，带重复规律也只设这一次并明说，不能设置闹钟"
    override val paramsSchema =
        """{"type":"object","properties":{"hour":{"type":"integer","description":"24小时制0到23"},"minute":{"type":"integer","description":"0到59"},"day_offset":{"type":"integer","description":"必填：0今天、1明天、2后天、3大后天；下周/具体日期换算为距今天数，最多366"},"repeat":{"type":"string","enum":["none","daily","weekdays","weekend"]},"label":{"type":"string","description":"提醒事项，仅备注，不参与时间解析"}},"required":["hour","minute","day_offset"]}"""

    override fun match(t: String): Boolean {
        val s = t.trim()
        // 新建日程让给日程插件,不抢成内部提醒
        if (s.startsWith("新建日程") || s.startsWith("加日程")) return false
        if (s in listOf("查看提醒", "我的提醒", "有哪些提醒", "提醒列表",
                "取消提醒", "删除提醒", "取消全部提醒")) return true
        if (s.length > 40) return false
        if (parseAlarm(s) == null &&
            parseRelativeReminderMinutes(s) == null) return false
        if ("闹钟" in s) return false
        if (listOf(
                "取消", "删除", "关掉", "关闭", "停掉", "不要", "别定", "别设",
                "不用", "没响", "不响", "响了", "查看", "有哪些", "为什么",
                "怎么", "如何", "改到", "改成", "修改", "推迟", "提前到",
                "昨天", "昨晚", "刚才", "已经"
            ).any { it in s }) return false
        return listOf("提醒我", "叫我", "喊我", "叫醒我").any { it in s }
    }

    override fun describe(t: String): String {
        structuredReminderArgs(t.trim())?.let { args ->
            val target = structuredReminderTarget(args)
                ?: return "设置提醒：时间参数无效"
            val label = args.optString("label").trim()
            val once = args.optString("repeat").isNotBlank()
            return "设置提醒：${fmtTime(target)}" +
                (if (label.isNotEmpty()) "「$label」" else "") +
                if (once) "（提醒只设这一次，不重复）" else ""
        }
        if (t.trim().startsWith("取消") || t.trim().startsWith("删除"))
            return "取消全部未到提醒"
        if (t.trim() in listOf("查看提醒", "我的提醒", "有哪些提醒", "提醒列表"))
            return "查看提醒"
        parseRelativeReminderMinutes(t)?.let { mins ->
            val target = Calendar.getInstance()
                .apply { add(Calendar.MINUTE, mins) }
            return "设置提醒：${fmtTime(target)}（$mins 分钟后）"
        }
        val spec = parseAlarm(t) ?: return "设置提醒：$t（时间没听清）"
        val once = if (alarmRepeatDays(t) != null) "（提醒只设这一次，不重复）" else ""
        return "设置提醒：${fmtTime(alarmTarget(spec))}$once"
    }

    override fun run(ctx: Context, t: String): ToolResult {
        val s = t.trim()
        // 模型结构化时间直达 AlarmManager；label 只作为备注，不参与时间解析。
        structuredReminderArgs(s)?.let { args ->
            val target = structuredReminderTarget(args)
                ?: return ToolResult(false, "没设提醒：模型提供的时间参数无效")
            val label = args.optString("label").trim().take(60)
            val repeat = args.optString("repeat").trim()
            val note = (if (repeat.isNotEmpty()) repeat else "") +
                "提醒我" + label
            return runInternalReminderAt(ctx, note, target,
                matterOverride = label, repeatWarning = repeat.isNotEmpty())
        }
        // 说「闹钟」不触发：脚本宿主直调也拦，不只靠 match
        if ("闹钟" in s) return ToolResult(false,
            "闹钟功能已去掉，未设置；要提醒就告诉我几点提醒什么")
        if (s in listOf("查看提醒", "我的提醒", "有哪些提醒", "提醒列表")) {
            // 查看前先恢复排期+处理错过：关机/覆盖安装期间过期的
            // 在这里补发错过通知，不静默消失
            runCatching { ReminderStore.rescheduleAll(ctx) }.onFailure { AppLog.swallowed("Tools", it) }
            val list = ReminderStore.entries(ctx)
            return if (list.isEmpty()) ToolResult(true, "没有未到的提醒")
            else ToolResult(true, "未到提醒 " + list.size + " 个：\n" +
                list.joinToString("\n") {
                    fmtTime(Calendar.getInstance()
                        .apply { timeInMillis = it.at }) +
                        " " + it.label })
        }
        if (s.startsWith("取消") || s.startsWith("删除")) {
            val (n, failed) = ReminderStore.cancelAll(ctx)
            return when {
                failed > 0 -> ToolResult(false,
                    "取消了 $n 个，$failed 个没取消成" +
                        "（系统里找不到对应提醒或提醒服务不可用），" +
                        "没取消的还留在清单里")
                n == 0 -> ToolResult(true, "没有可取消的提醒")
                else -> ToolResult(true, "已取消 $n 个提醒")
            }
        }
        parseRelativeReminderMinutes(t)?.let { mins ->
            if (!isInternalReminder(t)) return ToolResult(false,
                "没设提醒：知道是 " + mins + " 分钟后，还没说提醒什么，告诉我就行")
            val target = Calendar.getInstance()
                .apply { add(Calendar.MINUTE, mins) }
            return runInternalReminderAt(ctx, t, target)
        }
        val spec = parseAlarm(t) ?: return ToolResult(false, "没设提醒：没听清时间，告诉我几点几分就行")
        return runInternalReminder(ctx, t, spec)
    }

    /**
     * 提醒真通路：AP2 内部精确定时，到点发通知。
     * 没授权精确提醒就明说没设上。
     */
    private fun runInternalReminder(ctx: Context, t: String, spec: AlarmSpec): ToolResult =
        runInternalReminderAt(ctx, t, alarmTarget(spec))

    private fun runInternalReminderAt(ctx: Context, t: String,
                                      target: Calendar,
                                      matterOverride: String? = null,
                                      repeatWarning: Boolean? = null): ToolResult {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return ToolResult(false, "系统提醒服务不可用，提醒没设上")
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms())
            return ToolResult(
                false,
                "准时提醒权限没开，提醒没设上。请在系统设置→应用→Aperio→" +
                    "闹钟和提醒里打开"
            )
        // 标题文案存下来：开机/覆盖安装后靠它恢复排期和发错过通知，
        // 不能只存时间、恢复时编一句通用文案。事项从原话剥掉时间词，
        // 剥不出来就用「几点提醒」兜底。
        val title = "Aperio 提醒"
        val matter = matterOverride?.trim()?.take(40)
            ?: reminderMatter(t)
        val label = if (matter.isNotEmpty()) matter
            else fmtTime(target) + " 提醒"
        return try {
            // 唯一请求码：以前用时间派生，同一毫秒设两条会互相
            // 覆盖 PendingIntent，先设的那条悄悄没了还报已设置
            val code = ReminderStore.uniqueCode(ctx)
            val fire = PendingIntent.getBroadcast(
                ctx, code,
                Intent(ctx, AlarmReceiver::class.java)
                    .putExtra("title", title)
                    .putExtra("at", target.timeInMillis)
                    .putExtra("code", code)
                    .putExtra("label", label),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, target.timeInMillis, fire
            )
            if (!ReminderStore.add(ctx, target.timeInMillis, title, label, code)) {
                // 存不进清单就撤销刚排的闹钟，不留一条查不到、
                // 取消不掉的提醒还报已设置
                runCatching { am.cancel(fire); fire.cancel() }.onFailure { AppLog.swallowed("Tools", it) }
                return ToolResult(false, "提醒没设上：保存失败，已撤销")
            }
            // 通知权限没给时到点可能一声不响，设置成功也要明说这个风险
            val notifyWarn = if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) "。但通知权限还没给，到点可能不弹，请在系统设置→应用→Aperio→通知里打开"
            else ""
            val onceWarn = if (repeatWarning ?: (alarmRepeatDays(t) != null))
                "。提醒只设这一次，不重复" else ""
            ToolResult(true, "提醒已设置：${fmtTime(target)}" +
                (if (matter.isNotEmpty()) "「" + matter + "」" else "") +
                "，到点 Aperio 会提醒$onceWarn$notifyWarn")
        } catch (_: Exception) {
            ToolResult(false, "设置提醒失败，提醒没设上，请检查系统设置里 Aperio 的「闹钟和提醒」权限")
        }
    }
}

/** 从原话剥掉时间/提醒词，剩下的是事项；剥不出来返回空。 */
internal fun reminderMatter(t: String): String {
    var s = t.trim()
    listOf("每天", "每日", "天天", "工作日", "周末", "今天", "明天",
        "后天", "大后天", "今晚", "明早", "早上", "上午", "中午", "下午",
        "晚上", "凌晨", "提醒我", "叫我", "喊我", "叫醒我", "提醒",
        "记得", "别忘了", "不要忘了").forEach { s = s.replace(it, " ") }
    s = s.replace(cachedRegexTools10, " ")
    s = s.replace(reminderWeekdayRegex, " ")
    s = s.replace(reminderDateRegex, " ")
    s = s.replace(cachedRegexTools11, " ")
    s = s.replace(cachedRegexTools12,
        " ")
    s = s.replace(cachedRegexTools13, " ")
    return s.replace(cachedRegexTools14, " ")
        .trim().take(40)
}

/** 提醒到点接收器（类名沿用旧名，已排定的旧提醒不用迁移）。 */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        // 系统回调入口兜底：删记录/发通知任一步抛错不崩进程
        ServiceGuard.guardUnit("AlarmReceiver") {
            onReceiveInner(ctx, intent)
        }
    }

    private fun onReceiveInner(ctx: Context, intent: Intent) {
        // 按 at+code 只删自己这条，同一毫秒的另一条不误删
        ReminderStore.remove(ctx, intent.getLongExtra("at", 0L),
            intent.getIntExtra("code", 0))
        val title = (intent.getStringExtra("title") ?: "Aperio 提醒").take(30)
        val label = (intent.getStringExtra("label") ?: "提醒").take(60)
        postReminderNotification(ctx, title, label, fullScreen = true,
            idSeed = intent.getLongExtra("at", 0L) +
                intent.getIntExtra("code", 0))
    }
}

/**
 * 提醒通知统一出口：到点全屏、错过普通高优先，文案都用存下来的。
 * 设置里关了「提醒弹窗」：只发普通通知——不全屏、不横幅弹窗
 * （走普通重要级通道），但仍响铃震动，提醒不一声不响。
 * 开关到点时现读，改完不用重设已有提醒。
 */
internal fun postReminderNotification(
    ctx: Context, title: String, label: String,
    fullScreen: Boolean, idSeed: Long = 0L
): Boolean {
    val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
        as? NotificationManager ?: return false
    val popup = runCatching { Store(ctx).reminderPopup }
        .getOrDefault(true)
    val channelId = if (popup) "ap2_alarm_v2" else "ap2_reminder_quiet"
    if (Build.VERSION.SDK_INT >= 26) {
        // 新通道编号：旧通道若已被建成无声，改不了设置，只能换新通道
        // 明确给铃声+震动，不能指望默认通知声叫醒人。
        // 通道重要级建好改不了：弹窗/不弹窗必须是两个通道，
        // HIGH 会横幅弹窗，DEFAULT 只进通知栏不打扰当前界面
        val channel = NotificationChannel(
            channelId, "Aperio 提醒",
            if (popup) NotificationManager.IMPORTANCE_HIGH
            else NotificationManager.IMPORTANCE_DEFAULT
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
                    .setContentType(
                        android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 500, 300, 500)
        }
        try { nm.createNotificationChannel(channel) } catch (e: Exception) { AppLog.swallowed("Tools", e) }
    }
    val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP)
        ?: Intent(Intent.ACTION_MAIN).setPackage(ctx.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val open = PendingIntent.getActivity(
        ctx, 1, launch,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
    fun build(fs: Boolean) = NotificationCompat.Builder(ctx, channelId)
        .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
        .setContentTitle(title.take(30))
        .setContentText(label.take(120))
        .setStyle(NotificationCompat.BigTextStyle()
            .bigText(label.take(200)))
        .setPriority(if (popup) NotificationCompat.PRIORITY_HIGH
            else NotificationCompat.PRIORITY_DEFAULT)
        .setCategory(NotificationCompat.CATEGORY_ALARM)
        .setDefaults(NotificationCompat.DEFAULT_SOUND or
            NotificationCompat.DEFAULT_VIBRATE)
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .setContentIntent(open)
        .apply { if (fs) setFullScreenIntent(open, true) }
        .setAutoCancel(true)
        .build()
    val id = if (idSeed > 0L) (idSeed % 100000).toInt() + 700000
        else (System.currentTimeMillis() % 100000).toInt()
    // 关了弹窗绝不全屏；新系统没给全屏权限时退回普通通知，
    // 提醒不能一声不响
    if (!nm.areNotificationsEnabled()) return false
    return try { nm.notify(id, build(fullScreen && popup)); true }
    catch (_: Exception) {
        try { nm.notify(id, build(false)); true }
        catch (_: Exception) { false }
    }
}

/** 一条普通提醒：时间 + 标题文案一起存，恢复排期/错过通知都靠它。 */
data class ReminderEntry(
    val at: Long, val code: Int, val title: String, val label: String
)

/**
 * 未到提醒清单：本机保存，查看/取消都以它为准。
 * 过期的不在读取时静默清掉——留给 [rescheduleAll] 发错过通知；
 * 旧数据只有 at/code 没文案的，读时补通用文案兼容。
 */
object ReminderStore {
    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("lite", Context.MODE_PRIVATE)

    private fun rawEntries(ctx: Context): List<ReminderEntry> {
        val arr = runCatching {
            JSONArray(prefs(ctx).getString("reminders", "[]"))
        }.getOrDefault(JSONArray())
        val out = mutableListOf<ReminderEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val at = o.optLong("at")
            if (at <= 0L) continue
            val title = (o.opt("title") as? String)?.take(30)
                ?.ifBlank { null } ?: "Aperio 提醒"
            val label = (o.opt("label") as? String)?.take(60)
                ?.ifBlank { null } ?: (fmtTime(
                    Calendar.getInstance().apply { timeInMillis = at }) +
                    " 提醒")
            out += ReminderEntry(at,
                o.optInt("code", (at % Int.MAX_VALUE).toInt()),
                title, label)
        }
        // 按唯一请求码去重：同一毫秒两条提醒都保留，
        // 以前按 at 去重只留一条，另一条却也报了已设置
        return out.distinctBy { it.code }.sortedBy { it.at }
    }

    /** 同步落盘并验结果：apply 是异步的，存没存上以前没人知道。 */
    private fun save(ctx: Context, list: List<ReminderEntry>): Boolean {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("at", it.at).put("code", it.code)
                .put("title", it.title).put("label", it.label))
        }
        return runCatching {
            prefs(ctx).edit().putString("reminders", arr.toString()).commit()
        }.getOrDefault(false)
    }

    /** 生成不与现有提醒撞的唯一请求码。 */
    fun uniqueCode(ctx: Context): Int {
        val used = rawEntries(ctx).map { it.code }.toSet()
        var code = ((System.nanoTime() ushr 1) % Int.MAX_VALUE).toInt()
        while (code <= 0 || code in used) code =
            (code + 1).let { if (it <= 0) 1 else it }
        return code
    }

    /** 未到的提醒（带文案）。过期条目保留，等 rescheduleAll 处理。 */
    fun entries(ctx: Context): List<ReminderEntry> {
        val now = System.currentTimeMillis()
        return rawEntries(ctx).filter { it.at > now }
    }

    /** 兼容旧调用：(时间, 请求码) 列表。 */
    fun list(ctx: Context): List<Pair<Long, Int>> =
        entries(ctx).map { it.at to it.code }

    /**
     * 存一条提醒，返回是否真存上（落盘+回读验到）。
     * [code] 不传时沿用旧的时间派生码（计时器旧调用兼容）；
     * 提醒工具传 uniqueCode，同一毫秒多条互不覆盖。
     */
    fun add(ctx: Context, at: Long, title: String = "Aperio 提醒",
            label: String = "", code: Int? = null): Boolean {
        val realCode = code ?: (at % Int.MAX_VALUE).toInt()
        val safeLabel = label.trim().take(60).ifEmpty {
            fmtTime(Calendar.getInstance().apply { timeInMillis = at }) +
                " 提醒"
        }
        val entry = ReminderEntry(at, realCode, title.trim().take(30)
            .ifEmpty { "Aperio 提醒" }, safeLabel)
        if (!save(ctx, rawEntries(ctx).filter { it.code != realCode } +
                entry)) return false
        return rawEntries(ctx).any { it.code == realCode && it.at == at }
    }

    fun remove(ctx: Context, at: Long, code: Int = 0): Boolean {
        if (at <= 0) return false
        return save(ctx, rawEntries(ctx).filter {
            !(it.at == at && (code == 0 || it.code == code))
        })
    }

    /**
     * 取消全部，返回 (真取消数, 没取消成数)。
     * 系统提醒服务不可用、或系统里找不到对应 PendingIntent
     * 的条目不许清表假报取消——留在清单里明说没取消成。
     */
    fun cancelAll(ctx: Context): Pair<Int, Int> {
        val future = entries(ctx)
        val am = ctx.getSystemService(Context.ALARM_SERVICE)
            as? AlarmManager ?: return 0 to future.size
        var cancelled = 0
        val remaining = mutableListOf<ReminderEntry>()
        future.forEach { e ->
            val pi = PendingIntent.getBroadcast(ctx, e.code,
                Intent(ctx, AlarmReceiver::class.java),
                PendingIntent.FLAG_NO_CREATE or
                    PendingIntent.FLAG_IMMUTABLE)
            if (pi == null) remaining += e
            else {
                val ok = runCatching {
                    am.cancel(pi); pi.cancel(); true
                }.getOrDefault(false)
                if (ok) cancelled++ else remaining += e
            }
        }
        // 真取消的连过期未处理的一起清（用户说了不要，不补发
        // 错过）；没取消成的保留。落盘失败也算没取消成：
        // 表还在，恢复排期会把它们重新排上
        if (!save(ctx, remaining))
            return cancelled to (remaining.size + cancelled)
        return cancelled to remaining.size
    }

    /**
     * 开机/覆盖安装后恢复全部普通提醒：
     * 未到的按存下来的标题文案重新排精确闹钟（精确权限没了退回
     * 普通定时并在返回值里明说可能晚）；已过期的发「错过的提醒」
     * 通知（带原事项和原定时间）再清掉，不静默消失。
     * 返回一句人话汇总，调用方记日志/显示都行。
     */
    fun rescheduleAll(ctx: Context): String {
        val now = System.currentTimeMillis()
        val all = rawEntries(ctx)
        if (all.isEmpty()) return "没有要恢复的提醒"
        val missed = all.filter { it.at <= now }
        val future = all.filter { it.at > now }
        var missedNotified = 0
        missed.forEach { e ->
            if (postReminderNotification(ctx, "错过的提醒",
                    e.label + "（原定 " + fmtTime(Calendar.getInstance()
                        .apply { timeInMillis = e.at }) +
                        "，关机或更新期间错过了）",
                    fullScreen = false, idSeed = e.at + e.code))
                missedNotified++
        }
        val am = ctx.getSystemService(Context.ALARM_SERVICE)
            as? AlarmManager
        var exact = 0
        var inexact = 0
        var failed = 0
        if (am != null) {
            val canExact = Build.VERSION.SDK_INT < 31 ||
                am.canScheduleExactAlarms()
            future.forEach { e ->
                val fire = PendingIntent.getBroadcast(ctx, e.code,
                    Intent(ctx, AlarmReceiver::class.java)
                        .putExtra("title", e.title)
                        .putExtra("at", e.at)
                        .putExtra("code", e.code)
                        .putExtra("label", e.label),
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE)
                try {
                    if (canExact) {
                        am.setExactAndAllowWhileIdle(
                            AlarmManager.RTC_WAKEUP, e.at, fire)
                        exact++
                    } else {
                        am.setAndAllowWhileIdle(
                            AlarmManager.RTC_WAKEUP, e.at, fire)
                        inexact++
                    }
                } catch (_: Exception) {
                    val ok = runCatching {
                        am.setAndAllowWhileIdle(
                            AlarmManager.RTC_WAKEUP, e.at, fire)
                        true
                    }.getOrDefault(false)
                    if (ok) inexact++ else failed++
                }
            }
        }
        val saved = save(ctx, future)
        return buildString {
            append("提醒恢复：重新排了 ").append(exact + inexact)
                .append(" 个")
            if (inexact > 0) append("（其中 ").append(inexact)
                .append(" 个没精确提醒权限，可能晚几分钟）")
            if (failed > 0) append("，").append(failed)
                .append(" 个没排上")
            if (missed.isNotEmpty()) append("，错过 ")
                .append(missed.size).append(" 个，其中 ")
                .append(missedNotified).append(" 个已发通知")
            if (am == null && future.isNotEmpty())
                append("；系统提醒服务不可用，未到的没排上")
            if (!saved) append("；提醒清单保存失败，下次恢复可能重复")
        }
    }
}

/**
 * 开机/覆盖安装后恢复普通提醒（清单里注册，exported=true）：
 * 系统闹钟开机就没了，不恢复提醒就全丢；过期发错过通知。
 */
class ReminderBootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        ServiceGuard.guardUnit("ReminderBootReceiver") {
            onReceiveInner(ctx, intent)
        }
    }

    private fun onReceiveInner(ctx: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON") return
        val app = ctx.applicationContext
        val finisher = goAsync().onceFinisher()
        val launched = AppExecutors.launch("reminder-boot") {
            try {
                ReminderStore.rescheduleAll(app)
            } catch (e: Exception) {
                AppLog.log("提醒", "开机恢复失败：" +
                    e.javaClass.simpleName)
            } finally {
                finisher.finish()
            }
        }
        if (!launched) {
            // 队列满被拒：明说没恢复并立刻放行广播，
            // 不等 8 秒兜底、更不假装已排期
            AppLog.log("提醒", "开机恢复未执行：后台队列满被拒绝")
            finisher.finish()
        }
    }
}
