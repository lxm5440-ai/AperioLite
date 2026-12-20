package com.xlm.aperiolite.tools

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
* 工具熔断：同一工具连续失败 3 次，30 秒内再来明说未执行，
* 不让坏插件反复卡队列、污染上下文。成功即清零；只读工具
* 不熔断（查不到再查无害）；熔断到期自动恢复，不停用插件、
* 不改用户开关。进程内有效。
*/
object ToolCircuitBreaker {
const val MAX_CONSECUTIVE_FAILS = 3
const val OPEN_MS = 30_000L
/** 失败记录保鲜期：超过没再失败就当没发生过，条目可清、
* 旧账不与新失败累计熔断（以前 fails 永不清零到可清理
* 状态，清理条件 fails==0 永远不成立，表只进不出）。 */
const val STALE_MS = 30 * 60_000L

private class Entry(var fails: Int, var openUntil: Long,
var lastFailAt: Long)
private val entries = HashMap<String, Entry>()

/** 还熔断多少秒；0 = 没熔断。 */
@Synchronized
fun openSecondsLeft(nameEn: String,
now: Long = System.currentTimeMillis()): Long {
val e = entries[nameEn]?: return 0
if (now >= e.openUntil) return 0
return ((e.openUntil - now) / 1000).coerceAtLeast(1)
}

@Synchronized
fun record(nameEn: String, ok: Boolean, readOnly: Boolean,
now: Long = System.currentTimeMillis()) {
if (readOnly) return
if (ok) { entries.remove(nameEn); return}
val e = entries.getOrPut(nameEn) { Entry(0, 0, now)}
if (now >= e.openUntil && e.openUntil > 0) e.fails = 0
// 上次失败已过期（且不在熔断中）：重新计数，不拿旧账
// 一击熔断；时钟回拨 now<lastFailAt 时不误清
if (now >= e.openUntil && now - e.lastFailAt > STALE_MS)
e.fails = 0
e.fails++
e.lastFailAt = now
if (e.fails >= MAX_CONSECUTIVE_FAILS)
e.openUntil = now + OPEN_MS
if (entries.size > 300) entries.entries.removeAll {
now >= it.value.openUntil &&
now - it.value.lastFailAt > STALE_MS
}
}

/** 测试/重置用。 */
@Synchronized
fun clear() = entries.clear()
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
const val DEFAULT_LIMIT = 8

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
val usable = tools.filter {
val t = it.safe()
t.risk!= Risk.BLOCK && t.available()
}
val cap = limit.coerceIn(3, 16)
if (usable.size <= cap || userText.isBlank())
return Selection(usable, false, 0)
val userGrams = grams(userText)
val scored = usable.map { it to score(userGrams, it)}
.sortedByDescending { it.second}
val top = scored.firstOrNull()?.second?: 0
if (top < CONFIDENT_SCORE)
return Selection(usable, false, top)
val picked = scored.filter { it.second > 0}
.take(cap).map { it.first}
// 候选太少（<3）说明匹配面窄，补核心工具保底，
// 模型至少有常用工具可选，不被迫误报办不了
val filled = if (picked.size >= 3) picked else {
val rest = usable.filter { it!in picked}
.sortedBy { ToolTiers.tierOf(it).ordinal}
(picked + rest).take(3)
}
return Selection(filled, true, top)
}
}
