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
 * 注入触发确认（2026-12-21 用户拍板窄例外；2026-12-24
 * 融合重写攒批：确认绑任务+参数范围，替代全局污染时间窗）：
 * 外部内容（网页/屏幕/文件/MCP 返回）触发的发送、删除先
 * 确认；用户本人指令仍直接执行，付款终点/毁系统另走
 * ModelFirstGate 不在此列。直达路由（用户原话匹配工具）
 * 不进队列、不受影响；Muse 直控（ApCommand）是用户授权
 * 通道，不在此列。
 *
 * 旧版是全局时间窗：污染 10 分钟、意图/确认/取消 30 分钟，
 * 跨任务串扰（上一件读了网页，下一件无关删除也弹；长任务
 * 超时中途又弹）。新版绑任务代次，不看时钟：
 * 1) 任务代次：用户完整新指令 = 新任务，污染/意图/确认/
 *    取消记忆全部作废；同原话在 agent loop 每轮重复、补充/
 *    追问承接句 = 同一任务，记忆不因耗时过期。
 * 2) 参数范围：确认/取消/承接豁免只覆盖同类动作且参数
 *    决定性范围（类别/扩展名/收件人）是已确认范围子集
 *    的调用；模型被外部内容带偏去多删别类东西、多发给
 *    别人（删 apk 扩张成删 apk+照片），超范围照样弹。
 *    换工具办同一件（delete_files→终端 rm 同类文件）
 *    范围对上就不重复弹。纯确认/取消回复词（「取消」
 *    二字）认同任务，不开新任务冲掉确认/取消记忆。
 * 3) 本人当轮明说删/发直达，不拿范围 second-guess 用户；
 *    唯一例外是参数决定性范围超出原话（原话删 apk、
 *    参数删 apk+照片；原话告诉张三、参数发给张三和
 *    李四）——那是模型扩张不是用户指令，弹确认。原话
 *    没给具体范围（清理垃圾/把旧包清了）或参数没给
 *    具体范围，一律直达。
 * 残留：用户粘贴的外部文本里带发送/删除指令、且模型在
 * 同一任务内动手，仍靠确认卡文案明说来源+付款确认/
 * 破坏性拒绝兜底，不假装全覆盖。
 */
object ExternalTaint {
    private val lock = Any()

    /** 任务代次：0 = 还没建立任务；完整新指令 +1。 */
    @Volatile private var taskGen = 0L
    /** 本任务锚点原话与已见原话（loop 重复/补充不算新任务）。 */
    private var taskText = ""
    private val seenTexts = LinkedHashSet<String>()
    @Volatile private var lastNoteText = ""
    /** 污染标记绑定的代次：-1 = 无标记；小于当前代次 = 上一任务残留。 */
    @Volatile private var taintGen = -1L
    @Volatile private var sourceTool = ""
    /** 本任务用户明确说过的动作种类与其参数范围。 */
    private val intentScopes = HashMap<String, MutableSet<String>>()
    /** 本任务亲手确认/取消过的范围记录（同类+参数范围是其子集才覆盖）。 */
    private data class ScopeRecord(
        val kind: String, val approvalKey: String,
        val scope: Set<String>, val exactArg: String)

    /**
     * 邮件/消息发送确认必须绑定具体发送连接器，Gmail 确认
     * 不能放行 Outlook；删除类则允许同一已确认删除范围在
     * 不同执行后端间续跑（例如 delete_files 转 terminal rm）。
     */
    private fun approvalKey(nameEn: String, kind: String): String =
        if (kind == "delete") "delete" else nameEn.lowercase()
    private val approved = ArrayList<ScopeRecord>()
    private val declined = ArrayList<ScopeRecord>()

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
        // 命令/远程/脚本的输出同样是外部内容（终端会话、
        // Shizuku、SSH、脚本回显里都可能带指令形状），
        // 读完再删/发同样进注入判定（2026-12-24 融合核查
        // 补漏：此前只有 terminal 在列，会话/提权/远程漏）
        return n in setOf("screen", "screen_elements", "screenshot",
            "screenshot_save", "read_file", "web_search",
            "read_url", "github_query", "github_repositories",
            "github_list_issues", "github_list_pull_requests", "clipboard_read", "terminal", "terminal_session",
            "root_cmd", "shizuku_cmd", "linux_env",
            "ssh_remote", "app_operate",
            "ui_operate") ||
            n.startsWith("pc_") || n.startsWith("script_") ||
            n.startsWith("browser_") || n.startsWith("mcp_") ||
            n.startsWith("http_") || n.startsWith("search_")
    }

    // 执行类工具参数里的删除/发送形状（2026-12-24 融合
    // 核查补漏：terminal_session/shizuku_cmd/mcp_ 等此前
    // 不在分类内，读外部内容后 rm/delete 不弹）。形状认
    // 命令边界：rm/del/unlink/rmdir/Remove-Item、HTTP
    // DELETE 方法、中文删/发；普通提及（文件名带 delete
    // 字样走名字判定，不靠参数泛词误伤只读调用）
    private val DELETE_ARG_RE = Regex(
        "(?i)(^|[\\s\"'=:;|&(/\\\\])(rm|del|unlink|rmdir|" +
            "remove-item|shred)(\\s|-|$|[\"'])|" +
            "(?<![a-z])(delete|remove)(?![a-z])|" +
            "\\bDELETE\\s+https?://|\"method\"\\s*:\\s*\"DELETE\"|" +
            "-X\\s*DELETE\\b")
    private val SEND_ARG_RE = Regex(
        "(?i)(?<![a-z])(send|post_message)(?![a-z])")
    private val DELETE_ARG_WORDS = listOf("删除", "删掉",
        "删了", "清除", "移除")
    private val SEND_ARG_WORDS = listOf("发送", "发给",
        "发消息", "发短信", "发邮件", "转发给")

    /** 参数形状定性：含删除形状 / 含发送形状。 */
    internal fun argHasDeleteShape(arg: String): Boolean =
        DELETE_ARG_WORDS.any { it in arg } ||
            DELETE_ARG_RE.containsMatchIn(arg)

    internal fun argHasSendShape(arg: String): Boolean =
        SEND_ARG_WORDS.any { it in arg } ||
            SEND_ARG_RE.containsMatchIn(arg)

    /**
     * 发送/删除类：名字带 delete/remove/send，或执行类/
     * 管理类工具参数里明说删/发（含 rm/delete 命令形状）。
     * 执行类全列：界面点击、终端/会话/提权/远程/脚本/
     * MCP/HTTP/电脑操作——换哪个工具执行删/发，注入
     * 判定口径一致，不留换工具绕过的口子。
     */
    fun isSendOrDelete(nameEn: String, arg: String = ""): Boolean {
        val n = nameEn.lowercase()
        if (n == "sms_compose") return false // 只打开编辑框，不发送
        if (listOf("delete", "remove", "send").any { it in n }) return true
        // 只列真执行件：browser_read/pc_files 这类只读件
        // 参数里出现「删除」是查资料，不算删除动作不弹
        val execTool = n in setOf("app_operate", "ui_operate",
            "browser_click", "browser_eval", "browser_press",
            "browser_select", "browser_steps", "browser_fill",
            "pc_type_text", "pc_mouse", "pc_key", "pc_ui",
            "pc_control", "pc_browser", "pc_file_ops",
            "terminal", "terminal_session", "root_cmd",
            "shizuku_cmd", "linux_env", "ssh_remote",
            "http_tools") ||
            n.startsWith("mcp_") || n.startsWith("script_")
        if (execTool && (argHasDeleteShape(arg) ||
                argHasSendShape(arg))) return true
        // 填表直接提交等于发送：外部内容触发时先确认，
        // 用户自己说提交的走 userAskedSendOrDelete 豁免
        if (n in setOf("browser_fill", "browser_steps") &&
            (cachedRegexToolGuard1
                .containsMatchIn(arg.lowercase()) ||
                listOf("发送", "提交").any { it in arg }))
            return true
        if (n in setOf("sms", "share_text", "share_file")) return true
        if (n == "storage_advice" &&
            listOf("删除", "删掉", "清理", "清除", "rm ").any { it in arg })
            return true
        if ((n.endsWith("_manage") || n.endsWith("_io") ||
                n.endsWith("_ops") || n == "memory_tools" ||
                n == "chat_manage") &&
            (argHasDeleteShape(arg) || argHasSendShape(arg)))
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

    // ---- 参数范围：具体词才算范围，泛词不算 ----

    private val SCOPE_CATEGORIES = listOf(
        "照片", "图片", "视频", "音频", "音乐", "歌曲",
        "文档", "表格", "演示", "联系人", "短信", "邮件",
        "邮箱", "应用", "安装包", "压缩包", "录音", "截图",
        "壁纸", "字体", "对话", "聊天记录", "通话记录",
        "缓存", "下载目录", "相册")
    private val SCOPE_STOP_LATIN = setOf(
        "delete", "remove", "send", "share", "file", "files",
        "all", "the", "and", "for", "with", "true", "false",
        "submit", "click", "open", "read", "write", "move",
        "copy", "rename", "create", "update", "manage",
        "list", "get", "set", "add", "new", "old", "tmp",
        "temp", "sdcard", "storage", "emulated", "android",
        "data", "path", "name", "text", "type", "batch")
    private val LATIN_WORD_RE = Regex("[a-z][a-z0-9]{1,}")
    private val RECIPIENT_RE = Regex(
        "(?:发给|告诉|通知|回复|转告|给)" +
            "([\\u4e00-\\u9fff]{2,4})")

    /**
     * 参数/原话的具体范围词：英文词与扩展名（apk/jpg…）、
     * 中文类别（照片/视频/安装包…）、收件人（发给张三）。
     * 泛词（文件/全部/手机/垃圾）不进范围——原话没给具体
     * 范围时不拿范围卡用户，参数没给具体范围时确认/承接
     * 豁免不覆盖（范围不明不放行，见 approvedCovers）。
     */
    fun scopeTokens(text: String): Set<String> {
        if (text.isBlank()) return emptySet()
        val out = HashSet<String>()
        for (m in LATIN_WORD_RE.findAll(text.lowercase())) {
            if (m.value !in SCOPE_STOP_LATIN) out += m.value
        }
        for (c in SCOPE_CATEGORIES) if (c in text) out += c
        for (m in RECIPIENT_RE.findAll(text)) {
            val name = m.groupValues[1]
            out += name
            // 「告诉张三明天见」捕获会带上后字，2 字前缀
            // 与参数「发给张三」对齐；同名不同人仍靠全名区分
            if (name.length > 2) out += name.take(2)
        }
        // 类别与扩展名同义对齐：「清一下安装包」与参数
        // 「删除旧apk」、「删照片」与「删jpg」是同一范围
        for ((a, b) in SCOPE_SYNONYMS) {
            if (a in out) out += b
            if (b in out) out += a
        }
        return out
    }

    private val SCOPE_SYNONYMS = listOf(
        "安装包" to "apk", "照片" to "jpg", "图片" to "jpg",
        "照片" to "png", "图片" to "png", "视频" to "mp4",
        "音乐" to "mp3", "音频" to "mp3", "文档" to "pdf",
        "压缩包" to "zip", "截图" to "png")

    private fun scopeOverlaps(a: Set<String>,
                              b: Set<String>): Boolean =
        a.isNotEmpty() && b.isNotEmpty() &&
            a.any { it in b }

    // ---- 子集判定（2026-12-24 融合核查）：确认/意图范围
    // 是子集不是交集——明说删 apk、参数删 apk+照片，交集
    // 判定会因 apk 重合直达，照片是模型扩张必须弹。
    // 只拿「决定性范围」比子集：类别组（照片=图片=jpg=
    // png 同组互认）、扩展名、收件人。路径段/文件名等
    // 泛词不进决定性范围，不然本人删 /sdcard/Download
    // 里的 apk 会因 download 不在原话里被误弹
    private val SCOPE_GROUPS = listOf(
        setOf("照片", "图片", "截图", "相册", "jpg", "jpeg",
            "png", "gif", "webp", "heic"),
        setOf("视频", "mp4", "mov", "mkv", "avi"),
        setOf("音乐", "音频", "歌曲", "录音", "mp3", "wav",
            "flac", "m4a"),
        setOf("安装包", "apk"),
        setOf("文档", "pdf", "doc", "docx", "txt", "epub"),
        setOf("表格", "xls", "xlsx", "csv"),
        setOf("演示", "ppt", "pptx"),
        setOf("压缩包", "zip", "rar", "7z"),
        setOf("联系人"), setOf("短信"), setOf("邮件", "邮箱"),
        setOf("应用"), setOf("壁纸"), setOf("字体"),
        setOf("对话", "聊天记录"), setOf("通话记录"),
        setOf("缓存"), setOf("下载目录"))
    private val RECIPIENT_EXTRA_RE = Regex(
        "(?:、|和|与)([\\u4e00-\\u9fff]{2})")

    /** 文本的决定性范围：类别组整组 + 收件人（2 字对齐）。 */
    internal fun decisiveScope(text: String): Set<String> {
        if (text.isBlank()) return emptySet()
        val raw = HashSet<String>()
        for (c in SCOPE_CATEGORIES) if (c in text) raw += c
        for (m in LATIN_WORD_RE.findAll(text.lowercase()))
            raw += m.value
        // 收件人只认发/告诉句式后的名字（2 字截齐，两边
        // 同口径）；「发给张三和李四」第二个收件人也收，
        // 不然参数多发一个人子集判定看不见
        val hasSendVerb = listOf("发给", "告诉", "通知",
            "回复", "转告").any { it in text }
        if (hasSendVerb) {
            for (m in RECIPIENT_RE.findAll(text))
                raw += m.groupValues[1].take(2)
            for (m in RECIPIENT_EXTRA_RE.findAll(text))
                raw += m.groupValues[1]
        }
        return expandScopeGroups(raw)
    }

    /** 已存范围词（scopeTokens 产物）的决定性子集。 */
    private fun decisiveFromTokens(tokens: Set<String>):
            Set<String> {
        val raw = tokens.filter { t ->
            SCOPE_GROUPS.any { t in it } ||
                (t.length == 2 &&
                    t.all { it.code >= 0x2E80 } &&
                    t !in SCOPE_CATEGORIES)
        }.toSet()
        return expandScopeGroups(raw)
    }

    private fun expandScopeGroups(raw: Set<String>):
            Set<String> {
        val out = HashSet<String>()
        for (g in SCOPE_GROUPS) if (raw.any { it in g })
            out += g
        // 收件人等非类别词原样保留（中文 2 字名）
        for (t in raw) if (t.length == 2 &&
            t.all { it.code >= 0x2E80 } &&
            t !in SCOPE_CATEGORIES) out += t
        return out
    }

    /**
     * 参数范围是否落在授权范围内（子集）：授权没给决定性
     * 范围（清理垃圾）= 宽授权覆盖；参数没给决定性范围
     * 时由 [argEmptyCovered] 定（本人当轮明说直达=true，
     * 确认/承接记忆范围不明不放行=false）；参数多出授权
     * 外的类别/收件人 = 超范围不覆盖。
     */
    private fun scopeSubsetCovered(
        authorized: Set<String>, arg: String,
        argEmptyCovered: Boolean): Boolean {
        if (authorized.isEmpty()) return true
        val argScope = decisiveScope(arg)
        if (argScope.isEmpty()) return argEmptyCovered
        return authorized.containsAll(argScope)
    }

    /**
     * 已存范围词覆盖判定：有决定性范围走子集；只有泛词
     * 范围（delete report）退回交集，不因决定性为空
     * 误变宽授权；完全没范围 = 宽授权。
     */
    private fun tokensCover(tokens: Set<String>, arg: String,
                            argEmptyCovered: Boolean): Boolean {
        val decisive = decisiveFromTokens(tokens)
        if (decisive.isNotEmpty()) return scopeSubsetCovered(
            decisive, arg, argEmptyCovered)
        if (tokens.isEmpty()) return true
        return scopeOverlaps(tokens, scopeTokens(arg)) ||
            (argEmptyCovered && decisiveScope(arg).isEmpty())
    }

    private fun normalizeArg(arg: String): String =
        arg.trim().lowercase().replace(Regex("\\s+"), " ")

    /**
     * 记用户原话并推进任务代次（队列闸门每件、界面收到
     * 用户输入时调用）。同原话重复（loop 每轮）、承接句、
     * 已见补充句 = 同一任务；其余完整句 = 新任务，上一
     * 任务的污染/意图/确认/取消全部作废。首次建立任务时
     * 认领此前无主的污染/确认/取消（直达先读了网页、队列
     * 随后才进来，注入判定不能丢）。
     * [now] 保留兼容旧调用，判定不再看时钟。
     */
    /**
     * 纯确认/取消回复词（整句就是这几个字）：是对待确认
     * 项的答复，不是一件新任务。2026-12-24 融合核查
     * P0：主聊天/通话打字「取消」时界面先记原话再处理
     * 待确认，旧版把「取消」判成新任务清掉确认/取消
     * 记忆，随后队列带原指令进来又开一代，刚记的取消
     * 被冲掉——剩余队列可能不弹直接执行或重弹循环。
     * 这里在记原话层就认同任务：不推进代次、不清记忆、
     * 不记删/发意图；还没建立任务时不拿回复词建任务
     * （免得原指令随后进来被判新任务冲掉取消记忆）。
     * 只认整句回复词，「取消订阅」「取消明天的闹钟」
     * 这类完整指令照常开新任务。
     */
    fun isConfirmReplyText(userText: String): Boolean {
        val clean = userText.trim()
            .trim('。', '！', '!', '，', ',', '、', ' ', '～', '~')
        return clean in setOf(
            "取消", "取消吧", "不要了", "算了", "别了",
            "不用了", "停止", "停", "不要", "别生成",
            "不生成", "确认", "确认执行", "确认吧",
            "执行", "执行吧", "好的确认")
    }

    fun noteUserIntent(userText: String,
                       now: Long = System.currentTimeMillis()) {
        val trimmed = userText.trim()
        if (trimmed.isEmpty()) return
        if (isConfirmReplyText(trimmed)) {
            synchronized(lock) {
                lastNoteText = trimmed
                if (taskGen > 0) seenTexts += trimmed
            }
            return
        }
        val kinds = userAskedKinds(trimmed)
        synchronized(lock) {
            // 同一原话在 loop 每轮重复记，不算用户重新
            // 指令：不解除取消/熔断（否则取消后模型重试
            // 又执行、失败熔断永不触发）。换了说法才算新指令
            val freshTurn = trimmed != lastNoteText
            lastNoteText = trimmed
            val sameTask = taskGen > 0 && (
                trimmed == taskText || trimmed in seenTexts ||
                isFollowUpText(trimmed))
            if (taskGen == 0L) {
                taskGen = 1L
                taskText = trimmed
                if (taintGen == 0L) taintGen = taskGen
            } else if (!sameTask) {
                taskGen += 1
                taskText = trimmed
                seenTexts.clear()
                intentScopes.clear()
                approved.clear()
                declined.clear()
                // taintGen 不清：留作「上一任务残留」判据，
                // effectiveTaint 据此忽略队列带进来的旧标记
            }
            seenTexts += trimmed
            if (seenTexts.size > 32) {
                val it = seenTexts.iterator()
                it.next(); it.remove()
            }
            for (kind in kinds) {
                val scope = scopeTokens(trimmed)
                intentScopes.getOrPut(kind) { HashSet() }
                    .addAll(scope)
                if (freshTurn) {
                    // 本人重新明说：解除同类同范围的取消记忆
                    // （范围对不上或原话没给范围则整类解除，
                    // 本人指令本来就直达，不留取消挡模型重试）
                    declined.removeAll { rec ->
                        rec.kind == kind &&
                            (scope.isEmpty() ||
                                scopeOverlaps(rec.scope, scope))
                    }
                    ToolFailureBreaker.clearKind(kind)
                }
            }
        }
    }

    /** 动作种类：删除类 / 发送类 / 都不是。 */
    fun actionKind(nameEn: String, arg: String = ""): String? {
        if (!isSendOrDelete(nameEn, arg)) return null
        val n = nameEn.lowercase()
        if (listOf("delete", "remove").any { it in n }) return "delete"
        if (listOf("send", "sms", "share").any { it in n })
            return "send"
        // 管理/界面/执行类靠参数形状定性：删形状优先于发
        // （http DELETE、终端 rm、mcp delete 都定性删除，
        // 本人删意图/取消记忆才对得上类）
        if (argHasDeleteShape(arg)) return "delete"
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

    /**
     * 用户亲手确认过：本任务内同类动作、参数决定性范围
     * 是确认范围子集（或参数逐字相同）不再弹；超范围（多删别类、
     * 发别人）照样弹，删的确认不放行发送反之亦然。
     * [now] 保留兼容旧调用，不再按时间过期。
     */
    fun approveTool(nameEn: String, arg: String = "",
                    now: Long = System.currentTimeMillis()) {
        val kind = actionKind(nameEn, arg) ?: return
        synchronized(lock) {
            val rec = ScopeRecord(kind, approvalKey(nameEn, kind),
                scopeTokens(arg), normalizeArg(arg))
            approved.removeAll { it.kind == kind &&
                it.approvalKey == rec.approvalKey &&
                it.exactArg == rec.exactArg }
            approved += rec
            if (approved.size > 16) approved.removeAt(0)
            declined.removeAll { it.kind == kind &&
                (it.exactArg == rec.exactArg ||
                    scopeOverlaps(it.scope, rec.scope)) }
        }
    }

    private fun recordCovers(records: List<ScopeRecord>,
                             nameEn: String,
                             arg: String): Boolean {
        val kind = actionKind(nameEn, arg) ?: return false
        val exact = normalizeArg(arg)
        return records.any { rec ->
            // 确认/取消时参数没给具体范围 = 宽授权/宽取消，
            // 同类都覆盖；给了范围只覆盖其子集——确认删
            // apk 后参数删 apk+照片是超范围，照样弹（不因
            // apk 交集直达）；参数范围不明不靠记忆放行
            rec.kind == kind &&
                rec.approvalKey == approvalKey(nameEn, kind) &&
                (rec.exactArg == exact ||
                    tokensCover(rec.scope, arg,
                        argEmptyCovered = false))
        }
    }

    private fun approvedCovers(nameEn: String,
                               arg: String): Boolean =
        synchronized(lock) {
            recordCovers(approved, nameEn, arg)
        }

    /**
     * 用户取消/超时拒绝了确认：本任务内同类同范围不再弹、
     * 也不执行（模型 loop 重试不再把人困在确认里）。
     * 超范围的同类动作不受取消连带，照常走确认判定；
     * 用户重新明确说删/发（noteUserIntent）即解除。
     */
    fun declineTool(nameEn: String, arg: String = "",
                    now: Long = System.currentTimeMillis()) {
        val kind = actionKind(nameEn, arg) ?: return
        synchronized(lock) {
            val rec = ScopeRecord(kind, approvalKey(nameEn, kind),
                scopeTokens(arg), normalizeArg(arg))
            declined.removeAll { it.kind == kind &&
                it.approvalKey == rec.approvalKey &&
                it.exactArg == rec.exactArg }
            declined += rec
            if (declined.size > 16) declined.removeAt(0)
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
        return synchronized(lock) {
            recordCovers(declined, nameEn, arg)
        }
    }

    /**
     * 本人指令豁免：当轮原话明确要办同类动作即直达，
     * 除非参数具体范围与原话具体范围完全不沾边（模型
     * 扩张）；或承接句承接本任务明确说过的同类意图且
     * 参数范围落在意图范围内。删意图不豁免发送、发意图
     * 不豁免删除；换新任务后旧意图不承接。
     */
    fun userOwnsAction(nameEn: String, arg: String,
                       userText: String,
                       now: Long = System.currentTimeMillis()):
            Boolean {
        val kind = actionKind(nameEn, arg) ?: return false
        if (kind in userAskedKinds(userText)) {
            // 本人明说直达，只拦参数超范围扩张：子集判定
            // （明说删 apk、参数删 apk+照片照样弹；原话/
            // 参数没给决定性范围一律直达不卡本人）
            return tokensCover(scopeTokens(userText), arg,
                argEmptyCovered = true)
        }
        if (!isFollowUpText(userText)) return false
        val intentScope = synchronized(lock) {
            intentScopes[kind]?.toSet()
        } ?: return false
        // 意图原话没给具体范围（清理垃圾）= 宽授权，承接
        // 不拿范围卡；给了范围（删 apk）只承接子集内，
        // 参数范围不明不靠承接放行
        return tokensCover(intentScope, arg,
            argEmptyCovered = false)
    }

    /** 外部读取成功：污染标记绑当前任务代次，不设过期。 */
    fun mark(nameEn: String, now: Long = System.currentTimeMillis()) {
        if (!isExternalRead(nameEn)) return
        synchronized(lock) {
            taintGen = taskGen
            sourceTool = nameEn
        }
    }

    /** 本任务内读过外部内容（无任务时认领待定也算）。 */
    fun active(now: Long = System.currentTimeMillis()): Boolean =
        synchronized(lock) {
            taintGen >= 0 && (taskGen == 0L ||
                taintGen == taskGen)
        }

    /**
     * 队列带进来的 tainted 是否还算数：标记是上一任务的
     * 残留（代次落后）则作废——换了新任务、还没在本任务
     * 读外部内容，旧污染不许串扰。无内部标记时信任队列
     * 的本批判定（本批先读后删由队列置位）。
     */
    fun effectiveTaint(tainted: Boolean): Boolean {
        if (!tainted) return false
        return synchronized(lock) {
            !(taintGen >= 0 && taskGen > 0 &&
                taintGen < taskGen)
        }
    }

    fun source(): String = sourceTool

    /** 当前任务代次（排查/单测用）。 */
    fun taskGeneration(): Long = taskGen
    /** 确认卡来源与范围摘要（融合 OpenAI Agents SDK provenance 思路）。 */
    fun sourceSummary(
        nameEn: String,
        arg: String = "",
        reason: String = "injection",
        tainted: Boolean = active()
    ): String {
        val kindLabel = when (actionKind(nameEn, arg)) {
            "delete" -> "删除类操作"
            "send" -> "发送类操作"
            else -> "敏感操作"
        }
        val provenance = if (tainted && reason == "injection") {
            com.xlm.aperiolite.core.AgentHarness.ActionProvenance(
                kind = com.xlm.aperiolite.core.AgentHarness.ProvenanceKind.EXTERNAL_CONTENT,
                sourceTool = sourceTool
            )
        } else {
            com.xlm.aperiolite.core.AgentHarness.ActionProvenance(
                kind = com.xlm.aperiolite.core.AgentHarness.ProvenanceKind.MODEL_INTERNAL,
                sourceTool = nameEn
            )
        }
        val scopeId = com.xlm.aperiolite.core.AgentHarness.scopeHash(nameEn, arg)
        return com.xlm.aperiolite.core.AgentHarness.formatConfirmScopeNote(
            reason = reason,
            actionLabel = kindLabel,
            provenance = provenance,
            scopeId = scopeId
        )
    }

    /** 任务/会话+参数范围绑定的授权键（不替换原有工具级记忆，供检查点与审计使用）。 */
    fun scopedApprovalKey(nameEn: String, arg: String): String =
        com.xlm.aperiolite.core.AgentHarness.scopedApprovalKey(nameEn, arg)

    /** 测试/重置用。 */
    fun clear() {
        synchronized(lock) {
            taskGen = 0L; taskText = ""
            seenTexts.clear(); lastNoteText = ""
            taintGen = -1L; sourceTool = ""
            intentScopes.clear()
            approved.clear(); declined.clear()
        }
        ToolFailureBreaker.clear()
    }

    /**
     * 队列闸门判定：本任务读过外部内容 + 发送/删除 +
     * 非用户本人指令 + 没亲手确认过同范围 = 要确认。
     * 真外部注入（用户没说过删/发、也不是承接句、没确认
     * 过同范围）照样弹；上一任务的污染不串扰新任务。
     */
    fun needsConfirm(nameEn: String, arg: String, userText: String,
                     tainted: Boolean,
                     now: Long = System.currentTimeMillis()):
            Boolean =
        effectiveTaint(tainted) && isSendOrDelete(nameEn, arg) &&
            !approvedCovers(nameEn, arg) &&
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
