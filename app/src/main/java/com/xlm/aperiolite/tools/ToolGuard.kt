package com.xlm.aperiolite.tools

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexToolGuard1 by lazy { Regex(""""submit"\s*:\s*true""") }

/**
* 第一批地基（2026-12-20 Gemini 审查采纳，本地攒批未构建）：
* 工具分级、风险分级、熔断、候选筛选的纯逻辑。
* 规矩不放宽：插件全留、不擅自停用、开关不动；免确认仅支付
* 确认、系统破坏性拒绝；筛选只决定「这轮给模型看哪几个」，
* 不决定工具能不能用——没把握时保留全量，不把能办的事筛没。
*/

/** 工具分级：只用于路由排序与候选筛选，不用于停用插件。 */
enum class ToolTier { L0, L1, L2}

/** 风险分级：代码层判定，不靠模型自觉。 */
enum class ToolRiskLevel { READ, UI_NAV, MUTATE, DANGER}

object ToolTiers {
// L0 核心高频：日常办事最常用，候选筛选时优先保留
// 名字必须是真实 nameEn（审计 2026-12-21 清死名字：battery/
// weather/news/code_plugin/workflow/unpack_view 都不存在，
// 天气是已删功能不复活；代码插件真实名是 script_<哈希>）
private val L0 = setOf(
"open_app", "web_search", "screen", "datetime", "system_status",
"set_reminder", "flashlight", "volume", "capability_list",
"find_file", "list_files", "read_file", "delete_files",
"generate_image", "generate_video", "translate_text",
"app_operate", "screen_elements", "nearby_poi", "train_12306")
// L2 低频/专业：不进默认候选，但用户点名或全量路照常可用
private val L2_PREFIX = listOf("pc_", "mcp_", "browser_", "script_")
private val L2 = setOf(
"terminal", "terminal_session", "root_cmd", "shizuku_cmd",
"workflow_manage", "workflow_io", "ssh_remote", "linux_env",
"archive_inspect", "userscript_manage", "http_tools")

fun tierOf(nameEn: String): ToolTier = when {
nameEn in L0 -> ToolTier.L0
nameEn in L2 || L2_PREFIX.any { nameEn.startsWith(it)} ->
ToolTier.L2
else -> ToolTier.L1
}

fun tierOf(tool: Tool): ToolTier = tierOf(tool.safe().nameEn)
}

object ToolRiskLevels {
private val NAV_HINTS = listOf(
"open_app", "app_operate", "ui_operate", "screen_elements",
"navigate", "browser_open", "browser_click", "browser_hover",
"browser_scroll", "browser_press", "pc_mouse", "pc_type_text")
private val DANGER_HINTS = listOf(
"terminal", "root_cmd", "shizuku_cmd", "uninstall",
"shutdown", "reboot", "factory", "wipe", "format",
"linux_env", "ssh_remote", "script_", "app_manager",
"browser_eval", "userscript")
private val MUTATE_HINTS = listOf(
"delete", "move", "copy", "write", "edit", "send",
"sms", "dial", "install", "set_", "create", "save",
"upload", "download", "generate_", "manage", "import",
"export", "branch", "rename", "_io", "habit", "ledger",
"quick_note", "todo", "bookmarks", "countdown", "pomodoro",
"proactive", "capture_privacy", "per_app_notes", "agent_mode",
"context_limiter", "coding_suite", "goal_plan", "custom_prompt",
"workspace_bind", "chat_manage", "memory_tools", "change_review",
"project_memory", "app_snapshot_watch", "checkpoint_undo",
"engine_control", "dnd_bluetooth", "bluetooth_manage",
"system_setting", "clipboard_write", "screenshot_save")

/**
* 风险判定：禁止级恒 DANGER；只读 SAFE 且名字无写动作恒
* READ；界面导航 UI_NAV；其余写动作 MUTATE，命令/卸载/
* 关机类 DANGER。判定只分级留痕，闸门仍按用户规矩：
* 支付确认、禁止拒绝、其余直接执行。
*/
fun levelOf(tool: Tool, arg: String = ""): ToolRiskLevel {
val t = tool.safe()
val n = t.nameEn.lowercase()
if (t.risk == Risk.BLOCK) return ToolRiskLevel.DANGER
if (DANGER_HINTS.any { it in n}) return ToolRiskLevel.DANGER
if (NAV_HINTS.any { n == it || n.startsWith(it)})
return ToolRiskLevel.UI_NAV
if (t.risk == Risk.SAFE &&
MUTATE_HINTS.none { it in n}) return ToolRiskLevel.READ
return ToolRiskLevel.MUTATE
}
}

/**
* 双层路由第一层：本地按名字/说明与用户原话的词面重合打分，
* 筛出 Top N 候选给模型。只在有把握（最高分达阈值）时收窄；
* 没把握返回全量——宁可多带工具，也不能把能办的事筛没、
* 让模型误报没有工具。直达路由在更前面已处理固定指令，
* 这里只管模型清单大小。
*/
object ToolCandidateSelector {
const val CONFIDENT_SCORE = 4
const val DEFAULT_LIMIT = Int.MAX_VALUE

private val SPLIT_RE = Regex("[\\s，。！？、；：,.!?;:'\"“”‘’~～…·\\-—_()（）\\[\\]/]+")
private val NON_ALNUM_RE = Regex("[^a-z0-9]+")

/** 中文二字组 + 英文词，词面重合打分用。 */
internal fun grams(text: String): Set<String> {
val out = HashSet<String>()
val lower = text.lowercase()
for (part in lower.split(SPLIT_RE)) {
if (part.isEmpty()) continue
if (part.all { it.code < 0x2E80}) {
if (part.length >= 2) out += part
} else {
val cjk = part.filter { it.code >= 0x2E80}
if (cjk.length == 1) out += cjk
for (i in 0 until cjk.length - 1)
out += cjk.substring(i, i + 2)
// 中英混排里的英文段也收
part.split(NON_ALNUM_RE).forEach {
if (it.length >= 2) out += it
}
}
}
return out
}

internal fun score(userText: String, tool: Tool): Int =
score(grams(userText), tool)

/** userGrams 由调用方算一次传入：select 对每个工具打分时
* 不再把用户原话重复分词 N 遍（工具越多浪费越大）。 */
internal fun score(userGrams: Set<String>, tool: Tool): Int {
val t = tool.safe()
if (userGrams.isEmpty()) return 0
var s = 0
// 名字命中权重最高，说明命中次之，英文名分词命中再次
val nameGrams = grams(t.name)
s += userGrams.intersect(nameGrams).size * 3
val descGrams = grams(t.description.take(200))
s += userGrams.intersect(descGrams).size
val enParts = t.nameEn.lowercase().split("_")
.filter { it.length >= 3}.toSet()
s += userGrams.intersect(enParts).size * 2
// 分级微调：同分时核心优先、低频靠后，不改有无把握
s += when (ToolTiers.tierOf(t)) {
ToolTier.L0 -> 1
ToolTier.L1 -> 0
ToolTier.L2 -> -1
}
return s
}

data class Selection(
val tools: List<Tool>,
/** true = 已收窄到候选；false = 没把握保留全量。 */
val narrowed: Boolean,
val topScore: Int
)

fun select(userText: String, tools: List<Tool>,
limit: Int = DEFAULT_LIMIT): Selection {
// 删限制（用户定死：规则不限制模型发挥）：不再按
// 词面分数把工具筛到 8 个，模型看不到的工具等于
// 没有。只排序不筛选——相关排前面、实时保底最前、
// 核心优先；limit 参数保留兼容旧调用，不再截断。
// 禁止级（毁系统）仍不给模型，其余可用全给。
val usable = tools.filter {
val t = it.safe()
t.risk != Risk.BLOCK && t.available()
}
if (usable.isEmpty() || userText.isBlank())
return Selection(usable, false, 0)
val userGrams = grams(userText)
val scored = usable.map { it to score(userGrams, it)}
.sortedByDescending { it.second}
val top = scored.firstOrNull()?.second ?: 0
val floor = com.xlm.aperiolite.core.RealtimeFacts
.shortlistFloorNames(userText)
.mapNotNull { n -> usable.firstOrNull { it.nameEn == n } }
val ranked = (floor + scored.map { it.first })
.distinctBy { it.nameEn }
return Selection(ranked, false, top)
}
}

/**
 * 注入触发确认（2026-12-21 用户拍板窄例外）：外部内容（网页/
 * 屏幕/文件/MCP 返回）触发的发送、删除先确认；用户本人指令
 * 仍直接执行。来源追踪做法：外部读取类工具真执行成功后打
 * 污染标记（10 分钟），标记期内模型队列里的发送/删除类工具
 * 走确认暂停，除非用户原话开头就是明确的发送/删除指令。
 * 直达路由（用户原话匹配工具）不进队列、不受影响；
 * Muse 直控（ApCommand）是用户授权通道，不在此列。
 * 残留：用户粘贴的外部文本里带发送/删除指令、且模型隔了
 * 10 分钟以上才动手，标记已过期——确认卡文案明说来源，
 * 其余靠支付确认/破坏性拒绝兜底，不假装全覆盖。
 */
object ExternalTaint {
    const val TAINT_MS = 10 * 60_000L
    @Volatile private var markedAt = 0L
    @Volatile private var sourceTool = ""

    /** 外部读取类工具：结果里带网页/屏幕/文件等外部内容。 */
    fun isExternalRead(nameEn: String): Boolean {
        val n = nameEn.lowercase()
        return n in setOf("screen", "screen_elements", "screenshot",
            "screenshot_save", "read_file", "web_search",
            "workspace_files", "read_url", "github_query",
            "clipboard_read", "terminal", "app_operate",
            "ui_operate") ||
            n.startsWith("pc_") ||
            n.startsWith("browser_") || n.startsWith("mcp_") ||
            n.startsWith("http_") || n.startsWith("search_")
    }

    /** 发送/删除类：名字带 delete/remove/send，或管理类工具参数里明说删/发。 */
    fun isSendOrDelete(nameEn: String, arg: String = ""): Boolean {
        val n = nameEn.lowercase()
        if (n == "sms_compose") return false // 只打开编辑框，不发送
        if (listOf("delete", "remove", "send").any { it in n }) return true
        if (n in setOf("app_operate", "ui_operate", "browser_click",
                "pc_type_text", "terminal", "root_cmd") &&
            listOf("删除", "发送", "发给", "rm ", "rm -").any {
                it in arg }) return true
        // 填表直接提交等于发送：外部内容触发时先确认，
        // 用户自己说提交的走 userAskedSendOrDelete 豁免
        if (n in setOf("browser_fill", "browser_steps") &&
            (cachedRegexToolGuard1
                .containsMatchIn(arg.lowercase()) ||
                listOf("发送", "提交").any { it in arg }))
            return true
        if (n.startsWith("script_") &&
            listOf("删除", "发送").any { it in arg }) return true
        if (n in setOf("sms", "share_text", "share_file")) return true
        if ((n.endsWith("_manage") || n.endsWith("_io") ||
                n.endsWith("_ops") || n == "memory_tools" ||
                n == "chat_manage") &&
            listOf("删除", "删掉", "发送", "发给").any { it in arg })
            return true
        return false
    }

    /**
     * 用户原话前段就是明确发送/删除指令才算本人指令豁免
     * （「删除X」「把X删了」都算）；粘贴长文本中后段出现的
     * 删/发不算。疑问/否定不豁免。直达路由多工具也走队列，
     * 这条豁免保证用户本人指令不被注入确认误拦。
     */
    fun userAskedSendOrDelete(userText: String): Boolean {
        val head = userText.trim().take(80)
        if (listOf("不要", "别删", "别发", "不用", "为什么", "怎么",
                "如何").any { it in head }) return false
        return listOf("删除", "删掉", "删了", "清理", "清除",
            "移除", "去掉", "发送", "发给", "发微信", "发消息",
            "发短信", "发邮件", "转发", "分享", "提交",
            "发出去", "删").any { it in head }
    }

    fun mark(nameEn: String, now: Long = System.currentTimeMillis()) {
        if (!isExternalRead(nameEn)) return
        markedAt = now
        sourceTool = nameEn
    }

    fun active(now: Long = System.currentTimeMillis()): Boolean =
        markedAt > 0 && now - markedAt in 0..TAINT_MS

    fun source(): String = sourceTool

    /** 测试/重置用。 */
    fun clear() { markedAt = 0L; sourceTool = "" }

    /** 队列闸门判定：污染期内 + 发送/删除 + 非用户本人指令 = 要确认。 */
    fun needsConfirm(nameEn: String, arg: String, userText: String,
                     tainted: Boolean): Boolean =
        tainted && isSendOrDelete(nameEn, arg) &&
            !userAskedSendOrDelete(userText)
}
