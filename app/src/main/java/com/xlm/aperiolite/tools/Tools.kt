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
import com.xlm.aperiolite.core.ChannelPolicy
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.Store
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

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
 * 都只影响它自己，不拖闪退、不拖垮整次聊天。
 * 直达路由、模型调用、插件注册返回的都是包装后的工具。
 */
class SafeTool(private val delegate: Tool) : Tool {
    override val name: String
        get() = try { delegate.name.ifBlank { "未知工具" } } catch (_: Throwable) { "未知工具" }
    override val nameEn: String
        get() = try { delegate.nameEn } catch (_: Throwable) { "" }
    override val description: String
        get() = try { delegate.description } catch (_: Throwable) { "" }
    override val paramsSchema: String
        get() = try { delegate.paramsSchema } catch (_: Throwable) { "{}" }
    override val risk: Risk
        get() = try { delegate.risk } catch (_: Throwable) { Risk.CONFIRM }
    override fun available(): Boolean =
        try { delegate.available() } catch (_: Throwable) { false }
    override fun match(text: String): Boolean =
        try { delegate.match(text) } catch (_: Throwable) { false }
    override fun describe(text: String): String =
        try { delegate.describe(text).ifBlank { "执行「$name」" } }
        catch (_: Throwable) { "执行「$name」" }
    override fun run(ctx: Context, text: String): ToolResult =
        try { delegate.run(ctx, text) }
        catch (e: OutOfMemoryError) { throw e }
        catch (_: Throwable) { ToolResult(false, "「$name」执行失败，未完成，稍后再试") }
}

fun Tool.safe(): Tool = if (this is SafeTool) this else SafeTool(this)

/**
 * 执行闸门判定（界面层接线用，用户 2026-12-16 定）：
 * 除支付/购买类要先确认，其他一律直接执行——危险操作
 * （删文件、终端/root/Shizuku 命令、关机重启、代码插件等）
 * 也不再弹确认，语音说完就办，不用手点。
 * 本机没有真正的支付/购买工具；最接近花钱的是生成图片/视频
 * （可能扣额度/费用），只保留这两项确认（语音说「确认」也行）。
 * 禁止级（毁系统命令等）仍直接拒绝，那不是确认、是不做。
 * 执行层 runToolSafely 还会再复查一遍禁止/可用/停止。
 */
enum class GateDecision { RUN_DIRECT, NEED_CONFIRM, REFUSED }

/** 要先确认的只有可能扣费的生成图片/视频（支付购买类）。 */
fun needsPaymentConfirm(tool: Tool): Boolean =
    tool.safe().nameEn in listOf("generate_image", "generate_video")

fun gateDecision(tool: Tool): GateDecision = when {
    tool.safe().risk == Risk.BLOCK -> GateDecision.REFUSED
    needsPaymentConfirm(tool) -> GateDecision.NEED_CONFIRM
    else -> GateDecision.RUN_DIRECT
}


/**
 * 模型工具调用字段清洗。部分接口（AMD/vLLM 等）流式后续片会把
 * function.name / arguments 发成 JSON null，org.json 的 optString
 * 会把它读成字符串 "null"，覆盖掉第一片的真工具名，界面就报
 * 「不认识的工具（null）」。这里统一：缺失/JSON null/字符串 "null"
 * 都当空；arguments 直接给对象时转回 JSON 字符串。
 */
fun JSONObject?.cleanToolString(key: String): String {
    if (this == null || isNull(key)) return ""
    return when (val v = opt(key)) {
        is String -> if (v.trim() == "null") "" else v
        is JSONObject, is JSONArray -> v.toString()
        else -> ""
    }
}

/** 一个 tool_calls 元素 → (工具名, 参数JSON)。兼容 function 包裹和直给 name/arguments 两种形状。 */
fun JSONObject?.toolCallParts(): Pair<String, String> {
    if (this == null) return "" to ""
    val fn = optJSONObject("function") ?: this
    return fn.cleanToolString("name").trim() to fn.cleanToolString("arguments")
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

/** 模型工具调用转回直达文本，走同一道执行闸门。识别不了返回 null。 */
fun toolFromModelCall(tools: List<Tool>, rawNameEn: String, argsJson: String,
                      userText: String = ""): Pair<Tool, String>? {
    val nameEn = rawNameEn.trim().takeUnless { it == "null" }.orEmpty()
    if (nameEn.isEmpty()) return null
    // 说「闹钟」不触发任何东西：模型想转成内部提醒也硬拦，不靠描述软约束
    if (nameEn == "set_reminder" && "闹钟" in userText) return null
    val tool = tools.map { it.safe() }.firstOrNull { it.nameEn == nameEn } ?: return null
    val a = try { JSONObject(argsJson) } catch (_: Exception) { JSONObject() }
    fun clean(s: String, max: Int) =
        s.replace(Regex("[\\r\\n]+"), " ").trim().take(max)
    val text = when (nameEn) {
        "open_app" -> {
            val app = clean(a.cleanToolString("app"), 30)
            if (app.isEmpty()) return null
            "打开$app"
        }
        "set_reminder" -> {
            if (!a.has("hour")) return null
            val hour = a.optInt("hour", -1); val minute = a.optInt("minute", 0)
            val offset = a.optInt("day_offset", 0)
            // 日期偏移超范围不默默当今天，识别不了就明说未执行
            if (hour !in 0..23 || minute !in 0..59 || offset !in 0..2) return null
            // 重复规律识别不了同样不默默当只响一次
            val repeatWord = when (a.cleanToolString("repeat").ifEmpty { "none" }) {
                "none", "" -> ""
                "daily" -> "每天"
                "weekdays" -> "工作日"
                "weekend" -> "周末"
                else -> return null
            }
            val day = when (offset) { 1 -> "明天"; 2 -> "后天"; else -> "" }
            "$repeatWord$day${hour}点${minute}分提醒我"
        }
        // 插件工具走通用形状：优先取 text/query/input 字段，没有就把参数原文交给插件自己解析
        else -> listOf("text", "query", "input")
            .firstNotNullOfOrNull { clean(a.cleanToolString(it), 2000).takeIf { s -> s.isNotEmpty() } }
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
    override val description = "打开用户已在应用接入里授权的应用，未接入不操作"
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
        // 系统入口名让给对应插件工具(相机/相册/日历/设置/下载目录),
        // 不抢去找已接入应用报"还没接入"
        if (s in listOf("相机", "相册", "日历", "下载目录", "文件管理器",
                "设置", "系统设置", "WiFi设置", "wifi设置", "WIFI设置",
                "蓝牙设置", "显示设置", "声音设置", "电池设置")) return ""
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
                "有 ${exact.size} 个应用都叫「$name」，Aperio 分不清，没打开")
            partial.size == 1 -> partial[0]
            partial.size > 1 -> return ToolResult(false,
                "「$name」对上多个应用：" +
                    partial.take(5).joinToString("、") { it.second } +
                    "，说全名再打开，没打开")
            else -> return ToolResult(false, "没找到应用「$name」，确认装了且名字没说错")
        }
        val app = hit.first; val label = hit.second
        // 应用接入：未接入不操作，接入了按授权等级打开/小窗
        val conn = Store(ctx).connectedApp(app.packageName)
            ?: return ToolResult(false,
                "「$label」还没接入，先去设置→应用接入打开它，Aperio 不操作未接入应用")
        if (conn.level == "window" || conn.level == "operate") {
            val (windowed, msg) = ChannelPolicy.openAppWindowed(ctx, app.packageName, label)
            return ToolResult(windowed || msg.contains("已普通打开") ||
                msg.contains("已打开"), msg)
        }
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

/** 接入应用操作：只操作用户授权 operate 的应用，通道择优根→Shizuku→无障碍真滑动/点击/返回。 */
class AppOperateTool : Tool {
    override val name = "操作接入应用"
    override val nameEn = "app_operate"
    override val description =
        "在用户已接入并授权操作的应用里上滑/下滑/左滑/右滑/点中间/返回，如抖音刷下一个"
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"如：在抖音里上滑"}},"required":["text"]}"""

    private fun parse(t: String): Pair<String, String>? {
        val m = Regex("在(.{1,20}?)里(上滑|下滑|左滑|右滑|点中间|返回|刷下一个|刷上一个)")
            .find(t.trim()) ?: return null
        return m.groupValues[1].trim() to m.groupValues[2]
    }

    override fun match(t: String): Boolean =
        t.trim().length <= 40 && CONCEPT_WORDS.none { it in t } && parse(t) != null

    override fun describe(t: String): String {
        val p = parse(t)
        return if (p == null) "操作接入应用" else "在「${p.first}」里${p.second}"
    }

    override fun run(ctx: Context, t: String): ToolResult {
        val (appName, action) = parse(t)
            ?: return ToolResult(false, "没听清在哪个应用里做什么")
        val store = Store(ctx)
        val conn = store.loadConnectedApps().firstOrNull {
            it.label == appName || (appName.length >= 2 && appName in it.label)
        } ?: return ToolResult(false,
            "「$appName」还没接入，先去设置→应用接入打开它，Aperio 不操作未接入应用")
        if (conn.level != "operate") return ToolResult(false,
            "「${conn.label}」只授权了打开/小窗，没授权操作，去应用接入改成可操作")
        // 通道按已授权择优：根 → Shizuku → 无障碍；一条都没有才后台验一次根
        if (ChannelPolicy.bestShellChannel() == null &&
            ApAccessibilityService.instance == null)
            ChannelPolicy.tryRestoreRoot(ctx)
        val shellChannel = ChannelPolicy.bestShellChannel()
        val a11y = ApAccessibilityService.instance
        if (shellChannel == null && a11y == null) return ToolResult(false,
            "操作应用需要一条已授权通道：根、Shizuku、无障碍任一" +
                "去设置→权限开启一条，未执行")
        // 先把应用带到前台（小窗优先），等它起来再操作
        val (opened, openMsg) = ChannelPolicy.openAppWindowed(ctx, conn.pkg, conn.label)
        if (!opened && !openMsg.contains("已普通打开") && !openMsg.contains("已打开"))
            return ToolResult(false, "「${conn.label}」没打开，未操作：$openMsg")
        Thread.sleep(900)
        if (Stop.stopped) return ToolResult(false, "已停止，未操作")
        val dm = ctx.resources.displayMetrics
        val cx = dm.widthPixels / 2; val cy = dm.heightPixels / 2
        val dx = (dm.widthPixels * 0.32f).toInt(); val dy = (dm.heightPixels * 0.30f).toInt()
        val cmd = when (action) {
            "上滑", "刷下一个" -> "input swipe $cx ${cy + dy} $cx ${cy - dy} 260"
            "下滑", "刷上一个" -> "input swipe $cx ${cy - dy} $cx ${cy + dy} 260"
            "左滑" -> "input swipe ${cx + dx} $cy ${cx - dx} $cy 260"
            "右滑" -> "input swipe ${cx - dx} $cy ${cx + dx} $cy 260"
            "点中间" -> "input tap $cx $cy"
            else -> "input keyevent 4"
        }
        if (shellChannel != null) {
            val (ok, out) = ChannelPolicy.runShell(cmd)
            return if (ok) ToolResult(true, "已在「${conn.label}」里$action")
            else ToolResult(false, "在「${conn.label}」里${action}失败：$out")
        }
        val ok = when (action) {
            "上滑", "刷下一个" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，未操作")).swipe(cx.toFloat(), (cy + dy).toFloat(),
                cx.toFloat(), (cy - dy).toFloat())
            "下滑", "刷上一个" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，未操作")).swipe(cx.toFloat(), (cy - dy).toFloat(),
                cx.toFloat(), (cy + dy).toFloat())
            "左滑" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，未操作")).swipe((cx + dx).toFloat(), cy.toFloat(),
                (cx - dx).toFloat(), cy.toFloat())
            "右滑" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，未操作")).swipe((cx - dx).toFloat(), cy.toFloat(),
                (cx + dx).toFloat(), cy.toFloat())
            "点中间" -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，未操作")).tap(cx.toFloat(), cy.toFloat())
            else -> (ApAccessibilityService.instance ?: return ToolResult(false, "无障碍已断开，未操作")).global(
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        }
        return if (ok) ToolResult(true, "已在「${conn.label}」里$action")
        else ToolResult(false, "在「${conn.label}」里${action}失败，无障碍没执行成功")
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

/** 是不是提醒：说了「提醒我/叫我」且没说「闹钟」。闹钟功能已去掉，不设闹钟。 */
fun isInternalReminder(t: String): Boolean =
    "闹钟" !in t &&
        listOf("提醒我", "叫我", "喊我", "叫醒我").any { it in t }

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
    val m = Regex("每(?:周|星期|礼拜)([日天一二三四五六])").find(t)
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
    override val description =
        "设置 AP2 内部提醒，hour 为 24 小时制，day_offset 0 今天 1 明天 2 后天；" +
            "只设一次，带重复规律也只设这一次并明说，不能设置闹钟"
    override val paramsSchema =
        """{"type":"object","properties":{"hour":{"type":"integer"},"minute":{"type":"integer"},"day_offset":{"type":"integer"},"repeat":{"type":"string","enum":["none","daily","weekdays","weekend"]}},"required":["hour","minute"]}"""

    override fun match(t: String): Boolean {
        val s = t.trim()
        // 新建日程让给日程插件,不抢成内部提醒
        if (s.startsWith("新建日程") || s.startsWith("加日程")) return false
        if (s in listOf("查看提醒", "我的提醒", "有哪些提醒", "提醒列表",
                "取消提醒", "删除提醒", "取消全部提醒")) return true
        if (s.length > 40 || parseAlarm(s) == null) return false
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
        if (t.trim().startsWith("取消") || t.trim().startsWith("删除"))
            return "取消全部未到提醒"
        if (t.trim() in listOf("查看提醒", "我的提醒", "有哪些提醒", "提醒列表"))
            return "查看提醒"
        val spec = parseAlarm(t) ?: return "设置提醒：$t（时间没听清）"
        val once = if (alarmRepeatDays(t) != null) "（提醒只设这一次，不重复）" else ""
        return "设置提醒：${fmtTime(alarmTarget(spec))}$once"
    }

    override fun run(ctx: Context, t: String): ToolResult {
        val s = t.trim()
        // 说「闹钟」不触发：脚本宿主直调也拦，不只靠 match
        if ("闹钟" in s) return ToolResult(false,
            "闹钟功能已去掉，未设置。需要提醒请说「几点提醒我」")
        if (s in listOf("查看提醒", "我的提醒", "有哪些提醒", "提醒列表")) {
            val list = ReminderStore.list(ctx)
            return if (list.isEmpty()) ToolResult(true, "没有未到的提醒")
            else ToolResult(true, "未到提醒 " + list.size + " 个：\n" +
                list.joinToString("\n") { fmtTime(
                    Calendar.getInstance().apply { timeInMillis = it.first }) })
        }
        if (s.startsWith("取消") || s.startsWith("删除")) {
            val n = ReminderStore.cancelAll(ctx)
            return ToolResult(true, if (n == 0) "没有可取消的提醒"
                else "已取消 " + n + " 个提醒")
        }
        val spec = parseAlarm(t) ?: return ToolResult(false, "没听清时间，请说清几点几分")
        return runInternalReminder(ctx, t, spec)
    }

    /**
     * 提醒真通路：AP2 内部精确定时，到点发通知。
     * 没授权精确提醒就明说没设上。
     */
    private fun runInternalReminder(ctx: Context, t: String, spec: AlarmSpec): ToolResult {
        val target = alarmTarget(spec)
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return ToolResult(false, "系统提醒服务不可用，提醒没设上")
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms())
            return ToolResult(
                false,
                "准时提醒权限没开，提醒没设上。请在系统设置→应用→Aperio→" +
                    "闹钟和提醒里打开"
            )
        return try {
            val fire = PendingIntent.getBroadcast(
                ctx, (target.timeInMillis % Int.MAX_VALUE).toInt(),
                Intent(ctx, AlarmReceiver::class.java)
                    .putExtra("title", "Aperio 提醒")
                    .putExtra("at", target.timeInMillis)
                    .putExtra("label", fmtTime(target) + " 提醒"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, target.timeInMillis, fire
            )
            ReminderStore.add(ctx, target.timeInMillis)
            // 通知权限没给时到点可能一声不响，设置成功也要明说这个风险
            val notifyWarn = if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) "。但通知权限还没给，到点可能不弹，请在系统设置→应用→Aperio→通知里打开"
            else ""
            val onceWarn = if (alarmRepeatDays(t) != null)
                "。提醒只设这一次，不重复" else ""
            ToolResult(true, "提醒已设置：${fmtTime(target)}，到点 Aperio 会提醒$onceWarn$notifyWarn")
        } catch (_: Exception) {
            ToolResult(false, "设置提醒失败，提醒没设上，请检查系统设置里 Aperio 的「闹钟和提醒」权限")
        }
    }
}

/** 提醒到点接收器（类名沿用旧名，已排定的旧提醒不用迁移）。 */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        ReminderStore.remove(ctx, intent.getLongExtra("at", 0L))
        val title = (intent.getStringExtra("title") ?: "Aperio 提醒").take(30)
        val label = (intent.getStringExtra("label") ?: "提醒").take(60)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            // 新通道编号：旧通道若已被建成无声，改不了设置，只能换新通道
            // 明确给铃声+震动，不能指望默认通知声叫醒人
            val channel = NotificationChannel(
                "ap2_alarm_v2", "Aperio 提醒", NotificationManager.IMPORTANCE_HIGH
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
            .setContentTitle(title)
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
        // 新系统没给全屏提醒权限时退回普通高优先通知，提醒不能一声不响
        try { nm.notify(id, build(true)) }
        catch (_: Exception) {
            try { nm.notify(id, build(false)) } catch (_: Exception) { }
        }
    }
}

/** 未到提醒清单：本机保存，查看/取消都以它为准，过期自动清。 */
object ReminderStore {
    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("lite", Context.MODE_PRIVATE)
    fun list(ctx: Context): List<Pair<Long, Int>> {
        val now = System.currentTimeMillis()
        val arr = runCatching { JSONArray(prefs(ctx).getString("reminders", "[]")) }
            .getOrDefault(JSONArray())
        val out = mutableListOf<Pair<Long, Int>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val at = o.optLong("at")
            if (at > now) out += at to o.optInt("code")
        }
        save(ctx, out)
        return out.sortedBy { it.first }
    }
    private fun save(ctx: Context, list: List<Pair<Long, Int>>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("at", it.first).put("code", it.second)) }
        prefs(ctx).edit().putString("reminders", arr.toString()).apply()
    }
    fun add(ctx: Context, at: Long) {
        val code = (at % Int.MAX_VALUE).toInt()
        save(ctx, list(ctx).filter { it.first != at } + (at to code))
    }
    fun remove(ctx: Context, at: Long) {
        if (at > 0) save(ctx, list(ctx).filter { it.first != at })
    }
    fun cancelAll(ctx: Context): Int {
        val list = list(ctx)
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        list.forEach { (_, code) ->
            val pi = PendingIntent.getBroadcast(ctx, code,
                Intent(ctx, AlarmReceiver::class.java),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            if (pi != null) { am?.cancel(pi); pi.cancel() }
        }
        save(ctx, emptyList())
        return list.size
    }
}

/**
 * 当前屏幕：通道按需择优，不强制无障碍。
 * 虚拟屏/返回/回桌面：根 → Shizuku → 无障碍；
 * 读文字/按文字点击：无障碍最准，没开时根/Shizuku 读界面树兜底。
 * 一条已授权通道都没有时明说，未执行。
 */
class ScreenTool : Tool {
    override val name = "当前屏幕"
    override val nameEn = "screen"
    override val description =
        "读当前屏幕、点击文字、打开/关闭虚拟屏接管、返回或回桌面" +
            "（通道自动择优：根/Shizuku/无障碍任一已授权即可）"
    override val paramsSchema =
        "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"]}"
    override val risk: Risk get() = Risk.CONFIRM
    private fun clickTarget(t: String): String? =
        Regex("^(?:点击|点一下|点)(.{1,30})$").find(t.trim())
            ?.groupValues?.get(1)?.trim()?.trim('「', '」', '"')
    override fun match(t: String): Boolean {
        val s = t.trim()
        return s in listOf("读当前屏幕", "当前屏幕有什么", "屏幕上有什么",
            "返回上一页", "回桌面", "回到桌面", "打开虚拟屏", "虚拟屏",
            "关闭虚拟屏") || clickTarget(s) != null
    }
    override fun describe(t: String): String {
        val c = clickTarget(t)
        return if (c != null) "点击屏幕上的「$c」" else t.trim()
    }

    /** 没现成通道时后台验一次根（以前授权过静默恢复），其余情况不弹窗。 */
    private fun ensureChannel(ctx: Context) {
        if (ChannelPolicy.bestShellChannel() == null &&
            ApAccessibilityService.instance == null)
            ChannelPolicy.tryRestoreRoot(ctx)
    }

    private fun noChannel(): ToolResult = ToolResult(false,
        "没有已授权通道：根、Shizuku、无障碍任一去设置→权限开启一条，未执行")

    /** 返回/回桌面：根 → Shizuku 注入按键，都没有/失败才无障碍全局动作。 */
    private fun keyAction(ctx: Context, keyCode: Int, a11yAction: Int): Boolean {
        ensureChannel(ctx)
        if (ChannelPolicy.bestShellChannel() != null &&
            ChannelPolicy.runShell("input keyevent $keyCode").first) return true
        return ApAccessibilityService.instance?.global(a11yAction) == true
    }

    /** 根/Shizuku 读界面树兜底：返回 (文字, 是否可点, 中心x, 中心y) 列表。 */
    private fun dumpNodes(ctx: Context): List<Triple<String, Boolean, Pair<Int, Int>>> {
        ensureChannel(ctx)
        val (_, bytes) = ChannelPolicy.runShellBytes(
            "uiautomator dump /data/local/tmp/aperio_ui.xml >/dev/null 2>&1; " +
                "cat /data/local/tmp/aperio_ui.xml", 25) ?: return emptyList()
        val xml = runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
        fun attr(node: String, name: String): String =
            Regex(name + "=\"([^\"]*)\"").find(node)?.groupValues?.get(1)
                ?.replace("&quot;", "\"")?.replace("&lt;", "<")
                ?.replace("&gt;", ">")?.replace("&apos;", "'")
                ?.replace("&amp;", "&")?.trim().orEmpty()
        val boundsRe = Regex("bounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"")
        return Regex("<node\\b[^>]*>").findAll(xml).mapNotNull { m ->
            val node = m.value
            val text = attr(node, "text").ifEmpty { attr(node, "content-desc") }
            if (text.isEmpty()) return@mapNotNull null
            val b = boundsRe.find(node)?.groupValues ?: return@mapNotNull null
            val cx = (b[1].toInt() + b[3].toInt()) / 2
            val cy = (b[2].toInt() + b[4].toInt()) / 2
            Triple(text.take(120), attr(node, "clickable") == "true", cx to cy)
        }.toList()
    }

    override fun run(ctx: Context, t: String): ToolResult {
        val s = t.trim()
        val c = clickTarget(s)
        val svc = ApAccessibilityService.instance
        return when {
            s in listOf("打开虚拟屏", "虚拟屏") -> {
                val (ok, msg) =
                    com.xlm.aperiolite.ui.VirtualScreenService.start(ctx)
                ToolResult(ok, msg)
            }
            s == "关闭虚拟屏" -> {
                com.xlm.aperiolite.ui.VirtualScreenService.stop(ctx)
                ToolResult(true, "虚拟屏已关闭，你接管")
            }
            c != null -> when {
                svc != null -> if (svc.clickText(c)) ToolResult(true, "已点击「$c」")
                    else ToolResult(false, "当前屏幕没找到「$c」，未点击")
                else -> {
                    val hit = dumpNodes(ctx)
                        .filter { c in it.first }
                        .sortedByDescending { it.second }.firstOrNull()
                    when {
                        hit == null && ChannelPolicy.bestShellChannel() == null ->
                            noChannel()
                        hit == null ->
                            ToolResult(false, "当前屏幕没找到「$c」，未点击")
                        ChannelPolicy.runShell(
                            "input tap ${hit.third.first} ${hit.third.second}").first ->
                            ToolResult(true, "已点击「$c」")
                        else -> ToolResult(false, "点击「$c」失败，未执行成功")
                    }
                }
            }
            s == "返回上一页" ->
                if (keyAction(ctx, 4,
                        android.accessibilityservice.AccessibilityService
                            .GLOBAL_ACTION_BACK))
                    ToolResult(true, "已返回上一页")
                else if (ChannelPolicy.bestShellChannel() == null && svc == null)
                    noChannel() else ToolResult(false, "返回失败")
            s in listOf("回桌面", "回到桌面") ->
                if (keyAction(ctx, 3,
                        android.accessibilityservice.AccessibilityService
                            .GLOBAL_ACTION_HOME))
                    ToolResult(true, "已回桌面")
                else if (ChannelPolicy.bestShellChannel() == null && svc == null)
                    noChannel() else ToolResult(false, "回桌面失败")
            else -> {
                val lines = svc?.screenText()
                    ?: dumpNodes(ctx).map { it.first }.distinct().take(80)
                when {
                    lines.isNotEmpty() ->
                        ToolResult(true, "当前屏幕：\n" + lines.joinToString("\n"))
                    ChannelPolicy.bestShellChannel() == null && svc == null ->
                        noChannel()
                    else -> ToolResult(false, "当前屏幕读不到文字")
                }
            }
        }
    }
}

fun defaultTools(): List<Tool> =
    listOf(OpenAppTool(), AppOperateTool(), ReminderTool(), ScreenTool())

/**
 * 工具执行统一入口（最后一道闸，界面漏判也不真执行）：
 * 禁止级拒绝、当前不可用拒绝、已点停止拒绝；执行线程绑定停止令牌，
 * 工具内部可用 Stop.shouldAbort() 自查，用户停止后马上发新任务
 * 也不会让旧工具「复活」。任何异常都变成明说的失败，不闪退。
 */
fun runToolSafely(tool: Tool, ctx: Context, text: String): ToolResult {
    val t = tool.safe()
    if (t.risk == Risk.BLOCK)
        return ToolResult(false, "「${t.name}」属于禁止操作，Aperio 不执行")
    if (!t.available())
        return ToolResult(false, "「${t.name}」当前不可用，未执行")
    if (Stop.stopped)
        return ToolResult(false, "已停止，「${t.name}」未执行")
    Stop.bindCurrent()
    return try {
        t.run(ctx, text)
    } catch (e: OutOfMemoryError) { throw e
    } catch (_: Throwable) {
        if (Stop.shouldAbort()) ToolResult(false, "已停止，「${t.name}」未完成")
        else ToolResult(false, "「${t.name}」执行失败，未完成，稍后再试")
    } finally {
        Stop.unbindCurrent()
    }
}
