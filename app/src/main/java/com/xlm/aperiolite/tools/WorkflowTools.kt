package com.xlm.aperiolite.tools

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AtomicFileStore
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.core.ServiceGuard
import com.xlm.aperiolite.core.onceFinisher
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.Store
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexWorkflowTools1 by lazy { Regex("[；;、\\n]|然后") }
private val cachedRegexWorkflowTools2 by lazy { Regex("^(立即运行|马上运行|运行|启用|开启|停用|禁用|关闭|删除|取消)" +
            "(?:一下)?(?:工作流|自动化)[「『\"']?(.{1,40}?)[」』\"']?$") }
private val cachedRegexWorkflowTools3 by lazy { Regex("^把(?:工作流|自动化)[「『\"']?(.{1,40}?)[」』\"']?" +
            "(启用|开启|停用|禁用|关闭|删除|取消|立即运行|马上运行|运行)$") }
private val cachedRegexWorkflowTools4 by lazy { Regex("^(?:创建|新建|添加|建)(?:一个)?(?:工作流|自动化)(.*)$",
            RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexWorkflowTools5 by lazy { Regex("每(?:周|星期|礼拜)[日天一二三四五六]") }
private val cachedRegexWorkflowTools6 by lazy { Regex("(\\d{1,2}|[零一二两三四五六七八九十]{1,3})\\s*[:：点时]" +
                "\\s*(半|\\d{1,2}|[零一二两三四五六七八九十]{1,3})?\\s*分?") }
private val cachedRegexWorkflowTools7 by lazy { Regex("[「」『』\"'：:，,、]") }
private val cachedRegexWorkflowTools8 by lazy { Regex("\\s+") }
private val cachedRegexWorkflowTools9 by lazy { Regex("^给(?:长任务)?计划[「『\"']?(.{1,60}?)[」』\"']?" +
            "(?:加一步|加步骤|新增一步|添加一步)[：:]?\\s*(.+)$",
            RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexWorkflowTools10 by lazy { Regex("^(?:完成|推进)(?:长任务)?计划(?:步骤)?[「『\"']?(.{0,60}?)" +
            "[」』\"']?\\s*(?:第([0-9零一二两三四五六七八九十]{1,3})步|下一步|一步)?$") }
private val cachedRegexWorkflowTools11 by lazy { Regex("^(?:长任务)?计划[「『\"']?(.{1,60}?)[」』\"']?" +
            "(?:完成第([0-9零一二两三四五六七八九十]{1,3})步|下一步完成|推进一步)$") }
private val cachedRegexWorkflowTools12 by lazy { Regex("^(完成|取消|删除)(?:长任务)?(?:计划|目标)[「『\"']?" +
            "(.{1,60}?)[」』\"']?$") }
private val cachedRegexWorkflowTools13 by lazy { Regex("^(?:查看|看看)(?:长任务)?计划[「『\"']?(.{1,60}?)[」』\"']?$") }
private val cachedRegexWorkflowTools14 by lazy { Regex("^(?:长任务)?计划[「『\"']?(.{1,60}?)[」』\"']?(?:进度|详情)$") }
private val cachedRegexWorkflowTools15 by lazy { Regex("^(?:建|新建|创建|添加)(?:一个)?(?:长任务计划|长任务|计划|目标)" +
            "(.*)$", RegexOption.DOT_MATCHES_ALL) }

/**
 * 定时自动化工作流 + 目标/计划长任务闭环（后端，界面集成另接）。
 *
 * 工作流：到点按顺序执行一组直达指令（走已有工具的 match/run 同一闸门，
 * 不走模型猜测），结果发通知并存上次结果，查看工作流能看到。
 * 触发说法：
 *   创建工作流 晨间 每天7点半：系统状态；电量
 *   新建自动化「晚间」工作日22点执行：最近通知；系统状态
 *   每天早上7点半自动执行系统状态
 *   查看工作流 / 停用工作流「晨间」/ 启用工作流晨间 /
 *   删除工作流「晨间」/ 立即运行工作流「晨间」
 * 长任务计划：
 *   建计划 搬家：打包；找车；退租
 *   查看计划 / 计划「搬家」进度 / 完成计划「搬家」第1步 /
 *   计划「搬家」下一步完成 / 给计划「搬家」加一步：买箱子 /
 *   完成计划「搬家」/ 取消计划「搬家」/ 删除计划「搬家」
 *
 * 防重复/错过策略（明说，不假装）：
 * - 每次触发带计划时刻做去重键，执行前先落盘领取，同一时刻重复投递、
 *   进程中途被杀都不会再跑第二遍（宁可少跑一次，不重复执行）。
 * - 迟到 2 小时内补跑一次，通知里注明迟到；超过 2 小时不补跑
 *   （免得半夜补跑开应用），只发「错过」通知并排下一次。
 * - 开机/覆盖安装后 WorkflowBootReceiver 恢复排期并处理错过；
 *   界面启动时也可调 WorkflowTools.rescheduleAll 兜底。
 * - 无人值守不花钱：生成图片/视频等可能扣费的指令到点跳过并明说；
 *   禁止级工具不执行；工作流/计划工具本身不能被工作流套娃调用。
 * - 没匹配到直达工具的指令明说未执行，不走模型猜。
 *
 * 存储：filesDir/ap2_workflow_plans.json，原子写（临时文件+同步+改名，
 * 旧版留 .bak，坏了回退），限量：工作流 30 个、每组指令 10 条、
 * 计划 30 个、每计划 50 步，整文件上限 512KB。
 */

data class WorkflowDef(
    val id: String,
    val name: String,
    val hour: Int,
    val minute: Int,
    /** Calendar.DAY_OF_WEEK 集合；空 = 只跑一次。 */
    val days: Set<Int> = emptySet(),
    val commands: List<String> = emptyList(),
    val enabled: Boolean = true,
    val createdAt: Long = 0L,
    val nextAt: Long = 0L,
    val lastRunAt: Long = 0L,
    /** 已领取的计划时刻（去重键），0 = 还没跑过。 */
    val lastScheduledAt: Long = 0L,
    val runCount: Int = 0,
    val lastResult: String = ""
) {
    val repeatLabel: String get() = when {
        days.isEmpty() -> "只跑一次"
        days.size == 7 -> "每天"
        days == setOf(Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
            Calendar.THURSDAY, Calendar.FRIDAY) -> "工作日"
        days == setOf(Calendar.SATURDAY, Calendar.SUNDAY) -> "周末"
        else -> days.sorted().joinToString("、") {
            "每" + listOf("", "周日", "周一", "周二", "周三", "周四", "周五", "周六")[it]
        }
    }
    val timeLabel: String get() =
        String.format(Locale.CHINA, "%02d:%02d", hour, minute)
}

data class PlanStep(
    val text: String,
    val done: Boolean = false,
    val doneAt: Long = 0L
)

data class LongPlan(
    val id: String,
    val title: String,
    val steps: List<PlanStep> = emptyList(),
    /** ACTIVE / DONE / CANCELLED */
    val status: String = "ACTIVE",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val finishedAt: Long = 0L
) {
    val doneCount: Int get() = steps.count { it.done }
    val nextStep: PlanStep? get() = steps.firstOrNull { !it.done }
    val progressLabel: String get() =
        if (steps.isEmpty()) "0/0" else
            "$doneCount/${steps.size}（${doneCount * 100 / steps.size}%）"
}

/** 工作流+计划的本机存储：单文件、原子写、限量、坏文件回退备份。 */
internal object WorkflowPlanStore {
    const val MAX_WORKFLOWS = 30
    const val MAX_COMMANDS = 10
    const val MAX_COMMAND_CHARS = 300
    const val MAX_PLANS = 30
    const val MAX_STEPS = 50
    const val MAX_STEP_CHARS = 200
    private const val MAX_FILE_BYTES = 512 * 1024
    private val lock = Any()

    class Data(
        var token: String = "",
        val workflows: MutableList<WorkflowDef> = mutableListOf(),
        val plans: MutableList<LongPlan> = mutableListOf()
    )

    private fun file(ctx: Context) = File(ctx.filesDir, "ap2_workflow_plans.json")

    fun load(ctx: Context): Data = synchronized(lock) { loadLocked(ctx) }

    private fun loadLocked(ctx: Context): Data {
        val main = file(ctx)
        parseFile(main)?.let { return it }
        parseFile(File(main.path + ".bak"))?.let { return it }
        return Data(token = UUID.randomUUID().toString())
    }

    private fun parseFile(f: File): Data? {
        if (!f.isFile || f.length() == 0L || f.length() > MAX_FILE_BYTES) return null
        return try {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val data = Data(token = root.optString("token")
                .ifBlank { UUID.randomUUID().toString() })
            val wfs = root.optJSONArray("workflows") ?: JSONArray()
            for (i in 0 until minOf(wfs.length(), MAX_WORKFLOWS)) {
                val o = wfs.optJSONObject(i) ?: continue
                val id = o.optString("id"); val name = o.optString("name")
                val hour = o.optInt("hour", -1); val minute = o.optInt("minute", -1)
                if (id.isBlank() || name.isBlank() ||
                    hour !in 0..23 || minute !in 0..59) continue
                val days = mutableSetOf<Int>()
                val dArr = o.optJSONArray("days") ?: JSONArray()
                for (j in 0 until dArr.length()) {
                    val d = dArr.optInt(j)
                    if (d in Calendar.SUNDAY..Calendar.SATURDAY) days += d
                }
                val cmds = mutableListOf<String>()
                val cArr = o.optJSONArray("commands") ?: JSONArray()
                for (j in 0 until minOf(cArr.length(), MAX_COMMANDS)) {
                    val c = cArr.optString(j).trim().take(MAX_COMMAND_CHARS)
                    if (c.isNotEmpty()) cmds += c
                }
                if (cmds.isEmpty()) continue
                data.workflows += WorkflowDef(
                    id, name.take(40), hour, minute, days, cmds,
                    o.optBoolean("enabled", true), o.optLong("createdAt"),
                    o.optLong("nextAt"), o.optLong("lastRunAt"),
                    o.optLong("lastScheduledAt"), o.optInt("runCount"),
                    o.optString("lastResult").take(1000))
            }
            val pls = root.optJSONArray("plans") ?: JSONArray()
            for (i in 0 until minOf(pls.length(), MAX_PLANS)) {
                val o = pls.optJSONObject(i) ?: continue
                val id = o.optString("id"); val title = o.optString("title")
                if (id.isBlank() || title.isBlank()) continue
                val steps = mutableListOf<PlanStep>()
                val sArr = o.optJSONArray("steps") ?: JSONArray()
                for (j in 0 until minOf(sArr.length(), MAX_STEPS)) {
                    val so = sArr.optJSONObject(j) ?: continue
                    val text = so.optString("text").trim().take(MAX_STEP_CHARS)
                    if (text.isNotEmpty()) steps += PlanStep(
                        text, so.optBoolean("done"), so.optLong("doneAt"))
                }
                val status = o.optString("status", "ACTIVE")
                    .takeIf { it in listOf("ACTIVE", "DONE", "CANCELLED") }
                    ?: "ACTIVE"
                data.plans += LongPlan(id, title.take(80), steps, status,
                    o.optLong("createdAt"), o.optLong("updatedAt"),
                    o.optLong("finishedAt"))
            }
            data
        } catch (_: Exception) { null }
    }

    /**
     * 原子保存：写临时文件并同步落盘，旧文件改名 .bak，再改名顶上；
     * 任一步失败回滚旧文件并返回 false，调用方必须明说没存上。
     * 超限先裁已结束计划和上次结果，仍超限拒绝保存，不写坏文件。
     */
    fun save(ctx: Context, data: Data): Boolean = synchronized(lock) {
        // 限量裁剪：计划超限先丢最旧的已结束，活跃计划不擅自丢
        while (data.plans.size > MAX_PLANS) {
            val idx = data.plans.indexOfFirst { it.status != "ACTIVE" }
            if (idx < 0) break
            data.plans.removeAt(idx)
        }
        if (data.workflows.size > MAX_WORKFLOWS ||
            data.plans.size > MAX_PLANS) return@synchronized false
        if (data.token.isBlank()) data.token = UUID.randomUUID().toString()
        var text = toJson(data)
        if (text.toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES) {
            for (i in data.workflows.indices)
                data.workflows[i] = data.workflows[i].copy(lastResult = "")
            text = toJson(data)
            if (text.toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES)
                return@synchronized false
        }
        val main = file(ctx)
        // 固定 .tmp/.bak 轮换（.bak 是读时回退源，成功后保留），
        // 实现收在 core/AtomicFileStore，语义与原手写版一致。
        AtomicFileStore.writeText(main, text, AtomicFileStore.Options(
            fsync = true,
            replaceMode = AtomicFileStore.ReplaceMode.BACKUP_SWAP,
            fixedTmpFile = File(main.path + ".tmp"),
            backupFile = File(main.path + ".bak"),
            keepBackup = true))
    }

    /** 读-改-存一体（同锁），改动函数返回要带出的话；存不上返回 null。 */
    fun <T> update(ctx: Context, block: (Data) -> T): T? = synchronized(lock) {
        val data = loadLocked(ctx)
        val out = block(data)
        if (save(ctx, data)) out else null
    }

    private fun toJson(data: Data): String {
        val root = JSONObject().put("version", 1).put("token", data.token)
        val wfs = JSONArray()
        data.workflows.forEach { w ->
            wfs.put(JSONObject()
                .put("id", w.id).put("name", w.name)
                .put("hour", w.hour).put("minute", w.minute)
                .put("days", JSONArray(w.days.sorted()))
                .put("commands", JSONArray(w.commands))
                .put("enabled", w.enabled).put("createdAt", w.createdAt)
                .put("nextAt", w.nextAt).put("lastRunAt", w.lastRunAt)
                .put("lastScheduledAt", w.lastScheduledAt)
                .put("runCount", w.runCount).put("lastResult", w.lastResult))
        }
        val pls = JSONArray()
        data.plans.forEach { p ->
            val steps = JSONArray()
            p.steps.forEach { s -> steps.put(JSONObject()
                .put("text", s.text).put("done", s.done).put("doneAt", s.doneAt)) }
            pls.put(JSONObject()
                .put("id", p.id).put("title", p.title).put("steps", steps)
                .put("status", p.status).put("createdAt", p.createdAt)
                .put("updatedAt", p.updatedAt).put("finishedAt", p.finishedAt))
        }
        return root.put("workflows", wfs).put("plans", pls).toString()
    }
}

/**
 * 无人值守白名单（审计 2026-12-21：原危险名单漏了
 * app_manager/ui_operate/browser_eval/http_tools/记忆与
 * Skill 写入等一堆写工具，改白名单 fail-closed）。
 * 定时到点没人看着，只放行纯只读查询 + 无害小动作
 * （手电/音量/朗读/设提醒/打开应用）；其余一律不跑，
 * 明说跳过。手动立即运行是有人在场，只拦付款类
 * （工作流里没有确认通道），其余照常。
 * 白名单与 ToolRiskLevels 对齐：DANGER 级即使误入名单
 * 也不放行（双保险）；MUTATE 级里有手电/音量/提醒这类
 * 无害动作，靠名单本身把关。screen/screen_elements 能
 * 点击，不进名单。
 */
internal val WORKFLOW_UNATTENDED_ALLOW = setOf(
    // 纯只读查询
    "capability_list", "datetime", "system_status", "web_search",
    "search_sources", "crossref_search", "read_url",
    "list_files", "find_file", "read_file",
    "file_info", "file_hash", "workspace_files", "office_read",
    "device_location", "browser_read", "browser_console",
    "browser_wait", "notification_digest", "recent_notifications",
    "github_query", "dns_lookup", "public_ip", "net_speed",
    "wifi_info", "device_info", "app_usage", "sensor_read",
    "clipboard_read", "action_timing", "check_app", "calculator",
    "color_convert", "currency_convert", "date_interval",
    "lunar_date", "timestamp_tz", "word_count", "text_clean",
    "encode_decode", "image_info", "local_summary",
    "nearby_poi", "train_12306", "self_manage", "bluetooth_devices",
    "translate_text", "qr_decode", "life_calc",
    // 无害小动作（无人值守跑了也无副作用风险）
    "flashlight", "volume", "screen_brightness", "read_aloud",
    "set_reminder", "open_app", "open_calendar", "open_gallery",
    "open_downloads", "navigate")

internal fun workflowDangerReason(tool: Tool, cmd: String,
                                  manual: Boolean): String {
    val t = tool.safe()
    val nameEn = t.nameEn
    if (needsPaymentConfirm(tool, cmd))
        return "可能扣费/付款，工作流里没有确认通道，不执行，要用时当面说"
    if (manual) return ""
    if (t.risk == Risk.BLOCK)
        return "属于禁止操作，无人值守不执行"
    // 指令原文带危险词也拦：同一工具按参数分读写时
    // （如待办/收藏类不在白名单，本就是拦；这层防白名单
    // 工具被塞进删除/发送类参数借道）
    val cmdDanger = listOf("删除文件", "删掉文件", "删除apk",
        "删除副本", "终端执行", "运行命令", "根执行", "发短信",
        "付款", "支付", "下单", "提交订单", "关机", "重启电脑",
        "锁屏电脑", "卸载", "强制停止").any { it in cmd }
    if (cmdDanger)
        return "指令带危险操作词，无人值守不执行；要做就当面说，或手动立即运行"
    val level = ToolRiskLevels.levelOf(t, cmd)
    if (nameEn in WORKFLOW_UNATTENDED_ALLOW &&
        level != ToolRiskLevel.DANGER)
        return ""
    return "不在无人值守白名单（只放行只读查询和手电/音量/" +
        "朗读/提醒/打开应用这类无害动作），「" + t.name +
        "」未执行；要做就当面说，或手动立即运行"
}

object WorkflowTools {
    const val PACK_ID = "workflow"
    const val PLAN_PACK_ID = "longtask"
    /** 迟到补跑宽限：2 小时内补跑，超过只通知错过。 */
    const val MISSED_GRACE_MS = 2L * 60 * 60 * 1000
    private const val COMMAND_TIMEOUT_SEC =
        com.xlm.aperiolite.core.ShellTimeouts.WORKFLOW_CMD_SEC
    private val runningIds = mutableSetOf<String>()

    fun tools(): List<Tool> = listOf(WorkflowTool(), LongPlanTool())

    /** 集成点：把这两包并进 BuiltinPlugins.registerAll 的 packs 列表。 */
    fun packs(): List<Pair<PluginManifest, Plugin>> = listOf(
        PluginManifest(PACK_ID, "定时工作流", "1.0.0", 1, 1,
            permissions = listOf("准时提醒", "通知"),
            description = "这样说：创建工作流 晨间 每天7点半：系统状态；电量 / 查看工作流",
            source = "内置") to object : Plugin {
            override val name = "定时工作流"
            override fun tools() = listOf(WorkflowTool())
        },
        PluginManifest(PLAN_PACK_ID, "长任务计划", "1.0.0", 1, 1,
            description = "这样说：建计划 搬家：打包；找车；退租 / 查看计划 / 完成计划「搬家」第1步",
            source = "内置") to object : Plugin {
            override val name = "长任务计划"
            override fun tools() = listOf(LongPlanTool())
        }
    )

    fun listWorkflows(ctx: Context): List<WorkflowDef> =
        WorkflowPlanStore.load(ctx).workflows.sortedBy { it.createdAt }

    fun listPlans(ctx: Context): List<LongPlan> =
        WorkflowPlanStore.load(ctx).plans.sortedByDescending { it.updatedAt }

    internal fun fmtAt(ms: Long): String =
        if (ms <= 0) "未排" else SimpleDateFormat("M月d日 HH:mm", Locale.CHINA)
            .format(java.util.Date(ms))

    /** 下一次触发时刻（严格晚于 after）；days 空按一次性目标算。 */
    internal fun nextOccurrence(hour: Int, minute: Int,
                                days: Set<Int>, after: Long): Long {
        val c = Calendar.getInstance().apply { timeInMillis = after }
        for (add in 0..8) {
            val cand = (c.clone() as Calendar).apply {
                add(Calendar.DAY_OF_YEAR, add)
                set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }
            if (cand.timeInMillis > after &&
                (days.isEmpty() || cand.get(Calendar.DAY_OF_WEEK) in days))
                return cand.timeInMillis
        }
        return 0L
    }

    private fun pendingIntent(ctx: Context, wf: WorkflowDef,
                              token: String): PendingIntent {
        val intent = Intent(ctx, WorkflowReceiver::class.java)
            .setData(Uri.parse("aperio://workflow/" + wf.id))
            .putExtra("workflow_id", wf.id)
            .putExtra("scheduled_at", wf.nextAt)
            .putExtra("token", token)
        return PendingIntent.getBroadcast(
            ctx, (wf.id.hashCode() and 0x3fffffff), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /**
     * 给一个已启用工作流排闹钟。返回 (排上没, 说明)：
     * 准时权限没开时退回普通定时并明说可能晚几分钟，不假装准时。
     */
    internal fun scheduleOne(ctx: Context, wf: WorkflowDef,
                             token: String): Pair<Boolean, String> {
        if (!wf.enabled || wf.nextAt <= 0) return false to "未启用或没排期"
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return false to "系统定时服务不可用，没排上"
        val pi = pendingIntent(ctx, wf, token)
        return try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, wf.nextAt, pi)
                true to "准时提醒权限没开，可能晚几分钟触发（系统设置→应用→Aperio→闹钟和提醒里可打开）"
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, wf.nextAt, pi)
                true to ""
            }
        } catch (_: SecurityException) {
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, wf.nextAt, pi)
                true to "准时提醒权限没开，可能晚几分钟触发"
            } catch (_: Exception) { false to "排定时失败，没排上" }
        } catch (_: Exception) { false to "排定时失败，没排上" }
    }

    internal fun cancelAlarm(ctx: Context, wf: WorkflowDef) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = PendingIntent.getBroadcast(
            ctx, (wf.id.hashCode() and 0x3fffffff),
            Intent(ctx, WorkflowReceiver::class.java)
                .setData(Uri.parse("aperio://workflow/" + wf.id)),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        if (pi != null) { am?.cancel(pi); pi.cancel() }
    }

    /**
     * 恢复全部排期并处理错过（开机/覆盖安装/界面启动兜底）。
     * 非阻塞：补跑在后台线程执行；返回一句明说的汇总。
     */
    fun rescheduleAll(ctx: Context): String {
        val app = ctx.applicationContext
        AppExecutors.launch("workflow-reschedule") {
            rescheduleAllBlocking(app)
        }
        return "工作流排期恢复中（错过 2 小时内补跑，超过只通知错过）"
    }

    internal fun rescheduleAllBlocking(ctx: Context): String {
        val data = WorkflowPlanStore.load(ctx)
        val now = System.currentTimeMillis()
        var scheduled = 0; var rerun = 0; var missed = 0
        for (wf in data.workflows.filter { it.enabled }) {
            when {
                wf.nextAt > now ->
                    if (scheduleOne(ctx, wf, data.token).first) scheduled++
                wf.nextAt in 1..now && now - wf.nextAt <= MISSED_GRACE_MS -> {
                    rerun++; claimAndRun(ctx, wf.id, wf.nextAt, manual = false)
                }
                wf.nextAt in 1..now -> {
                    missed++; markMissed(ctx, wf.id, wf.nextAt)
                }
                // nextAt=0 的重复工作流（排期丢了）重新算下一次
                wf.days.isNotEmpty() -> {
                    val next = nextOccurrence(wf.hour, wf.minute, wf.days, now)
                    if (next > 0) {
                        WorkflowPlanStore.update(ctx) { d ->
                            val i = d.workflows.indexOfFirst { it.id == wf.id }
                            if (i >= 0) d.workflows[i] =
                                d.workflows[i].copy(nextAt = next)
                        }
                        if (scheduleOne(ctx, wf.copy(nextAt = next),
                                data.token).first) scheduled++
                    }
                }
            }
        }
        return "工作流排期：已排 $scheduled 个，补跑 $rerun 个，错过 $missed 个"
    }

    /** 超过宽限的错过：不补跑，通知明说，重复的排下一次，一次性的停用。 */
    private fun markMissed(ctx: Context, id: String, scheduledAt: Long) {
        var missedWf: WorkflowDef? = null
        var token = ""
        WorkflowPlanStore.update(ctx) { d ->
            token = d.token
            val i = d.workflows.indexOfFirst { it.id == id }
            if (i < 0) return@update
            val wf = d.workflows[i]
            if (wf.lastScheduledAt == scheduledAt) return@update
            val next = if (wf.days.isEmpty()) 0L else nextOccurrence(
                wf.hour, wf.minute, wf.days, System.currentTimeMillis())
            val updated = wf.copy(
                enabled = wf.days.isNotEmpty(), nextAt = next,
                lastScheduledAt = scheduledAt,
                lastResult = "错过 " + fmtAt(scheduledAt) +
                    " 的触发（迟到超过 2 小时，未补跑）")
            d.workflows[i] = updated
            missedWf = updated
        }
        val wf = missedWf ?: return
        var schedNote = ""
        if (wf.enabled && wf.nextAt > 0) {
            val (schedOk, schedMsg) = scheduleOne(ctx, wf, token)
            if (!schedOk) schedNote = "；下一次定时没排上：" + schedMsg
        }
        notifyResult(ctx, wf, "工作流「${wf.name}」错过了",
            "原定 " + fmtAt(scheduledAt) + " 触发，迟到超过 2 小时，未补跑。" +
                (if (wf.nextAt > 0) "下次 " + fmtAt(wf.nextAt)
                 else "一次性工作流已停用") + schedNote)
    }

    /**
     * 领取并执行一次触发。先落盘领取（去重键=计划时刻）再执行，
     * 重复投递/中途被杀都不会跑第二遍。manual=立即运行，不动排期。
     * 返回给调用方明说的结果文本。
     */
    internal fun claimAndRun(ctx: Context, id: String, scheduledAt: Long,
                             manual: Boolean): Pair<Boolean, String> {
        val app = ctx.applicationContext
        synchronized(runningIds) {
            if (id in runningIds) return false to
                "这个工作流正在运行，等它跑完再试，未重复执行"
            runningIds += id
        }
        try {
            val now = System.currentTimeMillis()
            var claimed: WorkflowDef? = null
            var token = ""
            var reject = ""
            val saved = WorkflowPlanStore.update(app) { d ->
                token = d.token
                val i = d.workflows.indexOfFirst { it.id == id }
                if (i < 0) { reject = "工作流不存在，未执行"; return@update }
                val wf = d.workflows[i]
                if (!manual && !wf.enabled) {
                    reject = "工作流已停用，未执行"; return@update
                }
                if (!manual && wf.lastScheduledAt == scheduledAt &&
                    scheduledAt > 0) {
                    reject = "这次触发已执行过，未重复执行"; return@update
                }
                if (!manual && scheduledAt > 0 &&
                    now - scheduledAt > MISSED_GRACE_MS) {
                    reject = "missed"; return@update
                }
                val next = when {
                    manual -> wf.nextAt
                    wf.days.isEmpty() -> 0L
                    else -> nextOccurrence(wf.hour, wf.minute, wf.days,
                        maxOf(now, scheduledAt))
                }
                val updated = wf.copy(
                    enabled = if (manual) wf.enabled else wf.days.isNotEmpty(),
                    nextAt = next, lastRunAt = now,
                    lastScheduledAt = if (manual) wf.lastScheduledAt
                        else scheduledAt,
                    runCount = wf.runCount + 1)
                d.workflows[i] = updated
                claimed = updated
            }
            if (saved == null) return false to
                "工作流状态没存上，未执行，稍后再试"
            if (reject == "missed") {
                markMissed(app, id, scheduledAt)
                return false to "迟到超过 2 小时，未补跑，已通知并排下一次"
            }
            if (reject.isNotEmpty()) return false to reject
            val wf = claimed ?: return false to "工作流不存在，未执行"
            // 用户把工作流插件包关了/删了：尊重开关，不偷偷跑
            val store = Store(app)
            if (PACK_ID in store.pluginDisabled() ||
                PACK_ID in store.removedPlugins()) {
                val msg = "工作流插件包已关闭，未执行（设置→插件里打开「定时工作流」）"
                saveLastResult(app, id, msg)
                if (!manual) notifyResult(app, wf, "工作流「${wf.name}」未执行", msg)
                return false to msg
            }
            // 先排下一次再执行：执行中途被杀，下一次也不丢；
            // 排不上必须进结果，不能通知「完成」装没事
            var scheduleNote = ""
            if (!manual && wf.enabled && wf.nextAt > 0) {
                val (schedOk, schedMsg) = scheduleOne(app, wf, token)
                if (!schedOk) scheduleNote =
                    "\n下一次定时没排上：" + schedMsg +
                        "（打开 Aperio 会自动恢复排期）"
            }
            val lateMin = if (!manual && scheduledAt > 0)
                (now - scheduledAt) / 60000 else 0L
            val (commandsOk, summary) = executeCommands(app, wf, manual)
            val head = when {
                manual -> "工作流「${wf.name}」立即运行"
                lateMin >= 5 -> "工作流「${wf.name}」补跑（迟到约 $lateMin 分钟）"
                else -> "工作流「${wf.name}」已运行"
            }
            val full = head + "：\n" + summary + scheduleNote
            saveLastResult(app, id, full.take(1000))
            if (!manual) notifyResult(app, wf,
                if (!commandsOk || scheduleNote.isNotEmpty())
                    "工作流「${wf.name}」有失败"
                else "工作流「${wf.name}」完成", full)
            return (commandsOk && scheduleNote.isEmpty()) to full
        } finally {
            synchronized(runningIds) { runningIds -= id }
        }
    }

    private fun saveLastResult(ctx: Context, id: String, text: String) {
        WorkflowPlanStore.update(ctx) { d ->
            val i = d.workflows.indexOfFirst { it.id == id }
            if (i >= 0) d.workflows[i] =
                d.workflows[i].copy(lastResult = text.take(1000))
        }
    }

    /**
     * 按顺序执行直达指令：已有工具 match 命中才跑，走 runToolSafely 同一闸门。
     * 进程刚被闹钟拉起时插件注册表是空的，先恢复注册（尊重用户开关）。
     * 单条超时 90 秒：超时明说并停下后面的，不排队假装继续。
     */
    private fun executeCommands(ctx: Context, wf: WorkflowDef,
                                manual: Boolean = false):
            Pair<Boolean, String> {
        if (PluginRegistry.activeTools().isEmpty()) {
            val hostCode = runCatching {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                    .longVersionCode.toInt()
            }.getOrDefault(1)
            runCatching { BuiltinPlugins.registerAll(ctx, hostCode) }.onFailure { AppLog.swallowed("WorkflowTools", it) }
        }
        // 定时触发是用户自己的自动化；聊天里按过的停止不该悄悄废掉它。
        // reset 只在停过时换代次，被停旧任务令牌仍失效、不复活；
        // 没停过时不动代次，不打断聊天/通话正在跑的任务。
        Stop.reset()
        val token = Stop.token()
        val tools = (defaultTools() + PluginRegistry.activeTools())
            .map { it.safe() }
            .filter { it.nameEn !in listOf("workflow_manage", "long_task_plan",
                "plugin_file_io") }
        val lines = mutableListOf<String>()
        val exec = AppExecutors.newSerial("aperio-workflow")
        try {
            var prevOk: Boolean? = null
            for ((idx, rawCmd) in wf.commands.withIndex()) {
                // 条件步（AP1 工作流条件分支）：「如果上一步成功：指令」
                // /「如果上一步失败：指令」，条件不成立跳过并明说
                var cmd = rawCmd
                val cond = when {
                    rawCmd.startsWith("如果上一步成功") -> true
                    rawCmd.startsWith("如果上一步失败") -> false
                    else -> null
                }
                if (cond != null) {
                    cmd = rawCmd.substringAfter("：", "")
                        .ifBlank { rawCmd.substringAfter(":", "") }
                        .trim()
                    if (cmd.isBlank()) {
                        lines += "✗ $rawCmd：条件步没写指令，未执行"
                        prevOk = false
                        continue
                    }
                    if (prevOk != cond) {
                        lines += "○ $cmd：条件不成立（上一步" +
                            if (prevOk == true) "成功" else "失败/没跑" +
                            "），跳过"
                        continue
                    }
                }
                // 复用直达路由同一套否定/疑问/句首优先级，
                // 不再 firstOrNull 乱抢（正文 SAFE 子串、否定句
                // 以前在工作流里都会误办）
                val tool = DirectRouter.route(cmd, tools)
                if (tool == null) {
                    prevOk = false
                    lines += "✗ $cmd：" +
                        if (DirectRouter.isNegated(cmd))
                            "带否定说法，未执行"
                        else "没找到能直达执行的工具，未执行"
                    continue
                }
                if (tool.risk == Risk.BLOCK) {
                    prevOk = false
                    lines += "✗ $cmd：属于禁止操作，未执行"
                    continue
                }
                val danger = workflowDangerReason(tool, cmd, manual)
                if (danger.isNotEmpty()) {
                    prevOk = false
                    lines += "✗ $cmd：$danger"
                    continue
                }
                val future = exec.submit<ToolResult> {
                    ToolPipeline.runSingle(ctx, tool, cmd, token)
                }
                try {
                    val r = future.get(COMMAND_TIMEOUT_SEC, TimeUnit.SECONDS)
                    prevOk = r.ok
                    lines += (if (r.ok) "✓ " else "✗ ") + cmd + "：" +
                        r.text.replace("\n", " ").take(200)
                } catch (_: TimeoutException) {
                    future.cancel(true)
                    lines += "✗ $cmd：超过 ${COMMAND_TIMEOUT_SEC} 秒没跑完，" +
                        "未确认是否完成（可能仍在后台执行）"
                    if (idx < wf.commands.lastIndex)
                        lines += "后面的 " + (wf.commands.size - idx - 1) +
                            " 条未执行"
                    break
                } catch (e: Exception) {
                    AppLog.log("工作流", "命令执行失败：" +
                        (e.cause ?: e).javaClass.simpleName)
                    lines += "✗ $cmd：执行失败，未完成"
                }
            }
        } finally {
            exec.shutdownNow()
        }
        return lines.none { it.startsWith("✗") } to
            lines.joinToString("\n")
    }

    internal fun notifyResult(ctx: Context, wf: WorkflowDef,
                              title: String, body: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            runCatching {
                nm.createNotificationChannel(NotificationChannel(
                    "ap2_workflow_v1", "Aperio 工作流",
                    NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "定时工作流的执行结果"
                })
            }.onFailure { AppLog.swallowed("WorkflowTools", it) }
        }
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val open = launch?.let {
            PendingIntent.getActivity(ctx, 7, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val notif = NotificationCompat.Builder(ctx, "ap2_workflow_v1")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            // 通知只说人话：直达标注内部标记不进通知栏
            .setContentTitle(com.xlm.aperiolite.data
                .FakeToolCallGuard.stripDirectLabels(title)
                .trim().take(60))
            .setContentText(com.xlm.aperiolite.data
                .FakeToolCallGuard.stripDirectLabels(body)
                .trim().replace("\n", " ").take(120))
            .setStyle(NotificationCompat.BigTextStyle()
                .bigText(com.xlm.aperiolite.data
                    .FakeToolCallGuard.stripDirectLabels(body)
                    .trim().take(2000)))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .apply { if (open != null) setContentIntent(open) }
            .build()
        runCatching {
            nm.notify((wf.id.hashCode() and 0x3fffffff) + 1000, notif)
        }.onFailure { AppLog.log("工作流",
            "结果通知发送失败：" + it.javaClass.simpleName) }
    }

    internal fun notifyWarn(ctx: Context): String =
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED)
            "。但通知权限还没给，到点结果可能不弹（查看工作流里也能看到上次结果），" +
                "请在系统设置→应用→Aperio→通知里打开"
        else ""
}

private fun splitCommands(raw: String): List<String> =
    raw.split(cachedRegexWorkflowTools1)
        .map { it.trim().trim('。', '，', ',', ' ') }
        .filter { it.isNotEmpty() }

/** 工作流工具：创建/列出/启停/删除/立即运行，定时触发一组直达指令。 */
class WorkflowTool : Tool {
    override val name = "定时工作流"
    override val nameEn = "workflow_manage"
    override val description =
        "定时自动化工作流：到点按顺序执行一组直达指令并通知结果。" +
            "text 填完整说法，如「创建工作流 晨间 每天7点半：系统状态；电量」" +
            "「查看工作流」「停用工作流「晨间」」「删除工作流「晨间」」" +
            "「立即运行工作流「晨间」」。重复规律支持每天/工作日/周末/每周X，" +
            "不写规律只跑一次；指令用分号隔开。迟到2小时内补跑，超过只通知错过。"
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"完整说法，如：创建工作流 晨间 每天7点半：系统状态；电量"}},"required":["text"]}"""
    override val risk: Risk get() = Risk.CONFIRM

    private enum class Act { CREATE, LIST, ENABLE, DISABLE, DELETE, RUN_NOW }
    private data class Parsed(val act: Act, val name: String = "",
        val spec: AlarmSpec? = null, val days: Set<Int> = emptySet(),
        val commands: List<String> = emptyList(), val error: String = "")

    private fun parse(t: String): Parsed? {
        val s = t.trim().trimEnd('。', '！', '!')
        if (s.isEmpty() || s.length > 2000 || DirectRouter.isConceptQuestion(s, listOf("为何", "会不会"))) return null
        if (s in listOf("查看工作流", "我的工作流", "工作流列表", "有哪些工作流",
                "查看自动化", "我的自动化", "自动化列表", "列出工作流"))
            return Parsed(Act.LIST)
        // 启停/删除/立即运行：动词+工作流+名字，或把工作流「x」停用
        cachedRegexWorkflowTools2
            .matchEntire(s)?.let { m ->
                return Parsed(actOf(m.groupValues[1]),
                    m.groupValues[2].trim())
            }
        cachedRegexWorkflowTools3
            .matchEntire(s)?.let { m ->
                return Parsed(actOf(m.groupValues[2]),
                    m.groupValues[1].trim())
            }
        // 创建A：创建工作流 晨间 每天7点半：指令；指令
        cachedRegexWorkflowTools4.matchEntire(s)?.let { m ->
            return parseCreate(m.groupValues[1].trim())
        }
        // 创建B：每天早上7点半自动执行系统状态
        val marker = listOf("自动执行", "自动运行", "定时执行", "定时运行")
            .firstOrNull { it in s }
        if (marker != null) {
            val head = s.substringBefore(marker).trim()
            val tail = s.substringAfter(marker).trim()
                .trimStart('：', ':', ' ')
            if (head.length <= 40 && tail.isNotEmpty() &&
                parseAlarm(head) != null &&
                listOf("每天", "每日", "工作日", "周末", "每周", "明天", "后天",
                    "自动").any { it in head || marker.startsWith("自动") })
                return parseCreate(head + "：" + tail, autoName = true)
        }
        return null
    }

    private fun actOf(verb: String): Act = when (verb) {
        "启用", "开启" -> Act.ENABLE
        "停用", "禁用", "关闭" -> Act.DISABLE
        "删除", "取消" -> Act.DELETE
        else -> Act.RUN_NOW
    }

    /** 解析创建的后半段：「晨间 每天7点半：系统状态；电量」。 */
    private fun parseCreate(rest: String, autoName: Boolean = false): Parsed {
        val colon = rest.indexOfFirst { it == '：' || it == ':' }
        val head: String; val tail: String
        if (colon >= 0) {
            head = rest.substring(0, colon).trim()
            tail = rest.substring(colon + 1).trim()
        } else {
            val execIdx = rest.indexOf("执行")
            if (execIdx < 0) return Parsed(Act.CREATE,
                error = "没听清要执行什么。说法：创建工作流 晨间 每天7点半：系统状态；电量，未创建")
            head = rest.substring(0, execIdx).trim()
            tail = rest.substring(execIdx + 2).trim().trimStart('：', ':', ' ')
        }
        val spec = parseAlarm(head) ?: return Parsed(Act.CREATE,
            error = "没听清几点触发。说法：创建工作流 晨间 每天7点半：系统状态；电量，未创建")
        val repeat = alarmRepeatDays(head)
        if (repeat != null && repeat.isEmpty()) return Parsed(Act.CREATE,
            error = "重复规律没听清（每周几？）。支持每天/工作日/周末/每周X，未创建")
        val commands = splitCommands(tail)
        if (commands.isEmpty()) return Parsed(Act.CREATE,
            error = "没听清要执行什么指令，未创建")
        commands.firstOrNull {
            it.length > WorkflowPlanStore.MAX_COMMAND_CHARS
        }?.let { return Parsed(Act.CREATE, error =
            "有一条指令太长（" + it.length + " 字，上限 " +
                WorkflowPlanStore.MAX_COMMAND_CHARS +
                " 字），拆短再说，未创建") }
        if (commands.size > WorkflowPlanStore.MAX_COMMANDS)
            return Parsed(Act.CREATE, error = "一组最多 " +
                WorkflowPlanStore.MAX_COMMANDS + " 条指令，这次有 " +
                commands.size + " 条，未创建")
        // 名字：头部去掉规律/日期/时间说法，剩下的就是名字
        var name = head
        listOf("每天", "每日", "天天", "工作日", "周末", "明天", "后天",
            "早上", "上午", "中午", "下午", "傍晚", "晚上", "今晚", "明早",
            "明晚", "凌晨", "清晨", "自动", "定时")
            .forEach { name = name.replace(it, " ") }
        name = name.replace(cachedRegexWorkflowTools5, " ")
            .replace(cachedRegexWorkflowTools6, " ")
            .replace(cachedRegexWorkflowTools7, " ")
            .trim().replace(cachedRegexWorkflowTools8, " ")
        if (name.isEmpty() || autoName && name.length > 20) name =
            (repeat?.let { if (it.size == 7) "每天" else "定时" } ?: "一次性") +
                String.format(Locale.CHINA, "%02d:%02d", spec.hour, spec.minute) +
                "自动化"
        return Parsed(Act.CREATE, name.take(40), spec,
            repeat?.toSet() ?: emptySet(), commands)
    }

    override fun match(text: String): Boolean = parse(text) != null

    override fun describe(text: String): String {
        val p = parse(text) ?: return "定时工作流"
        return when (p.act) {
            Act.CREATE -> if (p.error.isNotEmpty()) "创建工作流（说法不完整）"
                else "创建工作流「${p.name}」"
            Act.LIST -> "查看工作流"
            Act.ENABLE -> "启用工作流「${p.name}」"
            Act.DISABLE -> "停用工作流「${p.name}」"
            Act.DELETE -> "删除工作流「${p.name}」"
            Act.RUN_NOW -> "立即运行工作流「${p.name}」"
        }
    }

    override fun run(ctx: Context, text: String): ToolResult {
        val p = parse(text) ?: return ToolResult(false,
            "没听清。说法：创建工作流 晨间 每天7点半：系统状态；电量 / 查看工作流")
        return when (p.act) {
            Act.LIST -> list(ctx)
            Act.CREATE -> create(ctx, p)
            Act.ENABLE -> setEnabled(ctx, p.name, true)
            Act.DISABLE -> setEnabled(ctx, p.name, false)
            Act.DELETE -> delete(ctx, p.name)
            Act.RUN_NOW -> runNow(ctx, p.name)
        }
    }

    /** 按名字找：全名优先，唯一包含才认，多个明说不猜。 */
    private fun find(ctx: Context, name: String):
        Pair<WorkflowDef?, String> {
        val all = WorkflowTools.listWorkflows(ctx)
        if (all.isEmpty()) return null to "还没有工作流，先说「创建工作流 晨间 每天7点半：系统状态」"
        all.firstOrNull { it.name == name }?.let { return it to "" }
        val partial = if (name.length >= 2)
            all.filter { name in it.name } else emptyList()
        return when {
            partial.size == 1 -> partial[0] to ""
            partial.size > 1 -> null to "「$name」对上多个工作流：" +
                partial.joinToString("、") { it.name } + "，说全名，未操作"
            else -> null to "没找到工作流「$name」。现有：" +
                all.joinToString("、") { it.name }
        }
    }

    private fun list(ctx: Context): ToolResult {
        val all = WorkflowTools.listWorkflows(ctx)
        if (all.isEmpty()) return ToolResult(true,
            "还没有工作流。说法：创建工作流 晨间 每天7点半：系统状态；电量")
        val body = all.joinToString("\n") { w ->
            (if (w.enabled) "● " else "○ ") + "「${w.name}」" +
                w.repeatLabel + " " + w.timeLabel +
                "，指令 " + w.commands.size + " 条" +
                (if (w.enabled && w.nextAt > 0)
                    "，下次 " + WorkflowTools.fmtAt(w.nextAt)
                 else if (w.enabled) "，下次未排"
                 else "，已停用") +
                (if (w.runCount > 0) "，已跑 " + w.runCount + " 次" else "") +
                (if (w.lastResult.isNotBlank())
                    "\n  上次：" + w.lastResult.replace("\n", " ").take(120)
                 else "")
        }
        return ToolResult(true, "工作流 " + all.size + " 个：\n" + body +
            "\n迟到 2 小时内补跑，超过只通知错过不补跑")
    }

    private fun create(ctx: Context, p: Parsed): ToolResult {
        if (p.error.isNotEmpty()) return ToolResult(false, p.error)
        val spec = p.spec ?: return ToolResult(false, "没听清几点触发，未创建")
        // 无人值守的硬拦在创建时就明说，不等到点才发现
        p.commands.firstOrNull { "闹钟" in it }?.let {
            return ToolResult(false,
                "指令「$it」带闹钟，闹钟功能已去掉，工作流未创建；提醒请写「几点提醒我」")
        }
        p.commands.firstOrNull {
            listOf("生成图片", "生成视频", "工作流", "建计划", "长任务")
                .any { k -> k in it }
        }?.let {
            return ToolResult(false, "指令「$it」不能放进工作流" +
                "（生成图片/视频可能扣费，工作流/计划不能套娃），未创建")
        }
        // 无人值守危险指令创建时就拦明说，不等到点才跳过：
        // 删文件/终端/发送/付款/浏览器提交/电脑动作等
        p.commands.firstOrNull { cmd ->
            DirectRouter.isNegated(cmd) ||
                listOf("删除文件", "删掉文件", "删除apk", "删除副本",
                    "清理安装包", "终端执行", "运行命令",
                    "根执行", "发短信", "付款", "支付",
                    "下单", "提交订单", "网页点击", "网页填写",
                    "网页多步", "关机", "重启电脑", "锁屏电脑",
                    "在电脑上打字", "电脑快捷键", "电脑鼠标",
                    "结束电脑进程", "删除电脑文件")
                    .any { it in cmd }
        }?.let {
            return ToolResult(false, "指令「$it」不能放进定时工作流" +
                "（删文件/终端/发送/付款/浏览器提交/电脑动作/否定说法" +
                "无人值守不执行），未创建；要做就当面说")
        }
        val now = System.currentTimeMillis()
        val nextAt = if (p.days.isEmpty()) {
            val target = alarmTarget(spec).timeInMillis
            if (target <= now) return ToolResult(false,
                "这个时间已经过了（" + WorkflowTools.fmtAt(target) +
                    "），一次性工作流未创建")
            target
        } else WorkflowTools.nextOccurrence(spec.hour, spec.minute, p.days, now)
        if (nextAt <= 0) return ToolResult(false, "下一次触发时间算不出来，未创建")
        var created: WorkflowDef? = null
        var token = ""
        var reject = ""
        val saved = WorkflowPlanStore.update(ctx) { d ->
            token = d.token
            if (d.workflows.size >= WorkflowPlanStore.MAX_WORKFLOWS) {
                reject = "工作流已满 " + WorkflowPlanStore.MAX_WORKFLOWS +
                    " 个，删掉不用的再建，未创建"; return@update
            }
            if (d.workflows.any { it.name == p.name }) {
                reject = "已有工作流叫「${p.name}」，换个名字或先删除，未创建"
                return@update
            }
            val wf = WorkflowDef(
                "wf_" + UUID.randomUUID().toString().take(12), p.name,
                spec.hour, spec.minute, p.days, p.commands,
                enabled = true, createdAt = now, nextAt = nextAt)
            d.workflows += wf
            created = wf
        }
        if (saved == null) return ToolResult(false, "工作流没存上，未创建，稍后再试")
        if (reject.isNotEmpty()) return ToolResult(false, reject)
        val wf = created ?: return ToolResult(false, "工作流没存上，未创建")
        val (ok, note) = WorkflowTools.scheduleOne(ctx, wf, token)
        if (!ok) {
            // 排不上就撤掉刚建的，不留一个永远不触发的假工作流
            val rolled = WorkflowPlanStore.update(ctx) { d ->
                d.workflows.removeAll { it.id == wf.id }
            }
            return ToolResult(false, "工作流「${wf.name}」没排上定时：$note，" +
                if (rolled == null)
                    "且回滚没存上，工作流可能还在，去工作流列表删掉它"
                else "未创建")
        }
        return ToolResult(true,
            "工作流「${wf.name}」已创建：" + wf.repeatLabel + " " +
                wf.timeLabel + " 依次执行 " + wf.commands.size + " 条（" +
                wf.commands.joinToString("；") + "），下次 " +
                WorkflowTools.fmtAt(wf.nextAt) +
                (if (note.isNotEmpty()) "。$note" else "") +
                WorkflowTools.notifyWarn(ctx))
    }

    private fun setEnabled(ctx: Context, name: String,
                           enable: Boolean): ToolResult {
        val (found, err) = find(ctx, name)
        val wf = found ?: return ToolResult(false, err)
        if (enable == wf.enabled) return ToolResult(true,
            "工作流「${wf.name}」已经是" + (if (enable) "启用" else "停用") +
                "状态" + if (enable && wf.nextAt > 0)
                    "，下次 " + WorkflowTools.fmtAt(wf.nextAt) else "")
        val now = System.currentTimeMillis()
        val nextAt = when {
            !enable -> 0L
            wf.days.isNotEmpty() -> WorkflowTools.nextOccurrence(
                wf.hour, wf.minute, wf.days, now)
            wf.nextAt > now -> wf.nextAt
            else -> return ToolResult(false,
                "工作流「${wf.name}」是一次性的，原定时间已过，启用不了；" +
                    "重新创建一条，未启用")
        }
        var token = ""
        var changed = false
        val saved = WorkflowPlanStore.update(ctx) { d ->
            token = d.token
            val i = d.workflows.indexOfFirst { it.id == wf.id }
            if (i >= 0) {
                d.workflows[i] =
                    d.workflows[i].copy(enabled = enable, nextAt = nextAt)
                changed = true
            }
        }
        if (saved == null || !changed)
            return ToolResult(false, "没存上或工作流已不存在，未操作，稍后再试")
        return if (enable) {
            val (ok, note) = WorkflowTools.scheduleOne(
                ctx, wf.copy(enabled = true, nextAt = nextAt), token)
            if (ok) ToolResult(true, "工作流「${wf.name}」已启用，下次 " +
                WorkflowTools.fmtAt(nextAt) +
                (if (note.isNotEmpty()) "。$note" else ""))
            else ToolResult(false,
                "工作流「${wf.name}」已启用但定时没排上：$note")
        } else {
            WorkflowTools.cancelAlarm(ctx, wf)
            ToolResult(true, "工作流「${wf.name}」已停用，不会再自动触发")
        }
    }

    private fun delete(ctx: Context, name: String): ToolResult {
        val (found, err) = find(ctx, name)
        val wf = found ?: return ToolResult(false, err)
        var removed = false
        val saved = WorkflowPlanStore.update(ctx) { d ->
            removed = d.workflows.removeAll { it.id == wf.id }
        }
        if (saved == null || !removed)
            return ToolResult(false, "没存上或工作流已不存在，未删除，稍后再试")
        WorkflowTools.cancelAlarm(ctx, wf)
        return ToolResult(true, "工作流「${wf.name}」已删除，定时已取消")
    }

    private fun runNow(ctx: Context, name: String): ToolResult {
        val (found, err) = find(ctx, name)
        val wf = found ?: return ToolResult(false, err)
        val (ok, out) = WorkflowTools.claimAndRun(ctx, wf.id, 0L,
            manual = true)
        return ToolResult(ok, out)
    }
}

/** 长任务计划工具：建计划、步骤推进、完成/取消、进度查询，持久化。 */
class LongPlanTool : Tool {
    override val name = "长任务计划"
    override val nameEn = "long_task_plan"
    override val description =
        "目标/计划长任务：建计划拆步骤，一步步推进到完成或取消，进度随时查。" +
            "text 填完整说法，如「建计划 搬家：打包；找车；退租」" +
            "「查看计划」「计划「搬家」进度」「完成计划「搬家」第1步」" +
            "「给计划「搬家」加一步：买箱子」「完成计划「搬家」」" +
            "「取消计划「搬家」」。步骤用分号隔开。"
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"完整说法，如：建计划 搬家：打包；找车；退租"}},"required":["text"]}"""
    override val risk: Risk get() = Risk.CONFIRM

    private enum class Act { CREATE, LIST, DETAIL, ADVANCE, ADD_STEP,
        COMPLETE, CANCEL, DELETE }
    private data class Parsed(val act: Act, val title: String = "",
        val steps: List<String> = emptyList(), val stepIndex: Int = -1,
        val stepText: String = "", val error: String = "")

    private fun parse(t: String): Parsed? {
        val s = t.trim().trimEnd('。', '！', '!')
        if (s.isEmpty() || s.length > 3000 || DirectRouter.isConceptQuestion(s, listOf("为何", "会不会"))) return null
        if (s in listOf("查看计划", "我的计划", "计划列表", "计划进度",
                "有哪些计划", "查看长任务", "我的长任务", "长任务进度",
                "长任务列表", "查看目标", "我的目标"))
            return Parsed(Act.LIST)
        if (s in listOf("推进计划", "计划下一步完成", "完成计划下一步",
                "完成计划一步"))
            return Parsed(Act.ADVANCE)
        // 加一步：给计划「搬家」加一步：买箱子
        cachedRegexWorkflowTools9.matchEntire(s)?.let { m ->
            return Parsed(Act.ADD_STEP, m.groupValues[1].trim(),
                stepText = m.groupValues[2].trim())
        }
        // 推进：完成计划「搬家」第1步 / 计划「搬家」完成第2步 /
        // 计划「搬家」下一步完成 / 完成计划步骤 搬家 第1步
        cachedRegexWorkflowTools10
            .matchEntire(s)?.let { m ->
                val title = m.groupValues[1].trim()
                // 「完成计划「x」」没带步数是整计划完成，走下面 COMPLETE
                if (m.groupValues[2].isNotEmpty() || "下一步" in s ||
                    "步骤" in s || s.endsWith("一步") || s.startsWith("推进"))
                    return Parsed(Act.ADVANCE, title,
                        stepIndex = stepNo(m.groupValues[2]))
            }
        cachedRegexWorkflowTools11
            .matchEntire(s)?.let { m ->
                return Parsed(Act.ADVANCE, m.groupValues[1].trim(),
                    stepIndex = stepNo(m.groupValues[2]))
            }
        // 整计划完成/取消/删除
        cachedRegexWorkflowTools12.matchEntire(s)?.let { m ->
            return Parsed(when (m.groupValues[1]) {
                "完成" -> Act.COMPLETE
                "取消" -> Act.CANCEL
                else -> Act.DELETE
            }, m.groupValues[2].trim())
        }
        // 详情：查看计划「搬家」/ 计划「搬家」进度
        cachedRegexWorkflowTools13
            .matchEntire(s)?.let { m ->
                return Parsed(Act.DETAIL, m.groupValues[1].trim())
            }
        cachedRegexWorkflowTools14
            .matchEntire(s)?.let { m ->
                return Parsed(Act.DETAIL, m.groupValues[1].trim())
            }
        // 创建：建计划 搬家：打包；找车 / 新建长任务「写书」步骤：大纲；初稿
        cachedRegexWorkflowTools15.matchEntire(s)?.let { m ->
            return parseCreate(m.groupValues[1].trim())
        }
        return null
    }

    private fun stepNo(raw: String): Int {
        if (raw.isEmpty()) return -1
        raw.toIntOrNull()?.let { return it - 1 }
        val digits = mapOf('零' to 0, '一' to 1, '二' to 2, '两' to 2,
            '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7,
            '八' to 8, '九' to 9)
        val n = when {
            raw == "十" -> 10
            raw.startsWith("十") -> 10 + (digits[raw.getOrNull(1)] ?: 0)
            raw.endsWith("十") -> (digits[raw[0]] ?: 0) * 10
            raw.length == 1 -> digits[raw[0]] ?: -1
            else -> -1
        }
        return if (n > 0) n - 1 else -1
    }

    private fun parseCreate(rest: String): Parsed {
        val colon = rest.indexOfFirst { it == '：' || it == ':' }
        if (colon < 0) return Parsed(Act.CREATE, error =
            "没听清步骤。说法：建计划 搬家：打包；找车；退租，未创建")
        var title = rest.substring(0, colon).trim()
            .removeSuffix("步骤").trim()
            .trim('「', '」', '『', '』', '"', '\'', ' ')
        val steps = splitCommands(rest.substring(colon + 1))
        if (title.isEmpty()) title = "长任务"
        if (steps.isEmpty()) return Parsed(Act.CREATE, error =
            "没听清步骤。说法：建计划 搬家：打包；找车；退租，未创建")
        steps.firstOrNull {
            it.length > WorkflowPlanStore.MAX_STEP_CHARS
        }?.let { return Parsed(Act.CREATE, error =
            "有一步太长（" + it.length + " 字，上限 " +
                WorkflowPlanStore.MAX_STEP_CHARS +
                " 字），拆短再说，未创建") }
        if (steps.size > WorkflowPlanStore.MAX_STEPS) return Parsed(
            Act.CREATE, error = "一个计划最多 " +
                WorkflowPlanStore.MAX_STEPS + " 步，这次有 " +
                steps.size + " 步，未创建")
        return Parsed(Act.CREATE, title.take(80), steps)
    }

    override fun match(text: String): Boolean = parse(text) != null

    override fun describe(text: String): String {
        val p = parse(text) ?: return "长任务计划"
        return when (p.act) {
            Act.CREATE -> if (p.error.isNotEmpty()) "建计划（说法不完整）"
                else "建计划「${p.title}」"
            Act.LIST -> "查看计划"
            Act.DETAIL -> "查看计划「${p.title}」进度"
            Act.ADVANCE -> "推进计划「${p.title}」一步"
            Act.ADD_STEP -> "给计划「${p.title}」加一步"
            Act.COMPLETE -> "完成计划「${p.title}」"
            Act.CANCEL -> "取消计划「${p.title}」"
            Act.DELETE -> "删除计划「${p.title}」"
        }
    }

    override fun run(ctx: Context, text: String): ToolResult {
        val p = parse(text) ?: return ToolResult(false,
            "没听清。说法：建计划 搬家：打包；找车；退租 / 查看计划")
        return when (p.act) {
            Act.LIST -> list(ctx)
            Act.CREATE -> create(ctx, p)
            Act.DETAIL -> detail(ctx, p.title)
            Act.ADVANCE -> advance(ctx, p)
            Act.ADD_STEP -> addStep(ctx, p)
            Act.COMPLETE -> finish(ctx, p.title, "DONE")
            Act.CANCEL -> finish(ctx, p.title, "CANCELLED")
            Act.DELETE -> delete(ctx, p.title)
        }
    }

    /** 按标题找计划；没说标题且只有一个活跃计划就用它，多个明说不猜。 */
    private fun find(ctx: Context, title: String,
                     activeOnly: Boolean = false): Pair<LongPlan?, String> {
        val all = WorkflowTools.listPlans(ctx)
            .filter { !activeOnly || it.status == "ACTIVE" }
        if (all.isEmpty()) return null to
            "还没有计划，先说「建计划 搬家：打包；找车；退租」"
        if (title.isBlank()) {
            val active = all.filter { it.status == "ACTIVE" }
            return when {
                active.size == 1 -> active[0] to ""
                active.isEmpty() -> null to "没有进行中的计划"
                else -> null to "有 " + active.size + " 个进行中的计划（" +
                    active.joinToString("、") { it.title } +
                    "），说清是哪个，未操作"
            }
        }
        all.firstOrNull { it.title == title }?.let { return it to "" }
        val partial = if (title.length >= 2)
            all.filter { title in it.title } else emptyList()
        return when {
            partial.size == 1 -> partial[0] to ""
            partial.size > 1 -> null to "「$title」对上多个计划：" +
                partial.joinToString("、") { it.title } + "，说全名，未操作"
            else -> null to "没找到计划「$title」。现有：" +
                all.joinToString("、") { it.title }
        }
    }

    private fun statusLabel(p: LongPlan): String = when (p.status) {
        "DONE" -> "已完成"; "CANCELLED" -> "已取消"; else -> "进行中"
    }

    private fun list(ctx: Context): ToolResult {
        val all = WorkflowTools.listPlans(ctx)
        if (all.isEmpty()) return ToolResult(true,
            "还没有计划。说法：建计划 搬家：打包；找车；退租")
        val body = all.joinToString("\n") { p ->
            "「${p.title}」" + statusLabel(p) + " " + p.progressLabel +
                (p.nextStep?.let { "，下一步：" + it.text } ?: "")
        }
        return ToolResult(true, "计划 " + all.size + " 个：\n" + body)
    }

    private fun detail(ctx: Context, title: String): ToolResult {
        val (found, err) = find(ctx, title)
        val p = found ?: return ToolResult(false, err)
        val steps = p.steps.mapIndexed { i, s ->
            (if (s.done) "✓ " else "○ ") + (i + 1) + ". " + s.text
        }.joinToString("\n")
        return ToolResult(true, "计划「${p.title}」" + statusLabel(p) +
            "，进度 " + p.progressLabel + "\n" + steps +
            (p.nextStep?.let { "\n下一步：" + it.text } ?: ""))
    }

    private fun create(ctx: Context, p: Parsed): ToolResult {
        if (p.error.isNotEmpty()) return ToolResult(false, p.error)
        val now = System.currentTimeMillis()
        var reject = ""
        val saved = WorkflowPlanStore.update(ctx) { d ->
            if (d.plans.any { it.title == p.title && it.status == "ACTIVE" }) {
                reject = "已有进行中的计划叫「${p.title}」，换个名字或先取消，未创建"
                return@update
            }
            // 满了先裁最旧的已结束；全是活跃还满就明说
            while (d.plans.size >= WorkflowPlanStore.MAX_PLANS) {
                val idx = d.plans.indexOfFirst { it.status != "ACTIVE" }
                if (idx < 0) {
                    reject = "计划已满 " + WorkflowPlanStore.MAX_PLANS +
                        " 个且都在进行中，完成或取消一些再建，未创建"
                    return@update
                }
                d.plans.removeAt(idx)
            }
            d.plans += LongPlan(
                "plan_" + UUID.randomUUID().toString().take(12), p.title,
                p.steps.map { PlanStep(it) }, "ACTIVE", now, now, 0L)
        }
        if (saved == null) return ToolResult(false, "计划没存上，未创建，稍后再试")
        if (reject.isNotEmpty()) return ToolResult(false, reject)
        return ToolResult(true, "计划「${p.title}」已创建，共 " +
            p.steps.size + " 步：\n" + p.steps.mapIndexed { i, s ->
                (i + 1).toString() + ". " + s
            }.joinToString("\n") +
            "\n做完一步说「完成计划「${p.title}」第1步」")
    }

    private fun advance(ctx: Context, p: Parsed): ToolResult {
        val (found, err) = find(ctx, p.title, activeOnly = true)
        val plan = found ?: return ToolResult(false, err)
        val idx = if (p.stepIndex >= 0) p.stepIndex
            else plan.steps.indexOfFirst { !it.done }
        if (idx < 0 || idx >= plan.steps.size) return ToolResult(false,
            "计划「${plan.title}」共 " + plan.steps.size +
                " 步，没有第 " + (idx + 1) + " 步，未操作")
        if (plan.steps[idx].done) return ToolResult(true,
            "计划「${plan.title}」第 " + (idx + 1) + " 步「" +
                plan.steps[idx].text + "」已经完成了，进度 " +
                plan.progressLabel)
        val now = System.currentTimeMillis()
        var updated: LongPlan? = null
        val saved = WorkflowPlanStore.update(ctx) { d ->
            val i = d.plans.indexOfFirst { it.id == plan.id }
            if (i < 0) return@update
            val cur = d.plans[i]
            val steps = cur.steps.mapIndexed { j, s ->
                if (j == idx) s.copy(done = true, doneAt = now) else s
            }
            val allDone = steps.all { it.done }
            updated = cur.copy(steps = steps, updatedAt = now,
                status = if (allDone) "DONE" else cur.status,
                finishedAt = if (allDone) now else cur.finishedAt)
            d.plans[i] = updated!!
        }
        if (saved == null || updated == null)
            return ToolResult(false, "进度没存上，未推进，稍后再试")
        val u = updated!!
        return ToolResult(true, "计划「${u.title}」第 " + (idx + 1) +
            " 步「" + u.steps[idx].text + "」完成，进度 " +
            u.progressLabel + when {
                u.status == "DONE" -> "，全部完成，计划已闭环"
                u.nextStep != null -> "，下一步：" + u.nextStep!!.text
                else -> ""
            })
    }

    private fun addStep(ctx: Context, p: Parsed): ToolResult {
        if (p.stepText.isBlank())
            return ToolResult(false, "没听清要加什么步骤，未添加")
        if (p.stepText.length > WorkflowPlanStore.MAX_STEP_CHARS)
            return ToolResult(false, "这一步太长（" + p.stepText.length +
                " 字，上限 " + WorkflowPlanStore.MAX_STEP_CHARS +
                " 字），拆短再说，未添加")
        val (found, err) = find(ctx, p.title, activeOnly = true)
        val plan = found ?: return ToolResult(false, err)
        if (plan.steps.size >= WorkflowPlanStore.MAX_STEPS)
            return ToolResult(false, "计划「${plan.title}」已满 " +
                WorkflowPlanStore.MAX_STEPS + " 步，未添加")
        val now = System.currentTimeMillis()
        var updated: LongPlan? = null
        val saved = WorkflowPlanStore.update(ctx) { d ->
            val i = d.plans.indexOfFirst { it.id == plan.id }
            if (i >= 0) {
                updated = d.plans[i].copy(
                    steps = d.plans[i].steps + PlanStep(p.stepText),
                    updatedAt = now)
                d.plans[i] = updated!!
            }
        }
        val u = updated
        if (saved == null || u == null)
            return ToolResult(false, "没存上或计划已不存在，未添加，稍后再试")
        return ToolResult(true, "已给计划「${u.title}」加一步：「" +
            p.stepText + "」，共 " + u.steps.size + " 步，进度 " +
            u.progressLabel)
    }

    private fun finish(ctx: Context, title: String,
                       status: String): ToolResult {
        val (found, err) = find(ctx, title)
        val plan = found ?: return ToolResult(false, err)
        if (plan.status != "ACTIVE") return ToolResult(true,
            "计划「${plan.title}」已经是" + statusLabel(plan) + "状态")
        if (status == "DONE" && plan.nextStep != null)
            return ToolResult(false, "计划「${plan.title}」还有 " +
                (plan.steps.size - plan.doneCount) + " 步没做（下一步：" +
                plan.nextStep!!.text + "），没假装完成；" +
                "做完再说完成，或说「取消计划「${plan.title}」」")
        val now = System.currentTimeMillis()
        var changed = false
        val saved = WorkflowPlanStore.update(ctx) { d ->
            val i = d.plans.indexOfFirst { it.id == plan.id }
            if (i >= 0) {
                d.plans[i] = d.plans[i].copy(
                    status = status, updatedAt = now, finishedAt = now)
                changed = true
            }
        }
        if (saved == null || !changed)
            return ToolResult(false, "没存上或计划已不存在，未操作，稍后再试")
        return ToolResult(true, if (status == "DONE")
            "计划「${plan.title}」已完成，进度 " + plan.progressLabel
        else "计划「${plan.title}」已取消，进度停在 " + plan.progressLabel)
    }

    private fun delete(ctx: Context, title: String): ToolResult {
        val (found, err) = find(ctx, title)
        val plan = found ?: return ToolResult(false, err)
        var removed = false
        val saved = WorkflowPlanStore.update(ctx) { d ->
            removed = d.plans.removeAll { it.id == plan.id }
        }
        if (saved == null || !removed)
            return ToolResult(false, "没存上或计划已不存在，未删除，稍后再试")
        return ToolResult(true, "计划「${plan.title}」已删除")
    }
}

/**
 * 工作流到点接收器。manifest 注册（集成方加）：
 * <receiver android:name=".tools.WorkflowReceiver" android:exported="false"/>
 * 全名 com.xlm.aperiolite.tools.WorkflowReceiver。
 * 带本机令牌校验，别的程序伪造广播也触发不了。
 */
class WorkflowReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        ServiceGuard.guardUnit("WorkflowReceiver") {
            onReceiveInner(ctx, intent)
        }
    }

    private fun onReceiveInner(ctx: Context, intent: Intent) {
        val id = intent.getStringExtra("workflow_id") ?: return
        val scheduledAt = intent.getLongExtra("scheduled_at", 0L)
        val token = intent.getStringExtra("token") ?: return
        val app = ctx.applicationContext
        // 先 goAsync 再验令牌：验令牌要读盘（WorkflowPlanStore.load），
        // 以前在主线程广播回调里同步读，慢盘/坏文件既拖广播超时
        // 又能直接崩；现在读盘+校验全挪后台，广播先异步放行
        val finisher = goAsync().onceFinisher()
        val launched = AppExecutors.launch("workflow-receiver") {
            try {
                if (token != WorkflowPlanStore.load(app).token) {
                    // 令牌不对只记类型不记令牌本身，伪造广播不执行
                    AppLog.log("工作流", "定时触发令牌不对，未执行")
                    return@launch
                }
                WorkflowTools.claimAndRun(app, id, scheduledAt, manual = false)
            } catch (e: Exception) {
                AppLog.log("工作流", "定时触发执行失败：" +
                    e.javaClass.simpleName)
            } finally {
                finisher.finish()
            }
        }
        if (!launched) {
            AppLog.log("工作流",
                "定时触发未执行：后台队列满被拒绝")
            finisher.finish()
        }
    }
}

/**
 * 开机/覆盖安装后恢复工作流排期并处理错过。manifest 注册（集成方加）：
 * <receiver android:name=".tools.WorkflowBootReceiver" android:exported="true">
 *   <intent-filter>
 *     <action android:name="android.intent.action.BOOT_COMPLETED"/>
 *     <action android:name="android.intent.action.QUICKBOOT_POWERON"/>
 *     <action android:name="android.intent.action.MY_PACKAGE_REPLACED"/>
 *   </intent-filter>
 * </receiver>
 * 全名 com.xlm.aperiolite.tools.WorkflowBootReceiver。
 * （RECEIVE_BOOT_COMPLETED 权限清单里已有。）
 */
class WorkflowBootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        ServiceGuard.guardUnit("WorkflowBootReceiver") {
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
        val launched = AppExecutors.launch("workflow-boot") {
            try {
                WorkflowTools.rescheduleAllBlocking(app)
            } catch (e: Exception) {
                AppLog.log("工作流", "开机恢复排期失败：" +
                    e.javaClass.simpleName)
            } finally {
                finisher.finish()
            }
        }
        if (!launched) {
            AppLog.log("工作流",
                "开机恢复排期未执行：后台队列满被拒绝")
            finisher.finish()
        }
    }
}
