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
 * 走确认暂停，除非用户本人要办这件事。
 * 直达路由（用户原话匹配工具）不进队列、不受影响；
 * Muse 直控（ApCommand）是用户授权通道，不在此列。
 * 残留：用户粘贴的外部文本里带发送/删除指令、且模型隔了
 * 10 分钟以上才动手，标记已过期——确认卡文案明说来源，
 * 其余靠支付确认/破坏性拒绝兜底，不假装全覆盖。
 *
 * 2026-12-24 真机「一直弹」修：污染标记是全局 10 分钟，
 * agent loop 里先扫文件再删、每轮重调删除，旧判定只看本轮
 * 原话前 80 字有没有删/发字——用户中途补充「保留每个应用
 * 最新版」、追问「继续」这类承接句不带删字就每轮弹，点过
 * 确认也不记、下一轮还弹。改三处，用户自己的指令不弹：
 * 1) 意图承接：用户明确说过删/发（分开记）后 30 分钟内，
 *    补充/追问/肯定短句承接同一件，同类动作免弹；换新任务
 *    的完整句、疑问句不承接，删的意图不豁免发送反之亦然。
 * 2) 确认记忆：用户亲手确认过的工具，10 分钟内同工具的
 *    发送/删除不再弹（同一任务 loop 每轮重调只弹一次）。
 * 3) 否定/疑问判定改准：「不要保留旧的删掉」不算否定删除，
 *    「怎么删不掉帮我删了」不算纯疑问；纯问「怎么删除」
 *    仍不豁免。删除/发送工具本身不再冒充外部读取打标记。
 */
object ExternalTaint {
    const val TAINT_MS = 10 * 60_000L
    const val INTENT_MS = 30 * 60_000L
    const val APPROVE_MS = 30 * 60_000L
    const val DECLINE_MS = 30 * 60_000L
    @Volatile private var markedAt = 0L
    @Volatile private var sourceTool = ""
    @Volatile private var deleteIntentAt = 0L
    @Volatile private var sendIntentAt = 0L
    private val approvedTools = HashMap<String, Long>()
    private val approvedKinds = HashMap<String, Long>()
    private val declinedTools = HashMap<String, Long>()
    private val declinedKinds = HashMap<String, Long>()
    @Volatile private var lastNoteText = ""
    @Volatile private var lastNoteAt = 0L

    /** 外部读取类工具：结果里带网页/屏幕/文件等外部内容。 */
    fun isExternalRead(nameEn: String): Boolean {
        val n = nameEn.lowercase()
        // 删除/发送工具本身不是外部读取：pc_delete_file 曾因
        // pc_ 前缀给自己打污染标记，后面的删除全被弹确认
        if (listOf("delete", "remove", "send").any { it in n })
            return false
        // 只列文件名/元数据的工具不算外部内容（评审核实：
        // 列文件误标污染，列完apk再删就弹确认）。文件名
        // 本身不是能带偏模型的指令内容，读文件内容才算
        if (n in setOf("list_files", "find_file", "file_info",
                "file_hash", "workspace_files", "check_app",
                "system_status", "datetime", "capability_list") ||
            listOf("list_files", "find_file", "file_info")
                .any { n.endsWith(it) })
            return false
        return n in setOf("screen", "screen_elements", "screenshot",
            "screenshot_save", "read_file", "web_search",
            "read_url", "github_query",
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

    private val DELETE_WORDS = listOf("删除", "删掉", "删了",
        "清理", "清除", "清掉", "清了", "移除", "去掉",
        "处理掉", "扔掉", "扔了", "丢掉", "不要了",
        "只留最新", "只留", "清一下", "腾点空间",
        "腾空间", "删")
    private val SEND_WORDS = listOf("发送", "发给", "发微信",
        "发消息", "发短信", "发邮件", "转发", "分享", "提交",
        "发出去", "告诉", "通知", "回复", "转告", "发个",
        "发条", "发一")
    private val DELETE_NEGATED = listOf("不要删", "别删",
        "不用删", "不要删除", "别删除", "不要清理", "别清理",
        "不要清除", "别清除", "不要移除", "别移除")
    private val SEND_NEGATED = listOf("不要发", "别发",
        "不用发", "不要发送", "别发送", "不要分享", "别分享",
        "不要回复", "别回复", "不要通知", "别通知")
    private val IMPERATIVE_HINTS = listOf("帮我", "请帮",
        "直接", "全部", "给我删", "给我发", "麻烦", "都删",
        "都发", "一起删", "一起发")

    /**
     * 用户原话前段明确要办的动作种类（"delete"/"send"，
     * 可同时有）；粘贴长文本中后段出现的删/发不算。
     * 否定只否定它管的那个动作（「不要保留旧的删掉」仍是
     * 删除指令）；纯疑问（「怎么删除文件」）不算指令，带
     * 明确祈使的疑问（「怎么删不掉帮我删了」「删除全部
     * 行吗」）算。直达多工具也走队列，这条保证本人指令
     * 不被注入确认误拦。
     */
    fun userAskedKinds(userText: String): Set<String> {
        val trimmed = userText.trim()
        // 本人长指令（<=300字）整句认删/发意图，不因
        // 删字在80字后误弹；超长粘贴只认前80字防外部文本冒充
        val head = if (trimmed.length <= 300) trimmed
            else trimmed.take(80)
        if (head.isEmpty()) return emptySet()
        // 分句判定（审计：否定/疑问只管本分句）：
        // 「不要删新的，旧的删掉」「别删最新版，其他删掉」
        // 是删除指令；「怎么删除文件」纯疑问不是；
        // 「可以把旧的删掉吗」带祈使的疑问是
        val clauses = head.split(
            Regex("[，。；;、\n]+")).filter { it.isNotBlank() }
        val kinds = HashSet<String>()
        for (clause in clauses) {
            val question = listOf("怎么", "如何", "为什么",
                "能不能", "可以吗", "行吗", "吗？", "吗?",
                "？", "?").any { it in clause }
            val imperative = IMPERATIVE_HINTS.any {
                it in clause } ||
                listOf("删掉吧", "删吧", "清了吧", "发吧",
                    "可以把", "把旧", "把全部", "把这些")
                    .any { it in clause }
            if (question && !imperative) continue
            if (DELETE_WORDS.any { it in clause } &&
                DELETE_NEGATED.none { it in clause })
                kinds += "delete"
            if (SEND_WORDS.any { it in clause } &&
                SEND_NEGATED.none { it in clause })
                kinds += "send"
        }
        return kinds
    }

    fun userAskedSendOrDelete(userText: String): Boolean =
        userAskedKinds(userText).isNotEmpty()

    /** 记用户本轮明确意图（队列闸门每件都过一遍时调用）。 */
    fun noteUserIntent(userText: String,
                       now: Long = System.currentTimeMillis()) {
        val kinds = userAskedKinds(userText)
        // 同一原话在loop每轮重复记意图，不算用户重新
        // 指令：不解除取消/熔断（否则取消后模型重试
        // 又执行、失败熔断永不触发）。换了说法或隔
        // 60秒重发才算新指令解除
        val freshTurn = userText.trim() != lastNoteText ||
            now - lastNoteAt > 60_000L
        lastNoteText = userText.trim(); lastNoteAt = now
        if ("delete" in kinds) {
            deleteIntentAt = now
            if (freshTurn) {
                synchronized(declinedTools) {
                    declinedKinds.remove("delete")
                    declinedTools.keys.removeAll { n ->
                        ExternalTaint.actionKind(n) ==
                            "delete" } }
                ToolFailureBreaker.clearKind("delete")
            }
        }
        if ("send" in kinds) {
            sendIntentAt = now
            if (freshTurn) {
                synchronized(declinedTools) {
                    declinedKinds.remove("send")
                    declinedTools.keys.removeAll { n ->
                        ExternalTaint.actionKind(n) ==
                            "send" } }
                ToolFailureBreaker.clearKind("send")
            }
        }
        // 承接句续命意图：长任务loop里补充/继续不断链，
        // 不因意图30分钟过期中途又弹确认
        if (kinds.isEmpty() && isFollowUpText(userText)) {
            if (deleteIntentAt > 0 &&
                now - deleteIntentAt in 0..INTENT_MS)
                deleteIntentAt = now
            if (sendIntentAt > 0 &&
                now - sendIntentAt in 0..INTENT_MS)
                sendIntentAt = now
        }
    }

    /** 动作种类：删除类 / 发送类 / 都不是。 */
    fun actionKind(nameEn: String, arg: String = ""): String? {
        if (!isSendOrDelete(nameEn, arg)) return null
        val n = nameEn.lowercase()
        if (listOf("delete", "remove").any { it in n }) return "delete"
        if (listOf("send", "sms", "share").any { it in n })
            return "send"
        // 管理/界面类靠参数定性：参数明说删优先于发
        if (listOf("删除", "删掉", "rm ", "rm -").any { it in arg })
            return "delete"
        return "send"
    }

    /**
     * 承接句形状：补充/追问/肯定短句（「继续」「保留每个
     * 应用最新版」「剩下的也处理」「好」）。完整新任务句、
     * 疑问句、否定句不算承接。长度封顶防粘贴长文本冒充。
     */
    fun isFollowUpText(userText: String): Boolean {
        val t = userText.trim()
        if (t.isEmpty() || t.length > 80) return false
        if (listOf("怎么", "如何", "为什么", "？", "?",
                "不要删", "别删", "不要发", "别发")
                .any { it in t }) return false
        val clean = t.trim('。', '！', '!', '，', ',', '、', ' ')
        if (clean in setOf("好", "好的", "嗯", "对", "是的",
                "确认", "确认执行", "执行", "执行吧", "可以",
                "行", "没问题", "继续", "接着", "继续吧",
                "接着办", "就这样", "全部", "都办", "一起"))
            return true
        return listOf("继续", "接着", "剩下的", "其他", "保留",
            "只留", "除了", "第二个", "第三个", "这个也",
            "那个也", "同样", "照样", "一起办", "都处理",
            "全都", "所有的", "最新版", "旧包", "旧的",
            "就这些", "这些都", "按刚才", "照刚才",
            "刚才说的", "上面说的", "apk", "APK").any { it in t }
    }

    /** 用户亲手确认过：同工具+同类动作30分钟内不再弹。
     *  loop里模型换工具办同一件删除（delete_files→终端rm）
     *  也不重复弹；删的确认不放行发送反之亦然。 */
    fun approveTool(nameEn: String, arg: String = "",
                    now: Long = System.currentTimeMillis()) {
        synchronized(approvedTools) {
            approvedTools[nameEn.lowercase()] = now
            actionKind(nameEn, arg)?.let {
                approvedKinds[it] = now
                declinedKinds.remove(it)
            }
            declinedTools.remove(nameEn.lowercase())
        }
    }

    private fun approvedFresh(nameEn: String, arg: String,
                              now: Long): Boolean =
        synchronized(approvedTools) {
            val at = approvedTools[nameEn.lowercase()] ?: 0L
            if (at > 0 && now - at in 0..APPROVE_MS)
                return@synchronized true
            val kind = actionKind(nameEn, arg)
            val kat = kind?.let { approvedKinds[it] } ?: 0L
            kat > 0 && now - kat in 0..APPROVE_MS
        }

    /** 用户取消/超时拒绝了确认：同类动作30分钟内不再弹、
     *  也不执行（模型loop重试不再把人困在确认里，
     *  2026-12-24真机取消后模型重试又弹循环）。
     *  用户重新明确说删/发（noteUserIntent）即解除。 */
    fun declineTool(nameEn: String, arg: String = "",
                    now: Long = System.currentTimeMillis()) {
        synchronized(approvedTools) {
            declinedTools[nameEn.lowercase()] = now
            actionKind(nameEn, arg)?.let {
                declinedKinds[it] = now }
        }
    }

    fun isDeclined(nameEn: String, arg: String,
                   userText: String,
                   now: Long = System.currentTimeMillis()):
            Boolean {
        if (!isSendOrDelete(nameEn, arg)) return false
        // 本人重新明确指令优先于旧取消
        if (userOwnsAction(nameEn, arg, userText, now))
            return false
        return synchronized(approvedTools) {
            val at = declinedTools[nameEn.lowercase()] ?: 0L
            if (at > 0 && now - at in 0..DECLINE_MS)
                return@synchronized true
            val kind = actionKind(nameEn, arg)
            val kat = kind?.let { declinedKinds[it] } ?: 0L
            kat > 0 && now - kat in 0..DECLINE_MS
        }
    }

    /**
     * 本人指令豁免：本轮原话明确要办同类动作，或承接句
     * 承接 30 分钟内明确说过的同类意图。删意图不豁免
     * 发送、发意图不豁免删除。
     */
    fun userOwnsAction(nameEn: String, arg: String,
                       userText: String,
                       now: Long = System.currentTimeMillis()):
            Boolean {
        val kind = actionKind(nameEn, arg) ?: return false
        if (kind in userAskedKinds(userText)) return true
        if (!isFollowUpText(userText)) return false
        val intentAt = if (kind == "delete") deleteIntentAt
            else sendIntentAt
        return intentAt > 0 && now - intentAt in 0..INTENT_MS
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
    fun clear() {
        markedAt = 0L; sourceTool = ""
        deleteIntentAt = 0L; sendIntentAt = 0L
        synchronized(approvedTools) { approvedTools.clear();
            approvedKinds.clear(); declinedTools.clear();
            declinedKinds.clear() }
        lastNoteText = ""; lastNoteAt = 0L
        ToolFailureBreaker.clear()
    }

    /**
     * 队列闸门判定：污染期内 + 发送/删除 + 非用户本人指令
     * + 没亲手确认过同工具 = 要确认。真外部注入（用户没
     * 说过删/发、也不是承接句、没确认过）照样弹。
     */
    fun needsConfirm(nameEn: String, arg: String, userText: String,
                     tainted: Boolean,
                     now: Long = System.currentTimeMillis()):
            Boolean =
        tainted && isSendOrDelete(nameEn, arg) &&
            !approvedFresh(nameEn, arg, now) &&
            !isDeclined(nameEn, arg, userText, now) &&
            !userOwnsAction(nameEn, arg, userText, now)
}

/**
 * 同工具失败熔断（2026-12-24 评审核实并入）：同一工具
 * 同一类调用（参数归一后相同，换说法算同一件）连续失败
 * 2 次后，第 3 次不再真执行也不弹确认，直接明说停下
 * 换方法——防 agent loop 换说法反复调同一工具绕圈
 * （删文件没扫完失败→换说法重调→再失败…）。
 * 成功清账；用户重新明确说删/发清对应类熔断；
 * 不同参数办不同事不误拦（签名不同）。
 */
object ToolFailureBreaker {
    const val MAX_CONSECUTIVE_FAILURES = 2
    const val BREAKER_MS = 30 * 60_000L
    private val failures = HashMap<String, Pair<Int, Long>>()

    private fun key(nameEn: String, arg: String): String =
        nameEn.lowercase() + "\u0002" + arg

    /** 已熔断（连续失败>=2且未过期）：队列拒绝再执行。 */
    fun tripped(nameEn: String, arg: String,
                now: Long = System.currentTimeMillis()):
            Boolean = synchronized(failures) {
        val e = failures[key(nameEn, arg)] ?: return@synchronized false
        e.first >= MAX_CONSECUTIVE_FAILURES &&
            now - e.second in 0..BREAKER_MS
    }

    fun record(nameEn: String, arg: String, ok: Boolean,
               now: Long = System.currentTimeMillis()) {
        synchronized(failures) {
            val k = key(nameEn, arg)
            if (ok) failures.remove(k)
            else {
                val prev = failures[k]
                val count = if (prev != null &&
                    now - prev.second in 0..BREAKER_MS)
                    prev.first + 1 else 1
                failures[k] = count to now
            }
        }
    }

    fun clearKind(kind: String) {
        synchronized(failures) {
            failures.keys.removeAll { k ->
                val name = k.substringBefore("\u0002")
                val arg = k.substringAfter("\u0002", "")
                ExternalTaint.actionKind(name, arg) == kind
            }
        }
    }

    fun clear() = synchronized(failures) { failures.clear() }
}
